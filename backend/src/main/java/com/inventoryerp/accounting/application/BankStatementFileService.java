package com.inventoryerp.accounting.application;

import com.inventoryerp.accounting.application.BankReconciliationService.StatementLine;
import com.inventoryerp.accounting.application.BankStatementParser.Parsed;
import com.inventoryerp.accounting.application.BankStatementParser.ParsedLine;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Imports a bank statement file (INT-3) through {@link BankReconciliationService#importStatement}. A line without a
 * bank reference gets a stable one from its date, amount, text and occurrence in the file, so importing the same file
 * twice adds nothing while two identical charges on one day both stay.
 */
@Service
public class BankStatementFileService {

    private static final int MAX_WARNINGS = 50;

    private final JdbcClient jdbc;
    private final BankReconciliationService reconciliation;

    public BankStatementFileService(JdbcClient jdbc, BankReconciliationService reconciliation) {
        this.jdbc = jdbc;
        this.reconciliation = reconciliation;
    }

    /** {@code dryRun} parses and reports without writing. */
    @Transactional
    public Map<String, Object> importFile(String bankAccountId, String currencyCode, String format, boolean dryRun,
            byte[] content) {
        String org = TenantContext.organizationId();
        // Wave C (C2, audit P1-4): statement lines, their locks and matching are keyed on the bank's GL account (as the
        // reconciliation screen and BankReconciliationService use). The Money → Bank import page sends a BankAccount
        // row id: it is resolved to that bank's GL account here; a GL bank / cash account id is accepted as it is.
        String glAccountId = jdbc.sql("SELECT \"accountId\" FROM \"BankAccount\" WHERE id = ? AND \"organizationId\" = ?"
                + " AND \"deletedAt\" IS NULL").params(bankAccountId, org).query(String.class).optional().orElse(null);
        if (glAccountId == null) {
            long gl = jdbc.sql("SELECT count(*) FROM \"Account\" a JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\""
                    + " WHERE a.id = ? AND a.\"organizationId\" = ? AND a.\"deletedAt\" IS NULL AND (c.\"isCashEquivalent\""
                    + " OR c.\"allowReconciliation\")").params(bankAccountId, org).query(Long.class).single();
            if (gl == 0) {
                throw ApiException.notFound("Bank account not found");
            }
            glAccountId = bankAccountId;
        }
        // a foreign-currency bank account's statement is in its own currency (R-8), else the company's
        ForeignCash.Denomination foreign = ForeignCash.of(jdbc, org, glAccountId);
        String currency = currencyCode != null && !currencyCode.isBlank() ? currencyCode
                : foreign != null ? foreign.currency()
                : jdbc.sql("SELECT \"currencyCode\" FROM \"Organization\" WHERE id = ?").param(org)
                        .query(String.class).single();
        Parsed parsed = BankStatementParser.parse(content, format);
        for (String stated : parsed.currencies()) {
            if (!stated.equalsIgnoreCase(currency)) {
                throw ApiException.badRequest("The statement file is in " + stated + ", but the lines would be imported in "
                        + currency + ". Choose the bank account this statement belongs to.");
            }
        }
        List<String> warnings = warnings(org, bankAccountId, glAccountId, parsed);
        BigDecimal in = BigDecimal.ZERO;
        BigDecimal out = BigDecimal.ZERO;
        Map<String, Integer> seen = new HashMap<>();
        List<StatementLine> lines = new ArrayList<>();
        for (ParsedLine l : parsed.lines()) {
            if (l.amount().signum() >= 0) {
                in = in.add(l.amount());
            } else {
                out = out.add(l.amount());
            }
            String base = l.date() + "|" + l.amount().stripTrailingZeros().toPlainString() + "|" + l.description();
            int occurrence = seen.merge(base, 1, Integer::sum);
            String reference = l.reference() != null ? l.reference() : "H" + hash(base + "|" + occurrence);
            if (l.reference() != null) {
                // some banks give the other side's account number as reference: two equal payments to it on one day are two
                int same = seen.merge("ref|" + l.reference() + "|" + l.date() + "|"
                        + l.amount().stripTrailingZeros().toPlainString(), 1, Integer::sum);
                reference = same == 1 ? reference : reference + " #" + same;
            }
            lines.add(new StatementLine(l.date().toString(), reference, l.description(), l.amount(), currency));
        }
        Map<String, Object> result = Obj.of("format", parsed.format(), "lines", lines.size(), "moneyIn", in,
                "moneyOut", out, "warnings", warnings, "dryRun", dryRun);
        if (dryRun) {
            result.put("preview", lines.stream().limit(50).toList());
            return result;
        }
        result.putAll(reconciliation.importStatement(glAccountId, lines, currency));
        result.put("bankAccountId", glAccountId);
        return result;
    }

    /** The parser's warnings, the first ones only, and one when the file is about another account number. */
    private List<String> warnings(String org, String bankAccountId, String glAccountId, Parsed parsed) {
        List<String> out = new ArrayList<>();
        String number = jdbc.sql("SELECT \"accountNumber\" FROM \"BankAccount\" WHERE \"organizationId\" = ? AND"
                + " \"deletedAt\" IS NULL AND (id = ? OR \"accountId\" = ?) AND coalesce(\"accountNumber\", '') <> '' ORDER BY"
                + " id = ? DESC LIMIT 1").params(org, bankAccountId, glAccountId, bankAccountId).query(String.class)
                .optional().orElse(null);
        String own = digits(number);
        for (String stated : parsed.accounts()) {
            String theirs = digits(stated);
            if (own.length() >= 4 && theirs.length() >= 4 && !theirs.contains(own) && !own.contains(theirs)) {
                out.add("The file is about an account ending in " + theirs.substring(theirs.length() - 4)
                        + ", but the chosen account ends in " + own.substring(own.length() - 4)
                        + ". Check that this is the right bank account.");
            }
        }
        List<String> found = parsed.warnings();
        out.addAll(found.subList(0, Math.min(MAX_WARNINGS, found.size())));
        if (found.size() > MAX_WARNINGS) {
            // the checks of the whole file stand at the end
            out.add("… and " + (found.size() - MAX_WARNINGS) + " more. The last one: " + found.getLast());
        }
        return out;
    }

    private static String digits(String s) {
        return s == null ? "" : s.replaceAll("\\D", "");
    }

    private static String hash(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d).substring(0, 24);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
