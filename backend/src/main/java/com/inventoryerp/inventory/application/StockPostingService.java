package com.inventoryerp.inventory.application;

import com.inventoryerp.accounting.application.AccountDeterminationService;
import com.inventoryerp.accounting.application.InventoryValuationService;
import com.inventoryerp.accounting.application.OpeningEntries;
import com.inventoryerp.accounting.application.PostingRequest;
import com.inventoryerp.accounting.application.PostingRequest.Line;
import com.inventoryerp.accounting.application.PostingService;
import com.inventoryerp.accounting.application.TenderAccount;
import com.inventoryerp.accounting.application.TreasuryGuards;
import com.inventoryerp.inventory.application.CostResolver.Layer;
import com.inventoryerp.inventory.application.CostResolver.ProductCost;
import com.inventoryerp.inventory.application.CostResolver.Quant;
import com.inventoryerp.inventory.application.CostResolver.Resolution;
import com.inventoryerp.kernel.common.JsNumbers;
import com.inventoryerp.kernel.common.Money;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Bridges inventory movements and the General Ledger (port of {@code stock-posting.service.ts}). Every valued
 * movement posts a balanced entry whose accounts come from the configurable {@link InventoryPostingRuleService}
 * engine, falling back to the AccountMapping defaults when no rule is configured. Runs inside the caller's
 * transaction.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
public class StockPostingService {

    private static final Logger log = LoggerFactory.getLogger(StockPostingService.class);

    private final JdbcClient jdbc;
    private final PostingService posting;
    private final AccountDeterminationService determination;
    private final CostResolver costResolver;
    private final InventoryPostingRuleService rules;
    private final CostLineageService lineage;
    private final InventoryValuationService valuation;

    public StockPostingService(JdbcClient jdbc, PostingService posting, AccountDeterminationService determination,
            CostResolver costResolver, InventoryPostingRuleService rules, CostLineageService lineage,
            InventoryValuationService valuation) {
        this.valuation = valuation;
        this.jdbc = jdbc;
        this.posting = posting;
        this.determination = determination;
        this.costResolver = costResolver;
        this.rules = rules;
        this.lineage = lineage;
    }

    /** Parameters of {@link #postIssue}. */
    public record IssuePosting(String productId, String locationId, String variantId, BigDecimal quantity, Instant date,
            String sourceType, String sourceId, String postingKey, String description, String movementType,
            BigDecimal overrideTotalValue) {}

    /** Issue (sale / consumption / waste / ...): Dr {expense} / Cr Stock Valuation. */
    public Resolution postIssue(IssuePosting p) {
        BigDecimal qty = p.quantity();
        if (qty.signum() <= 0) {
            throw ApiException.badRequest("Issue quantity must be positive");
        }
        Map<String, Object> product = product(p.productId());
        if (product == null) {
            throw ApiException.badRequest("Product not found");
        }
        String org = TenantContext.organizationId();
        Map<String, Object> stockItem = SqlRows.one(jdbc.sql("SELECT * FROM \"StockItem\" WHERE \"organizationId\" = ?"
                        + " AND \"productId\" = ? AND \"variantKey\" = ? AND \"locationId\" = ? LIMIT 1")
                .params(org, p.productId(), p.variantId() == null ? "" : p.variantId(), p.locationId()));
        String costing = String.valueOf(product.get("costingMethod"));
        BigDecimal costPrice = (BigDecimal) product.get("costPrice");
        Resolution resolution;
        if (p.overrideTotalValue() != null) {
            BigDecimal total = p.overrideTotalValue();
            resolution = new Resolution(total.signum() > 0 ? Money.div(total, qty) : Money.ZERO, total, null, null);
        } else if ("FIFO".equals(costing)) {
            if (!Boolean.TRUE.equals(product.get("batchTracking"))) {
                throw ApiException.badRequest("FIFO costing requires batchTracking=true on the product");
            }
            List<Layer> layers = new ArrayList<>();
            for (Map<String, Object> b : jdbc.sql("SELECT * FROM \"InventoryBatch\" WHERE \"organizationId\" = ?"
                            + " AND \"productId\" = ? AND \"variantId\" IS NOT DISTINCT FROM ? AND \"locationId\" = ?"
                            + " AND quantity > 0 AND \"isActive\" = true ORDER BY \"expiryDate\" ASC NULLS LAST,"
                            + " \"receivedAt\" ASC")
                    .params(org, p.productId(), p.variantId(), p.locationId()).query().listOfRows()) {
                Map<String, Object> row = SqlRows.normalize(b);
                layers.add(new Layer((BigDecimal) row.get("quantity"), (BigDecimal) row.get("unitCost"),
                        (Instant) row.get("expiryDate"), (Instant) row.get("receivedAt")));
            }
            resolution = costResolver.resolveIssueCost(new ProductCost("FIFO", costPrice), quant(stockItem), qty,
                    layers, null);
        } else if ("AVCO".equals(costing)) {
            BigDecimal unit = stockItem != null ? (BigDecimal) stockItem.get("runningAverageCost") : Money.dec(costPrice);
            resolution = new Resolution(unit, unit.multiply(qty), null, null);
        } else {
            resolution = costResolver.resolveIssueCost(new ProductCost(costing, costPrice), quant(stockItem), qty,
                    null, null);
        }
        if (resolution.totalValue().signum() <= 0) {
            return resolution;
        }
        String mt = p.movementType() == null ? "STOCK_OUT" : p.movementType();
        String name = (String) product.get("name");
        List<Line> lines = resolveLines(mt, p.productId(), resolution.totalValue());
        if (lines == null) {
            lines = fallbackLinesIssue(mt, resolution.totalValue(), name);
        }
        lines = stamp(lines, p.productId(), p.locationId());
        if (!lines.isEmpty()) {
            String key = p.postingKey() != null ? p.postingKey()
                    : "inventory:issue:" + p.sourceType() + ":" + p.sourceId() + ":" + p.productId() + ":"
                            + (p.variantId() == null ? "" : p.variantId()) + ":" + p.locationId() + ":" + mt;
            posting.post(PostingRequest.of("INV", p.date(),
                    p.description() != null ? p.description() : "Stock issue " + name, p.sourceType(), p.sourceId(),
                    key, lines));
        }
        return resolution;
    }

    /**
     * Delivery loss (sales readiness DEL-9a, owner decision 2026-11-26): the cost of goods that left on a delivery but
     * were damaged or are missing at the customer moves out of cost of goods sold into a loss account: Dr
     * {@code lossAccountId} / Cr the cost-of-sales account the issue debited (its posting rule, else the COGS mapping).
     * Idempotent per {@code postingKey}.
     */
    public void postDeliveryLoss(String productId, BigDecimal value, Instant date, String sourceType, String sourceId,
            String postingKey, String lossAccountId, String description) {
        if (value == null || value.signum() == 0 || lossAccountId == null) {
            return;
        }
        String cogs = null;
        List<Line> issue = resolveLines("STOCK_OUT", productId, value);
        if (issue != null) {
            for (Line l : issue) {
                if (l.debit() != null && Money.dec(l.debit()).signum() > 0) {
                    cogs = l.accountId();
                    break;
                }
            }
        }
        if (cogs == null) {
            cogs = determination.mapped("cogs");
        }
        String name = productName(productId);
        String v = JsNumbers.dec(value.abs());
        // A negative value reverses part of an earlier loss (a corrected proof of delivery found the goods).
        List<Line> lines = stamp(value.signum() > 0
                ? List.of(Line.debit(lossAccountId, v, "Delivery loss · " + name),
                        Line.credit(cogs, v, "COGS → delivery loss · " + name))
                : List.of(Line.debit(cogs, v, "Delivery loss reversed · " + name),
                        Line.credit(lossAccountId, v, "Delivery loss reversed · " + name)), productId, null);
        post("INV", date, description != null ? description : "Delivery loss " + name, sourceType, sourceId, postingKey,
                lines);
    }

    /** Return restock: Dr Stock Valuation / Cr COGS. */
    public void postReturnRestock(String productId, BigDecimal totalValue, Instant date, String sourceType,
            String sourceId, String description) {
        if (totalValue.signum() <= 0) {
            return;
        }
        String name = productName(productId);
        List<Line> lines = resolveLines("RETURN_RESTOCK", productId, totalValue);
        if (lines == null) {
            String v = JsNumbers.dec(totalValue);
            lines = List.of(Line.debit(determination.mapped("stock_valuation"), v, "Return restock · " + name),
                    Line.credit(determination.mapped("cogs"), v, "COGS reversal · " + name));
        }
        lines = stamp(lines, productId, null);
        post("INV", date, description != null ? description : "Return restock " + name, sourceType, sourceId, null,
                lines);
    }

    /** The stock account a return restock debits (RETURN_RESTOCK rule, else {@code stock_valuation}). */
    public String returnStockAccount(String productId, BigDecimal amount) {
        List<Line> ruled = resolveLines("RETURN_RESTOCK", productId, amount.signum() > 0 ? amount : BigDecimal.ONE);
        if (ruled != null) {
            for (Line r : ruled) {
                if (r.debit() != null && Money.dec(r.debit()).signum() > 0) {
                    return r.accountId();
                }
            }
        }
        return determination.mapped("stock_valuation");
    }

    /** Capitalise a stock receipt: Dr Stock Valuation / Cr GRNI-Accrued. */
    public Resolution postReceipt(String productId, BigDecimal quantity, BigDecimal unitCost, Instant date,
            String sourceType, String sourceId, String description) {
        if (quantity.signum() <= 0) {
            throw ApiException.badRequest("Receive quantity must be positive");
        }
        if (unitCost.signum() < 0) {
            throw ApiException.badRequest("Unit cost cannot be negative");
        }
        BigDecimal totalValue = unitCost.multiply(quantity);
        if (totalValue.signum() <= 0) {
            return new Resolution(unitCost, totalValue, unitCost, null);
        }
        List<Line> lines = resolveLines("STOCK_IN", productId, totalValue);
        if (lines == null) {
            String v = JsNumbers.dec(totalValue);
            lines = List.of(Line.debit(determination.mapped("stock_valuation"), v, "Stock receipt"),
                    Line.credit(determination.mapped("grni_accrued"), v, "GRNI accrual"));
        }
        lines = stamp(lines, productId, null);
        post("INV", date, description != null ? description : "Stock receipt", sourceType, sourceId, null, lines);
        return new Resolution(unitCost, totalValue, unitCost, null);
    }

    /** The receipt entry {@link #postReceipt} would post for {@code totalValue} (STOCK_IN rule, else Dr stock / Cr GRNI). */
    public List<Line> receiptLines(String productId, BigDecimal totalValue) {
        List<Line> lines = totalValue.signum() > 0 ? resolveLines("STOCK_IN", productId, totalValue) : null;
        if (lines != null) {
            return stamp(lines, productId, null);
        }
        String v = JsNumbers.dec(totalValue);
        return List.of(stampLine(Line.debit(determination.mapped("stock_valuation"), v, "Stock receipt"), productId,
                null), Line.credit(determination.mapped("grni_accrued"), v, "GRNI accrual"));
    }

    /** The WIP account production posts to (falls back to stock valuation, like the production legs). */
    public String wipAccount() {
        return wipOr(determination.mapped("stock_valuation"));
    }

    /** Voucher a goods receipt against the supplier: Dr GRNI + Dr Input Tax / Cr AP. */
    public void postReceiptVoucher(String partnerId, BigDecimal netTotal, BigDecimal taxTotal, Instant date,
            String sourceType, String sourceId, String description, String postingKey) {
        postReceiptVoucher(partnerId, netTotal, taxTotal, date, sourceType, sourceId, description, postingKey, null,
                BigDecimal.ONE);
    }

    /**
     * As above for a foreign-currency PO: the amounts are functional; the AP line also carries the PO currency and its
     * amount (functional ÷ {@code rate}), so the payable is a foreign open item to FX revaluation and settlement
     * (spec P0-5; review 2026-11-15, P-4).
     */
    public void postReceiptVoucher(String partnerId, BigDecimal netTotal, BigDecimal taxTotal, Instant date,
            String sourceType, String sourceId, String description, String postingKey, String currencyCode,
            BigDecimal rate) {
        BigDecimal net = Money.dec(netTotal);
        BigDecimal tax = Money.dec(taxTotal);
        BigDecimal gross = net.add(tax);
        if (gross.signum() <= 0) {
            return;
        }
        String apAccount = determination.payableAccount(partnerPayable(partnerId));
        String grni = determination.mapped("grni_accrued");
        List<Line> lines = new ArrayList<>();
        if (net.signum() > 0) {
            lines.add(Line.debit(grni, JsNumbers.dec(net), "GRNI clearing"));
        }
        if (tax.signum() > 0) {
            lines.add(Line.debit(determination.mapped("tax_receivable"), JsNumbers.dec(tax), "Input tax"));
        }
        String label = description != null ? description : "Goods received";
        Line ap = new Line(apAccount, null, JsNumbers.dec(gross), partnerId, label, null, null, null);
        if (currencyCode != null && rate != null && rate.signum() > 0 && rate.compareTo(BigDecimal.ONE) != 0) {
            ap = ap.inCurrency(currencyCode, JsNumbers.dec(gross.divide(rate, 6, java.math.RoundingMode.HALF_UP)));
        }
        lines.add(ap);
        posting.post(PostingRequest.of("PURCH", date, label, sourceType, sourceId,
                postingKey != null ? postingKey : "receipt_voucher:" + sourceType + ":" + sourceId, lines));
    }

    /**
     * The account a purchase payment leaves: the drawer of the register shift for cash, else {@code accountId}, else the
     * account mapped for the method. Outside a shift it is never a register's drawer, as for a supplier payment.
     */
    public String purchasePaymentAccount(String method, String accountId, String cashSessionId) {
        String org = TenantContext.organizationId();
        String funds = TenderAccount.resolve(jdbc, determination, org, method, accountId, cashSessionId).accountId();
        if (cashSessionId == null) {
            TreasuryGuards.assertNotDrawerAccount(jdbc, org, funds, "A supplier payment");
        }
        return funds;
    }

    /**
     * The bank accounts and mobile-money wallets {@link #purchasePaymentAccount} accepts by name, for the picker of the
     * payment screen: id, code, name, accountType ({@code bank} serves transfers and cheques) and isDefault (used when
     * no account is named). In the company's currency; no AR / AP control account and no register drawer.
     */
    public List<Map<String, Object>> purchasePaymentAccounts() {
        String org = TenantContext.organizationId();
        List<Map<String, Object>> accounts = SqlRows.list(jdbc.sql("SELECT a.id, a.code, a.name, c.key AS \"accountType\""
                + " FROM \"Account\" a JOIN \"AccountCategory\" c ON c.id = a.\"categoryId\" JOIN \"Organization\" o"
                + " ON o.id = a.\"organizationId\" WHERE a.\"organizationId\" = ? AND c.key IN ('bank', 'mobile_money')"
                + " AND a.\"isPostable\" AND a.\"isActive\" AND a.\"deletedAt\" IS NULL AND a.\"deprecatedAt\" IS NULL"
                + " AND coalesce(a.\"controlAccountType\"::text, '') NOT IN ('ar', 'ap') AND (a.\"currencyId\" IS NULL"
                + " OR a.\"currencyId\" = o.\"currencyCode\") AND NOT EXISTS (SELECT 1 FROM \"CashRegister\" r WHERE"
                + " r.\"organizationId\" = a.\"organizationId\" AND r.\"defaultAccountId\" = a.id AND r.\"deletedAt\" IS"
                + " NULL) ORDER BY a.\"sortOrder\", a.code").param(org));
        String bank = determination.mappedOptional("default_bank");
        String wallet = determination.mappedOptional("mobile_money");
        for (Map<String, Object> a : accounts) {
            a.put("isDefault", a.get("id").equals("bank".equals(a.get("accountType")) ? bank : wallet));
        }
        return accounts;
    }

    /**
     * Cash of another currency handed over for a purchase, and the company's own cash that came back into
     * {@code changeAccountId} ({@code change}, zero when none did).
     */
    public record CashHanded(String currency, BigDecimal amount, String changeAccountId, BigDecimal change) {}

    /**
     * Settle a purchase: Dr AP / Cr {@code funds} (from {@link #purchasePaymentAccount}). A foreign PO's payment tags its
     * AP line with the PO currency and the amount paid in it, so it settles the currency balance the receipt voucher
     * raised and FX revaluation sees it as paid (review 2026-11-15, G-1 / P-4). FX-3: the AP line relieves
     * {@code amount} (carrying value) and the functional funds pay {@code cashAmount} (payment-date value); the
     * difference is realised FX on the designated FX accounts and the rate is snapshotted on the entry.
     *
     * <p>Paid in cash of another currency ({@code handed}, else {@code null}; ADR-S106 section 21): {@code cashAmount}
     * is what that cash was carried at, on a line with the amount handed over in its currency, and the change comes in
     * on a line of its own. What was settled and what came back, less the carrying value, is realised FX.
     */
    public Map<String, Object> postPurchasePayment(String funds, String partnerId, BigDecimal amount,
            String method, Instant date, String sourceType, String sourceId, String description, String postingKey,
            String currencyCode, BigDecimal foreignAmount, BigDecimal cashAmount,
            com.inventoryerp.accounting.application.CurrencyService.Resolution rate, CashHanded handed) {
        if (amount.signum() <= 0) {
            return null;
        }
        String apAccount = determination.payableAccount(partnerPayable(partnerId));
        String label = description != null ? description : "Purchase payment";
        String v = JsNumbers.dec(amount);
        Line ap = new Line(apAccount, v, null, partnerId, label, null, null, null);
        if (currencyCode != null && foreignAmount != null && foreignAmount.compareTo(amount) != 0) {
            ap = ap.inCurrency(currencyCode, JsNumbers.dec(foreignAmount));
        }
        Line out = Line.credit(funds, JsNumbers.dec(cashAmount), label);
        BigDecimal fx = amount.subtract(cashAmount);
        List<Line> lines = new java.util.ArrayList<>(List.of(ap));
        if (handed != null) {
            out = out.inCurrency(handed.currency(), JsNumbers.dec(handed.amount()));
            fx = fx.add(handed.change());
            if (handed.change().signum() > 0) {
                lines.add(Line.debit(handed.changeAccountId(), JsNumbers.dec(handed.change()), "Change · " + label));
            }
        }
        lines.add(out);
        String fxLabel = "Realised FX · " + label;
        if (fx.signum() > 0) {
            lines.add(Line.credit(determination.mapped("fx_gain"), JsNumbers.dec(fx), fxLabel));
        } else if (fx.signum() < 0) {
            lines.add(Line.debit(determination.mapped("fx_loss"), JsNumbers.dec(fx.negate()), fxLabel));
        }
        PostingRequest req = PostingRequest.of("cash".equals(method) ? "CASH" : "BANK", date, label, sourceType,
                sourceId, postingKey, lines);
        return rate == null ? posting.post(req) : posting.post(req, List.of(rate));
    }

    /** Negative-stock cost correction (AVCO): amount &gt; 0 → Dr COGS / Cr Stock Valuation, else the reverse. */
    public void postNegativeStockCostCorrection(String productId, BigDecimal amount, Instant date, String sourceType,
            String sourceId, String description) {
        postNegativeStockCostCorrection(productId, amount, date, sourceType, sourceId, description, null);
    }

    /** As above; {@code postingKey} makes the entry idempotent (one correction per stock move). */
    public void postNegativeStockCostCorrection(String productId, BigDecimal amount, Instant date, String sourceType,
            String sourceId, String description, String postingKey) {
        if (amount.signum() == 0) {
            return;
        }
        String name = productName(productId);
        BigDecimal magnitude = amount.abs();
        List<Line> lines = resolveLines("COGS_CORRECTION", productId, magnitude);
        if (lines == null) {
            String sv = determination.mapped("stock_valuation");
            String cogs = determination.mapped("cogs");
            String label = "Negative-stock cost correction · " + name;
            String v = JsNumbers.dec(magnitude);
            lines = amount.signum() > 0
                    ? List.of(Line.debit(cogs, v, label), Line.credit(sv, v, label))
                    : List.of(Line.debit(sv, v, label), Line.credit(cogs, v, label));
        }
        lines = stamp(lines, productId, null);
        post("INV", date, description != null ? description : "Negative-stock cost correction · " + name, sourceType,
                sourceId, postingKey, lines);
        log.warn("[stock] negative-stock cost correction {} posted for {} ({}:{})", JsNumbers.dec(amount), name,
                sourceType, sourceId);
    }

    /** One landed-cost line: share capitalised into stock and share already expensed. */
    /**
     * One product's landed charge: capitalised (stock, or the price-difference adjunct for STANDARD items), expensed
     * (cost of sales) and — STANDARD only — the share consumed by open production orders (WIP).
     */
    public record LandedLine(String productId, BigDecimal capitalized, BigDecimal expensed, BigDecimal wip) {

        public LandedLine(String productId, BigDecimal capitalized, BigDecimal expensed) {
            this(productId, capitalized, expensed, BigDecimal.ZERO);
        }
    }

    /**
     * The account a landed charge capitalises into: the product's stock account, or for a STANDARD-costed product the
     * inventory price-difference adjunct (the standard unit cost never moves; ADR-S031 AD-2b).
     */
    public String landedAccount(String productId, BigDecimal amount) {
        String method = jdbc.sql("SELECT \"costingMethod\"::text FROM \"Product\" WHERE id = ?").param(productId)
                .query(String.class).optional().orElse(null);
        if ("STANDARD".equals(method)) {
            return lineage.priceDifferenceAccount();
        }
        return stockAccount(productId, amount);
    }

    /** Landed cost: Dr Stock Valuation (on hand) + Dr COGS (consumed) / Cr the charge account. */
    public Map<String, Object> postLandedCost(List<LandedLine> landed, String creditAccountId, Instant date,
            String sourceType, String sourceId, String description) {
        List<Line> lines = new ArrayList<>();
        BigDecimal credit = Money.ZERO;
        BigDecimal cogsTotal = Money.ZERO;
        for (LandedLine l : landed) {
            BigDecimal cap = Money.dec(l.capitalized());
            BigDecimal exp = Money.dec(l.expensed());
            if (cap.signum() > 0) {
                lines.add(stampLine(Line.debit(landedAccount(l.productId(), cap), JsNumbers.dec(cap), description),
                        l.productId(), null));
                credit = credit.add(cap);
            }
            BigDecimal wip = Money.dec(l.wip());
            if (wip.signum() > 0) {
                lines.add(Line.debit(determination.mapped("wip"), JsNumbers.dec(wip), description + " · open WIP"));
                credit = credit.add(wip);
            }
            if (exp.signum() > 0) {
                cogsTotal = cogsTotal.add(exp);
                credit = credit.add(exp);
            }
        }
        if (cogsTotal.signum() > 0) {
            lines.add(Line.debit(determination.mapped("cogs"), JsNumbers.dec(cogsTotal),
                    description + " · already consumed"));
        }
        if (credit.signum() <= 0) {
            return null;
        }
        lines.add(Line.credit(creditAccountId, JsNumbers.dec(credit), description));
        return posting.post(PostingRequest.of("INV", date, description, sourceType, sourceId,
                "inventory:landed_cost:" + TenantContext.organizationId() + ":" + sourceId, lines));
    }

    /** The stock account a product's receipts debit (STOCK_IN rule, else {@code stock_valuation}). */
    public String stockAccount(String productId, BigDecimal amount) {
        List<Line> ruled = resolveLines("STOCK_IN", productId, amount.signum() > 0 ? amount : BigDecimal.ONE);
        if (ruled != null) {
            for (Line r : ruled) {
                if (r.debit() != null && Money.dec(r.debit()).signum() > 0) {
                    return r.accountId();
                }
            }
        }
        return determination.mapped("stock_valuation");
    }

    /**
     * Landed cost voucher (ADR-S007): Dr stock per product (capitalised share) + Dr COGS (consumed share, tagged with
     * {@code cogsCostCenterId}) + the caller's other lines (expensed charges, recoverable tax, credits). Must balance.
     */
    public Map<String, Object> postLandedVoucher(List<LandedLine> landed, String cogsCostCenterId, List<Line> other,
            Instant date, String sourceId, String description) {
        List<Line> lines = landedVoucherLines(landed, cogsCostCenterId, other, description);
        if (lines.size() < 2) {
            return null;
        }
        return posting.post(PostingRequest.of("INV", date, description, "landed_cost_voucher", sourceId,
                "inventory:landed_cost_voucher:" + TenantContext.organizationId() + ":" + sourceId, lines));
    }

    /** The journal lines {@link #postLandedVoucher} posts (LC-5 preview shows them without posting). */
    public List<Line> landedVoucherLines(List<LandedLine> landed, String cogsCostCenterId, List<Line> other,
            String description) {
        List<Line> lines = new ArrayList<>();
        BigDecimal cogsTotal = Money.ZERO;
        // R3: one capitalisation line per account and product (stamped with the product), WIP per account.
        Map<List<String>, BigDecimal> byAccount = new java.util.LinkedHashMap<>();
        BigDecimal wipTotal = Money.ZERO;
        for (LandedLine l : landed) {
            BigDecimal cap = Money.dec(l.capitalized());
            if (cap.signum() != 0) {
                byAccount.merge(java.util.Arrays.asList(landedAccount(l.productId(), cap.abs()), l.productId()), cap,
                        BigDecimal::add);
            }
            cogsTotal = cogsTotal.add(Money.dec(l.expensed()));
            wipTotal = wipTotal.add(Money.dec(l.wip()));
        }
        if (wipTotal.signum() != 0) {
            byAccount.merge(java.util.Arrays.asList(determination.mapped("wip"), null), wipTotal, BigDecimal::add);
        }
        // A credit voucher (LC-1) has negative amounts: they are credits on the same accounts.
        byAccount.forEach((key, v) -> {
            if (v.signum() > 0) {
                lines.add(stampLine(Line.debit(key.get(0), JsNumbers.dec(v), description), key.get(1), null));
            } else if (v.signum() < 0) {
                lines.add(stampLine(Line.credit(key.get(0), JsNumbers.dec(v.negate()), description), key.get(1),
                        null));
            }
        });
        if (cogsTotal.signum() > 0) {
            lines.add(new Line(determination.mapped("cogs"), JsNumbers.dec(cogsTotal), null, null,
                    description + " · already consumed", null, cogsCostCenterId, null));
        } else if (cogsTotal.signum() < 0) {
            lines.add(new Line(determination.mapped("cogs"), null, JsNumbers.dec(cogsTotal.negate()), null,
                    description + " · already consumed", null, cogsCostCenterId, null));
        }
        lines.addAll(other);
        return lines;
    }

    /**
     * After reversing a voucher: the part of a capitalisation that could no longer be taken out of stock (sold since)
     * moves from stock back to COGS — Dr stock / Cr COGS per product — so the GL keeps tying to the sub-ledger.
     */
    public Map<String, Object> postLandedReclass(Map<String, BigDecimal> unabsorbedByProduct, String cogsCostCenterId,
            Instant date, String sourceId, String description) {
        List<Line> lines = new ArrayList<>();
        BigDecimal total = Money.ZERO;
        for (Map.Entry<String, BigDecimal> e : unabsorbedByProduct.entrySet()) {
            if (e.getValue().signum() > 0) {
                lines.add(stampLine(Line.debit(landedAccount(e.getKey(), e.getValue()), JsNumbers.dec(e.getValue()),
                        description), e.getKey(), null));
                total = total.add(e.getValue());
            }
        }
        if (total.signum() <= 0) {
            return null;
        }
        lines.add(new Line(determination.mapped("cogs"), null, JsNumbers.dec(total), null, description, null,
                cogsCostCenterId, null));
        return posting.post(PostingRequest.of("INV", date, description, "landed_cost_voucher_reversal", sourceId,
                "inventory:landed_cost_reclass:" + TenantContext.organizationId() + ":" + sourceId, lines));
    }

    /** Count/adjustment variance: gain → ADJUSTMENT_GAIN, loss → ADJUSTMENT_LOSS. */
    public void postAdjustment(String productId, BigDecimal delta, BigDecimal unitCost, Instant date, String sourceType,
            String sourceId, String description) {
        postAdjustment(productId, delta, unitCost, date, sourceType, sourceId, description, false);
    }

    /**
     * As {@link #postAdjustment(String, BigDecimal, BigDecimal, Instant, String, String, String)}; {@code opening}
     * (owner decision D5): an opening count's variance is opening stock, so its other side is the opening-balance
     * equity account (the one the GL opening balance balances against), never the stock adjustment income / expense.
     */
    public void postAdjustment(String productId, BigDecimal delta, BigDecimal unitCost, Instant date, String sourceType,
            String sourceId, String description, boolean opening) {
        if (delta.signum() == 0) {
            return;
        }
        BigDecimal totalValue = unitCost.multiply(delta.abs());
        if (totalValue.signum() <= 0) {
            return;
        }
        postAdjustmentAt(productId, null, delta, unitCost, date, sourceType, sourceId, description, opening);
    }

    /**
     * As {@link #postAdjustment(String, BigDecimal, BigDecimal, Instant, String, String, String, boolean)} for a
     * movement at {@code locationId}: its stock lines carry the location, and at a transit location with goods in
     * transit separated (IPR S13) they post to the transit account.
     */
    public void postAdjustmentAt(String productId, String locationId, BigDecimal delta, BigDecimal unitCost,
            Instant date, String sourceType, String sourceId, String description, boolean opening) {
        postAdjustmentAt(productId, locationId, delta, unitCost, date, sourceType, sourceId, description, opening,
                null);
    }

    /**
     * As {@link #postAdjustmentAt(String, String, BigDecimal, BigDecimal, Instant, String, String, String, boolean)}
     * for an adjustment of {@code reason} ({@code StockAdjustmentReason} value, null = none): K2 (IPR S13) posts the
     * gain / loss side to the reason's account mapping when the organisation mapped it ({@link #reasonAccountKey}).
     */
    public void postAdjustmentAt(String productId, String locationId, BigDecimal delta, BigDecimal unitCost,
            Instant date, String sourceType, String sourceId, String description, boolean opening, String reason) {
        BigDecimal totalValue = unitCost.multiply(delta.abs());
        if (delta.signum() == 0 || totalValue.signum() <= 0) {
            return;
        }
        boolean gain = delta.signum() > 0;
        List<Line> lines = adjustmentLines(productId, gain, totalValue, opening ? null : reason);
        String text = description != null ? description : "Stock adjustment";
        if (!opening) {
            post("ADJ", date, text, sourceType, sourceId, null, stamp(lines, productId, locationId));
            return;
        }
        OpeningEntries.Target target = openings.target("ADJ");
        openings.post(target, PostingRequest.of(target.journalCode(), date, text, sourceType, sourceId, null,
                stamp(openingLines(lines, gain, target.equityAccountId()), productId, locationId)));
    }

    /**
     * K2 (IPR S13): the optional account mapping that takes the gain / loss side of an adjustment of {@code reason}
     * ({@code StockAdjustmentReason} value). Null = no own account (other, none): the posting rule / stock adjustment
     * income or expense, as before. A loss debits the account and a gain credits it, so a gain under a loss reason
     * (a theft or damage recount) reverses that expense and a loss under {@code found} reverses that income.
     */
    static String reasonAccountKey(String reason, boolean gain) {
        if (reason == null) {
            return null;
        }
        return switch (reason) {
            case "cycle_count", "initial_count" -> gain ? "stock_count_gain_income" : "stock_count_loss_expense";
            case "damaged" -> "stock_damage_expense";
            case "theft" -> "stock_theft_expense";
            case "expired" -> "stock_expiry_expense";
            case "found" -> "stock_found_income";
            default -> null;
        };
    }

    /** The journal lines of a count / adjustment variance (rule, else mappings; reason account). */
    private List<Line> adjustmentLines(String productId, boolean gain, BigDecimal totalValue, String reason) {
        List<Line> lines = resolveLines(gain ? "ADJUSTMENT_GAIN" : "ADJUSTMENT_LOSS", productId, totalValue);
        if (lines == null) {
            String sv = determination.mapped("stock_valuation");
            String v = JsNumbers.dec(totalValue);
            lines = gain
                    ? List.of(Line.debit(sv, v, "Stock variance gain"),
                            Line.credit(determination.mapped("stock_adjustment_income"), v, "Stock variance gain"))
                    : List.of(Line.debit(determination.mapped("stock_adjustment_expense"), v, "Stock variance loss"),
                            Line.credit(sv, v, "Stock variance loss"));
        }
        // K2 (IPR S13): the gain (credit) / loss (debit) side moves to the reason's own account when it is mapped;
        // unmapped, the rule / default account stays (an existing organisation posts exactly as before).
        String key = reasonAccountKey(reason, gain);
        String own = key == null ? null : determination.mappedOptional(key);
        if (own != null) {
            lines = lines.stream().map(l -> (gain ? l.credit() != null : l.debit() != null)
                    ? new Line(own, l.debit(), l.credit(), l.partnerId(), l.description(), l.branchId(),
                            l.costCenterId(), l.dimensions())
                    : l).toList();
        }
        return lines;
    }

    /** The inventory side keeps its account; the gain (credit) / loss (debit) side moves to opening equity. */
    private static List<Line> openingLines(List<Line> lines, boolean gain, String equity) {
        return lines.stream().map(l -> (gain ? l.credit() != null : l.debit() != null)
                ? new Line(equity, l.debit(), l.credit(), l.partnerId(), "Opening stock", l.branchId(),
                        l.costCenterId(), l.dimensions())
                : l).toList();
    }

    private OpeningEntries openings;

    /** ADR-S108: where the other side of opening stock goes (setter: keeps the constructor). */
    @org.springframework.beans.factory.annotation.Autowired
    void setOpenings(OpeningEntries openings) {
        this.openings = openings;
    }

    private com.inventoryerp.accounting.application.AccountResolverService accounts;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAccounts(com.inventoryerp.accounting.application.AccountResolverService accounts) {
        this.accounts = accounts;
    }

    /**
     * IPR E1: why a count variance of sign {@code delta} for {@code productId} could not be posted, without throwing.
     * A throw out of this bean (class-level {@code @Transactional(MANDATORY)}) marks the caller's whole transaction
     * rollback-only, which a JDBC savepoint does not undo, so the engine's late count correction asks first: the
     * lines must resolve (posting rule, else account mappings; equity for an opening count) to accounts of this
     * organisation that accept postings. Null = postable. The checks run on non-transactional collaborators only.
     */
    public String adjustmentPostingProblem(String productId, BigDecimal delta, boolean opening) {
        return adjustmentPostingProblem(productId, delta, opening, null);
    }

    /** As {@link #adjustmentPostingProblem(String, BigDecimal, boolean)} for an adjustment of {@code reason} (K2). */
    public String adjustmentPostingProblem(String productId, BigDecimal delta, boolean opening, String reason) {
        if (delta == null || delta.signum() == 0) {
            return null;
        }
        try {
            boolean gain = delta.signum() > 0;
            List<Line> lines = adjustmentLines(productId, gain, BigDecimal.ONE, opening ? null : reason);
            if (opening) {
                lines = openingLines(lines, gain, openings.target("ADJ").equityAccountId());
            }
            if (accounts != null) {
                java.util.Set<String> ids = new java.util.LinkedHashSet<>();
                lines.forEach(l -> ids.add(l.accountId()));
                Map<String, com.inventoryerp.accounting.application.AccountResolverService.AccountMeta> metas =
                        accounts.meta(ids);
                for (String id : ids) {
                    var meta = metas.get(id);
                    if (meta == null) {
                        return "Account " + id + " does not exist in this organization";
                    }
                    com.inventoryerp.accounting.application.AccountResolverService.assertPostable(meta, true);
                }
            }
            return null;
        } catch (RuntimeException e) {
            return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        }
    }

    /** Inter-location transfer: STOCK_TRANSFER_OUT and STOCK_TRANSFER_IN rule entries (no fallback). */
    public void postTransfer(String productId, BigDecimal totalValue, String fromLocationId, String toLocationId,
            Instant date, String sourceType, String sourceId, String description) {
        if (totalValue.signum() <= 0) {
            return;
        }
        String name = productName(productId);
        List<Line> out = resolveLines("STOCK_TRANSFER_OUT", productId, totalValue);
        if (out != null && !out.isEmpty()) {
            post("INV", date, description != null ? description : "Transfer out · " + name, sourceType, sourceId,
                    null, stamp(out, productId, fromLocationId));
        }
        List<Line> in = resolveLines("STOCK_TRANSFER_IN", productId, totalValue);
        if (in != null && !in.isEmpty()) {
            post("INV", date, description != null ? description : "Transfer in · " + name, sourceType, sourceId,
                    null, stamp(in, productId, toLocationId));
        }
        if ((out == null || out.isEmpty()) && (in == null || in.isEmpty())) {
            postTransitMove(productId, totalValue, fromLocationId, toLocationId, date, sourceType, sourceId,
                    description, name);
        }
    }

    /**
     * IPR S13 (goods in transit, opt-in via {@code inventory.transitGlSeparation} + the {@code stock_in_transit}
     * mapping): with no transfer posting rules, a transfer into a transit location moves its value from the stock
     * account to goods in transit (Dr transit / Cr stock), and one out of a transit location moves it back. Both lines
     * resolve the product's stock account and {@link #stamp} turns the transit side into the transit account, so a
     * transfer between two ordinary locations (both sides the same account) posts nothing, as before.
     */
    private void postTransitMove(String productId, BigDecimal totalValue, String fromLocationId, String toLocationId,
            Instant date, String sourceType, String sourceId, String description, String name) {
        if (valuation.transitAccountId() == null
                || valuation.isTransitLocation(fromLocationId) == valuation.isTransitLocation(toLocationId)) {
            return;
        }
        boolean dispatch = valuation.isTransitLocation(toLocationId);
        String v = JsNumbers.dec(totalValue);
        String label = (dispatch ? "Goods in transit · " : "Goods arrived · ") + name;
        String account = stockAccount(productId, totalValue);
        List<Line> lines = new ArrayList<>(stamp(List.of(Line.debit(account, v, label)), productId, toLocationId));
        lines.addAll(stamp(List.of(Line.credit(account, v, label)), productId, fromLocationId));
        post("INV", date, description != null ? description : label, sourceType, sourceId, null, lines);
    }

    /** Return to supplier: Dr GRNI / Cr Stock Valuation. */
    public void postReturnToSupplier(String productId, BigDecimal totalValue, Instant date, String sourceType,
            String sourceId, String description) {
        simple("RETURN_TO_SUPPLIER", productId, totalValue, date, sourceType, sourceId, description,
                "Return to supplier · ", "grni_accrued", "stock_valuation", true);
    }

    /** Internal consumption: Dr default expense / Cr Stock Valuation. */
    public void postInternalConsumption(String productId, BigDecimal totalValue, Instant date, String sourceType,
            String sourceId, String description) {
        simple("INTERNAL_CONSUMPTION", productId, totalValue, date, sourceType, sourceId, description,
                "Internal consumption · ", "default_expense", "stock_valuation", false);
    }

    /** Promo sample: Dr adjustment expense / Cr Stock Valuation. */
    public void postPromoSample(String productId, BigDecimal totalValue, Instant date, String sourceType,
            String sourceId, String description) {
        simple("PROMO_SAMPLE", productId, totalValue, date, sourceType, sourceId, description, "Promo sample · ",
                "stock_adjustment_expense", "stock_valuation", false);
    }

    /** Production consume: Dr WIP / Cr Stock Valuation. */
    public void postProductionConsume(String productId, BigDecimal totalValue, Instant date, String sourceType,
            String sourceId, String description) {
        if (totalValue.signum() <= 0) {
            return;
        }
        String name = productName(productId);
        List<Line> lines = resolveLines("PRODUCTION_CONSUME", productId, totalValue);
        if (lines == null) {
            String sv = determination.mapped("stock_valuation");
            String wip = wipOr(sv);
            String v = JsNumbers.dec(totalValue);
            lines = List.of(Line.debit(wip, v, "Production consume · " + name),
                    Line.credit(sv, v, "Production consume · " + name));
        }
        lines = stamp(lines, productId, null);
        post("INV", date, description != null ? description : "Production consume · " + name, sourceType, sourceId,
                null, lines);
    }

    /**
     * Production reversal (audit S-4): the stock leaves at the value the engine issued it at ({@code issuedValue}, Cr
     * Stock Valuation, so the GL follows the stock ledger) while WIP takes back what the output credited out of it
     * ({@code wipValue}); a difference (the item's cost moved since the output) is a stock adjustment gain / loss.
     */
    public void postProductionReversal(String productId, BigDecimal issuedValue, BigDecimal wipValue, Instant date,
            String sourceType, String sourceId, String description) {
        BigDecimal issued = issuedValue.signum() > 0 ? issuedValue : BigDecimal.ZERO;
        BigDecimal wipBack = wipValue.signum() > 0 ? wipValue : BigDecimal.ZERO;
        if (issued.signum() == 0 && wipBack.signum() == 0) {
            return;
        }
        String name = productName(productId);
        String label = description != null ? description : "Production reversal · " + name;
        String sv = determination.mapped("stock_valuation");
        String wip = wipOr(sv);
        List<Line> lines = new ArrayList<>();
        List<Line> consume = issued.signum() > 0 ? resolveLines("PRODUCTION_CONSUME", productId, issued) : null;
        if (consume != null) {
            lines.addAll(consume);
        } else if (issued.signum() > 0) {
            String v = JsNumbers.dec(issued);
            lines.add(Line.debit(wip, v, "Production consume · " + name));
            lines.add(Line.credit(sv, v, "Production consume · " + name));
        }
        BigDecimal diff = wipBack.subtract(issued);
        if (diff.signum() != 0) {
            String v = JsNumbers.dec(diff.abs());
            String text = "Production reversal cost difference · " + name;
            if (diff.signum() > 0) {
                lines.add(Line.debit(wip, v, text));
                lines.add(Line.credit(determination.mapped("stock_adjustment_income"), v, text));
            } else {
                lines.add(Line.debit(determination.mapped("stock_adjustment_expense"), v, text));
                lines.add(Line.credit(wip, v, text));
            }
        }
        post("INV", date, label, sourceType, sourceId, null, stamp(lines, productId, null));
    }

    /** Production output: Dr Stock Valuation / Cr WIP. */
    public void postProductionOutput(String productId, BigDecimal totalValue, Instant date, String sourceType,
            String sourceId, String description) {
        if (totalValue.signum() <= 0) {
            return;
        }
        String name = productName(productId);
        List<Line> lines = resolveLines("PRODUCTION_OUTPUT", productId, totalValue);
        if (lines == null) {
            String sv = determination.mapped("stock_valuation");
            String wip = wipOr(sv);
            String v = JsNumbers.dec(totalValue);
            lines = List.of(Line.debit(sv, v, "Production output · " + name),
                    Line.credit(wip, v, "Production output · " + name));
        }
        lines = stamp(lines, productId, null);
        post("INV", date, description != null ? description : "Production output · " + name, sourceType, sourceId,
                null, lines);
    }

    /** Production scrap write-off: Dr Stock Adjustment Expense / Cr WIP. */
    public void postProductionScrap(BigDecimal totalValue, Instant date, String sourceType, String sourceId,
            String description) {
        if (totalValue.signum() <= 0) {
            return;
        }
        String label = description != null ? description : "Production scrap";
        String v = JsNumbers.dec(totalValue);
        posting.post(PostingRequest.of("INV", date, label, sourceType, sourceId, null,
                List.of(Line.debit(determination.mapped("stock_adjustment_expense"), v, label),
                        Line.credit(determination.mapped("wip"), v, label))));
    }

    /**
     * Review 2026-11-17 (rework costing): takes back a {@link #postProductionScrap} loss when its order is reversed —
     * Dr WIP / Cr Stock Adjustment Expense.
     */
    public void postProductionScrapReversal(BigDecimal totalValue, Instant date, String sourceType, String sourceId,
            String description) {
        if (totalValue.signum() <= 0) {
            return;
        }
        String label = description != null ? description : "Production scrap reversed";
        String v = JsNumbers.dec(totalValue);
        posting.post(PostingRequest.of("INV", date, label, sourceType, sourceId, null,
                List.of(Line.debit(determination.mapped("wip"), v, label),
                        Line.credit(determination.mapped("stock_adjustment_expense"), v, label))));
    }

    /** Overhead absorption: Dr WIP / Cr Overhead Absorbed. */
    public void postOverheadAbsorption(BigDecimal totalValue, Instant date, String sourceType, String sourceId,
            String description) {
        if (totalValue.signum() <= 0) {
            return;
        }
        String label = description != null ? description : "Overhead absorbed";
        String v = JsNumbers.dec(totalValue);
        posting.post(PostingRequest.of("INV", date, label, sourceType, sourceId, null,
                List.of(Line.debit(determination.mapped("wip"), v, label),
                        Line.credit(determination.mapped("overhead_absorbed"), v, label))));
    }

    /**
     * Overhead absorption undone (production order reversed, review 2026-11-17 ACR-5): Dr Overhead Absorbed / Cr WIP,
     * the mirror of {@link #postOverheadAbsorption}.
     */
    public void postOverheadAbsorptionReversal(BigDecimal totalValue, Instant date, String sourceType, String sourceId,
            String description) {
        if (totalValue.signum() <= 0) {
            return;
        }
        String label = description != null ? description : "Overhead absorption reversed";
        String v = JsNumbers.dec(totalValue);
        posting.post(PostingRequest.of("INV", date, label, sourceType, sourceId, null,
                List.of(Line.debit(determination.mapped("overhead_absorbed"), v, label),
                        Line.credit(determination.mapped("wip"), v, label))));
    }

    // ------------------------------------------------------------------ product dimension (hardening R3)

    /**
     * Hardening R3 (2026-11-23): stamp the product (and the location, when given) on every line of {@code lines} that
     * posts to an inventory account (the accounts of the GL tie-out,
     * {@link InventoryValuationService#inventoryAccountIds}), as the reserved dimension keys
     * {@link InventoryValuationService#PRODUCT_DIMENSION} / {@link InventoryValuationService#LOCATION_DIMENSION}. Other
     * lines and existing dimensions are kept. The per-product GL check of the integrity report sums stock-account lines
     * by this key.
     */
    public List<Line> stamp(List<Line> lines, String productId, String locationId) {
        if (productId == null || lines == null || lines.isEmpty()) {
            return lines;
        }
        Set<String> stock = new HashSet<>(valuation.inventoryAccountIds());
        // IPR S13 (opt-in): at a transit location the stock side posts to goods in transit (stock_in_transit) instead
        // of the stock account (value-only adjunct accounts — price difference, NRV — keep theirs).
        String transit = locationId != null ? valuation.transitAccountId() : null;
        if (transit != null && !valuation.isTransitLocation(locationId)) {
            transit = null;
        }
        Set<String> adjunct = transit == null ? Set.of() : new HashSet<>(adjunctAccounts());
        List<Line> out = new ArrayList<>(lines.size());
        for (Line l : lines) {
            Line line = l;
            if (transit != null && stock.contains(l.accountId()) && !adjunct.contains(l.accountId())) {
                line = new Line(transit, l.debit(), l.credit(), l.partnerId(), l.description(), l.branchId(),
                        l.costCenterId(), l.dimensions(), l.currencyId(), l.foreignAmount());
            }
            out.add(stock.contains(l.accountId()) ? stampLine(line, productId, locationId) : line);
        }
        return out;
    }

    /** CM-1 value-only adjunct accounts (price difference, NRV allowance) of this organisation. */
    private List<String> adjunctAccounts() {
        return jdbc.sql("SELECT \"accountId\" FROM \"AccountMapping\" WHERE \"organizationId\" = ? AND key IN"
                + " ('inventory_price_difference', 'inventory_nrv_allowance')").param(TenantContext.organizationId())
                .query(String.class).list();
    }

    /** {@code line} with the product (and location) dimension keys added; a key the line already carries is kept. */
    public static Line stampLine(Line line, String productId, String locationId) {
        if (productId == null) {
            return line;
        }
        Map<String, Object> dims = line.dimensions() == null ? new LinkedHashMap<>()
                : new LinkedHashMap<>(line.dimensions());
        dims.putIfAbsent(InventoryValuationService.PRODUCT_DIMENSION, productId);
        if (locationId != null) {
            dims.putIfAbsent(InventoryValuationService.LOCATION_DIMENSION, locationId);
        }
        return new Line(line.accountId(), line.debit(), line.credit(), line.partnerId(), line.description(),
                line.branchId(), line.costCenterId(), dims, line.currencyId(), line.foreignAmount());
    }

    // ------------------------------------------------------------------ helpers

    /** Rule-engine lines, or {@code null} when no rule is configured (caller falls back). */
    private List<Line> resolveLines(String movementType, String productId, BigDecimal totalValue) {
        try {
            return rules.resolve(movementType, productId, totalValue, null);
        } catch (ApiException err) {
            if (String.valueOf(err.getMessage()).contains("No posting rule configured")) {
                log.warn("No posting rule for {}, falling back to AccountMapping defaults", movementType);
                return null;
            }
            throw err;
        }
    }

    /**
     * The AccountMapping default of an issue whose movement type has no posting rule. IPR GL-4 (deviation from Nest,
     * which sent every type other than the four write-off types to COGS): a return to supplier credits stock against
     * GRNI and a production consumption against WIP, the same accounts as their default rules and as
     * {@link #postReturnToSupplier} / {@link #postProductionConsume}; a movement type with no known default fails
     * closed instead of silently landing in COGS.
     */
    private List<Line> fallbackLinesIssue(String movementType, BigDecimal totalValue, String productName) {
        String v = JsNumbers.dec(totalValue);
        String mt = movementType == null ? "STOCK_OUT" : movementType;
        String sv = determination.mapped("stock_valuation");
        return switch (mt) {
            case "WASTE", "EXPIRY_WRITE_OFF", "INTERNAL_CONSUMPTION", "PROMO_SAMPLE" -> {
                // IPR S13: waste and expiry write-offs go to their own expense account when it is mapped.
                String own = "WASTE".equals(mt) ? determination.mappedOptional("stock_waste_expense")
                        : "EXPIRY_WRITE_OFF".equals(mt) ? determination.mappedOptional("stock_expiry_expense") : null;
                String expense = own != null ? own : determination.mapped("stock_adjustment_expense");
                yield List.of(Line.debit(expense, v, mt + " · " + productName),
                        Line.credit(sv, v, mt + " · " + productName));
            }
            case "RETURN_TO_SUPPLIER" -> List.of(Line.debit(determination.mapped("grni_accrued"), v,
                    "Return to supplier · " + productName), Line.credit(sv, v, "Return to supplier · " + productName));
            case "PRODUCTION_CONSUME" -> List.of(Line.debit(wipOr(sv), v, "Production consume · " + productName),
                    Line.credit(sv, v, "Production consume · " + productName));
            case "STOCK_OUT" -> List.of(Line.debit(determination.mapped("cogs"), v, "COGS · " + productName),
                    Line.credit(sv, v, "Stock issue · " + productName));
            default -> throw ApiException.badRequest("No posting rule or default account is configured for stock"
                    + " movements of type " + mt + "; add a posting rule for it under Inventory > Posting rules");
        };
    }

    private void simple(String movementType, String productId, BigDecimal totalValue, Instant date, String sourceType,
            String sourceId, String description, String labelPrefix, String debitKey, String creditKey,
            boolean creditFirst) {
        if (totalValue.signum() <= 0) {
            return;
        }
        String name = productName(productId);
        List<Line> lines = resolveLines(movementType, productId, totalValue);
        if (lines == null) {
            String v = JsNumbers.dec(totalValue);
            String label = ("RETURN_TO_SUPPLIER".equals(movementType) ? "Return to supplier · "
                    : "INTERNAL_CONSUMPTION".equals(movementType) ? "Internal use · " : labelPrefix) + name;
            String debit = determination.mapped(debitKey);
            String credit = determination.mapped(creditKey);
            lines = creditFirst
                    ? List.of(Line.credit(credit, v, label), Line.debit(debit, v, label))
                    : List.of(Line.debit(debit, v, label), Line.credit(credit, v, label));
        }
        lines = stamp(lines, productId, null);
        post("INV", date, description != null ? description : labelPrefix + name, sourceType, sourceId, null, lines);
    }

    private void post(String journal, Instant date, String description, String sourceType, String sourceId,
            String postingKey, List<Line> lines) {
        if (lines.isEmpty()) {
            return;
        }
        posting.post(PostingRequest.of(journal, date, description, sourceType, sourceId, postingKey, lines));
    }

    /**
     * Wave C (audit 2026-12-03): work in progress is its own account. Falling back to stock valuation made consume and
     * output post Dr SV / Cr SV, so production netted to zero and WIP never showed; an unmapped {@code wip} now refuses
     * the posting with the mapping's own message. {@code fallback} is kept for the callers' signatures only.
     */
    private String wipOr(String fallback) {
        return determination.mapped("wip");
    }

    private Map<String, Object> product(String productId) {
        return SqlRows.one(jdbc.sql("SELECT * FROM \"Product\" WHERE id = ? AND \"organizationId\" = ?"
                        + " AND \"deletedAt\" IS NULL LIMIT 1")
                .params(productId, TenantContext.organizationId()));
    }

    private String productName(String productId) {
        Map<String, Object> p = product(productId);
        return p == null ? productId : (String) p.get("name");
    }

    /** The payable accounts a supplier's AP lines can sit on: the default payable and the supplier's own, if any. */
    public List<String> supplierPayableAccounts(String partnerId) {
        List<String> accounts = new ArrayList<>();
        accounts.add(determination.payableAccount(null));
        String own = partnerPayable(partnerId);
        if (own != null && !accounts.contains(own)) {
            accounts.add(own);
        }
        return accounts;
    }

    /**
     * What the AP ledger says is still owed to a supplier, in functional currency: the credits less the debits of every
     * posted journal line tagged with the supplier on its {@linkplain #supplierPayableAccounts payable accounts}. This
     * is the supplier ledger's measure ({@code GET /vendor-bills/suppliers/:id/ledger}), so it counts receipts, bills,
     * payments, returns to the vendor and claim credits.
     */
    public BigDecimal supplierOpenPayable(String partnerId) {
        if (partnerId == null) {
            return Money.ZERO;
        }
        return Money.dec(jdbc.sql("SELECT COALESCE(SUM(l.\"baseCredit\" - l.\"baseDebit\"), 0) FROM \"JournalLine\" l"
                        + " JOIN \"JournalEntry\" e ON e.id = l.\"journalEntryId\" WHERE l.\"organizationId\" = ?"
                        + " AND l.\"partnerId\" = ? AND l.\"accountId\" = ANY(?::text[])"
                        + " AND e.status IN ('posted', 'reversed')")
                .params(TenantContext.organizationId(), partnerId,
                        supplierPayableAccounts(partnerId).toArray(String[]::new))
                .query(BigDecimal.class).single());
    }

    private String partnerPayable(String partnerId) {
        if (partnerId == null) {
            return null;
        }
        return jdbc.sql("SELECT \"payableAccountId\" FROM \"Partner\" WHERE id = ? AND \"organizationId\" = ?"
                        + " AND \"deletedAt\" IS NULL")
                .params(partnerId, TenantContext.organizationId()).query(String.class).optional().orElse(null);
    }

    private static Quant quant(Map<String, Object> stockItem) {
        return stockItem == null ? null
                : new Quant((BigDecimal) stockItem.get("quantity"), (BigDecimal) stockItem.get("runningAverageCost"));
    }
}
