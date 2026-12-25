package com.inventoryerp.performance.web;

import com.inventoryerp.kernel.modules.RequiresModule;
import com.inventoryerp.performance.application.PerfScorecardService;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * One scorecard. Every signed-in person may ask, because the approver named by the rules needs no permission (SEC-1); who
 * may not open it gets 404 (SEC-3).
 */
@RestController
@RequestMapping("/performance/scorecards/{id}")
@RequiresModule("performance")
@ConditionalOnProperty(name = "app.modules.performance", havingValue = "true")
public class PerfScorecardViewController {

    private final PerfScorecardService scorecards;

    public PerfScorecardViewController(PerfScorecardService scorecards) {
        this.scorecards = scorecards;
    }

    @GetMapping
    public Map<String, Object> get(@PathVariable String id) {
        return scorecards.get(id);
    }

    @GetMapping("/pdf")
    public ResponseEntity<byte[]> pdf(@PathVariable String id) {
        PerfScorecardService.Pdf pdf = scorecards.pdf(id);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF).header(HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename=\"" + pdf.filename() + "\"").body(pdf.content());
    }

    /** The figures of each day, for the charts. */
    @GetMapping("/progress")
    public Map<String, Object> progress(@PathVariable String id) {
        return scorecards.progress(id);
    }
}
