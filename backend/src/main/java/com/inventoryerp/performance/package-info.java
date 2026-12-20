/**
 * Performance and goals (ADR-S104): targets, scorecards, evaluations and corrective actions for the company, its
 * departments, teams and employees. Spec with numbered rules: docs/spec/performance.md.
 *
 * <p>This module holds no sales, finance, stock, HR or project calculation. Each owning module implements
 * {@code performance.spi.KpiSource} and hands over two raw parts per figure; nothing here reads their documents.
 */
@org.springframework.modulith.ApplicationModule(displayName = "Performance & Goals")
package com.inventoryerp.performance;
