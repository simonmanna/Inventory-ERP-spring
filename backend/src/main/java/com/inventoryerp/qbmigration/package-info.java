/**
 * Moving a company from QuickBooks Desktop (ADR-S110). Holds which record here stands for which QuickBooks record;
 * accounts, partners and products themselves are written by the services of accounting and core.
 *
 * <p>Spec: docs/spec/quickbooks-migration.md. New module, no NestJS counterpart.
 */
@org.springframework.modulith.ApplicationModule(displayName = "QuickBooks migration")
package com.inventoryerp.qbmigration;
