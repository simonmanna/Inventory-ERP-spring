package com.inventoryerp.kernel.approvals;

import com.inventoryerp.kernel.approvals.ApprovalAdminService.Step;
import com.inventoryerp.kernel.common.Obj;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * Saves approval rules for a module that has its own setup screen for them. The same control applies as on the Approval
 * Workflows screen: where configuration changes are controlled ({@link ControlledConfigService}), a change waits for a
 * second person. Every method answers whether it does.
 */
@Service
public class ApprovalRuleEditor {

    private final ControlledConfigService changes;
    private final ApprovalConfigApplier applier;
    private final JsonMapper mapper;

    public ApprovalRuleEditor(ControlledConfigService changes, ApprovalConfigApplier applier, JsonMapper mapper) {
        this.changes = changes;
        this.applier = applier;
        this.mapper = mapper;
    }

    /** A new active rule for the documents that meet {@code conditions} ({@link ApprovalConditions}). */
    @Transactional
    public boolean create(String name, String entityType, Map<String, Object> conditions, List<Step> steps) {
        return save(ApprovalConfigApplier.WORKFLOW_CREATE, null, Obj.of("name", name, "entityType", entityType,
                "isActive", true, "conditions", conditions, "steps", json(steps)));
    }

    /** Other steps for an existing rule; everything else about it stays. */
    @Transactional
    public boolean replaceSteps(String workflowId, List<Step> steps) {
        return save(ApprovalConfigApplier.WORKFLOW_UPDATE, workflowId, Obj.of("steps", json(steps)));
    }

    @Transactional
    public boolean delete(String workflowId) {
        return save(ApprovalConfigApplier.WORKFLOW_DELETE, workflowId, Map.of());
    }

    private boolean save(String change, String workflowId, Map<String, Object> payload) {
        if (changes.holdIfControlled(change, workflowId, payload) != null) {
            return true;
        }
        applier.apply(change, workflowId, payload);
        return false;
    }

    private List<Object> json(List<Step> steps) {
        return steps.stream().map(s -> (Object) mapper.convertValue(s, LinkedHashMap.class)).toList();
    }
}
