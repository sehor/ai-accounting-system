package com.example.accounting.reporting;

import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.accounting.reporting.internal.application.BalanceProjectionWorker;
import com.example.accounting.reporting.internal.port.BalanceProjectionRepository;
import com.example.accounting.reporting.internal.port.BalanceRebuildRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

class BalanceProjectionWorkerTest {
    private final BalanceProjectionRepository repository = mock(BalanceProjectionRepository.class);
    private final BalanceRebuildRepository rebuilds = mock(BalanceRebuildRepository.class);

    private BalanceProjectionWorker worker() {
        when(repository.projectionMetrics()).thenReturn(new BalanceProjectionRepository.ProjectionMetrics(0, null));
        return new BalanceProjectionWorker(repository, rebuilds, true, 2, 8, 1000, 10, false,
                new SimpleMeterRegistry());
    }

    @Test
    void drainsOnlyBoundedIndependentlyCommittedBatches() {
        when(repository.applyPendingBatchDetailed(2, false))
                .thenReturn(new BalanceProjectionRepository.BatchResult(true, 2, 8));
        worker().tick();
        verify(repository, times(8)).applyPendingBatchDetailed(2, false);
        verify(repository, never()).recordFailure();
    }

    @Test
    void stopsAtFirstIdleBatch() {
        when(repository.applyPendingBatchDetailed(2, false))
                .thenReturn(new BalanceProjectionRepository.BatchResult(true, 2, 8))
                .thenReturn(new BalanceProjectionRepository.BatchResult(false, 0, 0));
        worker().tick();
        verify(repository, times(2)).applyPendingBatchDetailed(2, false);
    }

    @Test
    void stopsDrainAndRecordsFailureAfterRolledBackBatch() {
        when(repository.applyPendingBatchDetailed(anyInt(), anyBoolean()))
                .thenThrow(new IllegalStateException("injected projection failure"));
        worker().tick();
        verify(repository, times(1)).applyPendingBatchDetailed(2, false);
        verify(repository).recordFailure();
    }

    @Test
    void givesExplicitRecoveryJobPriority() {
        when(rebuilds.processNextJob()).thenReturn(true);
        worker().tick();
        verify(repository, never()).applyPendingBatchDetailed(anyInt(), anyBoolean());
    }
}
