# ADR-S109 — CRM & Marketing: campaigns, audiences, messages and follow-ups

- Status: **accepted** (owner, 2026-12-24: the section is called "CRM & Marketing" and gets campaigns with their results,
  audiences with bulk messages, and automatic follow-ups, by e-mail, WhatsApp and SMS). Discount codes were offered and
  not chosen
- Extension: no NestJS counterpart, a separate change after parity. New routes, new tables and additive fields only;
  a client that knows nothing of them gets today's behaviour
- Builds on: [ADR-S010](ADR-S010-crm-sales-suite.md) (leads, opportunities, sources), [ADR-S084](ADR-S084-public-crm-endpoints.md)
  (website forms), [ADR-S105](ADR-S105-company-time-zone.md) (the company's day)
- Migration: **V879_0_1** ([registry](migration-registry.md))
- Contract: [`docs/spec/crm.md`](../spec/crm.md), section "Marketing"; set-up: [`docs/OPERATIONS.md`](../OPERATIONS.md)

## Context

The CRM knew where a lead came from ("Facebook", "Website"), but not which activity had brought it, what that activity
had cost, or whether it had paid off. Writing to many customers meant exporting a list and using another program, which
knew nothing of who had bought what and could not remember who did not want to be written to.

Two things make bulk messages different from everything else the system sends:

1. A mistake cannot be taken back. A message sent twice, or sent to somebody who had said no, has left.
2. The other side is a provider that can be slow, refuse, or break off in the middle of an answer.

The design below is about these two points. The screens are ordinary.

## Decision

### 1. A campaign is a name that leads, costs and messages point to

`Deal.campaignId` names the campaign of a lead or an opportunity. It is set by hand, by a website form (the form's own
campaign, or the one in its link: `?c=CODE`), and it stays when a lead becomes an opportunity. Results are calculated
when they are read; nothing is stored twice.

Costs are lines on the campaign (`CrmCampaignCost`) and **post nothing**: they compare one campaign with another. The
books get the money through the expense or the supplier invoice, as before. A line can point to its expense.

| Figure | Definition |
|---|---|
| Leads | Leads and opportunities that name the campaign, whoever owns them, without deleted ones |
| Won sales | Amount of those that are won, in the company's currency at the rate the CRM reports use |
| Cost per lead, cost per won | Cost ÷ number, two decimals, half up; empty when either is zero |
| Sales per 1 spent | Won sales ÷ cost, two decimals, half up |

Worked example, which `CrmMarketingIT.campaignResults` checks: costs of 90.00 and 30.50, two leads entered by hand and
one through the website link, one of them won at 400.00. Cost 120.50, 3 leads, 1 won, cost per lead 40.17 (120.50 ÷ 3),
sales per 1 spent 3.32 (400 ÷ 120.50).

### 2. An audience is a set of rules, not a list

Rules over customers (type, category, branch, salesperson, loyalty level, district, products bought, last purchase, amount
spent, number of purchases) or over leads (kind, status, stage, source, campaign, owner, team, tag, lost reason, age).
It is worked out every time it is used. Purchases are what the customer was really sold: posted sales of the till, sales
orders and direct sales, read by one class of the sales module (`SalesPurchaseHistory`). An unknown rule is refused:
ignored, it would widen the audience without anybody noticing.

Each question about purchases (last one, how many, how much, which products) is a statement of its own, with the settings
of the sales reports and a limit of 60 seconds, and the rules are combined in the program. One statement for all of them
was tried first: over 100,000 invoices Postgres spent ten seconds compiling it, and with three conditions on purchases it
did not come to an end. Measured now, over 140,000 sales and 20,000 customers on a busy server: 0.4 to 1 second for most
rules, 4 for an amount spent without a period, 5 seconds to start a message to 16,000 people.

The screen shows, per channel, how many people can be reached and why the others cannot: no address, opted out, has not
agreed, same address as somebody else.

### 3. Who may be written to is decided by the address

`CrmContactPreference` holds one row per company, channel and address ("opted in", "opted out"), not per customer: a no
stays a no when the same number is entered again as another customer. Each channel is set to "everybody who has not opted
out" or "only who has agreed". WhatsApp starts with the second, because Meta demands it.

Every e-mail and SMS ends with a link to a page without a login (`/u/<token>`) where one press ends the messages. E-mails
also carry the one-click headers of RFC 8058. "STOP" in an SMS or WhatsApp reply, Meta's own "stop promotions" and a
provider's block list are recorded in the same place. A website form can ask for the agreement, but it never overrides an
opt-out: anybody can type somebody else's address.

### 4. At most once

Per person there is one row (`CrmMarketingDelivery`). It is claimed, sent and recorded in three steps:

1. **Claim**, in a transaction of its own: a lock per company and channel, the limit of the day, consent and the reason of
   a follow-up checked again, then `queued` → `sending`.
2. **Send**, outside any transaction.
3. **Record** what the provider answered.

If the server stops between 2 and 3, the row stays `sending`. After ten minutes it becomes "not certain" and is **never
sent again**: a customer who gets nothing is a smaller harm than one who gets the same message twice. A unique index
allows one address once per message, and one occasion once per follow-up.

| Answer of the provider | What happens |
|---|---|
| Accepted | Sent |
| Refused this person | Not delivered, with the provider's words |
| Busy, or broke off before it had the text | Tried again after 1, 5 and 30 minutes, then not delivered |
| Broke off after it had the text | Not certain, never tried again |
| Cannot be reached at all | The channel waits two minutes; no attempt is counted |
| Refused the account (password, no credit, blocked) | The message goes on hold and whoever sent it is told |
| 20 people in a row not delivered | The same |

`CrmMarketingIT` proves this with several senders at once (`inParallel`, `sendTwiceAtOnce`), a server that stopped in the
middle (`serverStopped`) and a provider that breaks off (`triedAgain`).

### 5. A person confirms the number of people

Sending asks for the number the screen has shown. If more people would get the message than that, the answer is 409 and
the new number is shown. The same is checked again when a planned message leaves: if it is more than six hours late, or
its audience has grown by more than a tenth and ten people, it goes on hold instead.

Nothing leaves in the quiet hours (20:00 to 08:00 of the company's clock unless changed), and never more than the limit
of the day per channel (500 e-mails, 500 SMS, 250 WhatsApp messages unless changed). The rest leaves on the next day.

### 6. Follow-ups look forward only

A follow-up writes when a customer was added, has stopped buying, or has left a quotation open, a number of days after
it. Only what becomes due after it was switched on counts, and at most the last seven days if the server was down. If more
people are due on one day than its limit (100), it writes to **nobody**, switches itself off and tells its owner: an
import of 3,000 customers must not become 3,000 welcome messages.

### 7. Accounts belong to the company

Each company connects its own mail server, SMS provider (Africa's Talking or Twilio) and WhatsApp Business account
(Meta's Cloud API). Passwords and keys are stored encrypted with the installation's key (AES-256-GCM), never returned and
never logged. A password is asked for again when the mail server changes, so that it cannot be sent to another server by
editing the address. Mail servers in private networks are refused.

WhatsApp takes marketing messages only from a template Meta has approved. The templates are read from the account; the
system does not make them.

## Rights

| Permission | Allows |
|---|---|
| `crm:marketing:read` | See campaigns, results, audiences, messages, opt-outs |
| `crm:marketing:write` | Make and change them, enter costs, record a wish |
| `crm:marketing:send` | Send, plan, hold, stop, switch follow-ups on and off, record consent for an audience |
| `crm:configure` | Accounts and rules |

The migration gives the three marketing rights to the Administrator role of every company, as earlier modules did. Any other
role gets them under Settings, Roles; until then its users do not see the pages.

## Consequences

- Nothing is sent until a company has connected an account and entered the address of its system. Campaigns, costs,
  results and audiences work without.
- Every message costs money at the provider. The system shows the SMS cost the provider reports; it does not know prices
  beforehand.
- What the law asks for (consent, sender details, quiet hours) differs by country. The system offers the switches; the
  company decides.
- E-mails are not reported as delivered or opened: a mail server does not say so, and the system adds no hidden picture.
  Clicks on the link are counted.
- With CRM switched off, or a licence that no longer allows writing, nothing is sent. The opt-out page works even then.

## Going back

The earlier version of the application runs on this schema: every change is a new table, or a new column that is empty or
has a default. Going back leaves planned messages where they are; they do not leave until the newer version runs again.
What has been sent cannot be taken back. To stop everything at once, set `APP_CRM_MARKETING_SENDING=false` and restart.
