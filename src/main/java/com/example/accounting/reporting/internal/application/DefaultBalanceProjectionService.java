package com.example.accounting.reporting.internal.application;

import com.example.accounting.shared.balance.BalanceProjectionService;
import com.example.accounting.reporting.internal.persistence.BalanceProjectionException;
import com.example.accounting.reporting.internal.port.BalanceProjectionRepository;
import com.example.accounting.reporting.internal.port.BalanceRebuildRepository;
import com.example.accounting.shared.web.ApiProblemException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DefaultBalanceProjectionService implements BalanceProjectionService {

    private final BalanceProjectionRepository repository;
    private final BalanceRebuildRepository rebuilds;

    public DefaultBalanceProjectionService(BalanceProjectionRepository repository, BalanceRebuildRepository rebuilds) {
        this.repository = repository;
        this.rebuilds = rebuilds;
    }

    @Override
    @Transactional
    public void initializeRestoredLedger(UUID ledgerId, UUID actorId) {
        rebuilds.createJob(UUID.randomUUID(), ledgerId, null, null, "Initialize restored ledger projections", actorId);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void requireReadyForVoucherWrite(UUID ledgerId) {
        call(() -> repository.requireReadyForVoucherWrite(ledgerId));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void applyVoucher(VoucherEvent event) {
        call(() -> repository.applyVoucher(event));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void applyVoucherBatch(UUID ledgerId, Map<UUID, List<ScopeKey>> scopesByPeriod) {
        call(() -> repository.applyVoucherBatch(ledgerId, scopesByPeriod));
    }

    @Override
    @Transactional
    public void publishOpeningBalances(OpeningBalanceEvent event) {
        call(() -> repository.appendOpeningBalanceEvent(event));
    }

    @Override
    @Transactional
    public void requireOpenPeriod(UUID ledgerId, UUID periodId) {
        call(() -> repository.requireOpenPeriod(ledgerId, periodId));
    }

    @Override
    @Transactional
    public void requireReadyForClose(UUID ledgerId, UUID periodId) {
        call(() -> repository.requireReadyForClose(ledgerId, periodId));
    }

    @Override
    @Transactional
    public void markReopened(UUID ledgerId, UUID periodId) {
        call(() -> repository.markReopened(ledgerId, periodId));
    }

    @Override
    @Transactional
    public void markFinalized(UUID ledgerId, UUID periodId) {
        call(() -> repository.markFinalized(ledgerId, periodId));
    }

    @Override
    public ProjectionStatus status(UUID ledgerId, String periodCode) {
        return repository.status(ledgerId, periodCode);
    }

    private void call(Runnable operation) {
        try {
            operation.run();
        } catch (BalanceProjectionException exception) {
            throw new ApiProblemException(409, exception.code(), "Balance projection rejected", exception.getMessage(), false);
        }
    }
}
