package com.example.accounting.reporting.internal.persistence;

import com.example.accounting.shared.balance.BalanceProjectionService;
import com.example.accounting.reporting.ReportResponses;
import com.example.accounting.reporting.PeriodRange;
import com.example.accounting.reporting.internal.port.BalanceProjectionRepository;
import java.math.BigDecimal;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class JdbcBalanceProjectionRepository implements BalanceProjectionRepository {

    private static final Logger LOGGER = LoggerFactory.getLogger(JdbcBalanceProjectionRepository.class);
    private static final int FULL_REBUILD_MIN_DISTINCT_ACCOUNTS = 40;
    private static final int FULL_REBUILD_MIN_SCOPE_KEYS = 60;
    private static final long FULL_REBUILD_MIN_ACCOUNT_PERIOD_WORK = 400L;

    private final JdbcTemplate jdbc;
    private final BalanceSnapshotRebuilder snapshots;
    private final LocalBalanceSnapshotRebuilder localSnapshots;
    private final ThreadLocal<UUID> attemptedLedger = new ThreadLocal<>();
    private final ThreadLocal<Boolean> recoveryNeeded = new ThreadLocal<>();

    public JdbcBalanceProjectionRepository(JdbcTemplate jdbc, BalanceSnapshotRebuilder snapshots,
                                          LocalBalanceSnapshotRebuilder localSnapshots) {
        this.jdbc = jdbc;
        this.snapshots = snapshots;
        this.localSnapshots = localSnapshots;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void requireReadyForVoucherWrite(UUID ledgerId) {
        jdbc.queryForObject("select id from ledger where id = ? for no key update", UUID.class, ledgerId);
        ActiveRebuildJob activeRebuild = jdbc.query("""
                select id, status, period_from, period_to
                from balance_rebuild_job
                where ledger_id = ? and status in ('QUEUED', 'RUNNING')
                order by created_at, id
                limit 1
                """, rs -> rs.next() ? new ActiveRebuildJob(
                rs.getObject("id", UUID.class),
                rs.getString("status"),
                rs.getString("period_from"),
                rs.getString("period_to")) : null, ledgerId);
        if (activeRebuild != null) {
            String range = activeRebuild.periodFrom() == null
                    ? "all periods"
                    : activeRebuild.periodFrom() + ".." + activeRebuild.periodTo();
            throw new BalanceProjectionException("BALANCE_PROJECTION_REBUILDING",
                    "Balance rebuild job " + activeRebuild.id() + " (" + activeRebuild.status()
                            + ", " + range + ") is active; wait for it to finish before modifying vouchers");
        }
        UnhealthyPeriod unhealthy = jdbc.query("""
                select p.period_code, s.status, s.local_scope_ready, s.last_error_code, s.last_error_message
                from accounting_period p
                left join balance_projection_state s
                  on s.ledger_id = p.ledger_id and s.period_id = p.id
                where p.ledger_id = ?
                  and (s.period_id is null
                       or s.status <> 'READY'
                       or not s.local_scope_ready)
                order by p.period_code
                limit 1
                """, rs -> rs.next() ? new UnhealthyPeriod(
                rs.getString("period_code"),
                rs.getString("status"),
                rs.getObject("local_scope_ready", Boolean.class),
                rs.getString("last_error_code"),
                rs.getString("last_error_message")) : null, ledgerId);
        if (unhealthy == null) {
            return;
        }
        if (unhealthy.status() == null) {
            throw new BalanceProjectionException("BALANCE_PROJECTION_NOT_READY",
                    "Balance projection is not initialized for period " + unhealthy.periodCode());
        }
        if ("REBUILDING".equals(unhealthy.status())) {
            throw new BalanceProjectionException("BALANCE_PROJECTION_REBUILDING",
                    "Balance projection is rebuilding for period " + unhealthy.periodCode());
        }
        if ("FAILED".equals(unhealthy.status())) {
            StringBuilder detail = new StringBuilder("Balance projection failed for period ")
                    .append(unhealthy.periodCode());
            if (unhealthy.errorCode() != null && !unhealthy.errorCode().isBlank()) {
                detail.append(" [").append(unhealthy.errorCode()).append("]");
            }
            if (unhealthy.errorMessage() != null && !unhealthy.errorMessage().isBlank()) {
                detail.append(": ").append(unhealthy.errorMessage());
            }
            detail.append("; run a balance rebuild before modifying vouchers");
            throw new BalanceProjectionException("BALANCE_PROJECTION_FAILED", detail.toString());
        }
        if (Boolean.FALSE.equals(unhealthy.localScopeReady())) {
            throw new BalanceProjectionException("BALANCE_PROJECTION_RECOVERY_REQUIRED",
                    "Period " + unhealthy.periodCode()
                            + " requires an explicit balance rebuild before modifying vouchers");
        }
        throw new BalanceProjectionException("BALANCE_PROJECTION_NOT_READY",
                "Balance projection for period " + unhealthy.periodCode() + " is " + unhealthy.status());
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void applyVoucher(BalanceProjectionService.VoucherEvent event) {
        requireOpenPeriod(event.ledgerId(), event.periodId());
        applyVoucherBatch(event.ledgerId(), Map.of(event.periodId(), event.scope()));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void applyVoucherBatch(UUID ledgerId, Map<UUID, List<BalanceProjectionService.ScopeKey>> scopesByPeriod) {
        requireReadyForVoucherWrite(ledgerId);
        if (scopesByPeriod == null || scopesByPeriod.isEmpty()) {
            return;
        }
        Map<UUID, List<BalanceProjectionService.ScopeKey>> nonEmptyScopes = new LinkedHashMap<>();
        for (Map.Entry<UUID, List<BalanceProjectionService.ScopeKey>> entry : scopesByPeriod.entrySet()) {
            if (entry.getValue() != null && !entry.getValue().isEmpty()) {
                nonEmptyScopes.put(entry.getKey(), entry.getValue().stream().distinct().toList());
            }
        }
        if (nonEmptyScopes.isEmpty()) {
            return;
        }
        List<PeriodSummary> periods = jdbc.query("""
                select id, period_code
                from accounting_period
                where ledger_id = ?
                order by period_code
                """, (rs, row) -> new PeriodSummary(rs.getObject("id", UUID.class), rs.getString("period_code")),
                ledgerId);
        int earliestIndex = -1;
        for (int i = 0; i < periods.size(); i++) {
            if (nonEmptyScopes.containsKey(periods.get(i).id())) {
                earliestIndex = i;
                break;
            }
        }
        if (earliestIndex < 0) {
            throw new BalanceProjectionException("BALANCE_PROJECTION_PERIOD_NOT_FOUND",
                    "The affected accounting period does not belong to this ledger");
        }
        List<PeriodSummary> affectedPeriods = periods.subList(earliestIndex, periods.size());
        UUID earliestPeriodId = affectedPeriods.getFirst().id();
        String earliestPeriodCode = affectedPeriods.getFirst().periodCode();
        String lastPeriodCode = affectedPeriods.getLast().periodCode();

        boolean hasPendingQueue = Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists (
                    select 1 from balance_projection_state
                    where ledger_id = ?
                      and coalesce(last_applied_event_id, 0) < coalesce(last_enqueued_event_id, 0))
                """, Boolean.class, ledgerId));
        if (hasPendingQueue) {
            LockedApplyOutcome pendingOutcome = applyLockedLedgerInternal(ledgerId, Integer.MAX_VALUE, false);
            if (pendingOutcome.fullRebuild()
                    && pendingOutcome.rebuiltFromPeriodCode() != null
                    && pendingOutcome.rebuiltThroughPeriodCode() != null
                    && pendingOutcome.rebuiltFromPeriodCode().compareTo(earliestPeriodCode) <= 0
                    && pendingOutcome.rebuiltThroughPeriodCode().compareTo(lastPeriodCode) >= 0) {
                return;
            }
        }

        Set<UUID> distinctAccounts = new HashSet<>();
        Set<BalanceProjectionService.ScopeKey> distinctKeys = new HashSet<>();
        for (List<BalanceProjectionService.ScopeKey> keys : nonEmptyScopes.values()) {
            for (BalanceProjectionService.ScopeKey key : keys) {
                distinctAccounts.add(key.accountId());
                distinctKeys.add(key);
            }
        }
        boolean useFullRangeRebuild = distinctAccounts.size() >= FULL_REBUILD_MIN_DISTINCT_ACCOUNTS
                || distinctKeys.size() >= FULL_REBUILD_MIN_SCOPE_KEYS
                || (long) distinctAccounts.size() * affectedPeriods.size() >= FULL_REBUILD_MIN_ACCOUNT_PERIOD_WORK;

        long startNanos = System.nanoTime();
        if (useFullRangeRebuild) {
            UUID lastPeriodId = affectedPeriods.getLast().id();
            snapshots.rebuildFromWithStats(ledgerId, earliestPeriodId, lastPeriodId);
        } else {
            LinkedHashSet<BalanceProjectionService.ScopeKey> cumulativeScope = new LinkedHashSet<>();
            for (PeriodSummary period : affectedPeriods) {
                List<BalanceProjectionService.ScopeKey> periodKeys = nonEmptyScopes.get(period.id());
                if (periodKeys != null) {
                    cumulativeScope.addAll(periodKeys);
                }
                if (!cumulativeScope.isEmpty()) {
                    localSnapshots.rebuildWithScope(ledgerId, period.id(), List.copyOf(cumulativeScope));
                }
            }
        }
        jdbc.update("""
                update balance_projection_state s
                set projected_at = now(), updated_at = now()
                from accounting_period p
                where s.ledger_id = ? and p.ledger_id = s.ledger_id and p.id = s.period_id
                  and p.period_code >= ?
                """, ledgerId, earliestPeriodCode);
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
        if (useFullRangeRebuild || nonEmptyScopes.size() > 1 || distinctKeys.size() > 4) {
            LOGGER.info("Balance batch recompute completed: ledgerId={}, mode={}, from={}, periods={}, accounts={}, keys={}, elapsedMs={}",
                    ledgerId, useFullRangeRebuild ? "FULL_RANGE" : "LOCAL_SCOPE", earliestPeriodCode,
                    affectedPeriods.size(), distinctAccounts.size(), distinctKeys.size(), elapsedMs);
        }
    }

    @Override
    public void appendOpeningBalanceEvent(BalanceProjectionService.OpeningBalanceEvent event) {
        requireOpenPeriod(event.ledgerId(), event.periodId());
        append(event.ledgerId(), event.periodId(), "OPENING_BALANCE", event.aggregateId(), event.version(),
                "OPENING_CONFIRM", event.entries(), null);
    }

    @Override
    public void requireOpenPeriod(UUID ledgerId, UUID periodId) {
        jdbc.queryForObject("select id from ledger where id = ? for no key update", UUID.class, ledgerId);
        String status = jdbc.query("""
                select status from accounting_period
                where ledger_id = ? and id = ?
                for update
                """, rs -> rs.next() ? rs.getString("status") : null, ledgerId, periodId);
        if (!"OPEN".equals(status)) {
            throw new BalanceProjectionException("ACCOUNTING_PERIOD_CLOSED",
                    "The accounting period must be open before the balance can change");
        }
    }

    @Override
    public void requireReadyForClose(UUID ledgerId, UUID periodId) {
        jdbc.queryForObject("select id from ledger where id = ? for no key update", UUID.class, ledgerId);
        String periodStatus = jdbc.query("""
                select status from accounting_period
                where ledger_id = ? and id = ? for update
                """, rs -> rs.next() ? rs.getString(1) : null, ledgerId, periodId);
        if (!"OPEN".equals(periodStatus)) {
            throw new BalanceProjectionException("PERIOD_STATE_INVALID",
                    "The accounting period must be open before it can be closed");
        }
        ProjectionRow state = jdbc.query("""
                select status, coalesce(last_enqueued_event_id, 0) enqueued,
                    coalesce(last_applied_event_id, 0) applied
                from balance_projection_state where ledger_id = ? and period_id = ?
                """, rs -> rs.next() ? new ProjectionRow(rs.getString("status"),
                rs.getLong("enqueued"), rs.getLong("applied"), null, null) : null,
                ledgerId, periodId);
        if (state == null && Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists (
                    select 1 from voucher where ledger_id = ? and period_id = ? and status = 'POSTED'
                    union all
                    select 1 from opening_balance where ledger_id = ? and period_id = ? and confirmed
                )
                """, Boolean.class, ledgerId, periodId, ledgerId, periodId))) {
            throw new BalanceProjectionException("BALANCE_PROJECTION_NOT_READY",
                    "The balance projection has not been initialized for this period");
        }
        if (state != null && (!"READY".equals(state.status()) || state.enqueued() != state.applied())) {
            throw new BalanceProjectionException("BALANCE_PROJECTION_NOT_READY",
                    "The balance projection has pending or failed events");
        }
        long differences = jdbc.queryForObject("""
                with period_info as (
                    select p.period_code,
                        lag(p.id) over (order by p.period_code) previous_period_id,
                        row_number() over (order by p.period_code) period_number
                    from accounting_period p where p.ledger_id = ?
                ), selected as (
                    select * from period_info where period_code = (
                        select period_code from accounting_period where ledger_id = ? and id = ?)
                ), leaves as (
                    select a.id from ledger_account a
                    where a.ledger_id = ? and not exists (
                        select 1 from ledger_account child
                        where child.ledger_id = a.ledger_id and child.parent_id = a.id)
                ), facts as (
                    select vl.account_id,
                        sum(case when vl.side = 'DEBIT' then vl.base_amount else 0 end) debit,
                        sum(case when vl.side = 'CREDIT' then vl.base_amount else 0 end) credit
                    from voucher_line vl
                    join voucher v on v.ledger_id = vl.ledger_id and v.id = vl.voucher_id
                    where v.ledger_id = ? and v.period_id = ? and v.status = 'POSTED'
                    group by vl.account_id
                ), leaf_differences as (
                    select coalesce(f.account_id, b.account_id) account_id
                    from facts f full join (
                        select current.* from account_period_balance current
                        where current.ledger_id = ? and current.period_id = ?
                          and current.account_id in (select id from leaves)
                    ) b on b.account_id = f.account_id
                    where coalesce(f.debit, 0) <> coalesce(b.period_debit_base, 0)
                       or coalesce(f.credit, 0) <> coalesce(b.period_credit_base, 0)
                ), equation_differences as (
                    select b.account_id from account_period_balance b
                    where b.ledger_id = ? and b.period_id = ?
                      and b.closing_debit_base - b.closing_credit_base
                        <> b.opening_debit_base - b.opening_credit_base
                           + b.period_debit_base - b.period_credit_base
                ), parent_differences as (
                    select parent.id
                    from ledger_account parent
                    left join ledger_account child
                      on child.ledger_id = parent.ledger_id and child.parent_id = parent.id
                    left join account_period_balance pb
                      on pb.ledger_id = parent.ledger_id and pb.period_id = ? and pb.account_id = parent.id
                    left join account_period_balance cb
                      on cb.ledger_id = child.ledger_id and cb.period_id = ? and cb.account_id = child.id
                    where parent.ledger_id = ? and child.id is not null
                    group by parent.id, pb.opening_debit_base, pb.opening_credit_base,
                        pb.period_debit_base, pb.period_credit_base,
                        pb.closing_debit_base, pb.closing_credit_base
                    having coalesce(pb.opening_debit_base - pb.opening_credit_base, 0)
                            <> coalesce(sum(cb.opening_debit_base - cb.opening_credit_base), 0)
                        or coalesce(pb.period_debit_base, 0) <> coalesce(sum(cb.period_debit_base), 0)
                        or coalesce(pb.period_credit_base, 0) <> coalesce(sum(cb.period_credit_base), 0)
                        or coalesce(pb.closing_debit_base - pb.closing_credit_base, 0)
                            <> coalesce(sum(cb.closing_debit_base - cb.closing_credit_base), 0)
                ), expected_opening as (
                    select leaf.id account_id,
                        case when s.period_number = 1 then coalesce(first_opening.opening_net, 0)
                             else coalesce(previous.closing_debit_base - previous.closing_credit_base, 0) end net
                    from leaves leaf cross join selected s
                    left join account_period_balance previous
                      on previous.ledger_id = ? and previous.period_id = s.previous_period_id
                     and previous.account_id = leaf.id
                    left join (
                        select account_id, sum(debit_base - credit_base) opening_net
                        from opening_balance
                        where ledger_id = ? and confirmed group by account_id
                    ) first_opening on first_opening.account_id = leaf.id
                ), continuity_differences as (
                    select coalesce(expected.account_id, b.account_id) account_id
                    from expected_opening expected
                    full join (
                        select current.* from account_period_balance current
                        where current.ledger_id = ? and current.period_id = ?
                          and current.account_id in (select id from leaves)
                    ) b on b.account_id = expected.account_id
                    where coalesce(b.opening_debit_base - b.opening_credit_base, 0) <> coalesce(expected.net, 0)
                )
                select (select count(*) from leaf_differences)
                     + (select count(*) from equation_differences)
                     + (select count(*) from parent_differences)
                     + (select count(*) from continuity_differences)
                """, Long.class,
                ledgerId, ledgerId, periodId, ledgerId,
                ledgerId, periodId, ledgerId, periodId,
                ledgerId, periodId, periodId, periodId, ledgerId,
                ledgerId, ledgerId, ledgerId, periodId);
        differences += dimensionDifferences(ledgerId, periodId);
        if (differences > 0) {
            throw new BalanceProjectionException("BALANCE_RECONCILIATION_FAILED",
                    "The balance projection does not reconcile to voucher and opening balance facts");
        }
    }

    @Override
    public void markReopened(UUID ledgerId, UUID periodId) {
        jdbc.queryForObject("select id from ledger where id = ? for no key update", UUID.class, ledgerId);
        jdbc.update("""
                update account_period_balance set finalized_at = null, updated_at = now()
                where ledger_id = ? and period_id = ?
                """, ledgerId, periodId);
        jdbc.update("""
                update dimension_period_balance set finalized_at = null, updated_at = now()
                where ledger_id = ? and period_id = ?
                """, ledgerId, periodId);
    }

    @Override
    public void markFinalized(UUID ledgerId, UUID periodId) {
        jdbc.queryForObject("select id from ledger where id = ? for no key update", UUID.class, ledgerId);
        jdbc.update("""
                update account_period_balance set finalized_at = now(), updated_at = now()
                where ledger_id = ? and period_id = ?
                """, ledgerId, periodId);
        jdbc.update("""
                update dimension_period_balance set finalized_at = now(), updated_at = now()
                where ledger_id = ? and period_id = ?
                """, ledgerId, periodId);
    }

    @Override
    public BalanceProjectionService.ProjectionStatus status(UUID ledgerId, String periodCode) {
        if (periodCode == null) {
            String[] bounds = jdbc.query("""
                    select min(period_code), max(period_code) from accounting_period where ledger_id = ?
                    """, rs -> rs.next() ? new String[]{rs.getString(1), rs.getString(2)} : null, ledgerId);
            if (bounds == null || bounds[0] == null) {
                return new BalanceProjectionService.ProjectionStatus("READY", 0, 0, null, null);
            }
            return status(ledgerId, new PeriodRange(bounds[0], bounds[1]));
        }
        return status(ledgerId, PeriodRange.single(periodCode));
    }

    @Override
    public BalanceProjectionService.ProjectionStatus status(UUID ledgerId, PeriodRange range) {
        List<ProjectionRow> rows = jdbc.query("""
                select s.status, coalesce(s.last_enqueued_event_id, 0) enqueued,
                    coalesce(s.last_applied_event_id, 0) applied,
                    s.last_enqueued_at, s.projected_at
                from balance_projection_state s
                join accounting_period p on p.ledger_id = s.ledger_id and p.id = s.period_id
                where s.ledger_id = ? and p.period_code between ? and ?
                """, (rs, row) -> new ProjectionRow(rs.getString("status"), rs.getLong("enqueued"),
                rs.getLong("applied"), rs.getObject("last_enqueued_at", OffsetDateTime.class),
                rs.getObject("projected_at", OffsetDateTime.class)),
                ledgerId, range.periodFrom(), range.periodTo());
        Integer expected = jdbc.queryForObject("""
                select count(*) from accounting_period
                where ledger_id = ? and period_code between ? and ?
                """, Integer.class, ledgerId, range.periodFrom(), range.periodTo());
        if (rows.size() != expected) {
            return new BalanceProjectionService.ProjectionStatus("UNINITIALIZED",
                    0, 0, null, null);
        }
        return summarizeStatus(rows);
    }

    static BalanceProjectionService.ProjectionStatus summarizeStatus(List<ProjectionRow> rows) {
        boolean pending = rows.stream().anyMatch(row -> row.enqueued() != row.applied());
        String status = rows.stream().anyMatch(row -> "FAILED".equals(row.status())) ? "FAILED"
                : rows.stream().anyMatch(row -> "REBUILDING".equals(row.status())) ? "REBUILDING"
                : pending ? "PENDING" : "READY";
        long enqueued = rows.stream().mapToLong(ProjectionRow::enqueued).max().orElse(0);
        long applied = pending
                ? rows.stream().mapToLong(ProjectionRow::applied).min().orElse(0)
                : enqueued;
        OffsetDateTime enqueuedAt = rows.stream().map(ProjectionRow::enqueuedAt).filter(java.util.Objects::nonNull)
                .max(OffsetDateTime::compareTo).orElse(null);
        OffsetDateTime projectedAt = rows.stream().map(ProjectionRow::projectedAt).filter(java.util.Objects::nonNull)
                .min(OffsetDateTime::compareTo).orElse(null);
        return new BalanceProjectionService.ProjectionStatus(status, enqueued, applied, enqueuedAt, projectedAt);
    }

    @Override
    public List<ReportResponses.TrialBalanceLine> trialBalance(UUID ledgerId, String periodCode) {
        return trialBalance(ledgerId, PeriodRange.single(periodCode), false);
    }

    @Override
    public List<ReportResponses.TrialBalanceLine> trialBalanceWithParents(UUID ledgerId, String periodCode) {
        return trialBalance(ledgerId, PeriodRange.single(periodCode), true);
    }

    @Override
    public List<ReportResponses.TrialBalanceLine> trialBalance(
            UUID ledgerId, PeriodRange range, boolean includeParents) {
        return jdbc.query("""
                with opening as (
                    select b.account_id, b.opening_debit_base, b.opening_credit_base
                    from account_period_balance b
                    join accounting_period p on p.ledger_id = b.ledger_id and p.id = b.period_id
                    where b.ledger_id = ? and p.period_code = ?
                ), movement as (
                    select b.account_id, sum(b.period_debit_base) period_debit_base,
                        sum(b.period_credit_base) period_credit_base
                    from account_period_balance b
                    join accounting_period p on p.ledger_id = b.ledger_id and p.id = b.period_id
                    where b.ledger_id = ? and p.period_code between ? and ?
                    group by b.account_id
                ), closing as (
                    select b.account_id, b.closing_debit_base, b.closing_credit_base
                    from account_period_balance b
                    join accounting_period p on p.ledger_id = b.ledger_id and p.id = b.period_id
                    where b.ledger_id = ? and p.period_code = ?
                )
                select a.id, a.code, a.name, a.category,
                    coalesce(o.opening_debit_base, 0) opening_debit,
                    coalesce(o.opening_credit_base, 0) opening_credit,
                    coalesce(m.period_debit_base, 0) period_debit,
                    coalesce(m.period_credit_base, 0) period_credit,
                    coalesce(c.closing_debit_base, 0) closing_debit,
                    coalesce(c.closing_credit_base, 0) closing_credit
                from ledger_account a
                left join opening o on o.account_id = a.id
                left join movement m on m.account_id = a.id
                left join closing c on c.account_id = a.id
                where a.ledger_id = ?
                  and (? or not exists (
                      select 1 from ledger_account child
                      where child.ledger_id = a.ledger_id and child.parent_id = a.id))
                  and (coalesce(o.opening_debit_base, 0) <> 0
                    or coalesce(o.opening_credit_base, 0) <> 0
                    or coalesce(m.period_debit_base, 0) <> 0
                    or coalesce(m.period_credit_base, 0) <> 0
                    or coalesce(c.closing_debit_base, 0) <> 0
                    or coalesce(c.closing_credit_base, 0) <> 0)
                order by a.code
                """, (rs, row) -> projectionLine(rs),
                ledgerId, range.periodFrom(), ledgerId, range.periodFrom(), range.periodTo(),
                ledgerId, range.periodTo(), ledgerId, includeParents);
    }

    @Override
    public List<ReportResponses.TrialBalanceLine> operatingTrialBalance(
            UUID ledgerId, PeriodRange range, boolean includeParents) {
        return jdbc.query("""
                with movement as (
                    select b.account_id, sum(b.operating_debit_base) operating_debit,
                        sum(b.operating_credit_base) operating_credit
                    from account_period_balance b
                    join accounting_period p on p.ledger_id = b.ledger_id and p.id = b.period_id
                    where b.ledger_id = ? and p.period_code between ? and ?
                    group by b.account_id
                )
                select a.id, a.code, a.name, a.category,
                    0::numeric opening_debit, 0::numeric opening_credit,
                    coalesce(m.operating_debit, 0) period_debit,
                    coalesce(m.operating_credit, 0) period_credit,
                    0::numeric closing_debit, 0::numeric closing_credit
                from ledger_account a
                left join movement m on m.account_id = a.id
                where a.ledger_id = ?
                  and (? or not exists (
                      select 1 from ledger_account child
                      where child.ledger_id = a.ledger_id and child.parent_id = a.id))
                  and (coalesce(m.operating_debit, 0) <> 0 or coalesce(m.operating_credit, 0) <> 0)
                order by a.code
                """, (rs, row) -> projectionLine(rs), ledgerId, range.periodFrom(), range.periodTo(),
                ledgerId, includeParents);
    }

    @Override
    public BigDecimal openingBalance(UUID ledgerId, String periodCode, UUID accountId) {
        return jdbc.queryForObject("""
                select coalesce(sum(b.opening_debit_base - b.opening_credit_base), 0)
                from account_period_balance b
                join accounting_period p on p.ledger_id = b.ledger_id and p.id = b.period_id
                where b.ledger_id = ? and p.period_code = ? and b.account_id = ?
                """, BigDecimal.class, ledgerId, periodCode, accountId);
    }

    @Override
    @Transactional
    public boolean applyPendingBatch(int maxPeriods) {
        return applyPendingBatchDetailed(maxPeriods, false).processed();
    }

    @Override
    @Transactional
    public boolean applyPendingBatch(int maxEvents, int maxEventLines) {
        return applyPendingBatchDetailed(Integer.MAX_VALUE, true).processed();
    }

    @Override
    @Transactional
    public BalanceProjectionRepository.BatchResult applyPendingBatchDetailed(int maxPeriods, boolean legacyTail) {
        UUID ledgerId = jdbc.query("""
                select l.id
                from ledger l
                where exists (
                    select 1 from balance_projection_state s
                    where s.ledger_id = l.id and s.status in ('READY', 'FAILED')
                      and s.attempts < 5 and s.next_attempt_at <= now()
                      and coalesce(s.last_applied_event_id, 0) < coalesce(s.last_enqueued_event_id, 0))
                order by (
                    select min(s.last_enqueued_at) from balance_projection_state s
                    where s.ledger_id = l.id
                      and coalesce(s.last_applied_event_id, 0) < coalesce(s.last_enqueued_event_id, 0))
                for no key update skip locked limit 1
                """, rs -> rs.next() ? rs.getObject(1, UUID.class) : null);
        if (ledgerId == null) {
            return new BalanceProjectionRepository.BatchResult(false, 0, 0);
        }
        attemptedLedger.set(ledgerId);
        recoveryNeeded.set(false);
        try {
            var result = applyLockedLedger(ledgerId, maxPeriods, legacyTail);
            attemptedLedger.remove();
            recoveryNeeded.remove();
            return result;
        } catch (BalanceProjectionException exception) {
            recoveryNeeded.set("BALANCE_PROJECTION_RECOVERY_REQUIRED".equals(exception.code()));
            throw exception;
        }
    }

    private BatchResult applyLockedLedger(UUID ledgerId, int maxPeriods, boolean legacyTail) {
        return applyLockedLedgerInternal(ledgerId, maxPeriods, legacyTail).result();
    }

    private LockedApplyOutcome applyLockedLedgerInternal(UUID ledgerId, int maxPeriods, boolean legacyTail) {
        UUID sourcePeriodId = jdbc.query("""
                select p.id
                from balance_projection_state s
                join accounting_period p on p.ledger_id = s.ledger_id and p.id = s.period_id
                where s.ledger_id = ?
                  and coalesce(s.last_applied_event_id, 0) < coalesce(s.last_enqueued_event_id, 0)
                order by p.period_code limit 1
                """, rs -> rs.next() ? rs.getObject(1, UUID.class) : null, ledgerId);
        if (sourcePeriodId == null) {
            return new LockedApplyOutcome(new BalanceProjectionRepository.BatchResult(false, 0, 0), false, null, null);
        }
        UUID throughPeriodId = legacyTail ? jdbc.query("""
                select id from accounting_period where ledger_id = ? order by period_code desc limit 1
                """, rs -> rs.next() ? rs.getObject(1, UUID.class) : null, ledgerId) : jdbc.query("""
                select id from accounting_period
                where ledger_id = ? and period_code >= (
                    select period_code from accounting_period where ledger_id = ? and id = ?)
                  and period_code <= (
                    select max(pending.period_code)
                    from balance_projection_state state
                    join accounting_period pending
                      on pending.ledger_id = state.ledger_id and pending.id = state.period_id
                    where state.ledger_id = ?
                      and coalesce(state.last_applied_event_id, 0) < coalesce(state.last_enqueued_event_id, 0))
                order by period_code limit ?
                """, rs -> {
                    UUID value = null;
                    while (rs.next()) {
                        value = rs.getObject(1, UUID.class);
                    }
                    return value;
                }, ledgerId, ledgerId, sourcePeriodId, ledgerId, Math.max(1, maxPeriods));
        if (throughPeriodId == null) {
            return new LockedApplyOutcome(new BalanceProjectionRepository.BatchResult(false, 0, 0), false, null, null);
        }
        // Only explicit initialization may use the full rebuilder. A LEGACY event cannot
        // supply deleted/replaced keys and must be recovered by an explicit rebuild job.
        List<String> modes = jdbc.queryForList("""
                with selected_states as materialized (
                    select coalesce(s.last_applied_event_id,0) applied,
                        coalesce(s.last_enqueued_event_id,0) enqueued, p.period_code
                    from balance_projection_state s join accounting_period p
                      on p.ledger_id = s.ledger_id and p.id = s.period_id
                    where s.ledger_id = ? and p.period_code between
                        (select period_code from accounting_period where ledger_id = ? and id = ?)
                        and (select period_code from accounting_period where ledger_id = ? and id = ?)
                ), event_range as (select min(applied) applied, max(enqueued) enqueued from selected_states)
                select distinct case when e.scope_mode = 'LOCAL' and not exists (
                    select 1 from balance_projection_event_scope k where k.event_id = e.id)
                    then 'LEGACY' else e.scope_mode end from event_range r
                join balance_projection_event e on e.ledger_id = ? and e.id > r.applied and e.id <= r.enqueued
                join accounting_period source on source.ledger_id = e.ledger_id and source.id = e.period_id
                where exists (select 1 from selected_states s
                    where e.id > s.applied and e.id <= s.enqueued and source.period_code <= s.period_code)
                """, String.class, ledgerId, ledgerId, sourcePeriodId, ledgerId, throughPeriodId, ledgerId);
        boolean unsafeLegacyState = Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists (select 1 from balance_projection_state s
                    where s.ledger_id = ? and not s.local_scope_ready
                      and coalesce(s.last_applied_event_id,0) < coalesce(s.last_enqueued_event_id,0))
                """, Boolean.class, ledgerId));
        if (modes.contains("LEGACY") || modes.isEmpty() || unsafeLegacyState) {
            throw new BalanceProjectionException("BALANCE_PROJECTION_RECOVERY_REQUIRED",
                    "Legacy or missing event scope requires an explicit balance rebuild");
        }
        boolean fullRebuild = modes.contains("INITIALIZE");
        BalanceSnapshotRebuilder.RebuildResult rebuilt;
        if (fullRebuild) {
            rebuilt = snapshots.rebuildFromWithStats(ledgerId, sourcePeriodId, throughPeriodId);
        } else {
            List<PendingPeriod> periods = jdbc.query("""
                    select p.id, coalesce(s.last_applied_event_id,0) applied,
                        coalesce(s.last_enqueued_event_id,0) enqueued
                    from accounting_period p join balance_projection_state s
                      on s.ledger_id = p.ledger_id and s.period_id = p.id
                    where p.ledger_id = ? and p.period_code between
                        (select period_code from accounting_period where ledger_id = ? and id = ?)
                        and (select period_code from accounting_period where ledger_id = ? and id = ?)
                    order by p.period_code
                    """, (rs, row) -> new PendingPeriod(rs.getObject("id", UUID.class), rs.getLong("applied"),
                    rs.getLong("enqueued")), ledgerId, ledgerId, sourcePeriodId, ledgerId, throughPeriodId);
            int rows = 0;
            for (PendingPeriod period : periods) {
                if (period.applied() < period.enqueued()) {
                    rows += localSnapshots.rebuild(ledgerId, period.id(), period.applied(), period.enqueued());
                    // The next period may use this anchor, in this same transaction only.
                    jdbc.update("""
                            update balance_projection_state set last_applied_event_id = ?, status = 'READY'
                            where ledger_id = ? and period_id = ?
                            """, period.enqueued(), ledgerId, period.id());
                }
            }
            rebuilt = new BalanceSnapshotRebuilder.RebuildResult(sourcePeriodId, rows, 0);
        }
        jdbc.update("""
                insert into balance_projection_state (ledger_id, period_id, last_enqueued_event_id,
                    last_applied_event_id, projected_at, status)
                select p.ledger_id, p.id, coalesce(s.last_enqueued_event_id, 0),
                    coalesce(s.last_enqueued_event_id, 0), now(), 'READY'
                from accounting_period p
                left join balance_projection_state s on s.ledger_id = p.ledger_id and s.period_id = p.id
                where p.ledger_id = ? and p.period_code between
                    (select period_code from accounting_period where ledger_id = ? and id = ?)
                    and (select period_code from accounting_period where ledger_id = ? and id = ?)
                on conflict (ledger_id, period_id) do update set
                    last_applied_event_id = excluded.last_applied_event_id, projected_at = now(),
                    status = 'READY', local_scope_ready = true, attempts = 0, last_error_code = null, last_error_message = null,
                    next_attempt_at = now(), updated_at = now()
                """, ledgerId, ledgerId, rebuilt.sourcePeriodId(), ledgerId, throughPeriodId);
        int processedPeriods = jdbc.queryForObject("""
                select count(*) from accounting_period p
                where p.ledger_id = ? and p.period_code between
                    (select period_code from accounting_period where ledger_id = ? and id = ?)
                    and (select period_code from accounting_period where ledger_id = ? and id = ?)
                """, Integer.class, ledgerId, ledgerId, rebuilt.sourcePeriodId(), ledgerId, throughPeriodId);
        String rebuiltFromPeriodCode = jdbc.queryForObject(
                "select period_code from accounting_period where ledger_id = ? and id = ?",
                String.class, ledgerId, rebuilt.sourcePeriodId());
        String rebuiltThroughPeriodCode = jdbc.queryForObject(
                "select period_code from accounting_period where ledger_id = ? and id = ?",
                String.class, ledgerId, throughPeriodId);
        return new LockedApplyOutcome(
                new BalanceProjectionRepository.BatchResult(true, processedPeriods, rebuilt.totalRows()),
                fullRebuild, rebuiltFromPeriodCode, rebuiltThroughPeriodCode);
    }

    @Override
    @Transactional
    public void recordFailure() {
        UUID ledgerId = attemptedLedger.get();
        boolean recovery = Boolean.TRUE.equals(recoveryNeeded.get());
        attemptedLedger.remove();
        recoveryNeeded.remove();
        if (ledgerId == null) {
            return;
        }
        jdbc.queryForObject("select id from ledger where id = ? for no key update", UUID.class, ledgerId);
        jdbc.update("""
                update balance_projection_state s set status = 'FAILED', attempts = s.attempts + 1,
                    next_attempt_at = now() + case s.attempts
                        when 0 then interval '1 second' when 1 then interval '5 seconds'
                        when 2 then interval '30 seconds' when 3 then interval '2 minutes'
                        else interval '10 minutes' end,
                    last_error_code = ?, last_error_message = ?, updated_at = now()
                where s.ledger_id = ?
                  and coalesce(s.last_applied_event_id, 0) < coalesce(s.last_enqueued_event_id, 0)
        """, recovery ? "BALANCE_PROJECTION_RECOVERY_REQUIRED" : "BALANCE_PROJECTION_FAILED",
                recovery ? "Projection scope/base unavailable; request an explicit balance rebuild"
                        : "Projection worker failed; retry is scheduled", ledgerId);
    }

    @Override
    @Transactional
    public int cleanupAppliedEvents(OffsetDateTime cutoff, int batchSize) {
        int boundedBatchSize = Math.max(1, Math.min(batchSize, 1000));
        return jdbc.update("""
                with candidates as (
                    select e.id
                    from balance_projection_event e
                    where e.created_at < ?
                      and exists (
                          select 1 from balance_projection_state s
                          where s.ledger_id = e.ledger_id and s.period_id = e.period_id
                            and s.status = 'READY' and coalesce(s.last_applied_event_id, 0) >= e.id
                      )
                      and not exists (
                          select 1 from accounting_period source
                          join accounting_period target on target.ledger_id = source.ledger_id
                            and target.period_code >= source.period_code
                          left join balance_projection_state pending
                            on pending.ledger_id = target.ledger_id and pending.period_id = target.id
                          where source.ledger_id = e.ledger_id and source.id = e.period_id
                            and (pending.period_id is null or pending.status <> 'READY'
                                 or coalesce(pending.last_applied_event_id, 0) < e.id))
                    order by e.created_at, e.id
                    for update skip locked
                    limit ?
                )
                delete from balance_projection_event e
                using candidates c
                where e.id = c.id
                """, cutoff, boundedBatchSize);
    }

    @Override
    public BalanceProjectionRepository.CleanupMetrics cleanupMetrics(OffsetDateTime cutoff) {
        return jdbc.query("""
                select count(*) pending_events, min(created_at) oldest_created_at
                from balance_projection_event e
                where e.created_at < ? and exists (
                    select 1 from balance_projection_state s
                    where s.ledger_id = e.ledger_id and s.period_id = e.period_id
                      and s.status = 'READY' and coalesce(s.last_applied_event_id, 0) >= e.id)
                  and not exists (
                      select 1 from accounting_period source
                      join accounting_period target on target.ledger_id = source.ledger_id
                        and target.period_code >= source.period_code
                      left join balance_projection_state pending
                        on pending.ledger_id = target.ledger_id and pending.period_id = target.id
                      where source.ledger_id = e.ledger_id and source.id = e.period_id
                        and (pending.period_id is null or pending.status <> 'READY'
                             or coalesce(pending.last_applied_event_id, 0) < e.id))
                """, rs -> rs.next() ? new BalanceProjectionRepository.CleanupMetrics(
                rs.getLong("pending_events"), rs.getObject("oldest_created_at", OffsetDateTime.class))
                : new BalanceProjectionRepository.CleanupMetrics(0, null), cutoff);
    }

    @Override
    public BalanceProjectionRepository.ProjectionMetrics projectionMetrics() {
        return jdbc.query("""
                select count(*) remaining_dirty_periods, min(s.last_enqueued_at) oldest_pending_at
                from balance_projection_state s
                where coalesce(s.last_applied_event_id, 0) < coalesce(s.last_enqueued_event_id, 0)
                """, rs -> rs.next() ? new BalanceProjectionRepository.ProjectionMetrics(
                rs.getLong("remaining_dirty_periods"), rs.getObject("oldest_pending_at", OffsetDateTime.class))
                : new BalanceProjectionRepository.ProjectionMetrics(0, null));
    }

    private ReportResponses.TrialBalanceLine projectionLine(java.sql.ResultSet rs) throws java.sql.SQLException {
        BigDecimal openingDebit = rs.getBigDecimal("opening_debit");
        BigDecimal openingCredit = rs.getBigDecimal("opening_credit");
        BigDecimal debit = rs.getBigDecimal("period_debit");
        BigDecimal credit = rs.getBigDecimal("period_credit");
        BigDecimal closingDebit = rs.getBigDecimal("closing_debit");
        BigDecimal closingCredit = rs.getBigDecimal("closing_credit");
        return new ReportResponses.TrialBalanceLine(rs.getObject("id", UUID.class), rs.getString("code"),
                rs.getString("name"), rs.getString("category"), openingDebit, openingCredit,
                debit, credit, closingDebit, closingCredit, debit, credit,
                closingDebit.subtract(closingCredit));
    }

    private long dimensionDifferences(UUID ledgerId, UUID periodId) {
        return jdbc.queryForObject("""
                with period_info as (
                    select p.id, row_number() over (order by p.period_code) period_number,
                        lag(p.id) over (order by p.period_code) previous_period_id
                    from accounting_period p where p.ledger_id = ?
                ), selected as (
                    select * from period_info where id = ?
                ), leaves as (
                    select a.id from ledger_account a
                    where a.ledger_id = ? and not exists (
                        select 1 from ledger_account child
                        where child.ledger_id = a.ledger_id and child.parent_id = a.id)
                ), account_rows as (
                    select b.* from account_period_balance b
                    where b.ledger_id = ? and b.period_id = ? and b.account_id in (select id from leaves)
                ), dimension_rows as (
                    select b.* from dimension_period_balance b
                    where b.ledger_id = ? and b.period_id = ?
                ), account_parity as (
                    select coalesce(a.account_id, d.account_id) account_id
                    from account_rows a full join (
                        select account_id,
                            sum(opening_debit_base) opening_debit_base,
                            sum(opening_credit_base) opening_credit_base,
                            sum(period_debit_base) period_debit_base,
                            sum(period_credit_base) period_credit_base,
                            sum(operating_debit_base) operating_debit_base,
                            sum(operating_credit_base) operating_credit_base,
                            sum(closing_debit_base) closing_debit_base,
                            sum(closing_credit_base) closing_credit_base
                        from dimension_rows group by account_id
                    ) d on d.account_id = a.account_id
                    where coalesce(a.opening_debit_base, 0) <> coalesce(d.opening_debit_base, 0)
                       or coalesce(a.opening_credit_base, 0) <> coalesce(d.opening_credit_base, 0)
                       or coalesce(a.period_debit_base, 0) <> coalesce(d.period_debit_base, 0)
                       or coalesce(a.period_credit_base, 0) <> coalesce(d.period_credit_base, 0)
                       or coalesce(a.operating_debit_base, 0) <> coalesce(d.operating_debit_base, 0)
                       or coalesce(a.operating_credit_base, 0) <> coalesce(d.operating_credit_base, 0)
                       or coalesce(a.closing_debit_base, 0) <> coalesce(d.closing_debit_base, 0)
                       or coalesce(a.closing_credit_base, 0) <> coalesce(d.closing_credit_base, 0)
                ), voucher_lines as (
                    select vl.account_id, vl.currency, vl.side, vl.original_amount, vl.base_amount,
                        v.accounting_role, coalesce(vl.dimension_combination_id, fallback.id) combination_id
                    from voucher v
                    join voucher_line vl on vl.ledger_id = v.ledger_id and vl.voucher_id = v.id
                    left join lateral (
                        select combination.id from dimension_combination combination
                        where combination.ledger_id = vl.ledger_id
                          and combination.canonical_key = 'v1;' || coalesce((
                              select string_agg(
                                  member.dimension_type_id::text || '=' || member.dimension_value_id::text,
                                  ';' order by member.dimension_type_id::text) || ';'
                              from voucher_line_dimension member
                              where member.ledger_id = vl.ledger_id and member.voucher_line_id = vl.id
                          ), '')
                    ) fallback on vl.dimension_combination_id is null
                    where v.ledger_id = ? and v.period_id = ? and v.status = 'POSTED' and v.deleted_at is null
                      and coalesce(vl.dimension_combination_id, fallback.id) is not null
                ), facts as (
                    select account_id, combination_id, currency,
                        sum(case when side = 'DEBIT' then original_amount else 0 end) debit_original,
                        sum(case when side = 'CREDIT' then original_amount else 0 end) credit_original,
                        sum(case when side = 'DEBIT' then base_amount else 0 end) debit_base,
                        sum(case when side = 'CREDIT' then base_amount else 0 end) credit_base,
                        sum(case when accounting_role = 'OPERATING' and side = 'DEBIT' then base_amount else 0 end)
                            operating_debit_base,
                        sum(case when accounting_role = 'OPERATING' and side = 'CREDIT' then base_amount else 0 end)
                            operating_credit_base
                    from voucher_lines group by account_id, combination_id, currency
                ), fact_differences as (
                    select coalesce(f.account_id, d.account_id) account_id
                    from facts f full join dimension_rows d
                      on d.account_id = f.account_id and d.dimension_combination_id = f.combination_id
                     and d.currency = f.currency
                    where coalesce(f.debit_original, 0) <> coalesce(d.period_debit_original, 0)
                       or coalesce(f.credit_original, 0) <> coalesce(d.period_credit_original, 0)
                       or coalesce(f.debit_base, 0) <> coalesce(d.period_debit_base, 0)
                       or coalesce(f.credit_base, 0) <> coalesce(d.period_credit_base, 0)
                       or coalesce(f.operating_debit_base, 0) <> coalesce(d.operating_debit_base, 0)
                       or coalesce(f.operating_credit_base, 0) <> coalesce(d.operating_credit_base, 0)
                ), opening_lines as (
                    select ob.account_id, ob.currency, ob.debit_original, ob.credit_original, ob.debit_base,
                        ob.credit_base, coalesce(ob.dimension_combination_id, fallback.id) combination_id
                    from opening_balance ob
                    left join lateral (
                        select combination.id from dimension_combination combination
                        where combination.ledger_id = ob.ledger_id
                          and combination.canonical_key = case when ob.dimension_key = '' then 'v1;'
                              else 'legacy-v1;' || ob.dimension_key end
                    ) fallback on ob.dimension_combination_id is null
                    where ob.ledger_id = ? and ob.confirmed
                      and coalesce(ob.dimension_combination_id, fallback.id) is not null
                ), expected_opening as (
                    select previous.account_id, previous.dimension_combination_id, previous.currency,
                        previous.closing_debit_original opening_debit_original,
                        previous.closing_credit_original opening_credit_original,
                        previous.closing_debit_base opening_debit_base,
                        previous.closing_credit_base opening_credit_base
                    from dimension_period_balance previous join selected s on s.previous_period_id = previous.period_id
                    where previous.ledger_id = ?

                    union all

                    select opening.account_id, opening.combination_id, opening.currency,
                        sum(opening.debit_original), sum(opening.credit_original),
                        sum(opening.debit_base), sum(opening.credit_base)
                    from opening_lines opening cross join selected s
                    where s.period_number = 1
                    group by opening.account_id, opening.combination_id, opening.currency
                ), continuity_differences as (
                    select coalesce(expected.account_id, current.account_id) account_id
                    from expected_opening expected full join dimension_rows current
                      on current.account_id = expected.account_id
                     and current.dimension_combination_id = expected.dimension_combination_id
                     and current.currency = expected.currency
                    where coalesce(current.opening_debit_original, 0) <> coalesce(expected.opening_debit_original, 0)
                       or coalesce(current.opening_credit_original, 0) <> coalesce(expected.opening_credit_original, 0)
                       or coalesce(current.opening_debit_base, 0) <> coalesce(expected.opening_debit_base, 0)
                       or coalesce(current.opening_credit_base, 0) <> coalesce(expected.opening_credit_base, 0)
                ), equation_differences as (
                    select account_id from dimension_rows
                    where closing_debit_original <> opening_debit_original + period_debit_original
                       or closing_credit_original <> opening_credit_original + period_credit_original
                       or closing_debit_base <> opening_debit_base + period_debit_base
                       or closing_credit_base <> opening_credit_base + period_credit_base
                )
                select (select count(*) from account_parity)
                     + (select count(*) from fact_differences)
                     + (select count(*) from continuity_differences)
                     + (select count(*) from equation_differences)
                """, Long.class,
                ledgerId, periodId, ledgerId,
                ledgerId, periodId, ledgerId, periodId,
                ledgerId, periodId,
                ledgerId, ledgerId);
    }

    private Long append(UUID ledgerId, UUID periodId, String aggregateType, UUID aggregateId,
                        long aggregateVersion, String eventType,
                        java.util.List<BalanceProjectionService.Entry> entries,
                        java.util.List<BalanceProjectionService.ScopeKey> scope) {
        jdbc.queryForObject("select id from ledger where id = ? for no key update", UUID.class, ledgerId);
        Long eventId = jdbc.query("""
                insert into balance_projection_event (
                    ledger_id, period_id, aggregate_type, aggregate_id, aggregate_version, event_type, scope_mode)
                values (?, ?, ?, ?, ?, ?, ?)
                on conflict (aggregate_type, aggregate_id, aggregate_version, event_type, period_id) do nothing
                returning id
                """, rs -> rs.next() ? rs.getLong("id") : null,
                ledgerId, periodId, aggregateType, aggregateId, aggregateVersion, eventType,
                scope == null ? "INITIALIZE" : "LOCAL");
        if (eventId == null) {
            return null;
        }
        if (scope != null) {
            for (BalanceProjectionService.ScopeKey key : scope.stream().distinct().toList()) {
                jdbc.update("""
                        insert into balance_projection_event_scope
                            (event_id, ledger_id, account_id, dimension_combination_id, currency)
                        values (?, ?, ?, ?, ?)
                        """, eventId, ledgerId, key.accountId(), key.combinationId(), key.currency());
            }
        }
        Map<UUID, BalanceProjectionService.Entry> aggregated = aggregate(entries);
        for (BalanceProjectionService.Entry entry : aggregated.values()) {
            jdbc.update("""
                    insert into balance_projection_event_line (
                        event_id, ledger_id, account_id, opening_debit_delta, opening_credit_delta,
                        period_debit_delta, period_credit_delta)
                    values (?, ?, ?, ?, ?, ?, ?)
                    """, eventId, ledgerId, entry.accountId(), entry.openingDebit(), entry.openingCredit(),
                    entry.periodDebit(), entry.periodCredit());
        }
        jdbc.update("""
                insert into balance_projection_state (
                    ledger_id, period_id, last_enqueued_event_id, last_enqueued_at, updated_at)
                select p.ledger_id, p.id, ?, now(), now()
                from accounting_period p
                join accounting_period source on source.ledger_id = p.ledger_id and source.id = ?
                where p.ledger_id = ? and p.period_code >= source.period_code
                on conflict (ledger_id, period_id) do update set
                    last_enqueued_event_id = excluded.last_enqueued_event_id,
                    last_enqueued_at = excluded.last_enqueued_at,
                    status = case when balance_projection_state.status = 'FAILED'
                                  then 'READY' else balance_projection_state.status end,
                    last_error_code = null,
                    last_error_message = null,
                    attempts = 0,
                    next_attempt_at = now(),
                    updated_at = now()
                """, eventId, periodId, ledgerId);
        return eventId;
    }

    private Map<UUID, BalanceProjectionService.Entry> aggregate(
            java.util.List<BalanceProjectionService.Entry> entries) {
        Map<UUID, BalanceProjectionService.Entry> result = new LinkedHashMap<>();
        for (BalanceProjectionService.Entry entry : entries) {
            result.merge(entry.accountId(), entry, (left, right) -> new BalanceProjectionService.Entry(
                    left.accountId(), add(left.openingDebit(), right.openingDebit()),
                    add(left.openingCredit(), right.openingCredit()), add(left.periodDebit(), right.periodDebit()),
                    add(left.periodCredit(), right.periodCredit())));
        }
        return result;
    }

    private BigDecimal add(BigDecimal left, BigDecimal right) {
        return left.add(right);
    }

    record ProjectionRow(String status, long enqueued, long applied,
                         OffsetDateTime enqueuedAt, OffsetDateTime projectedAt) {
    }

    private record PendingPeriod(UUID id, long applied, long enqueued) {
    }

    private record PeriodSummary(UUID id, String periodCode) {
    }

    private record ActiveRebuildJob(UUID id, String status, String periodFrom, String periodTo) {
    }

    private record UnhealthyPeriod(String periodCode, String status, Boolean localScopeReady,
                                   String errorCode, String errorMessage) {
    }

    private record LockedApplyOutcome(BalanceProjectionRepository.BatchResult result,
                                      boolean fullRebuild, String rebuiltFromPeriodCode,
                                      String rebuiltThroughPeriodCode) {
    }

}
