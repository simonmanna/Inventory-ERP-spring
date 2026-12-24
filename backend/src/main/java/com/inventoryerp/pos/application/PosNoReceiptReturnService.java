package com.inventoryerp.pos.application;

import static com.inventoryerp.pos.application.PosSql.org;
import static com.inventoryerp.pos.application.PosSql.user;

import com.inventoryerp.accounting.application.AccountDeterminationService;
import com.inventoryerp.accounting.application.AccountResolverService;
import com.inventoryerp.accounting.application.CashSessionService;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.inventory.application.PosStockLocation;
import com.inventoryerp.inventory.application.StockMove;
import com.inventoryerp.inventory.application.StockService;
import com.inventoryerp.invoicing.application.DocumentBuilderService;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.sequence.SequenceService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * R-series (docs/spec/pos-retail.md "No-receipt returns"): goods brought back without a receipt.
 *
 * <p>Always manager-approved ({@code manual_refund}), allowed by {@code retail.noReceiptReturns} ({@code off},
 * {@code store_credit} only — the default — or {@code any}). Each line is priced at the lower of today's catalog price
 * and the price the cashier gives, with the product's tax. The journal reverses revenue and output tax against the
 * "POS Returns Clearing" liability (2196), which the refund then empties: a cash pay-out from the till's drawer (a
 * drawer movement, so the shift's expected cash and the pay-out cap apply) or the customer's store credit. Restocked
 * goods come back at the till's location at the current cost (Dr stock / Cr COGS).
 */
@Service
public class PosNoReceiptReturnService {

    static final String CLEARING_CODE = "2196";
    static final String CLEARING_NAME = "POS Returns Clearing";
    static final String CLEARING_MAPPING = "pos_return_clearing";

    /** One returned line; {@code unitPrice} optional (null = catalog price). */
    public record Line(String productId, String variantId, BigDecimal quantity, BigDecimal unitPrice) {}

    /** The request. */
    public record Input(String cashSessionId, String reason, List<Line> lines, String refundTo, String partnerId,
            String stockDisposition, String overrideById, String overridePin) {}

    private final JdbcClient jdbc;
    private final PosOrdersService orders;
    private final PosOverridesService overrides;
    private final PosSettingsService settings;
    private final PosLoyaltyService loyalty;
    private final AccountResolverService accounts;
    private final AccountDeterminationService determination;
    private final PostingService posting;
    private final CashSessionService sessions;
    private final StockService stock;
    private final PosStockLocation locations;
    private final DocumentBuilderService builder;
    private final PosRounding rounding;
    private final SequenceService sequence;
    private final AuditService audit;
    private final TransactionTemplate tx;

    public PosNoReceiptReturnService(JdbcClient jdbc, PosOrdersService orders, PosOverridesService overrides,
            PosSettingsService settings, PosLoyaltyService loyalty, AccountResolverService accounts,
            AccountDeterminationService determination, PostingService posting, CashSessionService sessions,
            StockService stock, PosStockLocation locations, DocumentBuilderService builder, PosRounding rounding,
            SequenceService sequence, AuditService audit, PlatformTransactionManager txm) {
        this.jdbc = jdbc;
        this.orders = orders;
        this.overrides = overrides;
        this.settings = settings;
        this.loyalty = loyalty;
        this.accounts = accounts;
        this.determination = determination;
        this.posting = posting;
        this.sessions = sessions;
        this.stock = stock;
        this.locations = locations;
        this.builder = builder;
        this.rounding = rounding;
        this.sequence = sequence;
        this.audit = audit;
        this.tx = new TransactionTemplate(txm);
    }

    /** {@code POST /pos/returns/no-receipt}. */
    public Map<String, Object> create(Input in) {
        String policy = settings.retail().noReceiptReturns();
        if ("off".equals(policy)) {
            throw ApiException.forbidden("No-receipt returns are turned off");
        }
        String refundTo = in.refundTo() == null ? "store_credit" : in.refundTo();
        if (!List.of("cash", "store_credit").contains(refundTo)) {
            throw ApiException.badRequest("refundTo must be cash or store_credit");
        }
        if ("cash".equals(refundTo) && !"any".equals(policy)) {
            throw ApiException.badRequest("No-receipt returns are refunded to store credit only");
        }
        String disposition = in.stockDisposition() == null ? "restock" : in.stockDisposition();
        if (!List.of("restock", "no_return").contains(disposition)) {
            throw ApiException.badRequest("stockDisposition must be restock or no_return");
        }
        if (in.reason() == null || in.reason().isBlank()) {
            throw ApiException.badRequest("A reason is required for a return");
        }
        if (in.lines() == null || in.lines().isEmpty()) {
            throw ApiException.badRequest("Add the returned items");
        }
        for (Line l : in.lines()) {
            if (l.productId() == null || l.quantity() == null || l.quantity().signum() <= 0) {
                throw ApiException.badRequest("Each returned line needs a product and a positive quantity");
            }
            if (l.unitPrice() != null && l.unitPrice().signum() < 0) {
                throw ApiException.badRequest("A returned item price must be zero or more");
            }
        }
        if (in.cashSessionId() == null || in.cashSessionId().isBlank()) {
            throw ApiException.badRequest("Select the current open register for the return");
        }
        PosOverridesService.Manager approver = overrides.verifyOperationApproval(in.overrideById(), in.overridePin(),
                "manual_refund");
        String orgId = org();
        return tx.execute(st -> {
            Map<String, Object> session = SqlRows.one(jdbc.sql("SELECT id, status::text AS status, \"userId\" FROM"
                    + " \"CashSession\" WHERE id = ? AND \"organizationId\" = ? FOR UPDATE").params(in.cashSessionId(), orgId));
            if (session == null || !"open".equals(session.get("status"))) {
                throw ApiException.badRequest("The selected register session is closed or unavailable");
            }
            if ("cash".equals(refundTo) && !user().equals(session.get("userId")) && !settings.sharedDrawer()
                    && !TenantContext.has(Permissions.CASH_SESSION__CASH_OUT)) {
                throw ApiException.forbidden("Cash goes back from your own register session");
            }
            String partnerId = in.partnerId();
            if ("store_credit".equals(refundTo)) {
                String code = partnerId == null ? null : jdbc.sql("SELECT code FROM \"Partner\" WHERE id = ? AND"
                        + " \"organizationId\" = ? AND \"deletedAt\" IS NULL").params(partnerId, orgId).query(String.class)
                        .optional().orElse(null);
                if (code == null || "WALKIN".equals(code)) {
                    throw ApiException.badRequest("A refund to store credit needs a named customer");
                }
            }
            int scale = builder.moneyScale();
            List<Map<String, Object>> priced = new ArrayList<>();
            Map<String, BigDecimal> revenue = new LinkedHashMap<>();
            Map<String, BigDecimal> taxes = new LinkedHashMap<>();
            BigDecimal subtotal = BigDecimal.ZERO;
            BigDecimal taxTotal = BigDecimal.ZERO;
            for (Line l : in.lines()) {
                Map<String, Object> req = new LinkedHashMap<>();
                req.put("productId", l.productId());
                req.put("variantId", l.variantId());
                req.put("quantity", l.quantity());
                req.put("description", jdbc.sql("SELECT name FROM \"Product\" WHERE id = ? AND \"organizationId\" = ?")
                        .params(l.productId(), orgId).query(String.class).optional()
                        .orElseThrow(() -> ApiException.badRequest("Product not found")));
                PosLines.Resolved r = orders.resolveLines(List.of(req), null).getFirst();
                if (r.productId() == null) {
                    throw ApiException.badRequest("Only catalog products can be returned without a receipt");
                }
                BigDecimal catalog = BigDecimal.valueOf(r.unitPrice());
                BigDecimal unit = l.unitPrice() == null ? catalog : l.unitPrice().min(catalog);
                // Wave D (D5): priced by the tax engine a sale of the product goes through, so the return gives back
                // the VAT the sale charged. Before, the tax was worked out here from the tax row's own rate, which for
                // a group tax (VAT + excise) is not what its child taxes charge.
                Map<String, Object> input = r.preparedInput();
                input.put("quantity", l.quantity());
                input.put("unitPrice", unit);
                DocumentBuilderService.PreparedLine sold = builder.prepareLines(PosLines.lineInputs(List.of(input)))
                        .prepared().getFirst();
                BigDecimal lineTax = sold.taxAmount().setScale(scale, RoundingMode.HALF_UP);
                BigDecimal net = sold.total().setScale(scale, RoundingMode.HALF_UP).subtract(lineTax);
                BigDecimal rate = sold.taxes() != null
                        ? sold.taxes().stream().filter(t -> "tax".equals(t.kind()))
                                .map(DocumentBuilderService.LineTax::rate).reduce(BigDecimal.ZERO, BigDecimal::add)
                        : sold.taxId() == null ? BigDecimal.ZERO
                                : jdbc.sql("SELECT rate FROM \"Tax\" WHERE id = ? AND \"organizationId\" = ? AND"
                                        + " type::text <> 'withholding'").params(sold.taxId(), orgId)
                                        .query(BigDecimal.class).optional().orElse(BigDecimal.ZERO);
                Map<String, Object> product = SqlRows.one(jdbc.sql("SELECT c.\"incomeAccountId\" AS cat,"
                        + " p.\"salesUomId\" FROM \"Product\" p LEFT JOIN \"ProductCategory\" c"
                        + " ON c.id = p.\"categoryId\" WHERE p.id = ?").param(r.productId()));
                // Wave C: the revenue and tax accounts a POS sale of this product credits (category income, a group
                // tax split over its children), so the return reverses exactly what the sale posted
                String income = determination.incomeAccount(null, (String) product.get("cat"));
                revenue.merge(income, net, BigDecimal::add);
                if (lineTax.signum() > 0) {
                    PosTaxSplit.split(jdbc, determination, orgId, sold.taxId(), lineTax, scale)
                            .forEach((acct, v) -> taxes.merge(acct, v, BigDecimal::add));
                }
                subtotal = subtotal.add(net);
                taxTotal = taxTotal.add(lineTax);
                priced.add(Obj.of("productId", r.productId(), "variantId", r.variantId(), "description",
                        r.description(), "quantity", PosSql.js(l.quantity()), "catalogPrice", PosSql.js(catalog),
                        "unitPrice", PosSql.js(unit), "taxRate", PosSql.js(rate), "net", PosSql.js(net), "tax",
                        PosSql.js(lineTax), "uomId", product.get("salesUomId")));
            }
            BigDecimal value = subtotal.add(taxTotal);
            if (value.signum() <= 0) {
                throw ApiException.badRequest("Nothing to refund: the returned items are priced at zero");
            }
            // R-series: what leaves the drawer in cash is rounded like a sale paid in cash (retail.cashRounding)
            BigDecimal amount = "cash".equals(refundTo) ? rounding.cash(value) : value;
            String id = UUID.randomUUID().toString();
            String number = sequence.next("pos_no_receipt_return", "NRR-", 6);
            String reason = in.reason().trim();
            String description = "No-receipt return " + number;
            String clearing = accounts.ensureByCode(CLEARING_CODE, CLEARING_NAME, "current_liability", CLEARING_MAPPING);
            List<PostingRequest.Line> gl = new ArrayList<>();
            revenue.forEach((acct, v) -> {
                if (v.signum() > 0) {
                    gl.add(PostingRequest.Line.debit(acct, v.toPlainString(), description));
                }
            });
            taxes.forEach((acct, v) -> gl.add(PostingRequest.Line.debit(acct, v.toPlainString(), "Output tax reversed")));
            BigDecimal rounded = amount.subtract(value);
            if (rounded.signum() != 0) {
                gl.add(rounded.signum() > 0
                        ? PostingRequest.Line.debit(rounding.account(), rounded.toPlainString(), PosRounding.LABEL)
                        : PostingRequest.Line.credit(rounding.account(), rounded.negate().toPlainString(), PosRounding.LABEL));
            }
            gl.add(PostingRequest.Line.credit(clearing, amount.toPlainString(), description));
            Map<String, Object> entry = posting.post(new PostingRequest("GEN",
                    sessions.businessPostingDate(in.cashSessionId()), description, null, null,
                    "pos_no_receipt_return", id, null, "pos_no_receipt_return:" + id, null, null, null, gl));
            String movementId = null;
            Object storeCreditBalance = null;
            if ("cash".equals(refundTo)) {
                movementId = (String) sessions.recordSystemMovement(in.cashSessionId(), "pay_out", amount,
                        description + ": " + reason, clearing).get("id");
            } else {
                storeCreditBalance = loyalty.creditFromNoReceiptReturn(partnerId, amount, clearing, id, number)
                        .get("balance");
            }
            if ("restock".equals(disposition)) {
                String location = locations.resolve(orgId, registerLocation(in.cashSessionId()));
                if (location == null) {
                    throw ApiException.badRequest("No active warehouse configured — cannot restock inventory");
                }
                for (Map<String, Object> p : priced) {
                    StockMove mv = StockMove.of((String) p.get("productId"), location,
                            PosSql.dec(p.get("quantity")));
                    mv.variantId = (String) p.get("variantId");
                    mv.uomId = (String) p.get("uomId");
                    mv.reference = description;
                    mv.sourceType = "pos_no_receipt_return";
                    mv.sourceId = id;
                    stock.receiveReturn(mv);
                }
            }
            jdbc.sql("INSERT INTO \"PosNoReceiptReturn\" (id, \"organizationId\", number, \"cashSessionId\", \"partnerId\","
                            + " reason, \"refundTo\", \"stockDisposition\", subtotal, \"taxAmount\", amount, items,"
                            + " \"journalEntryId\", \"cashMovementId\", \"approvedById\", \"createdById\")"
                            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?)")
                    .params(id, orgId, number, in.cashSessionId(), partnerId, reason, refundTo, disposition, subtotal,
                            taxTotal, amount, com.inventoryerp.shared.web.EntityJson.toJson(priced), entry.get("id"),
                            movementId, approver.id(), user())
                    .update();
            audit.recordInTx(AuditInput.of("PosNoReceiptReturn", id, "create", null, Obj.of("number", number,
                    "amount", PosSql.js(amount), "refundTo", refundTo, "reason", reason, "approvedById", approver.id(),
                    "cashSessionId", in.cashSessionId(), "stockDisposition", disposition)));
            Map<String, Object> out = Obj.of("id", id, "number", number, "subtotal", PosSql.js(subtotal), "taxAmount",
                    PosSql.js(taxTotal), "amount", PosSql.js(amount), "refundTo", refundTo, "partnerId", partnerId,
                    "stockDisposition", disposition, "approvedById", approver.id(), "lines", priced);
            if (storeCreditBalance != null) {
                out.put("storeCreditBalance", storeCreditBalance);
            }
            return out;
        });
    }

    private String registerLocation(String cashSessionId) {
        Map<String, Object> s = SqlRows.one(jdbc.sql("SELECT cs.\"registerLocationId\", cr.\"locationId\" FROM"
                + " \"CashSession\" cs LEFT JOIN \"CashRegister\" cr ON cr.id = cs.\"cashRegisterId\" WHERE cs.id = ?")
                .param(cashSessionId));
        if (s == null) {
            return null;
        }
        return s.get("registerLocationId") != null ? (String) s.get("registerLocationId") : (String) s.get("locationId");
    }
}
