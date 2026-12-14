package com.inventoryerp.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.core.application.RoleTemplates;
import com.inventoryerp.kernel.security.Permissions;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** SF-13: the sales role templates use known permissions, and V791 / V854 created exactly the templates new orgs get. */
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

    private static void matches(List<RoleTemplates.Template> templates, String migration) throws Exception {
        for (RoleTemplates.Template t : templates) {
            assertThat(Permissions.ALL).as(t.name()).containsAll(t.permissions());
        }
        String sql = Files.readString(Path.of("src/main/resources/db/migration/" + migration));
        Matcher m = Pattern.compile("\\('([^']+)', '([^']+)',\\s*ARRAY\\[(.*?)\\]\\)", Pattern.DOTALL).matcher(sql);
        int n = 0;
        while (m.find()) {
            RoleTemplates.Template t = templates.get(n++);
            assertThat(m.group(1)).isEqualTo(t.name());
            assertThat(m.group(2)).isEqualTo(t.description());
            assertThat(m.group(3).replaceAll("[\\s']", "").split(",")).containsExactlyElementsOf(t.permissions());
        }
        assertThat(n).isEqualTo(templates.size());
    }
}
