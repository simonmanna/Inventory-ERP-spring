package com.inventoryerp.performance.application;

import static com.inventoryerp.performance.application.PerfDb.org;

import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.staff.RolesService;
import com.inventoryerp.shared.web.ApiException;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Which role may do what in this module (SEC-1, SEC-9). It shows and changes the roles of Staff > Roles, narrowed to the
 * permissions of this module; everything else a role may do stays as it is.
 */
@Service
public class PerfPermissions {

    /** The permissions of the module, in the order of the catalogue. */
    static final List<String> KEYS = Permissions.ALL.stream().filter(k -> k.startsWith("performance:")).toList();

    /** What a role may do from now on and what no longer. Only differences, so nobody undoes the change of somebody else. */
    public record RoleInput(String id, List<String> add, List<String> remove) {}

    private final PerfDb db;
    private final RolesService roles;

    PerfPermissions(PerfDb db, RolesService roles) {
        this.db = db;
        this.roles = roles;
    }

    /** Every role with its permissions in this module and how many people who can sign in hold it. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        return db.rows("""
                SELECT r.id, r.name, r."isSystem",
                       ARRAY(SELECT k FROM unnest(CAST(? AS text[])) WITH ORDINALITY AS a (k, n)
                              WHERE k = ANY(r.permissions) ORDER BY n) AS permissions,
                       (SELECT count(*) FROM "_UserRoles" ur JOIN "User" u ON u.id = ur."B"
                         WHERE ur."A" = r.id AND u."isActive" AND u."deletedAt" IS NULL) AS users
                  FROM "Role" r
                 WHERE r."organizationId" = ? AND r."deletedAt" IS NULL
                 ORDER BY r."isSystem" DESC, lower(r.name), r.id""", KEYS, org()).stream()
                .map(r -> Obj.of("id", r.get("id"), "name", r.get("name"), "isSystem", r.get("isSystem"), "users",
                        ((Number) r.get("users")).intValue(), "permissions", r.get("permissions"))).toList();
    }

    /** Changes the roles sent and leaves the others alone. */
    @Transactional
    public List<Map<String, Object>> save(List<RoleInput> inputs) {
        for (RoleInput in : inputs) {
            List<String> unknown = Stream.concat(in.add().stream(), in.remove().stream()).filter(k -> !KEYS.contains(k))
                    .toList();
            if (!unknown.isEmpty()) {
                throw ApiException.badRequest("Not a permission of Performance & Goals: " + String.join(", ", unknown));
            }
        }
        // one order for everybody, so that two people who save at the same moment do not wait for each other
        inputs.stream().sorted(Comparator.comparing(RoleInput::id))
                .forEach(in -> roles.change(in.id(), in.add(), in.remove()));
        return list();
    }
}
