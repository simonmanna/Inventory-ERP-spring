package com.inventoryerp.kernel.onlinecopy;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * ADR-S118: the main server writes the time into a copied row once a minute. What the copy finds there is the moment
 * up to which its figures are complete, also while it is catching up. The document counters go the same way, because
 * PostgreSQL does not copy sequences: when the main server is lost they are the only trace of the last numbers.
 */
@Component
public class ServerClock {

    /** From this age on the copy is reported as behind. */
    static final Duration BEHIND = Duration.ofMinutes(15);

    private static final Logger log = LoggerFactory.getLogger(ServerClock.class);

    private final JdbcClient jdbc;
    private final boolean readOnly;
    private final boolean write;

    public ServerClock(JdbcClient jdbc, MeterRegistry meters, @Value("${app.read-only:false}") boolean readOnly,
            @Value("${app.online-copy.clock:false}") boolean write) {
        this.jdbc = jdbc;
        this.readOnly = readOnly;
        this.write = write && !readOnly;
        if (readOnly) {
            Gauge.builder("erp.copy.age.seconds", this, c -> c.age().map(Duration::toSeconds).orElse(-1L))
                    .description("Age of the newest data in this read-only copy; -1 when unknown").register(meters);
        }
    }

    @Scheduled(fixedDelayString = "PT1M", initialDelayString = "PT20S")
    public void tick() {
        if (!write) {
            return;
        }
        try {
            jdbc.sql("""
                    INSERT INTO "ServerClock" (id, at) VALUES ('clock', clock_timestamp())
                    ON CONFLICT (id) DO UPDATE SET at = excluded.at""").update();
            // Only when a number was given out: this row is sent over the shop's line.
            jdbc.sql("""
                    INSERT INTO "ServerClock" (id, at, counters)
                    SELECT 'counters', clock_timestamp(), coalesce(jsonb_object_agg(sequencename, last_value), '{}')
                      FROM pg_sequences WHERE schemaname = 'public' AND last_value IS NOT NULL
                    ON CONFLICT (id) DO UPDATE SET at = excluded.at, counters = excluded.counters
                     WHERE "ServerClock".counters IS DISTINCT FROM excluded.counters""").update();
        } catch (RuntimeException e) {
            log.warn("The clock of the online copy was not written: {}", e.getMessage());
        }
    }

    public boolean readOnly() {
        return readOnly;
    }

    /** The moment up to which this copy is complete; empty on a main server and on a copy that never heard of it. */
    public Optional<Instant> dataAsOf() {
        if (!readOnly) {
            return Optional.empty();
        }
        return jdbc.sql("SELECT at FROM \"ServerClock\" WHERE id = 'clock'").query(Timestamp.class).optional()
                .map(Timestamp::toInstant);
    }

    Optional<Duration> age() {
        try {
            return dataAsOf().map(at -> Duration.between(at, Instant.now()));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }
}
