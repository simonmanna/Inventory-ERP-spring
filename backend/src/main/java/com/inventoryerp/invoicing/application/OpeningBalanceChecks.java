package com.inventoryerp.invoicing.application;

import com.inventoryerp.accounting.application.AccountDeterminationService;
import com.inventoryerp.accounting.application.AccountingDay;
import com.inventoryerp.accounting.application.CurrencyService;
import com.inventoryerp.accounting.application.OpeningMigration;
import com.inventoryerp.accounting.application.OpeningMigrationSwitches;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.invoicing.application.OpeningBalanceEntryService.LineInput;
import com.inventoryerp.invoicing.application.OpeningBalanceEntryService.VatInput;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * ADR-S108: what is wrong, or worth a second look, in the lines of an opening balance entry. Reads only. The preview,
 * the entry and the approval ask the same questions here, so a balance that was refused in one place cannot pass
 * another.
 *
 * <p>Two lines that may be the same balance:
 * <ul>
 * <li>An old invoice number is accepted once per customer, whatever its spelling ("old-001" is "OLD - 001"). Nothing
 * overrides that.
 * <li>An old total next to another total, or next to single invoices, of the same customer is usually the same debt
 * entered twice. It needs "add to the existing balance" on the line that comes on top.
 * </ul>
 */
@Component
class OpeningBalanceChecks {

    static final String CUSTOMER_DEBT = "customer_debt";
    static final String CUSTOMER_ADVANCE = "customer_advance";

    static final String VAT_UNKNOWN = "unknown";
    static final String VAT_DECLARED = "declared";

    /** An amount beyond this is a typing error in any currency (NUMERIC(20, 6) holds a little more). */
    private static final BigDecimal TOO_LARGE = new BigDecimal("10000000000000");

    /** As much as a rate column holds, NUMERIC(18, 8). */
    private static final BigDecimal MAX_RATE = new BigDecimal("9999999999");

    private static final BigDecimal HUNDRED = new BigDecimal("100");

    /**
     * Spaces of every kind, and the marks nobody sees that a number copied from a spreadsheet or a PDF brings along.
     */
    private static final String UNSEEN = "[\\s\\p{Z}\\p{Cf}]+";

    /** Something to correct ({@code field} as in the request), or worth a second look. */
    record Finding(int line, String field, String message) {}

    /**
     * A line as it would be saved.
     *
     * @param currency null = the company's currency
     * @param posts what it posts in its own currency: the amount without VAT that was declared already
     * @param base {@code posts} in the company's currency
     * @param duplicateKey null when it comes on top of an existing total
     */
    record Checked(int number, String area, String partnerId, String partnerName, BigDecimal amount, String currency,
            BigDecimal rate, BigDecimal posts, BigDecimal base, String reference, LocalDate oldDate, LocalDate dueDate,
            String description, boolean addToExisting, VatInput vat, String duplicateKey) {

        boolean debt() {
            return CUSTOMER_DEBT.equals(area);
        }
    }

    /**
     * A customer who is being entered together with the balance and is not saved yet. The lines without a customer are
     * theirs. Only a preview knows this: a balance is saved for a customer who exists.
     *
     * @param receivableAccountId the customer's own receivable account, or null
     */
    record NewPartner(String name, String receivableAccountId) {

        /** Stands for the id they do not have yet. */
        static final String ID = "new";

        private Map<String, Object> row() {
            return Obj.of("id", ID, "code", null, "name", name == null || name.isBlank() ? "The new customer"
                    : name.trim(), "isCustomer", true, "mergedIntoPartnerId", null, "receivableAccountId",
                    receivableAccountId);
        }
    }

    /** The checked lines, or what keeps them from being saved. */
    record Result(List<Checked> lines, List<Finding> problems, List<Finding> warnings) {}

    /** An old balance that stands already: an entry's line (waiting or posted), or a document of the direct way. */
    private record Standing(String area, String partnerId, String reference, BigDecimal amount, String currency,
            String source, boolean onTop) {

        boolean total() {
            return reference == null;
        }
    }

    private final JdbcClient jdbc;
    private final CurrencyService currency;
    private final PostingService posting;
    private final AccountDeterminationService determination;
    private final CustomerDepositService deposits;
    private final OpeningMigrationSwitches switches;

    OpeningBalanceChecks(JdbcClient jdbc, CurrencyService currency, PostingService posting,
            AccountDeterminationService determination, CustomerDepositService deposits,
            OpeningMigrationSwitches switches) {
        this.jdbc = jdbc;
        this.currency = currency;
        this.posting = posting;
        this.determination = determination;
        this.deposits = deposits;
        this.switches = switches;
    }

    private static String org() {
        return TenantContext.organizationId();
    }

    /**
     * Check lines that are entered for migration {@code m}.
     *
     * @param ownBatchId the entry they belong to when it is corrected or approved: its own lines are no duplicates
     * @param settledRates true when the rates were settled before (approval); they are not judged again. Neither is the
     *     rate an entry holds already when it is corrected, unless the cut-off date changed in between
     */
    Result check(List<LineInput> lines, OpeningMigration m, String ownBatchId, boolean settledRates) {
        return check(lines, m, ownBatchId, settledRates, null);
    }

    /** {@link #check(List, OpeningMigration, String, boolean)} for a preview; {@code fresh} may be null. */
    Result check(List<LineInput> lines, OpeningMigration m, String ownBatchId, boolean settledRates,
            NewPartner fresh) {
        List<Finding> problems = new ArrayList<>();
        List<Finding> warnings = new ArrayList<>();
        List<String> partnerIds = lines.stream().map(LineInput::partnerId).filter(Objects::nonNull).distinct().toList();
        Map<String, Map<String, Object>> partners = partners(partnerIds);
        if (fresh != null) {
            partners.put(NewPartner.ID, fresh.row());
        }
        List<Standing> standing = standing(partnerIds, ownBatchId);
        List<Map<String, Object>> held = settledRates || ownBatchId == null ? List.of() : heldRates(ownBatchId, m);
        Map<String, Optional<String>> refusals = new HashMap<>();
        String base = posting.baseCurrency();
        List<Checked> out = new ArrayList<>();
        int number = 0;
        for (LineInput l : lines) {
            number++;
            One one = new One(number, problems);
            String partnerId = l.partnerId() == null && fresh != null ? NewPartner.ID : l.partnerId();
            Map<String, Object> partner = partnerId == null ? null : partners.get(partnerId);
            partner(one, partnerId, partner);
            if (partner != null) {
                boolean debt = CUSTOMER_DEBT.equals(l.area());
                String own = (String) partner.get("receivableAccountId");
                refusals.computeIfAbsent(debt ? "debt " + own : "advance", k -> Optional.ofNullable(refusal(debt, own,
                        m))).ifPresent(why -> one.problem("partnerId", why));
            }
            String reference = blankToNull(l.reference());
            LocalDate oldDate = date(one, "oldDate", l.oldDate());
            LocalDate dueDate = date(one, "dueDate", l.dueDate());
            dates(one, l, oldDate, dueDate, m);
            String cur = currencyOf(one, l, base);
            amount(one, l.amount(), cur == null ? base : cur, cur == null);
            BigDecimal rate = rate(one, l, cur, base, m, settledRates || holds(held, cur, l.exchangeRate()));
            VatInput vat = vat(one, l, cur, m);
            // Only what passed so far is calculated with: a mistyped number may have a million digits.
            BigDecimal posts = !one.clean() ? BigDecimal.ZERO : vat == null || vat.amount() == null ? l.amount()
                    : l.amount().subtract(vat.amount());
            BigDecimal value = !one.clean() ? BigDecimal.ZERO : posts.multiply(rate).setScale(6, RoundingMode.HALF_UP);
            if (one.clean() && value.signum() <= 0) {
                one.problem("amount", "The amount is worth nothing in " + base + " at the rate " + plain(rate));
            } else if (value.compareTo(TOO_LARGE) >= 0) {
                one.problem("amount", "The amount is too large to be right");
            }
            String key = reference != null ? key(l.area(), partnerId, "INV:" + same(reference))
                    : l.addToExisting() ? null : key(l.area(), partnerId, "LUMP");
            Checked c = new Checked(number, l.area(), partnerId, partner == null ? null : (String) partner.get("name"),
                    l.amount(), cur, rate == null ? BigDecimal.ONE : rate, posts, value, reference, oldDate, dueDate,
                    blankToNull(l.description()), l.addToExisting(), vat, key);
            if (partner != null) {
                duplicates(one, c, out, standing);
                existing(c, standing, warnings, base);
            }
            if (c.debt() && dueDate == null) {
                warnings.add(new Finding(number, "dueDate", "Without a due date this debt never counts as overdue"));
            }
            out.add(c);
        }
        return new Result(out, problems, warnings);
    }

    /** The problems of one line. */
    private static final class One {
        private final int line;
        private final List<Finding> problems;
        private boolean clean = true;

        One(int line, List<Finding> problems) {
            this.line = line;
            this.problems = problems;
        }

        void problem(String field, String message) {
            clean = false;
            problems.add(new Finding(line, field, message));
        }

        boolean clean() {
            return clean;
        }
    }

    // ------------------------------------------------------------------ customer, dates, amount

    private Map<String, Map<String, Object>> partners(List<String> ids) {
        Map<String, Map<String, Object>> out = new HashMap<>();
        if (!ids.isEmpty()) {
            SqlRows.list(jdbc.sql("SELECT id, code, name, \"isCustomer\", \"mergedIntoPartnerId\","
                    + " \"receivableAccountId\" FROM \"Partner\" WHERE \"organizationId\" = ? AND id = ANY(?::text[])"
                    + " AND \"deletedAt\" IS NULL").params(org(), ids.toArray(String[]::new)))
                    .forEach(p -> out.put((String) p.get("id"), p));
        }
        return out;
    }

    private static void partner(One one, String id, Map<String, Object> p) {
        if (p == null) {
            one.problem("partnerId", id == null ? "Choose a customer" : "Customer not found");
        } else if (p.get("mergedIntoPartnerId") != null) {
            one.problem("partnerId", p.get("name") + " was merged into another customer: choose that one");
        } else if (!Boolean.TRUE.equals(p.get("isCustomer"))) {
            one.problem("partnerId", p.get("name") + " is not a customer");
        } else if ("WALKIN".equals(p.get("code"))) {
            one.problem("partnerId", "The walk-in customer cannot have an old balance: nobody could collect or use it");
        }
    }

    /**
     * Why one of the two accounts a line is posted to cannot take it, or null. Better known when the line is entered
     * than when somebody else approves it.
     *
     * @param own the customer's own receivable account, or null
     */
    private String refusal(boolean debt, String own, OpeningMigration m) {
        try {
            String account = debt ? determination.receivableAccount(own) : deposits.depositAccountIfAny();
            String why = account == null ? null : posting.openingRefusal(account);
            return why != null ? why : posting.openingRefusal(m.equityAccountId());
        } catch (ApiException e) {
            return e.getMessage();
        }
    }

    private static LocalDate date(One one, String field, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value.trim());
        } catch (DateTimeParseException e) {
            one.problem(field, value.trim() + " is not a date");
            return null;
        }
    }

    private static void dates(One one, LineInput l, LocalDate oldDate, LocalDate dueDate, OpeningMigration m) {
        if (oldDate != null && !oldDate.isBefore(m.cutOffDate())) {
            one.problem("oldDate", oldDate + " is not before the cut-off date " + m.cutOffDate() + ": what happened"
                    + " from that day on is entered in the normal way");
        } else if (oldDate != null && oldDate.getYear() < 1970) {
            one.problem("oldDate", oldDate + " cannot be right: check the year");
        }
        if (dueDate == null) {
            return;
        }
        if (!CUSTOMER_DEBT.equals(l.area())) {
            one.problem("dueDate", "Only a debt has a due date");
        } else if (oldDate != null && dueDate.isBefore(oldDate)) {
            one.problem("dueDate", "The due date " + dueDate + " is before the invoice date " + oldDate);
        } else if (dueDate.getYear() < 1970 || dueDate.getYear() > m.cutOffDate().getYear() + 20) {
            one.problem("dueDate", dueDate + " cannot be right: check the year");
        }
    }

    private void amount(One one, BigDecimal amount, String cur, boolean companyCurrency) {
        if (amount == null || amount.signum() <= 0) {
            one.problem("amount", "The amount must be greater than zero");
            return;
        }
        if (amount.compareTo(TOO_LARGE) >= 0) {
            one.problem("amount", "The amount is too large to be right");
            return;
        }
        int places = jdbc.sql("SELECT \"decimalPlaces\" FROM \"Currency\" WHERE upper(code) = ?").param(cur)
                .query(Integer.class).optional().orElse(2);
        // Old books may hold cents in a currency this system rounds to whole units, such as the shilling.
        int allowed = companyCurrency ? Math.max(2, places) : places;
        if (amount.stripTrailingZeros().scale() > allowed) {
            one.problem("amount", cur + " amounts take at most " + allowed + " decimals");
        }
    }

    // ------------------------------------------------------------------ currency

    /** The line's currency, or null for the company's own. */
    private String currencyOf(One one, LineInput l, String base) {
        String code = blankToNull(l.currencyCode());
        code = code == null ? null : code.toUpperCase(Locale.ROOT);
        if (code == null || code.equals(base)) {
            if (l.exchangeRate() != null && l.exchangeRate().compareTo(BigDecimal.ONE) != 0) {
                one.problem("exchangeRate", "A balance in " + base + " has no exchange rate");
            }
            return null;
        }
        if (jdbc.sql("SELECT count(*) FROM \"Currency\" WHERE upper(code) = ? AND \"isActive\"").param(code)
                .query(Long.class).single() == 0) {
            one.problem("currencyCode", "Currency " + code + " is not known");
        }
        return code;
    }

    /** The rates in an entry that were judged for this cut-off date when it was saved. */
    private List<Map<String, Object>> heldRates(String batchId, OpeningMigration m) {
        return SqlRows.list(jdbc.sql("SELECT DISTINCT l.\"currencyCode\", l.\"exchangeRate\" FROM"
                + " \"OpeningBalanceLine\" l JOIN \"OpeningBalanceBatch\" b ON b.id = l.\"batchId\" WHERE b.id = ?"
                + " AND b.\"organizationId\" = ? AND b.\"cutOffDate\" = ? AND b.round = ?")
                .params(batchId, org(), m.cutOffDate(), m.round()));
    }

    private static boolean holds(List<Map<String, Object>> held, String cur, BigDecimal rate) {
        return cur != null && rate != null && held.stream().anyMatch(h -> cur.equals(h.get("currencyCode"))
                && SqlRows.dec(h, "exchangeRate").compareTo(rate) == 0);
    }

    /**
     * What one unit is worth at the cut-off date: the stated rate if the company's rule for opening balances allows it,
     * else the rate table's. Kept to 8 decimals, as on every document.
     */
    private BigDecimal rate(One one, LineInput l, String cur, String base, OpeningMigration m, boolean settled) {
        if (cur == null) {
            return BigDecimal.ONE;
        }
        BigDecimal rate;
        if (settled) {
            rate = l.exchangeRate();
        } else if (l.exchangeRate() != null && (l.exchangeRate().compareTo(MAX_RATE) > 0
                || l.exchangeRate().scale() > 20)) {
            one.problem("exchangeRate", "The rate cannot be right");
            return null;
        } else {
            try {
                rate = currency.resolveStated(cur, base, l.exchangeRate(), m.balanceDate(AccountingDay.zone(jdbc)),
                        "opening_balance").rate();
            } catch (ApiException e) {
                one.problem("exchangeRate", e.getMessage());
                return null;
            }
        }
        BigDecimal kept = rate.setScale(8, RoundingMode.HALF_UP);
        if (kept.signum() <= 0) {
            one.problem("exchangeRate", "The rate " + plain(rate) + " is too small");
            return null;
        }
        return kept;
    }

    // ------------------------------------------------------------------ VAT of an advance

    private VatInput vat(One one, LineInput l, String cur, OpeningMigration m) {
        VatInput v = l.vat();
        if (!CUSTOMER_ADVANCE.equals(l.area())) {
            if (v != null) {
                one.problem("vat", "Only an advance is asked about its VAT; the VAT of an old invoice stays in the old"
                        + " books");
            }
            return null;
        }
        if (v == null || v.status() == null) {
            one.problem("vat.status", "Say whether the VAT on this advance was already declared; \"I don't know\" is an"
                    + " answer too");
            return null;
        }
        if (!VAT_DECLARED.equals(v.status())) {
            if (v.taxId() != null || v.amount() != null || v.invoiceNumber() != null || v.month() != null) {
                one.problem("vat", "Tax, VAT amount, tax invoice and month are only asked when the VAT was declared");
            }
            return new VatInput(v.status(), null, null, null, null);
        }
        return declaredVat(one, l, v, cur, m);
    }

    private VatInput declaredVat(One one, LineInput l, VatInput v, String cur, OpeningMigration m) {
        if (!switches.declaredVat()) {
            one.problem("vat.status", "An advance whose VAT was already declared cannot be entered yet: this needs the"
                    + " written approval of a tax accountant. Choose \"I don't know\" to enter it now and decide"
                    + " later.");
            return null;
        }
        if (cur != null) {
            one.problem("vat.status", "An advance in " + cur + " whose VAT was already declared cannot be entered: how"
                    + " its VAT is converted needs the written approval of a tax accountant");
            return null;
        }
        Map<String, Object> tax = v.taxId() == null ? null : SqlRows.one(jdbc.sql("SELECT rate, name FROM \"Tax\" WHERE"
                + " id = ? AND \"organizationId\" = ? AND \"deletedAt\" IS NULL AND \"isActive\" AND type::text = 'vat'"
                + " AND NOT \"isGroup\" AND NOT \"reverseCharge\" AND rate > 0").params(v.taxId(), org()));
        if (tax == null) {
            one.problem("vat.taxId", "Choose the VAT rate the advance was taxed at");
        } else if (v.amount() == null || v.amount().signum() <= 0) {
            one.problem("vat.amount", "Enter the VAT that was declared");
        } else if (one.clean() && v.amount().compareTo(l.amount()) < 0 && v.amount().scale() <= 6) {
            BigDecimal rate = SqlRows.dec(tax, "rate");
            BigDecimal expected = l.amount().multiply(rate).divide(HUNDRED.add(rate), 2, RoundingMode.HALF_UP);
            if (expected.subtract(v.amount()).abs().compareTo(BigDecimal.ONE) > 0) {
                one.problem("vat.amount", "At " + plain(rate) + "% the VAT in " + readable(l.amount()) + " is "
                        + readable(expected) + ", not " + readable(v.amount()));
            }
        } else if (one.clean()) {
            one.problem("vat.amount", "The VAT cannot be right: check it");
        }
        String invoice = blankToNull(v.invoiceNumber());
        if (invoice == null) {
            one.problem("vat.invoiceNumber", "Enter the number of the old tax invoice");
        }
        YearMonth month = month(v.month());
        if (month == null) {
            one.problem("vat.month", "Enter the month the VAT was declared, as in 2026-10");
        } else if (month.isAfter(YearMonth.from(m.cutOffDate().minusDays(1)))) {
            one.problem("vat.month", month + " is not before the cut-off date " + m.cutOffDate());
        }
        return new VatInput(v.status(), v.taxId(), v.amount(), invoice, month == null ? null : month.toString());
    }

    private static YearMonth month(String value) {
        try {
            return value == null || value.isBlank() ? null : YearMonth.parse(value.trim());
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ the same balance twice

    /**
     * The customers asked for ({@code id}) and every record that was merged into one of them ({@code record}): a merge
     * leaves old balances with the record they were entered for.
     */
    static final String RECORDS = "WITH RECURSIVE records (id, record) AS (SELECT p.id, p.id FROM \"Partner\" p"
            + " WHERE p.\"organizationId\" = :org AND p.id = ANY(:ids::text[]) UNION SELECT r.id, p.id FROM \"Partner\""
            + " p JOIN records r ON p.\"mergedIntoPartnerId\" = r.record WHERE p.\"organizationId\" = :org) ";

    /** Old balances of these customers that stand already, whoever entered them. */
    private List<Standing> standing(List<String> partnerIds, String ownBatchId) {
        if (partnerIds.isEmpty()) {
            return List.of();
        }
        String[] ids = partnerIds.toArray(String[]::new);
        List<Standing> out = new ArrayList<>(jdbc.sql(RECORDS + "SELECT l.area, r.id AS customer, l.reference,"
                        + " l.amount, l.\"currencyCode\", b.number, l.\"addToExisting\" FROM records r"
                        + " JOIN \"OpeningBalanceLine\" l ON l.\"partnerId\" = r.record"
                        + " JOIN \"OpeningBalanceBatch\" b ON b.id = l.\"batchId\""
                        + " WHERE l.\"organizationId\" = :org AND l.status IN ('waiting', 'posted')"
                        + " AND l.\"batchId\" IS DISTINCT FROM :own::text ORDER BY b.number, l.\"lineNumber\"")
                .param("org", org()).param("ids", ids).param("own", ownBatchId)
                .query((rs, n) -> new Standing(rs.getString("area"), rs.getString("customer"),
                        rs.getString("reference"), rs.getBigDecimal("amount"), rs.getString("currencyCode"),
                        rs.getString("number"), rs.getBoolean("addToExisting"))).list());
        // The direct way, before the cut-off date was set: without a reference of its own it wrote "Opening balance …".
        out.addAll(jdbc.sql(RECORDS + "SELECT r.id AS customer, d.\"documentNumber\", d.reference, d.\"totalAmount\","
                        + " coalesce(d.\"currencyId\", :base) AS currency FROM records r JOIN \"Document\" d ON"
                        + " d.\"partnerId\" = r.record WHERE d.\"organizationId\" = :org AND d.\"sourceType\" ="
                        + " 'opening_balance' AND d.\"documentType\"::text = 'sales_invoice' AND d.status::text IN"
                        + " ('posted', 'paid') AND NOT EXISTS (SELECT 1 FROM \"OpeningBalanceLine\" l WHERE"
                        + " l.\"documentId\" = d.id) ORDER BY d.\"documentNumber\"")
                .param("base", posting.baseCurrency()).param("org", org()).param("ids", ids).query((rs, n) -> {
                    String reference = rs.getString("reference");
                    return new Standing(CUSTOMER_DEBT, rs.getString("customer"), reference == null
                            || reference.isBlank() || reference.startsWith("Opening balance") ? null : reference,
                            rs.getBigDecimal("totalAmount"), rs.getString("currency"), rs.getString("documentNumber"),
                            false);
                }).list());
        return out;
    }

    private static void duplicates(One one, Checked c, List<Checked> before, List<Standing> standing) {
        for (Checked b : before) {
            if (!b.area().equals(c.area()) || !c.partnerId().equals(b.partnerId())) {
                continue;
            }
            if (c.reference() != null && b.reference() != null && same(c.reference()).equals(same(b.reference()))) {
                one.problem("reference", "Line " + b.number() + " is the same " + noun(c) + " " + c.reference());
                return;
            }
            if ((c.reference() == null || b.reference() == null) && !c.addToExisting() && !b.addToExisting()) {
                one.problem("addToExisting", "Line " + b.number() + " has a balance of " + c.partnerName() + " too, and"
                        + " one of the two is a total. Tick \"add to the existing balance\" if they are not the same.");
                return;
            }
        }
        for (Standing s : standing) {
            if (!s.area().equals(c.area()) || !s.partnerId().equals(c.partnerId())) {
                continue;
            }
            if (c.reference() != null && !s.total() && same(c.reference()).equals(same(s.reference()))) {
                one.problem("reference", "The " + noun(c) + " " + c.reference() + " of " + c.partnerName()
                        + " was entered already, in " + s.source());
                return;
            }
        }
        // A line that was entered on top says so itself; it is no reason to doubt this one.
        standing.stream().filter(s -> s.area().equals(c.area()) && s.partnerId().equals(c.partnerId())
                && (c.reference() == null || s.total()) && !c.addToExisting() && !s.onTop()).findFirst()
                .ifPresent(s -> one.problem("addToExisting", c.partnerName() + " has an old " + (c.debt() ? "debt"
                        : "advance") + " already: " + readable(s.amount()) + " " + s.currency() + " in " + s.source()
                        + ". Tick \"add to the existing balance\" if this one comes on top."));
    }

    /** Say what the customer has already, also when nothing is wrong. */
    private static void existing(Checked c, List<Standing> standing, List<Finding> warnings, String base) {
        List<Standing> own = standing.stream().filter(s -> s.area().equals(c.area()) && s.partnerId().equals(
                c.partnerId())).toList();
        if (own.isEmpty()) {
            return;
        }
        Map<String, BigDecimal> totals = new LinkedHashMap<>();
        own.forEach(s -> totals.merge(s.currency() == null ? base : s.currency(), s.amount(), BigDecimal::add));
        List<String> parts = totals.entrySet().stream().map(t -> readable(t.getValue()) + " " + t.getKey())
                .toList();
        warnings.add(new Finding(c.number(), "partnerId", c.partnerName() + " has old " + (c.debt() ? "debts"
                : "advances") + " of " + String.join(" and ", parts) + " already (" + String.join(", ", own.stream()
                        .map(Standing::source).distinct().limit(5).toList()) + ")"));
    }

    private static String noun(Checked c) {
        return c.debt() ? "old invoice" : "old advance";
    }

    /**
     * An old number compared without spaces and unseen marks, in capitals and with one kind of dash. Nothing else is
     * left out: "1/23" and "12/3" are two invoices.
     */
    static String same(String reference) {
        return reference.toUpperCase(Locale.ROOT).replaceAll(UNSEEN, "").replaceAll("\\p{Pd}", "-");
    }

    private static String key(String area, String partnerId, String what) {
        return area + ":" + partnerId + ":" + what;
    }

    /** A text without anything unseen at its ends, or null when nothing is left. */
    private static String blankToNull(String v) {
        String text = v == null ? "" : v.replaceAll("^" + UNSEEN + "|" + UNSEEN + "$", "");
        return text.isEmpty() ? null : text;
    }

    private static String plain(BigDecimal v) {
        return JsNumbers.dec(v);
    }

    /** An amount somebody has to read and compare: 1,750,000. */
    private static String readable(BigDecimal v) {
        return new DecimalFormat("#,##0.######", DecimalFormatSymbols.getInstance(Locale.ENGLISH)).format(v);
    }
}
