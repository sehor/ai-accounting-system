package com.example.accounting.ledger.internal.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.accounting.ledger.LedgerRequests;
import com.example.accounting.ledger.LedgerResponses;
import com.example.accounting.ledger.PeriodCloseGuard;
import com.example.accounting.ledger.internal.port.LedgerRepository;
import com.example.accounting.shared.balance.BalanceProjectionService;
import com.example.accounting.shared.web.ApiProblemException;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

class LedgerPeriodCommandsGuardTest {
    private final LedgerRepository ledgers = mock(LedgerRepository.class);
    private final BalanceProjectionService projection = mock(BalanceProjectionService.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<PeriodCloseGuard> provider = mock(ObjectProvider.class);
    private final PeriodCloseGuard first = mock(PeriodCloseGuard.class), second = mock(PeriodCloseGuard.class);
    private final LedgerPeriodCommands commands = new LedgerPeriodCommands(ledgers, provider, projection);
    private final UUID actor = UUID.randomUUID(), ledger = UUID.randomUUID(), periodId = UUID.randomUUID();

    @BeforeEach
    void openFirstPeriod() {
        var period = new LedgerResponses.Period(periodId, ledger, "2026-01", LocalDate.of(2026, 1, 1),
                LocalDate.of(2026, 1, 31), "OPEN", false);
        when(ledgers.findPeriod(ledger, periodId)).thenReturn(Optional.of(period));
        when(ledgers.listPeriods(ledger)).thenReturn(List.of(period));
    }

    @Test
    void guardsStayOrderedAndDistinctWithTheirOriginalErrorCode() {
        when(provider.orderedStream()).thenReturn(Stream.of(first, second));
        when(first.blockers(actor, ledger, periodId)).thenReturn(List.of("FIRST_BLOCK: first"));
        when(second.blockers(actor, ledger, periodId)).thenReturn(List.of("FIRST_BLOCK: first", "SECOND_BLOCK: second"));
        assertThatThrownBy(() -> commands.closePeriod(actor, ledger, periodId, new LedgerRequests.PeriodAction("test")))
                .isInstanceOfSatisfying(ApiProblemException.class, problem -> {
                    assertThat(problem.code()).isEqualTo("FIRST_BLOCK");
                    assertThat(problem.getMessage()).isEqualTo("first; second");
                });
        var order = inOrder(projection, provider, first, second);
        order.verify(projection).requireReadyForClose(ledger, periodId);
        order.verify(provider).orderedStream();
        order.verify(first).blockers(actor, ledger, periodId);
        order.verify(second).blockers(actor, ledger, periodId);
        verify(ledgers, never()).updatePeriodStatus(any(), any(), anyString());
        verify(projection, never()).markFinalized(any(), any());
    }

    @Test
    void unreadyProjectionFailsBeforeResolvingGuardsOrWritingStatus() {
        var failure = new ApiProblemException(409, "BALANCE_PROJECTION_NOT_READY", "Not ready", "test", true);
        doThrow(failure).when(projection).requireReadyForClose(ledger, periodId);
        assertThatThrownBy(() -> commands.closePeriod(actor, ledger, periodId, new LedgerRequests.PeriodAction("test")))
                .isSameAs(failure);
        verify(provider, never()).orderedStream();
        verify(ledgers, never()).updatePeriodStatus(any(), any(), anyString());
    }
}
