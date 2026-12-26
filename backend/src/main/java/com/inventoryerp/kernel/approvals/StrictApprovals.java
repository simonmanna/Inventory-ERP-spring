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
 * for what it says) do not decide, and nobody decides for them (APR-4), unless they hold {@link #decidesOwn}.
 * <li>A department manager who may not decide is replaced by the line manager of whoever submitted (APR-3).
 * <li>Holders of {@link #decidesAll} decide beside the approver a rule names (APR-14), as far as {@link #everywhere} lets
 * them.
 * <li>A rejection says why (APR-6).
 * <li>Approvals can be delegated (APR-8, {@link ApprovalDelegationService}).
 * </ul>
 */
public interface StrictApprovals {

    /** The {@code entityType} of these documents. */
    Set<String> entityTypes();

    /**
     * The permission whose holders may decide on every one of these documents: beside the people its rule names, and
     * instead of them when it names nobody who can. A document no rule covers stays refused. {@code null}: only the rules
     * say who decides.
     */
    default String decidesAll() {
        return null;
    }

    /**
     * Whether {@link #decidesAll} is of use to this holder. A module says no for somebody who may see only a part of the
     * company; a rule can still name them.
     */
    default boolean everywhere(String userId) {
        return true;
    }

    /**
     * The permission that lets an approver decide on a document they prepared or answer for. It makes nobody an approver.
     * {@code null}: nobody may.
     */
    default String decidesOwn() {
        return null;
    }
}
