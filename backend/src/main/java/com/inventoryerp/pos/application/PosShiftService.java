package com.inventoryerp.pos.application;

import com.inventoryerp.accounting.application.CashSessionService;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/** Shift handover from the terminal (port of {@code pos-shift.service.ts}). */
@Service
public class PosShiftService {

    private final CashSessionService sessions;
    private final PosAuthService auth;
    private final PosOverridesService overrides;
    private final PosSettingsService settings;

    public PosShiftService(CashSessionService sessions, PosAuthService auth, PosOverridesService overrides,
            PosSettingsService settings) {
        this.sessions = sessions;
        this.auth = auth;
        this.overrides = overrides;
        this.settings = settings;
    }

    /**
     * Incoming PIN + manager PIN (+ pos:override), then the atomic close/open. The company decides in POS Settings whether
     * a manager is needed ({@link PosSettingsService#handoverApproval}); one who is named proves it with the PIN either way.
     */
    public Map<String, Object> handover(String cashRegisterId, BigDecimal closingCounted, String incomingUserId,
            String incomingPin, String approvedById, String managerPin, String varianceReason, BigDecimal openingFloat,
            String notes, Map<String, Object> closingDenomination, Map<String, Object> closingAccounts,
            Map<String, Object> uncountedAccounts, List<Map<String, Object>> closingCurrencies) {
        // Post-parity hardening (owner-approved 2026-11-10): verify-only checks. Nest ran two full PIN logins here,
        // which minted tokens, clocked the manager in (HR), wrote login audit rows and reset failure counters even
        // when the handover then failed. The manager PIN goes through the override lockout after the permission check.
        auth.verifyPin(incomingUserId, incomingPin);
        CashSessionService.HandoverApproval approval = settings.handoverApproval();
        String approver = approvedById == null || approvedById.isBlank() ? null : approvedById;
        if (approver != null) {
            overrides.verifyPinForOverride(approver, managerPin == null ? "" : managerPin, "shift_handover");
        }
        return sessions.handover(new CashSessionService.HandoverInput(cashRegisterId, closingCounted, incomingUserId,
                varianceReason, openingFloat, notes, approver, closingDenomination, closingAccounts, uncountedAccounts,
                closingCurrencies, approval));
    }
}
