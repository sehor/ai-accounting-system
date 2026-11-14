package com.example.accounting.ledger.internal.application;

import com.example.accounting.ledger.LedgerAccessService;
import com.example.accounting.ledger.LedgerRole;
import com.example.accounting.ledger.internal.port.LedgerRepository;
import com.example.accounting.shared.web.ApiProblemException;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Shared ledger policy; membership is read again after acquiring the use case's ledger lock. */
@Component
public class LedgerCommandAccess {
    static final Set<LedgerRole> WRITE_ROLES = Set.of(LedgerRole.OWNER, LedgerRole.EDITOR);

    private final LedgerRepository ledgers;
    private final LedgerAccessService membership;

    public LedgerCommandAccess(LedgerRepository ledgers, LedgerAccessService membership) {
        this.ledgers = ledgers;
        this.membership = membership;
    }

    public void requireRole(UUID actorId, UUID ledgerId, Set<LedgerRole> roles) {
        if (!roles.contains(membership.requireMembership(actorId, ledgerId))) {
            throw new ApiProblemException(403, "INSUFFICIENT_LEDGER_ROLE", "Insufficient ledger role",
                    "The current user cannot perform this operation", false);
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void requireCommandRole(UUID actorId, UUID ledgerId, Set<LedgerRole> roles) {
        requireRole(actorId, ledgerId, roles);
        ledgers.lockLedger(ledgerId);
        requireRole(actorId, ledgerId, roles);
    }
}
