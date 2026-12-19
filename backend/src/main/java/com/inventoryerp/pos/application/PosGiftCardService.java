package com.inventoryerp.pos.application;

import static com.inventoryerp.pos.application.PosSql.org;
import static com.inventoryerp.pos.application.PosSql.user;

import com.inventoryerp.accounting.application.AccountDeterminationService;
import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.accounting.application.CashSessionService;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.accounting.application.TenderAccount;
import com.inventoryerp.kernel.approvals.SegregationOfDutiesService;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * R-series (docs/spec/pos-retail.md "Gift cards"): prepaid cards sold at the till and spent as a {@code gift_card}
 * tender.
 *
 * <p>Selling a card is not revenue: the money taken (cash into the drawer as a pay-in, or card / mobile money) is owed
 * to the holder on the "Gift Cards Outstanding" liability (code 2195, mapping {@code gift_card}). Spending it is a
 * payment through that liability (Dr liability / Cr receivable); refunding a sale paid by card puts the money back on
 * the same card. The card row holds the balance, locked on every change; the ledger explains each change.
 */
@Service
public class PosGiftCardService {

    static final String ACCOUNT_CODE = "2195";
    static final String ACCOUNT_NAME = "Gift Cards Outstanding";
    static final String ACCOUNT_MAPPING = "gift_card";
    static final String METHOD = "gift_card";
    static final String BREAKAGE_CODE = "4297";
    static final String BREAKAGE_NAME = "Gift Card Breakage Income";
    static final String BREAKAGE_MAPPING = "gift_card_breakage";
    static final String WRITE_OFF_SOURCE = "pos_gift_card_writeoff";
    private static final Pattern CODE = Pattern.compile("^[A-Za-z0-9-]{4,40}$");
    private static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Sell a card. {@code code} null = generated. */
    public record IssueInput(String code, BigDecimal amount, String cashSessionId, String method, String accountId,
            String partnerId, LocalDate expiresAt, String note) {}

    private final JdbcClient jdbc;
    private final AccountResolverService accounts;
    private final AccountDeterminationService determination;
    private final PostingService posting;
    private final CashSessionService sessions;
    private final AuditService audit;
    private final TransactionTemplate tx;

    public PosGiftCardService(JdbcClient jdbc, AccountResolverService accounts, AccountDeterminationService determination,
            PostingService posting, CashSessionService sessions, AuditService audit, PlatformTransactionManager txm) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.determination = determination;
        this.posting = posting;
        this.sessions = sessions;
        this.audit = audit;
        this.tx = new TransactionTemplate(txm);
    }

    private SegregationOfDutiesService sod;

    /** Accounting Wave D6 (setter: keeps the constructor unchanged): the {@code stored_value_write_off} pair. */
    @org.springframework.beans.factory.annotation.Autowired
    void setSod(SegregationOfDutiesService sod) {
        this.sod = sod;
    }

    /** Gift Cards Outstanding (2195), created with its mapping on first use. */
    public String account() {
        return accounts.ensureByCode(ACCOUNT_CODE, ACCOUNT_NAME, "current_liability", ACCOUNT_MAPPING);
    }

    /** Gift Card Breakage Income (4297, other income), created with its mapping on the first write-off. */
    String breakageAccount() {
        return accounts.ensureByCode(BREAKAGE_CODE, BREAKAGE_NAME, "other_income", BREAKAGE_MAPPING);
    }

    /** {@code POST /pos/gift-cards}: sell a card. */
    public Map<String, Object> issue(IssueInput in) {
        if (in.amount() == null || in.amount().signum() <= 0) {
            throw ApiException.badRequest("A gift card amount must be above zero");
        }
        if (!List.of("cash", "card", "mobile_money").contains(String.valueOf(in.method()))) {
            throw ApiException.badRequest("A gift card is paid in cash, by card or by mobile money");
        }
        if (in.cashSessionId() == null || in.cashSessionId().isBlank()) {
            throw ApiException.badRequest("Select the current open register to sell a gift card");
        }
        String code = in.code() == null || in.code().isBlank() ? null : in.code().trim();
        if (code != null && !CODE.matcher(code).matches()) {
            throw ApiException.badRequest("A gift card code is 4 to 40 letters, digits or dashes");
        }
        if (in.expiresAt() != null && !in.expiresAt().isAfter(BusinessZone.today())) {
            throw ApiException.badRequest("A gift card expiry date must be in the future");
        }
        return tx.execute(st -> {
            String orgId = org();
            String finalCode = code != null ? code : generate(orgId);
            if (exists(orgId, finalCode)) {
                throw ApiException.conflict("Gift card code " + finalCode + " is already in use");
            }
            if (in.partnerId() != null && jdbc.sql("SELECT count(*) FROM \"Partner\" WHERE id = ? AND \"organizationId\" = ?")
                    .params(in.partnerId(), orgId).query(Long.class).single() == 0) {
                throw ApiException.badRequest("Customer not found");
            }
            String liability = account();
            TenderAccount.Resolved tender = TenderAccount.resolve(jdbc, determination, orgId, in.method(),
                    in.accountId(), in.cashSessionId());
            String id = UUID.randomUUID().toString();
            String reason = "Gift card " + finalCode + " sold";
            String entryId;
            if ("cash".equals(in.method())) {
                Map<String, Object> mv = sessions.recordSystemMovement(in.cashSessionId(), "pay_in", in.amount(), reason,
                        liability);
                entryId = (String) mv.get("journalEntryId");
            } else {
                String amt = in.amount().stripTrailingZeros().toPlainString();
                Map<String, Object> entry = posting.post(new PostingRequest(tender.journalCode() == null ? "BANK"
                        : tender.journalCode(), sessions.businessPostingDate(in.cashSessionId()), reason, null, null,
                        "pos_gift_card", id, null,
                        "pos_gift_card:" + id, null, null, null, List.of(PostingRequest.Line.debit(tender.accountId(), amt,
                                null), PostingRequest.Line.credit(liability, amt, null))));
                entryId = (String) entry.get("id");
            }
            jdbc.sql("INSERT INTO \"PosGiftCard\" (id, \"organizationId\", code, \"initialAmount\", balance, \"partnerId\","
                            + " \"expiresAt\", \"cashSessionId\", \"issuedById\", \"journalEntryId\", note)"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
                    .params(id, orgId, finalCode, in.amount(), in.amount(), in.partnerId(), in.expiresAt(),
                            in.cashSessionId(), user(), entryId, in.note())
                    .update();
            ledger(orgId, id, "issue", in.amount(), in.amount(), null);
            audit.recordInTx(AuditInput.of("PosGiftCard", id, "create", null, Obj.of("code", finalCode, "amount",
                    PosSql.js(in.amount()), "method", in.method(), "cashSessionId", in.cashSessionId())));
            return view(SqlRows.one(jdbc.sql("SELECT * FROM \"PosGiftCard\" WHERE id = ?").param(id)));
        });
    }

    /** {@code GET /pos/gift-cards/:code}: the card and its balance. */
    public Map<String, Object> get(String code) {
        Map<String, Object> card = tx.execute(st -> find(org(), code, false));
        if (card == null) {
            throw ApiException.notFound("Gift card not found");
        }
        return view(card);
    }

    /**
     * {@code GET /pos/gift-cards} (manager list for write-offs): {@code filter} = {@code expired} (expired, balance left;
     * the default), {@code balance} (any card with a balance), {@code written_off} or {@code all}; {@code search} = a
     * full card code. Codes are shown masked to their last 4 characters: a code is spendable money.
     */
    public Map<String, Object> list(String filter, String search, Integer limit) {
        String f = filter == null || filter.isBlank() ? "expired" : filter;
        String where = switch (f) {
            case "expired" -> " AND c.balance > 0 AND c.\"expiresAt\" < CAST(? AS date)";
            case "balance" -> " AND c.balance > 0";
            case "written_off" -> " AND c.status = 'written_off'";
            case "all" -> "";
            default -> throw ApiException.badRequest("filter must be one of: expired, balance, written_off, all");
        };
        int max = limit == null ? 100 : limit;
        if (max < 1 || max > 500) {
            throw ApiException.badRequest("limit must be between 1 and 500");
        }
        return tx.execute(st -> {
            List<Object> params = new java.util.ArrayList<>();
            params.add(org());
            if ("expired".equals(f)) {
                params.add(BusinessZone.today());
            }
            String byCode = "";
            if (search != null && !search.isBlank()) {
                byCode = " AND upper(c.code) = upper(?)";
                params.add(search.trim());
            }
            String sql = "FROM \"PosGiftCard\" c LEFT JOIN \"Partner\" p ON p.id = c.\"partnerId\""
                    + " WHERE c.\"organizationId\" = ?" + where + byCode;
            List<Map<String, Object>> rows = jdbc.sql("SELECT c.*, p.name AS \"partnerName\", (SELECT max(l.\"createdAt\")"
                            + " FROM \"PosGiftCardLedger\" l WHERE l.\"giftCardId\" = c.id) AS \"lastActivityAt\" " + sql
                            + " ORDER BY c.\"expiresAt\" ASC NULLS LAST, c.\"createdAt\" ASC LIMIT " + max)
                    .params(params).query().listOfRows();
            Map<String, Object> totals = jdbc.sql("SELECT count(*) AS n, coalesce(sum(c.balance), 0) AS balance " + sql)
                    .params(params).query().singleRow();
            List<Map<String, Object>> data = rows.stream().map(r -> {
                Map<String, Object> v = view(r);
                v.put("code", mask((String) r.get("code")));
                v.put("partnerName", r.get("partnerName"));
                v.put("lastActivityAt", r.get("lastActivityAt"));
                v.put("expired", expired(r));
                return v;
            }).toList();
            return Obj.of("data", data, "total", ((Number) totals.get("n")).longValue(), "totalBalance",
                    PosSql.js(SqlRows.dec(totals, "balance")));
        });
    }

    /**
     * {@code POST /pos/gift-cards/{id}/write-off}: recognise a card's whole remaining balance as breakage income (Dr
     * Gift Cards Outstanding / Cr Gift Card Breakage Income) and close the card ({@code written_off}). A card whose
     * expiry date is still ahead cannot be written off; a card with no expiry date can (a dormant card).
     */
    public Map<String, Object> writeOff(String cardId, String reason) {
        if (reason == null || reason.isBlank()) {
            throw ApiException.badRequest("Give a reason for the write-off");
        }
        return tx.execute(st -> {
            String orgId = org();
            Map<String, Object> card = lockById(orgId, cardId);
            BigDecimal balance = SqlRows.dec(card, "balance");
            if (balance.signum() <= 0) {
                throw ApiException.badRequest("Gift card " + mask((String) card.get("code"))
                        + " has no balance to write off");
            }
            if (card.get("expiresAt") != null && !expired(card)) {
                throw ApiException.badRequest("Gift card " + mask((String) card.get("code")) + " is valid until "
                        + card.get("expiresAt") + "; it can be written off once it has expired");
            }
            // Accounting Wave D6: with the stored_value_write_off pair on, whoever sold the card or put value back on
            // it (a refund to the card) cannot write its balance off.
            if (sod != null) {
                List<String> makers = new java.util.ArrayList<>(jdbc.sql("SELECT \"createdById\" FROM"
                        + " \"PosGiftCardLedger\" WHERE \"giftCardId\" = ? AND kind IN ('issue', 'refund') AND"
                        + " \"createdById\" IS NOT NULL").param(cardId).query(String.class).list());
                makers.add((String) card.get("issuedById"));
                sod.assertSeparated(SegregationOfDutiesService.STORED_VALUE_WRITE_OFF, "PosGiftCard", cardId, makers);
            }
            String ledgerId = UUID.randomUUID().toString();
            String amt = balance.stripTrailingZeros().toPlainString();
            String label = "Gift card " + mask((String) card.get("code")) + " written off: " + reason.trim();
            Map<String, Object> entry = posting.post(PostingRequest.of("GEN", Instant.now(), label, WRITE_OFF_SOURCE,
                    cardId, WRITE_OFF_SOURCE + ":" + ledgerId, List.of(PostingRequest.Line.debit(account(), amt, label),
                            PostingRequest.Line.credit(breakageAccount(), amt, label))));
            jdbc.sql("UPDATE \"PosGiftCard\" SET balance = 0, status = 'written_off', \"updatedAt\" = CURRENT_TIMESTAMP"
                    + " WHERE id = ?").param(cardId).update();
            ledger(ledgerId, orgId, cardId, "write_off", balance.negate(), BigDecimal.ZERO, null,
                    (String) entry.get("id"), reason.trim(), null);
            audit.recordInTx(AuditInput.of("PosGiftCard", cardId, "adjust", Obj.of("balance", PosSql.js(balance),
                    "status", card.get("status")), Obj.of("event", "write_off", "balance", 0, "status", "written_off", "reason",
                    reason.trim(), "journalEntryId", entry.get("id"))));
            Map<String, Object> out = view(reload(cardId));
            out.put("code", mask((String) card.get("code")));
            out.put("writtenOff", PosSql.js(balance));
            out.put("journalEntryId", entry.get("id"));
            return out;
        });
    }

    /**
     * {@code POST /pos/gift-cards/{id}/write-off/reverse}: undo the card's last write-off (a holder turned up, or it
     * was written off by mistake): reverses its entry and puts the amount back on the card, active again.
     */
    public Map<String, Object> reverseWriteOff(String cardId, String reason) {
        if (reason == null || reason.isBlank()) {
            throw ApiException.badRequest("Give a reason for undoing the write-off");
        }
        return tx.execute(st -> {
            String orgId = org();
            Map<String, Object> card = lockById(orgId, cardId);
            Map<String, Object> wo = SqlRows.one(jdbc.sql("SELECT * FROM \"PosGiftCardLedger\" w WHERE w.\"giftCardId\" = ?"
                    + " AND w.kind = 'write_off' AND NOT EXISTS (SELECT 1 FROM \"PosGiftCardLedger\" r WHERE"
                    + " r.\"reversesId\" = w.id) ORDER BY w.\"createdAt\" DESC LIMIT 1").param(cardId));
            if (wo == null || !"written_off".equals(card.get("status"))) {
                throw ApiException.badRequest("Gift card " + mask((String) card.get("code"))
                        + " has no write-off to undo");
            }
            BigDecimal amount = SqlRows.dec(wo, "delta").negate();
            Map<String, Object> reversal = posting.reverse((String) wo.get("journalEntryId"), Instant.now(),
                    "Gift card " + mask((String) card.get("code")) + " write-off undone: " + reason.trim());
            BigDecimal after = SqlRows.dec(card, "balance").add(amount);
            jdbc.sql("UPDATE \"PosGiftCard\" SET balance = ?, status = 'active', \"updatedAt\" = CURRENT_TIMESTAMP"
                    + " WHERE id = ?").params(after, cardId).update();
            ledger(UUID.randomUUID().toString(), orgId, cardId, "write_off_reversal", amount, after, null,
                    (String) reversal.get("id"), reason.trim(), (String) wo.get("id"));
            audit.recordInTx(AuditInput.of("PosGiftCard", cardId, "restore", Obj.of("balance",
                    PosSql.js(SqlRows.dec(card, "balance")), "status", card.get("status")), Obj.of("event",
                    "write_off_reversal", "balance", PosSql.js(after), "status", "active", "reason", reason.trim(), "journalEntryId",
                    reversal.get("id"))));
            Map<String, Object> out = view(reload(cardId));
            out.put("code", mask((String) card.get("code")));
            out.put("journalEntryId", reversal.get("id"));
            return out;
        });
    }

    /** Checks a tender can be paid from the card (no lock; the payment re-checks under the lock). */
    void assertSpendable(String code, BigDecimal amount) {
        usable(find(org(), code, false), code, amount);
    }

    /** Spends {@code amount} from the card for payment {@code paymentId}; inside the payment's transaction. */
    void redeem(String code, BigDecimal amount, String paymentId) {
        String orgId = org();
        Map<String, Object> card = find(orgId, code, true);
        usable(card, code, amount);
        BigDecimal after = SqlRows.dec(card, "balance").subtract(amount);
        jdbc.sql("UPDATE \"PosGiftCard\" SET balance = ?, \"updatedAt\" = CURRENT_TIMESTAMP WHERE id = ?")
                .params(after, card.get("id")).update();
        ledger(orgId, (String) card.get("id"), "redeem", amount.negate(), after, paymentId);
    }

    /**
     * A refund of a sale paid from a card: the money goes back on the card that paid {@code originalPaymentId} (also
     * when it has expired since: the holder keeps what was returned, and a manager can still refund it in cash).
     */
    void refund(String originalPaymentId, BigDecimal amount, String refundPaymentId) {
        String orgId = org();
        String cardId = jdbc.sql("SELECT \"giftCardId\" FROM \"PosGiftCardLedger\" WHERE \"organizationId\" = ? AND"
                + " \"paymentId\" = ? AND kind = 'redeem' LIMIT 1").params(orgId, originalPaymentId).query(String.class)
                .optional().orElseThrow(() -> ApiException.badRequest("The gift card that paid this sale is not found"));
        BigDecimal balance = jdbc.sql("SELECT balance FROM \"PosGiftCard\" WHERE id = ? FOR UPDATE").param(cardId)
                .query(BigDecimal.class).single();
        BigDecimal after = balance.add(amount);
        jdbc.sql("UPDATE \"PosGiftCard\" SET balance = ?, \"updatedAt\" = CURRENT_TIMESTAMP WHERE id = ?")
                .params(after, cardId).update();
        ledger(orgId, cardId, "refund", amount, after, refundPaymentId);
    }

    private static void usable(Map<String, Object> card, String code, BigDecimal amount) {
        if (card == null) {
            throw ApiException.badRequest("Gift card not found");
        }
        if (!"active".equals(card.get("status")) || expired(card)) {
            throw ApiException.badRequest("Gift card is void or expired");
        }
        BigDecimal balance = SqlRows.dec(card, "balance");
        if (amount.compareTo(balance) > 0) {
            throw ApiException.badRequest("Gift card " + card.get("code") + " has only "
                    + balance.stripTrailingZeros().toPlainString() + " left");
        }
    }

    private Map<String, Object> lockById(String orgId, String cardId) {
        Map<String, Object> card = SqlRows.one(jdbc.sql("SELECT * FROM \"PosGiftCard\" WHERE id = ? AND"
                + " \"organizationId\" = ? FOR UPDATE").params(cardId, orgId));
        if (card == null) {
            throw ApiException.notFound("Gift card not found");
        }
        return card;
    }

    private Map<String, Object> reload(String cardId) {
        return SqlRows.one(jdbc.sql("SELECT * FROM \"PosGiftCard\" WHERE id = ?").param(cardId));
    }

    // SqlRows hands a DATE back as LocalDate (a raw JDBC row: java.sql.Date)
    private static boolean expired(Map<String, Object> card) {
        Object v = card.get("expiresAt");
        LocalDate expiresAt = v instanceof java.sql.Date d ? d.toLocalDate() : (LocalDate) v;
        return expiresAt != null && expiresAt.isBefore(BusinessZone.today());
    }

    /** A card code shown to a manager: its last 4 characters. */
    static String mask(String code) {
        return code == null || code.length() <= 4 ? code : "••••" + code.substring(code.length() - 4);
    }

    private Map<String, Object> find(String orgId, String code, boolean lock) {
        if (code == null || code.isBlank()) {
            return null;
        }
        return SqlRows.one(jdbc.sql("SELECT * FROM \"PosGiftCard\" WHERE \"organizationId\" = ? AND upper(code) ="
                + " upper(?)" + (lock ? " FOR UPDATE" : "")).params(orgId, code.trim()));
    }

    private boolean exists(String orgId, String code) {
        return jdbc.sql("SELECT count(*) FROM \"PosGiftCard\" WHERE \"organizationId\" = ? AND upper(code) = upper(?)")
                .params(orgId, code).query(Long.class).single() > 0;
    }

    private String generate(String orgId) {
        for (int attempt = 0; attempt < 10; attempt++) {
            StringBuilder b = new StringBuilder("GC-");
            for (int i = 0; i < 12; i++) {
                if (i > 0 && i % 4 == 0) {
                    b.append('-');
                }
                b.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
            }
            if (!exists(orgId, b.toString())) {
                return b.toString();
            }
        }
        throw ApiException.conflict("Could not generate a free gift card code; try again");
    }

    private void ledger(String orgId, String cardId, String kind, BigDecimal delta, BigDecimal after, String paymentId) {
        ledger(UUID.randomUUID().toString(), orgId, cardId, kind, delta, after, paymentId, null, null, null);
    }

    private void ledger(String id, String orgId, String cardId, String kind, BigDecimal delta, BigDecimal after,
            String paymentId, String journalEntryId, String note, String reversesId) {
        jdbc.sql("INSERT INTO \"PosGiftCardLedger\" (id, \"organizationId\", \"giftCardId\", kind, delta, \"balanceAfter\","
                        + " \"paymentId\", \"createdById\", \"journalEntryId\", note, \"reversesId\")"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
                .params(id, orgId, cardId, kind, delta, after, paymentId, user(), journalEntryId, note, reversesId)
                .update();
    }

    static Map<String, Object> view(Map<String, Object> card) {
        return Obj.of("id", card.get("id"), "code", card.get("code"), "initialAmount",
                PosSql.js(SqlRows.dec(card, "initialAmount")), "balance", PosSql.js(SqlRows.dec(card, "balance")),
                "status", card.get("status"), "expiresAt", card.get("expiresAt") == null ? null
                        : card.get("expiresAt").toString(), "partnerId", card.get("partnerId"), "createdAt",
                card.get("createdAt"));
    }
}
