package com.example.accounting.ledger.internal.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.accounting.ledger.LedgerRequests;
import com.example.accounting.ledger.LedgerResponses;
import com.example.accounting.ledger.internal.port.LedgerRepository;
import com.example.accounting.shared.audit.AuditSnapshotSerializer;
import com.example.accounting.shared.web.ApiProblemException;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class LedgerDimensionCommandsTest {
    private final LedgerRepository ledgers = mock(LedgerRepository.class);
    private final LedgerDimensionCommands commands = new LedgerDimensionCommands(ledgers, new AuditSnapshotSerializer());
    private final UUID actor = UUID.randomUUID(), ledger = UUID.randomUUID(), type = UUID.randomUUID(), value = UUID.randomUUID();

    @Test
    void creatingAValueRequiresAnActiveType() {
        assertThatThrownBy(() -> commands.createDimensionValue(actor, ledger, type, new LedgerRequests.DimensionValueCreate("A", "A")))
                .isInstanceOfSatisfying(ApiProblemException.class, problem -> assertThat(problem.code()).isEqualTo("DIMENSION_TYPE_NOT_FOUND"));
        verify(ledgers).activeDimensionTypeExists(ledger, type);
        verify(ledgers, never()).createDimensionValue(any(), any(), any(), anyString(), anyString());
    }

    @Test
    void updatingAnExistingValueDoesNotAddAnActiveTypeRequirement() {
        var before = new LedgerResponses.DimensionValue(value, ledger, type, "A", "Before", "ACTIVE", 7);
        var after = new LedgerResponses.DimensionValue(value, ledger, type, "A", "After", "ACTIVE", 8);
        when(ledgers.findDimensionValue(ledger, value)).thenReturn(Optional.of(before), Optional.of(after));
        when(ledgers.updateDimensionValue(ledger, type, value, "After", "ACTIVE", 7)).thenReturn(true);
        assertThat(commands.updateDimensionValue(actor, ledger, type, value, new LedgerRequests.DimensionValuePatch(7L, " After ", null)))
                .isSameAs(after);
        verify(ledgers, never()).activeDimensionTypeExists(any(), any());
    }
}
