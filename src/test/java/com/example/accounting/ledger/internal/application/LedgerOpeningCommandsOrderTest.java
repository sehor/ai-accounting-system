package com.example.accounting.ledger.internal.application;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.example.accounting.ledger.LedgerAccessService;
import com.example.accounting.ledger.LedgerRole;
import com.example.accounting.ledger.internal.port.AccountManagementRepository;
import com.example.accounting.ledger.internal.port.LedgerRepository;
import com.example.accounting.shared.accounting.DimensionCombinationStore;
import com.example.accounting.shared.audit.AuditSnapshotSerializer;
import com.example.accounting.shared.balance.BalanceProjectionService;
import com.example.accounting.shared.web.ApiProblemException;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class LedgerOpeningCommandsOrderTest {
    private final LedgerRepository ledgers = mock(LedgerRepository.class);
    private final LedgerAccessService access = mock(LedgerAccessService.class);
    private final UUID actor = UUID.randomUUID(), ledger = UUID.randomUUID();
    private final LedgerOpeningCommands commands = new LedgerOpeningCommands(ledgers, mock(AccountManagementRepository.class),
            new LedgerCommandAccess(ledgers, access), mock(BalanceProjectionService.class), mock(DimensionCombinationStore.class), new AuditSnapshotSerializer());

    @Test
    void replaceRetainsTheOriginalReasonValidationBeforeAuthorization() {
        assertThatThrownBy(() -> commands.replaceOpeningBalances(actor, ledger, List.of(), "x".repeat(1001)))
                .isInstanceOfSatisfying(ApiProblemException.class, problem ->
                        org.assertj.core.api.Assertions.assertThat(problem.code()).isEqualTo("OPENING_BALANCE_REASON_INVALID"));
        verifyNoInteractions(access, ledgers);
    }

    @Test
    void csvRetainsBothPermissionAndLedgerLockRechecks() {
        when(access.requireMembership(actor, ledger)).thenReturn(LedgerRole.EDITOR);
        when(ledgers.listOpeningBalances(ledger)).thenReturn(List.of());
        String header = "periodCode,accountCode,currency,dimensionKey,debitOriginal,creditOriginal,exchangeRate\n";
        commands.importOpeningBalances(actor, ledger, new ByteArrayInputStream(header.getBytes(StandardCharsets.UTF_8)));
        var sequence = java.util.stream.Stream.concat(mockingDetails(access).getInvocations().stream(),
                        mockingDetails(ledgers).getInvocations().stream())
                .sorted(java.util.Comparator.comparingInt(org.mockito.invocation.Invocation::getSequenceNumber))
                .map(invocation -> invocation.getMethod().getName())
                .filter(name -> name.equals("requireMembership") || name.equals("lockLedger")).toList();
        assertThat(sequence).containsExactly("requireMembership", "lockLedger", "requireMembership",
                "requireMembership", "lockLedger", "requireMembership");
    }
}
