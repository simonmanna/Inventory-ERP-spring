package com.inventoryerp.accounting.application;

import com.inventoryerp.kernel.settings.SettingChangeGuard;
import com.inventoryerp.shared.web.ApiException;
import java.math.BigDecimal;
import org.springframework.stereotype.Component;

/**
 * The cash difference from which another person must approve the end of a shift
 * ({@link CashSessionService#varianceApprovalThreshold}) is an amount above zero. A stored zero would be read as "not
 * set", so the installation's default would apply without a word: it is refused instead. Removing the setting is the
 * way back to the default.
 */
@Component
public class CashDifferenceLimitGuard implements SettingChangeGuard {

    static final String KEY = "cash.varianceApprovalThreshold";

    @Override
    public void beforeChange(String key, Object value) {
        if (KEY.equals(key) && value instanceof Number n && new BigDecimal(n.toString()).signum() <= 0) {
            throw ApiException.badRequest("The cash difference that needs a manager must be an amount above 0");
        }
    }
}
