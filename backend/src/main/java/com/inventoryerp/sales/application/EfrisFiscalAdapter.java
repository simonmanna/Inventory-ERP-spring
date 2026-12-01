package com.inventoryerp.sales.application;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * R-series (docs/spec/pos-retail.md "EFRIS"): the URA EFRIS adapter ({@code SalesSettings.fiscalProvider = efris}).
 *
 * <p>It talks to the taxpayer's EFRIS <b>offline-mode enabler</b> (the URA-supplied local service that holds the
 * device's keys, signs requests and forwards them to EFRIS, queuing while the internet is down), so this adapter sends
 * the plain JSON envelope: {@code data.content} = base64 of the business JSON, {@code globalInfo.interfaceCode} =
 * {@code T109} (upload invoice / receipt), {@code T110} (credit note application) or {@code T106} (query by the
 * seller's reference, the lookup). Every request carries the outbox {@code requestRef} as the seller's reference, so a
 * lookup after a timeout finds an invoice the enabler already accepted.
 *
 * <p>Configuration ({@code fiscal.efris.*}, environment {@code FISCAL_EFRIS_*}): {@code url} of the enabler,
 * {@code tin}, {@code device-no}, {@code legal-name}, {@code commodity-code} (default UNSPSC goods category for items
 * without one), {@code unit-code} (default EFRIS unit of measure), {@code timeout-seconds}. Without a {@code url} every
 * submission is rejected with a message, never sent. Must be certified against the URA sandbox before it is enabled
 * for an organisation; the default provider stays {@code none}.
 */
@Component
public class EfrisFiscalAdapter implements FiscalDocumentPort {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final DateTimeFormatter ISSUED = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final String url;
    private final String tin;
    private final String deviceNo;
    private final String legalName;
    private final String commodityCode;
    private final String unitCode;
    private final Duration timeout;
    private final HttpClient http;

    public EfrisFiscalAdapter(@Value("${fiscal.efris.url:}") String url, @Value("${fiscal.efris.tin:}") String tin,
            @Value("${fiscal.efris.device-no:}") String deviceNo, @Value("${fiscal.efris.legal-name:}") String legalName,
            @Value("${fiscal.efris.commodity-code:}") String commodityCode,
            @Value("${fiscal.efris.unit-code:PP}") String unitCode,
            @Value("${fiscal.efris.timeout-seconds:20}") int timeoutSeconds) {
        this.url = url == null ? "" : url.trim();
        this.tin = tin;
        this.deviceNo = deviceNo;
        this.legalName = legalName;
        this.commodityCode = commodityCode;
        this.unitCode = unitCode;
        this.timeout = Duration.ofSeconds(Math.max(1, timeoutSeconds));
        this.http = HttpClient.newBuilder().connectTimeout(this.timeout).build();
    }

    @Override
    public String provider() {
        return "efris";
    }

    /** A lookup is authoritative once the enabler had time to forward the request. */
    @Override
    public Duration settlement() {
        return Duration.ofMinutes(5);
    }

    @Override
    public Result submit(Request request) {
        if (url.isEmpty() || blank(tin) || blank(deviceNo)) {
            return Result.rejected("EFRIS is not configured: set fiscal.efris.url, tin and device-no");
        }
        boolean credit = "credit_note".equals(request.operation());
        if (!credit && !"issue".equals(request.operation())) {
            return Result.rejected("EFRIS does not support the operation " + request.operation());
        }
        Map<String, Object> content = credit ? creditNote(request) : invoice(request);
        JsonNode answer = call(credit ? "T110" : "T109", content);
        String code = answer.path("returnStateInfo").path("returnCode").asString("");
        String message = answer.path("returnStateInfo").path("returnMessage").asString("");
        if (!"00".equals(code)) {
            return Result.rejected("EFRIS " + code + ": " + message);
        }
        JsonNode body = decode(answer);
        if (credit) {
            String ref = body.path("referenceNo").asString(null);
            return new Result(true, ref, ref, null, Map.of("status", "submitted_for_approval"));
        }
        JsonNode basic = body.path("basicInformation");
        JsonNode summary = body.path("summary");
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("verificationCode", basic.path("antifakeCode").asString(null));
        response.put("qrCode", summary.path("qrCode").asString(null));
        response.put("invoiceId", basic.path("invoiceId").asString(null));
        return new Result(true, basic.path("invoiceId").asString(null), basic.path("invoiceNo").asString(null), null,
                response);
    }

    @Override
    public Optional<Result> lookup(String requestRef) {
        if (url.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> query = new LinkedHashMap<>();
        query.put("referenceNo", requestRef);
        query.put("pageNo", "1");
        query.put("pageSize", "10");
        JsonNode answer = call("T106", query);
        if (!"00".equals(answer.path("returnStateInfo").path("returnCode").asString(""))) {
            throw new Timeout("EFRIS lookup failed: " + answer.path("returnStateInfo").path("returnMessage").asString(""));
        }
        for (JsonNode r : decode(answer).path("records")) {
            if (requestRef.equals(r.path("referenceNo").asString(null))) {
                Map<String, Object> response = new LinkedHashMap<>();
                response.put("invoiceId", r.path("id").asString(null));
                return Optional.of(new Result(true, r.path("id").asString(null), r.path("invoiceNo").asString(null),
                        null, response));
            }
        }
        return Optional.empty();
    }

    // ------------------------------------------------------------------ payloads

    /** T109: a POS receipt (invoiceKind 2) or invoice (1, a named business buyer with a TIN). */
    @SuppressWarnings("unchecked")
    Map<String, Object> invoice(Request request) {
        Map<String, Object> p = request.payload();
        Map<String, Object> buyer = p.get("buyer") instanceof Map<?, ?> b ? (Map<String, Object>) b : Map.of();
        boolean business = !blank(str(buyer.get("tin")));
        List<Map<String, Object>> goods = new ArrayList<>();
        Map<String, BigDecimal[]> taxes = new LinkedHashMap<>();
        int i = 0;
        for (Object o : p.get("lines") instanceof List<?> l ? l : List.of()) {
            Map<String, Object> line = (Map<String, Object>) o;
            BigDecimal qty = dec(line.get("quantity"));
            BigDecimal gross = dec(line.get("total"));
            BigDecimal tax = dec(line.get("taxAmount"));
            BigDecimal rate = dec(line.get("taxRate")).movePointLeft(2);
            Map<String, Object> g = new LinkedHashMap<>();
            g.put("item", str(line.get("description")));
            g.put("itemCode", blank(str(line.get("code"))) ? "ITEM" + (i + 1) : str(line.get("code")));
            g.put("qty", plain(qty));
            g.put("unitOfMeasure", unitCode);
            g.put("unitPrice", plain(qty.signum() == 0 ? gross : gross.divide(qty, 2, RoundingMode.HALF_UP)));
            g.put("total", plain(gross));
            g.put("taxRate", rate.signum() == 0 ? "0" : plain(rate));
            g.put("tax", plain(tax));
            g.put("orderNumber", String.valueOf(i++));
            g.put("discountFlag", "2");
            g.put("deemedFlag", "2");
            g.put("exciseFlag", "2");
            g.put("goodsCategoryId", blank(str(line.get("commodityCode"))) ? commodityCode : str(line.get("commodityCode")));
            goods.add(g);
            String key = plain(rate);
            BigDecimal[] t = taxes.computeIfAbsent(key, k -> new BigDecimal[] {BigDecimal.ZERO, BigDecimal.ZERO});
            t[0] = t[0].add(gross.subtract(tax));
            t[1] = t[1].add(tax);
        }
        List<Map<String, Object>> taxDetails = new ArrayList<>();
        taxes.forEach((rate, t) -> {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("taxCategoryCode", new BigDecimal(rate).signum() == 0 ? "02" : "01");
            d.put("netAmount", plain(t[0]));
            d.put("taxRate", rate);
            d.put("taxAmount", plain(t[1]));
            d.put("grossAmount", plain(t[0].add(t[1])));
            taxDetails.add(d);
        });
        BigDecimal total = dec(p.get("totalAmount"));
        BigDecimal taxTotal = dec(p.get("taxAmount"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sellerDetails", ordered("tin", tin, "legalName", legalName, "referenceNo", request.requestRef()));
        out.put("basicInformation", ordered("deviceNo", deviceNo, "issuedDate", issued(p.get("issuedAt")),
                "operator", str(p.get("operator")), "currency", blank(str(p.get("currency"))) ? "UGX" : str(p.get("currency")),
                "invoiceType", "1", "invoiceKind", business ? "1" : "2", "dataSource", "103", "invoiceIndustryCode", "101"));
        out.put("buyerDetails", ordered("buyerTin", str(buyer.get("tin")), "buyerLegalName", str(buyer.get("name")),
                "buyerMobilePhone", str(buyer.get("phone")), "buyerType", business ? "0" : "1"));
        out.put("goodsDetails", goods);
        out.put("taxDetails", taxDetails);
        out.put("summary", ordered("netAmount", plain(total.subtract(taxTotal)), "taxAmount", plain(taxTotal),
                "grossAmount", plain(total), "itemCount", String.valueOf(goods.size()), "modeCode", "1",
                "remarks", str(p.get("invoiceNumber"))));
        out.put("payWay", List.of(ordered("paymentMode", "102", "paymentAmount", plain(total), "orderNumber", "a")));
        return out;
    }

    /** T110: a credit note application against the original invoice's fiscal number. */
    @SuppressWarnings("unchecked")
    Map<String, Object> creditNote(Request request) {
        Map<String, Object> p = request.payload();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("oriInvoiceNo", str(p.get("originalFiscalNumber")));
        out.put("reasonCode", "102");
        out.put("reason", blank(str(p.get("reason"))) ? "Goods returned" : str(p.get("reason")));
        out.put("applicationTime", issued(p.get("issuedAt")));
        out.put("invoiceApplyCategoryCode", "101");
        out.put("currency", blank(str(p.get("currency"))) ? "UGX" : str(p.get("currency")));
        out.put("source", "103");
        out.put("sellersReferenceNo", request.requestRef());
        out.put("summary", ordered("grossAmount", plain(dec(p.get("amount")).negate()), "taxAmount",
                plain(dec(p.get("taxAmount")).negate())));
        return out;
    }

    // ------------------------------------------------------------------ transport

    private JsonNode call(String interfaceCode, Map<String, Object> content) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("data", ordered("content", Base64.getEncoder().encodeToString(JSON.writeValueAsBytes(content)),
                "signature", "", "dataDescription", ordered("codeType", "0", "encryptCode", "1", "zipCode", "0")));
        envelope.put("globalInfo", ordered("appId", "AP04", "version", "1.1.20191201", "dataExchangeId",
                java.util.UUID.randomUUID().toString().replace("-", ""), "interfaceCode", interfaceCode, "requestCode",
                "TP", "requestTime", ISSUED.format(Instant.now().atZone(ZoneId.of("Africa/Kampala"))), "responseCode",
                "TA", "userName", "admin", "deviceMAC", "FFFFFFFFFFFF", "deviceNo", deviceNo, "tin", tin, "brn", "",
                "taxpayerID", "1", "longitude", "0", "latitude", "0"));
        envelope.put("returnStateInfo", ordered("returnCode", "", "returnMessage", ""));
        HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(envelope))).build();
        try {
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() >= 500) {
                throw new Timeout("EFRIS enabler answered HTTP " + res.statusCode());
            }
            return JSON.readTree(res.body());
        } catch (java.io.IOException e) {
            throw new Timeout("EFRIS enabler unreachable: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Timeout("Interrupted while calling EFRIS");
        }
    }

    private static JsonNode decode(JsonNode answer) {
        String content = answer.path("data").path("content").asString("");
        if (content.isEmpty()) {
            return JSON.createObjectNode();
        }
        return JSON.readTree(new String(Base64.getDecoder().decode(content), StandardCharsets.UTF_8));
    }

    private static Map<String, Object> ordered(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1] == null ? "" : kv[i + 1]);
        }
        return m;
    }

    private static String issued(Object at) {
        Instant i;
        try {
            i = at == null ? Instant.now() : Instant.parse(at.toString());
        } catch (RuntimeException e) {
            i = Instant.now();
        }
        return ISSUED.format(i.atZone(ZoneId.of("Africa/Kampala")));
    }

    private static BigDecimal dec(Object v) {
        if (v == null) {
            return BigDecimal.ZERO;
        }
        try {
            return new BigDecimal(v.toString());
        } catch (NumberFormatException e) {
            return BigDecimal.ZERO;
        }
    }

    private static String plain(BigDecimal v) {
        return v.setScale(Math.max(0, Math.min(2, v.stripTrailingZeros().scale())), RoundingMode.HALF_UP).toPlainString();
    }

    private static String str(Object v) {
        return v == null ? null : v.toString();
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
