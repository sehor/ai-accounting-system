package com.example.accounting.shared.balance;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Shared boundary used by accounting write flows and reporting projection adapters. */
public interface BalanceProjectionService {

    /** Enqueues a full initialization in the caller's restore transaction, including closed periods. */
    void initializeRestoredLedger(UUID ledgerId, UUID actorId);

    /** Fails unless the ledger has no active rebuild job and every period projection is ready. */
    void requireReadyForVoucherWrite(UUID ledgerId);

    /** Recomputes affected balances in the caller's voucher transaction. */
    void applyVoucher(VoucherEvent event);

    /** Recomputes affected balances once for a batch of vouchers in the caller's transaction. */
    void applyVoucherBatch(UUID ledgerId, Map<UUID, List<ScopeKey>> scopesByPeriod);

    void publishOpeningBalances(OpeningBalanceEvent event);

    void requireOpenPeriod(UUID ledgerId, UUID periodId);

    /** Fails immediately unless the projection is caught up and reconciles to the facts. */
    void requireReadyForClose(UUID ledgerId, UUID periodId);

    /** Clears the finalized marker when a closed period is reopened. */
    void markReopened(UUID ledgerId, UUID periodId);

    /** Marks both account and auxiliary snapshots finalized after the period status change succeeds. */
    void markFinalized(UUID ledgerId, UUID periodId);

    ProjectionStatus status(UUID ledgerId, String periodCode);

    record VoucherEvent(UUID ledgerId, UUID periodId, UUID voucherId, long version,
                        EventType type, List<Entry> entries, List<ScopeKey> scope) {
        public VoucherEvent {
            entries = List.copyOf(entries);
            scope = List.copyOf(scope);
            if (scope.isEmpty()) {
                throw new IllegalArgumentException("Voucher projection scope must include old and new keys");
            }
        }
    }

    /** Immutable union of the pre-write and post-write keys, captured in the voucher transaction. */
    record ScopeKey(UUID accountId, UUID combinationId, String currency) {
        public ScopeKey {
            java.util.Objects.requireNonNull(accountId);
            java.util.Objects.requireNonNull(combinationId);
            java.util.Objects.requireNonNull(currency);
        }
    }

    record OpeningBalanceEvent(UUID ledgerId, UUID periodId, UUID aggregateId, long version,
                               List<Entry> entries) {
    }

    record Entry(UUID accountId, BigDecimal openingDebit, BigDecimal openingCredit,
                 BigDecimal periodDebit, BigDecimal periodCredit) {
    }

    enum EventType {
        POST, UPDATE
    }

    record ProjectionStatus(String status, long lastEnqueuedEventId, long lastAppliedEventId,
                            OffsetDateTime lastEnqueuedAt, OffsetDateTime projectedAt) {

        public boolean fresh() {
            return "READY".equals(status()) && lastEnqueuedEventId() == lastAppliedEventId();
        }
    }
}
