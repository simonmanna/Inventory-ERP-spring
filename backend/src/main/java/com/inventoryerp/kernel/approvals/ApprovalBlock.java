package com.inventoryerp.kernel.approvals;

/**
 * Why nobody can approve a request (fail closed, ADR-S061 amendment of 2026-12-19). The rule that should name the
 * approver is incomplete, broken or gone, so the request waits until the rule is repaired or a rule administrator sends
 * it back. {@code code} goes to the screens, {@code text} completes "nobody can approve it: …".
 */
enum ApprovalBlock {
    NO_RULE("no_rule", "no approval rule covers it"),
    RULE_DELETED("rule_deleted", "the approval rule was deleted"),
    STAGE_MISSING("stage_missing", "the approval rule has no stage for it"),
    NO_DEPARTMENT_HEAD("no_department_head", "the department has no head who can decide"),
    NO_LINE_MANAGER("no_line_manager", "whoever asks for it has no line manager who can decide"),
    NO_ASSIGNED_USER("no_assigned_user", "none of the assigned users can decide"),
    NO_ROLE_HOLDER("no_role_holder", "nobody else holds the assigned role"),
    RULE_UNREADABLE("rule_unreadable", "the approval rule cannot be read");

    private final String code;
    private final String text;

    ApprovalBlock(String code, String text) {
        this.code = code;
        this.text = text;
    }

    String code() {
        return code;
    }

    String text() {
        return text;
    }

    /** The answer to anyone who tries to decide. */
    String refusal() {
        return "Nobody can approve this request: " + text + ". A rule administrator has to repair the approval rule or"
                + " send the request back";
    }

    /** The rule itself is sound, it only names nobody who can decide. */
    boolean nobodyNamed() {
        return switch (this) {
            case NO_DEPARTMENT_HEAD, NO_LINE_MANAGER, NO_ASSIGNED_USER, NO_ROLE_HOLDER -> true;
            default -> false;
        };
    }

    static String codeOf(ApprovalBlock block) {
        return block == null ? null : block.code;
    }
}
