-- Wave C (C5, accounting readiness 2026-12-03): finance role templates every organization starts with (new
-- organizations get them from RoleTemplates.FINANCE; keep the two in step). Existing roles with these names are left
-- untouched; assign users to the templates under Settings → Roles.
WITH templates (name, description, permissions) AS (VALUES
    ('Bookkeeper', 'Finance template: drafts journals, enters invoices, payments and expenses, matches bank lines',
     ARRAY['journal_entry:read', 'journal_entry:create', 'account:read', 'invoice:read', 'invoice:create',
           'invoice:update', 'payment:read', 'payment:create', 'expense:read', 'expense:create', 'bank_account:read',
           'bank_account:update', 'partner:read', 'currency:read', 'tax:read', 'fiscal_period:read']),
    ('Accountant', 'Finance template: posts and reverses journals, posts invoices, allocates payments, settles VAT,'
                   ' signs off bank reconciliations, maintains rates',
     ARRAY['journal_entry:read', 'journal_entry:post', 'journal_entry:reverse', 'account:read', 'invoice:read',
           'invoice:post', 'payment:read', 'payment:allocate', 'expense:read', 'bank_account:read',
           'bank_reconciliation:approve', 'partner:read', 'currency:read', 'currency:update', 'currency:approve',
           'tax:read', 'tax:settle', 'fiscal_period:read', 'report:accounting', 'report:ar']),
    ('Finance Manager', 'Finance template: closes, locks and reopens periods, closes the year, overrides the integrity'
                        ' gate with a reason, approves rate overrides',
     ARRAY['journal_entry:read', 'journal_entry:post', 'journal_entry:reverse', 'account:read', 'invoice:read',
           'payment:read', 'expense:read', 'bank_account:read', 'bank_reconciliation:approve', 'partner:read',
           'currency:read', 'currency:approve', 'currency:rate_override', 'tax:read', 'tax:settle', 'fiscal_period:read',
           'fiscal_period:update', 'fiscal_period:close', 'fiscal_period:lock', 'fiscal_period:reopen',
           'fiscal_period:close_override', 'fiscal_year:close', 'report:accounting', 'report:ar'])
)
INSERT INTO "Role" (id, "organizationId", name, description, "isSystem", permissions, "updatedAt")
SELECT gen_random_uuid()::text, o.id, t.name, t.description, false, t.permissions, CURRENT_TIMESTAMP
  FROM "Organization" o CROSS JOIN templates t
ON CONFLICT ("organizationId", name) DO NOTHING;
