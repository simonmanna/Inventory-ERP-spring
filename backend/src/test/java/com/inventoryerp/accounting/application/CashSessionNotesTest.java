package com.inventoryerp.accounting.application;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Wave D9: the notes of a shift when it is reconciled (the database lets a closed shift's notes only grow). */
class CashSessionNotesTest {

    @Test
    @DisplayName("no note keeps the stored notes; a first note is stored as given")
    void keepsOrStores() {
        assertThat(CashSessionService.reconcileNotes("Counted twice", null)).isEqualTo("Counted twice");
        assertThat(CashSessionService.reconcileNotes(null, null)).isNull();
        assertThat(CashSessionService.reconcileNotes(null, "Checked")).isEqualTo("Checked");
        assertThat(CashSessionService.reconcileNotes("", "Checked")).isEqualTo("Checked");
        assertThat(CashSessionService.reconcileNotes(null, "")).isEmpty();
    }

    @Test
    @DisplayName("a text that continues the stored notes replaces them, as in Nest")
    void continuationReplaces() {
        assertThat(CashSessionService.reconcileNotes("Morning float", "Morning float | reconciled"))
                .isEqualTo("Morning float | reconciled");
    }

    @Test
    @DisplayName("any other text is appended on a new line; a blank one changes nothing")
    void freshNoteIsAppended() {
        assertThat(CashSessionService.reconcileNotes("Counted by the cashier", "Checked by the manager"))
                .isEqualTo("Counted by the cashier\nChecked by the manager");
        assertThat(CashSessionService.reconcileNotes("Counted by the cashier", "  ")).isEqualTo("Counted by the cashier");
    }
}
