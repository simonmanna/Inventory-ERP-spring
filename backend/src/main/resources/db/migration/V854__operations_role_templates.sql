-- Sales Cashier and Warehouse role templates (owner request 2026-12-14). New organizations get them from
-- RoleTemplates.OPERATIONS; keep the two in step. Existing roles with these names are left untouched and nobody is
-- assigned to them: choose the role per user under Settings → Staff.
WITH templates (name, description, permissions) AS (VALUES
    ('Sales Cashier', 'Operations template: registers direct sales, records customer receipts and deposits, reprints invoices',
     ARRAY['sales:order:read', 'sales:order:write', 'sales:order:confirm', 'sales:invoice:create',
           'sales:deposit:record', 'sales:customer:read', 'sales:pricing:read', 'sales:delivery:read',
           'invoice:read', 'invoice:post', 'payment:read', 'payment:create', 'payment:allocate', 'partner:read',
           'partner:create', 'product:read', 'inventory:read', 'inventory_location:read', 'branch:read',
           'uom:read', 'tax:read', 'currency:read']),
    ('Warehouse', 'Operations template: receives, issues, transfers and counts stock, dispatches deliveries, receives returns',
     ARRAY['sales:order:read', 'sales:order:read_all', 'sales:delivery:read', 'sales:delivery:write',
           'sales:delivery:dispatch', 'sales:delivery:confirm', 'sales:return:read', 'sales:return:write',
           'purchase_order:read', 'goods_receipt:read', 'goods_receipt:create', 'goods_receipt:post',
           'inventory:read', 'inventory_location:read', 'inventory_doc:read', 'inventory_doc:create',
           'inventory_doc:update', 'inventory_count:read', 'inventory_count:count', 'inventory_count:submit',
           'warehouse:read', 'warehouse:operate', 'gate_pass:read', 'gate_pass:issue', 'product:read',
           'product_category:read', 'uom:read', 'branch:read', 'partner:read'])
)
INSERT INTO "Role" (id, "organizationId", name, description, "isSystem", permissions, "updatedAt")
SELECT gen_random_uuid()::text, o.id, t.name, t.description, false, t.permissions, CURRENT_TIMESTAMP
  FROM "Organization" o CROSS JOIN templates t
ON CONFLICT ("organizationId", name) DO NOTHING;
