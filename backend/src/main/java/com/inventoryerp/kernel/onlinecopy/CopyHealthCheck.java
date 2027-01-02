package com.inventoryerp.kernel.onlinecopy;

import com.inventoryerp.kernel.health.AdvisoryHealthCheck;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** {@code advisory.copy} of {@code /health/ready}, on a read-only copy only. */
@Component
@ConditionalOnProperty(name = "app.read-only", havingValue = "true")
public class CopyHealthCheck implements AdvisoryHealthCheck {

    private final ServerClock clock;

    public CopyHealthCheck(ServerClock clock) {
        this.clock = clock;
    }

    @Override
    public String name() {
        return "copy";
    }

    @Override
    public String problems() {
        Duration age = clock.age().orElse(null);
        if (age == null) {
            return "The main server has never sent its clock";
        }
        return age.compareTo(ServerClock.BEHIND) > 0 ? "The newest data is " + age.toMinutes() + " minutes old" : null;
    }
}
