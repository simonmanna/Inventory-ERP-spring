package com.inventoryerp.crm.application;

import static com.inventoryerp.crm.application.CrmDb.NOW;
import static com.inventoryerp.crm.application.CrmDb.org;
import static com.inventoryerp.crm.application.CrmDb.str;

import com.inventoryerp.crm.application.CrmMarketingSettingsService.Rules;
import com.inventoryerp.crm.application.MarketingSender.Account;
import com.inventoryerp.crm.application.MarketingSender.Line;
import com.inventoryerp.crm.application.MarketingSender.Outcome;
import com.inventoryerp.crm.application.MarketingSender.Outgoing;
import com.inventoryerp.crm.application.MarketingSender.Result;
import com.inventoryerp.kernel.common.BusinessZone;
import com.inventoryerp.kernel.common.Obj;
import com.inventoryerp.kernel.licensing.LicenseFeatures;
import com.inventoryerp.kernel.licensing.LicenseService;
import com.inventoryerp.kernel.settings.CompanySettingsService;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.shared.web.ApiException;
import com.inventoryerp.shared.web.EntityJson;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Hands out the marketing messages (ADR-S109). Each one is taken from the queue and marked as being sent in a transaction
 * of its own, then given to the provider outside of any transaction, then recorded. A message is therefore sent at most
 * once, also with two servers at work or when one stops in the middle: what was being sent then is marked as unknown and
 * never sent again.
 *
 * <p>Taking a message checks everything once more: that its message or follow-up is still running, the day's limit, that
 * the person has not opted out since. Nothing leaves in the quiet hours, while the company has CRM switched off, or while
 * the installation may not write (licence).
 */
@Component
public class CrmMarketingDispatcher {

    private static final Logger log = LoggerFactory.getLogger(CrmMarketingDispatcher.class);

    static final int TOKEN_LENGTH = 12;
    static final int MAX_ATTEMPTS = 4;
    /** Wait before attempt n+1 (seconds), n = attempts so far. */
    private static final long[] BACKOFF_S = {60, 300, 1_800};
    /** Wait when the provider cannot be reached and does not say how long. */
    private static final long OFFLINE_S = 120;
    /** So many in a row that did not get through: something is wrong with the message, not with the people. */
    static final int STREAK = 20;
    /** A follow-up that could not be sent for so long is out of date. */
    private static final String STALE = "interval '7 days'";
    private static final int LINES_AT_ONCE = 8;

    /** What a delivery belongs to. */
    private record Parent(String column, String table, Map<String, Object> row) {
        String id() {
            return str(row.get("id"));
        }

        boolean followUp() {
            return "followUpId".equals(column);
        }
    }

    private record OrgChannel(String organizationId, String channel) {}

    private final CrmDb db;
    private final CrmMarketingSettingsService settings;
    private final CrmMarketingMessageService messages;
    private final CrmFollowUpService followUps;
    private final CrmMarketingPreferenceService preferences;
    private final LicenseService licenses;
    private final CompanySettingsService company;
    private final TransactionTemplate tx;
    private final boolean enabled;
    private final Map<OrgChannel, Instant> waiting = new ConcurrentHashMap<>();
    private volatile boolean stopping;

    CrmMarketingDispatcher(CrmDb db, CrmMarketingSettingsService settings, CrmMarketingMessageService messages,
            CrmFollowUpService followUps, CrmMarketingPreferenceService preferences, LicenseService licenses,
            CompanySettingsService company, PlatformTransactionManager transactions,
            @Value("${app.crm.marketing.sending:true}") boolean enabled) {
        this.db = db;
        this.settings = settings;
        this.messages = messages;
        this.followUps = followUps;
        this.preferences = preferences;
        this.licenses = licenses;
        this.company = company;
        this.tx = new TransactionTemplate(transactions);
        this.enabled = enabled;
    }

    @PreDestroy
    void stop() {
        stopping = true;
    }

    /** For tests: tries a provider that was not reachable again at once. */
    void forgetWaiting() {
        waiting.clear();
    }

    /** Starts what is planned for now and sends what is due, for at most {@code budget}. Returns how many were sent. */
    public int run(Duration budget) {
        if (!allowed()) {
            return 0;
        }
        startPlanned();
        giveUpStuck();
        Instant until = Instant.now().plus(budget);
        List<OrgChannel> lines = TenantContext.unscoped(() -> db.rows("SELECT DISTINCT x.\"organizationId\", x.channel FROM"
                + " (SELECT m.id, m.\"organizationId\", m.channel FROM \"CrmMarketingMessage\" m WHERE m.status = 'sending' AND"
                + " m.\"deletedAt\" IS NULL AND " + due("messageId", "m") + " UNION ALL SELECT f.id, f.\"organizationId\","
                + " f.channel FROM \"CrmFollowUp\" f WHERE f.\"isActive\" AND f.\"deletedAt\" IS NULL AND " + due("followUpId",
                        "f") + ") x JOIN \"Organization\" o ON o.id = x.\"organizationId\" WHERE o.\"deletedAt\" IS NULL AND"
                + " o.status::text = 'active'")).stream().map(r -> new OrgChannel(str(r.get("organizationId")), str(r.get(
                        "channel")))).toList();
        int sent = 0;
        if (!lines.isEmpty()) {
            List<Callable<Integer>> work = new ArrayList<>();
            lines.forEach(l -> work.add(() -> line(l, until)));
            // one slow provider holds up its own company only
            try (ExecutorService pool = Executors.newFixedThreadPool(LINES_AT_ONCE, Thread.ofVirtual().name("marketing-", 0)
                    .factory())) {
                for (var f : pool.invokeAll(work)) {
                    sent += f.get();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (java.util.concurrent.ExecutionException e) {
                log.warn("Marketing messages could not be sent", e.getCause());
            }
        }
        finish();
        return sent;
    }

    private static String due(String column, String alias) {
        return "EXISTS (SELECT 1 FROM \"CrmMarketingDelivery\" v WHERE v.\"" + column + "\" = " + alias + ".id AND v.status ="
                + " 'queued' AND v.\"nextAttemptAt\" <= " + NOW + ")";
    }

    /** Puts what has become due for the follow-ups of every company in the queue. Returns how many. */
    public int runFollowUps() {
        if (!allowed()) {
            return 0;
        }
        int n = 0;
        for (Map<String, Object> f : TenantContext.unscoped(() -> db.rows("SELECT f.id, f.\"organizationId\" FROM"
                + " \"CrmFollowUp\" f JOIN \"Organization\" o ON o.id = f.\"organizationId\" WHERE f.\"isActive\" AND"
                + " f.\"deletedAt\" IS NULL AND o.\"deletedAt\" IS NULL AND o.status::text = 'active' ORDER BY f.id"))) {
            Integer added = in(str(f.get("organizationId")), () -> switchedOn() ? followUps.run(str(f.get("id"))) : 0);
            n += added == null ? 0 : added;
        }
        return n;
    }

    private boolean allowed() {
        return enabled && !stopping && (!licenses.enforcing() || licenses.current().allowsWrites() && licenses.current()
                .grants(LicenseFeatures.CRM));
    }

    // ------------------------------------------------------------------ around the sending

    private void startPlanned() {
        for (Map<String, Object> m : TenantContext.unscoped(() -> db.rows("SELECT m.id, m.\"organizationId\" FROM"
                + " \"CrmMarketingMessage\" m WHERE m.status = 'scheduled' AND m.\"scheduledAt\" <= " + NOW + " AND"
                + " m.\"deletedAt\" IS NULL ORDER BY m.\"scheduledAt\""))) {
            in(str(m.get("organizationId")), () -> {
                if (switchedOn()) {
                    messages.startPlanned(str(m.get("id")));
                }
                return null;
            });
        }
    }

    /** Whatever was being sent when a server stopped: it may have arrived, so it is not sent again. */
    void giveUpStuck() {
        TenantContext.unscoped(() -> db.update("UPDATE \"CrmMarketingDelivery\" SET status = 'unknown', reason ="
                + " 'The system stopped while this was being sent; it may have arrived', \"sentAt\" = \"claimedAt\","
                + " \"updatedAt\" = " + NOW + " WHERE status = 'sending' AND \"claimedAt\" < " + NOW
                + " - interval '10 minutes'"));
    }

    /** Messages everybody has been dealt with for are done; whoever started them hears how it went. */
    private void finish() {
        for (Map<String, Object> m : TenantContext.unscoped(() -> db.rows("SELECT m.id, m.\"organizationId\" FROM"
                + " \"CrmMarketingMessage\" m WHERE m.status = 'sending' AND NOT EXISTS (SELECT 1 FROM"
                + " \"CrmMarketingDelivery\" v WHERE v.\"messageId\" = m.id AND v.status IN ('queued', 'sending'))"))) {
            in(str(m.get("organizationId")), () -> tx.execute(s -> {
                List<Map<String, Object>> done = db.rows("UPDATE \"CrmMarketingMessage\" SET status = 'sent', \"finishedAt\" = "
                        + NOW + ", \"updatedAt\" = " + NOW + " WHERE id = ? AND status = 'sending' RETURNING *", m.get("id"));
                if (!done.isEmpty()) {
                    Map<String, Object> n = db.row("SELECT count(*) FILTER (WHERE status IN ('sent', 'delivered')) AS sent,"
                            + " count(*) FILTER (WHERE status IN ('failed', 'unknown')) AS other FROM \"CrmMarketingDelivery\""
                            + " WHERE \"messageId\" = ?", m.get("id"));
                    messages.tell(done.getFirst(), "startedById", "Message sent: " + done.getFirst().get("name"), "To "
                            + n.get("sent") + " people" + (((Number) n.get("other")).longValue() == 0 ? "" : "; not to "
                                    + n.get("other")) + ".", "/crm/marketing/messages/" + m.get("id"));
                }
                return null;
            }));
        }
    }

    private <T> T in(String organizationId, java.util.function.Supplier<T> work) {
        try {
            return TenantContext.run(TenantContext.TenantStore.organization(organizationId), work);
        } catch (RuntimeException e) {
            log.warn("Marketing of organization {} could not be handled", organizationId, e);
            return null;
        }
    }

    /** Has the company CRM switched on? */
    private boolean switchedOn() {
        return !(company.getFeatures().get("features") instanceof Map<?, ?> f && Boolean.FALSE.equals(f.get(
                LicenseFeatures.CRM)));
    }

    // ------------------------------------------------------------------ one company and channel

    private int line(OrgChannel key, Instant until) {
        Integer n = in(key.organizationId(), () -> send(key, until));
        return n == null ? 0 : n;
    }

    private int send(OrgChannel key, Instant until) {
        Instant wait = waiting.get(key);
        Rules rules = settings.rules();
        if (wait != null && wait.isAfter(Instant.now()) || !switchedOn() || rules.quiet(LocalTime.now(BusinessZone.get()))) {
            return 0;
        }
        waiting.remove(key);
        List<Parent> parents = parents(key.channel());
        Account account;
        try {
            account = settings.account(key.channel());
        } catch (ApiException e) {
            parents.forEach(p -> hold(p, e.getMessage()));
            return 0;
        }
        if (account == null) {
            parents.forEach(p -> hold(p, MarketingContent.text("no_account")));
            return 0;
        }
        int sent = 0;
        boolean noted = false;
        try (Line line = settings.sender(account).open(account)) {
            for (Parent p : parents) {
                MarketingContent content = MarketingContent.of(p.row());
                Map<String, Object> d;
                while (!stopping && Instant.now().isBefore(until) && !rules.quiet(LocalTime.now(BusinessZone.get()))
                        && (d = take(p, rules, key.channel())) != null) {
                    if (d.isEmpty()) {
                        continue; // left out at the last moment
                    }
                    @SuppressWarnings("unchecked")
                    Outgoing out = content.render(str(d.get("id")), str(d.get("address")), str(d.get("token")),
                            (Map<String, Object>) EntityJson.plain(d.get("data")), rules);
                    Result r = line.send(out);
                    record(p, d, out, r);
                    if (r.outcome() == Outcome.SENT) {
                        sent++;
                        if (!noted) {
                            noted = true;
                            settings.note(key.channel(), null);
                        }
                    } else if (r.outcome() == Outcome.OFFLINE) {
                        waiting.put(key, Instant.now().plusSeconds(r.retryAfterSeconds() == null ? OFFLINE_S
                                : r.retryAfterSeconds()));
                        settings.note(key.channel(), r.reason());
                        return sent;
                    } else if (r.outcome() == Outcome.BLOCKED) {
                        settings.note(key.channel(), r.reason());
                        hold(p, r.reason());
                        break;
                    } else if (r.outcome() != Outcome.OPTED_OUT && r.outcome() != Outcome.RETRY && streak(p)) {
                        hold(p, "The last " + STREAK + " people could not be reached: " + r.reason());
                        break;
                    }
                }
            }
        }
        return sent;
    }

    /** What is running on a channel: follow-ups first, they are few and wait for nobody; then messages, oldest first. */
    private List<Parent> parents(String channel) {
        List<Parent> out = new ArrayList<>();
        db.rows("SELECT * FROM \"CrmFollowUp\" WHERE \"organizationId\" = ? AND channel = ? AND \"isActive\" AND \"deletedAt\""
                + " IS NULL ORDER BY \"activeSince\", id", org(), channel).forEach(f -> out.add(new Parent("followUpId",
                        "CrmFollowUp", f)));
        db.rows("SELECT * FROM \"CrmMarketingMessage\" WHERE \"organizationId\" = ? AND channel = ? AND status = 'sending' AND"
                + " \"deletedAt\" IS NULL ORDER BY \"startedAt\", id", org(), channel).forEach(m -> out.add(new Parent(
                        "messageId", "CrmMarketingMessage", m)));
        return out;
    }

    /**
     * Takes the next delivery of {@code p} and marks it as being sent. Null when there is none or the day's limit is
     * reached, empty when the person turned out not to get it.
     */
    private Map<String, Object> take(Parent p, Rules rules, String channel) {
        return tx.execute(s -> {
            // one at a time per company and channel, so the count below is exact with two servers at work
            db.rows("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))::text", "crm-marketing:" + org() + ":" + channel);
            if (messages.usedToday(channel) >= rules.limits().get(channel)) {
                return null;
            }
            List<Map<String, Object>> r = db.rows("UPDATE \"CrmMarketingDelivery\" SET status = 'sending', \"claimedAt\" = "
                    + NOW + ", attempts = attempts + 1, \"updatedAt\" = " + NOW + " WHERE id = (SELECT v.id FROM"
                    + " \"CrmMarketingDelivery\" v WHERE v.\"" + p.column() + "\" = ? AND v.\"organizationId\" = ? AND v.status ="
                    + " 'queued' AND v.\"nextAttemptAt\" <= " + NOW + " AND EXISTS (SELECT 1 FROM \"" + p.table() + "\" x WHERE"
                    + " x.id = v.\"" + p.column() + "\" AND " + (p.followUp() ? "x.\"isActive\"" : "x.status = 'sending'")
                    + ") ORDER BY v.\"nextAttemptAt\" LIMIT 1 FOR UPDATE SKIP LOCKED) RETURNING *, \"createdAt\" < " + NOW + " - "
                    + STALE + " AS stale", p.id(), org());
            if (r.isEmpty()) {
                return null;
            }
            Map<String, Object> d = r.getFirst();
            String said = preferences.of(channel, str(d.get("address")));
            String no = "opted_out".equals(said) ? CrmAudienceService.OPTED_OUT : rules.consent().get(channel)
                    && !"opted_in".equals(said) ? CrmAudienceService.NO_CONSENT : null;
            if (no == null && p.followUp()) {
                no = Boolean.TRUE.equals(d.get("stale")) ? "too_late" : followUps.stillDue(p.row(), d) ? null : "no_longer_due";
            }
            if (no != null) {
                db.update("UPDATE \"CrmMarketingDelivery\" SET status = 'skipped', reason = ?, \"claimedAt\" = NULL,"
                        + " \"updatedAt\" = " + NOW + " WHERE id = ?", no, d.get("id"));
                return Map.of();
            }
            return d;
        });
    }

    private void record(Parent p, Map<String, Object> d, Outgoing out, Result r) {
        String id = str(d.get("id"));
        int attempts = ((Number) d.get("attempts")).intValue();
        Map<String, Object> set = Obj.of("reason", r.reason());
        switch (r.outcome()) {
            case SENT, UNKNOWN -> {
                set.put("status", r.outcome() == Outcome.SENT ? "sent" : "unknown");
                set.put("sentAt", Instant.now());
                set.put("sentSubject", out.subject());
                set.put("sentText", out.text());
                set.put("providerId", r.providerId());
                set.put("cost", r.cost());
                set.put("costCurrency", r.costCurrency());
            }
            case REFUSED -> set.put("status", "failed");
            case OPTED_OUT -> {
                set.put("status", "skipped");
                set.put("reason", CrmAudienceService.OPTED_OUT);
            }
            case RETRY -> {
                set.put("status", attempts >= MAX_ATTEMPTS ? "failed" : "queued");
                set.put("nextAttemptAt", Instant.now().plusSeconds(BACKOFF_S[Math.min(attempts - 1, BACKOFF_S.length - 1)]));
            }
            case OFFLINE, BLOCKED -> {
                // it did not leave and that is not its fault
                set.put("status", "queued");
                set.put("attempts", attempts - 1);
                set.put("claimedAt", null);
            }
            default -> throw new IllegalStateException("Unexpected outcome " + r.outcome());
        }
        tx.executeWithoutResult(s -> {
            // a server that was given up on meanwhile still knows best what became of its message
            if (db.count("SELECT count(*) FROM \"CrmMarketingDelivery\" WHERE id = ? AND status IN ('sending', 'unknown')",
                    List.of(id)) > 0) {
                db.patch("CrmMarketingDelivery", id, set, true);
            }
            if (r.outcome() == Outcome.OPTED_OUT) {
                preferences.set(str(d.get("channel")), str(d.get("address")), "opted_out", "provider", null, str(d.get(
                        "partnerId")), null);
            }
        });
    }

    /** Did none of the last {@link #STREAK} people get it, since the message was started or went on? */
    private boolean streak(Parent p) {
        return db.count("SELECT count(*) FROM (SELECT v.status FROM \"CrmMarketingDelivery\" v JOIN \"" + p.table() + "\" x ON"
                + " x.id = v.\"" + p.column() + "\" WHERE v.\"" + p.column() + "\" = ? AND v.\"updatedAt\" >= x.\"updatedAt\" AND"
                + " v.status IN ('sent', 'delivered', 'failed', 'unknown') ORDER BY v.\"updatedAt\" DESC LIMIT " + STREAK
                + ") r WHERE r.status IN ('failed', 'unknown')", List.of(p.id())) >= STREAK;
    }

    /** {@link #streak} for what a provider reports afterwards: a template it refuses only shows then. */
    void lookAt(Map<String, Object> delivery, String reason) {
        boolean followUp = delivery.get("followUpId") != null;
        String table = followUp ? "CrmFollowUp" : "CrmMarketingMessage";
        String column = followUp ? "followUpId" : "messageId";
        Map<String, Object> row = db.row("SELECT * FROM \"" + table + "\" WHERE id = ? AND \"organizationId\" = ?",
                delivery.get(column), org());
        if (row != null && streak(new Parent(column, table, row))) {
            hold(new Parent(column, table, row), "The last " + STREAK + " people could not be reached: " + reason);
        }
    }

    private void hold(Parent p, String why) {
        tx.executeWithoutResult(s -> {
            if (p.followUp()) {
                followUps.hold(p.row(), why);
            } else {
                messages.hold(p.row(), why);
            }
        });
    }
}
