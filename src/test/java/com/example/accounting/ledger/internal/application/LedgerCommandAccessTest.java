package com.example.accounting.ledger.internal.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.example.accounting.ledger.LedgerAccessService;
import com.example.accounting.ledger.LedgerRole;
import com.example.accounting.ledger.internal.port.LedgerRepository;
import com.example.accounting.shared.web.ApiProblemException;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

class LedgerCommandAccessTest {
    private final LedgerRepository ledgers = mock(LedgerRepository.class);
    private final LedgerAccessService membership = mock(LedgerAccessService.class);
    private final LedgerCommandAccess policy = new LedgerCommandAccess(ledgers, membership);
    private final UUID actor = UUID.randomUUID(), ledger = UUID.randomUUID();

    @Test
    void deniedInitialRoleDoesNotAcquireTheWriteLock() {
        when(membership.requireMembership(actor, ledger)).thenReturn(LedgerRole.VIEWER);
        assertThatThrownBy(() -> policy.requireCommandRole(actor, ledger, LedgerCommandAccess.WRITE_ROLES))
                .isInstanceOfSatisfying(ApiProblemException.class, problem -> {
                    assertThat(problem.status()).isEqualTo(403);
                    assertThat(problem.code()).isEqualTo("INSUFFICIENT_LEDGER_ROLE");
                    assertThat(problem.getMessage()).isEqualTo("The current user cannot perform this operation");
                });
        verifyNoInteractions(ledgers);
    }

    @Test
    void revocationAfterTheFirstCheckIsRejectedAfterLocking() {
        when(membership.requireMembership(actor, ledger)).thenReturn(LedgerRole.EDITOR, LedgerRole.VIEWER);
        assertThatThrownBy(() -> policy.requireCommandRole(actor, ledger, LedgerCommandAccess.WRITE_ROLES))
                .isInstanceOf(ApiProblemException.class);
        verify(ledgers).lockLedger(ledger);
        verify(membership, times(2)).requireMembership(actor, ledger);
    }

    @Test
    void readRoleCheckDoesNotTakeAWriteLock() {
        when(membership.requireMembership(actor, ledger)).thenReturn(LedgerRole.VIEWER);
        policy.requireRole(actor, ledger, Set.of(LedgerRole.VIEWER));
        verifyNoInteractions(ledgers);
    }

    @Test
    void membershipFailurePropagatesWithoutWrapping() {
        var denied = new ApiProblemException(403, "MEMBERSHIP_REQUIRED", "Denied", "test", false);
        when(membership.requireMembership(actor, ledger)).thenThrow(denied);
        assertThatThrownBy(() -> policy.requireCommandRole(actor, ledger, LedgerCommandAccess.WRITE_ROLES)).isSameAs(denied);
        verifyNoInteractions(ledgers);
    }

    @Test
    void writePolicyRequiresAnExistingTransactionAndKeepsTheOriginalAllowedRoles() throws Exception {
        assertThat(LedgerCommandAccess.WRITE_ROLES).containsExactlyInAnyOrder(LedgerRole.OWNER, LedgerRole.EDITOR);
        assertThat(LedgerCommandAccess.class.getMethod("requireCommandRole", UUID.class, UUID.class, Set.class)
                .getAnnotation(Transactional.class).propagation()).isEqualTo(Propagation.MANDATORY);
        assertThat(LedgerCommandAccess.class.getMethod("requireRole", UUID.class, UUID.class, Set.class)
                .getAnnotation(Transactional.class)).isNull();
    }
}
