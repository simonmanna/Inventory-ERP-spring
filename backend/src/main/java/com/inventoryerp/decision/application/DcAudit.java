package com.inventoryerp.decision.application;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/** DC-RULE-7: one append-only row per change of a Decision Center record. */
@Component
class DcAudit {

    private final DcDb db;

    DcAudit(DcDb db) {
        this.db = db;
    }

    void record(String entityType, String entityId, String action, Map<String, Object> detail) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("entityType", entityType);
        row.put("entityId", entityId);
        row.put("action", action);
        row.put("detail", detail == null ? null : DcDb.jsonb(DcHash.canonical(detail)));
        row.put("createdBy", DcDb.user());
        db.insert("DcAuditEvent", row);
    }
}
