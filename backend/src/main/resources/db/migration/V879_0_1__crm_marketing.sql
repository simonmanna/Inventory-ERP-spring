-- CRM & Marketing (ADR-S109, post-parity): campaigns with their costs and results, audiences, messages by e-mail, SMS
-- and WhatsApp, opt-outs and automatic follow-ups.
--
-- The version is 879.0.1 on purpose. 879.1 and 879.2 belong to the opening balances (ADR-S108) and V880-V887 to the
-- Decision Center, none of them released yet, and Flyway applies versions in order: any number above those would lock
-- them out of every database this one reaches first.

-- ---------------------------------------------------------------- campaigns

CREATE TABLE "CrmCampaign" (
    id               TEXT           NOT NULL PRIMARY KEY,
    "organizationId" TEXT           NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    -- Short code for links (?c=CODE on a lead form); not a secret.
    code             TEXT           NOT NULL CHECK (code ~ '^[A-Z0-9-]{2,30}$'),
    name             TEXT           NOT NULL,
    type             TEXT           NOT NULL CHECK (type IN ('email', 'sms', 'whatsapp', 'social', 'event', 'print',
        'broadcast', 'referral', 'other')),
    goal             TEXT,
    status           TEXT           NOT NULL DEFAULT 'draft' CHECK (status IN ('draft', 'active', 'paused', 'done',
        'cancelled')),
    "startDate"      DATE,
    "endDate"        DATE,
    -- Amounts are in the company's currency. They are planning figures: nothing here posts to the ledger.
    budget           NUMERIC(20, 6) NOT NULL DEFAULT 0 CHECK (budget >= 0),
    "expectedLeads"  INTEGER CHECK ("expectedLeads" >= 0),
    "expectedSales"  NUMERIC(20, 6) CHECK ("expectedSales" >= 0),
    "ownerId"        TEXT,
    "createdById"    TEXT,
    "createdAt"      TIMESTAMP(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt"      TIMESTAMP(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "deletedAt"      TIMESTAMP(3),
    CHECK ("startDate" IS NULL OR "endDate" IS NULL OR "endDate" >= "startDate")
);
CREATE UNIQUE INDEX "CrmCampaign_org_code_key" ON "CrmCampaign" ("organizationId", code);
CREATE INDEX "CrmCampaign_org_status_idx" ON "CrmCampaign" ("organizationId", status) WHERE "deletedAt" IS NULL;

CREATE TABLE "CrmCampaignCost" (
    id               TEXT           NOT NULL PRIMARY KEY,
    "organizationId" TEXT           NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "campaignId"     TEXT           NOT NULL REFERENCES "CrmCampaign" (id) ON DELETE CASCADE,
    date             DATE           NOT NULL,
    description      TEXT           NOT NULL,
    amount           NUMERIC(20, 6) NOT NULL CHECK (amount > 0),
    -- The expense it was booked with, as a reference only.
    "expenseId"      TEXT,
    "createdById"    TEXT,
    "createdAt"      TIMESTAMP(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt"      TIMESTAMP(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX "CrmCampaignCost_campaign_idx" ON "CrmCampaignCost" ("campaignId", date);
CREATE INDEX "CrmCampaignCost_org_date_idx" ON "CrmCampaignCost" ("organizationId", date);

-- The campaign a lead or opportunity came from; a website form can name one for every enquiry it takes.
ALTER TABLE "Deal" ADD COLUMN "campaignId" TEXT REFERENCES "CrmCampaign" (id) ON DELETE SET NULL;
CREATE INDEX "Deal_campaign_idx" ON "Deal" ("campaignId") WHERE "campaignId" IS NOT NULL;
ALTER TABLE "CrmLeadForm"
    ADD COLUMN "campaignId" TEXT REFERENCES "CrmCampaign" (id) ON DELETE SET NULL,
    -- Shows the box "You may send me news and offers"; ticking it records the consent.
    ADD COLUMN "askConsent" BOOLEAN NOT NULL DEFAULT false;

-- ---------------------------------------------------------------- audiences

-- Who a message goes to: rules over the customers or the leads, worked out again each time it is used.
CREATE TABLE "CrmAudience" (
    id               TEXT         NOT NULL PRIMARY KEY,
    "organizationId" TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    name             TEXT         NOT NULL,
    description      TEXT,
    kind             TEXT         NOT NULL CHECK (kind IN ('customers', 'leads')),
    rules            JSONB        NOT NULL DEFAULT '{}',
    "createdById"    TEXT,
    "createdAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "deletedAt"      TIMESTAMP(3)
);
CREATE UNIQUE INDEX "CrmAudience_org_name_key" ON "CrmAudience" ("organizationId", lower(name)) WHERE "deletedAt" IS NULL;

-- ---------------------------------------------------------------- sending: settings, accounts, opt-outs

CREATE TABLE "CrmMarketingSettings" (
    "organizationId"       TEXT         NOT NULL PRIMARY KEY REFERENCES "Organization" (id) ON DELETE CASCADE,
    -- Address of this system as a customer reaches it, for the links in a message (https://...).
    "publicUrl"            TEXT,
    -- Name customers know the company by; the company's name when empty.
    "senderName"           TEXT,
    -- Calling code for numbers written without one ("256").
    "phoneCountryCode"     TEXT CHECK ("phoneCountryCode" ~ '^[1-9][0-9]{0,3}$'),
    -- Nothing is sent between these times of the company's day; equal times switch the pause off.
    "quietFrom"            TEXT         NOT NULL DEFAULT '20:00' CHECK ("quietFrom" ~ '^([01][0-9]|2[0-3]):[0-5][0-9]$'),
    "quietTo"              TEXT         NOT NULL DEFAULT '08:00' CHECK ("quietTo" ~ '^([01][0-9]|2[0-3]):[0-5][0-9]$'),
    "emailDailyLimit"      INTEGER      NOT NULL DEFAULT 500 CHECK ("emailDailyLimit" BETWEEN 1 AND 100000),
    "smsDailyLimit"        INTEGER      NOT NULL DEFAULT 500 CHECK ("smsDailyLimit" BETWEEN 1 AND 100000),
    "whatsappDailyLimit"   INTEGER      NOT NULL DEFAULT 250 CHECK ("whatsappDailyLimit" BETWEEN 1 AND 100000),
    -- true: only people who said yes. false: everybody who did not say no.
    "emailNeedsConsent"    BOOLEAN      NOT NULL DEFAULT false,
    "smsNeedsConsent"      BOOLEAN      NOT NULL DEFAULT false,
    "whatsappNeedsConsent" BOOLEAN      NOT NULL DEFAULT true,
    -- Last line of every e-mail and SMS, with {{opt_out_link}}; a standard text when empty.
    "emailFooter"          TEXT,
    "smsFooter"            TEXT,
    "updatedById"          TEXT,
    "createdAt"            TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt"            TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- The company's own mail, SMS or WhatsApp account. Passwords and keys are encrypted (AES-256-GCM) and never returned.
CREATE TABLE "CrmMarketingAccount" (
    id                 TEXT         NOT NULL PRIMARY KEY,
    "organizationId"   TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    channel            TEXT         NOT NULL CHECK (channel IN ('email', 'sms', 'whatsapp')),
    provider           TEXT         NOT NULL CHECK (provider IN ('smtp', 'africastalking', 'twilio', 'whatsapp_cloud')),
    settings           JSONB        NOT NULL DEFAULT '{}',
    "secretCiphertext" TEXT,
    "secretIv"         TEXT,
    "secretTag"        TEXT,
    -- Random part of the address the provider reports deliveries and replies to.
    "callbackKey"      TEXT         NOT NULL UNIQUE,
    "isActive"         BOOLEAN      NOT NULL DEFAULT true,
    -- The last time the provider answered or failed to, and what was wrong; null while it works.
    "checkedAt"        TIMESTAMP(3),
    problem            TEXT,
    "updatedById"      TEXT,
    "createdAt"        TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt"        TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE ("organizationId", channel)
);

-- What a person said about messages on one channel. The address decides, not the customer record: a no stays a no when
-- the same number is entered again as another customer.
CREATE TABLE "CrmContactPreference" (
    id               TEXT         NOT NULL PRIMARY KEY,
    "organizationId" TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    channel          TEXT         NOT NULL CHECK (channel IN ('email', 'sms', 'whatsapp')),
    -- Lower-case e-mail address, or a number as +256...
    address          TEXT         NOT NULL,
    status           TEXT         NOT NULL CHECK (status IN ('opted_in', 'opted_out')),
    source           TEXT         NOT NULL CHECK (source IN ('link', 'reply', 'staff', 'form', 'provider')),
    note             TEXT,
    "partnerId"      TEXT,
    "changedById"    TEXT,
    "changedAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "createdAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE ("organizationId", channel, address)
);
CREATE INDEX "CrmContactPreference_partner_idx" ON "CrmContactPreference" ("partnerId") WHERE "partnerId" IS NOT NULL;

-- ---------------------------------------------------------------- messages, follow-up rules, deliveries

CREATE TABLE "CrmMarketingMessage" (
    id                    TEXT         NOT NULL PRIMARY KEY,
    "organizationId"      TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    name                  TEXT         NOT NULL,
    channel               TEXT         NOT NULL CHECK (channel IN ('email', 'sms', 'whatsapp')),
    "campaignId"          TEXT         REFERENCES "CrmCampaign" (id) ON DELETE SET NULL,
    "audienceId"          TEXT         REFERENCES "CrmAudience" (id) ON DELETE SET NULL,
    subject               TEXT,
    body                  TEXT,
    "linkUrl"             TEXT,
    "linkLabel"           TEXT,
    -- WhatsApp: the approved template and what goes into its variables, in order.
    "templateName"        TEXT,
    "templateLanguage"    TEXT,
    "templateParams"      JSONB        NOT NULL DEFAULT '[]',
    status                TEXT         NOT NULL DEFAULT 'draft' CHECK (status IN ('draft', 'scheduled', 'sending',
        'paused', 'sent', 'cancelled')),
    "scheduledAt"         TIMESTAMP(3),
    -- How many people the sender was told when they confirmed.
    "confirmedRecipients" INTEGER,
    "startedAt"           TIMESTAMP(3),
    "startedById"         TEXT,
    "finishedAt"          TIMESTAMP(3),
    "pausedReason"        TEXT,
    "createdById"         TEXT,
    "createdAt"           TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt"           TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "deletedAt"           TIMESTAMP(3)
);
CREATE INDEX "CrmMarketingMessage_org_idx" ON "CrmMarketingMessage" ("organizationId", "createdAt")
    WHERE "deletedAt" IS NULL;
CREATE INDEX "CrmMarketingMessage_active_idx" ON "CrmMarketingMessage" (status, "scheduledAt")
    WHERE status IN ('scheduled', 'sending');
CREATE INDEX "CrmMarketingMessage_campaign_idx" ON "CrmMarketingMessage" ("campaignId") WHERE "campaignId" IS NOT NULL;

-- A message that is sent by itself when something happens to a customer.
CREATE TABLE "CrmFollowUp" (
    id                 TEXT         NOT NULL PRIMARY KEY,
    "organizationId"   TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    name               TEXT         NOT NULL,
    trigger            TEXT         NOT NULL CHECK (trigger IN ('new_customer', 'no_purchase', 'open_quotation')),
    days               INTEGER      NOT NULL CHECK (days BETWEEN 0 AND 730),
    -- Only customers of this audience; everybody when empty.
    "audienceId"       TEXT         REFERENCES "CrmAudience" (id) ON DELETE RESTRICT,
    "campaignId"       TEXT         REFERENCES "CrmCampaign" (id) ON DELETE SET NULL,
    channel            TEXT         NOT NULL CHECK (channel IN ('email', 'sms', 'whatsapp')),
    subject            TEXT,
    body               TEXT,
    "linkUrl"          TEXT,
    "linkLabel"        TEXT,
    "templateName"     TEXT,
    "templateLanguage" TEXT,
    "templateParams"   JSONB        NOT NULL DEFAULT '[]',
    -- More people than this in one day switches the rule off and tells its owner: an import must not write to everybody.
    "maxPerDay"        INTEGER      NOT NULL DEFAULT 100 CHECK ("maxPerDay" BETWEEN 1 AND 10000),
    "isActive"         BOOLEAN      NOT NULL DEFAULT false,
    -- Only what happens from here on counts.
    "activeSince"      TIMESTAMP(3),
    "activatedById"    TEXT,
    "pausedReason"     TEXT,
    "lastRunAt"        TIMESTAMP(3),
    "createdById"      TEXT,
    "createdAt"        TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt"        TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "deletedAt"        TIMESTAMP(3),
    CHECK (NOT "isActive" OR "activeSince" IS NOT NULL)
);
CREATE INDEX "CrmFollowUp_org_idx" ON "CrmFollowUp" ("organizationId") WHERE "deletedAt" IS NULL;

-- One row per person a message or a rule reached, or did not and why.
CREATE TABLE "CrmMarketingDelivery" (
    id               TEXT         NOT NULL PRIMARY KEY,
    "organizationId" TEXT         NOT NULL REFERENCES "Organization" (id) ON DELETE CASCADE,
    "messageId"      TEXT         REFERENCES "CrmMarketingMessage" (id) ON DELETE CASCADE,
    "followUpId"     TEXT         REFERENCES "CrmFollowUp" (id) ON DELETE CASCADE,
    -- What a rule wrote about (the customer, their last purchase, the quotation): never twice about the same.
    "occurrenceKey"  TEXT,
    channel          TEXT         NOT NULL CHECK (channel IN ('email', 'sms', 'whatsapp')),
    address          TEXT,
    name             TEXT         NOT NULL,
    "partnerId"      TEXT,
    "dealId"         TEXT,
    "quotationId"    TEXT,
    -- Values of the placeholders for this person.
    data             JSONB        NOT NULL DEFAULT '{}',
    -- Random; opens the opt-out page and counts a click.
    token            TEXT         NOT NULL UNIQUE,
    status           TEXT         NOT NULL DEFAULT 'queued' CHECK (status IN ('queued', 'sending', 'sent', 'delivered',
        'failed', 'skipped', 'unknown', 'cancelled')),
    reason           TEXT,
    attempts         INTEGER      NOT NULL DEFAULT 0,
    "nextAttemptAt"  TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "claimedAt"      TIMESTAMP(3),
    -- The text as it was sent.
    "sentSubject"    TEXT,
    "sentText"       TEXT,
    "sentAt"         TIMESTAMP(3),
    "providerId"     TEXT,
    cost             NUMERIC(20, 6),
    "costCurrency"   TEXT,
    "clickedAt"      TIMESTAMP(3),
    clicks           INTEGER      NOT NULL DEFAULT 0,
    "optedOutAt"     TIMESTAMP(3),
    "createdAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt"      TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK (("messageId" IS NULL) <> ("followUpId" IS NULL)),
    CHECK (("followUpId" IS NULL) = ("occurrenceKey" IS NULL)),
    CHECK (address IS NOT NULL OR status = 'skipped')
);
CREATE UNIQUE INDEX "CrmMarketingDelivery_message_address_key" ON "CrmMarketingDelivery" ("messageId", address)
    WHERE "messageId" IS NOT NULL AND address IS NOT NULL AND status <> 'skipped';
CREATE UNIQUE INDEX "CrmMarketingDelivery_followup_occurrence_key" ON "CrmMarketingDelivery" ("followUpId", "occurrenceKey")
    WHERE "followUpId" IS NOT NULL;
-- The next one of a message or a rule, without reading those of the others.
CREATE INDEX "CrmMarketingDelivery_due_message_idx" ON "CrmMarketingDelivery" ("messageId", "nextAttemptAt")
    WHERE status = 'queued' AND "messageId" IS NOT NULL;
CREATE INDEX "CrmMarketingDelivery_due_followup_idx" ON "CrmMarketingDelivery" ("followUpId", "nextAttemptAt")
    WHERE status = 'queued' AND "followUpId" IS NOT NULL;
CREATE INDEX "CrmMarketingDelivery_claimed_idx" ON "CrmMarketingDelivery" ("claimedAt") WHERE status = 'sending';
CREATE INDEX "CrmMarketingDelivery_message_idx" ON "CrmMarketingDelivery" ("messageId", status) WHERE "messageId" IS NOT NULL;
CREATE INDEX "CrmMarketingDelivery_sent_idx" ON "CrmMarketingDelivery" ("organizationId", "sentAt") WHERE "sentAt" IS NOT NULL;
CREATE INDEX "CrmMarketingDelivery_partner_idx" ON "CrmMarketingDelivery" ("partnerId") WHERE "partnerId" IS NOT NULL;
CREATE INDEX "CrmMarketingDelivery_provider_idx" ON "CrmMarketingDelivery" ("providerId") WHERE "providerId" IS NOT NULL;

-- ---------------------------------------------------------------- row-level security (V214 / V605 expression)

DO $$
DECLARE t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['CrmCampaign', 'CrmCampaignCost', 'CrmAudience', 'CrmMarketingSettings', 'CrmMarketingAccount',
        'CrmContactPreference', 'CrmMarketingMessage', 'CrmFollowUp', 'CrmMarketingDelivery']
    LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('CREATE POLICY tenant_isolation ON %I USING (coalesce(current_setting(''app.org_id'', true), '''') = '''''
            ' OR "organizationId" = current_setting(''app.org_id'', true)) WITH CHECK (coalesce(current_setting('
            '''app.org_id'', true), '''') = '''' OR "organizationId" = current_setting(''app.org_id'', true))', t);
    END LOOP;
END $$;

-- ---------------------------------------------------------------- rights

-- Administrators only at first: nobody else sees the pages, or sends anything, until a role is given the right.
INSERT INTO "Permission" (id, key, resource, action, "createdAt")
SELECT gen_random_uuid()::text, k, regexp_replace(k, ':[^:]*$', ''), substring(k from '[^:]*$'), CURRENT_TIMESTAMP
FROM unnest(ARRAY['crm:marketing:read', 'crm:marketing:write', 'crm:marketing:send']) AS k
ON CONFLICT (key) DO NOTHING;

UPDATE "Role"
SET permissions = ARRAY(SELECT DISTINCT unnest(coalesce(permissions, ARRAY[]::text[])
                      || ARRAY['crm:marketing:read', 'crm:marketing:write', 'crm:marketing:send'])),
    "updatedAt" = CURRENT_TIMESTAMP
WHERE name = 'Administrator' AND "deletedAt" IS NULL;
