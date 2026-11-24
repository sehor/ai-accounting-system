package com.example.accounting.periodclosing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.accounting.fixedasset.FixedAssetRequests;
import com.example.accounting.fixedasset.FixedAssetService;
import com.example.accounting.identity.CurrentUserResolver;
import com.example.accounting.ledger.LedgerRequests;
import com.example.accounting.ledger.LedgerRole;
import com.example.accounting.ledger.LedgerService;
import com.example.accounting.shared.web.ApiProblemException;
import com.example.accounting.voucher.GeneratedVoucherCommandService;
import com.example.accounting.voucher.VoucherRequests;
import com.example.accounting.voucher.VoucherService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
class PeriodClosingIntegrationTest {
    @Autowired private LedgerService ledgers;
    @Autowired private VoucherService vouchers;
    @Autowired private GeneratedVoucherCommandService generatedVouchers;
    @Autowired private PeriodClosingService closing;
    @Autowired private FixedAssetService fixedAssets;
    @Autowired private JdbcTemplate jdbc;

    @Autowired private com.example.accounting.reporting.internal.port.BalanceProjectionRepository projection;

    /** Detailed cash flow item attached to test lines so external cash vouchers stay classified. */
    private UUID defaultCashItem;

    @Test
    void yearEndUsesConfirmedOpeningProfitForStatusGenerationAndStaleRecalculation() throws Exception {
        for (String[] values : new String[][]{{"100", "20", "true"}, {"-100", "-20", "true"}, {"100", "0", "true"}, {"100", "20", "false"}}) {
            boolean confirmed = Boolean.parseBoolean(values[2]);
            TransferFixture fixture = openingProfitFixture(values[0], values[1], confirmed);
            BigDecimal expected = (confirmed ? new BigDecimal(values[0]) : BigDecimal.ZERO).add(new BigDecimal(values[1])).abs();
            var pending = closing.status(fixture.user(), fixture.ledger(), fixture.period()).steps().stream()
                    .filter(step -> step.step() == PeriodClosingStepType.YEAR_END_PROFIT_TRANSFER).findFirst().orElseThrow();
            assertThat(pending.status()).isEqualTo(PeriodClosingStepStatus.PENDING);
            assertThat(pending.amount()).isEqualByComparingTo(expected);
            var generated = closing.generate(fixture.user(), fixture.ledger(), fixture.period(), fixture.type());
            assertThat(generated.amount()).isEqualByComparingTo(expected);
            assertThat(closing.generate(fixture.user(), fixture.ledger(), fixture.period(), fixture.type()).voucherId()).isEqualTo(generated.voucherId());
            assertProfitZero(fixture);
            assertTransferFacts(fixture);

            String change = new BigDecimal(values[0]).signum() < 0 ? "-5" : "5";
            transferBusiness(fixture, change);
            awaitAllProjection(fixture.ledger());
            assertThat(closing.status(fixture.user(), fixture.ledger(), fixture.period()).steps().stream()
                    .filter(step -> step.step() == fixture.type()).findFirst().orElseThrow().status()).isEqualTo(PeriodClosingStepStatus.STALE);
            var regenerated = closing.generate(fixture.user(), fixture.ledger(), fixture.period(), fixture.type());
            assertThat(regenerated.voucherId()).isEqualTo(generated.voucherId());
            assertThat(regenerated.amount()).isEqualByComparingTo(expected.add(new BigDecimal("5")));
            assertProfitZero(fixture);
            assertTransferFacts(fixture);
        }
    }

    @Test
    void priorYearTransferOffsetsOpeningProfitInsteadOfTransferringItAgainInTheNextYear() throws Exception {
        TransferFixture previous = openingProfitFixture("100", "20", true);
        assertThat(closing.generate(previous.user(), previous.ledger(), previous.period(), previous.type()).amount()).isEqualByComparingTo("120");
        assertTransferFacts(previous);
        for (int month = 1; month <= 12; month++) {
            LocalDate start = LocalDate.of(2027, month, 1);
            jdbc.update("insert into accounting_period (id, ledger_id, period_code, start_date, end_date) values (?, ?, ?, ?, ?) on conflict (ledger_id, period_code) do nothing",
                    UUID.randomUUID(), previous.ledger(), start.toString().substring(0, 7), start, start.withDayOfMonth(start.lengthOfMonth()));
        }
        TransferFixture january = new TransferFixture(previous.user(), previous.ledger(), ledgers.periodId(previous.ledger(), "2027-01"),
                previous.target(), previous.capital(), "2027-01", previous.type());
        transferBusiness(january, "20");
        awaitAllProjection(previous.ledger());
        jdbc.update("update accounting_period set status = 'CLOSED' where ledger_id = ? and period_code < '2027-12'", previous.ledger());
        TransferFixture current = new TransferFixture(previous.user(), previous.ledger(), ledgers.periodId(previous.ledger(), "2027-12"),
                previous.target(), previous.capital(), "2027-12", previous.type());
        assertThat(closing.generate(current.user(), current.ledger(), current.period(), current.type()).amount()).isEqualByComparingTo("20");
        assertProfitZero(current);
        assertTransferFacts(current);
    }

    private TransferFixture openingProfitFixture(String openingValue, String movement, boolean confirmed) throws Exception {
        UUID user = UUID.randomUUID();
        UUID ledger = ledgers.create(new CurrentUserResolver.ResolvedUser(user, "opening-profit", user.toString()),
                new LedgerRequests.Create("opening profit regression", "SME", "v1", "CNY", LocalDate.of(2026, 7, 1), false)).id();
        UUID profit = closing.settings(user, ledger).defaultProfitAccountId();
        UUID capital = accountId(ledger, "3001");
        UUID july = ledgers.periodId(ledger, "2026-07");
        BigDecimal opening = new BigDecimal(openingValue);
        BigDecimal debit = opening.signum() < 0 ? opening.abs() : BigDecimal.ZERO;
        BigDecimal credit = opening.signum() > 0 ? opening : BigDecimal.ZERO;
        ledgers.replaceOpeningBalances(user, ledger, List.of(
                new LedgerRequests.OpeningBalanceLine(profit, july, "CNY", "", debit, credit, BigDecimal.ONE),
                new LedgerRequests.OpeningBalanceLine(capital, july, "CNY", "", credit, debit, BigDecimal.ONE)));
        if (confirmed) {
            ledgers.confirmOpeningBalances(user, ledger);
            awaitAllProjection(ledger);
        }
        TransferFixture september = new TransferFixture(user, ledger, ledgers.periodId(ledger, "2026-09"), profit, capital,
                "2026-09", PeriodClosingStepType.YEAR_END_PROFIT_TRANSFER);
        if (new BigDecimal(movement).signum() != 0) {
            transferBusiness(september, movement);
            awaitAllProjection(ledger);
        }
        // Isolated fixture: earlier periods are closed without invoking unrelated monthly steps.
        jdbc.update("update accounting_period set status = 'CLOSED' where ledger_id = ? and period_code < '2026-12'", ledger);
        return new TransferFixture(user, ledger, ledgers.periodId(ledger, "2026-12"), profit, capital, "2026-12", september.type());
    }

    private void awaitAllProjection(UUID ledger) throws Exception {
        for (int attempt = 0; attempt < 100 && !projection.status(ledger, (String) null).fresh(); attempt++) {
            projection.applyPendingBatch(200, 5000);
            Thread.sleep(25);
        }
        assertThat(projection.status(ledger, (String) null).fresh()).isTrue();
    }

    private void assertProfitZero(TransferFixture fixture) {
        assertThat(jdbc.queryForObject("""
                select coalesce((select sum(debit_base - credit_base) from opening_balance
                    where ledger_id = ? and account_id = ? and confirmed), 0)
                    + coalesce((select sum(case when l.side = 'DEBIT' then l.base_amount else -l.base_amount end)
                        from voucher v join voucher_line l on l.ledger_id = v.ledger_id and l.voucher_id = v.id
                        join accounting_period p on p.ledger_id = v.ledger_id and p.id = v.period_id
                        where v.ledger_id = ? and l.account_id = ? and v.status = 'POSTED' and v.deleted_at is null and p.period_code <= ?), 0)
                """, BigDecimal.class, fixture.ledger(), fixture.target(), fixture.ledger(), fixture.target(), fixture.periodCode())).isEqualByComparingTo("0");
    }

    @Test
    void replacesAndRemovesAllThreeTransferKindsAcrossZeroAndDirectionChanges() throws Exception {
        for (var type : List.of(PeriodClosingStepType.EXPENSE_TRANSFER, PeriodClosingStepType.REVENUE_TRANSFER,
                PeriodClosingStepType.YEAR_END_PROFIT_TRANSFER)) {
            TransferFixture fixture = transferFixture(type);
            UUID business = null;
            UUID generated = null;
            for (String amount : List.of("100", "50", "0", "100", "-75", "0")) {
                if (business != null) vouchers.delete(fixture.user(), fixture.ledger(), business);
                business = new BigDecimal(amount).signum() == 0 ? null : transferBusiness(fixture, amount);
                UUID previous = generated;
                var step = closing.generate(fixture.user(), fixture.ledger(), fixture.period(), type);
                if (business == null) {
                    assertThat(step.status()).isEqualTo(PeriodClosingStepStatus.NOT_REQUIRED);
                    assertThat(step.voucherId()).isNull();
                    assertThat(jdbc.queryForObject("select count(*) from voucher where id = ?", Integer.class, previous)).isZero();
                    assertThat(jdbc.queryForObject("select count(*) from audit_revision where ledger_id = ? and aggregate_id = ? and action = 'DELETE'",
                            Integer.class, fixture.ledger(), previous)).isEqualTo(1);
                } else {
                    assertThat(step.status()).isEqualTo(PeriodClosingStepStatus.GENERATED);
                    assertThat(step.amount()).isEqualByComparingTo(new BigDecimal(amount).abs());
                    if (previous != null) assertThat(step.voucherId()).isEqualTo(previous);
                }
                generated = step.voucherId();
                long events = jdbc.queryForObject("select count(*) from balance_projection_event where ledger_id = ?", Long.class, fixture.ledger());
                long audits = jdbc.queryForObject("select count(*) from audit_revision where ledger_id = ?", Long.class, fixture.ledger());
                assertThat(closing.generate(fixture.user(), fixture.ledger(), fixture.period(), type).voucherId()).isEqualTo(generated);
                assertThat(jdbc.queryForObject("select count(*) from balance_projection_event where ledger_id = ?", Long.class, fixture.ledger())).isEqualTo(events);
                assertThat(jdbc.queryForObject("select count(*) from audit_revision where ledger_id = ?", Long.class, fixture.ledger())).isEqualTo(audits);
                assertThat(jdbc.queryForObject("select count(*) from voucher where ledger_id = ? and source_type = 'PERIOD_CLOSING'", Integer.class, fixture.ledger()))
                        .isEqualTo(business == null ? 0 : 1);
                assertTransferFacts(fixture);
            }
            // Net zero still has nonzero gross debit and credit facts; keep both.
            transferBusiness(fixture, "100");
            UUID prior = closing.generate(fixture.user(), fixture.ledger(), fixture.period(), type).voucherId();
            transferBusiness(fixture, "-100");
            assertThat(closing.generate(fixture.user(), fixture.ledger(), fixture.period(), type).status()).isEqualTo(PeriodClosingStepStatus.NOT_REQUIRED);
            assertThat(jdbc.queryForObject("select count(*) from voucher where id = ?", Integer.class, prior)).isZero();
            assertTransferFacts(fixture);
        }
    }

    @Test
    void rollsBackOwnedDeletionAuditAndProjectionEventIfCompletingTheZeroStepFails() throws Exception {
        TransferFixture fixture = transferFixture(PeriodClosingStepType.EXPENSE_TRANSFER);
        UUID business = transferBusiness(fixture, "100");
        var generated = closing.generate(fixture.user(), fixture.ledger(), fixture.period(), fixture.type());
        vouchers.delete(fixture.user(), fixture.ledger(), business);
        assertTransferFacts(fixture);
        long events = jdbc.queryForObject("select count(*) from balance_projection_event where ledger_id = ?", Long.class, fixture.ledger());
        long stepsBefore = stepWriteFingerprint(fixture.ledger(), fixture.period());
        var balancesBefore = tableFingerprint("account_period_balance", fixture.ledger());
        var auxiliaryBefore = tableFingerprint("dimension_period_balance", fixture.ledger());
        jdbc.execute("""
                create function reject_zero_transfer_completion() returns trigger language plpgsql as $$
                begin
                    if exists (select 1 from voucher where ledger_id = new.ledger_id and source_id = new.id and source_type = 'PERIOD_CLOSING') then
                        raise exception 'source voucher was not removed';
                    end if;
                    raise exception 'injected failure after owned voucher removal';
                end $$
                """);
        jdbc.execute("create trigger reject_zero_transfer_completion before update on period_closing_step for each row "
                + "when (new.ledger_id = '" + fixture.ledger() + "'::uuid and new.status = 'NOT_REQUIRED') execute function reject_zero_transfer_completion()");
        try {
            assertThatThrownBy(() -> closing.generate(fixture.user(), fixture.ledger(), fixture.period(), fixture.type()))
                    .hasStackTraceContaining("injected failure after owned voucher removal");
            assertThat(vouchers.find(fixture.user(), fixture.ledger(), generated.voucherId()).status()).isEqualTo("POSTED");
            assertThat(stepWriteFingerprint(fixture.ledger(), fixture.period())).isEqualTo(stepsBefore);
            assertThat(jdbc.queryForObject("select count(*) from balance_projection_event where ledger_id = ?", Long.class, fixture.ledger())).isEqualTo(events);
            assertThat(jdbc.queryForObject("select count(*) from audit_revision where ledger_id = ? and aggregate_id = ? and action = 'DELETE'",
                    Integer.class, fixture.ledger(), generated.voucherId())).isZero();
            assertThat(tableFingerprint("account_period_balance", fixture.ledger())).isEqualTo(balancesBefore);
            assertThat(tableFingerprint("dimension_period_balance", fixture.ledger())).isEqualTo(auxiliaryBefore);
        } finally {
            jdbc.execute("drop trigger reject_zero_transfer_completion on period_closing_step");
            jdbc.execute("drop function reject_zero_transfer_completion()");
        }
        assertThat(closing.generate(fixture.user(), fixture.ledger(), fixture.period(), fixture.type()).status()).isEqualTo(PeriodClosingStepStatus.NOT_REQUIRED);
        assertTransferFacts(fixture);
    }

    private record TransferFixture(UUID user, UUID ledger, UUID period, UUID target, UUID capital,
                                   String periodCode, PeriodClosingStepType type) { }

    private TransferFixture transferFixture(PeriodClosingStepType type) {
        UUID user = UUID.randomUUID();
        String periodCode = type == PeriodClosingStepType.YEAR_END_PROFIT_TRANSFER ? "2026-12" : "2026-01";
        UUID ledger = ledgers.create(new CurrentUserResolver.ResolvedUser(user, "transfer-test", user.toString()),
                new LedgerRequests.Create("zero transfer regression", "SME", "v1", "CNY", LocalDate.parse(periodCode + "-01"), false)).id();
        UUID target = type == PeriodClosingStepType.YEAR_END_PROFIT_TRANSFER ? closing.settings(user, ledger).defaultProfitAccountId()
                : accountId(ledger, type == PeriodClosingStepType.EXPENSE_TRANSFER ? "5601" : "5001");
        return new TransferFixture(user, ledger, ledgers.periodId(ledger, periodCode), target, accountId(ledger, "3001"), periodCode, type);
    }

    private UUID transferBusiness(TransferFixture fixture, String signedAmount) {
        BigDecimal amount = new BigDecimal(signedAmount);
        boolean debit = (fixture.type() == PeriodClosingStepType.EXPENSE_TRANSFER) == (amount.signum() > 0);
        return vouchers.create(fixture.user(), fixture.ledger(), new VoucherRequests.Create(fixture.period(),
                LocalDate.parse(fixture.periodCode() + "-15"), "记", null, "transfer facts", List.of(
                new VoucherRequests.Line(fixture.target(), debit ? "DEBIT" : "CREDIT", "CNY", amount.abs(), BigDecimal.ONE, "target"),
                new VoucherRequests.Line(fixture.capital(), debit ? "CREDIT" : "DEBIT", "CNY", amount.abs(), BigDecimal.ONE, "capital")))).id();
    }

    private void assertTransferFacts(TransferFixture fixture) throws Exception {
        for (int attempt = 0; attempt < 60 && !projection.status(fixture.ledger(), fixture.periodCode()).fresh(); attempt++) {
            projection.applyPendingBatch(200, 5000);
            Thread.sleep(25);
        }
        assertThat(projection.status(fixture.ledger(), fixture.periodCode()).fresh()).isTrue();
        assertThat(jdbc.queryForObject("""
                with facts as (
                    select source.account_id, sum(source.debit) debit, sum(source.credit) credit from (
                        select ob.account_id, ob.debit_base debit, ob.credit_base credit from opening_balance ob
                        join accounting_period p on p.ledger_id = ob.ledger_id and p.id = ob.period_id
                        where ob.ledger_id = ? and ob.confirmed and p.period_code <= ?
                        union all
                        select l.account_id, case when l.side = 'DEBIT' then l.base_amount else 0 end,
                            case when l.side = 'CREDIT' then l.base_amount else 0 end
                        from voucher v join voucher_line l on l.ledger_id = v.ledger_id and l.voucher_id = v.id
                        join accounting_period p on p.ledger_id = v.ledger_id and p.id = v.period_id
                        where v.ledger_id = ? and v.status = 'POSTED' and v.deleted_at is null and p.period_code <= ?
                    ) source group by source.account_id
                ), auxiliary as (
                    select account_id, sum(closing_debit_base) debit, sum(closing_credit_base) credit
                    from dimension_period_balance where ledger_id = ? and period_id = ? group by account_id
                )
                select count(*) from ledger_account a left join facts f on f.account_id = a.id
                left join account_period_balance b on b.ledger_id = a.ledger_id and b.account_id = a.id and b.period_id = ?
                left join auxiliary d on d.account_id = a.id
                where a.ledger_id = ? and not exists (select 1 from ledger_account child where child.ledger_id = a.ledger_id and child.parent_id = a.id)
                    and (coalesce(f.debit,0) <> coalesce(b.closing_debit_base,0) or coalesce(f.credit,0) <> coalesce(b.closing_credit_base,0)
                      or coalesce(f.debit,0) <> coalesce(d.debit,0) or coalesce(f.credit,0) <> coalesce(d.credit,0))
                """, Integer.class, fixture.ledger(), fixture.periodCode(), fixture.ledger(), fixture.periodCode(),
                fixture.ledger(), fixture.period(), fixture.period(), fixture.ledger())).isZero();
    }

    @Test
    void generatesExpenseAndRevenueTransfersIdempotently() {
        UUID user = UUID.randomUUID();
        UUID ledger = ledgers.create(new CurrentUserResolver.ResolvedUser(user, "test", user.toString()),
                new LedgerRequests.Create("period-closing", "SME", "v1", "CNY", LocalDate.of(2026, 1, 1), false)).id();
        UUID period = ledgers.periodId(ledger, "2026-01");
        UUID cash = accountId(ledger, "1001");
        UUID expense = account(ledger, "PERIOD_EXPENSE");
        UUID revenue = account(ledger, "OPERATING_REVENUE");
        vouchers.create(user, ledger, new VoucherRequests.Create(period, LocalDate.of(2026, 1, 10), "GENERAL", "1", "expense",
                List.of(line(expense, "DEBIT", "100"), line(cash, "CREDIT", "100"))));
        vouchers.create(user, ledger, new VoucherRequests.Create(period, LocalDate.of(2026, 1, 11), "GENERAL", "2", "revenue",
                List.of(line(cash, "DEBIT", "200"), line(revenue, "CREDIT", "200"))));

        PeriodClosingResponses.Step expenseStep = closing.generate(user, ledger, period, PeriodClosingStepType.EXPENSE_TRANSFER);
        PeriodClosingResponses.Step retry = closing.generate(user, ledger, period, PeriodClosingStepType.EXPENSE_TRANSFER);
        assertThat(expenseStep.status()).isEqualTo(PeriodClosingStepStatus.GENERATED);
        assertThat(retry.voucherId()).isEqualTo(expenseStep.voucherId());
        assertThat(closing.generate(user, ledger, period, PeriodClosingStepType.REVENUE_TRANSFER).status())
                .isEqualTo(PeriodClosingStepStatus.GENERATED);
        assertThat(jdbc.queryForObject("select count(*) from voucher where ledger_id = ? and source_type = 'PERIOD_CLOSING'",
                Long.class, ledger)).isEqualTo(2L);
    }

    @Test
    void statusDoesNotCreateOrUpdateStepsAndMissingStepsAreTransient() {
        UUID user = UUID.randomUUID();
        UUID ledger = ledgers.create(new CurrentUserResolver.ResolvedUser(user, "test", user.toString()),
                new LedgerRequests.Create("pure-closing-status", "SME", "v1", "CNY",
                        LocalDate.of(2026, 1, 1), false)).id();
        UUID period = ledgers.periodId(ledger, "2026-01");
        long before = stepWriteFingerprint(ledger, period);

        PeriodClosingResponses.Status first = closing.status(user, ledger, period);
        PeriodClosingResponses.Status second = closing.status(user, ledger, period);

        assertThat(first.steps()).isNotEmpty();
        assertThat(first.steps()).allSatisfy(step -> assertThat(step.status())
                .isIn(PeriodClosingStepStatus.PENDING, PeriodClosingStepStatus.NOT_REQUIRED,
                        PeriodClosingStepStatus.BLOCKED));
        assertThat(second.steps()).isEqualTo(first.steps());
        assertThat(stepWriteFingerprint(ledger, period)).isEqualTo(before);
        assertThat(jdbc.queryForObject("select count(*) from period_closing_step where ledger_id = ? and period_id = ?",
                Long.class, ledger, period)).isZero();
    }

    @Test
    void viewerAndAgentRepeatedAndConcurrentStatusReadsDoNotMutateClosingOwnership() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID ledger = ledgers.create(new CurrentUserResolver.ResolvedUser(owner, "owner", owner.toString()),
                new LedgerRequests.Create("closing-status-roles", "SME", "v1", "CNY",
                        LocalDate.of(2026, 1, 1), false)).id();
        UUID period = ledgers.periodId(ledger, "2026-01");
        createDepreciableAsset(owner, ledger, "FA-STATUS-1");
        PeriodClosingResponses.Step generated = closing.generate(
                owner, ledger, period, PeriodClosingStepType.DEPRECIATION);
        assertThat(generated.status()).isEqualTo(PeriodClosingStepStatus.GENERATED);

        UUID viewer = UUID.randomUUID();
        UUID agent = UUID.randomUUID();
        ledgers.create(new CurrentUserResolver.ResolvedUser(viewer, "viewer", viewer.toString()),
                new LedgerRequests.Create("viewer-identity", "SME", "v1", "CNY",
                        LocalDate.of(2026, 1, 1), false));
        ledgers.create(new CurrentUserResolver.ResolvedUser(agent, "agent", agent.toString()),
                new LedgerRequests.Create("agent-identity", "SME", "v1", "CNY",
                        LocalDate.of(2026, 1, 1), false));
        ledgers.addMember(owner, ledger, new LedgerRequests.AddMember(viewer, LedgerRole.VIEWER));
        ledgers.addMember(owner, ledger, new LedgerRequests.AddMember(agent, LedgerRole.AGENT));

        Map<String, TableFingerprint> before = closingStorageSnapshot(ledger);
        assertThat(closing.status(viewer, ledger, period).steps()).isNotEmpty();
        assertThat(closing.status(viewer, ledger, period).steps()).isNotEmpty();
        assertThat(closing.status(agent, ledger, period).steps()).isNotEmpty();
        assertThat(closing.status(agent, ledger, period).steps()).isNotEmpty();

        CyclicBarrier barrier = new CyclicBarrier(4);
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try {
            List<Future<PeriodClosingResponses.Status>> reads = List.of(
                    executor.submit(() -> concurrentStatus(barrier, viewer, ledger, period)),
                    executor.submit(() -> concurrentStatus(barrier, viewer, ledger, period)),
                    executor.submit(() -> concurrentStatus(barrier, agent, ledger, period)),
                    executor.submit(() -> concurrentStatus(barrier, agent, ledger, period)));
            for (Future<PeriodClosingResponses.Status> read : reads) {
                PeriodClosingResponses.Status status = read.get();
                assertThat(status.steps())
                        .filteredOn(step -> step.step() == PeriodClosingStepType.DEPRECIATION)
                        .singleElement().satisfies(step -> {
                    assertThat(step.status()).isEqualTo(PeriodClosingStepStatus.GENERATED);
                    assertThat(step.voucherId()).isEqualTo(generated.voucherId());
                });
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(closingStorageSnapshot(ledger)).isEqualTo(before);
    }

    @Test
    void concurrentFirstGenerationUpsertsOneStepAndOneSourceVoucher() throws Exception {
        UUID user = UUID.randomUUID();
        UUID ledger = ledgers.create(new CurrentUserResolver.ResolvedUser(user, "test", user.toString()),
                new LedgerRequests.Create("concurrent-closing-generate", "SME", "v1", "CNY",
                        LocalDate.of(2026, 1, 1), false)).id();
        UUID period = ledgers.periodId(ledger, "2026-01");
        UUID cash = accountId(ledger, "1001");
        UUID expense = account(ledger, "PERIOD_EXPENSE");
        vouchers.create(user, ledger, new VoucherRequests.Create(period, LocalDate.of(2026, 1, 10),
                "GENERAL", "CONCURRENT-1", "expense",
                List.of(line(expense, "DEBIT", "100"), line(cash, "CREDIT", "100"))));

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<PeriodClosingResponses.Step> first = executor.submit(() -> closing.generate(
                    user, ledger, period, PeriodClosingStepType.EXPENSE_TRANSFER));
            Future<PeriodClosingResponses.Step> second = executor.submit(() -> closing.generate(
                    user, ledger, period, PeriodClosingStepType.EXPENSE_TRANSFER));
            assertThat(second.get().voucherId()).isEqualTo(first.get().voucherId());
        } finally {
            executor.shutdownNow();
        }
        assertThat(jdbc.queryForObject("""
                select count(*) from period_closing_step
                where ledger_id = ? and period_id = ? and step_type = 'EXPENSE_TRANSFER'
                """, Long.class, ledger, period)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("""
                select count(*) from voucher
                where ledger_id = ? and source_type = 'PERIOD_CLOSING' and deleted_at is null
                """, Long.class, ledger)).isEqualTo(1L);
    }

    @Test
    void generatePersistsNotRequiredButStatusRemainsReadOnly() {
        UUID user = UUID.randomUUID();
        UUID ledger = ledgers.create(new CurrentUserResolver.ResolvedUser(user, "test", user.toString()),
                new LedgerRequests.Create("persist-not-required", "SME", "v1", "CNY",
                        LocalDate.of(2026, 1, 1), false)).id();
        UUID period = ledgers.periodId(ledger, "2026-01");

        assertThat(closing.generate(user, ledger, period, PeriodClosingStepType.EXPENSE_TRANSFER).status())
                .isEqualTo(PeriodClosingStepStatus.NOT_REQUIRED);
        assertThat(jdbc.queryForObject("""
                select status from period_closing_step
                where ledger_id = ? and period_id = ? and step_type = 'EXPENSE_TRANSFER'
                """, String.class, ledger, period)).isEqualTo("NOT_REQUIRED");
        long fingerprint = stepWriteFingerprint(ledger, period);
        closing.status(user, ledger, period);
        assertThat(stepWriteFingerprint(ledger, period)).isEqualTo(fingerprint);
    }

    @Test
    void resetTransferClearsOwnershipThenDeletesVoucherAndPersistsPending() {
        UUID user = UUID.randomUUID();
        UUID ledger = ledgers.create(new CurrentUserResolver.ResolvedUser(user, "test", user.toString()),
                new LedgerRequests.Create("reset-transfer", "SME", "v1", "CNY",
                        LocalDate.of(2026, 1, 1), false)).id();
        UUID period = ledgers.periodId(ledger, "2026-01");
        UUID cash = accountId(ledger, "1001");
        UUID expense = account(ledger, "PERIOD_EXPENSE");
        vouchers.create(user, ledger, new VoucherRequests.Create(period, LocalDate.of(2026, 1, 10),
                "GENERAL", "RESET-1", "expense",
                List.of(line(expense, "DEBIT", "100"), line(cash, "CREDIT", "100"))));
        UUID generated = closing.generate(user, ledger, period,
                PeriodClosingStepType.EXPENSE_TRANSFER).voucherId();

        PeriodClosingResponses.Step reset = closing.resetStep(user, ledger, period,
                PeriodClosingStepType.EXPENSE_TRANSFER, "correct source facts");

        assertThat(reset.status()).isEqualTo(PeriodClosingStepStatus.PENDING);
        assertThat(reset.voucherId()).isNull();
        assertThat(jdbc.queryForObject("select count(*) from voucher where id = ? and deleted_at is null",
                Long.class, generated)).isZero();
    }

    @Test
    void resetDepreciationClearsClosingReferenceBeforeOwnedRunCancellation() {
        UUID user = UUID.randomUUID();
        UUID ledger = ledgers.create(new CurrentUserResolver.ResolvedUser(user, "test", user.toString()),
                new LedgerRequests.Create("reset-depreciation", "SME", "v1", "CNY",
                        LocalDate.of(2026, 1, 1), false)).id();
        UUID period = ledgers.periodId(ledger, "2026-01");
        UUID cash = accountId(ledger, "1001");
        UUID category = fixedAssets.createCategory(user, ledger, new FixedAssetRequests.CategoryCreate(
                "FA-RESET", "reset depreciation", 36, BigDecimal.ZERO,
                cash, cash, cash, cash, cash, cash, cash)).id();
        fixedAssets.createAsset(user, ledger, new FixedAssetRequests.AssetCreate(
                category, "FA-RESET-1", "reset depreciation asset", BigDecimal.ONE,
                LocalDate.of(2025, 12, 1), new BigDecimal("10000"), BigDecimal.ZERO,
                36, BigDecimal.ZERO, BigDecimal.ZERO, 0, BigDecimal.ZERO,
                null, null, null, null, null, null, null, null, null, null));
        PeriodClosingResponses.Step generated = closing.generate(user, ledger, period,
                PeriodClosingStepType.DEPRECIATION);
        UUID runId = jdbc.queryForObject("""
                select id from fixed_asset_depreciation_run
                where ledger_id = ? and period_id = ? and voucher_id = ?
                """, UUID.class, ledger, period, generated.voucherId());

        PeriodClosingResponses.Step reset = closing.resetStep(user, ledger, period,
                PeriodClosingStepType.DEPRECIATION, "recalculate depreciation");

        assertThat(reset.status()).isEqualTo(PeriodClosingStepStatus.PENDING);
        assertThat(reset.voucherId()).isNull();
        assertThat(jdbc.queryForObject("select status from fixed_asset_depreciation_run where id = ?",
                String.class, runId)).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("select count(*) from voucher where id = ? and deleted_at is null",
                Long.class, generated.voucherId())).isZero();
    }

    @Test
    void repeatedDepreciationGenerationKeepsTheExistingOwnership() {
        UUID user = UUID.randomUUID();
        UUID ledger = ledgers.create(new CurrentUserResolver.ResolvedUser(user, "test", user.toString()),
                new LedgerRequests.Create("repeat-depreciation-generate", "SME", "v1", "CNY",
                        LocalDate.of(2026, 1, 1), false)).id();
        UUID period = ledgers.periodId(ledger, "2026-01");
        createDepreciableAsset(user, ledger, "FA-REPEAT-1");

        PeriodClosingResponses.Step first = closing.generate(
                user, ledger, period, PeriodClosingStepType.DEPRECIATION);
        PeriodClosingResponses.Step retry = closing.generate(
                user, ledger, period, PeriodClosingStepType.DEPRECIATION);

        assertThat(first.status()).isEqualTo(PeriodClosingStepStatus.GENERATED);
        assertThat(retry.status()).isEqualTo(PeriodClosingStepStatus.GENERATED);
        assertThat(retry.voucherId()).isEqualTo(first.voucherId());
        assertSingleDepreciationOwnership(ledger, period, first.voucherId());
    }

    @Test
    void concurrentDepreciationGenerationKeepsOneRunVoucherAndStepOwnership() throws Exception {
        UUID user = UUID.randomUUID();
        UUID ledger = ledgers.create(new CurrentUserResolver.ResolvedUser(user, "test", user.toString()),
                new LedgerRequests.Create("concurrent-depreciation-generate", "SME", "v1", "CNY",
                        LocalDate.of(2026, 1, 1), false)).id();
        UUID period = ledgers.periodId(ledger, "2026-01");
        createDepreciableAsset(user, ledger, "FA-CONCURRENT-1");

        ExecutorService executor = Executors.newFixedThreadPool(2);
        PeriodClosingResponses.Step first;
        PeriodClosingResponses.Step second;
        try {
            Future<PeriodClosingResponses.Step> firstFuture = executor.submit(() -> closing.generate(
                    user, ledger, period, PeriodClosingStepType.DEPRECIATION));
            Future<PeriodClosingResponses.Step> secondFuture = executor.submit(() -> closing.generate(
                    user, ledger, period, PeriodClosingStepType.DEPRECIATION));
            first = firstFuture.get();
            second = secondFuture.get();
        } finally {
            executor.shutdownNow();
        }

        assertThat(first.status()).isEqualTo(PeriodClosingStepStatus.GENERATED);
        assertThat(second.status()).isEqualTo(PeriodClosingStepStatus.GENERATED);
        assertThat(second.voucherId()).isEqualTo(first.voucherId());
        assertSingleDepreciationOwnership(ledger, period, first.voucherId());
    }

    @Test
    void rejectsYearEndStepOutsideDecember() {
        UUID user = UUID.randomUUID();
        UUID ledger = ledgers.create(new CurrentUserResolver.ResolvedUser(user, "test", user.toString()),
                new LedgerRequests.Create("period-closing-year", "SME", "v1", "CNY", LocalDate.of(2026, 1, 1), false)).id();
        UUID period = ledgers.periodId(ledger, "2026-01");
        assertThatThrownBy(() -> closing.generate(user, ledger, period, PeriodClosingStepType.YEAR_END_PROFIT_TRANSFER))
                .isInstanceOf(ApiProblemException.class)
                .extracting(e -> ((ApiProblemException) e).code()).isEqualTo("YEAR_END_STEP_NOT_ALLOWED");
    }

    @Test
    void closesWhenTrialBalanceIsBalancedEvenIfTransferStepsArePending() throws InterruptedException {
        UUID user = UUID.randomUUID();
        UUID ledger = ledgers.create(new CurrentUserResolver.ResolvedUser(user, "test", user.toString()),
                new LedgerRequests.Create("close-without-transfers", "SME", "v1", "CNY", LocalDate.of(2026, 1, 1), false)).id();
        UUID period = ledgers.periodId(ledger, "2026-01");
        UUID cash = accountId(ledger, "1001");
        UUID expense = account(ledger, "PERIOD_EXPENSE");
        UUID revenue = account(ledger, "OPERATING_REVENUE");
        vouchers.create(user, ledger, new VoucherRequests.Create(period, LocalDate.of(2026, 1, 10), "GENERAL", "1", "expense",
                List.of(line(expense, "DEBIT", "100"), line(cash, "CREDIT", "100"))));
        vouchers.create(user, ledger, new VoucherRequests.Create(period, LocalDate.of(2026, 1, 11), "GENERAL", "2", "revenue",
                List.of(line(cash, "DEBIT", "200"), line(revenue, "CREDIT", "200"))));

        PeriodClosingResponses.Status status = statusAfterProjectionIsReady(user, ledger, period);
        assertThat(status.trialBalance().balanced()).isTrue();
        assertThat(status.steps()).anySatisfy(step -> assertThat(step.step())
                .isEqualTo(PeriodClosingStepType.EXPENSE_TRANSFER));
        assertThat(status.blockers()).extracting(PeriodClosingResponses.Blocker::code)
                .doesNotContain("PERIOD_CLOSING_INCOMPLETE");
        assertThat(status.canClose()).isTrue();
        assertThat(ledgers.closePeriod(user, ledger, period,
                new LedgerRequests.PeriodAction("month end")).status()).isEqualTo("CLOSED");
    }

    @Test
    void detectsExistingPostedTransferVoucherWithoutRequiringPeriodClosingStepRecord() {
        UUID user = UUID.randomUUID();
        UUID ledger = ledgers.create(new CurrentUserResolver.ResolvedUser(user, "test", user.toString()),
                new LedgerRequests.Create("detect-existing-transfer", "SME", "v1", "CNY", LocalDate.of(2026, 1, 1), false)).id();
        UUID period = ledgers.periodId(ledger, "2026-01");
        UUID cash = accountId(ledger, "1001");
        UUID expense = account(ledger, "PERIOD_EXPENSE");
        UUID revenue = account(ledger, "OPERATING_REVENUE");
        vouchers.create(user, ledger, new VoucherRequests.Create(period, LocalDate.of(2026, 1, 10), "GENERAL", "1", "expense",
                List.of(line(expense, "DEBIT", "100"), line(cash, "CREDIT", "100"))));
        vouchers.create(user, ledger, new VoucherRequests.Create(period, LocalDate.of(2026, 1, 11), "GENERAL", "2", "revenue",
                List.of(line(cash, "DEBIT", "200"), line(revenue, "CREDIT", "200"))));

        generatedVouchers.createGenerated(user, ledger, new VoucherRequests.Create(period, LocalDate.of(2026, 1, 31),
                        "GENERAL", "3", "carry forward", List.of(
                        line(expense, "CREDIT", "100"), line(cash, "DEBIT", "100"),
                        line(revenue, "DEBIT", "200"), line(cash, "CREDIT", "200"))),
                "detect-existing-transfer-voucher", "PERIOD_CLOSING", UUID.randomUUID());

        PeriodClosingResponses.Status status = closing.status(user, ledger, period);
        assertThat(status.steps()).allSatisfy(step -> assertThat(step.status())
                .isEqualTo(PeriodClosingStepStatus.NOT_REQUIRED));
        assertThat(status.blockers()).extracting(PeriodClosingResponses.Blocker::code)
                .doesNotContain("PERIOD_CLOSING_INCOMPLETE");
    }

    @Test
    void closesEvenWhenFixedAssetDepreciationIsPending() throws InterruptedException {
        UUID user = UUID.randomUUID();
        UUID ledger = ledgers.create(new CurrentUserResolver.ResolvedUser(user, "test", user.toString()),
                new LedgerRequests.Create("close-with-pending-depreciation", "SME", "v1", "CNY", LocalDate.of(2026, 1, 1), false)).id();
        UUID period = ledgers.periodId(ledger, "2026-01");
        UUID cash = accountId(ledger, "1001");
        UUID category = fixedAssets.createCategory(user, ledger, new FixedAssetRequests.CategoryCreate(
                "FA-CLOSE", "close pending depreciation", 36, BigDecimal.ZERO,
                cash, cash, cash, cash, cash, cash, cash)).id();
        fixedAssets.createAsset(user, ledger, new FixedAssetRequests.AssetCreate(
                category, "FA-0001", "close pending depreciation asset", BigDecimal.ONE,
                LocalDate.of(2025, 12, 1), new BigDecimal("10000"), BigDecimal.ZERO,
                36, BigDecimal.ZERO, BigDecimal.ZERO, 0, BigDecimal.ZERO,
                null, null, null, null, null, null, null, null, null, null));

        assertThat(fixedAssets.periodBlockers(user, ledger, period)).isNotEmpty();
        PeriodClosingResponses.Status status = statusAfterProjectionIsReady(user, ledger, period);
        assertThat(status.blockers()).extracting(PeriodClosingResponses.Blocker::code)
                .doesNotContain("FIXED_ASSET_DEPRECIATION_INCOMPLETE");
        assertThat(status.canClose()).isTrue();
        assertThat(ledgers.closePeriod(user, ledger, period,
                new LedgerRequests.PeriodAction("month end")).status()).isEqualTo("CLOSED");
    }

    private UUID account(UUID ledger, String category) {
        defaultCashItem = cashItem(ledger);
        return jdbc.queryForObject("select id from ledger_account where ledger_id = ? and category = ? and status = 'ACTIVE' "
                + "and not exists (select 1 from ledger_account child where child.ledger_id = ledger_account.ledger_id and child.parent_id = ledger_account.id) "
                + "order by code limit 1", UUID.class, ledger, category);
    }

    private UUID accountId(UUID ledger, String code) {
        defaultCashItem = cashItem(ledger);
        return ledgers.accountId(ledger, code);
    }

    private UUID cashItem(UUID ledger) {
        List<UUID> items = jdbc.queryForList(
                "select id from cash_flow_item where ledger_id = ? and code = 'SME_CF_01_SALES_RECEIPTS'",
                UUID.class, ledger);
        return items.isEmpty() ? null : items.getFirst();
    }

    private VoucherRequests.Line line(UUID account, String side, String amount) {
        return new VoucherRequests.Line(account, side, "CNY", new BigDecimal(amount), BigDecimal.ONE,
                "line", defaultCashItem, null, null, null);
    }

    private void createDepreciableAsset(UUID user, UUID ledger, String assetCode) {
        UUID cash = accountId(ledger, "1001");
        UUID category = fixedAssets.createCategory(user, ledger, new FixedAssetRequests.CategoryCreate(
                "FA-GENERATE", "depreciation generation", 36, BigDecimal.ZERO,
                cash, cash, cash, cash, cash, cash, cash)).id();
        fixedAssets.createAsset(user, ledger, new FixedAssetRequests.AssetCreate(
                category, assetCode, "depreciation generation asset", BigDecimal.ONE,
                LocalDate.of(2025, 12, 1), new BigDecimal("10000"), BigDecimal.ZERO,
                36, BigDecimal.ZERO, BigDecimal.ZERO, 0, BigDecimal.ZERO,
                null, null, null, null, null, null, null, null, null, null));
    }

    private void assertSingleDepreciationOwnership(UUID ledger, UUID period, UUID voucherId) {
        assertThat(jdbc.queryForObject("""
                select count(*) from period_closing_step step
                join fixed_asset_depreciation_run run
                  on run.ledger_id = step.ledger_id and run.period_id = step.period_id
                 and run.voucher_id = step.voucher_id
                join voucher on voucher.ledger_id = step.ledger_id and voucher.id = step.voucher_id
                where step.ledger_id = ? and step.period_id = ? and step.step_type = 'DEPRECIATION'
                  and step.status = 'GENERATED' and step.voucher_id = ?
                  and run.status = 'POSTED' and voucher.deleted_at is null
                """, Long.class, ledger, period, voucherId)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("""
                select count(*) from fixed_asset_depreciation_run
                where ledger_id = ? and period_id = ? and status = 'POSTED'
                """, Long.class, ledger, period)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("""
                select count(*) from voucher
                where ledger_id = ? and id = ? and source_type = 'FIXED_ASSET_DEPRECIATION'
                  and deleted_at is null
                """, Long.class, ledger, voucherId)).isEqualTo(1L);
    }

    private PeriodClosingResponses.Status concurrentStatus(
            CyclicBarrier barrier, UUID actor, UUID ledger, UUID period) {
        try {
            barrier.await();
            return closing.status(actor, ledger, period);
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private Map<String, TableFingerprint> closingStorageSnapshot(UUID ledger) {
        Map<String, TableFingerprint> snapshot = new LinkedHashMap<>();
        for (String table : List.of(
                "period_closing_step",
                "period_closing_setting",
                "voucher",
                "voucher_line",
                "fixed_asset_depreciation_run",
                "fixed_asset_depreciation_line",
                "audit_revision")) {
            snapshot.put(table, tableFingerprint(table, ledger));
        }
        return Map.copyOf(snapshot);
    }

    private TableFingerprint tableFingerprint(String table, UUID ledger) {
        String sql = """
                select count(*) row_count,
                    md5(coalesce(string_agg(row_to_json(snapshot_row)::text, '|'
                        order by row_to_json(snapshot_row)::text), '')) content_hash
                from (select * from %s where ledger_id = ?) snapshot_row
                """.formatted(table);
        return jdbc.queryForObject(sql, (rs, row) ->
                new TableFingerprint(rs.getLong("row_count"), rs.getString("content_hash")), ledger);
    }

    private long stepWriteFingerprint(UUID ledger, UUID period) {
        return jdbc.queryForObject("""
                select coalesce(sum(hashtext(id::text || ':' || status || ':' || updated_at::text)), 0)
                from period_closing_step where ledger_id = ? and period_id = ?
                """, Long.class, ledger, period);
    }

    private record TableFingerprint(long rowCount, String contentHash) { }

    private PeriodClosingResponses.Status statusAfterProjectionIsReady(UUID user, UUID ledger, UUID period)
            throws InterruptedException {
        for (int attempt = 0; attempt < 60; attempt++) {
            projection.applyPendingBatch(200, 5000);
            PeriodClosingResponses.Status status = closing.status(user, ledger, period);
            boolean projectionReady = status.blockers().stream()
                    .noneMatch(blocker -> "BALANCE_PROJECTION_NOT_READY".equals(blocker.code()));
            if (projectionReady) return status;
            Thread.sleep(250);
        }
        return closing.status(user, ledger, period);
    }
}
