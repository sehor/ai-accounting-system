package com.example.accounting.ledger.internal.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.accounting.ledger.AccountCodeRule;
import com.example.accounting.ledger.AccountExchangeService;
import com.example.accounting.ledger.LedgerBackupService;
import com.example.accounting.ledger.LedgerResponses;
import com.example.accounting.ledger.LedgerService;
import com.example.accounting.ledger.internal.application.AccountImportCommit.Mode;
import com.example.accounting.ledger.internal.application.AccountImportCommit.Settings;
import com.example.accounting.ledger.internal.port.AccountImportRepository;
import com.example.accounting.ledger.internal.port.AccountManagementRepository;
import com.example.accounting.shared.json.ApplicationJsonConfiguration;
import com.example.accounting.shared.web.ApiProblemException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

class AccountImportCommitTest {
    private final UUID actor = UUID.randomUUID(), ledger = UUID.randomUUID(), importId = UUID.randomUUID();
    private final LedgerService ledgers = mock(LedgerService.class);
    private final AccountManagementRepository accounts = mock(AccountManagementRepository.class);
    private final AccountImportRepository imports = mock(AccountImportRepository.class);
    private final LedgerBackupService backups = mock(LedgerBackupService.class);
    private final ObjectMapper mapper = ApplicationJsonConfiguration.newMapper();
    private final AccountImportCommit command = new AccountImportCommit(ledgers, accounts, imports, backups, mapper);

    AccountImportCommitTest() throws Exception {
        when(imports.commitRows(importId)).thenReturn(List.of(saved(values(), "CREATE", "[]")));
        when(accounts.codeRule(ledger)).thenReturn(AccountCodeRule.DEFAULT);
        when(ledgers.listAccounts(actor, ledger)).thenReturn(List.of());
        when(ledgers.listDimensionTypes(actor, ledger)).thenReturn(List.of());
        when(accounts.cashFlowItems(ledger)).thenReturn(List.of());
        when(accounts.appendAccounts(eq(ledger), any(), anyList(), anyList())).thenReturn(1);
    }

    @Test
    void appendNormalizesDefaultsAndMarksCountsAfterTheWrite() {
        command.commit(actor, ledger, importId, settings(Mode.APPEND));

        var order = inOrder(accounts, imports);
        order.verify(accounts).appendAccounts(eq(ledger), eq(AccountCodeRule.DEFAULT), argThat(rows ->
                rows.size() == 1 && rows.getFirst().status().equals("ACTIVE")
                        && rows.getFirst().unitName() == null && !rows.getFirst().quantityEnabled()
                        && rows.getFirst().standardAccountKey().equals("ASSET.TEST")), eq(List.of()));
        order.verify(imports).markCommitted(importId, ledger, 1, 0);
        verifyNoInteractions(backups);
    }

    @Test
    void convertsDimensionQuantityAndCashFlowSeeds() throws Exception {
        UUID dimensionId = UUID.randomUUID(), cashFlowId = UUID.randomUUID();
        var dimension = mock(LedgerResponses.DimensionType.class);
        when(dimension.id()).thenReturn(dimensionId);
        when(ledgers.createDimensionType(eq(actor), eq(ledger), any())).thenReturn(dimension);
        var flow = mock(LedgerResponses.CashFlowItem.class);
        when(flow.code()).thenReturn("FLOW");
        when(flow.id()).thenReturn(cashFlowId);
        when(accounts.cashFlowItems(ledger)).thenReturn(List.of(flow));
        var values = values();
        values.put("quantityEnabled", "true");
        values.put("unitName", "件");
        values.put("cashFlowRequired", "true");
        values.put("defaultCashFlowItemCode", "FLOW");
        values.put("dimensionTypes", "[{\"code\":\"PROJECT\",\"name\":\"Project\"}]");
        values.put("dimensionRequirements", "[{\"code\":\"PROJECT\",\"required\":true}]");
        when(imports.commitRows(importId)).thenReturn(List.of(saved(values, "CREATE", "[]")));

        command.commit(actor, ledger, importId, settings(Mode.APPEND));

        verify(ledgers).createDimensionType(eq(actor), eq(ledger), argThat(request ->
                request.code().equals("PROJECT") && !request.required()));
        verify(accounts).appendAccounts(eq(ledger), any(), argThat(rows -> rows.getFirst().quantityEnabled()
                && rows.getFirst().unitName().equals("件") && rows.getFirst().cashFlowRequired()
                && rows.getFirst().defaultCashFlowItemId().equals(cashFlowId)),
                argThat(bindings -> bindings.size() == 1 && bindings.getFirst().dimensionTypeId().equals(dimensionId)
                        && bindings.getFirst().required()));
    }

    @Test
    void readsFallbackRuleAfterDecodingSavedRows() {
        command.commit(actor, ledger, importId, new Settings(Mode.APPEND, null, null, null));

        var order = inOrder(imports, accounts, ledgers);
        order.verify(imports).commitRows(importId);
        order.verify(accounts).codeRule(ledger);
        order.verify(ledgers).listAccounts(actor, ledger);
    }

    @Test
    void rejectsUnsupportedUpdatesBeforeReadingFallbackRuleOrWriting() throws Exception {
        when(imports.commitRows(importId)).thenReturn(List.of(saved(values(), "UPDATE", "[]")));
        invalid("ACCOUNT_IMPORT_DECISION_UNSUPPORTED", new Settings(Mode.APPEND, null, null, null));
        verify(accounts, never()).codeRule(any());
    }

    @Test
    void rejectsUnresolvedRowsBeforeWriting() throws Exception {
        when(imports.commitRows(importId)).thenReturn(List.of(saved(values(), "CREATE", "[\"ERROR:INVALID_CODE\"]")));
        invalid("ACCOUNT_IMPORT_UNRESOLVED", settings(Mode.APPEND));
    }

    @Test
    void invalidSavedControlsFailBeforeBackupOrWrites() throws Exception {
        var values = values();
        values.put("dimensionTypes", "{");
        when(imports.commitRows(importId)).thenReturn(List.of(saved(values, "CREATE", "[]")));
        invalid("ACCOUNT_IMPORT_INVALID", settings(Mode.OVERWRITE));
        verify(accounts, never()).checkReconstructionEligibility(any());
    }

    @Test
    void skippedParentIsRejectedBeforeBackupOrWrites() throws Exception {
        var child = values();
        child.put("code", "100201");
        when(imports.commitRows(importId)).thenReturn(List.of(saved(values(), "SKIP", "[]"), saved(child, "CREATE", "[]")));
        invalid("ACCOUNT_IMPORT_PARENT_SKIPPED", settings(Mode.OVERWRITE));
    }

    @Test
    void bothCommitFacadeEntrypointsKeepTheWritableTransaction() throws Exception {
        var shortEntry = AccountExchangeService.class.getMethod("commit", UUID.class, UUID.class, UUID.class);
        var fullEntry = AccountExchangeService.class.getMethod("commit", UUID.class, UUID.class, UUID.class,
                AccountExchangeService.CommitRequest.class);
        for (var method : List.of(shortEntry, fullEntry)) {
            var transaction = method.getAnnotation(Transactional.class);
            assertThat(transaction).isNotNull();
            assertThat(transaction.readOnly()).isFalse();
            assertThat(transaction.propagation()).isEqualTo(Propagation.REQUIRED);
        }
    }

    private void invalid(String code, Settings settings) {
        assertThatThrownBy(() -> command.commit(actor, ledger, importId, settings))
                .isInstanceOfSatisfying(ApiProblemException.class, error -> assertThat(error.code()).isEqualTo(code));
        verifyNoInteractions(backups);
        verify(accounts, never()).appendAccounts(any(), any(), anyList(), anyList());
        verify(accounts, never()).reconstructAccounts(any(), any(), anyList(), anyList(), any());
        verify(imports, never()).markCommitted(any(), any(), anyInt(), anyInt());
    }

    private Settings settings(Mode mode) {
        return new Settings(mode, 2, 2, 2);
    }

    private Map<String, String> values() {
        return new HashMap<>(Map.of("code", "1002", "name", "Root", "category", "CURRENT_ASSET", "normalBalance", "DEBIT",
                "status", "", "standardAccountKey", "ASSET.TEST", "quantityEnabled", "false", "unitName", "",
                "cashFlowRequired", "false", "defaultCashFlowItemCode", ""));
    }

    private AccountImportRepository.CommitRow saved(Map<String, String> values, String action, String issues) throws Exception {
        return new AccountImportRepository.CommitRow(1, mapper.writeValueAsString(values), null, null, action, false, issues);
    }
}
