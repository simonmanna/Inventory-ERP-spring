package com.inventoryerp.sales.application;

import static com.inventoryerp.sales.application.SalesDb.NOW;
import static com.inventoryerp.sales.application.SalesDb.blank;
import static com.inventoryerp.sales.application.SalesDb.org;
import static com.inventoryerp.sales.application.SalesDb.str;
import static com.inventoryerp.sales.application.SalesDb.user;
import static com.inventoryerp.sales.application.SalesMeasurementContent.text;

import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.BaseCrudService;
import com.inventoryerp.kernel.files.FilesService;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.sequence.SequenceService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.sales.application.MeasurementMath.Size;
import com.inventoryerp.shared.web.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Site measurements (ADR-S111): a job is made on site or in the office, measured, checked and submitted. Submitting freezes
 * the version; a correction is a new version. Quotations are made from it by {@link SalesMeasurementQuoteService} and have
 * statuses of their own. Nothing here posts to the ledger or moves stock, and no answer holds a price.
 */
@Service
public class SalesMeasurementService {

    static final int MAX_PHOTOS = 40;
    static final int MAX_PHOTO_BYTES = 10 * 1024 * 1024;
    /** The most customers a phone is given: those changed last. */
    static final int MAX_CUSTOMERS = 5000;
    private static final String STONE = "p.\"sizingMode\" = 'area' AND p.\"isActive\" AND p.\"canBeSold\" AND p.\"deletedAt\" IS NULL";
    private static final String CUSTOMER = "p.\"isCustomer\" AND p.status::text = 'active' AND p.\"suspendedAt\" IS NULL AND"
            + " p.\"mergedIntoPartnerId\" IS NULL AND p.\"deletedAt\" IS NULL";
    private static final String FILE_OWNER = "SalesMeasurementSheet";

    private final SalesDb db;
    private final SalesAccess access;
    private final SalesMeasurementContent content;
    private final SalesQuotationMeasurements links;
    private final SalesCustomerService customers;
    private final ObjectProvider<QuotationOpportunityPort> opportunities;
    private final SequenceService sequence;
    private final FilesService files;
    private final AuditService audit;
    private final SalesMeasurementNotices notices;

    public SalesMeasurementService(SalesDb db, SalesAccess access, SalesMeasurementContent content,
            SalesQuotationMeasurements links, SalesCustomerService customers,
            ObjectProvider<QuotationOpportunityPort> opportunities, SequenceService sequence, FilesService files,
            AuditService audit, SalesMeasurementNotices notices) {
        this.db = db;
        this.access = access;
        this.content = content;
        this.links = links;
        this.customers = customers;
        this.opportunities = opportunities;
        this.sequence = sequence;
        this.files = files;
        this.audit = audit;
        this.notices = notices;
    }

    /** SQL of a user's name under {@code alias}. */
    static String name(String alias) {
        return "COALESCE(NULLIF(trim(concat_ws(' ', " + alias + ".\"firstName\", " + alias + ".\"lastName\")), ''), " + alias
                + ".email)";
    }

    private static final String SELECT = "SELECT s.*, p.name AS \"partnerName\", f.name AS \"siteName\", " + name("c")
            + " AS \"createdByName\", " + name("t") + " AS \"technicianName\", " + name("o") + " AS \"salespersonName\","
            + " v.id AS \"versionId\", v.\"versionNo\", v.unit, (SELECT count(*) FROM \"SalesMeasurementRow\" r WHERE"
            + " r.\"versionId\" = v.id) AS \"rowCount\", (SELECT COALESCE(sum(r.pieces), 0) FROM \"SalesMeasurementRow\" r"
            + " WHERE r.\"versionId\" = v.id) AS pieces, v.\"submittedAt\", (v.status = 'draft' AND v.\"askedById\" IS NOT NULL)"
            + " AS \"sentBack\", (SELECT min(x.\"submittedAt\") FROM \"SalesMeasurementVersion\" x WHERE x.\"sheetId\" = s.id)"
            + " AS \"firstSubmittedAt\", (SELECT min(m.\"createdAt\") FROM \"SalesQuotationMeasurement\" m WHERE"
            + " m.\"sheetId\" = s.id) AS \"firstQuotedAt\", EXISTS (SELECT 1 FROM \"SalesQuotationMeasurement\""
            + " m JOIN \"SalesQuotation\" q ON q.id = m.\"quotationId\" WHERE m.\"sheetId\" = s.id AND "
            + SalesQuotationMeasurements.LIVE + ") AS quoted FROM \"SalesMeasurementSheet\" s JOIN LATERAL (SELECT * FROM"
            + " \"SalesMeasurementVersion\" x WHERE x.\"sheetId\" = s.id ORDER BY x.\"versionNo\" DESC LIMIT 1) v ON true"
            + " LEFT JOIN \"Partner\" p ON p.id = s.\"partnerId\" LEFT JOIN \"FleetCustomerSite\" f ON f.id = s.\"siteId\""
            + " LEFT JOIN \"User\" c ON c.id = s.\"createdById\" LEFT JOIN \"User\" t ON t.id = s.\"technicianId\""
            + " LEFT JOIN \"User\" o ON o.id = s.\"salespersonId\"";

    // ------------------------------------------------------------------ who sees what

    /** Sales sees the jobs of its branches; anyone else only the jobs they are to measure. */
    static boolean sales() {
        return TenantContext.has(Permissions.SALES__MEASUREMENT_ASSIGN)
                || TenantContext.has(Permissions.SALES__MEASUREMENT_QUOTE);
    }

    private void visibility(StringBuilder where, List<Object> params) {
        String own = "(s.\"technicianId\" = ? OR (s.\"technicianId\" IS NULL AND s.\"createdById\" = ?))";
        if (!sales()) {
            where.append(" AND ").append(own);
            params.add(user());
            params.add(user());
        } else if (access.scope().restricted()) {
            where.append(" AND (s.\"branchId\" = ANY(?::text[]) OR s.\"salespersonId\" = ? OR ").append(own).append(')');
            params.add(access.scope().branchArray());
            params.add(user());
            params.add(user());
            params.add(user());
        }
    }

    private Map<String, Object> find(String id) {
        StringBuilder where = new StringBuilder(" WHERE s.id = ? AND s.\"organizationId\" = ?");
        List<Object> params = new ArrayList<>(Arrays.asList(id, org()));
        visibility(where, params);
        return db.row(SELECT + where, params.toArray());
    }

    Map<String, Object> require(String id) {
        Map<String, Object> s = find(id);
        if (s == null) {
            throw ApiException.notFound("Measurement sheet not found");
        }
        return s;
    }

    /** The sheet for a change: locked, visible after the lock, and as the caller last saw it. */
    Map<String, Object> lock(String id, Map<String, Object> in) {
        require(id);
        db.row("SELECT id FROM \"SalesMeasurementSheet\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE", id, org());
        Map<String, Object> s = require(id);
        if (!(in.get("revision") instanceof Number n)) {
            throw ApiException.badRequest("revision is required");
        }
        if (n.intValue() != ((Number) s.get("revision")).intValue()) {
            throw ApiException.conflict("Someone else changed this sheet. Reload it to see the latest; nothing was saved");
        }
        return s;
    }

    private void touch(String id, Map<String, Object> changes) {
        db.patch("SalesMeasurementSheet", id, changes, true);
        db.update("UPDATE \"SalesMeasurementSheet\" SET revision = revision + 1 WHERE id = ? AND \"organizationId\" = ?", id,
                org());
    }

    private void record(String id, String action, Object before, Object after) {
        audit.recordWithCommand(AuditInput.of("SalesMeasurementSheet", id, action, before, after));
    }

    // ------------------------------------------------------------------ read

    @Transactional(readOnly = true)
    public Map<String, Object> list(Map<String, String> p) {
        StringBuilder where = new StringBuilder(" WHERE s.\"organizationId\" = ?");
        List<Object> params = new ArrayList<>(List.of(org()));
        visibility(where, params);
        for (String k : List.of("status", "technicianId", "salespersonId", "partnerId")) {
            if (!blank(p.get(k))) {
                where.append(" AND s.\"").append(k).append("\" = ?");
                params.add(p.get(k));
            }
        }
        if ("true".equals(p.get("unassigned"))) {
            where.append(" AND s.\"technicianId\" IS NULL");
        }
        if (!blank(p.get("q"))) {
            String like = "%" + BaseCrudService.escapeLike(p.get("q").trim()) + "%";
            where.append(" AND (s.number ILIKE ? OR p.name ILIKE ? OR s.\"prospectName\" ILIKE ? OR s.\"prospectPhone\" ILIKE ?"
                    + " OR s.\"siteText\" ILIKE ?)");
            params.addAll(List.of(like, like, like, like, like));
        }
        int page = Math.max(1, SalesDb.parseInt(p.get("page"), 1));
        int pageSize = Math.min(200, Math.max(1, SalesDb.parseInt(p.get("pageSize"), 50)));
        long total = db.count("SELECT count(*) FROM (" + SELECT + where + ") x", params);
        List<Map<String, Object>> rows = db.rows("SELECT * FROM (" + SELECT + where + ") x " + (blank(p.get("quoted")) ? ""
                : "WHERE quoted = " + "true".equals(p.get("quoted"))) + " ORDER BY \"createdAt\" DESC, id OFFSET "
                + (long) (page - 1) * pageSize + " LIMIT " + pageSize, params);
        if (!blank(p.get("quoted"))) {
            total = db.count("SELECT count(*) FROM (" + SELECT + where + ") x WHERE quoted = " + "true".equals(p.get("quoted")),
                    params);
        }
        rows.forEach(r -> r.remove("requestHash"));
        return Obj.of("data", rows, "meta", Obj.of("page", page, "pageSize", pageSize, "total", total, "totalPages",
                Math.max(1, (long) Math.ceil((double) total / pageSize))));
    }

    /** The sheet with its latest version, photos and, for sales, the quotations made from it. */
    @Transactional(readOnly = true)
    public Map<String, Object> get(String id) {
        Map<String, Object> s = require(id);
        s.remove("requestHash");
        s.put("version", version(db.require("SalesMeasurementVersion", str(s.get("versionId")), "Version not found")));
        List<Map<String, Object>> photos = db.rows("SELECT id, \"versionId\", \"fileId\", caption, \"createdById\","
                + " \"createdAt\" FROM \"SalesMeasurementPhoto\" WHERE \"sheetId\" = ? AND \"organizationId\" = ? ORDER BY"
                + " \"createdAt\", id", id, org());
        for (Map<String, Object> f : photos) {
            f.put("url", files.signDownload(str(f.remove("fileId"))).get("url"));
        }
        s.put("photos", photos);
        if (sales()) {
            s.put("quotations", db.rows("SELECT q.id, q.number, q.status, m.\"alternativeName\", v.\"versionNo\", (" + "("
                    + SalesQuotationMeasurements.LIVE + ")) AS live FROM \"SalesQuotationMeasurement\" m JOIN"
                    + " \"SalesQuotation\" q ON q.id = m.\"quotationId\" JOIN \"SalesMeasurementVersion\" v ON v.id ="
                    + " m.\"versionId\" WHERE m.\"sheetId\" = ? AND m.\"organizationId\" = ? AND q.\"deletedAt\" IS NULL ORDER BY"
                    + " q.\"createdAt\", q.id", id, org()));
        }
        return s;
    }

    /** Every version with its content, newest first. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> versions(String id) {
        require(id);
        return db.rows("SELECT * FROM \"SalesMeasurementVersion\" WHERE \"sheetId\" = ? AND \"organizationId\" = ? ORDER BY"
                + " \"versionNo\" DESC", id, org()).stream().map(this::version).toList();
    }

    private Map<String, Object> version(Map<String, Object> v) {
        List<Map<String, Object>> groups = content.read(str(v.get("id")), str(v.get("unit")));
        v.put("groups", groups);
        v.put("askedRows", SalesDb.jsonList(v.get("askedRows")));
        v.put("askedByName", v.get("askedById") == null ? null : db.row("SELECT (SELECT " + name("u") + " FROM \"User\" u"
                + " WHERE u.id = ? AND u.\"organizationId\" = ?) AS name", v.get("askedById"), org()).get("name"));
        v.put("totals", SalesMeasurementContent.totals(str(v.get("unit")), groups.stream().flatMap(g -> SalesDb.jsonList(
                g.get("rows")).stream()).toList()));
        return v;
    }

    /** Who can be asked to measure and who can quote: active users whose roles allow it. */
    @Transactional(readOnly = true)
    public Map<String, Object> people() {
        return Obj.of("technicians", holders(Permissions.SALES__MEASUREMENT_WRITE), "salespeople", holders(
                Permissions.SALES__MEASUREMENT_QUOTE));
    }

    /**
     * What the field app keeps on the phone to choose from without a connection: the products sold by the square metre, and
     * for those allowed to choose a customer their names and phone numbers. {@code customers} is null for everybody else.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> lists() {
        return Obj.of("stones", db.rows("SELECT id, name FROM \"Product\" p WHERE p.\"organizationId\" = ? AND " + STONE
                + " ORDER BY name, id", org()), "customers", !TenantContext.has(Permissions.SALES__MEASUREMENT_CUSTOMERS) ? null
                        : db.rows("SELECT id, name, phone FROM \"Partner\" p WHERE p.\"organizationId\" = ? AND " + CUSTOMER
                                + " ORDER BY \"updatedAt\" DESC, id LIMIT " + MAX_CUSTOMERS, org()));
    }

    private List<Map<String, Object>> holders(String permission) {
        return db.rows("SELECT u.id, " + name("u") + " AS name FROM \"User\" u WHERE u.\"organizationId\" = ? AND"
                + " u.\"isActive\" AND u.\"deletedAt\" IS NULL AND EXISTS (SELECT 1 FROM \"_UserRoles\" ur JOIN \"Role\" r ON"
                + " r.id = ur.\"A\" WHERE ur.\"B\" = u.id AND ? = ANY(r.permissions)) ORDER BY 2, 1", org(), permission);
    }

    /** True while this user is active and may record measurements. */
    boolean canMeasure(String userId) {
        return holders(Permissions.SALES__MEASUREMENT_WRITE).stream().anyMatch(u -> u.get("id").equals(userId));
    }

    private String person(Object raw, String permission, String refusal) {
        String id = str(raw);
        if (blank(id)) {
            return null;
        }
        if (holders(permission).stream().noneMatch(u -> id.equals(u.get("id")))) {
            throw ApiException.badRequest(refusal);
        }
        return id;
    }

    /** Customers that may be the sheet's prospect, by phone or by name. Suggestions: nothing is linked. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> customerMatches(String id) {
        Map<String, Object> s = require(id);
        Map<String, Map<String, Object>> found = new LinkedHashMap<>();
        String name = str(s.get("prospectName"));
        Map<String, String> q = new LinkedHashMap<>();
        q.put("phone", str(s.get("prospectPhone")));
        customers.duplicates(q).forEach(c -> found.put(str(c.get("id")), c));
        if (!blank(name)) {
            for (String n : List.of(name, name.replaceFirst("(?iu)^(mr|mrs|ms|miss|dr|eng|hajji|hajjat|madam|prof|rev|hon)\\b"
                    + "[.\\s]*", ""))) {
                if (!blank(n)) {
                    customers.duplicates(Map.of("name", n)).forEach(c -> found.putIfAbsent(str(c.get("id")), c));
                }
            }
        }
        return List.copyOf(found.values());
    }

    // ------------------------------------------------------------------ text and skirting: nothing is stored

    /** Read a message into groups and rows, with the checks of each row and the lines that were not understood. */
    public Map<String, Object> parse(Map<String, Object> in) {
        String message = str(in.get("text"));
        if (blank(message)) {
            throw ApiException.badRequest("text should not be empty");
        }
        if (message.length() > MeasurementTextParser.MAX_TEXT) {
            throw ApiException.badRequest("The text is too long (at most " + MeasurementTextParser.MAX_TEXT + " characters)");
        }
        MeasurementTextParser.Parsed p = MeasurementTextParser.parse(message, blank(str(in.get("unit"))) ? null : unit(in));
        List<Map<String, Object>> groups = new ArrayList<>();
        for (MeasurementTextParser.Group g : p.groups()) {
            List<Size> sizes = g.rows().stream().map(r -> new Size(r.a(), r.b(), r.pieces(), r.label(), r.b().compareTo(r.a())
                    > 0 ? null : "a")).toList();
            List<List<String>> warnings = MeasurementMath.warnings(p.unit(), sizes);
            List<Map<String, Object>> rows = new ArrayList<>();
            for (int i = 0; i < sizes.size(); i++) {
                MeasurementTextParser.Row r = g.rows().get(i);
                rows.add(Obj.of("sideA", JsNumbers.js(r.a()), "sideB", JsNumbers.js(r.b()), "pieces", r.pieces(),
                        "piecesSource", r.piecesStated() ? "stated" : "inferred", "runSide", sizes.get(i).runSide(), "label",
                        r.label(), "originalText", r.text(), "warnings", warnings.get(i)));
            }
            groups.add(Obj.of("name", g.name(), "rows", rows, "totals", SalesMeasurementContent.totals(p.unit(), rows)));
        }
        return Obj.of("unit", p.unit(), "unitGuessed", p.unitGuessed(), "customerName", p.customerName(), "customerPhone",
                p.customerPhone(), "groups", groups, "unread", p.unread().stream().map(u -> Obj.of("line", u.line(), "text",
                        u.text(), "reason", u.reason())).toList());
    }

    /**
     * The skirting that would go along the chosen rows, for a person to look at, change and add. Nothing is stored. A row
     * whose running side is open is refused: guessing it would give a wrong length.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> skirtingPreview(String id, Map<String, Object> in) {
        Map<String, Object> s = require(id);
        String unit = str(s.get("unit"));
        List<String> chosen = SalesDb.strings(in.get("rowIds"));
        if (chosen == null || chosen.isEmpty()) {
            throw ApiException.badRequest("Choose the rows that get skirting");
        }
        java.math.BigDecimal width = SalesDb.decOrNull(in.get("width"));
        if (width == null || width.signum() <= 0 || width.stripTrailingZeros().scale() > 4) {
            throw ApiException.badRequest("width must be greater than 0");
        }
        List<String> left = new ArrayList<>(chosen);
        List<Map<String, Object>> groups = new ArrayList<>();
        for (Map<String, Object> g : content.read(str(s.get("versionId")), unit)) {
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Map<String, Object> r : SalesDb.jsonList(g.get("rows"))) {
                if (!left.remove(str(r.get("id")))) {
                    continue;
                }
                if (r.get("runSide") == null) {
                    throw ApiException.badRequest("Choose the running side of " + r.get("sideA") + " * " + r.get("sideB")
                            + " first");
                }
                rows.add(Obj.of("sideA", r.get("b".equals(r.get("runSide")) ? "sideB" : "sideA"), "sideB",
                        JsNumbers.js(width), "pieces", r.get("pieces"), "piecesSource", r.get("piecesSource"), "runSide",
                        "a", "label", r.get("label"), "sourceRowId", r.get("id")));
            }
            if (!rows.isEmpty()) {
                groups.add(Obj.of("name", g.get("name") + " skirting", "rows", rows, "totals", SalesMeasurementContent.totals(
                        unit, rows)));
            }
        }
        if (!left.isEmpty()) {
            throw ApiException.badRequest("Some of the rows are not on this sheet; save it first");
        }
        return Obj.of("unit", unit, "groups", groups);
    }

    // ------------------------------------------------------------------ create and edit

    /**
     * A new job. The client chooses the id, so the same request sent twice gives the first job, and the same id with other
     * content is refused. Someone who only measures becomes the job's technician; the office may name one or leave it open.
     */
    @Transactional
    public Map<String, Object> create(Map<String, Object> in) {
        String id = str(in.get("id"));
        if (id == null) {
            id = SalesDb.newId();
        } else {
            try {
                id = UUID.fromString(id).toString();
            } catch (IllegalArgumentException e) {
                throw ApiException.badRequest("id must be a UUID");
            }
        }
        String hash = sha256(SalesDb.toJson(sorted(in)).getBytes(StandardCharsets.UTF_8));
        Map<String, Object> first = existing(id, hash);
        if (first != null) {
            return first;
        }
        Map<String, Object> d = header(in, Map.of());
        if (d.get("partnerId") == null && d.get("prospectName") == null) {
            throw ApiException.badRequest("Choose the customer or write their name");
        }
        String technician = person(in.get("technicianId"), Permissions.SALES__MEASUREMENT_WRITE,
                "This user cannot measure (needs the right to record measurements)");
        if (!TenantContext.has(Permissions.SALES__MEASUREMENT_ASSIGN)) {
            if (technician != null && !technician.equals(user())) {
                throw ApiException.forbidden("You cannot give a job to someone else");
            }
            technician = user();
        }
        d.put("technicianId", technician);
        d.put("salespersonId", person(in.get("salespersonId"), Permissions.SALES__MEASUREMENT_QUOTE,
                "This user cannot quote measurements"));
        d.put("branchId", access.documentBranch(str(in.get("branchId"))));
        if (d.get("branchId") != null && !db.exists("Branch", str(d.get("branchId")))) {
            throw ApiException.notFound("Branch not found");
        }
        int year = BusinessZone.today().getYear();
        String number = sequence.next("sales_measurement:" + year, "MS-" + year + "-", 5);
        // Two of the same request at once: the second waits here for the first and then finds it.
        int made = db.update("INSERT INTO \"SalesMeasurementSheet\" (id, \"organizationId\", number, \"createdById\","
                + " \"requestHash\", \"prospectName\", \"partnerId\") VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING", id,
                org(), number, user(), hash, d.get("prospectName"), d.get("partnerId"));
        if (made == 0) {
            first = existing(id, hash);
            if (first == null) {
                throw ApiException.conflict("This id is already used; make a new one");
            }
            return first;
        }
        db.patch("SalesMeasurementSheet", id, d, true);
        String version = str(db.insert("SalesMeasurementVersion", Obj.of("sheetId", id, "versionNo", 1, "unit", unit(in),
                "originalText", text(in, "originalText", MeasurementTextParser.MAX_TEXT), "createdById", user())).get("id"));
        content.write(version, unit(in), in.get("groups"));
        record(id, "create", null, Obj.of("number", number, "job", d, "content", snapshot(version, unit(in))));
        Map<String, Object> sheet = get(id);
        notices.toMeasure(sheet, technician);
        return sheet;
    }

    /** The job an earlier request with this id made, or null; 409 when it was another request. */
    private Map<String, Object> existing(String id, String hash) {
        Map<String, Object> s = db.row("SELECT \"requestHash\", \"createdById\" FROM \"SalesMeasurementSheet\" WHERE id = ? AND"
                + " \"organizationId\" = ?", id, org());
        if (s == null) {
            return null;
        }
        if (!hash.equals(s.get("requestHash")) || !Objects.equals(user(), s.get("createdById"))) {
            throw ApiException.conflict("This id is already used for another sheet; nothing was saved");
        }
        return get(id);
    }

    /** Save a draft: the job's details, and its rows when {@code groups} is sent. */
    @Transactional
    public Map<String, Object> update(String id, Map<String, Object> in) {
        Map<String, Object> s = lock(id, in);
        draftOnly(s);
        for (String k : List.of("technicianId", "salespersonId")) {
            if (in.containsKey(k) && !Objects.equals(blank(str(in.get(k))) ? null : str(in.get(k)), s.get(k))) {
                throw ApiException.badRequest("Use assign to change who measures or quotes");
            }
        }
        Map<String, Object> d = header(in, s);
        if (d.getOrDefault("partnerId", s.get("partnerId")) == null
                && d.getOrDefault("prospectName", s.get("prospectName")) == null) {
            throw ApiException.badRequest("Choose the customer or write their name");
        }
        customerFree(id, s, d);
        String version = str(s.get("versionId"));
        String unit = in.containsKey("unit") ? unit(in) : str(s.get("unit"));
        Map<String, Object> before = snapshot(version, str(s.get("unit")));
        Map<String, Object> v = new LinkedHashMap<>(Map.of("unit", unit));
        if (in.containsKey("originalText")) {
            v.put("originalText", text(in, "originalText", MeasurementTextParser.MAX_TEXT));
        }
        db.patch("SalesMeasurementVersion", version, v, true);
        if (in.containsKey("groups")) {
            content.write(version, unit, in.get("groups"));
        } else if (!unit.equals(s.get("unit"))) {
            // The checks depend on the unit: work them out again on the same rows.
            List<Map<String, Object>> groups = content.read(version, unit);
            content.write(version, unit, groups);
        }
        Map<String, Object> was = new LinkedHashMap<>();
        d.forEach((k, x) -> {
            if (!Objects.equals(str(x), str(s.get(k)))) {
                was.put(k, s.get(k));
            }
        });
        touch(id, d);
        Map<String, Object> after = snapshot(version, unit);
        Map<String, Object> changed = new LinkedHashMap<>(after);
        changed.entrySet().removeIf(e -> Objects.equals(before.get(e.getKey()), e.getValue()));
        Map<String, Object> gone = new LinkedHashMap<>(before);
        gone.entrySet().removeIf(e -> Objects.equals(after.get(e.getKey()), e.getValue()));
        record(id, "update", Obj.of("job", was, "content", gone), Obj.of("job", was.keySet().stream().collect(
                LinkedHashMap::new, (m, k) -> m.put(k, d.get(k)), Map::putAll), "content", changed));
        return get(id);
    }

    /** Checked header fields of a request; only those it has. */
    private Map<String, Object> header(Map<String, Object> in, Map<String, Object> was) {
        Map<String, Object> d = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> f : Map.of("prospectName", 160, "prospectPhone", 40, "siteText", 300, "stone", 160,
                "instructions", 4000, "notes", 4000).entrySet()) {
            if (in.containsKey(f.getKey())) {
                d.put(f.getKey(), text(in, f.getKey(), f.getValue()));
            }
        }
        if (in.containsKey("plannedDate")) {
            d.put("plannedDate", SalesDb.date(str(in.get("plannedDate"))));
        }
        for (String k : List.of("partnerId", "siteId", "dealId")) {
            if (in.containsKey(k)) {
                d.put(k, blank(str(in.get(k))) ? null : str(in.get(k)));
            }
        }
        stone(in, was, d);
        // Customers, sites and opportunities belong to sales: whoever only measures writes a name, or chooses the customer of
        // a new job from the list when that is allowed.
        if (!sales()) {
            boolean chooses = was.isEmpty() && TenantContext.has(Permissions.SALES__MEASUREMENT_CUSTOMERS);
            if (List.of("partnerId", "siteId", "dealId").stream().anyMatch(k -> d.get(k) != null && !Objects.equals(d.get(k),
                    was.get(k)) && !(chooses && "partnerId".equals(k)))) {
                throw ApiException.forbidden("Write the customer's name; sales links the customer");
            }
            if (was.isEmpty() && d.get("partnerId") != null && db.row("SELECT id FROM \"Partner\" p WHERE p.id = ? AND"
                    + " p.\"organizationId\" = ? AND " + CUSTOMER, d.get("partnerId"), org()) == null) {
                throw ApiException.badRequest("This customer can no longer be chosen. Write the customer's name instead");
            }
        }
        if (d.get("partnerId") != null && !Objects.equals(d.get("partnerId"), was.get("partnerId"))) {
            db.requireActivePartner(str(d.get("partnerId")));
        }
        Object partner = d.containsKey("partnerId") ? d.get("partnerId") : was.get("partnerId");
        Object site = d.containsKey("siteId") ? d.get("siteId") : was.get("siteId");
        if (site != null && db.row("SELECT id FROM \"FleetCustomerSite\" WHERE id = ? AND \"partnerId\" = ? AND"
                + " \"organizationId\" = ? AND \"deletedAt\" IS NULL", site, partner, org()) == null) {
            throw ApiException.badRequest("This site does not belong to the customer");
        }
        if (d.get("dealId") != null && !Objects.equals(d.get("dealId"), was.get("dealId"))) {
            QuotationOpportunityPort port = opportunities.getIfAvailable();
            if (port == null) {
                throw ApiException.notFound("Opportunity not found");
            }
            port.visibleOpportunity(str(d.get("dealId")));
        }
        return d;
    }

    /** Thickness, and the product behind the stone's name. A product that is gone leaves the name alone: nothing is lost. */
    private void stone(Map<String, Object> in, Map<String, Object> was, Map<String, Object> d) {
        if (in.containsKey("thickness")) {
            String t = blank(str(in.get("thickness"))) ? null : str(in.get("thickness"));
            if (t != null && !List.of("20", "30", "unsure").contains(t)) {
                throw ApiException.badRequest("thickness must be one of: 20, 30, unsure");
            }
            d.put("thickness", t);
        }
        if (in.containsKey("stoneProductId")) {
            String product = blank(str(in.get("stoneProductId"))) ? null : str(in.get("stoneProductId"));
            d.put("stoneProductId", product == null || db.row("SELECT id FROM \"Product\" p WHERE p.id = ? AND"
                    + " p.\"organizationId\" = ? AND " + STONE, product, org()) == null ? null : product);
        } else if (d.containsKey("stone") && !Objects.equals(d.get("stone"), was.get("stone"))) {
            d.put("stoneProductId", null); // other words, from a client that does not know the list
        }
    }

    /** A live quotation holds the sheet to its customer, site and opportunity. */
    private void customerFree(String id, Map<String, Object> s, Map<String, Object> d) {
        boolean moves = List.of("partnerId", "siteId", "dealId").stream().anyMatch(k -> d.containsKey(k) && !Objects.equals(
                d.get(k), s.get(k)));
        List<Map<String, Object>> live = moves ? links.live(id) : List.of();
        if (!live.isEmpty()) {
            throw ApiException.conflict("Quotation " + live.stream().map(q -> str(q.get("number"))).collect(
                    Collectors.joining(", ")) + " was made for this customer and project; cancel it first");
        }
    }

    /** Link the customer (and site, opportunity) of a sheet, submitted or not; the name given on site stays. */
    @Transactional
    public Map<String, Object> linkCustomer(String id, Map<String, Object> in) {
        Map<String, Object> s = lock(id, in);
        if ("cancelled".equals(s.get("status"))) {
            throw ApiException.badRequest("This sheet is cancelled");
        }
        if (blank(str(in.get("partnerId")))) {
            throw ApiException.badRequest("partnerId should not be empty");
        }
        Map<String, Object> only = new LinkedHashMap<>();
        only.put("partnerId", in.get("partnerId"));
        if (in.containsKey("dealId")) {
            only.put("dealId", in.get("dealId"));
        }
        // A site belongs to one customer: another customer without a site clears it.
        if (in.containsKey("siteId") || !in.get("partnerId").equals(s.get("partnerId"))) {
            only.put("siteId", in.get("siteId"));
        }
        Map<String, Object> d = header(only, s);
        customerFree(id, s, d);
        touch(id, d);
        record(id, "update", Obj.of("partnerId", s.get("partnerId"), "siteId", s.get("siteId"), "dealId", s.get("dealId")), d);
        return get(id);
    }

    /** Who measures and who quotes. Each is changed only when it is sent; the creator never changes. */
    @Transactional
    public Map<String, Object> assign(String id, Map<String, Object> in) {
        Map<String, Object> s = lock(id, in);
        if ("cancelled".equals(s.get("status"))) {
            throw ApiException.badRequest("This sheet is cancelled");
        }
        Map<String, Object> d = new LinkedHashMap<>();
        if (in.containsKey("technicianId")) {
            d.put("technicianId", person(in.get("technicianId"), Permissions.SALES__MEASUREMENT_WRITE,
                    "This user cannot measure (needs the right to record measurements)"));
        }
        if (in.containsKey("salespersonId")) {
            d.put("salespersonId", person(in.get("salespersonId"), Permissions.SALES__MEASUREMENT_QUOTE,
                    "This user cannot quote measurements"));
        }
        if (d.isEmpty()) {
            throw ApiException.badRequest("Choose who measures or who quotes");
        }
        touch(id, d);
        record(id, "update", Obj.of("technicianId", s.get("technicianId"), "salespersonId", s.get("salespersonId")), d);
        Map<String, Object> after = get(id);
        if ("draft".equals(s.get("status")) && !Objects.equals(d.getOrDefault("technicianId", s.get("technicianId")),
                s.get("technicianId"))) {
            notices.toMeasure(after, d.get("technicianId"));
        }
        if ("submitted".equals(s.get("status")) && !Objects.equals(d.getOrDefault("salespersonId", s.get("salespersonId")),
                s.get("salespersonId"))) {
            notices.assignedToQuote(after, d.get("salespersonId"));
        }
        return after;
    }

    private static void draftOnly(Map<String, Object> s) {
        if (!"draft".equals(s.get("status"))) {
            throw ApiException.conflict("submitted".equals(s.get("status"))
                    ? "This sheet is submitted. Correct it to make a new version" : "This sheet is cancelled");
        }
    }

    // ------------------------------------------------------------------ submit, correct, cancel

    /**
     * Send the measurements to sales. From here on this version never changes. {@code answer}: what the technician says to a
     * question of sales; without one something must have been changed or photographed.
     */
    @Transactional
    public Map<String, Object> submit(String id, Map<String, Object> in) {
        Map<String, Object> s = lock(id, in);
        draftOnly(s);
        String version = str(s.get("versionId"));
        List<Map<String, Object>> groups = content.read(version, str(s.get("unit")));
        if (groups.isEmpty()) {
            throw ApiException.badRequest("There are no measurements to send");
        }
        long guessed = 0;
        long unchecked = 0;
        for (Map<String, Object> g : groups) {
            List<Map<String, Object>> rows = SalesDb.jsonList(g.get("rows"));
            if (rows.isEmpty()) {
                throw ApiException.badRequest("Group " + g.get("name") + " has no sizes");
            }
            guessed += rows.stream().filter(r -> "inferred".equals(r.get("piecesSource"))).count();
            unchecked += rows.stream().filter(SalesMeasurementContent::unchecked).count();
        }
        if (guessed > 0) {
            throw ApiException.badRequest("Nobody wrote the number of pieces of " + guessed + " row(s). Confirm them first");
        }
        if (unchecked > 0) {
            throw ApiException.badRequest(unchecked + " row(s) look unusual. Correct or accept them first");
        }
        String answer = Boolean.TRUE.equals(s.get("sentBack")) ? text(in, "answer", 1000) : null;
        if (Boolean.TRUE.equals(s.get("sentBack")) && answer == null && untouched(id, version, s)) {
            throw ApiException.badRequest("Nothing was changed. Write an answer to the question");
        }
        String hash = sha256(SalesDb.toJson(snapshot(version, str(s.get("unit")))).getBytes(StandardCharsets.UTF_8));
        db.patch("SalesMeasurementVersion", version, Obj.of("status", "submitted", "submittedAt", Instant.now(),
                "submittedById", user(), "contentHash", hash, "answer", answer), true);
        touch(id, Obj.of("status", "submitted"));
        record(id, "update", Obj.of("status", "draft"), Obj.of("status", "submitted", "versionNo", s.get("versionNo"),
                "contentHash", hash, "answer", answer));
        Map<String, Object> after = get(id);
        notices.toQuote(after, answer);
        return after;
    }

    /** True when a correction says the same as the version before it and has no photo of its own. */
    private boolean untouched(String id, String version, Map<String, Object> s) {
        Map<String, Object> before = db.row("SELECT id, unit FROM \"SalesMeasurementVersion\" WHERE \"sheetId\" = ? AND"
                + " \"organizationId\" = ? AND \"versionNo\" = ?", id, org(), ((Number) s.get("versionNo")).intValue() - 1);
        return db.count("SELECT count(*) FROM \"SalesMeasurementPhoto\" WHERE \"versionId\" = ? AND \"organizationId\" = ?",
                List.of(version, org())) == 0 && List.copyOf(snapshot(version, str(s.get("unit"))).values()).equals(List.copyOf(
                        snapshot(str(before.get("id")), str(before.get("unit"))).values()));
    }

    /** Start a correction: a new draft version with the same rows. The submitted one stays as it is. */
    @Transactional
    public Map<String, Object> correct(String id, Map<String, Object> in) {
        Map<String, Object> s = lock(id, in);
        if (!"submitted".equals(s.get("status"))) {
            throw ApiException.conflict("Only a submitted sheet can be corrected");
        }
        String reason = text(in, "reason", 500);
        if (reason == null) {
            throw ApiException.badRequest("Write why it is corrected");
        }
        newVersion(id, s, reason, Map.of());
        Map<String, Object> after = get(id);
        notices.correcting(after, reason);
        return after;
    }

    /**
     * Sales asks the technician something: {@code question}, and {@code rowIds} of the rows it is about. It opens a new
     * version like any correction. The rows are kept as they were, because the technician may change or remove them.
     */
    @Transactional
    public Map<String, Object> sendBack(String id, Map<String, Object> in) {
        Map<String, Object> s = lock(id, in);
        if (!"submitted".equals(s.get("status"))) {
            throw ApiException.conflict("Only a submitted sheet can be sent back");
        }
        String question = text(in, "question", 500);
        if (question == null) {
            throw ApiException.badRequest("Write what has to be checked");
        }
        if (s.get("technicianId") == null || !canMeasure(str(s.get("technicianId")))) {
            throw ApiException.badRequest("Choose who measures this job first");
        }
        List<String> chosen = SalesDb.strings(in.get("rowIds"));
        List<String> left = new ArrayList<>(chosen == null ? List.of() : chosen);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> g : content.read(str(s.get("versionId")), str(s.get("unit")))) {
            int no = 0;
            for (Map<String, Object> r : SalesDb.jsonList(g.get("rows"))) {
                no++;
                if (left.remove(str(r.get("id")))) {
                    rows.add(Obj.of("group", g.get("name"), "row", no, "sideA", JsNumbers.js(SalesDb.dec(r.get("sideA"))),
                            "sideB", JsNumbers.js(SalesDb.dec(r.get("sideB"))), "pieces", r.get("pieces"), "label",
                            r.get("label")));
                }
            }
        }
        if (!left.isEmpty()) {
            throw ApiException.badRequest("Some of the rows are not on this sheet");
        }
        newVersion(id, s, question, Obj.of("askedById", user(), "askedRows", rows.isEmpty() ? null : SalesDb.toJson(rows)));
        Map<String, Object> after = get(id);
        notices.sentBack(after, question);
        return after;
    }

    /** A draft version with the same rows as the submitted one, which stays as it is. */
    private void newVersion(String id, Map<String, Object> s, String reason, Map<String, Object> asked) {
        String from = str(s.get("versionId"));
        String to = SalesDb.newId();
        int no = ((Number) s.get("versionNo")).intValue() + 1;
        db.update("INSERT INTO \"SalesMeasurementVersion\" (id, \"organizationId\", \"sheetId\", \"versionNo\", unit,"
                + " \"originalText\", \"correctionReason\", \"createdById\", \"askedById\", \"askedRows\") SELECT ?,"
                + " \"organizationId\", \"sheetId\", ?, unit, \"originalText\", ?, ?, ?, ?::jsonb FROM \"SalesMeasurementVersion\" WHERE id = ? AND \"organizationId\" = ?", to, no,
                reason, user(), asked.get("askedById"), asked.get("askedRows"), from, org());
        // New ids are the old ones tied to the new version, so the link from skirting to its step carries over.
        String mapped = "md5(? || %s)::uuid::text";
        db.update("INSERT INTO \"SalesMeasurementGroup\" (id, \"organizationId\", \"versionId\", \"sortOrder\", name) SELECT "
                + mapped.formatted("id") + ", \"organizationId\", ?, \"sortOrder\", name FROM \"SalesMeasurementGroup\" WHERE"
                + " \"versionId\" = ? AND \"organizationId\" = ?", to, to, from, org());
        db.update("INSERT INTO \"SalesMeasurementRow\" (id, \"organizationId\", \"versionId\", \"groupId\", \"sortOrder\","
                + " \"sideA\", \"sideB\", pieces, \"piecesSource\", \"confirmedAt\", \"confirmedById\", \"runSide\", label,"
                + " \"originalText\", warnings, \"acknowledgedAt\", \"acknowledgedById\", \"sourceRowId\", \"measuredById\") SELECT "
                + mapped.formatted("id") + ", \"organizationId\", ?, " + mapped.formatted("\"groupId\"") + ", \"sortOrder\","
                + " \"sideA\", \"sideB\", pieces, \"piecesSource\", \"confirmedAt\", \"confirmedById\", \"runSide\", label,"
                + " \"originalText\", warnings, \"acknowledgedAt\", \"acknowledgedById\", " + mapped.formatted("\"sourceRowId\"")
                + ", \"measuredById\" FROM \"SalesMeasurementRow\" WHERE \"versionId\" = ? AND \"organizationId\" = ?", to, to,
                to, to, from, org());
        touch(id, Obj.of("status", "draft"));
        record(id, "update", Obj.of("status", "submitted", "versionNo", s.get("versionNo")), Obj.of("status", "draft",
                "versionNo", no, "correctionReason", reason, "askedById", asked.get("askedById")));
    }

    /** Give up a correction: its draft goes, and the submitted version before it counts again. */
    @Transactional
    public Map<String, Object> discardCorrection(String id, Map<String, Object> in) {
        Map<String, Object> s = lock(id, in);
        if (!"draft".equals(s.get("status")) || ((Number) s.get("versionNo")).intValue() == 1) {
            throw ApiException.conflict("There is no correction to give up");
        }
        if (Boolean.TRUE.equals(s.get("sentBack")) && !sales()) {
            throw ApiException.forbidden("Sales asked about this sheet. Correct it or write an answer");
        }
        String version = str(s.get("versionId"));
        Map<String, Object> dropped = snapshot(version, str(s.get("unit")));
        List<String> photos = db.rows("SELECT \"fileId\" FROM \"SalesMeasurementPhoto\" WHERE \"versionId\" = ? AND"
                + " \"organizationId\" = ?", version, org()).stream().map(f -> str(f.get("fileId"))).toList();
        db.update("DELETE FROM \"SalesMeasurementVersion\" WHERE id = ? AND \"organizationId\" = ?", version, org());
        photos.forEach(files::remove);
        touch(id, Obj.of("status", "submitted"));
        record(id, "update", Obj.of("status", "draft", "versionNo", s.get("versionNo"), "content", dropped), Obj.of("status",
                "submitted", "discarded", true));
        return get(id);
    }

    /** Cancel the job. Quotations already made from it keep their own status. */
    @Transactional
    public Map<String, Object> cancel(String id, Map<String, Object> in) {
        Map<String, Object> s = lock(id, in);
        if ("cancelled".equals(s.get("status"))) {
            throw ApiException.conflict("This sheet is cancelled");
        }
        String reason = text(in, "reason", 500);
        if (reason == null) {
            throw ApiException.badRequest("Write why it is cancelled");
        }
        touch(id, Obj.of("status", "cancelled", "cancelReason", reason, "cancelledAt", Instant.now(), "cancelledById",
                user()));
        record(id, "cancel", Obj.of("status", s.get("status")), Obj.of("status", "cancelled", "reason", reason));
        return get(id);
    }

    // ------------------------------------------------------------------ photos

    /** Add a photo to a draft. The same picture sent again gives the one that is there. */
    @Transactional
    public Map<String, Object> addPhoto(String id, String filename, byte[] bytes, String caption) {
        require(id);
        db.row("SELECT id FROM \"SalesMeasurementSheet\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE", id, org());
        Map<String, Object> s = require(id);
        draftOnly(s);
        String type = pictureType(bytes);
        String hash = sha256(bytes);
        List<Map<String, Object>> there = db.rows("SELECT sha256 FROM \"SalesMeasurementPhoto\" WHERE \"sheetId\" = ? AND"
                + " \"organizationId\" = ?", id, org());
        if (there.stream().anyMatch(p -> hash.equals(p.get("sha256")))) {
            return get(id);
        }
        if (there.size() >= MAX_PHOTOS) {
            throw ApiException.badRequest("A sheet can have " + MAX_PHOTOS + " photos");
        }
        String file = str(files.upload(blank(filename) ? "photo" : filename, type, bytes, FILE_OWNER, id).get("id"));
        db.insert("SalesMeasurementPhoto", Obj.of("sheetId", id, "versionId", s.get("versionId"), "fileId", file, "sha256",
                hash, "caption", text(Obj.of("caption", caption), "caption", 200), "createdById", user()));
        record(id, "update", null, Obj.of("photoAdded", file, "sha256", hash));
        return get(id);
    }

    /** Take a photo away while the version it was added to is a draft. */
    @Transactional
    public Map<String, Object> removePhoto(String id, String photoId) {
        require(id);
        db.row("SELECT id FROM \"SalesMeasurementSheet\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE", id, org());
        Map<String, Object> s = require(id);
        draftOnly(s);
        Map<String, Object> p = db.row("SELECT * FROM \"SalesMeasurementPhoto\" WHERE id = ? AND \"sheetId\" = ? AND"
                + " \"organizationId\" = ?", photoId, id, org());
        if (p == null) {
            throw ApiException.notFound("Photo not found");
        }
        if (!Objects.equals(p.get("versionId"), s.get("versionId"))) {
            throw ApiException.conflict("This photo belongs to a submitted version");
        }
        db.update("DELETE FROM \"SalesMeasurementPhoto\" WHERE id = ? AND \"organizationId\" = ?", photoId, org());
        files.remove(str(p.get("fileId")));
        record(id, "update", Obj.of("photoRemoved", p.get("fileId"), "sha256", p.get("sha256")), null);
        return get(id);
    }

    /** The type of a picture that may be stored; anything else is refused. */
    static String pictureType(byte[] bytes) {
        String type = imageType(bytes);
        if (type == null) {
            throw ApiException.badRequest("A photo must be a JPEG, PNG or WebP picture");
        }
        if (bytes.length > MAX_PHOTO_BYTES) {
            throw ApiException.badRequest("A photo can be 10 MB");
        }
        return type;
    }

    private static String imageType(byte[] b) {
        if (b == null || b.length < 12) {
            return null;
        }
        String head = new String(b, 0, 12, StandardCharsets.ISO_8859_1);
        return head.startsWith("\u00FF\u00D8\u00FF") ? "image/jpeg" : head.startsWith("\u0089PNG\r\n\u001A\n") ? "image/png"
                : head.startsWith("RIFF") && head.endsWith("WEBP") ? "image/webp" : null;
    }

    // ------------------------------------------------------------------ helpers

    /** What a version says, one entry per row, for the audit trail and the seal of a submitted version. */
    private Map<String, Object> snapshot(String versionId, String unit) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("unit", unit);
        for (Map<String, Object> g : content.read(versionId, unit)) {
            for (Map<String, Object> r : SalesDb.jsonList(g.get("rows"))) {
                out.put(str(r.get("id")), String.join(" | ", str(g.get("name")), r.get("sideA") + " * " + r.get("sideB"),
                        r.get("pieces") + " " + r.get("piecesSource"), "run " + r.get("runSide"), str(r.get("label")) == null
                                ? "" : str(r.get("label"))));
            }
        }
        return out;
    }

    private static String unit(Map<String, Object> in) {
        String u = blank(str(in.get("unit"))) ? "m" : str(in.get("unit"));
        if (!List.of("m", "cm", "mm").contains(u)) {
            throw ApiException.badRequest("unit must be one of: m, cm, mm");
        }
        return u;
    }

    /** The value with the keys of every object in order, so the same content always reads the same. */
    private static Object sorted(Object v) {
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> out = new TreeMap<>();
            m.forEach((k, x) -> out.put(String.valueOf(k), sorted(x)));
            return out;
        }
        return v instanceof List<?> l ? l.stream().map(SalesMeasurementService::sorted).collect(Collectors.toCollection(
                ArrayList::new)) : v;
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
