package com.inventoryerp.sales.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.sales.application.SalesReportKit.Bucket;
import com.inventoryerp.sales.application.SalesReportKit.Filter;
import com.inventoryerp.sales.application.SalesReportKit.Report;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** The rows of a report against the total under them: nobody has to look for the ones it is made of. */
class SalesReportRowsTest {

    static final String ONCE = "A customer, invoice or return that is in several rows counts once in the total.";

    private static Map<String, Object> day(String day, int customers, Object net, Object growth) {
        return Obj.of("label", day, "customers", customers, "net", net, "growth", growth);
    }

    /** Sales on the 4th, a return on the 6th, nothing on the 3rd and 5th. */
    private static Report week() {
        return new Report().col("label", "Day", "text").col("customers", "Customers", "count")
                .col("net", "Net sales", "money").col("growth", "Growth %", "percent")
                .rows(List.of(day("2026-11-03", 0, 0, null), day("2026-11-04", 2, 500, null),
                        day("2026-11-05", 0, 0, -100), day("2026-11-06", 0, -20, null)))
                .total("label", "Total").total("customers", 2).total("net", 480);
    }

    private static List<Object> days(List<Map<String, Object>> rows) {
        return rows.stream().map(r -> r.get("label")).toList();
    }

    @Test
    @DisplayName("a list by period keeps the periods in which something happened and says so; the chart keeps them all")
    void emptyPeriods() {
        Report r = week().per(Bucket.DAY).finish();
        assertThat(days(r.rows)).as("a fall by 100 % to nothing is nothing").containsExactly("2026-11-04",
                "2026-11-06");
        assertThat(days(r.chartData)).containsExactly("2026-11-03", "2026-11-04", "2026-11-05", "2026-11-06");
        assertThat(r.notes).containsExactly("Days without activity are not listed.");
        assertThat(r.totals).containsEntry("net", 480);

        List<Map<String, Object>> own = List.of(day("2026-11", 2, 480, null));
        assertThat(week().chartData(own).per(Bucket.DAY).finish().chartData).as("its own chart stays").isSameAs(own);
    }

    @Test
    @DisplayName("a list without empty periods, and one that is not by period, stay as they are")
    void nothingToLeaveOut() {
        Report full = new Report().col("label", "Month", "text").col("net", "Net sales", "money")
                .rows(List.of(day("2026-11", 1, 480, null))).per(Bucket.MONTH).finish();
        assertThat(full.rows).hasSize(1);
        assertThat(full.chartData).isNull();
        assertThat(full.notes).isEmpty();
        assertThat(week().finish().rows).as("a customer without a figure is still a customer").hasSize(4);
    }

    @Test
    @DisplayName("what counts once in the total and stands in several rows is explained, a shortened list is not")
    void countedOnce() {
        assertThat(week().total("customers", 1).finish().notes).containsExactly(ONCE);
        assertThat(week().finish().notes).as("two customers in one row are two").isEmpty();
        assertThat(week().total("customers", 1).top(4, 9).finish().notes).as("its rows are not all there").isEmpty();
        assertThat(week().total("customers", 3).finish().notes).as("missing rows are never explained away").isEmpty();
    }

    @ParameterizedTest
    @EnumSource(Bucket.class)
    @DisplayName("a period opens the days it stands for, those of the filter only")
    void periodOpensItsDays(Bucket b) {
        Filter year = Filter.of(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 12, 25));
        LocalDate next = year.from();
        for (String key : b.keys(year.from(), year.to())) {
            assertThat(b.key(b.first(key))).isEqualTo(key);
            Map<?, ?> opens = (Map<?, ?>) SalesReportKit.drill(Obj.of(), "invoice-lines", b, key, year).get("_drill");
            assertThat(opens.get("report")).isEqualTo("invoice-lines");
            Map<?, ?> period = (Map<?, ?>) opens.get("params");
            assertThat(period.get("from")).as("no day is missing or in two of them").isEqualTo(next);
            next = ((LocalDate) period.get("to")).plusDays(1);
        }
        assertThat(next).isEqualTo(year.to().plusDays(1));
    }
}
