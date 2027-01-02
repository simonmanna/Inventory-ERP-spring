package com.inventoryerp.kernel.jobs;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Every {@code @Scheduled} method, except on a read-only copy: there the main server has done the work already. */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "app.read-only", havingValue = "false", matchIfMissing = true)
public class SchedulingConfig {}
