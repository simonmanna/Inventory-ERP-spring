package com.inventoryerp.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.core.application.RoleTemplates;
import com.inventoryerp.kernel.security.Permissions;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * SF-13: the sales role templates use known permissions, and V791 / V854 created exactly the templates new orgs get.
 * ADR-S108: V892 added the permissions of the move from the old books to roles that exist, the same as in the
 * templates.
 */
class RoleTemplatesTest {

    @Test
    void templatesUseKnownPermissionsAndMatchTheMigration() throws Exception {
        matches(RoleTemplates.SALES, "V791__sales_role_templates.sql");
        assertThat(RoleTemplates.SALES).extracting(RoleTemplates.Template::permissions)
                .noneMatch(p -> p.contains(Permissions.SALES__CONFIGURE));
    }

    @Test
    void operationsTemplatesMatchTheMigrationAndApproveNothing() throws Exception {
        matches(RoleTemplates.OPERATIONS, "V854__operations_role_templates.sql");
        for (RoleTemplates.Template t : RoleTemplates.OPERATIONS) {
            assertThat(t.permissions()).as(t.name()).doesNotHaveDuplicates()
                    .noneMatch(p -> p.matches(".*(approve|void|refund|override|write_off|reverse|cancel|configure|manage).*"))
                    .doesNotContain(Permissions.INVENTORY__MOVE);
        }
    }

    @Test
    void theMoveFromTheOldBooksIsGrantedToOldAndNewCompaniesAlike() throws Exception {
        Map<String, List<String>> inTemplates = new TreeMap<>();
        Stream.of(RoleTemplates.SALES, RoleTemplates.FINANCE, RoleTemplates.OPERATIONS).flatMap(List::stream)
                .forEach(t -> {
                    List<String> own = t.permissions().stream().filter(p -> p.startsWith("opening_balance:")).toList();
                    if (!own.isEmpty()) {
                        inTemplates.put(t.name(), own);
                    }
                });
        assertThat(inTemplates).isEqualTo(new TreeMap<>(grantedLater())).hasSize(4);
        // The page a company without a cut-off date uses, and posting there directly, are granted to nobody new.
        assertThat(inTemplates.values()).allSatisfy(own -> assertThat(own)
                .doesNotContain(Permissions.OPENING_BALANCE__READ, Permissions.OPENING_BALANCE__POST));
    }

    private static final Pattern TEMPLATE = Pattern.compile("\\('([^']+)', '([^']+)',\\s*ARRAY\\[(.*?)\\]\\)",
            Pattern.DOTALL);

    private static String sql(String migration) throws Exception {
        return Files.readString(Path.of("src/main/resources/db/migration/" + migration));
    }

    private static List<String> permissions(String array) {
        return List.of(array.replaceAll("[\\s']", "").split(","));
    }

    /** What V892 added to the templates of companies that existed, by role name. */
    private static Map<String, List<String>> grantedLater() throws Exception {
        Map<String, List<String>> out = new HashMap<>();
        Matcher m = TEMPLATE.matcher(sql("V892__opening_balance_permissions.sql"));
        while (m.find()) {
            out.put(m.group(1), permissions(m.group(3)));
        }
        return out;
    }

    private static void matches(List<RoleTemplates.Template> templates, String migration) throws Exception {
        for (RoleTemplates.Template t : templates) {
            assertThat(Permissions.ALL).as(t.name()).containsAll(t.permissions());
        }
        Map<String, List<String>> later = grantedLater();
        Matcher m = TEMPLATE.matcher(sql(migration));
        int n = 0;
        while (m.find()) {
            RoleTemplates.Template t = templates.get(n++);
            assertThat(m.group(1)).isEqualTo(t.name());
            assertThat(m.group(2)).isEqualTo(t.description());
            List<String> stored = new ArrayList<>(permissions(m.group(3)));
            stored.addAll(later.getOrDefault(t.name(), List.of()));
            assertThat(stored).containsExactlyElementsOf(t.permissions());
        }
        assertThat(n).isEqualTo(templates.size());
    }
}
