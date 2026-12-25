package com.inventoryerp.kernel.approvals;

import java.util.Set;

/**
 * Document types with a stricter approval than the usual one (ADR-S104, docs/spec/performance.md section 10). A module
 * names its types by publishing one bean; every other type keeps the behaviour of ADR-S061.
 *
 * <ul>
 * <li>No rule, or a stage nobody can decide on: the document cannot be submitted (APR-5). For other types no rule means
 * that no approval is needed.
 * <li>The people named in the snapshot key {@code makerIds} (comma separated: who prepared the document, and who answers
 * for what it says) never decide, and nobody decides for them (APR-4).
 * <li>A department manager who may not decide is replaced by the line manager of whoever submitted (APR-3).
 * <li>A rejection says why (APR-6).
 * <li>Approvals can be delegated (APR-8, {@link ApprovalDelegationService}).
 * </ul>
 */
public interface StrictApprovals {

    /** The {@code entityType} of these documents. */
    Set<String> entityTypes();
}
