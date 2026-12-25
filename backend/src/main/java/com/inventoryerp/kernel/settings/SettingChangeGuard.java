package com.inventoryerp.kernel.settings;

/**
 * A module that must refuse a change to one of its settings in some situations (for example while open documents were
 * posted under the old value). Asked before the value is written, in the caller's transaction.
 */
public interface SettingChangeGuard {

    /**
     * Throw an {@code ApiException} to refuse the change.
     *
     * @param key the setting
     * @param value the new value (coerced), or {@code null} when the override is removed
     */
    void beforeChange(String key, Object value);
}
