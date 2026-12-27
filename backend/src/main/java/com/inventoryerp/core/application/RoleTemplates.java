package com.inventoryerp.core.application;

import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * SF-13 (sales flow audit 2026-12-01): editable sales role templates every organization starts with, so the
 * order-to-cash steps can be split between people (separation of duties). V791 created the same templates for the
 * organizations that existed then; keep the two in step when a template changes. V879 added the permissions of the move
 * from the old books (ADR-S108) to the templates that carry them here, V887_2 and V887_7 those of site measurements (ADR-S111),
 * V887_6 the lists that the forms of the finance templates need (journals, products).
 */
public final class RoleTemplates {

    /** One template role. */
    public record Template(String name, String description, List<String> permissions) {}

    public static final List<Template> SALES = List.of(
            new Template("Salesperson",
                    "Sales template: quotations and orders for own customers, submit for approval, request changes",
                    List.of("sales:order:read", "sales:order:write", "sales:order:confirm", "sales:order:amend",
                    "sales:quotation:read", "sales:quotation:write", "sales:quotation:send",
                    "sales:quotation:convert", "sales:customer:read", "sales:pricing:read", "sales:delivery:read",
                    "sales:return:read", "sales:return:write", "sales:complaint:read", "sales:complaint:write",
                    "sales:report:read", "sales:collections:read", "partner:read", "partner:create", "product:read",
                    "inventory:read", "invoice:read", "payment:read", "crm:activity:read", "crm:activity:write",
                    "sales:measurement:read", "sales:measurement:write", "sales:measurement:assign",
                    "sales:measurement:quote", "sales:measurement:customers")),
            new Template("Sales Manager",
                    "Sales template: approves orders, changes, quotations and returns; closes short and cancels",
                    List.of("sales:order:read", "sales:order:read_all", "sales:order:write", "sales:order:confirm",
                    "sales:order:approve", "sales:order:amend", "sales:order:amend_approve", "sales:order:cancel",
                    "sales:order:close_short", "sales:order:hold_release", "sales:quotation:read",
                    "sales:quotation:write", "sales:quotation:approve", "sales:quotation:send",
                    "sales:quotation:convert", "sales:customer:read", "sales:customer:manage", "sales:pricing:read",
                    "sales:pricing:manage", "sales:agreement:read", "sales:agreement:manage", "sales:delivery:read",
                    "sales:delivery:approve", "sales:return:read", "sales:return:write", "sales:return:approve",
                    "sales:complaint:read", "sales:complaint:write", "sales:report:read", "sales:cost:read",
                    "sales:commission:read", "sales:target:manage", "sales:collections:read", "partner:read",
                    "partner:create", "partner:update", "product:read", "inventory:read", "invoice:read",
                    "payment:read", "credit_note:read", "crm:activity:read", "crm:activity:write",
                    "opening_balance:create", "sales:measurement:read", "sales:measurement:write",
                    "sales:measurement:assign", "sales:measurement:quote", "sales:measurement:customers")),
            new Template("Dispatcher",
                    "Sales template: plans and dispatches deliveries, records proof of delivery, issues gate passes",
                    List.of("sales:order:read", "sales:order:read_all", "sales:delivery:read", "sales:delivery:write",
                    "sales:delivery:dispatch", "sales:delivery:confirm", "sales:delivery:cancel",
                    "sales:return:read", "fleet_dispatch:read", "fleet_dispatch:create", "fleet_dispatch:plan",
                    "fleet_dispatch:update", "fleet_trip:read", "fleet_trip:create", "fleet_trip:update",
                    "fleet_trip:dispatch", "fleet_trip:deliver", "fleet_vehicle:read", "fleet_driver:read",
                    "gate_pass:read", "gate_pass:issue", "product:read", "inventory:read", "partner:read")),
            new Template("AR Clerk",
                    "Sales template: invoices orders, records receipts and deposits, follows up collections",
                    List.of("sales:order:read", "sales:order:read_all", "sales:invoice:create", "sales:deposit:record",
                    "sales:collections:read", "sales:collections:manage", "sales:customer:read", "sales:report:read",
                    "sales:return:read", "invoice:read", "invoice:create", "invoice:update", "invoice:post",
                    "invoice:send", "payment:read", "payment:create", "payment:allocate", "credit_note:read",
                    "partner:read", "product:read", "report:ar")),
            new Template("Credit Controller",
                    "Sales template: credit limits and holds, credit notes, refunds, write-offs and voids",
                    List.of("sales:order:read", "sales:order:read_all", "sales:order:hold_release", "sales:customer:read",
                    "sales:credit_note:write", "sales:deposit:refund", "sales:deposit:classify",
                    "sales:write_off:post", "sales:return:read", "sales:return:write_off", "sales:collections:read",
                    "sales:collections:manage", "sales:report:read", "credit:read", "credit:manage",
                    "credit:override", "credit_control:read", "credit_control:manage", "credit_control:override",
                    "credit_note:read", "credit_note:create", "credit_note:post", "credit_note:reverse",
                    "invoice:read", "payment:read", "payment:void", "partner:read", "report:ar")));

    /**
     * Wave C (C5, accounting readiness 2026-12-03): finance role templates that split the record-to-report steps. The
     * bookkeeper prepares (drafts journals, enters documents, matches bank lines); the accountant posts, reverses,
     * settles VAT and signs off bank reconciliations; the finance manager closes and locks periods and years and may
     * override the integrity gate. V827 created the same templates for the organizations that existed then.
     */
    public static final List<Template> FINANCE = List.of(
            new Template("Bookkeeper",
                    "Finance template: drafts journals, enters invoices, payments and expenses, matches bank lines",
                    List.of("journal_entry:read", "journal_entry:create", "account:read", "invoice:read",
                    "invoice:create", "invoice:update", "payment:read", "payment:create", "expense:read",
                    "expense:create", "bank_account:read", "bank_account:update", "partner:read", "currency:read",
                    "tax:read", "fiscal_period:read", "opening_balance:create", "journal:read", "product:read")),
            new Template("Accountant",
                    "Finance template: posts and reverses journals, posts invoices, allocates payments, settles VAT,"
                            + " signs off bank reconciliations, maintains rates",
                    List.of("journal_entry:read", "journal_entry:post", "journal_entry:reverse", "account:read",
                    "invoice:read", "invoice:post", "payment:read", "payment:allocate", "expense:read",
                    "bank_account:read", "bank_reconciliation:approve", "partner:read", "currency:read",
                    "currency:update", "currency:approve", "tax:read", "tax:settle", "fiscal_period:read",
                    "report:accounting", "report:ar", "opening_balance:create", "opening_balance:approve",
                    "journal:read")),
            new Template("Finance Manager",
                    "Finance template: closes, locks and reopens periods, closes the year, overrides the integrity"
                            + " gate with a reason, approves rate overrides",
                    List.of("journal_entry:read", "journal_entry:post", "journal_entry:reverse", "account:read",
                    "invoice:read", "payment:read", "expense:read", "bank_account:read", "bank_reconciliation:approve",
                    "bank_reconciliation:reopen", "bank_reconciliation:reopen_approve",
                    "partner:read", "currency:read", "currency:approve", "currency:rate_override", "tax:read",
                    "tax:settle", "fiscal_period:read", "fiscal_period:update", "fiscal_period:sign_off",
                    "fiscal_period:close", "fiscal_period:lock", "fiscal_period:reopen",
                    "fiscal_period:close_override", "fiscal_year:close",
                    "report:accounting", "report:ar", "opening_balance:create", "opening_balance:approve",
                    "opening_balance:close", "journal:read")));

    /**
     * Operations templates (owner request 2026-12-14, V854): the counter and the store next to the sales and finance
     * roles. Both only make documents: discounts over the limit, voids, refunds, credit, stock adjustments, write-offs
     * and transfers are approved by someone else. "Sales Cashier", because "Cashier" is already the POS till role.
     */
    public static final List<Template> OPERATIONS = List.of(
            new Template("Sales Cashier",
                    "Operations template: registers direct sales, records customer receipts and deposits, reprints"
                            + " invoices",
                    List.of("sales:order:read", "sales:order:write", "sales:order:confirm",
                    "sales:invoice:create", "sales:deposit:record", "sales:customer:read",
                    "sales:pricing:read", "sales:delivery:read", "invoice:read", "invoice:post",
                    "payment:read", "payment:create", "payment:allocate", "partner:read",
                    "partner:create", "product:read", "inventory:read", "inventory_location:read",
                    "branch:read", "uom:read", "tax:read", "currency:read")),
            new Template("Warehouse",
                    "Operations template: receives, issues, transfers and counts stock, dispatches deliveries,"
                            + " receives returns",
                    List.of("sales:order:read", "sales:order:read_all", "sales:delivery:read",
                    "sales:delivery:write", "sales:delivery:dispatch", "sales:delivery:confirm",
                    "sales:return:read", "sales:return:write", "purchase_order:read",
                    "goods_receipt:read", "goods_receipt:create", "goods_receipt:post", "inventory:read",
                    "inventory_location:read", "inventory_doc:read", "inventory_doc:create",
                    "inventory_doc:update", "inventory_count:read", "inventory_count:count",
                    "inventory_count:submit", "warehouse:read", "warehouse:operate", "gate_pass:read",
                    "gate_pass:issue", "product:read", "product_category:read", "uom:read",
                    "branch:read", "partner:read")));

    /**
     * Field template (ADR-S111): measures on site. Sees only the jobs given to them or started by them, and no price,
     * customer balance or quotation content. V887_2 created the same template for the organizations that existed then.
     */
    public static final List<Template> FIELD = List.of(
            new Template("Field Operator",
                    "Field template: measures on site and sends the measurements to sales; sees no prices",
                    List.of("sales:measurement:read", "sales:measurement:write")));

    private RoleTemplates() {}

    /** Create the templates the organization does not have yet (by name). */
    public static void seed(JdbcClient jdbc, String orgId) {
        for (Template t : Stream.of(SALES, FINANCE, OPERATIONS, FIELD).flatMap(List::stream).toList()) {
            jdbc.sql("INSERT INTO \"Role\" (id, \"organizationId\", name, description, \"isSystem\", permissions,"
                    + " \"updatedAt\") VALUES (?, ?, ?, ?, false, ?, now()) ON CONFLICT (\"organizationId\", name) DO NOTHING")
                    .params(UUID.randomUUID().toString(), orgId, t.name(), t.description(),
                            t.permissions().toArray(String[]::new)).update();
        }
    }
}
