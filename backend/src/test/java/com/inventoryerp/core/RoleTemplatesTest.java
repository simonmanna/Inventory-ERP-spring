package com.inventoryerp.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.core.application.RoleTemplates;
import com.inventoryerp.kernel.security.Permissions;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** SF-13: the sales role templates use known permissions, and V791 created exactly the templates new orgs get. */
class RoleTemplatesTest {

    @Test
    void templatesUseKnownPermissionsAndMatchTheMigration() throws Exception {
        for (RoleTemplates.Template t : RoleTemplates.SALES) {
            assertThat(Permissions.ALL).as(t.name()).containsAll(t.permissions());
        }
        String sql = Files.readString(Path.of("src/main/resources/db/migration/V791__sales_role_templates.sql"));
        Matcher m = Pattern.compile("\\('([^']+)', '([^']+)',\\s*ARRAY\\[(.*?)\\]\\)", Pattern.DOTALL).matcher(sql);
        int n = 0;
        while (m.find()) {
            RoleTemplates.Template t = RoleTemplates.SALES.get(n++);
            assertThat(m.group(1)).isEqualTo(t.name());
            assertThat(m.group(2)).isEqualTo(t.description());
            assertThat(m.group(3).replaceAll("[\\s']", "").split(",")).containsExactlyElementsOf(t.permissions());
        }
        assertThat(n).isEqualTo(RoleTemplates.SALES.size());
        assertThat(RoleTemplates.SALES).extracting(RoleTemplates.Template::permissions)
                .noneMatch(p -> p.contains(Permissions.SALES__CONFIGURE));
    }
}
