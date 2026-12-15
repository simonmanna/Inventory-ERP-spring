package com.inventoryerp.accounting.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.inventoryerp.kernel.audit.AuditService;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Transactional;

/** Accounting Wave D (D5): a manual draft is posted and audited in one transaction. */
class JournalEntryServiceTest {

    @Test
    @DisplayName("post: the audit row is written inside the posting transaction, not after it on its own")
    void postAuditsInTheTransaction() throws NoSuchMethodException {
        PostingService posting = mock(PostingService.class);
        AuditService audit = mock(AuditService.class);
        when(posting.postDraft("je-1")).thenReturn(Map.of("id", "je-1", "entryNumber", "JE-0001"));
        JournalEntryService service = new JournalEntryService(null, posting, null, null, audit);

        assertThat(service.post("je-1")).containsEntry("entryNumber", "JE-0001");

        // recordInTx needs the caller's transaction (MANDATORY) and fails the post when the row cannot be written
        verify(audit).recordInTx(any());
        verify(audit, never()).recordWithCommand(any());
        verify(audit, never()).record(any());
        assertThat(JournalEntryService.class.getMethod("post", String.class).isAnnotationPresent(Transactional.class))
                .as("post opens the transaction the audit row joins").isTrue();
    }
}
