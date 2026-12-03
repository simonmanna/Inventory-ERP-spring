-- SF-13 (sales flow audit 2026-12-01): only Administrator held any sales:* permission, so nobody else could sell or
-- approve, and with self-approval off an order above the discount limit could not be approved at all. Five editable
-- role templates per organization split the order-to-cash steps (separation of duties: the salesperson does not
-- approve, the AR clerk does not dispatch, the credit controller releases credit holds). Existing roles with these
-- names are left untouched; assign users to the templates under Settings → Roles.
WITH templates (name, description, permissions) AS (VALUES
    ('Salesperson', 'Sales template: quotations and orders for own customers, submit for approval, request changes',
     ARRAY['sales:order:read', 'sales:order:write', 'sales:order:confirm', 'sales:order:amend', 'sales:quotation:read',
           'sales:quotation:write', 'sales:quotation:send', 'sales:quotation:convert', 'sales:customer:read',
           'sales:pricing:read', 'sales:delivery:read', 'sales:return:read', 'sales:return:write',
           'sales:complaint:read', 'sales:complaint:write', 'sales:report:read', 'sales:collections:read',
           'partner:read', 'partner:create', 'product:read', 'inventory:read', 'invoice:read', 'payment:read',
           'crm:activity:read', 'crm:activity:write']),
    ('Sales Manager', 'Sales template: approves orders, changes, quotations and returns; closes short and cancels',
     ARRAY['sales:order:read', 'sales:order:read_all', 'sales:order:write', 'sales:order:confirm', 'sales:order:approve',
           'sales:order:amend', 'sales:order:amend_approve', 'sales:order:cancel', 'sales:order:close_short',
           'sales:order:hold_release', 'sales:quotation:read', 'sales:quotation:write', 'sales:quotation:approve',
           'sales:quotation:send', 'sales:quotation:convert', 'sales:customer:read', 'sales:customer:manage',
           'sales:pricing:read', 'sales:pricing:manage', 'sales:agreement:read', 'sales:agreement:manage',
           'sales:delivery:read', 'sales:delivery:approve', 'sales:return:read', 'sales:return:write',
           'sales:return:approve', 'sales:complaint:read', 'sales:complaint:write', 'sales:report:read',
           'sales:cost:read', 'sales:commission:read', 'sales:target:manage', 'sales:collections:read',
           'partner:read', 'partner:create', 'partner:update', 'product:read', 'inventory:read', 'invoice:read',
           'payment:read', 'credit_note:read', 'crm:activity:read', 'crm:activity:write']),
    ('Dispatcher', 'Sales template: plans and dispatches deliveries, records proof of delivery, issues gate passes',
     ARRAY['sales:order:read', 'sales:order:read_all', 'sales:delivery:read', 'sales:delivery:write',
           'sales:delivery:dispatch', 'sales:delivery:confirm', 'sales:delivery:cancel', 'sales:return:read',
           'fleet_dispatch:read', 'fleet_dispatch:create', 'fleet_dispatch:plan', 'fleet_dispatch:update',
           'fleet_trip:read', 'fleet_trip:create', 'fleet_trip:update', 'fleet_trip:dispatch', 'fleet_trip:deliver',
           'fleet_vehicle:read', 'fleet_driver:read', 'gate_pass:read', 'gate_pass:issue', 'product:read',
           'inventory:read', 'partner:read']),
    ('AR Clerk', 'Sales template: invoices orders, records receipts and deposits, follows up collections',
     ARRAY['sales:order:read', 'sales:order:read_all', 'sales:invoice:create', 'sales:deposit:record',
           'sales:collections:read', 'sales:collections:manage', 'sales:customer:read', 'sales:report:read',
           'sales:return:read', 'invoice:read', 'invoice:create', 'invoice:update', 'invoice:post', 'invoice:send',
           'payment:read', 'payment:create', 'payment:allocate', 'credit_note:read', 'partner:read', 'product:read',
           'report:ar']),
    ('Credit Controller', 'Sales template: credit limits and holds, credit notes, refunds, write-offs and voids',
     ARRAY['sales:order:read', 'sales:order:read_all', 'sales:order:hold_release', 'sales:customer:read',
           'sales:credit_note:write', 'sales:deposit:refund', 'sales:deposit:classify', 'sales:write_off:post',
           'sales:return:read', 'sales:return:write_off', 'sales:collections:read', 'sales:collections:manage',
           'sales:report:read', 'credit:read', 'credit:manage', 'credit:override', 'credit_control:read',
           'credit_control:manage', 'credit_control:override', 'credit_note:read', 'credit_note:create',
           'credit_note:post', 'credit_note:reverse', 'invoice:read', 'payment:read', 'payment:void', 'partner:read',
           'report:ar'])
)
INSERT INTO "Role" (id, "organizationId", name, description, "isSystem", permissions, "updatedAt")
SELECT gen_random_uuid()::text, o.id, t.name, t.description, false, t.permissions, CURRENT_TIMESTAMP
  FROM "Organization" o CROSS JOIN templates t
ON CONFLICT ("organizationId", name) DO NOTHING;
