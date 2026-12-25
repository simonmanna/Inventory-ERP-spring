package com.inventoryerp.sales.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.sales.application.MeasurementMath.Size;
import com.inventoryerp.sales.application.MeasurementTextParser.Group;
import com.inventoryerp.sales.application.MeasurementTextParser.Parsed;
import com.inventoryerp.sales.application.MeasurementTextParser.Row;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** ADR-S111: a real staircase message (names replaced, every size as it was sent) and the ways a line can be written. */
class MeasurementTextParserTest {

    static String message() throws Exception {
        try (var in = MeasurementTextParserTest.class.getResourceAsStream("/measurements/staircase-message.txt")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** A row with the side a person would choose: {@code longer} answers the open questions with the longer side. */
    private static Size size(Row r, boolean longer) {
        String side = r.b().compareTo(r.a()) <= 0 ? "a" : longer ? "b" : null;
        return new Size(r.a(), r.b(), r.pieces(), r.label(), side);
    }

    private static Row one(String line) {
        Parsed p = MeasurementTextParser.parse(line, null);
        assertThat(p.unread()).isEmpty();
        assertThat(p.groups()).hasSize(1);
        assertThat(p.groups().getFirst().rows()).hasSize(1);
        return p.groups().getFirst().rows().getFirst();
    }

    @Test
    @DisplayName("the whole message: 49 rows, 105 pieces, 21 assumed counts, 63.9811 m², nothing dropped")
    void wholeMessage() throws Exception {
        Parsed p = MeasurementTextParser.parse(message(), null);
        assertThat(p.unread()).isEmpty();
        assertThat(p.unit()).isEqualTo("m");
        assertThat(p.unitGuessed()).isTrue();
        assertThat(p.customerName()).isEqualTo("Mrs example");
        assertThat(p.groups()).extracting(Group::name).containsExactly("Measurements", "Semi circle", "Skirting",
                "Semi circle skirting");

        Object[][] want = {{17, 34, 9, "34.7775", "67.2", "68.13", 1}, {8, 19, 2, "11.1716", "28.4", "28.4", 0},
            {16, 33, 8, "13.772", "64.2", "65.98", 1}, {8, 19, 2, "4.26", "28.4", "28.4", 0}};
        BigDecimal area = BigDecimal.ZERO;
        int rows = 0;
        int pieces = 0;
        int assumed = 0;
        for (int i = 0; i < want.length; i++) {
            List<Row> g = p.groups().get(i).rows();
            var written = MeasurementMath.totals("m", g.stream().map(r -> size(r, false)).toList());
            var chosen = MeasurementMath.totals("m", g.stream().map(r -> size(r, true)).toList());
            int guessed = (int) g.stream().filter(r -> !r.piecesStated()).count();
            assertThat(new Object[] {written.rows(), written.pieces(), guessed, MeasurementMath.plain(written.area()),
                MeasurementMath.plain(written.run()), MeasurementMath.plain(chosen.run()), written.unchosen()})
                    .as(p.groups().get(i).name()).containsExactly(want[i]);
            assertThat(chosen.area()).as("the chosen side never changes the area").isEqualByComparingTo(written.area());
            area = area.add(written.area());
            rows += written.rows();
            pieces += written.pieces();
            assumed += guessed;
        }
        assertThat(List.of(rows, pieces, assumed)).containsExactly(49, 105, 21);
        assertThat(area).isEqualByComparingTo("63.9811");
    }

    @Test
    @DisplayName("the message's odd rows are kept as written and questioned: 2.50 * 1.70 under Skirting, 0.15 * 1.93")
    void oddRows() throws Exception {
        List<String> asked = new ArrayList<>();
        List<String> warned = new ArrayList<>();
        for (Group g : MeasurementTextParser.parse(message(), null).groups()) {
            List<List<String>> w = MeasurementMath.warnings("m", g.rows().stream().map(r -> size(r, false)).toList());
            for (int i = 0; i < g.rows().size(); i++) {
                Row r = g.rows().get(i);
                if (MeasurementMath.asksRunSide(size(r, false))) {
                    asked.add(g.name() + ": " + r.a().toPlainString() + " * " + r.b().toPlainString());
                }
                if (!w.get(i).isEmpty()) {
                    warned.add(g.name() + ": " + r.text() + " " + w.get(i));
                }
            }
        }
        assertThat(asked).containsExactly("Measurements: 1.00 * 1.93", "Skirting: 0.15 * 1.93");
        assertThat(warned).containsExactly("Skirting: 2.50 * 1.70 [unusual_width]");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "1.87 * 0.44 5pcs        | 1.87 | 0.44 | 5 | true  |",
        "1.87x0.44 5 pcs         | 1.87 | 0.44 | 5 | true  |",
        "1.87 X 0.44 - 5 Pieces  | 1.87 | 0.44 | 5 | true  |",
        "1.87×0.44 (5pcs)        | 1.87 | 0.44 | 5 | true  |",
        "1,87 * 0,44 5pcs        | 1.87 | 0.44 | 5 | true  |",
        ".9 by .44               | 0.9  | 0.44 | 1 | false |",
        "• 2.50m * 1.70m landing | 2.50 | 1.70 | 1 | false | landing",
        "Landing: 2.50 * 1.70    | 2.50 | 1.70 | 1 | false | Landing",
        "2.50 * 1.70 landing 2pcs| 2.50 | 1.70 | 2 | true  | landing",
        "2.50 * 1.70 2pcs landing| 2.50 | 1.70 | 2 | true  | landing",
        "0.15 * 1.93             | 0.15 | 1.93 | 1 | false |"})
    void waysToWriteARow(String line, String a, String b, int pieces, boolean stated, String label) {
        Row r = one(line);
        assertThat(r.a()).isEqualByComparingTo(a);
        assertThat(r.b()).isEqualByComparingTo(b);
        assertThat(r.pieces()).isEqualTo(pieces);
        assertThat(r.piecesStated()).isEqualTo(stated);
        assertThat(r.label()).isEqualTo(label);
        assertThat(MeasurementTextParser.statesPieces(r.text())).isEqualTo(stated);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.87 * 0.44 * 5", "1.87 * 0.44 5", "1.87 0.44 5pcs", "1,870 * 440", "0 * 0.44 2pcs",
        "1.87 * 0.44 0pcs", "1.87 * 0.44 5pcs 3pcs", "1.87123 * 0.44", "1.87 *", "2.4m * 60cm"})
    @DisplayName("a line that can be read two ways is handed back, never guessed")
    void unreadable(String line) {
        Parsed p = MeasurementTextParser.parse("Steps\n2.00 * 0.44 1pc\n" + line, null);
        assertThat(p.groups()).singleElement().satisfies(g -> assertThat(g.rows()).hasSize(1));
        assertThat(p.unread()).singleElement().satisfies(u -> {
            assertThat(u.text()).isEqualTo(line);
            assertThat(u.line()).isEqualTo(3);
            assertThat(u.reason()).isNotBlank();
        });
    }

    @Test
    void units() {
        assertThat(MeasurementTextParser.parse("187 * 44 5pcs", null).unit()).isEqualTo("cm");
        assertThat(MeasurementTextParser.parse("1870 * 440 5pcs", null).unit()).isEqualTo("mm");
        Parsed said = MeasurementTextParser.parse("187cm * 44cm 5pcs\n190 * 44", null);
        assertThat(said.unit()).isEqualTo("cm");
        assertThat(said.unitGuessed()).isFalse();
        assertThat(MeasurementTextParser.parse("187 * 44", "mm").unit()).as("the user's choice wins").isEqualTo("mm");
        Parsed clash = MeasurementTextParser.parse("187cm * 44cm 5pcs", "m");
        assertThat(clash.groups()).isEmpty();
        assertThat(clash.unread()).hasSize(1);
        assertThat(MeasurementMath.area("cm", new Size(new BigDecimal(187), new BigDecimal(44), 5, null, "a")))
                .isEqualByComparingTo("4.114");
    }

    @Test
    void headingsCustomerAndPhone() {
        Parsed p = MeasurementTextParser.parse("25/12/2026, 12:24 - Op: Client Kato\n+256 772 000 111\nGround floor steps\n"
                + "1.2*0.3 2pcs\n\nKitchen top\n2.4*0.6", null);
        assertThat(p.customerName()).isEqualTo("Client Kato");
        assertThat(p.customerPhone()).isEqualTo("+256 772 000 111");
        assertThat(p.groups()).extracting(Group::name).containsExactly("Ground floor steps", "Kitchen top");
        assertThat(p.unread()).isEmpty();
        assertThat(MeasurementTextParser.parse("Steps\n1.2*0.3\nWindow sills", null).unread()).singleElement()
                .satisfies(u -> assertThat(u.text()).isEqualTo("Window sills"));
    }

    @Test
    void nothingToRead() {
        assertThat(MeasurementTextParser.parse(null, null).groups()).isEmpty();
        assertThat(MeasurementTextParser.parse(" \n\n", "m").unread()).isEmpty();
    }

    @Test
    @DisplayName("a long message is read in a moment (no runaway pattern)")
    void longMessage() {
        String hard = "a ".repeat(20_000);
        assertThat(java.time.Duration.ofSeconds(5)).satisfies(limit -> org.junit.jupiter.api.Assertions
                .assertTimeoutPreemptively(limit, () -> {
                    MeasurementTextParser.parse(hard, null);
                    MeasurementTextParser.parse("1.87 * 0.44 5pcs\n".repeat(2_000), null);
                    MeasurementTextParser.parse("1".repeat(20_000) + "*" + "1".repeat(19_000), null);
                }));
    }

    @Test
    void checks() {
        Size s = new Size(new BigDecimal("2.0"), new BigDecimal("0.44"), 1, null, "a");
        Size longOne = new Size(new BigDecimal("4.0"), new BigDecimal("0.44"), 1, null, "a");
        Size thin = new Size(new BigDecimal("2.0"), new BigDecimal("0.04"), 1, "edge", "a");
        assertThat(MeasurementMath.warnings("m", List.of(s, s, longOne, thin))).containsExactly(List.of(),
                List.of(MeasurementMath.REPEATED), List.of(MeasurementMath.VERY_LONG), List.of(MeasurementMath.VERY_NARROW));
    }
}
