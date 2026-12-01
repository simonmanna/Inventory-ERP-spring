package com.inventoryerp.sales.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * R-series: the EFRIS adapter against a stub of the URA offline-mode enabler — the T109 / T110 envelope it sends, how
 * it reads the answer, rejections, transport failures (unknown outcome) and the T106 lookup. Not a certification: that
 * needs the URA sandbox (docs/runbooks/pos-retail-pilot.md §5).
 */
class EfrisFiscalAdapterTest {

    static final JsonMapper JSON = JsonMapper.builder().build();

    HttpServer server;
    final List<JsonNode> received = new ArrayList<>();

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    /** Starts a stub enabler answering each request with {@code answer(interfaceCode, decodedContent)}. */
    EfrisFiscalAdapter adapter(Function<JsonNode, Object> answer, int status) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/efris", ex -> {
            JsonNode envelope = JSON.readTree(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            received.add(envelope);
            byte[] body = JSON.writeValueAsBytes(answer.apply(envelope));
            ex.sendResponseHeaders(status, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        return new EfrisFiscalAdapter("http://127.0.0.1:" + server.getAddress().getPort() + "/efris", "1000000000",
                "TCS-DEVICE-1", "Demo Shop Ltd", "50202306", "PP", 5);
    }

    static Map<String, Object> ok(Object content) {
        return Map.of("data", Map.of("content", Base64.getEncoder().encodeToString(JSON.writeValueAsBytes(content))),
                "returnStateInfo", Map.of("returnCode", "00", "returnMessage", "SUCCESS"));
    }

    static JsonNode content(JsonNode envelope) {
        return JSON.readTree(new String(Base64.getDecoder().decode(envelope.path("data").path("content").asString()),
                StandardCharsets.UTF_8));
    }

    static FiscalDocumentPort.Request receipt() {
        return new FiscalDocumentPort.Request("pos:inv-1:issue:1", "issue", Map.of("invoiceNumber", "POS-2026-000001",
                "issuedAt", "2026-12-01T09:00:00Z", "currency", "UGX", "totalAmount", "11800", "taxAmount", "1800",
                "operator", "Cashier One", "buyer", Map.of("name", "Walk-in"),
                "lines", List.of(Map.of("description", "Soap", "code", "SOAP-1", "quantity", "2", "total", "11800",
                        "taxAmount", "1800", "taxRate", "18"))));
    }

    @Test
    void issueSendsT109AndReadsFdnVerificationCodeAndQr() throws IOException {
        EfrisFiscalAdapter efris = adapter(env -> ok(Map.of("basicInformation", Map.of("invoiceNo", "320000012345",
                "antifakeCode", "12345678901234567890", "invoiceId", "987654"), "summary", Map.of("qrCode",
                        "https://efris.ura.go.ug/qr/320000012345"))), 200);
        FiscalDocumentPort.Result r = efris.submit(receipt());

        assertThat(r.accepted()).isTrue();
        assertThat(r.fiscalNumber()).isEqualTo("320000012345");
        assertThat(r.externalRef()).isEqualTo("987654");
        assertThat(r.response()).containsEntry("verificationCode", "12345678901234567890")
                .containsEntry("qrCode", "https://efris.ura.go.ug/qr/320000012345");

        JsonNode envelope = received.getFirst();
        assertThat(envelope.path("globalInfo").path("interfaceCode").asString()).isEqualTo("T109");
        assertThat(envelope.path("globalInfo").path("tin").asString()).isEqualTo("1000000000");
        assertThat(envelope.path("globalInfo").path("deviceNo").asString()).isEqualTo("TCS-DEVICE-1");
        JsonNode sent = content(envelope);
        assertThat(sent.path("sellerDetails").path("referenceNo").asString()).isEqualTo("pos:inv-1:issue:1");
        assertThat(sent.path("basicInformation").path("invoiceKind").asString()).as("walk-in = receipt").isEqualTo("2");
        assertThat(sent.path("goodsDetails").get(0).path("unitPrice").asString()).isEqualTo("5900");
        assertThat(sent.path("goodsDetails").get(0).path("taxRate").asString()).isEqualTo("0.18");
        assertThat(sent.path("taxDetails").get(0).path("netAmount").asString()).isEqualTo("10000");
        assertThat(sent.path("summary").path("grossAmount").asString()).isEqualTo("11800");
        assertThat(sent.path("summary").path("netAmount").asString()).isEqualTo("10000");
    }

    @Test
    void aBuyerWithATinGetsATaxInvoice() throws IOException {
        EfrisFiscalAdapter efris = adapter(env -> ok(Map.of("basicInformation", Map.of("invoiceNo", "1"))), 200);
        Map<String, Object> payload = new java.util.LinkedHashMap<>(receipt().payload());
        payload.put("buyer", Map.of("name", "Acme Ltd", "tin", "1000099999"));
        efris.submit(new FiscalDocumentPort.Request("pos:inv-2:issue:1", "issue", payload));
        JsonNode sent = content(received.getFirst());
        assertThat(sent.path("basicInformation").path("invoiceKind").asString()).isEqualTo("1");
        assertThat(sent.path("buyerDetails").path("buyerTin").asString()).isEqualTo("1000099999");
        assertThat(sent.path("buyerDetails").path("buyerType").asString()).isEqualTo("0");
    }

    @Test
    void creditNoteSendsT110AgainstTheOriginalFdn() throws IOException {
        EfrisFiscalAdapter efris = adapter(env -> ok(Map.of("referenceNo", "CN-REF-1")), 200);
        FiscalDocumentPort.Result r = efris.submit(new FiscalDocumentPort.Request("pos:inv-1:credit_note:1",
                "credit_note", Map.of("originalFiscalNumber", "320000012345", "amount", "5900", "taxAmount", "900",
                        "reason", "Returned")));
        assertThat(r.accepted()).isTrue();
        assertThat(r.fiscalNumber()).isEqualTo("CN-REF-1");
        JsonNode envelope = received.getFirst();
        assertThat(envelope.path("globalInfo").path("interfaceCode").asString()).isEqualTo("T110");
        JsonNode sent = content(envelope);
        assertThat(sent.path("oriInvoiceNo").asString()).isEqualTo("320000012345");
        assertThat(sent.path("summary").path("grossAmount").asString()).isEqualTo("-5900");
        assertThat(sent.path("summary").path("taxAmount").asString()).isEqualTo("-900");
    }

    @Test
    void aRejectionCarriesTheReturnCodeAndMessage() throws IOException {
        EfrisFiscalAdapter efris = adapter(env -> Map.of("returnStateInfo", Map.of("returnCode", "2124",
                "returnMessage", "Goods code does not exist")), 200);
        FiscalDocumentPort.Result r = efris.submit(receipt());
        assertThat(r.accepted()).isFalse();
        assertThat(r.error()).isEqualTo("EFRIS 2124: Goods code does not exist");
    }

    @Test
    void aServerErrorIsAnUnknownOutcomeNotARejection() throws IOException {
        EfrisFiscalAdapter efris = adapter(env -> Map.of(), 503);
        assertThatThrownBy(() -> efris.submit(receipt())).isInstanceOf(FiscalDocumentPort.Timeout.class)
                .hasMessageContaining("HTTP 503");
    }

    @Test
    void anUnreachableEnablerIsAnUnknownOutcome() {
        EfrisFiscalAdapter efris = new EfrisFiscalAdapter("http://127.0.0.1:1/efris", "1000000000", "TCS-1", "Shop",
                "50202306", "PP", 2);
        assertThatThrownBy(() -> efris.submit(receipt())).isInstanceOf(FiscalDocumentPort.Timeout.class)
                .hasMessageContaining("unreachable");
    }

    @Test
    void unconfiguredIsRejectedWithoutACall() {
        EfrisFiscalAdapter efris = new EfrisFiscalAdapter("", "", "", "", "", "PP", 20);
        FiscalDocumentPort.Result r = efris.submit(receipt());
        assertThat(r.accepted()).isFalse();
        assertThat(r.error()).isEqualTo("EFRIS is not configured: set fiscal.efris.url, tin and device-no");
        assertThat(efris.lookup("pos:inv-1:issue:1")).isEmpty();
    }

    @Test
    void lookupFindsAnEarlierSubmissionByReference() throws IOException {
        EfrisFiscalAdapter efris = adapter(env -> ok(Map.of("records", List.of(Map.of("referenceNo", "other",
                "invoiceNo", "1", "id", "1"), Map.of("referenceNo", "pos:inv-1:issue:1", "invoiceNo", "320000012345",
                        "id", "987654")))), 200);
        FiscalDocumentPort.Result r = efris.lookup("pos:inv-1:issue:1").orElseThrow();
        assertThat(r.fiscalNumber()).isEqualTo("320000012345");
        assertThat(received.getFirst().path("globalInfo").path("interfaceCode").asString()).isEqualTo("T106");
        assertThat(content(received.getFirst()).path("referenceNo").asString()).isEqualTo("pos:inv-1:issue:1");
    }

    @Test
    void lookupOfAnUnknownReferenceIsEmpty() throws IOException {
        EfrisFiscalAdapter efris = adapter(env -> ok(Map.of("records", List.of())), 200);
        assertThat(efris.lookup("pos:inv-9:issue:1")).isEmpty();
    }
}
