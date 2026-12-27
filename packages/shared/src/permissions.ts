/**
 * RBAC permission catalog. Format: `resource:action` (ADR Phase 0 auth).
 * Shared so the API guards and the Web permission-aware menus agree.
 */

export const PERMISSIONS = {
  organization: {
    create: 'organization:create',
    read: 'organization:read',
    update: 'organization:update',
    delete: 'organization:delete',
  },
  user: {
    create: 'user:create',
    read: 'user:read',
    update: 'user:update',
    delete: 'user:delete',
  },
  role: {
    create: 'role:create',
    read: 'role:read',
    update: 'role:update',
    delete: 'role:delete',
  },
  partner: {
    create: 'partner:create',
    read: 'partner:read',
    update: 'partner:update',
    delete: 'partner:delete',
  },
  partnerCategory: {
    create: 'partner_category:create',
    read: 'partner_category:read',
    update: 'partner_category:update',
    delete: 'partner_category:delete',
  },
  product: {
    create: 'product:create',
    read: 'product:read',
    update: 'product:update',
    delete: 'product:delete',
  },
  productCategory: {
    create: 'product_category:create',
    read: 'product_category:read',
    update: 'product_category:update',
    delete: 'product_category:delete',
  },
  uom: {
    create: 'uom:create',
    read: 'uom:read',
    update: 'uom:update',
    delete: 'uom:delete',
  },
  uomCategory: {
    create: 'uom_category:create',
    read: 'uom_category:read',
    update: 'uom_category:update',
    delete: 'uom_category:delete',
  },
  tax: {
    create: 'tax:create',
    read: 'tax:read',
    update: 'tax:update',
    delete: 'tax:delete',
    /**
     * Finance readiness audit A4 (owner decision 2026-11-23): settle a VAT period (post the offset entry and lock the
     * period's tax postings) and undo the latest settlement. Used to need only journal_entry:create, the maker's
     * permission. V652 grants it to Administrator and to every role that holds journal_entry:post.
     */
    settle: 'tax:settle',
  },
  // ---- Withholding tax certificates (ADR-S071; Spring-native) ----
  withholding: {
    /// Withholding tax certificates (issued to suppliers, received from customers) and the filing report.
    read: 'withholding:read',
    /// Correct certificate notes and the number of a certificate received from a customer.
    update: 'withholding:update',
  },
  currency: {
    create: 'currency:create',
    read: 'currency:read',
    update: 'currency:update',
    delete: 'currency:delete',
    /// Approve or reject exchange rates entered by someone else (FX-2 B, maker-checker).
    approve: 'currency:approve',
    /// State a transaction rate outside the company's rate-policy tolerance (with a reason).
    rateOverride: 'currency:rate_override',
    /// Configure the company's exchange-rate policies per transaction context.
    policy: 'currency:policy',
  },
  fiscalPeriod: {
    create: 'fiscal_period:create',
    read: 'fiscal_period:read',
    update: 'fiscal_period:update',
    delete: 'fiscal_period:delete',
    // N-2: reopen is a distinct control from ordinary period updates — it
    // reverses a closing journal and reopens posted books.
    reopen: 'fiscal_period:reopen',
    // Wave C (C3): close a period while ledger integrity findings are open,
    // with a recorded reason.
    closeOverride: 'fiscal_period:close_override',
    // Wave C (C5): closing and locking a period were ordinary updates
    // (fiscal_period:update); a lock cannot be undone.
    close: 'fiscal_period:close',
    lock: 'fiscal_period:lock',
    // Wave D (D6): signing a step of the close checklist off was an ordinary
    // update (fiscal_period:update, which also edits periods and their controls).
    signOff: 'fiscal_period:sign_off',
  },
  // Wave C (C5): the year close (posts the closing balances, locks the year).
  fiscalYear: {
    close: 'fiscal_year:close',
  },
  // Wave C (C5): signing off (locking) a bank reconciliation statement; matching
  // stays bank_account:update.
  bankReconciliation: {
    approve: 'bank_reconciliation:approve',
    // Owner decision 2026-12-22: reopening the latest lock, and approving that
    // where a workflow asks for it, are controls of their own.
    reopen: 'bank_reconciliation:reopen',
    reopenApprove: 'bank_reconciliation:reopen_approve',
  },
  setting: {
    read: 'setting:read',
    update: 'setting:update',
  },
  auditLog: {
    read: 'audit_log:read',
  },
  costCenter: {
    create: 'cost_center:create',
    read: 'cost_center:read',
    update: 'cost_center:update',
    delete: 'cost_center:delete',
    allocate: 'cost_center:allocate',
  },
  // ---- ADR-S007 — landed costing, costing policy, cost centres ----
  costingPolicy: {
    read: 'costing_policy:read',
    manage: 'costing_policy:manage',
    approve: 'costing_policy:approve',
  },
  // ---- ADR-S008 — standard & process costing ----
  standardCost: {
    read: 'standard_cost:read',
    manage: 'standard_cost:manage',
    approve: 'standard_cost:approve',
  },
  processCosting: {
    read: 'process_costing:read',
    manage: 'process_costing:manage',
    close: 'process_costing:close',
  },
  // ---- ADR-PROCUREMENT-001 — Source-to-Pay ----
  supplier: {
    read: 'supplier:read',
    manage: 'supplier:manage',
    approve: 'supplier:approve',
    verifyBank: 'supplier:verify_bank',
  },
  procurementPolicy: {
    read: 'procurement_policy:read',
    manage: 'procurement_policy:manage',
    approve: 'procurement_policy:approve',
  },
  rfq: {
    read: 'rfq:read',
    manage: 'rfq:manage',
    award: 'rfq:award',
  },
  purchaseAgreement: {
    read: 'purchase_agreement:read',
    manage: 'purchase_agreement:manage',
    approve: 'purchase_agreement:approve',
  },
  budgetControl: {
    override: 'budget:override',
    commitments: 'commitment:read',
  },
  poChange: {
    request: 'po_change:request',
    approve: 'po_change:approve',
  },
  supplierClaim: {
    read: 'supplier_claim:read',
    manage: 'supplier_claim:manage',
  },
  inspection: {
    read: 'inspection:read',
    manage: 'inspection:manage',
  },
  emergencyPurchase: {
    review: 'emergency_purchase:review',
  },
  receiving: {
    overrideEvidence: 'receiving:override_evidence',
  },
  replenishment: {
    read: 'replenishment:read',
    manage: 'replenishment:manage',
  },
  procurementAnalytics: {
    read: 'procurement_analytics:read',
  },
  supplierPortal: {
    manage: 'supplier_portal:manage',
  },
  landedCost: {
    read: 'landed_cost:read',
    create: 'landed_cost:create',
    approve: 'landed_cost:approve',
    post: 'landed_cost:post',
    reverse: 'landed_cost:reverse',
    configure: 'landed_cost:configure',
    overrideTax: 'landed_cost:override_tax',
    resolveLineage: 'landed_cost:resolve_lineage',
    overrideDuplicate: 'landed_cost:override_duplicate',
    customsAdjust: 'landed_cost:customs_adjust',
  },
  // ---- ADR-S005 — accounting completion ----
  budget: {
    read: 'budget:read',
    create: 'budget:create',
    update: 'budget:update',
    delete: 'budget:delete',
    approve: 'budget:approve',
  },
  openingBalance: {
    read: 'opening_balance:read',
    /** Posts directly, in a company without a cut-off date. */
    post: 'opening_balance:post',
    // ADR-S108, the move from the old books: enter; approve and post; the cut-off date
    create: 'opening_balance:create',
    approve: 'opening_balance:approve',
    close: 'opening_balance:close',
  },

  // ---- Accounting (Phase 2) ----
  account: {
    create: 'account:create',
    read: 'account:read',
    update: 'account:update',
    delete: 'account:delete',
  },
  /** Account categories define accounting *behavior* (normal balance, statement
   *  section, which module can auto-discover the account). They are global rows
   *  shared by every tenant and written only by the boot seeder, so there is no
   *  create / update / delete permission. */
  accountCategory: {
    create: 'account_category:create',
    read: 'account_category:read',
    update: 'account_category:update',
    delete: 'account_category:delete',
  },
  journal: {
    create: 'journal:create',
    read: 'journal:read',
    update: 'journal:update',
    delete: 'journal:delete',
  },
  journalEntry: {
    read: 'journal_entry:read',
    create: 'journal_entry:create',
    post: 'journal_entry:post',
    reverse: 'journal_entry:reverse',
    /**
     * Owner decision (control-account policy): stage, or approve as the second user, a manual journal entry flagged
     * as a control-account adjustment, the only manual way into a designated AR / AP control account.
     */
    controlAdjust: 'journal_entry:control_adjust',
  },
  /** ADR-S073: recurring journal templates (generate entries on a schedule). */
  recurringEntry: {
    read: 'recurring_entry:read',
    manage: 'recurring_entry:manage',
  },
  /** ADR-S073: deferred revenue / prepaid expense schedules. */
  deferral: {
    read: 'deferral:read',
    manage: 'deferral:manage',
  },
  accountMapping: {
    read: 'account_mapping:read',
    update: 'account_mapping:update',
  },
  bankAccount: {
    create: 'bank_account:create',
    read: 'bank_account:read',
    update: 'bank_account:update',
    delete: 'bank_account:delete',
  },
  treasury: {
    read: 'treasury:read',
    transfer: 'treasury:transfer',
  },

  // ---- Invoicing / AR (Phase 3) ----
  invoice: {
    read: 'invoice:read',
    create: 'invoice:create',
    update: 'invoice:update',
    post: 'invoice:post',
    cancel: 'invoice:cancel',
    delete: 'invoice:delete',
    send: 'invoice:send',
  },
  priceList: {
    read: 'price_list:read',
    manage: 'price_list:manage',
  },
  creditControl: {
    read: 'credit_control:read',
    manage: 'credit_control:manage',
    override: 'credit_control:override',
  },
  creditNote: {
    read: 'credit_note:read',
    create: 'credit_note:create',
    post: 'credit_note:post',
    reverse: 'credit_note:reverse',
  },
  expense: {
    read: 'expense:read',
    create: 'expense:create',
    update: 'expense:update',
    post: 'expense:post',
    cancel: 'expense:cancel',
    approve: 'expense:approve',
    writeOff: 'expense:write_off',
  },
  payment: {
    read: 'payment:read',
    create: 'payment:create',
    allocate: 'payment:allocate',
    void: 'payment:void',
  },
  report: {
    accounting: 'report:accounting',
    ar: 'report:ar',
  },

  // ---- Inventory (Phase 4) ----
  inventoryLocation: {
    create: 'inventory_location:create',
    read: 'inventory_location:read',
    update: 'inventory_location:update',
    delete: 'inventory_location:delete',
  },
  /// Scheduled alerts and exception reports (Phase 5, ADR-S021). Holding `alerts:read` also puts a user on the default
  /// recipient list; `alerts:manage` sets thresholds, channels and recipients per alert type.
  alerts: {
    read: 'alerts:read',
    manage: 'alerts:manage',
  },
  /// Loss prevention (ADR-S077). `view` reads the dashboard, cases and reports; `investigate` works a case and reads
  /// the event ledger; `configure` changes rules and settings and replays reconciliation; `ingest` posts events
  /// (meant for API clients of a POS or an edge agent); `evidence` views, downloads and exports camera clips and opens
  /// live view (LP1). Configuring agents, cameras and zones is `configure`.
  lossPrevention: {
    view: 'lp:view',
    investigate: 'lp:investigate',
    /// AI-2 (ADR-S102): assign and reassign cases; close a case (reopen stays `configure`). Granted at migration to
    /// every role holding `investigate`. An assignee must hold `investigate` and the case's branch in data scope.
    assign: 'lp:assign',
    close: 'lp:close',
    configure: 'lp:configure',
    ingest: 'lp:ingest',
    evidence: 'lp:evidence',
  },
  /// Who is told when something happens (ADR-S065): per event, the record's responsible people, extra roles/users and
  /// channels. `read` lists the routing; `manage` changes it.
  notificationRouting: {
    read: 'notification_routing:read',
    manage: 'notification_routing:manage',
  },
  /// Read-only reporting datasets as CSV (Phase 5 integrations).
  bi: {
    export: 'bi:export',
  },
  inventory: {
    read: 'inventory:read',
    move: 'inventory:move',
    /// Replenishment rules, alerts and raising requisitions from them (INV-3).
    replenish: 'inventory:replenish',
  },
  // ---- F.8 — Stock document wrappers + masters ----
  inventoryDoc: {
    create: 'inventory_doc:create',
    read: 'inventory_doc:read',
    update: 'inventory_doc:update',
    approve: 'inventory_doc:approve',
    delete: 'inventory_doc:delete',
  },
  // ---- Inventory count sessions (opening/closing physical counts) ----
  inventoryCount: {
    read: 'inventory_count:read',
    count: 'inventory_count:count',
    submit: 'inventory_count:submit',
  },
  // ---- Manufacturing — BOM / recipe master ----
  bom: {
    read: 'bom:read',
    create: 'bom:create',
    update: 'bom:update',
    activate: 'bom:activate',
    delete: 'bom:delete',
  },
  // ---- Manufacturing — product lifecycle management (ADR-S063) ----
  plm: {
    read: 'plm:read',
    manage: 'plm:manage',
    request: 'plm:request',
    change: 'plm:change',
    approve: 'plm:approve',
    apply: 'plm:apply',
    // ADR-S086 §6: grant / revoke a time-boxed exception to the lifecycle policy.
    exception: 'plm:exception',
  },
  // ---- Manufacturing — production orders ----
  productionOrder: {
    read: 'production_order:read',
    create: 'production_order:create',
    start: 'production_order:start',
    complete: 'production_order:complete',
    cancel: 'production_order:cancel',
    approve: 'production_order:approve',
    qc: 'production_order:qc',
  },
  // ---- Manufacturing — demand requests (Phase 2) ----
  productionRequest: {
    read: 'production_request:read',
    create: 'production_request:create',
    submit: 'production_request:submit',
    approve: 'production_request:approve',
    reject: 'production_request:reject',
  },
  // ---- Manufacturing — planning (Phase 2) ----
  productionPlan: {
    read: 'production_plan:read',
    create: 'production_plan:create',
    update: 'production_plan:update',
    confirm: 'production_plan:confirm',
  },
  // ---- Manufacturing — reports/analytics ----
  production: {
    report: 'production:report',
  },
  // ---- Manufacturing Phase 4 — work centres, resources, routing, work orders ----
  workCenter: {
    read: 'work_center:read',
    create: 'work_center:create',
    update: 'work_center:update',
    delete: 'work_center:delete',
  },
  resource: {
    read: 'resource:read',
    create: 'resource:create',
    update: 'resource:update',
    delete: 'resource:delete',
  },
  routing: {
    read: 'routing:read',
    create: 'routing:create',
    delete: 'routing:delete',
  },
  // ---- Crushing, screening & aggregate processing (manufacturing 2.3, ADR-S016) ----
  // Route ↔ permission matrix: docs/spec/manufacturing.md §2.3. Reports use production:report.
  // ---- Multi-stage processing: sell at any stage (ADR-S060) ----
  processing: {
    /// Templates, jobs, routes, stock by stage and lot, genealogy, stage margin and the dashboard.
    read: 'processing:read',
    /// Create and version templates and routes.
    create: 'processing:create',
    /// Draft, start, cost and output a job (moves stock and posts journals).
    post: 'processing:post',
    /// Reverse a started job.
    reverse: 'processing:reverse',
    /// Record a loss above the expected yield, or a write-off.
    approveLoss: 'processing:approve_loss',
  },
  crushing: {
    /// Plants / circuits, grading profiles, runs, stockpiles and surveys (and the crushing form lookups).
    read: 'crushing:read',
    /// Plant & circuit set-up (crushers, screens, conveyors as work centres) and grading profiles.
    setup: 'crushing:setup',
  },
  crushingRun: {
    /// Record / edit / delete draft crushing runs (plant-operator entry).
    record: 'crushing_run:record',
    /// Post a run (feed out of the ROM stockpile, sized products into stockpiles at cost, GL) and reverse it.
    post: 'crushing_run:post',
  },
  crushingSurvey: {
    /// Record and submit stockpile surveys (volume × density = tonnes).
    record: 'crushing_survey:record',
    /// Approve (posts the stock adjustment + GL), reject or reverse a survey — never the person who submitted it.
    approve: 'crushing_survey:approve',
  },
  workOrder: {
    read: 'work_order:read',
    manage: 'work_order:manage',
  },
  // ---- Manufacturing 2.7 — shop-floor execution & data capture (ADR-S015) ----
  shopFloor: {
    /// Approve / reject submitted shift reports (supervisor).
    approve: 'shop_floor:approve',
    /// Feed machine data (poll adapters, push from a gateway / MQTT bridge, CSV import) — device accounts.
    machineData: 'shop_floor:machine_data',
  },
  // ---- Configurable Inventory Posting Rules (M3) ----
  inventoryPostingRule: {
    read: 'inventory_posting_rule:read',
    update: 'inventory_posting_rule:update',
    create: 'inventory_posting_rule:create',
    delete: 'inventory_posting_rule:delete',
  },

  // ---- Beverage Control — digital-weight alcohol measurement (bar) ----
  beverage: {
    read: 'beverage:read',
    setup: 'beverage:setup',
    count: 'beverage:count',
    approve: 'beverage:approve',
  },

  // ---- Rental Management — hire-out of serialized/pooled assets ----
  rental: {
    read: 'rental:read',
    reserve: 'rental:reserve',
    manage: 'rental:manage',
    sign: 'rental:sign',
    checkout: 'rental:checkout',
    return: 'rental:return',
    settle: 'rental:settle',
    inspect: 'rental:inspect',
    waive: 'rental:waive',
    extend: 'rental:extend',
    swap: 'rental:swap',
    refundDeposit: 'rental:refund_deposit',
    service: 'rental:service',
    report: 'rental:report',
    overrideScore: 'rental:override_score',
  },

  // ---- Repair & Maintenance Management (RMMS) — item repair, maintenance,
  // field service, contract maintenance, preventive maintenance ----
  repair: {
    read: 'repair:read',
    create: 'repair:create',
    manage: 'repair:manage',
    diagnose: 'repair:diagnose',
    quote: 'repair:quote',
    approve: 'repair:approve',
    assign: 'repair:assign',
    work: 'repair:work',
    test: 'repair:test',
    deliver: 'repair:deliver',
    close: 'repair:close',
    parts: 'repair:parts',
    warranty: 'repair:warranty',
    contract: 'repair:contract',
    schedule: 'repair:schedule',
    report: 'repair:report',
  },

  // ---- M5: Cash registers / sessions (foundation) ----
  cashRegister: {
    create: 'cash_register:create',
    read: 'cash_register:read',
    update: 'cash_register:update',
    delete: 'cash_register:delete',
  },
  cashSession: {
    open: 'cash_session:open',
    read: 'cash_session:read',
    close: 'cash_session:close',
    reconcile: 'cash_session:reconcile',
    // H3: taking cash OUT of the drawer (petty cash / bank drop) needs its own
    // grant — an opener should not be able to remove cash unsupervised.
    cashOut: 'cash_session:cash_out',
    // C3: approving a shift variance (segregation of duties — not the cashier).
    approveVariance: 'cash_session:approve_variance',
    // Closed shifts are never reopened. A manager (not the cashier) may close an
    // abandoned shift with a blind count, and post linked corrections to a
    // closed shift from a current one.
    forceClose: 'cash_session:force_close',
    correct: 'cash_session:correct',
  },
  // ---- Phase F: Branch permissions (also includes the F.5 vertical module perms)
  branch: {
    create: 'branch:create',
    read: 'branch:read',
    update: 'branch:update',
    delete: 'branch:delete',
    // Allows an admin to see / switch the user's home branch.
    assignUser: 'branch:assign_user',
  },
  // ---- POS Tables Management (ADR-012 / Phase T1) ----
  tables: {
    view: 'tables:view',
    create: 'tables:create',
    edit: 'tables:edit',
    delete: 'tables:delete',
    transfer: 'tables:transfer',
    merge: 'tables:merge',
    split: 'tables:split',
    clean: 'tables:clean',
    reserve: 'tables:reserve',
    // Manage the configurable zone (category) catalog — create/edit/archive/restore.
    zones: 'tables:zones',
  },
  // ---- Phase F.5: Vertical permissions (consumed by the verticals/* modules) ----
  pos: {
    read: 'pos:read',
    checkout: 'pos:checkout',
    refund: 'pos:refund',
    openSession: 'pos:open_session',
    closeSession: 'pos:close_session',
    hold: 'pos:hold',                 // park/recall a sale
    discount: 'pos:discount',         // apply > 0% discount without override
    priceOverride: 'pos:price_override', // set a line price away from the catalogue
    void: 'pos:void',                 // void a line or a sale
    // Audit#2 N-05: hand goods over on a house account. A different decision
    // from taking money, so it is a different right — it used to ride on
    // pos:checkout while credit control itself failed open at limit 0.
    credit: 'pos:credit',
    writeOff: 'pos:write_off',        // write off an uncollectable POS invoice
    override: 'pos:override',         // approve a manager override (PIN)
    reports: 'pos:reports',           // X/Z + sales analytics
    deleteItem: 'pos:delete_item',    // remove an order item from the cart
    kds: 'pos:kds',                   // Kitchen Display: view board + advance tickets
  },
  school: {
    read: 'school:read',
    enroll: 'school:enroll',
    issueTermFees: 'school:issue_term_fees',
    recordPayment: 'school:record_payment',
    manageSchedule: 'school:manage_schedule',
  },
  notifications: {
    read: 'notifications:read',
    write: 'notifications:write',
  },
  procurement: {
    purchaseRequest: {
      create: 'purchase_request:create',
      read: 'purchase_request:read',
      update: 'purchase_request:update',
      delete: 'purchase_request:delete',
      approve: 'purchase_request:approve',
      submit: 'purchase_request:submit',
    },
    /// Procurement budgets and what is committed against them (PROC-3).
    budget: {
      read: 'procurement_budget:read',
      manage: 'procurement_budget:manage',
    },
    /// Who may buy for a branch (PROC-3). `central` is the central buying team, which no branch rule restricts.
    delegation: {
      read: 'procurement_delegation:read',
      manage: 'procurement_delegation:manage',
      central: 'procurement_delegation:central',
    },
    purchaseOrder: {
      create: 'purchase_order:create',
      read: 'purchase_order:read',
      update: 'purchase_order:update',
      delete: 'purchase_order:delete',
      approve: 'purchase_order:approve',
      send: 'purchase_order:send',
      cancel: 'purchase_order:cancel',
      receive: 'purchase_order:receive',
      pay: 'purchase_order:pay',
    },
    goodsReceipt: {
      create: 'goods_receipt:create',
      read: 'goods_receipt:read',
      post: 'goods_receipt:post',
      cancel: 'goods_receipt:cancel',
    },
    threeWayMatch: {
      read: 'three_way_match:read',
      approve: 'three_way_match:approve',
      override: 'three_way_match:override',
    },
  },
  debitNote: {
    create: 'debit_note:create',
    read: 'debit_note:read',
    post: 'debit_note:post',
    cancel: 'debit_note:cancel',
    approve: 'debit_note:approve',
    reverse: 'debit_note:reverse',
  },
  files: {
    read: 'files:read',
    write: 'files:write',
    delete: 'files:delete',
  },
  webhooks: {
    read: 'webhooks:read',
    write: 'webhooks:write',
    delete: 'webhooks:delete',
  },
  approvals: {
    read: 'approvals:read',
    decide: 'approvals:decide',
    manage: 'approvals:manage',
  },
  /// Document number formats (CTRL-2).
  documentNumbering: {
    read: 'document_numbering:read',
    manage: 'document_numbering:manage',
  },
  // ---- Generic Orders (back-office Order CRUD, POS-independent) ----
    orders: {
      read: 'orders:read',
      create: 'orders:create',
      update: 'orders:update',
      cancel: 'orders:cancel',
      invoice: 'orders:invoice',
    },
    // ---- Frontend-facing management permissions (dot-notation) ----
    partners: {
    view: 'partners.view',
    create: 'partners.create',
    edit: 'partners.edit',
    delete: 'partners.delete',
  },
  products: {
    view: 'products.view',
    create: 'products.create',
    edit: 'products.edit',
    delete: 'products.delete',
  },
  menu: {
    view: 'menu.view',
    create: 'menu.create',
    edit: 'menu.edit',
    delete: 'menu.delete',
  },
  menuCategories: {
    view: 'menu_categories.view',
    create: 'menu_categories.create',
    edit: 'menu_categories.edit',
    delete: 'menu_categories.delete',
  },
  backup: {
    read: 'backup:read',
    update: 'backup:update',
    run: 'backup:run',
  },
  fixedAsset: {
    create: 'fixed_asset:create',
    read: 'fixed_asset:read',
    update: 'fixed_asset:update',
    delete: 'fixed_asset:delete',
    dispose: 'fixed_asset:dispose',
    transfer: 'fixed_asset:transfer',
    approveTransfer: 'fixed_asset:approve_transfer',
    /** ADR-S073: record an impairment loss or its reversal (IAS 36). */
    impair: 'fixed_asset:impair',
  },
  assetCategory: {
    create: 'asset_category:create',
    read: 'asset_category:read',
    update: 'asset_category:update',
    delete: 'asset_category:delete',
  },
  assetDepreciation: {
    read: 'asset_depreciation:read',
    run: 'asset_depreciation:run',
    approve: 'asset_depreciation:approve',
  },
  assetReport: {
    read: 'asset_report:read',
  },
  // NB: a top-level `organization` block already exists above (organization:*)
  // for the kernel-level organization entity; we do NOT redeclare it here.
  task: {
    create: 'task:create',
    read: 'task:read',
    update: 'task:update',
    delete: 'task:delete',
    assign: 'task:assign',
    verify: 'task:verify',
    reorder: 'task:reorder',
    manageLabels: 'task:manage_labels',
    manageTemplates: 'task:manage_templates',
    manageAutoRules: 'task:manage_auto_rules',
  },
  // ---- CRM (Phase A) — sales pipeline, activity timeline, analytics ----
  crm: {
    dashboardRead: 'crm:dashboard:read',
    dealRead: 'crm:deal:read',
    dealWrite: 'crm:deal:write',
    activityRead: 'crm:activity:read',
    activityWrite: 'crm:activity:write',
    // CRM sales suite (ADR-S010)
    /// See every salesperson's leads / opportunities (without it: own + unassigned only).
    dealViewAll: 'crm:deal:view_all',
    leadRead: 'crm:lead:read',
    leadWrite: 'crm:lead:write',
    quotationRead: 'crm:quotation:read',
    quotationWrite: 'crm:quotation:write',
    quotationApprove: 'crm:quotation:approve',
    quotationConvert: 'crm:quotation:convert',
    pricingRead: 'crm:pricing:read',
    pricingManage: 'crm:pricing:manage',
    reportRead: 'crm:report:read',
    configure: 'crm:configure',
    /// Customer complaints and service requests (CRM-1).
    caseRead: 'crm:case:read',
    caseWrite: 'crm:case:write',
    /// Marketing (ADR-S109). Read shows campaigns, results and the contact details in audiences; send reaches customers.
    marketingRead: 'crm:marketing:read',
    marketingWrite: 'crm:marketing:write',
    marketingSend: 'crm:marketing:send',
  },
  // ---- Sales / order-to-cash (ADR-S011) ----
  sales: {
    quotationRead: 'sales:quotation:read',
    quotationWrite: 'sales:quotation:write',
    quotationApprove: 'sales:quotation:approve',
    /// Approve or reject a sales order waiting for commercial approval (SO-10; was quotationApprove).
    orderApprove: 'sales:order:approve',
    quotationSend: 'sales:quotation:send',
    quotationConvert: 'sales:quotation:convert',
    /// Site measurements (ADR-S111). Read and write: the jobs assigned to the user, or created by them and still unassigned.
    measurementRead: 'sales:measurement:read',
    measurementWrite: 'sales:measurement:write',
    /// Create jobs for technicians and choose who measures and who quotes; sees every job of the user's branches.
    measurementAssign: 'sales:measurement:assign',
    /// Link the customer and make quotations from submitted measurements.
    measurementQuote: 'sales:measurement:quote',
    /// Choose the customer of a new measurement job from the list; the field app then keeps names and phone numbers on the phone.
    measurementCustomers: 'sales:measurement:customers',
    /// The phones of field operators: block one, and recover or wipe what it still holds.
    fieldDeviceManage: 'sales:field_device:manage',
    orderRead: 'sales:order:read',
    /// See every salesperson's quotations / orders (without it: own, unassigned and led team).
    orderReadAll: 'sales:order:read_all',
    orderWrite: 'sales:order:write',
    orderConfirm: 'sales:order:confirm',
    orderCancel: 'sales:order:cancel',
    orderCloseShort: 'sales:order:close_short',
    orderHoldRelease: 'sales:order:hold_release',
    /// Request a change to a confirmed order.
    orderAmend: 'sales:order:amend',
    /// Approve / apply a change request.
    orderAmendApprove: 'sales:order:amend_approve',
    pricingRead: 'sales:pricing:read',
    pricingManage: 'sales:pricing:manage',
    /// Override the billable quantity decided by the billing basis.
    billingOverride: 'sales:billing:override',
    /// Override fulfilment / recognition policies on an order.
    policyOverride: 'sales:policy:override',
    reportRead: 'sales:report:read',
    /// Credit notes without a return; allocate and refund their credit (SG-7).
    creditNoteWrite: 'sales:credit_note:write',
    /// Write off a receivable (SG-7).
    writeOffPost: 'sales:write_off:post',
    /// Deliveries without the Fleet module (SG-9).
    deliveryRead: 'sales:delivery:read',
    deliveryWrite: 'sales:delivery:write',
    deliveryApprove: 'sales:delivery:approve',
    /// Issue the stock of a delivery and set it in transit.
    deliveryDispatch: 'sales:delivery:dispatch',
    /// Record proof of delivery, a failed attempt or a returned load.
    deliveryConfirm: 'sales:delivery:confirm',
    /// Correct a recorded proof of delivery, with evidence (Phase A A3; not the POD recorder).
    deliveryPodCorrect: 'sales:delivery:pod_correct',
    /// Cancel a delivery that has not left.
    deliveryCancel: 'sales:delivery:cancel',
    /// Customer profile, duplicates, export (SG-5).
    customerRead: 'sales:customer:read',
    /// Edit profile, suspend, import (SG-5).
    customerManage: 'sales:customer:manage',
    /// Merge two customer records (SG-5).
    customerMerge: 'sales:customer:merge',
    /// See product cost and margin in Sales (SG-1).
    costRead: 'sales:cost:read',
    /// Sales data beyond the user's branch scope (SG-1).
    branchOverride: 'sales:branch:override',
    configure: 'sales:configure',
    /// Raise invoices / down-payment invoices from sales orders.
    invoiceCreate: 'sales:invoice:create',
    /// Record customer deposits (advances) and apply them to invoices.
    depositRecord: 'sales:deposit:record',
    depositRefund: 'sales:deposit:refund',
    /// Classify a deposit as an advance or a refundable (monetary) deposit (FX-2 D).
    depositClassify: 'sales:deposit:classify',
    /// Returns (RMA) and customer complaints (ADR-S011 S7).
    returnRead: 'sales:return:read',
    returnWrite: 'sales:return:write',
    /// Approve a return and settle it (credit note, refund, replacement).
    returnApprove: 'sales:return:approve',
    /// Credit goods the customer keeps or lost, without a return: a claim (ADR-S094 AD-20).
    returnWriteOff: 'sales:return:write_off',
    complaintRead: 'sales:complaint:read',
    complaintWrite: 'sales:complaint:write',
    /// Collections worklist, dunning runs, promises to pay (ADR-S011 S8).
    collectionsRead: 'sales:collections:read',
    collectionsManage: 'sales:collections:manage',
    /// Blanket / contract agreements (licence salesAgreements, ADR-S011 S9).
    agreementRead: 'sales:agreement:read',
    agreementManage: 'sales:agreement:manage',
    /// Rebate programmes, accrual runs and settlement credit notes.
    rebateManage: 'sales:rebate:manage',
    commissionRead: 'sales:commission:read',
    /// Commission rules, statements and their approval into payroll.
    commissionManage: 'sales:commission:manage',
    targetManage: 'sales:target:manage',
    /// Issue / revoke customer portal links (licence customerPortal, ADR-S011 S10).
    portalManage: 'sales:portal:manage',
  },
  // ---- Credit management (ADR-S011 §3) ----
  credit: {
    read: 'credit:read',
    /// Limits, policy, customer hard hold.
    manage: 'credit:manage',
    /// Release a document held by a credit check.
    override: 'credit:override',
  },
  document: {
    create: 'document:create',
    read: 'document:read',
    update: 'document:update',
    delete: 'document:delete',
    print: 'document:print',
    archive: 'document:archive',
    manage: 'document:manage',
  },
  documentType: {
    create: 'doc:type:create',
    read: 'doc:type:read',
    update: 'doc:type:update',
    delete: 'doc:type:delete',
    manage: 'doc:type:manage',
  },
  // ---- Workforce Management (HR) — employees, attendance, timesheets,
  //      leave, payroll, payslips, advances, loans, tax tables, reviews ----
  hr: {
    /// Employee directory + HR dashboard. Deliberately does NOT carry pay,
    /// bank or national-ID data — that needs `hr:compensation`.
    read: 'hr:read',
    employee: 'hr:employee',
    /// Read AND write of compensation-grade fields: baseSalary, hourlyRate,
    /// bank*, mobileMoney*, taxNumber, pensionNumber, socialSecurityNumber,
    /// dateOfBirth. Separated from `hr:read` so an HR directory user cannot
    /// see everyone's salary and bank account.
    compensation: 'hr:compensation',
    /// Approve salary revisions (HP-1); the proposer cannot approve a revision they proposed.
    compensationApprove: 'hr:compensation_approve',
    /// Control of the Employee<->User identity spine: link, unlink, provision
    /// an account, change roles/status, terminate, suspend, transfer.
    access: 'hr:access',
    attendance: 'hr:attendance',
    shift: 'hr:shift',
    timesheet: 'hr:timesheet',
    leave: 'hr:leave',
    holiday: 'hr:holiday',
    payroll: 'hr:payroll',
    /// Payroll settings, pay groups and period unlock (HP-0).
    payrollSettings: 'hr:payroll_settings',
    payslip: 'hr:payslip',
    /// Separations, final settlement and gratuity provision (HP-6).
    separation: 'hr:separation',
    /// Review cycles, goals and appraisals (HP-9).
    talent: 'hr:talent',
    advance: 'hr:advance',
    loan: 'hr:loan',
    taxTable: 'hr:tax_table',
    performance: 'hr:performance',
    /// Employee paperwork — contracts, IDs, permits. Separate from `hr:read`
    /// because a directory user has no business reading someone's contract.
    document: 'hr:document',
    training: 'hr:training',
    report: 'hr:report',
    /// Job openings, applicants, interviews and onboarding checklists (HR-1).
    recruitment: 'hr:recruitment',
    /// Employment contract records and renewals (HR-2).
    contract: 'hr:contract',
  },
  // ---- Communication platform — messaging + channels ----
  // NB: read/write/send are CAPABILITIES. Per-conversation ACCESS is enforced
  // separately by ConversationAccessService (participant / visibility / role).
  // readAll grants cross-conversation read (managers/support) but never opens a
  // `private` direct conversation.
  communication: {
    conversationRead: 'communication:conversation:read',
    conversationWrite: 'communication:conversation:write',
    conversationReadAll: 'communication:conversation:read_all',
    messageSend: 'communication:message:send',
    channelRead: 'communication:channel:read',
    channelManage: 'communication:channel:manage',
  },
  // ---- Fleet & logistics (module fleet, ADR-S009, construction-materials Track C Phase 1) ----
  // Every Phase 1 key (1.1–1.9) is declared here at once; each sub-module wires its own routes to them.
  // Route ↔ permission matrix: docs/spec/fleet.md §Permissions.
  fleet: {
    /// Fleet dashboards, cost / utilisation / delivery reports and their exports (1.9).
    report: 'fleet:report',
    /// Vehicle classes, fleet thresholds, telematics provider and allowance rules.
    settings: 'fleet:settings',
  },
  fleetVehicle: {
    read: 'fleet_vehicle:read',
    create: 'fleet_vehicle:create',
    update: 'fleet_vehicle:update',
    delete: 'fleet_vehicle:delete',
    /// Move a vehicle between active / in workshop / breakdown / idle / disposed.
    status: 'fleet_vehicle:status',
    /// Record odometer / hour-meter readings and request meter corrections.
    meter: 'fleet_vehicle:meter',
    /// Approver permission of the default meter-correction approval workflow (rollbacks).
    approveMeter: 'fleet_vehicle:approve_meter',
    /// Registration, insurance, road licence, inspection and operator-permit documents.
    compliance: 'fleet_vehicle:compliance',
  },
  fleetDriver: {
    read: 'fleet_driver:read',
    create: 'fleet_driver:create',
    update: 'fleet_driver:update',
    delete: 'fleet_driver:delete',
    /// Vehicle ↔ driver assignments.
    assign: 'fleet_driver:assign',
    /// Vehicle check-out / check-in (odometer, fuel level, condition, photos).
    checkout: 'fleet_driver:checkout',
    /// Record driver allowances and trip expenses.
    allowance: 'fleet_driver:allowance',
    approveAllowance: 'fleet_driver:approve_allowance',
  },
  fleetDispatch: {
    /// Delivery orders, customer sites and the dispatch board.
    read: 'fleet_dispatch:read',
    create: 'fleet_dispatch:create',
    update: 'fleet_dispatch:update',
    /// Split orders into loads and assign truck / driver / trailer / transporter.
    plan: 'fleet_dispatch:plan',
    cancel: 'fleet_dispatch:cancel',
    /// Approve delivered-vs-ordered discrepancies (separation of duties with the recorder).
    approveDiscrepancy: 'fleet_dispatch:approve_discrepancy',
  },
  fleetTrip: {
    read: 'fleet_trip:read',
    create: 'fleet_trip:create',
    update: 'fleet_trip:update',
    /// Loading → dispatched → in transit (driver / dispatcher actions).
    dispatch: 'fleet_trip:dispatch',
    /// Proof of delivery (received quantity, receiver, signature, GPS).
    deliver: 'fleet_trip:deliver',
    close: 'fleet_trip:close',
    cancel: 'fleet_trip:cancel',
  },
  fleetFuel: {
    read: 'fleet_fuel:read',
    create: 'fleet_fuel:create',
    update: 'fleet_fuel:update',
    /// Post / reverse fuel cost to the GL.
    post: 'fleet_fuel:post',
    /// Site fuel tanks / bowsers: dips, issues, reconciliation.
    tank: 'fleet_fuel:tank',
  },
  fleetMaintenance: {
    read: 'fleet_maintenance:read',
    create: 'fleet_maintenance:create',
    update: 'fleet_maintenance:update',
    /// Service schedules and class templates.
    schedule: 'fleet_maintenance:schedule',
    /// Complete work orders: issue parts, book labour, post costs.
    complete: 'fleet_maintenance:complete',
    /// Pre-trip inspections (DVIR) and defects.
    inspect: 'fleet_maintenance:inspect',
    /// Tyres: fitment, rotation, removal, tread readings.
    tyre: 'fleet_maintenance:tyre',
  },
  fleetIncident: {
    /// Incidents / accidents, damage, insurance claims and traffic fines.
    read: 'fleet_incident:read',
    create: 'fleet_incident:create',
    update: 'fleet_incident:update',
    /// Charge a fine to a driver (payroll deduction) or to the company.
    charge: 'fleet_incident:charge',
  },
  fleetFreight: {
    /// Transporter freight bills (fleet 1.9): list and detail.
    read: 'fleet_freight:read',
    /// Generate bills from closed transporter trips, match the supplier invoice (AP bill + accrual), cancel,
    /// capitalise inbound freight as landed cost.
    bill: 'fleet_freight:bill',
    /// Accept a supplier invoice outside the match tolerance.
    approveVariance: 'fleet_freight:approve_variance',
  },
  weighbridge: {
    read: 'weighbridge:read',
    /// Operator: register trucks, capture first / second weights, print tickets.
    weigh: 'weighbridge:weigh',
    /// Key in a weight instead of reading the indicator (always flagged on the ticket).
    manualEntry: 'weighbridge:manual_entry',
    /// Approve an out-of-tolerance ticket (never the operator's own).
    approveException: 'weighbridge:approve_exception',
    /// Void a printed ticket (re-issue with audit).
    void: 'weighbridge:void',
    /// Stations, indicator devices, tolerances, tare validity.
    configure: 'weighbridge:configure',
  },
  // ---- Quality management (module quality, ADR-S013, construction-materials Track C Phase 2.6) ----
  // Core-available (no module flag). Route ↔ permission matrix: docs/spec/quality.md §Permissions.
  quality: {
    /// Specifications, plans, lots, results, NCR / CAPA, traceability, reports, CoA print.
    read: 'quality:read',
    /// Specifications (versions, parameters, sieve envelopes) and inspection plans (sampling, hold policy).
    configure: 'quality:configure',
    /// Open lots, record test results, import laboratory results.
    inspect: 'quality:inspect',
    /// Put a lot on hold or move it into QC quarantine.
    hold: 'quality:hold',
    /// Release a lot (back to stock / next stage); a failed lot needs a concession reason.
    release: 'quality:release',
    /// Reject (scrap / return to supplier), downgrade to a second-grade product, cancel a lot.
    dispose: 'quality:dispose',
    /// Nonconformance reports.
    ncr: 'quality:ncr',
    /// Corrective / preventive actions.
    capa: 'quality:capa',
  },
  // ---- Quality control (module qualitycontrol, ADR-S087): Odoo-style control points, operator checks, alerts, SPC ----
  // Core-available (no module flag). Route <-> permission matrix: docs/spec/quality-control.md §Routes.
  qualityControl: {
    /// Control points, checks, alerts, attachments and statistics.
    read: 'quality_control:read',
    /// Control points (versioned), teams, worksheet templates, failure classes, alert stages / tags / root causes.
    configure: 'quality_control:configure',
    /// Execute pending checks, record samples, attach check photos.
    check: 'quality_control:check',
    /// Create, move and edit quality alerts; attach alert evidence.
    alert: 'quality_control:alert',
    /// Waive or reset a check, open a correction check, retry a quarantine move (audited).
    manage: 'quality_control:manage',
  },
  // ---- Quarry & extraction (module quarry, ADR-S012, construction-materials Track C Phase 2.2) ----
  // Route ↔ permission matrix: docs/spec/quarry.md §Routes. Every quarry role needs quarry_site:read (form lookups).
  quarry: {
    /// Extraction vs target, cost per tonne, losses and royalties reports.
    report: 'quarry:report',
    /// Cost-allocation rule, fallback rates, equipment rates, royalty / levy rates.
    settings: 'quarry:settings',
  },
  quarrySite: {
    /// Sites, zones / benches / faces, materials, stockpiles (and the quarry form lookups).
    read: 'quarry_site:read',
    create: 'quarry_site:create',
    update: 'quarry_site:update',
    delete: 'quarry_site:delete',
  },
  quarryExtraction: {
    /// Daily extraction logs, losses, haulage, plans and the ROM stockpile view.
    read: 'quarry_extraction:read',
    create: 'quarry_extraction:create',
    update: 'quarry_extraction:update',
    /// Post / reverse an extraction log: raw stone into ROM stock with its cost, GL capitalisation.
    post: 'quarry_extraction:post',
    /// Extraction plans and production targets.
    plan: 'quarry_extraction:plan',
    /// Record haulage from the face to the ROM stockpile / crusher.
    haul: 'quarry_extraction:haul',
  },
  quarryBlasting: {
    /// Drilling & blasting records, magazines, explosive registry and issues.
    read: 'quarry_blasting:read',
    create: 'quarry_blasting:create',
    /// Edit, fire, close or cancel a blast.
    update: 'quarry_blasting:update',
    /// Request explosives for a blast (goes to approval).
    requestExplosive: 'quarry_blasting:request_explosive',
    /// Approver permission of the default explosive-issue approval workflow (never the requester).
    approveExplosive: 'quarry_blasting:approve_explosive',
    /// Explosive issue authorisation: issue an approved request from the magazine and reconcile the unused return.
    issueExplosive: 'quarry_blasting:issue_explosive',
    /// Magazines (licence, keeper) and the controlled-explosive product registry.
    magazine: 'quarry_blasting:magazine',
  },
  // ---- Customer portal (PORTAL-1, ADR-S050) ----
  portal: {
    /// The only permission of a portal login: its own orders, deliveries, invoices and statement.
    customer: 'portal:customer',
    /// Staff: open, disable and reset customer portal accounts.
    manage: 'portal:manage',
  },
  // ---- Management dashboards (Track C Phase 5, ADR-S020) ----
  // Route ↔ permission matrix: docs/spec/analytics-kpis.md §Routes. A viewer holds analytics:view plus one per dashboard.
  analytics: {
    /// Open the analytics screens and their filter lists; shows nothing without a dashboard permission below.
    view: 'analytics:view',
    quarry: 'analytics:quarry',
    aggregates: 'analytics:aggregates',
    blocks: 'analytics:blocks',
    inventory: 'analytics:inventory',
    procurement: 'analytics:procurement',
    sales: 'analytics:sales',
    fleet: 'analytics:fleet',
    maintenance: 'analytics:maintenance',
    finance: 'analytics:finance',
    branch: 'analytics:branch',
  },
  // ---- Label printing (INT-3) ----
  label: {
    /// Print product, stockpile and weighbridge ticket labels (PDF or ZPL).
    print: 'label:print',
  },
  // ---- Analytic dimensions (roadmap 2.4, ADR-S025) ----
  analyticDimension: {
    /// Analytic dimensions, their values and account rules (read only).
    read: 'analytic_dimension:read',
    /// Create and change dimensions, values, account rules and the dimensions of document lines.
    manage: 'analytic_dimension:manage',
  },
  // ---- Warehouse management (roadmap 2.1, ADR-S026) ----
  warehouse: {
    /// Bins, bin stock, putaway rules, tasks, pick orders, waves and ABC classes (read only).
    read: 'warehouse:read',
    /// Warehouse settings, bins, putaway rules and ABC classification.
    manage: 'warehouse:manage',
    /// Floor work: putaway and move tasks, pick orders, waves, packing, shipping and cycle-count scheduling.
    operate: 'warehouse:operate',
  },
  // ---- Intercompany & multi-company (roadmap 2.7, ADR-S028) ----
  intercompany: {
    /// Company group, intercompany partners, settings, mirrored documents, reconciliation and consolidation (read only).
    read: 'intercompany:read',
    /// Manage the company group, intercompany partners and mirroring settings; retry mirrored documents.
    manage: 'intercompany:manage',
    /// Post intercompany journals (one entry in each company).
    post: 'intercompany:post',
    /// Switch to another company of the group where the same e-mail has an account.
    switch: 'intercompany:switch',
  },
  // ---- Customization platform (roadmap 2.5, ADR-S029) ----
  customization: {
    /// Custom field and custom object definitions (read only).
    read: 'customization:read',
    /// Create and change custom fields and custom objects.
    manage: 'customization:manage',
  },
  customRecord: {
    /// Read custom-field values and custom-object records.
    read: 'custom_record:read',
    /// Write custom-field values and custom-object records.
    write: 'custom_record:write',
  },
  printTemplate: {
    /// Print templates: list, preview and render documents.
    read: 'print_template:read',
    /// Create, edit, restore and delete print templates.
    manage: 'print_template:manage',
  },
  automation: {
    /// Automation rules and their runs (read only).
    read: 'automation:read',
    /// Create, change, test and delete automation rules.
    manage: 'automation:manage',
  },
  apiClient: {
    /// API clients (OAuth client credentials), read only.
    read: 'api_client:read',
    /// Create, change, rotate and revoke API clients.
    manage: 'api_client:manage',
  },
  // ---- Advanced costing remainder (roadmap 3.1, ADR-S030) ----
  advancedCosting: {
    /// Material-ledger runs, variance analysis, activity-based costing activities and runs (read only).
    read: 'advanced_costing:read',
    /// Create material-ledger runs, activities and ABC runs.
    manage: 'advanced_costing:manage',
    /// Post and reverse material-ledger runs (journal entries).
    post: 'advanced_costing:post',
  },
  // ---- Cost Management CM-1 … CM-3 (ADR-S031 … ADR-S033) ----
  inventoryValuation: {
    /// Cost lineage trace, adjunct balances, revaluation and NRV documents (read only).
    read: 'inventory_valuation:read',
    /// Create and delete draft inventory revaluations and NRV reviews.
    manage: 'inventory_valuation:manage',
    /// Post and reverse revaluations / NRV reviews; release price differences (journal entries).
    post: 'inventory_valuation:post',
  },
  accountingPolicy: {
    /// Accounting policy elections and cost eligibility (read only).
    read: 'accounting_policy:read',
    /// Propose policy elections and cost eligibility classifications.
    manage: 'accounting_policy:manage',
    /// Approve a proposed policy election (maker-checker; never your own proposal).
    approve: 'accounting_policy:approve',
  },
  costingSettings: {
    /// Costing & valuation settings page (read only).
    read: 'costing_settings:read',
    /// Change costing & valuation settings.
    manage: 'costing_settings:manage',
  },
  costAllocation: {
    /// Allocation cycles, runs, documents and statistical keys (read only).
    read: 'cost_allocation:read',
    /// Create and change allocation cycles, segments and statistical keys; preview runs.
    manage: 'cost_allocation:manage',
    /// Post and reverse allocation runs (financial runs create journal entries).
    post: 'cost_allocation:post',
  },
  // ---- Cost Management CM-8a … CM-11 (ADR-S038 … ADR-S042) ----
  project: {
    /// Projects, sites, WBS, budgets, forecasts, cost capture and the budget-vs-actual report (read only).
    read: 'project:read',
    /// Create and change projects, sites, WBS elements, budgets and cost-to-complete forecasts.
    manage: 'project:manage',
    /// Capture cost to a project (stock issues, timesheets, equipment, reclasses) and reverse it (journal entries).
    post: 'project:post',
    /// Charge plant at a manual rate instead of the plant rate table (ADR-S075).
    rateOverride: 'project:rate_override',
  },
  contract: {
    /// Contract variations, progress claims, retentions, advances, subcontracts, revenue and onerous assessments.
    read: 'contract:read',
    /// Draft variations, claims, subcontracts, IFRS 15 criteria assessments and onerous-contract assessments.
    manage: 'contract:manage',
    /// Certify claims, release retentions, run revenue recognition, post onerous provisions (journal entries).
    post: 'contract:post',
    /// Approve variations and onerous-contract assessments (never your own).
    approve: 'contract:approve',
  },
  // ---- Construction controls (ADR-S074) ----
  bond: {
    /// Bonds and guarantees register, lifecycle history and the exposure report (read only).
    read: 'bond:read',
    /// Record and edit draft bonds and guarantees (issued and received).
    manage: 'bond:manage',
    /// Activate, extend, reduce, release and call bonds (margin, commission and call journal entries).
    post: 'bond:post',
  },
  compliance: {
    /// Subcontractor compliance documents, lien waivers, gating settings and the gate log (read only).
    read: 'compliance:read',
    /// Record, verify and reject compliance documents and lien waivers; change the gating settings.
    manage: 'compliance:manage',
    /// Pass a blocking compliance gate once (valuation or payment) with a recorded reason (audited).
    override: 'compliance:override',
  },
  profitability: {
    /// Profitability facts by layer (actual / standard / estimate) and the GL reconciliation.
    read: 'profitability:read',
    /// Rebuild profitability facts for a period.
    manage: 'profitability:manage',
  },
  costingClose: {
    /// Cost close cockpit: gates, reconciliation dashboard, cost adjustment runs (read only).
    read: 'costing_close:read',
    /// Run the cost close, cost adjustment runs and lock a costing period.
    manage: 'costing_close:manage',
    /// Reopen a locked costing period (audited).
    reopen: 'costing_close:reopen',
  },
  costSimulation: {
    /// Cost scenarios and simulation results (read only).
    read: 'cost_simulation:read',
    /// Create cost scenarios and run simulations (never posts).
    manage: 'cost_simulation:manage',
  },
  reportLibrary: {
    /// Financial report library and engine (FR-0): catalogue, run, drill, export, own saved views.
    read: 'report_library:read',
    /// Statement layouts, views shared with everyone, and other users' report runs.
    manage: 'report_library:manage',
    /// Scheduled report delivery (e-mail and in-app).
    schedule: 'report_library:schedule',
  },
  // ---- Document management (DMS, ADR-S044; Spring-native) ----
  dms: {
    /// Browse workspaces, preview / download documents, see record attachments.
    documentRead: 'dms:document:read',
    /// Upload, version, rename, tag, move, link and lock documents.
    documentWrite: 'dms:document:write',
    /// Delete (soft) and restore documents.
    documentDelete: 'dms:document:delete',
    /// Approve / reject documents waiting for approval.
    documentApprove: 'dms:document:approve',
    /// Create and revoke external share links.
    documentShare: 'dms:document:share',
    /// Workspaces, folders and workspace access rules.
    workspaceManage: 'dms:workspace:manage',
    /// Tags and tag categories.
    tagManage: 'dms:tag:manage',
    /// Ask a colleague for a document (document requests).
    requestCreate: 'dms:request:create',
  },
  // ---- Helpdesk and correspondence (ADR-S045; Spring-native) ----
  helpdesk: {
    ticketRead: 'helpdesk:ticket:read',
    ticketWrite: 'helpdesk:ticket:write',
    ticketAssign: 'helpdesk:ticket:assign',
    ticketClose: 'helpdesk:ticket:close',
    /// Register dispatch of outgoing letters (method, tracking number).
    letterDispatch: 'helpdesk:letter:dispatch',
    /// Teams, stages, ticket types and letter templates.
    teamManage: 'helpdesk:team:manage',
    reportRead: 'helpdesk:report:read',
  },
  // ---- Project management (ADR-S062; Spring-native, extends `project`) ----
  projectTask: {
    /// See project tasks, boards, milestones and updates of the projects you can access.
    read: 'project_task:read',
    /// Create and change tasks, move them between stages, comment, follow and tick checklists.
    write: 'project_task:write',
    /// Delete tasks and change tasks of every project, members-only projects included.
    manage: 'project_task:manage',
  },
  projectTimesheet: {
    /// Log your own time on tasks (timer or manual entries).
    log: 'project_timesheet:log',
    /// See and correct everyone's time on projects.
    manage: 'project_timesheet:manage',
  },
  projectReport: {
    /// Project dashboards, task analysis, timesheet analysis and workload.
    read: 'project_report:read',
  },
  // ---- Gate pass (gate-out document beside every delivery, ADR-S085) ----
  gatePass: {
    /// See gate passes, the register and their PDFs.
    read: 'gate_pass:read',
    /// Issue a gate pass for a delivery, cash sale, invoice, transfer, pick order, rental, repair or supplier return.
    issue: 'gate_pass:issue',
    /// Void an unused gate pass (with a reason).
    void: 'gate_pass:void',
    /// Gate / security: verify a pass and record the gate-out or a refusal.
    check: 'gate_pass:check',
  },
  // ---- Performance and goals (targets, scorecards, evaluations, ADR-S104) ----
  performance: {
    /// Your own scorecards and your teams' scorecards; type your own figures, comment, update your own actions.
    self: 'performance:self',
    /// Open every scorecard of the company, read only.
    read: 'performance:read',
    /// Prepare and evaluate for your people, the teams you lead and the departments you manage.
    manage: 'performance:manage',
    /// The same for everyone.
    manageAll: 'performance:manage_all',
    /// Approve or reject whatever waits, beside the approver the rules name; reopen a closed scorecard, cancel an active one.
    approve: 'performance:approve',
    /// An approver may decide on what they prepared themselves or answer for; without it somebody else has to.
    approveOwn: 'performance:approve_own',
    /// KPI library, rating bands, reasons and settings.
    configure: 'performance:configure',
  },
  // ---- Decision Center (business intelligence, simulation, predictive planning, ADR-S107) ----
  decision: {
    /// Open the Decision Center: overview, data quality, forecasts and insights without financial detail.
    view: 'decision:view',
    /// Financial figures: profit and loss, cash, baselines, financial scenarios and cost classes.
    finance: 'decision:finance',
    /// Customer intelligence: payment behaviour, risk scores, churn and segments.
    customers: 'decision:customers',
    /// Create, edit and run scenarios and baselines.
    simulate: 'decision:simulate',
    /// Finalize scenarios, approve decisions, adopt a scenario as a draft budget, prepare draft requisitions.
    approve: 'decision:approve',
    /// Ask the business advisor.
    advisor: 'decision:advisor',
    /// Settings, cost classes, health weights, thresholds and activation of an external AI provider.
    configure: 'decision:configure',
  },
} as const;

type PermissionLeaf<T> = T extends string ? T : T extends object ? PermissionLeaf<T[keyof T]> : never;
export type Permission = PermissionLeaf<typeof PERMISSIONS>;

/** Flattened list of every permission string (used for seeding the admin role). */
function flattenPermissions(input: unknown): string[] {
  if (typeof input === 'string') return [input];
  if (input && typeof input === 'object') {
    return Object.values(input as Record<string, unknown>).flatMap(flattenPermissions);
  }
  return [];
}
export const ALL_PERMISSIONS: string[] = flattenPermissions(PERMISSIONS);

/**
 * Operational manager role for cash management. Kept in one place so the seed
 * and the migration that provisions existing organizations stay identical.
 * Deliberately excludes system administration (users, roles, settings, COA).
 */
export const MANAGER_PERMISSIONS: readonly string[] = [
  'pos:read', 'pos:checkout', 'pos:hold', 'pos:discount', 'pos:void', 'pos:refund', 'pos:override',
  'pos:reports', 'pos:open_session', 'pos:close_session', 'pos:credit', 'pos:kds',
  'cash_session:open', 'cash_session:read', 'cash_session:close', 'cash_session:reconcile',
  'cash_session:cash_out', 'cash_session:approve_variance', 'cash_session:force_close', 'cash_session:correct',
  'cash_register:read',
  'treasury:read', 'treasury:transfer', 'account:read', 'bank_account:read',
  'payment:read', 'payment:create', 'payment:allocate', 'payment:void',
  'expense:read', 'expense:create', 'expense:update', 'expense:post', 'expense:cancel', 'expense:approve',
  'partner:read', 'partners.view', 'products.view', 'product:read', 'menu.view', 'user:read',
  'tables:view', 'tables:transfer', 'tables:merge', 'tables:split', 'tables:edit',
  'branch:read',
  'quality_control:read', 'quality_control:check', 'quality_control:alert',
];
