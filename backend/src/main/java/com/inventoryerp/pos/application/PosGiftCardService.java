package com.inventoryerp.pos.application;

import static com.inventoryerp.pos.application.PosSql.org;
import static com.inventoryerp.pos.application.PosSql.user;

import com.inventoryerp.accounting.application.AccountDeterminationService;
import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.accounting.application.CashSessionService;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.accounting.application.TenderAccount;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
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

    /** Gift Cards Outstanding (2195), created with its mapping on first use. */
    public String account() {
        return accounts.ensureByCode(ACCOUNT_CODE, ACCOUNT_NAME, "current_liability", ACCOUNT_MAPPING);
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
        if (in.expiresAt() != null && !in.expiresAt().isAfter(LocalDate.now())) {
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
        if (!"active".equals(card.get("status")) || (card.get("expiresAt") != null
                && ((java.sql.Date) card.get("expiresAt")).toLocalDate().isBefore(LocalDate.now()))) {
            throw ApiException.badRequest("Gift card is void or expired");
        }
        BigDecimal balance = SqlRows.dec(card, "balance");
        if (amount.compareTo(balance) > 0) {
            throw ApiException.badRequest("Gift card " + card.get("code") + " has only "
                    + balance.stripTrailingZeros().toPlainString() + " left");
        }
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
        jdbc.sql("INSERT INTO \"PosGiftCardLedger\" (id, \"organizationId\", \"giftCardId\", kind, delta, \"balanceAfter\","
                        + " \"paymentId\", \"createdById\") VALUES (?, ?, ?, ?, ?, ?, ?, ?)")
                .params(UUID.randomUUID().toString(), orgId, cardId, kind, delta, after, paymentId, user()).update();
    }

    static Map<String, Object> view(Map<String, Object> card) {
        return Obj.of("id", card.get("id"), "code", card.get("code"), "initialAmount",
                PosSql.js(SqlRows.dec(card, "initialAmount")), "balance", PosSql.js(SqlRows.dec(card, "balance")),
                "status", card.get("status"), "expiresAt", card.get("expiresAt") == null ? null
                        : card.get("expiresAt").toString(), "partnerId", card.get("partnerId"), "createdAt",
                card.get("createdAt"));
    }
}
