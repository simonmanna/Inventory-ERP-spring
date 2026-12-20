# ADR-S061 — Configurable approval rules and the approval hub

- Status: accepted (owner-approved 2026-11-27; owner asked for an approval hub and a rules builder like `references/approvals/*`, 2026-11-08).
- Builds on: the Nest approval engine (`approvals.service.ts`, ported in P1) and CTRL-1 (branch / department
  conditions, department-manager steps, limits, separation of duties).
- Extension: no NestJS counterpart. Additive migration V421, additive JSON fields, five new routes. Every existing
  workflow behaves exactly as before: new columns default to "no condition", precedence 0, priority `medium`.

## Context

Approval routing was configurable only by document type, a workflow-wide `minAmount`, per-step amount bands, branch and
department. Deciders were "holders of these permissions" or "the department manager". Users could not:

1. route on any other document attribute (category, vendor, cost centre, budget code, …) or combine tests with AND / OR;
2. assign a stage to a named person or a role;
3. see, in one place, what is waiting on them and where each request sits in its route.

## Decision

### Rules (`ApprovalWorkflow`)

- `conditions` (jsonb): a condition tree `{"logic": "and"|"or", "rules": [leaf | group]}` with leaves
  `{"field", "operator", "value"}`. Fields are dot paths into the request snapshot; the engine also resolves `amount`,
  `branchId`, `departmentId` (the requester's when the snapshot has none, as in CTRL-1) and `requesterId`.
  Operators: `eq neq gt gte lt lte between in not_in contains not_contains starts_with is_empty is_not_empty`.
  Numbers compare as decimals when both sides parse as numbers; everything else compares as case-insensitive text.
  A missing field fails every positive test. Depth ≤ 4, ≤ 40 leaves; malformed trees are a 400 listing every problem.
- `precedence` (int, default 0): rules of one document type are tried highest precedence first, then by specificity
  (branch, department, *has conditions*), then `minAmount` — the CTRL-1 order with two keys in front.
- `priority` (`low|medium|high|critical`, default `medium`): stamped on each request the rule routes.
- `description` (text).

### Stages (`ApprovalStep`)

- `conditions` (jsonb): the stage applies only when its tree holds (in addition to the amount band, branch and
  department). A failing stage is skipped both when requesting and when advancing.
- `approverScope` gains `user` (`approverUserIds`) and `role` (`approverRoleIds`, any active holder).
- Every named scope (`department_manager`, `user`, `role`) removes the requester and **falls back to the permissions
  chosen on the stage when nobody else resolves**. When none were chosen, nobody can approve: see the amendment of
  2026-12-19 below.
- A `user` stage cannot require more approvals than it has assigned users (400).
- New refusal: `You are not assigned to decide on this step` (named user / role stages).

### Requests (`ApprovalRequest`)

- `priority`: the snapshot's own `priority` when it is one of the four values, else the rule's.

### Routes

| Route | Access | Purpose |
|---|---|---|
| `GET /approvals/inbox?scope=mine\|requested\|all&status&priority&entityType&q` | signed in; `all` needs `approvals:read` | Hub cards: reference, title, amount, priority, requester, current stage, `canDecide` |
| `GET /approvals/summary` | signed in | Badge counts |
| `GET /approvals/{id}/timeline` | who may read the request, see the amendment of 2026-12-20 | Every stage with state, named assignees, decisions; labelled snapshot details |
| `GET /approval-workflows/meta?entityType` | `approvals:read` | Builder catalogue: fields (engine keys + keys seen on the type's last 50 snapshots), operators, scopes, priorities, users, roles |
| `POST /approval-workflows/simulate` | `approvals:read` | Dry run of the saved rules for a sample snapshot; writes nothing |

`canDecide` mirrors `decide` short of transaction limits and SoD pairs, which are still enforced when deciding.
Notifications go to exactly the people the engine lets decide and link to `/approvals?request=<id>`.

### Web

- `/approvals` becomes the **Approval Hub**: inbox (awaiting me / my requests / all, search, priority), detail with a
  stage stepper (initiated → stages, assignee avatars, state), document details grid, activity, approve / reject
  (rejection needs a comment in the UI only — the API is unchanged).
- `/approval-workflows` becomes **Workflow Configuration**: module navigator, rule cards with a plain-language
  "If …" sentence, and the **Approval Rules Builder** (condition rows with field / operator / value and AND/OR, nested
  groups, horizontal stage flow with assignees, per-stage conditions, scope & options, Test dialog using `simulate`).

## Consequences

- Wire contract: existing routes keep paths, verbs, permissions and messages; their JSON gains fields
  (`priority` on requests; `description`, `conditions`, `precedence`, `priority` on workflows; `conditions`,
  `approverUserIds`, `approverRoleIds` on steps). The parity harness must ignore these keys for approval scenarios.
- Snapshot keys become part of a document type's configuration surface. Renaming a snapshot key in a module breaks rules
  that test it; the builder shows fields from recent snapshots so admins see what exists.
- The inbox evaluates eligibility per request (≤ 300 newest per call). Enough for interactive use; a materialized
  assignee table would be the next step if inboxes grow.

## Amendment 2026-12-19: approval rules fail closed (owner decision)

An approval rule that is incomplete, broken or removed lets nobody approve. The owner decided that an invalid or
incomplete configuration must stop a request, not release it.

| Situation | Who can approve |
|---|---|
| Stage by permission, no permission chosen | Holders of `approvals:decide` |
| Department head, named users or role: nobody can decide, fallback permissions chosen on the stage | Holders of those permissions |
| The same without a fallback | Nobody: `no_department_head`, `no_assigned_user`, `no_role_holder` |
| The rule was deleted, or the stage the request waits at was removed | Nobody: `rule_deleted`, `stage_missing` |
| The rule matches but has no stage, or all its amount bands end below the document | Nobody: `stage_missing`. A request is opened; the document is not auto-approved |
| The conditions of the rule or stage cannot be read | Nobody: `rule_unreadable` |
| Any of these on a `config_change` request | Holders of `approvals:manage`, because the broken rule would also block its own repair |

1. **The requester never decides their own request**, whatever the stage looks like.
2. **Nobody is "nobody else".** A department head, user or role holder counts only with an active login and only when
   they are not the requester.
3. **A blocked request waits, it is not lost.** Approvers are looked up on every call, so the request continues as soon
   as the rule, the department head or the role is repaired. A request whose rule had no stage for it takes the first
   stage that covers it after the repair.
4. **A rule administrator can send it back.** Another holder of `approvals:manage` may reject a blocked request, never
   approve it. Blocked requests appear in their inbox and they are notified ("Approval blocked").
5. **Left out on purpose stays left out.** No matching rule still means that no approval is needed, and a stage skipped
   by its lower amount, branch, department or conditions is still skipped.

Wire (additive): inbox cards and the timeline carry `blocked` (the code above or `null`) and `canSendBack`; a stage
assignee can have `kind: "nobody"` with a `reason`; `simulate` answers `blocked`. `decide` answers 400 "Nobody can
approve this request: …". Web: the hub shows why a request is blocked and offers "Send back"; the rule builder shows the
fallback for every named scope and warns when there is none; the Test dialog says when a document would be blocked.

Tests: `ApprovalFailClosedIT`, `ApprovalConditionsTest`.

## Amendment 2026-12-20: who files and who reads a request (owner decision)

1. **Only a document files a request**, through `ApprovalsService.requestApproval`, with the figures it really has.
   Nest's `POST /approvals/request` is not offered. The web, the Android app and the edge agent never called it.
2. **A request is read by the people it concerns**: its requester, whoever decided on it, whoever may decide on one of
   its stages, and holders of `approvals:read`, `approvals:decide` or `approvals:manage`. A stage the rule leaves out for
   the document gives no access. This covers `GET /approvals`, `/approvals/{id}` and `/approvals/{id}/timeline`.
3. **Anybody else gets the answer for a request that does not exist**: 404 on the timeline, an empty body on
   `/approvals/{id}`, as Nest answers for an unknown id. `GET /approvals` lists the newest 100 the caller may read, found
   among the newest 300 of the company when the caller holds none of the three permissions.

Tests: `ApprovalFailClosedIT` (`noRouteFilesARequest`, `readers`).

## Amendment 2026-12-20: line managers, strict document types, delegation (ADR-S104)

Approved with ADR-S104 and `docs/spec/performance.md` section 10. Existing rules and document types behave as before.

1. **Stage scope `line_manager`.** The stage waits for the line manager of whoever submitted (`HrEmployee.supervisorId`,
   answered by `ApprovalOrgDirectory.lineManagerOf`). When they cannot decide, the fallback permissions of the stage
   count, as for every named scope; without those the request is blocked (`no_line_manager`).
2. **Strict document types.** A module names its types with a `StrictApprovals` bean. For these types only:
   - no matching rule, a stage nobody can decide on, or a stage that needs more approvals than there are people who may
     decide: the document cannot be submitted (400). Nothing is approved by itself;
   - the people in the snapshot key `makerIds` never decide, and nobody decides for them;
   - a department manager who may not decide is replaced by the line manager of whoever submitted;
   - a rejection needs a comment, also through the API: "Give the reason for the rejection";
   - the bean may name two permissions (owner's decision of 2026-12-20). Holders of `decidesAll` decide beside the people
     a rule names, and instead of them when it names nobody who can; the bean can exclude people it limits in other ways
     (`everywhere`). Holders of `decidesOwn` are no longer kept away from their own documents; the audit log then carries
     `ownDocument`, also when a delegate decided for them. Without an active and complete rule a document still cannot be
     submitted.
3. **Delegation** (`ApprovalDelegation`, V865), offered for strict types only. For at most 90 days a delegate may decide
   what the person they stand in for may decide. Both can decide and count as one. The decision records both
   (`ApprovalDecision.onBehalfOfId`), and the hub, the timeline and the approvals report show "B for A". A right that
   somebody has only as a delegate is not passed on.

| Route | Access | Purpose |
|---|---|---|
| `GET /approvals/delegations?all` | signed in; `all` needs `approvals:manage` | The delegations you gave or received, or those of the company |
| `GET /approvals/delegations/options?search` | signed in | Document types and names for the form |
| `POST /approvals/delegations` | signed in, for yourself; for somebody else with `approvals:manage` | A new delegation, logged |
| `POST /approvals/delegations/{id}/end` | the person who gave it, or `approvals:manage` | Ends it now, logged |

Two checks follow the rights engine more closely: a role holder counts as `PermissionService` counts them, and the
requester is compared before the stage is looked at. Tests: `StrictApprovalsIT`, `ApprovalFailClosedIT`.
