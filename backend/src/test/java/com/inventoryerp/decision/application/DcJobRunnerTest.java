package com.inventoryerp.decision.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.inventoryerp.shared.web.ApiException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class DcJobRunnerTest {

    @Test
    @DisplayName("A failed job shows a rule's own message, never a Java exception text")
    void userMessage() {
        assertThat(DcJobRunner.userMessage("j1", ApiException.badRequest("Choose at least one lever")))
                .isEqualTo("Choose at least one lever");
        assertThat(DcJobRunner.userMessage("j1", new IllegalArgumentException("draws must be between 100 and 20000")))
                .isEqualTo("draws must be between 100 and 20000");
        assertThat(DcJobRunner.userMessage("j1", new ClassCastException("class java.time.LocalDate cannot be cast")))
                .isEqualTo("The run stopped on an unexpected error. It is recorded in the server log under job j1.");
    }
}
