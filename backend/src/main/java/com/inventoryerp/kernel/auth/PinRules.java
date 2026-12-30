package com.inventoryerp.kernel.auth;

import com.inventoryerp.shared.web.ApiException;

/**
 * What a new POS PIN may not be: one digit over and over, or digits counting up or down. Those are the first ones anybody
 * tries. A PIN that is already set keeps working until it is changed.
 */
public final class PinRules {

    private PinRules() {}

    /** Refuse a new PIN that is easy to guess. */
    public static void refuseWeak(String pin) {
        if (weak(pin)) {
            throw ApiException.badRequest("This PIN is too easy to guess. Do not use the same digit over and over, or digits"
                    + " in a row such as 1234.");
        }
    }

    static boolean weak(String pin) {
        if (pin == null || pin.length() < 2) {
            return false;
        }
        int step = pin.charAt(1) - pin.charAt(0);
        if (Math.abs(step) > 1) {
            return false;
        }
        for (int i = 2; i < pin.length(); i++) {
            if (pin.charAt(i) - pin.charAt(i - 1) != step) {
                return false;
            }
        }
        return true;
    }
}
