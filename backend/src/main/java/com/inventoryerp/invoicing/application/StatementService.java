package com.inventoryerp.invoicing.application;

import com.inventoryerp.accounting.application.AccountingDay;
import com.inventoryerp.accounting.application.ApOpenItemsSql;
import com.inventoryerp.accounting.application.LedgerQueries;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.files.FilesService;
import com.inventoryerp.kernel.notifications.NotificationsService;
import com.inventoryerp.kernel.notifications.NotificationsService.Attachment;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.persistence.OpeningDocument;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Customer / supplier statements (ADR-S005), built from the GL: posted lines on the partner's AR (or AP) control
 * accounts that carry the partner, with the balance brought forward, a running balance and the closing balance,
 * plus aging of the partner's open documents. Rendered as JSON, A4 PDF, or e-mailed as a PDF attachment.
 *
 * <p>An old balance entered in the period (ADR-S108) is no new invoice: it is part of the balance brought forward, and
 * the old invoices behind it are listed there ({@code oldBalances}, only when there are any).
 */
@Service
public class StatementService {

    private static final java.util.regex.Pattern FILE_ID = java.util.regex.Pattern.compile("/files/([0-9a-fA-F-]{36})/");
    private static final long MAX_LOGO_BYTES = 5L * 1024 * 1024;

    private final JdbcClient jdbc;
    private final NotificationsService notifications;
    private final FilesService files;

    public StatementService(JdbcClient jdbc, NotificationsService notifications, FilesService files) {
        this.jdbc = jdbc;
        this.notifications = notifications;
        this.files = files;
    }

    private static String org() {
        return TenantContext.organizationId();
    }

    static String plain(BigDecimal v) {
        return PostingService.plain(v.setScale(2, RoundingMode.HALF_UP));
    }

    /** {@code side}: {@code ar} (customer, debit-normal) or {@code ap} (supplier, credit-normal). */
    @Transactional(readOnly = true)
    public Map<String, Object> statement(String side, String partnerId, String fromRaw, String toRaw) {
        boolean ar = "ar".equals(side);
        Map<String, Object> partner = SqlRows.one(jdbc.sql("SELECT id, code, name, email, phone, \"taxNumber\","
                + " \"receivableAccountId\", \"payableAccountId\" FROM \"Partner\" WHERE id = ? AND \"organizationId\" = ?")
                .params(partnerId, org()));
        if (partner == null) {
            throw ApiException.notFound("Partner not found");
        }
        Instant from = LedgerQueries.date(fromRaw, AccountingDay.zone(jdbc));
        Instant to = LedgerQueries.dateEnd(toRaw, AccountingDay.zone(jdbc));
        Object own = partner.get(ar ? "receivableAccountId" : "payableAccountId");
        List<String> accounts = jdbc.sql("SELECT id FROM \"Account\" WHERE \"organizationId\" = ? AND"
                        + " (\"controlAccountType\"::text = ? OR id = ?)")
                .params(org(), side, own == null ? "" : own).query(String.class).list();
        List<String> control = accounts.isEmpty() ? List.of("") : accounts;
        String base = " FROM \"JournalLine\" l JOIN \"JournalEntry\" e ON e.id = l.\"journalEntryId\" WHERE"
                + " l.\"organizationId\" = :org AND l.\"partnerId\" = :partner AND l.\"accountId\" IN (:accounts)"
                + " AND e.status::text IN ('posted', 'reversed')";
        BigDecimal opening = BigDecimal.ZERO;
        if (from != null) {
            Map<String, Object> o = SqlRows.one(jdbc.sql("SELECT COALESCE(sum(l.\"baseDebit\"), 0) AS d,"
                            + " COALESCE(sum(l.\"baseCredit\"), 0) AS c" + base + " AND e.\"postingDate\" < :from")
                    .param("org", org()).param("partner", partnerId).param("accounts", control)
                    .param("from", SqlRows.ts(from)));
            opening = signed(ar, SqlRows.dec(o, "d"), SqlRows.dec(o, "c"));
        }
        String period = (from == null ? "" : " AND e.\"postingDate\" >= :from") + (to == null ? ""
                : " AND e.\"postingDate\" <= :to");
        java.util.function.Function<String, JdbcClient.StatementSpec> read = q -> {
            JdbcClient.StatementSpec s = jdbc.sql(q).param("org", org()).param("partner", partnerId)
                    .param("accounts", control);
            s = from == null ? s : s.param("from", SqlRows.ts(from));
            return to == null ? s : s.param("to", SqlRows.ts(to));
        };
        OldBalances old = oldBalances(ar, read, base + period);
        opening = opening.add(old.total());
        StringBuilder sql = new StringBuilder("SELECT e.id AS \"entryId\", e.\"entryNumber\", e.\"postingDate\","
                + " e.description AS \"entryDescription\", e.\"sourceType\", e.\"sourceId\", l.description,"
                + " l.\"baseDebit\" AS debit, l.\"baseCredit\" AS credit, coalesce(d.\"documentNumber\","
                + " x.\"expenseCode\") AS \"documentNumber\", coalesce(d.\"dueDate\", CASE WHEN e.\"sourceType\" ="
                + " 'expense_accrual' THEN x.\"dueDate\" END) AS \"dueDate\", " + OpeningDocument.oldNumber("d")
                + " AS \"oldNumber\"" + base
                // Wave D1: an expense's accrual and payments carry the expense code, as a bill's lines its number
                .replace("WHERE", "LEFT JOIN \"Document\" d ON d.id = e.\"sourceId\" LEFT JOIN \"Expense\" x ON x.id ="
                        + " e.\"sourceId\" AND e.\"sourceType\" IN ('expense_accrual', 'expense_payment') WHERE"));
        sql.append(LedgerQueries.MOVEMENTS).append(period)
                .append(" ORDER BY e.\"postingDate\", e.\"createdAt\", l.\"lineNumber\"");
        BigDecimal running = opening;
        BigDecimal totalDebit = BigDecimal.ZERO;
        BigDecimal totalCredit = BigDecimal.ZERO;
        List<Map<String, Object>> lines = new ArrayList<>();
        for (Map<String, Object> r : SqlRows.list(read.apply(sql.toString()))) {
            BigDecimal d = SqlRows.dec(r, "debit");
            BigDecimal c = SqlRows.dec(r, "credit");
            running = running.add(signed(ar, d, c));
            totalDebit = totalDebit.add(d);
            totalCredit = totalCredit.add(c);
            Object ref = r.get("documentNumber") != null ? r.get("documentNumber") : r.get("entryNumber");
            Object desc = r.get("description") != null ? r.get("description") : r.get("entryDescription");
            Map<String, Object> line = Obj.of("date", r.get("postingDate"), "entryId", r.get("entryId"), "entryNumber",
                    r.get("entryNumber"), "reference", ref, "type", typeOf((String) r.get("sourceType")),
                    "description", desc, "dueDate", r.get("dueDate"), "debit", plain(d), "credit", plain(c),
                    "balance", plain(running));
            if (r.get("oldNumber") != null) {
                line.put("oldNumber", r.get("oldNumber"));
            }
            lines.add(line);
        }
        Map<String, Object> aging = aging(ar, partnerId, to != null ? to : Instant.now());
        Map<String, Object> org = SqlRows.one(jdbc.sql("SELECT name, \"currencyCode\", \"receiptHeader\" FROM"
                + " \"Organization\" WHERE id = ?").param(org()));
        Map<String, Object> out = Obj.of("side", side, "partner", Obj.of("id", partner.get("id"), "code",
                        partner.get("code"), "name", partner.get("name"), "email", partner.get("email"), "phone",
                        partner.get("phone"), "taxNumber", partner.get("taxNumber"), "address", address(partnerId, ar)),
                "organization", org, "currency", org == null ? null : org.get("currencyCode"), "statementDate",
                Instant.now(), "from", fromRaw, "to", toRaw, "openingBalance", plain(opening),
                "totalDebit", plain(totalDebit), "totalCredit", plain(totalCredit), "closingBalance", plain(running),
                "lines", lines, "aging", aging);
        old.addTo(out);
        if (ar) {
            Deposits deposits = deposits(partnerId, from, to);
            out.put("deposits", deposits.json());
            out.put("netBalance", plain(running.subtract(deposits.closing())));
        }
        return out;
    }

    /** Old balances entered in a period: what they add to its opening balance, and one line per old invoice or bill. */
    public record OldBalances(BigDecimal total, List<Map<String, Object>> lines) {

        /** Adds {@code oldBalances} to a statement, only when there are any. */
        public void addTo(Map<String, Object> statement) {
            if (!lines.isEmpty()) {
                statement.put("oldBalances", Obj.of("total", plain(total), "lines", lines));
            }
        }
    }

    /**
     * The old balances among the lines {@code from} selects ({@code FROM … WHERE …} over line {@code l} and entry
     * {@code e}, bound by {@code read}), in the order they were entered. One that was reversed in the same period is
     * gone; one reversed later shows as a deduction in that later period.
     */
    public static OldBalances oldBalances(boolean ar,
            java.util.function.Function<String, JdbcClient.StatementSpec> read, String from) {
        Map<Object, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map<String, Object> r : SqlRows.list(read.apply("SELECT e.id AS \"entryId\", e.\"entryNumber\","
                + " e.\"postingDate\", coalesce(l.description, e.description) AS description, l.\"baseDebit\" AS debit,"
                + " l.\"baseCredit\" AS credit, coalesce(o.\"sourceId\", e.\"sourceId\", e.id) AS source,"
                + " d.\"documentNumber\", d.\"dueDate\", " + OpeningDocument.oldNumber("d") + " AS \"oldNumber\", "
                + OpeningDocument.oldDate("d") + " AS \"oldDate\"" + from.replace("WHERE",
                "LEFT JOIN \"JournalEntry\" o ON"
                + " o.id = e.\"reversalOfId\" LEFT JOIN \"Document\" d ON d.id = coalesce(o.\"sourceId\","
                + " e.\"sourceId\") WHERE") + LedgerQueries.OLD_BALANCES
                + " ORDER BY e.\"postingDate\", e.\"createdAt\", l.\"lineNumber\""))) {
            Map<String, Object> row = out.computeIfAbsent(r.get("source"), k -> Obj.of("date", r.get("postingDate"),
                    "entryId", r.get("entryId"), "entryNumber", r.get("entryNumber"), "reference",
                    r.get("documentNumber") != null ? r.get("documentNumber") : r.get("entryNumber"), "description",
                    r.get("description"), "oldNumber", r.get("oldNumber"), "oldDate", r.get("oldDate"), "dueDate",
                    r.get("dueDate"), "amount", BigDecimal.ZERO));
            row.put("amount", SqlRows.dec(row, "amount").add(signed(ar, SqlRows.dec(r, "debit"),
                    SqlRows.dec(r, "credit"))));
        }
        List<Map<String, Object>> lines = out.values().stream().filter(r -> SqlRows.dec(r, "amount").signum() != 0)
                .toList();
        BigDecimal total = lines.stream().map(r -> SqlRows.dec(r, "amount")).reduce(BigDecimal.ZERO, BigDecimal::add);
        lines.forEach(r -> r.put("amount", plain(SqlRows.dec(r, "amount"))));
        return new OldBalances(total, lines);
    }

    /**
     * Deposit section of a customer statement: what was held on account at both ends of the period and why. {@code old}
     * are the advances from other books entered in the period: held from the start, not received in it.
     */
    private record Deposits(BigDecimal opening, BigDecimal closing, BigDecimal received, BigDecimal used,
            List<Map<String, Object>> lines, List<Map<String, Object>> old) {
        Map<String, Object> json() {
            Map<String, Object> m = Obj.of("openingBalance", plain(opening), "totalReceived", plain(received),
                    "totalUsed", plain(used), "closingBalance", plain(closing), "lines", lines);
            if (!old.isEmpty()) {
                m.put("oldBalances", old);
            }
            return m;
        }
    }

    /** " (USD 1,000.00 @ 3700)" for a foreign deposit, else "". */
    private static String fxNote(Map<String, Object> d, BigDecimal foreignAmount) {
        Object c = d.get("currencyCode");
        if (c == null || c.toString().isBlank()) {
            return "";
        }
        return " (" + c + " " + new java.text.DecimalFormat("#,##0.00", java.text.DecimalFormatSymbols.getInstance(
                java.util.Locale.US)).format(foreignAmount) + " @ " + SqlRows.dec(d, "exchangeRate").stripTrailingZeros()
                        .toPlainString() + ")";
    }

    private record Movement(Instant at, int order, String reference, String description, BigDecimal received,
            BigDecimal used, boolean old) {

        Movement(Instant at, int order, String reference, String description, BigDecimal received, BigDecimal used) {
            this(at, order, reference, description, received, used, false);
        }
    }

    /**
     * Customer deposits / advances from the deposit subledger ({@code CustomerDeposit}, {@code DepositApplication}).
     * They sit on the customer-deposit liability, not on AR, so they never appear among the AR lines: a receipt adds
     * to the amount held, an application to an invoice or a refund uses it, and a reversed application gives it back.
     * Void deposits are left out (their receipt was reversed). Receipts are dated by their received day in the
     * organization's time zone; applications, refunds and reversals by when they happened. An advance from other books
     * was not received here: it is held from the start of the period it was entered in.
     */
    private Deposits deposits(String partnerId, Instant from, Instant to) {
        java.time.ZoneId zone = AccountingDay.zone(jdbc);
        List<Movement> moves = new ArrayList<>();
        for (Map<String, Object> d : SqlRows.list(jdbc.sql("SELECT number, \"receivedDate\", amount, source, reference,"
                + " \"currencyCode\", \"exchangeRate\", round(amount * \"exchangeRate\", 6) AS \"baseAmount\" FROM \"CustomerDeposit\" WHERE \"organizationId\" = ? AND \"partnerId\" = ? AND status <> 'void'")
                .params(org(), partnerId))) {
            Object day = d.get("receivedDate");
            java.time.LocalDate date = day instanceof java.time.LocalDate l ? l : BusinessZone.date(String.valueOf(day));
            boolean old = OpeningBalanceService.SOURCE.equals(d.get("source"));
            String what = switch (String.valueOf(d.get("source"))) {
                case OpeningBalanceService.SOURCE -> "Advance from the old books " + (d.get("reference") == null ? ""
                        : d.get("reference"));
                case "down_payment_invoice" -> "Down payment invoice " + (d.get("reference") == null ? "" : d.get(
                        "reference"));
                default -> "Advance received";
            };
            moves.add(new Movement(AccountingDay.start(date, zone), 0, (String) d.get("number"), what.strip()
                    + fxNote(d, SqlRows.dec(d, "amount")), SqlRows.dec(d, "baseAmount"), BigDecimal.ZERO, old));
        }
        for (Map<String, Object> a : SqlRows.list(jdbc.sql("SELECT a.kind, a.amount, a.\"createdAt\", a.\"reversedAt\","
                + " d.number, doc.\"documentNumber\", d.\"currencyCode\", d.\"exchangeRate\" FROM \"DepositApplication\" a JOIN \"CustomerDeposit\" d ON d.id ="
                + " a.\"depositId\" LEFT JOIN \"Document\" doc ON doc.id = a.\"documentId\" WHERE a.\"organizationId\" = ?"
                + " AND d.\"partnerId\" = ? AND d.status <> 'void'").params(org(), partnerId))) {
            // functional value at the deposit's own rate (ADR-S080: an advance is never revalued)
            BigDecimal foreignAmount = SqlRows.dec(a, "amount");
            BigDecimal amount = foreignAmount.multiply(SqlRows.dec(a, "exchangeRate")).setScale(6, RoundingMode.HALF_UP);
            String note = fxNote(a, foreignAmount);
            String number = (String) a.get("number");
            if ("refund".equals(a.get("kind"))) {
                moves.add(new Movement((Instant) a.get("createdAt"), 1, number, "Refunded to customer" + note,
                        BigDecimal.ZERO, amount));
                continue;
            }
            String invoice = a.get("documentNumber") == null ? "invoice" : "invoice " + a.get("documentNumber");
            moves.add(new Movement((Instant) a.get("createdAt"), 1, number, "Applied to " + invoice + note,
                    BigDecimal.ZERO, amount));
            if (a.get("reversedAt") instanceof Instant back) {
                moves.add(new Movement(back, 2, number, "Application to " + invoice + " reversed" + note, amount,
                        BigDecimal.ZERO));
            }
        }
        moves.removeIf(m -> to != null && m.at().isAfter(to));
        moves.sort(java.util.Comparator.comparing(Movement::at).thenComparingInt(Movement::order));
        BigDecimal opening = BigDecimal.ZERO;
        List<Movement> period = new ArrayList<>();
        List<Map<String, Object>> old = new ArrayList<>();
        for (Movement m : moves) {
            boolean before = from != null && m.at().isBefore(from);
            if (before || m.old()) {
                opening = opening.add(m.received().subtract(m.used()));
            } else {
                period.add(m);
            }
            if (m.old() && !before) {
                old.add(Obj.of("date", m.at(), "reference", m.reference(), "description", m.description(), "amount",
                        plain(m.received())));
            }
        }
        BigDecimal received = BigDecimal.ZERO;
        BigDecimal used = BigDecimal.ZERO;
        BigDecimal running = opening;
        List<Map<String, Object>> lines = new ArrayList<>();
        for (Movement m : period) {
            running = running.add(m.received().subtract(m.used()));
            received = received.add(m.received());
            used = used.add(m.used());
            lines.add(Obj.of("date", m.at(), "reference", m.reference(), "description", m.description(), "received",
                    plain(m.received()), "used", plain(m.used()), "balance", plain(running)));
        }
        return new Deposits(opening, running, received, used, lines, old);
    }

    /** What an open document {@code d} from other books adds to its row. */
    private static final String OLD_COLUMNS = ", " + OpeningDocument.is("d") + " AS old, "
            + OpeningDocument.oldNumber("d") + " AS \"oldNumber\", " + OpeningDocument.oldDate("d") + " AS \"oldDate\"";

    private static BigDecimal signed(boolean ar, BigDecimal debit, BigDecimal credit) {
        return ar ? debit.subtract(credit) : credit.subtract(debit);
    }

    private static String typeOf(String sourceType) {
        if (sourceType == null) {
            return "journal";
        }
        String s = sourceType.toLowerCase();
        if (s.contains("credit")) {
            return "credit_note";
        }
        if (s.contains("debit_note")) {
            return "debit_note";
        }
        if (s.contains("payment") || s.contains("receipt")) {
            return "payment";
        }
        if (s.contains("bill")) {
            return "bill";
        }
        if (s.contains("invoice") || s.contains("pos")) {
            return "invoice";
        }
        return s;
    }

    /**
     * Open documents bucketed by days past due ({@code current}, 1-30, 31-60, 61-90, 90+). A supplier's open items use
     * the one AP measure ({@link ApOpenItemsSql}, STMT-1): open bills at their carrying rate plus receipts not billed
     * yet and unpaid credit expenses (Wave D1), less unapplied payments ({@code unapplied}), so {@code totalOpen}
     * equals the supplier's AP aging row. A balance from other books keeps the number and date of the old invoice, and
     * without a due date it is never overdue.
     */
    private Map<String, Object> aging(boolean ar, String partnerId, Instant asOf) {
        List<Map<String, Object>> open = new ArrayList<>();
        BigDecimal unapplied = BigDecimal.ZERO;
        if (ar) {
            open.addAll(SqlRows.list(jdbc.sql("SELECT d.\"documentNumber\", d.\"issueDate\", d.\"dueDate\","
                    + " d.\"totalAmount\", d.\"amountResidual\"" + OLD_COLUMNS + " FROM \"Document\" d WHERE"
                    + " d.\"organizationId\" = ? AND d.\"partnerId\" = ? AND d.\"documentType\"::text ="
                    + " 'sales_invoice' AND d.status::text IN ('posted', 'paid') AND d.\"amountResidual\" > 0"
                    + " ORDER BY d.\"dueDate\" NULLS LAST")
                    .params(org(), partnerId)));
        } else {
            open.addAll(SqlRows.list(jdbc.sql("SELECT d.\"documentNumber\", b.\"issueDate\", b.\"dueDate\","
                    + " round(d.\"totalAmount\" * b.rate, 2) AS \"totalAmount\", b.base AS \"amountResidual\""
                    + OLD_COLUMNS + " FROM ("
                    + ApOpenItemsSql.OPEN_BILLS + ") b JOIN \"Document\" d ON d.id = b.id WHERE b.\"partnerId\" = ?"
                    + " ORDER BY b.\"dueDate\" NULLS LAST").params(org(), partnerId)));
            open.addAll(SqlRows.list(jdbc.sql("SELECT v.\"orderNumber\" || ' (received, not billed)' AS"
                    + " \"documentNumber\", v.\"issueDate\", v.\"dueDate\", round(v.\"amountResidual\" * v.rate, 2) AS"
                    + " \"totalAmount\", round(v.\"amountResidual\" * v.rate, 2) AS \"amountResidual\" FROM ("
                    + ApOpenItemsSql.RECEIPT_VOUCHER_PAYABLES + ") v WHERE v.\"partnerId\" = ?")
                    .params(org(), org(), partnerId)));
            // Wave D1: the unpaid part of the supplier's credit expenses, in base currency as the bills
            open.addAll(SqlRows.list(jdbc.sql("SELECT x.number AS \"documentNumber\", x.\"issueDate\", x.\"dueDate\","
                    + " round(x.total * x.rate, 2) AS \"totalAmount\", x.base AS \"amountResidual\" FROM ("
                    + ApOpenItemsSql.OPEN_EXPENSE_PAYABLES + ") x WHERE x.\"partnerId\" = ? ORDER BY x.\"dueDate\""
                    + " NULLS LAST").params(org(), partnerId)));
            unapplied = jdbc.sql("SELECT COALESCE(sum(u.base), 0) FROM (" + ApOpenItemsSql.UNAPPLIED_SUPPLIER_PAYMENTS
                    + ") u WHERE u.\"partnerId\" = ?").params(org(), partnerId).query(BigDecimal.class).single();
        }
        if (ar) {
            open.addAll(SqlRows.list(jdbc.sql("SELECT \"invoiceNumber\" AS \"documentNumber\", \"issueDate\","
                    + " \"dueDate\", \"totalAmount\", \"amountResidual\" FROM \"Invoice\" WHERE \"organizationId\" = ? AND"
                    + " \"partnerId\" = ? AND status::text IN ('posted', 'paid') AND \"amountResidual\" > 0")
                    .params(org(), partnerId)));
        }
        Map<String, BigDecimal> buckets = new LinkedHashMap<>();
        for (String b : List.of("current", "d1_30", "d31_60", "d61_90", "d90_plus")) {
            buckets.put(b, BigDecimal.ZERO);
        }
        BigDecimal total = BigDecimal.ZERO;
        List<Map<String, Object>> docs = new ArrayList<>();
        for (Map<String, Object> d : open) {
            Instant due = (Instant) (d.get("dueDate") != null || Boolean.TRUE.equals(d.get("old")) ? d.get("dueDate")
                    : d.get("issueDate"));
            long days = due == null ? 0 : BusinessZone.daysBetween(due, asOf);
            String bucket = days <= 0 ? "current" : days <= 30 ? "d1_30" : days <= 60 ? "d31_60" : days <= 90
                    ? "d61_90" : "d90_plus";
            BigDecimal residual = SqlRows.dec(d, "amountResidual");
            buckets.merge(bucket, residual, BigDecimal::add);
            total = total.add(residual);
            Map<String, Object> doc = Obj.of("documentNumber", d.get("documentNumber"), "issueDate", d.get("issueDate"),
                    "dueDate", d.get("dueDate"), "total", plain(SqlRows.dec(d, "totalAmount")), "residual",
                    plain(residual), "daysOverdue", Math.max(0, days), "bucket", bucket);
            for (String k : List.of("oldNumber", "oldDate")) {
                if (d.get(k) != null) {
                    doc.put(k, d.get(k));
                }
            }
            docs.add(doc);
        }
        Map<String, Object> b = new LinkedHashMap<>();
        buckets.forEach((k, v) -> b.put(k, plain(v)));
        Map<String, Object> out = Obj.of("asOf", asOf, "buckets", b, "totalOpen", plain(total.subtract(unapplied)),
                "documents", docs);
        if (!ar) {
            out.put("unapplied", plain(unapplied));
        }
        return out;
    }

    // ------------------------------------------------------------------ PDF + e-mail

    /** A4 statement PDF. */
    @Transactional(readOnly = true)
    public byte[] pdf(String side, String partnerId, String from, String to) {
        return render(statement(side, partnerId, from, to));
    }

    /**
     * E-mail the statement PDF to {@code to} (default: the partner's e-mail). A customer is asked to settle the amount
     * due; a supplier is asked to send whatever our books do not show.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> email(String side, String partnerId, String from, String to, String recipient,
            String message) {
        Map<String, Object> st = statement(side, partnerId, from, to);
        @SuppressWarnings("unchecked")
        Map<String, Object> partner = (Map<String, Object>) st.get("partner");
        String address = recipient != null && !recipient.isBlank() ? recipient.trim() : (String) partner.get("email");
        if (address == null || address.isBlank()) {
            throw ApiException.badRequest("Partner has no email on file. Add one in Partners or pass \"to\".");
        }
        String company = companyName(st);
        String currency = st.get("currency") == null ? "" : st.get("currency") + " ";
        String subject = "Statement of account — " + company;
        String intro = "ar".equals(side)
                ? "Please find attached your statement of account. Amount due: " + currency
                        + StatementPdf.money(st.containsKey("netBalance") ? st.get("netBalance") : st.get("closingBalance"))
                        + "."
                : "Please find attached the statement of your account with us. Balance per our records: " + currency
                        + StatementPdf.money(st.get("closingBalance"))
                        + ". Please send us any invoice or credit note that is not shown.";
        String body = (message != null && !message.isBlank() ? message.trim() + "\n\n" : "")
                + "Dear " + partner.get("name") + ",\n\n" + intro + "\n\n" + company;
        String file = "statement-" + String.valueOf(partner.get("name")).replaceAll("[^A-Za-z0-9._-]+", "-") + ".pdf";
        boolean sent = notifications.sendExternalEmail(address, subject, body,
                new Attachment(file, "application/pdf", render(st)));
        return Obj.of("ok", true, "sentTo", address, "delivered", sent, "message",
                sent ? "Statement emailed to " + address : "Email transport not configured; message logged");
    }

    static String companyName(Map<String, Object> st) {
        @SuppressWarnings("unchecked")
        Map<String, Object> org = (Map<String, Object>) st.get("organization");
        if (org == null) {
            return "ERP";
        }
        Object header = org.get("receiptHeader");
        if (header instanceof tools.jackson.databind.JsonNode n && n.hasNonNull("businessName")
                && !n.get("businessName").asString().isBlank()) {
            return n.get("businessName").asString();
        }
        return String.valueOf(org.get("name"));
    }

    /** Render through {@link StatementPdf} with the organization's letterhead and logo. */
    private byte[] render(Map<String, Object> st) {
        Map<String, Object> o = SqlRows.one(jdbc.sql("SELECT settings->>'logoUrl' AS \"logoUrl\","
                + " COALESCE(NULLIF(settings->>'address', ''), \"receiptHeader\"->>'addressLine1') AS a1,"
                + " \"receiptHeader\"->>'addressLine2' AS a2,"
                + " COALESCE(NULLIF(settings->>'phone', ''), \"receiptHeader\"->>'phone') AS phone,"
                + " settings->>'email' AS email, COALESCE(NULLIF(settings->>'taxNumber', ''),"
                + " NULLIF(settings->>'tin', ''), \"receiptHeader\"->>'taxId') AS \"taxId\" FROM \"Organization\""
                + " WHERE id = ?").param(org()));
        List<String> contact = new ArrayList<>();
        byte[] logo = null;
        if (o != null) {
            addLine(contact, "", o.get("a1"));
            addLine(contact, "", o.get("a2"));
            addLine(contact, "Tel: ", o.get("phone"));
            addLine(contact, "", o.get("email"));
            addLine(contact, "TIN: ", o.get("taxId"));
            logo = logo((String) o.get("logoUrl"));
        }
        return StatementPdf.render(st, companyName(st), contact, logo, AccountingDay.zone(jdbc));
    }

    private static void addLine(List<String> lines, String prefix, Object value) {
        if (value != null && !String.valueOf(value).isBlank()) {
            lines.add(prefix + String.valueOf(value).trim());
        }
    }

    /** Bytes of the organization logo (a file of this org referenced by its signed URL), or {@code null}. */
    private byte[] logo(String logoUrl) {
        java.util.regex.Matcher m = FILE_ID.matcher(logoUrl == null ? "" : logoUrl);
        if (!m.find()) {
            return null;
        }
        try {
            FilesService.FileMeta meta = files.meta(m.group(1));
            if (meta == null || meta.byteSize() > MAX_LOGO_BYTES) {
                return null;
            }
            try (java.io.InputStream in = files.open(meta)) {
                return in.readNBytes((int) MAX_LOGO_BYTES);
            }
        } catch (java.io.IOException | RuntimeException e) {
            return null; // the statement still renders without a logo
        }
    }

    /** The partner's address for the statement: primary (billing first for a customer) as one line, or null. */
    private String address(String partnerId, boolean ar) {
        Map<String, Object> a = SqlRows.one(jdbc.sql("SELECT line1, line2, city, state, \"postalCode\", country FROM"
                + " \"Address\" WHERE \"organizationId\" = ? AND \"partnerId\" = ? AND \"deletedAt\" IS NULL ORDER BY"
                + " \"isPrimary\" DESC, (type::text = ?) DESC, \"createdAt\" LIMIT 1").params(org(), partnerId,
                        ar ? "billing" : "office"));
        if (a == null) {
            return null;
        }
        List<String> parts = new ArrayList<>();
        for (String k : List.of("line1", "line2", "city", "state", "postalCode", "country")) {
            addLine(parts, "", a.get(k));
        }
        return parts.isEmpty() ? null : String.join(", ", parts);
    }
}
