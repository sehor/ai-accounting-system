package com.example.accounting.ledger.internal.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.accounting.ledger.AccountCodeRule;
import com.example.accounting.ledger.AccountingStandardCatalog;
import com.example.accounting.ledger.LedgerRequests;
import com.example.accounting.ledger.LedgerResponses;
import com.example.accounting.ledger.internal.port.AccountManagementRepository;
import com.example.accounting.ledger.internal.port.LedgerRepository;
import com.example.accounting.shared.audit.AuditSnapshotSerializer;
import com.example.accounting.shared.web.ApiProblemException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class LedgerAccountCommandsAgentTest {
    private final AccountManagementRepository accounts = mock(AccountManagementRepository.class);
    private final LedgerAccountCommands commands = new LedgerAccountCommands(accounts, mock(LedgerRepository.class),
            mock(AccountingStandardCatalog.class), new AuditSnapshotSerializer());
    private final UUID ledger = UUID.randomUUID(), actor = UUID.randomUUID(), parentId = UUID.randomUUID();
    private final LedgerRequests.AccountCreate request = new LedgerRequests.AccountCreate(
            "100101", "Agent account", "CURRENT_ASSET", "DEBIT", parentId, false, null, false, null, List.of());

    @Test
    void existingMatchingAccountIsIdempotentWithoutAnotherCreate() {
        var existing = account(UUID.randomUUID(), "100101", "Agent account", parentId, 2);
        when(accounts.findByCode(ledger, "100101")).thenReturn(Optional.of(existing));
        assertThat(commands.ensureAgentAccount(actor, ledger, request)).isSameAs(existing);
        verify(accounts, never()).createIfAbsent(any(), any(), anyString(), anyString(), anyString(), anyString(), any(), any(), anyInt());
    }

    @Test
    void existingDifferentAttributesRetainTheConflict() {
        when(accounts.findByCode(ledger, "100101"))
                .thenReturn(Optional.of(account(UUID.randomUUID(), "100101", "Different", parentId, 2)));
        assertThatThrownBy(() -> commands.ensureAgentAccount(actor, ledger, request))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        problem -> assertThat(problem.code()).isEqualTo("ACCOUNT_CODE_CONFLICT"));
    }

    @Test
    void aConcurrentCreatorIsReusedWithoutDuplicateDimensionsOrAudit() {
        var existing = account(UUID.randomUUID(), "100101", "Agent account", parentId, 2);
        var parent = account(parentId, "1001", "Cash", null, 1);
        when(accounts.findByCode(ledger, "100101")).thenReturn(Optional.empty(), Optional.of(existing));
        when(accounts.findByCode(ledger, "1001")).thenReturn(Optional.of(parent));
        when(accounts.find(ledger, parentId)).thenReturn(Optional.of(parent));
        when(accounts.codeRule(ledger)).thenReturn(new AccountCodeRule(2, 2, 2));
        when(accounts.activeCashFlowItem(ledger, null)).thenReturn(true);
        when(accounts.validDimensionTypes(ledger, List.of())).thenReturn(true);
        assertThat(commands.ensureAgentAccount(actor, ledger, request)).isSameAs(existing);
        verify(accounts).createIfAbsent(any(), org.mockito.ArgumentMatchers.eq(ledger),
                org.mockito.ArgumentMatchers.eq("100101"), org.mockito.ArgumentMatchers.eq("Agent account"),
                org.mockito.ArgumentMatchers.eq("CURRENT_ASSET"), org.mockito.ArgumentMatchers.eq("DEBIT"),
                org.mockito.ArgumentMatchers.eq("ASSET.CASH"), org.mockito.ArgumentMatchers.eq(parentId),
                org.mockito.ArgumentMatchers.eq(2));
        verify(accounts, never()).replaceDimensions(any(), any(), any());
        verify(accounts, never()).recordRevision(any(), any(), anyString(), any(), anyString(), anyString());
    }

    private LedgerResponses.Account account(UUID id, String code, String name, UUID parent, int level) {
        return new LedgerResponses.Account(id, ledger, code, name, "ASSET.CASH", "CURRENT_ASSET", "DEBIT",
                "ACTIVE", parent, level, true, false, false, false, false, 0L,
                false, null, false, null, List.of(), null, null);
    }
}
