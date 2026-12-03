package com.inventoryerp.backup.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.inventoryerp.ApiTestSupport;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;

/**
 * Accounting readiness Wave C (C6, P1-7): a restore made by a role that is not the dump's owner (the backup role on a
 * split-role install) used to stop at the dump's {@code ALTER DEFAULT PRIVILEGES FOR ROLE <owner>} ("permission denied
 * to change default privileges"), so the restore test and a DR drill failed. The arguments the backup service uses now
 * leave privileges out; the same dump restored with the old arguments still fails, which keeps this test honest.
 * Needs local PostgreSQL client tools of the server's major version and a test user that may create roles.
 */
class RestorePrivilegesIT extends ApiTestSupport {

    @Autowired
    JdbcConnectionDetails details;

    @Test
    @DisplayName("a non-owner role restores a dump that carries default privileges with the service's arguments")
    void restoreByANonOwner() throws Exception {
        assumeTrue(toolsMatchServer(), "pg_dump / pg_restore of the server's major version are not on the PATH");
        assumeTrue(jdbc.sql("SELECT rolsuper FROM pg_roles WHERE rolname = current_user").query(Boolean.class)
                .single(), "the test user cannot create roles");
        Matcher url = Pattern.compile("jdbc:postgresql://([^:/]+)(?::(\\d+))?/([^?]+)").matcher(details.getJdbcUrl());
        assumeTrue(url.find(), "unexpected JDBC URL");
        String host = url.group(1);
        String port = url.group(2) == null ? "5432" : url.group(2);
        String db = url.group(3);
        String tag = UUID.randomUUID().toString().substring(0, 8);
        String app = "c6_app_" + tag;
        String restorer = "c6_restorer_" + tag;
        String password = "C6-" + UUID.randomUUID();
        Path dump = Files.createTempFile("c6-restore-", ".dump");
        List<String> created = new ArrayList<>();
        jdbc.sql("CREATE ROLE " + app + " NOLOGIN").update();
        jdbc.sql("CREATE ROLE " + restorer + " LOGIN CREATEDB PASSWORD '" + password + "'").update();
        try {
            jdbc.sql("ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT ON TABLES TO " + app).update();
            Map<String, String> owner = Map.of("PGHOST", host, "PGPORT", port, "PGUSER", details.getUsername(),
                    "PGPASSWORD", details.getPassword());
            Map<String, String> asRestorer = Map.of("PGHOST", host, "PGPORT", port, "PGUSER", restorer, "PGPASSWORD",
                    password);
            assertThat(run(owner, "pg_dump", "-Fc", "--dbname=" + db, "--file=" + dump)).isZero();

            String fixed = "c6_fixed_" + tag;
            assertThat(run(asRestorer, "createdb", "--no-password", "--template=template0", fixed)).isZero();
            created.add(fixed);
            List<String> args = new ArrayList<>(List.of("pg_restore"));
            args.addAll(BackupService.restoreArgs(fixed, dump.toString()));
            assertThat(run(asRestorer, args.toArray(String[]::new))).as("restore with the service's arguments")
                    .isZero();

            String old = "c6_old_" + tag;
            assertThat(run(asRestorer, "createdb", "--no-password", "--template=template0", old)).isZero();
            created.add(old);
            assertThat(run(asRestorer, "pg_restore", "--no-owner", "--no-password", "--exit-on-error", "--dbname=" + old,
                    dump.toString())).as("the arguments before C6 still fail on this dump").isNotZero();
        } finally {
            for (String d : created) {
                jdbc.sql("DROP DATABASE IF EXISTS " + d + " WITH (FORCE)").update();
            }
            jdbc.sql("ALTER DEFAULT PRIVILEGES IN SCHEMA public REVOKE SELECT ON TABLES FROM " + app).update();
            jdbc.sql("DROP ROLE IF EXISTS " + restorer).update();
            jdbc.sql("DROP ROLE IF EXISTS " + app).update();
            Files.deleteIfExists(dump);
        }
    }

    private static int run(Map<String, String> env, String... command) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(command).redirectErrorStream(true);
        pb.environment().putAll(env);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes());
        int code = p.waitFor();
        if (code != 0) {
            System.out.println(String.join(" ", command[0]) + " exited " + code + ": "
                    + out.substring(Math.max(0, out.length() - 400)));
        }
        return code;
    }

    private boolean toolsMatchServer() {
        try {
            Process p = new ProcessBuilder("pg_restore", "--version").start();
            Matcher m = Pattern.compile("(\\d+)\\.").matcher(new String(p.getInputStream().readAllBytes()));
            int client = m.find() ? Integer.parseInt(m.group(1)) : -1;
            return p.waitFor() == 0 && client == jdbc.sql("SHOW server_version_num").query(Integer.class).single()
                    / 10000;
        } catch (Exception e) {
            return false;
        }
    }
}
