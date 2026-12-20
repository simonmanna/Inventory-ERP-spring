package com.inventoryerp.kernel.approvals;

import com.inventoryerp.kernel.approvals.ApprovalAssignees.Person;
import com.inventoryerp.kernel.audit.AuditService;
import com.inventoryerp.kernel.audit.AuditService.AuditInput;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.crud.SqlRows;
import com.inventoryerp.kernel.security.PermissionService;
import com.inventoryerp.kernel.security.Permissions;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Delegation of approvals (APR-8, ADR-S104): for some days, a delegate may decide whatever the person they stand in for
 * may decide, on the document types chosen. Both can decide, the first decision counts, and it is recorded as "B for A".
 * A right somebody has only as a delegate is not passed on. Offered for {@link StrictApprovals} types only.
 */
@Service
public class ApprovalDelegationService {

    /** Longest delegation, first and last day included. */
    public static final int MAX_DAYS = 90;

    private static final String ENTITY = "ApprovalDelegation";
    private static final int LIST_LIMIT = 200;

    private final JdbcClient jdbc;
    private final AuditService audit;
    private final PermissionService permissions;
    private final ApprovalAssignees assignees;
    private final ObjectProvider<StrictApprovals> strict;

    public ApprovalDelegationService(JdbcClient jdbc, AuditService audit, PermissionService permissions,
            ApprovalAssignees assignees, ObjectProvider<StrictApprovals> strict) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.permissions = permissions;
        this.assignees = assignees;
        this.strict = strict;
    }

    /** {@code delegateId} may decide for {@code userId}. */
    record StandIn(String delegateId, String userId) {}

    /** A new delegation; {@code userId} null: the caller's own approvals. */
    public record DelegationInput(String userId, String delegateId, LocalDate startDate, LocalDate endDate,
            List<String> entityTypes, String reason) {}

    /** The document types approvals can be delegated for. */
    Set<String> strictTypes() {
        Set<String> out = new TreeSet<>();
        strict.forEach(s -> out.addAll(s.entityTypes()));
        return out;
    }

    boolean strict(String entityType) {
        return strictness(entityType) != null;
    }

    /** What the module of a strict document type asks for, or {@code null} for every other type. */
    StrictApprovals strictness(String entityType) {
        return strict.stream().filter(s -> s.entityTypes().contains(entityType)).findFirst().orElse(null);
    }

    // ---- who stands in for whom today ---------------------------------------------------------------------------

    /** The people somebody stands in for today on documents of a type, the delegation that began first in front. */
    List<String> principals(String delegateId, String entityType) {
        if (delegateId == null || !strict(entityType)) {
            return List.of();
        }
        return today(entityType, "d.\"delegateId\"", List.of(delegateId)).stream().map(StandIn::userId).distinct()
                .toList();
    }

    /** Who stands in today for any of these people on documents of a type. */
    List<StandIn> standIns(Collection<String> userIds, String entityType) {
        return userIds.isEmpty() || !strict(entityType) ? List.of() : today(entityType, "d.\"userId\"", userIds);
    }

    private List<StandIn> today(String entityType, String column, Collection<String> ids) {
        return jdbc.sql("SELECT d.\"delegateId\", d.\"userId\" FROM \"ApprovalDelegation\" d"
                        + " JOIN \"User\" b ON b.id = d.\"delegateId\" AND b.\"isActive\" AND b.\"deletedAt\" IS NULL"
                        + " WHERE d.\"organizationId\" = :org AND d.\"endedAt\" IS NULL"
                        + " AND :today BETWEEN d.\"startDate\" AND d.\"endDate\" AND :type = ANY (d.\"entityTypes\")"
                        + " AND " + column + " IN (:ids) ORDER BY d.\"startDate\", d.\"createdAt\", d.id")
                .param("org", TenantContext.organizationId())
                .param("today", BusinessZone.today())
                .param("type", entityType)
                .param("ids", ids)
                .query((rs, n) -> new StandIn(rs.getString(1), rs.getString(2)))
                .list();
    }

    // ---- administration -----------------------------------------------------------------------------------------

    private record Row(String id, String userId, String delegateId, LocalDate startDate, LocalDate endDate,
            List<String> entityTypes, String reason, Instant createdAt, String createdById, Instant endedAt,
            String endedById) {}

    private static final String COLUMNS = "SELECT id, \"userId\", \"delegateId\", \"startDate\", \"endDate\","
            + " \"entityTypes\", reason, \"createdAt\", \"createdById\", \"endedAt\", \"endedById\""
            + " FROM \"ApprovalDelegation\" WHERE \"organizationId\" = :org";

    private static Row row(ResultSet rs, int n) throws SQLException {
        return new Row(rs.getString(1), rs.getString(2), rs.getString(3), rs.getDate(4).toLocalDate(),
                rs.getDate(5).toLocalDate(), List.of((String[]) rs.getArray(6).getArray()), rs.getString(7),
                instant(rs.getTimestamp(8)), rs.getString(9), instant(rs.getTimestamp(10)), rs.getString(11));
    }

    private static Instant instant(Timestamp at) {
        return (Instant) SqlRows.value(at);
    }

    private boolean manages() {
        return permissions.current().contains(Permissions.APPROVALS__MANAGE);
    }

    /**
     * Delegations, newest first: the ones the caller gave or received, or those of the whole company for holders of
     * {@code approvals:manage} ({@code all}).
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(boolean all) {
        if (all && !manages()) {
            throw ApiException.forbidden("Missing required permission(s): " + Permissions.APPROVALS__MANAGE);
        }
        List<Row> rows = jdbc.sql(COLUMNS + (all ? "" : " AND (\"userId\" = :me OR \"delegateId\" = :me)")
                        + " ORDER BY \"createdAt\" DESC, id LIMIT " + LIST_LIMIT)
                .param("org", TenantContext.organizationId())
                .param("me", TenantContext.userId())
                .query(ApprovalDelegationService::row)
                .list();
        Set<String> ids = new LinkedHashSet<>();
        rows.forEach(r -> ids.addAll(people(r)));
        Map<String, Person> people = assignees.users(ids);
        return rows.stream().map(r -> json(r, people)).toList();
    }

    /** What the form offers: the document types, and the active users matching {@code search} (names only). */
    @Transactional(readOnly = true)
    public Map<String, Object> options(String search) {
        Set<String> types = strictTypes();
        return Obj.of("entityTypes", types, "maxDays", MAX_DAYS, "canManage", manages(),
                "users", types.isEmpty() ? List.of() : assignees.search(search));
    }

    /** Lets a delegate decide for the caller; for somebody else with {@code approvals:manage}. */
    @Transactional
    public Map<String, Object> create(DelegationInput in) {
        String me = TenantContext.userId();
        String userId = in.userId() == null || in.userId().isBlank() ? me : in.userId();
        if (!me.equals(userId)) {
            if (!manages()) {
                throw ApiException.forbidden("Missing required permission(s): " + Permissions.APPROVALS__MANAGE);
            }
            if (me.equals(in.delegateId())) {
                throw ApiException.badRequest("You cannot make yourself the delegate of somebody else");
            }
        }
        LocalDate today = BusinessZone.today();
        if (userId.equals(in.delegateId())) {
            throw ApiException.badRequest("Choose somebody else as the delegate");
        }
        if (assignees.activeUsers(List.of(userId, in.delegateId())).size() < 2) {
            throw ApiException.badRequest("Both people need an active login");
        }
        if (in.startDate().isBefore(today)) {
            throw ApiException.badRequest("The first day has already passed");
        }
        if (in.endDate().isBefore(in.startDate())) {
            throw ApiException.badRequest("The last day is before the first day");
        }
        if (ChronoUnit.DAYS.between(in.startDate(), in.endDate()) >= MAX_DAYS) {
            throw ApiException.badRequest("A delegation lasts at most " + MAX_DAYS + " days. Renew it when it ends");
        }
        Set<String> types = new TreeSet<>(in.entityTypes());
        types.removeAll(strictTypes());
        if (!types.isEmpty()) {
            throw ApiException.badRequest("These approvals cannot be delegated: " + String.join(", ", types));
        }
        Row r = new Row(UUID.randomUUID().toString(), userId, in.delegateId(), in.startDate(), in.endDate(),
                List.copyOf(new TreeSet<>(in.entityTypes())), in.reason().trim(), Instant.now(), me, null, null);
        jdbc.sql("INSERT INTO \"ApprovalDelegation\" (id, \"organizationId\", \"userId\", \"delegateId\", \"startDate\","
                        + " \"endDate\", \"entityTypes\", reason, \"createdAt\", \"createdById\")"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
                .params(r.id(), TenantContext.organizationId(), userId, r.delegateId(), Date.valueOf(r.startDate()),
                        Date.valueOf(r.endDate()), r.entityTypes().toArray(String[]::new), r.reason(),
                        SqlRows.ts(r.createdAt()), me)
                .update();
        audit.recordInTx(AuditInput.of(ENTITY, r.id(), "create", null, Obj.of("userId", userId, "delegateId",
                r.delegateId(), "startDate", r.startDate().toString(), "endDate", r.endDate().toString(), "entityTypes",
                r.entityTypes(), "reason", r.reason())));
        return json(r, assignees.users(people(r)));
    }

    /** Ends a delegation now: by the person who gave it, or a holder of {@code approvals:manage}. */
    @Transactional
    public Map<String, Object> end(String id) {
        String me = TenantContext.userId();
        Row r = jdbc.sql(COLUMNS + " AND id = :id FOR UPDATE").param("org", TenantContext.organizationId())
                .param("id", id).query(ApprovalDelegationService::row).optional().orElse(null);
        if (r == null || !manages() && !me.equals(r.userId()) && !me.equals(r.delegateId())) {
            throw ApiException.notFound("Delegation not found");
        }
        if (!manages() && !me.equals(r.userId())) {
            throw ApiException.forbidden("Only the person who gave the delegation can end it");
        }
        if ("ended".equals(state(r))) {
            throw ApiException.badRequest("This delegation has already ended");
        }
        Instant now = Instant.now();
        jdbc.sql("UPDATE \"ApprovalDelegation\" SET \"endedAt\" = ?, \"endedById\" = ? WHERE id = ?"
                + " AND \"organizationId\" = ?").params(SqlRows.ts(now), me, id, TenantContext.organizationId())
                .update();
        audit.recordInTx(AuditInput.of(ENTITY, id, "cancel", Obj.of("endDate", r.endDate().toString()),
                Obj.of("endedAt", now.toString())));
        Row ended = new Row(r.id(), r.userId(), r.delegateId(), r.startDate(), r.endDate(), r.entityTypes(), r.reason(),
                r.createdAt(), r.createdById(), now, me);
        return json(ended, assignees.users(people(ended)));
    }

    private static String state(Row r) {
        LocalDate today = BusinessZone.today();
        return r.endedAt() != null || r.endDate().isBefore(today) ? "ended"
                : r.startDate().isAfter(today) ? "scheduled" : "active";
    }

    private static List<String> people(Row r) {
        List<String> out = new ArrayList<>(List.of(r.userId(), r.delegateId()));
        if (r.createdById() != null) {
            out.add(r.createdById());
        }
        if (r.endedById() != null) {
            out.add(r.endedById());
        }
        return out;
    }

    private Map<String, Object> json(Row r, Map<String, Person> people) {
        String state = state(r);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.id());
        m.put("user", name(r.userId(), people));
        m.put("delegate", name(r.delegateId(), people));
        m.put("startDate", r.startDate().toString());
        m.put("endDate", r.endDate().toString());
        m.put("entityTypes", r.entityTypes());
        m.put("reason", r.reason());
        m.put("state", state);
        m.put("createdAt", r.createdAt());
        m.put("createdBy", name(r.createdById(), people));
        m.put("endedAt", r.endedAt());
        m.put("endedBy", name(r.endedById(), people));
        m.put("canEnd", !"ended".equals(state) && (r.userId().equals(TenantContext.userId()) || manages()));
        return m;
    }

    private static Map<String, Object> name(String userId, Map<String, Person> people) {
        Person p = userId == null ? null : people.get(userId);
        return p == null ? null : Obj.of("id", p.id(), "name", p.name());
    }
}
