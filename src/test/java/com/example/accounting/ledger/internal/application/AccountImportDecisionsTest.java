package com.example.accounting.ledger.internal.application;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.accounting.ledger.LedgerResponses;
import com.example.accounting.ledger.AccountExchangeService;
import com.example.accounting.ledger.LedgerService;
import com.example.accounting.ledger.internal.application.AccountImportDecisions.Decision;
import com.example.accounting.ledger.internal.application.AccountImportDecisions.RowDecision;
import com.example.accounting.ledger.internal.port.AccountImportRepository;
import com.example.accounting.shared.web.ApiProblemException;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

class AccountImportDecisionsTest {
    private final UUID actor = UUID.randomUUID(), ledger = UUID.randomUUID(), importId = UUID.randomUUID();
    private final LedgerService ledgers = mock(LedgerService.class);
    private final AccountImportRepository imports = mock(AccountImportRepository.class);
    private final AccountImportDecisions commands = new AccountImportDecisions(ledgers, imports);

    AccountImportDecisionsTest() {
        when(imports.decide(any(), anyInt(), any(), any(), any())).thenReturn(1);
        when(imports.previewRows(importId)).thenReturn(List.of(
                new AccountImportRepository.PreviewRow(1, "{}", "{}", "100201", null, null, "CREATE", false, null, "[]"),
                new AccountImportRepository.PreviewRow(2, "{}", "{}", "100202", null, null, "CREATE", false, null, "[]")));
    }

    @Test
    void defaultsToCreateAndDiscardsTargetsForNonMapActions() {
        commands.decide(actor, ledger, importId, 1, new Decision(null, UUID.randomUUID(), null));
        verify(imports).decide(importId, 1, "CREATE", null, null);
        verifyNoInteractions(ledgers);
    }

    @Test
    void normalizesActionCase() {
        commands.decide(actor, ledger, importId, 1, new Decision("skip", UUID.randomUUID(), null));
        verify(imports).decide(importId, 1, "SKIP", null, null);
    }

    @Test
    void mapsTargetVersionBeforeCheckingOriginalCode() {
        UUID target = UUID.randomUUID();
        var account = mock(LedgerResponses.Account.class);
        when(account.version()).thenReturn(7L);
        when(ledgers.findAccount(actor, ledger, target)).thenReturn(account);

        commands.decide(actor, ledger, importId, 1, new Decision("map", target, "100201"));

        var order = inOrder(ledgers, imports);
        order.verify(ledgers).findAccount(actor, ledger, target);
        order.verify(imports).previewRows(importId);
        order.verify(imports).decide(importId, 1, "MAP", target, 7L);
    }

    @Test
    void nullMapTargetKeepsExistingDecisionSemantics() {
        commands.decide(actor, ledger, importId, 1, new Decision("MAP", null, null));
        verify(imports).decide(importId, 1, "MAP", null, null);
        verifyNoInteractions(ledgers);
    }

    @Test
    void rejectsUnsupportedUpdatesBeforeWriting() {
        invalid(() -> commands.decide(actor, ledger, importId, 1, new Decision("UPDATE", null, null)),
                "ACCOUNT_IMPORT_DECISION_UNSUPPORTED");
    }

    @Test
    void rejectsChangedAccountCodeBeforeWriting() {
        invalid(() -> commands.decide(actor, ledger, importId, 1, new Decision("CREATE", null, "9999")),
                "ACCOUNT_IMPORT_CODE_IMMUTABLE");
    }

    @Test
    void missingRowKeepsExistingNotFoundError() {
        when(imports.decide(importId, 99, "CREATE", null, null)).thenReturn(0);
        assertThatThrownBy(() -> commands.decide(actor, ledger, importId, 99, new Decision("CREATE", null, null)))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        error -> assertThat(error.code()).isEqualTo("ACCOUNT_IMPORT_ROW_NOT_FOUND"));
    }

    @Test
    void missingTargetFailurePropagatesWithoutWriting() {
        UUID target = UUID.randomUUID();
        var failure = new ApiProblemException(404, "ACCOUNT_NOT_FOUND", "Not found", "Missing account", false);
        when(ledgers.findAccount(actor, ledger, target)).thenThrow(failure);

        assertThatThrownBy(() -> commands.decide(actor, ledger, importId, 1, new Decision("MAP", target, null)))
                .isSameAs(failure);
        verify(imports, never()).decide(any(), anyInt(), any(), any(), any());
    }

    @Test
    void requiresSingleDecision() {
        invalid(() -> commands.decide(actor, ledger, importId, 1, null), "ACCOUNT_IMPORT_DECISION_INVALID");
    }

    @Test
    void requiresBatchDecisionsBeforeReadingRows() {
        invalid(() -> commands.decideAll(actor, ledger, importId, null), "ACCOUNT_IMPORT_DECISIONS_REQUIRED");
        invalid(() -> commands.decideAll(actor, ledger, importId, List.of()), "ACCOUNT_IMPORT_DECISIONS_REQUIRED");
        verify(imports, never()).previewRows(any());
    }

    @Test
    void duplicateBatchRowsAreRejectedBeforeReadingRows() {
        invalid(() -> commands.decideAll(actor, ledger, importId, List.of(row(1), row(1))),
                "ACCOUNT_IMPORT_DECISION_INVALID");
        verify(imports, never()).previewRows(any());
    }

    @Test
    void nullBatchRowIsRejectedBeforeReadingRows() {
        invalid(() -> commands.decideAll(actor, ledger, importId, Arrays.asList((RowDecision) null)),
                "ACCOUNT_IMPORT_DECISION_INVALID");
        verify(imports, never()).previewRows(any());
    }

    @Test
    void batchMustReferenceExistingRows() {
        invalid(() -> commands.decideAll(actor, ledger, importId, List.of(row(1), row(99))),
                "ACCOUNT_IMPORT_ROW_NOT_FOUND");
    }

    @Test
    void batchMustCoverAllRowsBeforeWriting() {
        invalid(() -> commands.decideAll(actor, ledger, importId, List.of(row(1))),
                "ACCOUNT_IMPORT_DECISIONS_INCOMPLETE");
    }

    @Test
    void completeBatchAppliesDecisionsInRequestOrder() {
        commands.decideAll(actor, ledger, importId, List.of(row(2), row(1)));
        var order = inOrder(imports);
        order.verify(imports).previewRows(importId);
        order.verify(imports).decide(importId, 2, "CREATE", null, null);
        order.verify(imports).decide(importId, 1, "CREATE", null, null);
    }

    @Test
    void singleAndBatchFacadeKeepTheWritableTransaction() throws Exception {
        var single = AccountExchangeService.class.getMethod("decide", UUID.class, UUID.class, UUID.class,
                int.class, AccountExchangeService.Decision.class);
        var batch = AccountExchangeService.class.getMethod("decideAll", UUID.class, UUID.class, UUID.class, List.class);
        for (var method : List.of(single, batch)) {
            var transaction = method.getAnnotation(Transactional.class);
            assertThat(transaction).isNotNull();
            assertThat(transaction.readOnly()).isFalse();
            assertThat(transaction.propagation()).isEqualTo(Propagation.REQUIRED);
        }
    }

    private RowDecision row(int number) {
        return new RowDecision(number, new Decision("CREATE", null, null));
    }

    private void invalid(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String code) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiProblemException.class,
                error -> assertThat(error.code()).isEqualTo(code));
        verify(imports, never()).decide(any(), anyInt(), any(), any(), any());
    }
}
