package com.inventoryerp.documents.application;

import com.inventoryerp.kernel.security.DocumentPermissionKeys;
import com.inventoryerp.kernel.security.Permissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The document-engine permission keys of the registered document types, for the role editor: per type
 * ({@code document:sales_invoice:post}), per category ({@code document:retail:post}) and for any type
 * ({@code document:post}), one key per engine action ({@link DmsRules#AUDIT_ACTION}). Keys already in the fixed
 * catalog (e.g. {@code document:archive}) are left to it. School types are accepted (roles seeded with them stay
 * editable) but not offered: the school module is not part of this product.
 */
@Component
public class DocumentPermissionCatalog implements DocumentPermissionKeys {

    private static final List<String> ACTIONS = new ArrayList<>(new TreeSet<>(DmsRules.AUDIT_ACTION.keySet()));
    private static final Set<String> HIDDEN_CATEGORIES = Set.of("school");
    private static final Set<String> CATALOG = Set.copyOf(Permissions.ALL);

    private final JdbcClient jdbc;
    private final JsonMapper mapper;

    public DocumentPermissionCatalog(JdbcClient jdbc, JsonMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    private record Type(String code, String name, String category, String base) {}

    private List<Type> types() {
        return jdbc.sql("SELECT code, name, category, security::text AS security FROM \"DocumentTypeDef\" WHERE"
                        + " \"isActive\" = true ORDER BY category, code")
                .query((rs, n) -> new Type(rs.getString("code"), rs.getString("name"), rs.getString("category"),
                        base(rs.getString("security"))))
                .list();
    }

    private String base(String security) {
        if (security == null || security.isBlank()) {
            return "document";
        }
        JsonNode node = mapper.readTree(security).get("basePermission");
        return node != null && node.isString() && !node.asString().isBlank() ? node.asString() : "document";
    }

    @Override
    public Set<String> all() {
        Set<String> out = new LinkedHashSet<>();
        for (Type t : types()) {
            for (String a : ACTIONS) {
                out.add(t.base() + ":" + t.code() + ":" + a);
                out.add(t.base() + ":" + t.category() + ":" + a);
                out.add(t.base() + ":" + a);
            }
        }
        return out;
    }

    @Override
    public List<Group> groups() {
        List<Group> out = new ArrayList<>();
        Map<String, String> categories = new LinkedHashMap<>();
        Set<String> bases = new LinkedHashSet<>();
        for (Type t : types()) {
            if (HIDDEN_CATEGORIES.contains(t.category())) {
                continue;
            }
            categories.putIfAbsent(t.category(), t.base());
            bases.add(t.base());
            out.add(new Group("document_" + t.code(), keys(t.base() + ":" + t.code())));
        }
        categories.forEach((category, base) -> out.add(new Group("documents_" + category + "_category",
                keys(base + ":" + category))));
        for (String base : bases) {
            List<String> generic = keys(base).stream().filter(k -> !CATALOG.contains(k)).toList();
            if (!generic.isEmpty()) {
                out.add(new Group("documents_any_type", generic));
            }
        }
        return out;
    }

    private static List<String> keys(String prefix) {
        return ACTIONS.stream().map(a -> prefix + ":" + a).toList();
    }
}
