package com.springclaw.service.memory.extraction;

import org.junit.jupiter.api.Test;
import org.springframework.core.task.SyncTaskExecutor;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MemoryExtractionTriggerTest {

    @Test
    void disabledTriggerDoesNotInvokeExtractionService() {
        TerminalMemoryExtractionService service = mock(TerminalMemoryExtractionService.class);
        MemoryExtractionTrigger trigger = new MemoryExtractionTrigger(
                service,
                new SyncTaskExecutor(),
                false
        );

        trigger.afterTerminalPersistence("run-1", "alice");

        verify(service, never()).extractTerminalRun("run-1", "alice");
    }

    @Test
    void enabledTriggerRunsExtractionAsSubmittedWork() {
        TerminalMemoryExtractionService service = mock(TerminalMemoryExtractionService.class);
        MemoryExtractionTrigger trigger = new MemoryExtractionTrigger(
                service,
                new SyncTaskExecutor(),
                true
        );

        trigger.afterTerminalPersistence("run-1", "alice");

        verify(service).extractTerminalRun("run-1", "alice");
    }

    @Test
    void extractionFailureDoesNotPropagateToTerminalPersistence() {
        TerminalMemoryExtractionService service = mock(TerminalMemoryExtractionService.class);
        when(service.extractTerminalRun("run-1", "alice"))
                .thenThrow(new IllegalStateException("store unavailable"));
        MemoryExtractionTrigger trigger = new MemoryExtractionTrigger(
                service,
                new SyncTaskExecutor(),
                true
        );

        assertThatCode(() -> trigger.afterTerminalPersistence("run-1", "alice"))
                .doesNotThrowAnyException();
    }
}
