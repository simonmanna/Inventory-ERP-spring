package com.inventoryerp.accounting.application;

import com.inventoryerp.shared.web.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * ADR-S106, release switch: whether this installation lets a till take payment in other currencies. It is off by
 * default ({@code POS_MULTI_CURRENCY_ENABLED}) and is switched on only after the reconciliation gate of the ADR has
 * passed, because the phases of the feature merge one at a time. While it is off, till currencies cannot be set up and
 * tills are told of none.
 */
@Component
public class TillCurrencySwitch {

    private volatile boolean on;

    public TillCurrencySwitch(@Value("${app.pos.multi-currency.enabled:false}") boolean on) {
        this.on = on;
    }

    public boolean isOn() {
        return on;
    }

    /** Refuse a set-up step or a foreign tender while the installation has the feature off. */
    public void requireOn() {
        if (!on) {
            throw ApiException.conflict("Taking payment in other currencies is not switched on for this installation");
        }
    }

    /** For a test that proves the off state; production code never calls this. */
    public void set(boolean on) {
        this.on = on;
    }
}
