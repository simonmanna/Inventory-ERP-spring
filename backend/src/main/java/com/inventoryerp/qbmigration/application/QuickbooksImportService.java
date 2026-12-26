package com.inventoryerp.qbmigration.application;

import com.inventoryerp.accounting.application.AccountService;
import com.inventoryerp.core.application.PartnerService;
import com.inventoryerp.core.application.ProductImportService.NewProduct;
import com.inventoryerp.core.application.ProductService;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.EntityPatch;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The lists of a QuickBooks Desktop company (ADR-S110): accounts, customers, vendors and items, read from its IIF files
 * by the client.
 *
 * <ol>
 *   <li>{@link #check}: for each row what is known here already, what is proposed, and what stands in the way. Writes
 *       nothing.</li>
 *   <li>{@link #importRows}: does what the user decided for each row (create, match, skip), at most {@value #MAX_ROWS}
 *       rows in one transaction. The client sends a long list in parts, parents before their children.</li>
 * </ol>
 *
 * <p>Every record done is kept as a link, so an import that stopped half-way is simply started again: a row that has
 * its link is left alone, and nothing is created twice. Amounts are never imported here, only names and settings.
 */
@Service
public class QuickbooksImportService {

    public static final int MAX_ROWS = 500;
    static final int MAX_CODE = 64;
    static final int MAX_NAME = 255;

    /** One row of a QuickBooks list; {@code name} is the full name, "Parent:Child". Blank = not given. */
    public record Row(String name, String type, String number, String description, String email, String phone,
            String altPhone, String contact, List<String> address, String price, String cost, String reorderPoint,
            Boolean inactive, String action, String targetId, String code, String categoryKey) {}

    /** Fields of a new account (component names = Account fields). */
    public record NewAccount(String code, String name, String categoryId, String description, Boolean isPostable,
            Boolean isActive) {}

    /** Fields of a new customer or supplier (component names = Partner fields). */
    public record NewPartner(String code, String name, Boolean isCompany, Boolean isCustomer, Boolean isSupplier,
            String email, String phone, String notes, String status) {}

    private record Target(String id, String code, String name, String categoryKey, String classification) {
        Map<String, Object> view() {
            return Obj.of("id", id, "code", code, "name", name, "categoryKey", categoryKey, "classification",
                    classification);
        }
    }

    private final JdbcClient jdbc;
    private final EntityManager em;
    private final AccountService accounts;
    private final PartnerService partners;
    private final ProductService products;
    private final AuditService audit;

    public QuickbooksImportService(JdbcClient jdbc, EntityManager em, AccountService accounts, PartnerService partners,
            ProductService products, AuditService audit) {
        this.jdbc = jdbc;
        this.em = em;
        this.accounts = accounts;
        this.partners = partners;
        this.products = products;
        this.audit = audit;
    }

    private static String org() {
        return TenantContext.organizationId();
    }

    // ================================================================== check

    /** What is known about each row and what is proposed for it; no writes. */
    @Transactional(readOnly = true)
    public Map<String, Object> check(String kind, List<Row> rows) {
        assertAllowed(kind);
        assertSize(rows);
        Map<String, String> links = links(kind);
        Map<String, Object> out = Obj.of("kind", kind);
        List<Map<String, Object>> views = new ArrayList<>();
        if ("account".equals(kind)) {
            List<Target> all = accountTargets();
            Set<String> codes = codes("Account");
            for (Row r : rows) {
                views.add(checkAccount(r, links, all, codes));
            }
            out.put("targets", all.stream().map(Target::view).toList());
            out.put("categories", SqlRows.list(jdbc.sql("SELECT key, name, classification::text AS classification FROM"
                    + " \"AccountCategory\" WHERE \"isActive\" AND \"deletedAt\" IS NULL ORDER BY \"sortOrder\"")));
        } else {
            Map<String, List<Target>> byName = "item".equals(kind) ? productsByCode() : partnersByName(kind);
            for (Row r : rows) {
                views.add("item".equals(kind) ? checkItem(r, links, byName) : checkPartner(r, links, byName));
            }
        }
        out.put("rows", views);
        return out;
    }

    private static Map<String, Object> view(Row r, String status, Target suggestion, List<String> notes) {
        return Obj.of("name", trim(r.name()), "status", status, "suggestion",
                suggestion == null ? null : suggestion.view(), "notes", notes);
    }

    private static Map<String, Object> linked(Row r) {
        return view(r, "linked", null, List.of());
    }

    private Map<String, Object> checkAccount(Row r, Map<String, String> links, List<Target> all, Set<String> codes) {
        String type = upper(r.type());
        if ("NONPOSTING".equals(type)) {
            return view(r, "blocked", null, List.of("QuickBooks keeps no balance on this account; it is not needed"));
        }
        if (links.containsKey(key(r.name()))) {
            return linked(r);
        }
        String classification = type == null ? null : QuickbooksTypes.CLASSIFICATION.get(type);
        if (classification == null) {
            return view(r, "blocked", null, List.of("Unknown account type " + type));
        }
        String number = trim(r.number());
        String leaf = key(leaf(r.name()));
        List<Target> fitting = all.stream().filter(t -> fits(type, t)).toList();
        Target suggestion = null;
        if (QuickbooksTypes.CONTROL.contains(type)) {
            suggestion = fitting.isEmpty() ? null : fitting.getFirst();
        } else {
            for (Target t : fitting) {
                boolean sameName = key(t.name()).equals(leaf) || key(t.name()).equals(key(r.name()));
                if (sameName) {
                    suggestion = t;
                    break;
                }
            }
        }
        List<String> notes = new ArrayList<>();
        String code = number;
        if (number == null || codes.contains(number)) {
            if (number != null && suggestion == null) {
                notes.add("Number " + number + " is already used here");
            }
            code = null;
        }
        Map<String, Object> v = view(r, "new", suggestion, notes);
        v.put("code", code);
        v.put("categoryKey", QuickbooksTypes.CATEGORY.get(type));
        v.put("classification", classification);
        v.put("mustMatch", QuickbooksTypes.CONTROL.contains(type));
        return v;
    }

    /** Whether an account here can stand for a QuickBooks account of {@code type}. */
    private static boolean fits(String type, Target t) {
        if ("AR".equals(type)) {
            return "receivable".equals(t.categoryKey());
        }
        if ("AP".equals(type)) {
            return "payable".equals(t.categoryKey());
        }
        return Objects.equals(QuickbooksTypes.CLASSIFICATION.get(type), t.classification())
                && !"receivable".equals(t.categoryKey()) && !"payable".equals(t.categoryKey());
    }

    private static Map<String, Object> checkPartner(Row r, Map<String, String> links, Map<String, List<Target>> byName) {
        if (links.containsKey(key(r.name()))) {
            return linked(r);
        }
        if (trim(r.name()).contains(":")) {
            return view(r, "job", null, List.of());
        }
        List<String> notes = new ArrayList<>();
        if (trim(r.name()).length() > MAX_NAME) {
            return view(r, "blocked", null, List.of("The name is longer than " + MAX_NAME + " characters"));
        }
        if (trim(r.email()) != null && email(r.email()) == null) {
            notes.add("The e-mail address is not valid and is left out");
        }
        List<Target> same = byName.getOrDefault(key(r.name()), List.of());
        if (same.size() > 1) {
            notes.add(same.size() + " records here have this name");
        }
        return view(r, "new", same.size() == 1 ? same.getFirst() : null, notes);
    }

    private static Map<String, Object> checkItem(Row r, Map<String, String> links, Map<String, List<Target>> byCode) {
        if (links.containsKey(key(r.name()))) {
            return linked(r);
        }
        String type = upper(r.type());
        if (type == null || !QuickbooksTypes.PRODUCT.containsKey(type)) {
            return view(r, "blocked", null, List.of(switch (type == null ? "" : type) {
                case "ASSEMBLY" -> "Assembly: create the product and its bill of materials by hand";
                case "GRP" -> "Group: create it as a bundle by hand";
                case "DISC" -> "Discounts are entered on the document here";
                case "SUBT" -> "Subtotal lines are not needed here";
                case "STAX", "COMPTAX" -> "Taxes are set up under Tax Rates";
                case "PMT" -> "Payments are recorded as receipts here";
                default -> "Unknown item type " + type;
            }));
        }
        List<String> notes = new ArrayList<>();
        if (trim(r.name()).length() > MAX_CODE) {
            notes.add("The name is too long for a product code; a code is given");
        }
        if (trim(r.price()) != null && amount(r.price()) == null) {
            notes.add("Price " + trim(r.price()) + " is left out");
        }
        if (trim(r.cost()) != null && amount(r.cost()) == null) {
            notes.add("Cost " + trim(r.cost()) + " is left out");
        }
        List<Target> same = byCode.getOrDefault(key(r.name()), List.of());
        return view(r, "new", same.isEmpty() ? null : same.getFirst(), notes);
    }

    // ================================================================== import

    /** Start an import; the lists are then sent to {@link #importRows} in parts. */
    @Transactional
    public Map<String, Object> start(String fileNames) {
        String id = UUID.randomUUID().toString();
        jdbc.sql("INSERT INTO \"QuickbooksImportRun\" (id, \"organizationId\", \"fileNames\", \"createdById\") VALUES"
                + " (?, ?, ?, ?)").params(id, org(), fileNames.trim(), TenantContext.userId()).update();
        audit.recordInTx(AuditInput.of("QuickbooksImportRun", id, "create", null, Obj.of("fileNames", fileNames.trim())));
        return Obj.of("id", id);
    }

    /** Do what was decided for each row. All rows of the call are written, or none. */
    @Transactional
    public Map<String, Object> importRows(String runId, String kind, List<Row> rows) {
        assertAllowed(kind);
        assertSize(rows);
        // One import at a time per company: two of them cannot both create the same record or take the same code.
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext(?))").param("quickbooks_import:" + org()).query().listOfRows();
        if (jdbc.sql("SELECT count(*) FROM \"QuickbooksImportRun\" WHERE id = ? AND \"organizationId\" = ?")
                .params(runId, org()).query(Long.class).single() == 0) {
            throw ApiException.notFound("QuickBooks import " + runId + " not found");
        }
        Batch b = new Batch(runId, kind, links(kind));
        EntityPatch.withPresentKeys(Set.of(), () -> {
            for (Row r : rows) {
                try {
                    b.take(r);
                } catch (ApiException e) {
                    throw new ApiException(e.status(), trim(r.name()) + ": " + e.getMessage());
                }
                // Hibernate checks every record it still holds before each query.
                em.flush();
                em.clear();
            }
            return null;
        });
        return Obj.of("created", b.created, "matched", b.matched, "alreadyDone", b.done, "skipped", b.skipped);
    }

    /** One call of {@link #importRows}: what it knows of the company, and what it has done so far. */
    private final class Batch {
        final String runId;
        final String kind;
        final Map<String, String> links;
        final Map<String, Target> targets = new HashMap<>();
        final Map<String, String> categories = new HashMap<>();
        final Set<String> codes;
        int created;
        int matched;
        int done;
        int skipped;

        Batch(String runId, String kind, Map<String, String> links) {
            this.runId = runId;
            this.kind = kind;
            this.links = links;
            switch (kind) {
                case "account" -> {
                    accountTargets().forEach(t -> targets.put(t.id(), t));
                    SqlRows.list(jdbc.sql("SELECT id, key FROM \"AccountCategory\" WHERE \"isActive\" AND \"deletedAt\""
                            + " IS NULL")).forEach(c -> categories.put((String) c.get("key"), (String) c.get("id")));
                    codes = codes("Account");
                }
                case "item" -> {
                    productsByCode().values().forEach(l -> l.forEach(t -> targets.put(t.id(), t)));
                    codes = codes("Product");
                }
                default -> {
                    partnersByName(kind).values().forEach(l -> l.forEach(t -> targets.put(t.id(), t)));
                    codes = codes("Partner");
                }
            }
        }

        void take(Row r) {
            if (links.containsKey(key(r.name()))) {
                done++;
                return;
            }
            switch (r.action() == null ? "" : r.action()) {
                case "skip" -> skipped++;
                case "match" -> {
                    Target t = targets.get(r.targetId());
                    if (t == null) {
                        throw ApiException.badRequest("The record it is matched to was not found");
                    }
                    if ("account".equals(kind) && !fits(String.valueOf(upper(r.type())), t)) {
                        throw ApiException.badRequest("Account " + t.code() + " " + t.name()
                                + " is of another kind than the QuickBooks account");
                    }
                    link(r, t.id(), false);
                    matched++;
                }
                case "create" -> {
                    if (!kind.equals("account") && !kind.equals("item") && trim(r.name()).contains(":")) {
                        job(r);
                        return;
                    }
                    link(r, switch (kind) {
                        case "account" -> account(r);
                        case "item" -> product(r);
                        default -> partner(r);
                    }, true);
                    created++;
                }
                default -> throw ApiException.badRequest("action must be one of: create, match, skip");
            }
        }

        /** A job has no record of its own here: it stands for its customer. */
        private void job(Row r) {
            String top = links.get(key(r.name().substring(0, r.name().indexOf(':'))));
            if (top == null) {
                skipped++;
                return;
            }
            link(r, top, false);
            matched++;
        }

        private void link(Row r, String recordId, boolean isNew) {
            jdbc.sql("INSERT INTO \"QuickbooksLink\" (id, \"organizationId\", \"runId\", kind, name, \"nameKey\","
                    + " \"quickbooksType\", \"recordId\", created) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")
                    .params(UUID.randomUUID().toString(), org(), runId, kind, trim(r.name()), key(r.name()),
                            upper(r.type()), recordId, isNew).update();
            links.put(key(r.name()), recordId);
        }

        private String account(Row r) {
            String type = upper(r.type());
            if (type == null || !QuickbooksTypes.CLASSIFICATION.containsKey(type)) {
                throw ApiException.badRequest("Unknown account type " + type);
            }
            if (QuickbooksTypes.CONTROL.contains(type)) {
                throw ApiException.badRequest("Match this account to the one invoices or bills use here");
            }
            String categoryKey = trim(r.categoryKey()) == null ? QuickbooksTypes.CATEGORY.get(type) : trim(r.categoryKey());
            if (!categories.containsKey(categoryKey)) {
                throw ApiException.badRequest("Account category not found");
            }
            if (!fits(type, new Target(null, null, null, categoryKey, classificationOf(categoryKey)))) {
                throw ApiException.badRequest("Category " + categoryKey + " is of another kind than the QuickBooks account");
            }
            String code = trim(r.code());
            if (code == null) {
                code = nextCode("QB-", 4);
            } else if (!codes.add(code)) {
                throw ApiException.conflict("Account code " + code + " is already used");
            }
            return (String) accounts.create(new NewAccount(code, trim(r.name()), categories.get(categoryKey),
                    trim(r.description()), true, !Boolean.TRUE.equals(r.inactive()))).get("id");
        }

        private String partner(Row r) {
            boolean customer = "customer".equals(kind);
            String name = trim(r.name());
            if (name.length() > MAX_NAME) {
                throw ApiException.badRequest("The name is longer than " + MAX_NAME + " characters");
            }
            String contact = trim(r.contact());
            String altPhone = trim(r.altPhone());
            boolean person = contact != null && !contact.equalsIgnoreCase(name);
            List<Map<String, Object>> contacts = person
                    ? List.of(Obj.of("firstName", contact, "phone", altPhone, "isPrimary", true)) : null;
            List<String> lines = r.address() == null ? List.of() : r.address().stream().map(QuickbooksImportService::trim)
                    .filter(l -> l != null && !l.equalsIgnoreCase(name)).toList();
            List<Map<String, Object>> addresses = lines.isEmpty() ? null
                    : List.of(Obj.of("type", "billing", "line1", lines.getFirst(), "line2",
                            lines.size() == 1 ? null : String.join(", ", lines.subList(1, lines.size())), "isPrimary", true));
            return (String) partners.create(new NewPartner(nextCode(customer ? "QBC-" : "QBV-", 5), name, null, customer,
                    !customer, email(r.email()), trim(r.phone()),
                    altPhone == null || person ? null : "Other phone: " + altPhone,
                    Boolean.TRUE.equals(r.inactive()) ? "inactive" : "active"), contacts, addresses).get("id");
        }

        private String product(Row r) {
            String type = QuickbooksTypes.PRODUCT.get(String.valueOf(upper(r.type())));
            if (type == null) {
                throw ApiException.badRequest("This item type is not a product here");
            }
            String full = trim(r.name());
            String code = full.length() > MAX_CODE ? nextCode("QBI-", 5) : full;
            if (code.equals(full) && !codes.add(code)) {
                throw ApiException.conflict("Product code " + code + " is already used");
            }
            boolean stock = "stockable".equals(type);
            String name = leaf(full);
            return (String) products.create(new NewProduct(code, name.length() > MAX_NAME ? name.substring(0, MAX_NAME)
                    : name, null, null, trim(r.description()), type, null, null, amount(r.price()), amount(r.cost()), null,
                    stock ? amount(r.reorderPoint()) : null, null, stock, null, null, null,
                    !Boolean.TRUE.equals(r.inactive()), null), null).get("id");
        }

        private String classificationOf(String categoryKey) {
            return jdbc.sql("SELECT classification::text FROM \"AccountCategory\" WHERE key = ?").param(categoryKey)
                    .query(String.class).single();
        }

        private final Map<String, Integer> last = new HashMap<>();

        /** The next free code of a series of this import, such as QBC-00012. */
        private String nextCode(String prefix, int digits) {
            int n = last.computeIfAbsent(prefix, p -> codes.stream().filter(c -> c.matches(p + "[0-9]{1,8}"))
                    .mapToInt(c -> Integer.parseInt(c.substring(p.length()))).max().orElse(0)) + 1;
            last.put(prefix, n);
            String code = prefix + String.format(Locale.ROOT, "%0" + digits + "d", n);
            codes.add(code);
            return code;
        }
    }

    // ================================================================== runs

    /** The imports of the company, newest first, with what each has done. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> runs() {
        return SqlRows.list(jdbc.sql("""
                SELECT r.id, r."fileNames", r."createdAt",
                       nullif(trim(concat(u."firstName", ' ', u."lastName")), '') AS "createdBy",
                       count(l.id) FILTER (WHERE l.kind = 'account')::int AS accounts,
                       count(l.id) FILTER (WHERE l.kind = 'customer')::int AS customers,
                       count(l.id) FILTER (WHERE l.kind = 'vendor')::int AS vendors,
                       count(l.id) FILTER (WHERE l.kind = 'item')::int AS items,
                       count(l.id) FILTER (WHERE l.created)::int AS created
                  FROM "QuickbooksImportRun" r
                  LEFT JOIN "QuickbooksLink" l ON l."runId" = r.id
                  LEFT JOIN "User" u ON u.id = r."createdById"
                 WHERE r."organizationId" = ?
                 GROUP BY r.id, u.id
                 ORDER BY r."createdAt" DESC, r.id LIMIT 50""").param(org()));
    }

    // ================================================================== reading

    /** QuickBooks name → record here. A link whose record was deleted does not count. */
    private Map<String, String> links(String kind) {
        String table = switch (kind) {
            case "account" -> "Account";
            case "item" -> "Product";
            default -> "Partner";
        };
        Map<String, String> out = new HashMap<>();
        for (Map<String, Object> l : SqlRows.list(jdbc.sql("SELECT \"nameKey\", \"recordId\" FROM \"QuickbooksLink\" l"
                + " WHERE \"organizationId\" = ? AND kind = ? AND EXISTS (SELECT 1 FROM \"" + table + "\" t WHERE t.id ="
                + " l.\"recordId\" AND t.\"organizationId\" = l.\"organizationId\" AND t.\"deletedAt\" IS NULL)")
                .params(org(), kind))) {
            out.put((String) l.get("nameKey"), (String) l.get("recordId"));
        }
        return out;
    }

    private List<Target> accountTargets() {
        return targets("SELECT a.id, a.code, a.name, c.key AS \"categoryKey\", c.classification::text AS classification"
                + " FROM \"Account\" a JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\" WHERE a.\"organizationId\" = ?"
                + " AND a.\"deletedAt\" IS NULL AND a.\"isPostable\" AND a.\"isActive\" ORDER BY"
                + " (a.\"controlAccountType\" IS NULL), a.code");
    }

    private Map<String, List<Target>> partnersByName(String kind) {
        Map<String, List<Target>> out = new HashMap<>();
        for (Target t : targets("SELECT id, code, name, NULL AS \"categoryKey\", NULL AS classification FROM \"Partner\""
                + " WHERE \"organizationId\" = ? AND \"deletedAt\" IS NULL AND \"mergedIntoPartnerId\" IS NULL AND \""
                + ("customer".equals(kind) ? "isCustomer" : "isSupplier") + "\" ORDER BY code")) {
            out.computeIfAbsent(key(t.name()), k -> new ArrayList<>()).add(t);
        }
        return out;
    }

    private Map<String, List<Target>> productsByCode() {
        Map<String, List<Target>> out = new HashMap<>();
        for (Target t : targets("SELECT id, code, name, NULL AS \"categoryKey\", NULL AS classification FROM \"Product\""
                + " WHERE \"organizationId\" = ? AND \"deletedAt\" IS NULL ORDER BY code")) {
            out.computeIfAbsent(key(t.code()), k -> new ArrayList<>()).add(t);
        }
        return out;
    }

    private List<Target> targets(String sql) {
        return SqlRows.list(jdbc.sql(sql).param(org())).stream().map(m -> new Target((String) m.get("id"),
                (String) m.get("code"), (String) m.get("name"), (String) m.get("categoryKey"),
                (String) m.get("classification"))).toList();
    }

    /** Every code in use, deleted records included: the database keeps their codes taken. */
    private Set<String> codes(String table) {
        return new HashSet<>(jdbc.sql("SELECT code FROM \"" + table + "\" WHERE \"organizationId\" = ?").param(org())
                .query(String.class).list());
    }

    // ================================================================== helpers

    private static void assertAllowed(String kind) {
        String needed = switch (kind) {
            case "account" -> Permissions.ACCOUNT__CREATE;
            case "item" -> Permissions.PRODUCT__CREATE;
            default -> Permissions.PARTNER__CREATE;
        };
        if (!TenantContext.has(needed)) {
            throw ApiException.forbidden("Missing required permission(s): " + needed);
        }
    }

    private static void assertSize(List<Row> rows) {
        if (rows.size() > MAX_ROWS) {
            throw ApiException.badRequest("Send at most " + MAX_ROWS + " rows at a time");
        }
        if (rows.stream().anyMatch(r -> r == null || trim(r.name()) == null)) {
            throw ApiException.badRequest("A row has no name");
        }
    }

    private static String trim(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static String upper(String s) {
        String t = trim(s);
        return t == null ? null : t.toUpperCase(Locale.ROOT);
    }

    static String key(String name) {
        return name.trim().toLowerCase(Locale.ROOT);
    }

    static String leaf(String name) {
        return name.trim().substring(name.trim().lastIndexOf(':') + 1).trim();
    }

    /** The first valid address; QuickBooks lets several stand in one field. */
    static String email(String raw) {
        if (trim(raw) == null) {
            return null;
        }
        for (String part : raw.trim().split("[;,\\s]+")) {
            if (part.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s.]+")) {
                return part;
            }
        }
        return null;
    }

    /** A price or quantity; {@code null} for a percentage, a negative figure or anything that is not a number. */
    static BigDecimal amount(String raw) {
        String s = trim(raw);
        if (s == null || !s.replace(",", "").matches("[0-9]{1,14}(\\.[0-9]{1,8})?")) {
            return null;
        }
        return new BigDecimal(s.replace(",", ""));
    }
}
