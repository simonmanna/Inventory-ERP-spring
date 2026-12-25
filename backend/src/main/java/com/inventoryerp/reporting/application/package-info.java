/**
 * Report engine, registry, ledger aggregation, statement layouts, exports, saved views and schedules.
 *
 * <p>Named interface for read-only consumers of ledger figures (Decision Center, ADR-S107): {@link ReportEngine#readContext},
 * {@link LedgerAggregator} and {@link OpenItems}. Nothing outside this module writes through it.
 */
@org.springframework.modulith.NamedInterface("application")
package com.inventoryerp.reporting.application;
