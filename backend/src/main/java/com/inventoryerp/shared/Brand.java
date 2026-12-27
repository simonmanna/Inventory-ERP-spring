package com.inventoryerp.shared;

/**
 * The product's name as people read it (owner, 2026-12-27): "AXEN ERP" is the ERP, the POS and the app, "AXEN" the
 * system as a whole. Only for text shown to a person. Package names, metric and job names, cipher salts, the licence
 * issuer, storage keys and calendar UIDs keep their old spelling, because stored data and other programs rely on them.
 */
public final class Brand {

    public static final String APP_NAME = "AXEN ERP";
    public static final String SYSTEM_NAME = "AXEN";

    private Brand() {}
}
