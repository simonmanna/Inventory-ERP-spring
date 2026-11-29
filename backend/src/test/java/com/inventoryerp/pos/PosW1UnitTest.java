package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.pos.application.PricingPolicy;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** POS remediation W1, pure checks (no Spring context). */
class PosW1UnitTest {

    @Test
    @DisplayName("order discount allocation stays an exact decimal (no double round trip) on large amounts")
    void discountAllocationIsExact() {
        List<Map<String, Object>> lines = List.of(
                Map.of("quantity", new BigDecimal("1"), "unitPrice", new BigDecimal("33333333333.33")),
                Map.of("quantity", new BigDecimal("1"), "unitPrice", new BigDecimal("66666666666.67")));
        List<Map<String, Object>> out = PricingPolicy.discountedLines(lines, Map.of("transactionDiscountType",
                "fixed_amount", "transactionDiscountAmount", new BigDecimal("12345678901.234567")));
        BigDecimal total = BigDecimal.ZERO;
        for (Map<String, Object> l : out) {
            assertThat(l.get("discountAmount")).as("a decimal, not a double").isInstanceOf(BigDecimal.class);
            total = total.add((BigDecimal) l.get("discountAmount"));
        }
        assertThat(total).isEqualByComparingTo("12345678901.234567");
    }

    /** POS facts other modules or the KDS act on: published on commit, so a rolled-back write announces nothing. */
    static final Pattern FACT_PUBLISH = Pattern.compile(
            "events\\.publish\\((DomainEvents\\.POS_(ORDER|INVOICE|TABLE|HOLD|SALE)[A-Z_]*|\"pos\\.kds\\.[a-z_]+\"|"
                    + "DomainEvents\\.FULFILLMENT_[A-Z_]+)");

    @Test
    @DisplayName("POS order / invoice / table / hold / KDS facts are published on commit, never on rollback")
    void factsPublishOnCommit() throws IOException {
        List<String> offenders = new ArrayList<>();
        Path dir = Path.of("src/main/java/com/inventoryerp/pos/application");
        try (Stream<Path> files = Files.list(dir)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String src = new String(Files.readAllBytes(f), StandardCharsets.UTF_8);
                Matcher m = FACT_PUBLISH.matcher(src);
                while (m.find()) {
                    offenders.add(f.getFileName() + ": " + m.group(1));
                }
            }
        }
        assertThat(offenders).as("use events.publishOnCommit for these").isEmpty();
    }
}
