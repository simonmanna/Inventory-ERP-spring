package com.inventoryerp.decision.application;

import com.inventoryerp.kernel.modules.ModuleAccess;
import com.inventoryerp.kernel.tenancy.TenantContext;
import com.inventoryerp.kernel.tenancy.TenantContext.TenantStore;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * DC-JOB-2: takes one queued Decision Center job and runs it in its company's tenant scope. A job whose company lost
 * the module fails; a job whose lease was taken over writes nothing (DC-JOB-4).
 */
@Component
public class DcJobRunner {

    private static final Logger log = LoggerFactory.getLogger(DcJobRunner.class);

    private final DcJobs jobs;
    private final DcForecastService forecasts;
    private final DcIntelligenceService intelligence;
    private final DcAnalysisService analysis;
    private final ModuleAccess modules;

    DcJobRunner(DcJobs jobs, DcForecastService forecasts, DcIntelligenceService intelligence, DcAnalysisService analysis,
            ModuleAccess modules) {
        this.jobs = jobs;
        this.forecasts = forecasts;
        this.intelligence = intelligence;
        this.analysis = analysis;
        this.modules = modules;
    }

    /** Runs the oldest queued job; false when the queue is empty. */
    public boolean runOnce() {
        Optional<DcJobs.Claimed> claimed = jobs.claim();
        if (claimed.isEmpty()) {
            return false;
        }
        run(claimed.get());
        return true;
    }

    /** Runs a job already claimed. */
    public void run(DcJobs.Claimed job) {
        try {
            TenantContext.run(TenantStore.organization(job.organizationId()), () -> {
                if (!modules.allowed("decision")) {
                    throw new IllegalStateException("The Decision Center is not enabled for this company");
                }
                switch (job.kind()) {
                    case DcForecastService.KIND -> forecasts.execute(job);
                    case DcIntelligenceService.KIND -> intelligence.execute(job);
                    case DcAnalysisService.KIND -> analysis.execute(job);
                    default -> throw new IllegalStateException("Unknown job kind " + job.kind());
                }
            });
        } catch (DcJobs.LeaseLost lost) {
            log.warn("decision job {} lost its lease; its result was not written", job.id());
        } catch (RuntimeException err) {
            log.error("decision job {} failed", job.id(), err);
            jobs.fail(job.id(), job.token(), userMessage(job.id(), err));
        }
    }

    /** What the pages show: a rule's own message, otherwise a plain sentence; the details stay in the server log. */
    static String userMessage(String jobId, RuntimeException err) {
        if ((err instanceof com.inventoryerp.shared.web.ApiException || err instanceof IllegalArgumentException)
                && err.getMessage() != null) {
            return err.getMessage();
        }
        return "The run stopped on an unexpected error. It is recorded in the server log under job " + jobId + ".";
    }
}
