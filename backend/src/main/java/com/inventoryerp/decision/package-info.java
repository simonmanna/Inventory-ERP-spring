/**
 * Decision Center (ADR-S107): business intelligence, simulation and predictive planning. Spec with numbered rules:
 * docs/spec/decision-center.md.
 *
 * <p>Read-only towards the books: the module reads the ledger, open items and other modules' figures through their
 * application interfaces and writes only its own {@code Dc*} tables. It never writes a journal, stock or payment row
 * (DecisionIsolationTest); actions it prepares are drafts created through the owning module's service.
 */
@org.springframework.modulith.ApplicationModule(displayName = "Decision Center")
package com.inventoryerp.decision;
