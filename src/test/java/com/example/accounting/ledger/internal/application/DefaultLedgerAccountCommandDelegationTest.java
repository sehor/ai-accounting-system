package com.example.accounting.ledger.internal.application;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.accounting.administration.PlatformAdminPolicy;
import com.example.accounting.identity.IdentityService;
import com.example.accounting.ledger.AccountingStandardCatalog;
import com.example.accounting.ledger.LedgerAccessService;
import com.example.accounting.ledger.LedgerRequests;
import com.example.accounting.ledger.LedgerRole;
import com.example.accounting.ledger.formula.StandardFormulaConverter;
import com.example.accounting.ledger.internal.port.AccountManagementRepository;
import com.example.accounting.ledger.internal.port.LedgerRepository;
import com.example.accounting.ledger.internal.port.ReportFormulaRepository;
import com.example.accounting.shared.accounting.DimensionCombinationStore;
import com.example.accounting.shared.audit.AuditSnapshotSerializer;
import com.example.accounting.shared.balance.BalanceProjectionService;
import com.example.accounting.shared.web.ApiProblemException;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Overwrite and Agent entry points have no standalone HTTP endpoints. */
class DefaultLedgerAccountCommandDelegationTest {
    private final LedgerRepository ledgers = mock(LedgerRepository.class);
    private final LedgerAccessService access = mock(LedgerAccessService.class);
    private final LedgerAccountCommands commands = mock(LedgerAccountCommands.class);
    private final LedgerPeriodCommands periodCommands = mock(LedgerPeriodCommands.class);
    private final LedgerDimensionCommands dimensionCommands = mock(LedgerDimensionCommands.class);
    private final UUID actor = UUID.randomUUID(), ledger = UUID.randomUUID(), account = UUID.randomUUID();

    private final DefaultLedgerService service = new DefaultLedgerService(
            ledgers, mock(AccountManagementRepository.class), access, mock(IdentityService.class),
            mock(AccountingStandardCatalog.class),
            mock(LocalSuperAgentPolicy.class), mock(PlatformAdminPolicy.class), mock(BalanceProjectionService.class),
            mock(DimensionCombinationStore.class), new AuditSnapshotSerializer(), mock(ReportFormulaRepository.class),
            new StandardFormulaConverter(), commands, periodCommands, dimensionCommands);

    @Test
    void overwriteRetainsAuthorizationLockAndRecheckBeforeDelegation() {
        when(access.requireMembership(actor, ledger)).thenReturn(LedgerRole.OWNER);
        var request = new LedgerRequests.AccountPatch(7L, null, "renamed", null, null,
                null, null, null, null, null, null, null);
        service.overwriteAccount(actor, ledger, account, request);
        var order = inOrder(access, ledgers, commands);
        order.verify(access).requireMembership(actor, ledger);
        order.verify(ledgers).lockLedger(ledger);
        order.verify(access).requireMembership(actor, ledger);
        order.verify(commands).overwriteAccount(actor, ledger, account, request);
        verify(commands, never()).updateAccount(any(), any(), any(), any());
    }

    @Test
    void aRoleRevokedWhileWaitingForTheLedgerLockCannotMutate() {
        when(access.requireMembership(actor, ledger)).thenReturn(LedgerRole.OWNER, LedgerRole.VIEWER);
        assertThatThrownBy(() -> service.deleteAccount(actor, ledger, account, 7))
                .isInstanceOfSatisfying(ApiProblemException.class, problem ->
                        org.assertj.core.api.Assertions.assertThat(problem.code()).isEqualTo("INSUFFICIENT_LEDGER_ROLE"));
        verify(ledgers).lockLedger(ledger);
        verify(commands, never()).deleteAccount(any(), any(), any(), org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    void agentMayUseOnlyTheAgentCommandAndStillTakesTheLedgerLock() {
        when(access.requireMembership(actor, ledger)).thenReturn(LedgerRole.AGENT);
        var request = new LedgerRequests.AccountCreate("9901", "Agent account", "ASSET.CASH", "CURRENT_ASSET", "DEBIT");
        service.ensureAgentAccount(actor, ledger, request);
        var order = inOrder(access, ledgers, commands);
        order.verify(access).requireMembership(actor, ledger);
        order.verify(ledgers).lockLedger(ledger);
        order.verify(access).requireMembership(actor, ledger);
        order.verify(commands).ensureAgentAccount(actor, ledger, request);
        verify(commands, never()).createAccount(any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"extend", "close", "reopen"})
    void periodCommandsRetainOwnerLockAndRecheck(String command) {
        when(access.requireMembership(actor, ledger)).thenReturn(LedgerRole.OWNER);
        var reason = new LedgerRequests.PeriodAction("verify");
        var extension = new LedgerRequests.PeriodExtension("2027-01");
        switch (command) {
            case "extend" -> service.extendPeriods(actor, ledger, extension);
            case "close" -> service.closePeriod(actor, ledger, account, reason);
            case "reopen" -> service.reopenPeriod(actor, ledger, account, reason);
            default -> throw new AssertionError(command);
        }
        var order = inOrder(access, ledgers, periodCommands);
        order.verify(access).requireMembership(actor, ledger);
        order.verify(ledgers).lockLedger(ledger);
        order.verify(access).requireMembership(actor, ledger);
        switch (command) {
            case "extend" -> order.verify(periodCommands).extendPeriods(actor, ledger, extension);
            case "close" -> order.verify(periodCommands).closePeriod(actor, ledger, account, reason);
            case "reopen" -> order.verify(periodCommands).reopenPeriod(actor, ledger, account, reason);
            default -> throw new AssertionError(command);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"type-create", "type-update", "value-create", "value-update"})
    void dimensionWritesRetainAuthorizationLockAndRecheck(String command) {
        when(access.requireMembership(actor, ledger)).thenReturn(LedgerRole.EDITOR);
        var createType = new LedgerRequests.DimensionTypeCreate("D", "Department", false);
        var updateType = new LedgerRequests.DimensionTypePatch(0L, "Department", null, null);
        var createValue = new LedgerRequests.DimensionValueCreate("A", "Team");
        var updateValue = new LedgerRequests.DimensionValuePatch(0L, "Team", null);
        switch (command) {
            case "type-create" -> service.createDimensionType(actor, ledger, createType);
            case "type-update" -> service.updateDimensionType(actor, ledger, account, updateType);
            case "value-create" -> service.createDimensionValue(actor, ledger, account, createValue);
            case "value-update" -> service.updateDimensionValue(actor, ledger, account, actor, updateValue);
            default -> throw new AssertionError(command);
        }
        var order = inOrder(access, ledgers, dimensionCommands);
        order.verify(access).requireMembership(actor, ledger);
        order.verify(ledgers).lockLedger(ledger);
        order.verify(access).requireMembership(actor, ledger);
        switch (command) {
            case "type-create" -> order.verify(dimensionCommands).createDimensionType(actor, ledger, createType);
            case "type-update" -> order.verify(dimensionCommands).updateDimensionType(actor, ledger, account, updateType);
            case "value-create" -> order.verify(dimensionCommands).createDimensionValue(actor, ledger, account, createValue);
            case "value-update" -> order.verify(dimensionCommands).updateDimensionValue(actor, ledger, account, actor, updateValue);
            default -> throw new AssertionError(command);
        }
    }
}
