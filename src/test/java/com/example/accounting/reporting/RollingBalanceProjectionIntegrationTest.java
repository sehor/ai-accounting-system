package com.example.accounting.reporting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.accounting.exchange.KingdeeExchange;
import com.example.accounting.identity.CurrentUserResolver;
import com.example.accounting.ledger.LedgerRequests;
import com.example.accounting.ledger.LedgerResponses;
import com.example.accounting.ledger.LedgerService;
import com.example.accounting.reporting.internal.persistence.BalanceSnapshotRebuilder;
import com.example.accounting.reporting.internal.port.BalanceProjectionRepository;
import com.example.accounting.reporting.internal.port.BalanceRebuildRepository;
import com.example.accounting.shared.balance.BalanceProjectionService;
import com.example.accounting.voucher.VoucherRequests;
import com.example.accounting.voucher.VoucherResponses;
import com.example.accounting.voucher.VoucherService;
import com.example.accounting.shared.web.ApiProblemException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(properties = "accounting.balance.worker-enabled=false")
class RollingBalanceProjectionIntegrationTest {

    @Autowired
    private LedgerService ledgers;

    @Autowired
    private VoucherService vouchers;

    @Autowired
    private BalanceSnapshotRebuilder snapshotRebuilder;

    @Autowired
    private BalanceProjectionRepository projection;

    @Autowired
    private ReportingService reports;

    @Autowired
    private BalanceRebuildService rebuilds;

    @Autowired
    private BalanceRebuildRepository rebuildRepository;

    @Autowired
    private BalanceProjectionService balanceProjectionService;

    @Autowired
    private KingdeeExchange kingdeeExchange;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private org.springframework.transaction.PlatformTransactionManager transactions;

    /** Detailed cash flow item attached to test lines so external cash vouchers stay classified. */
    private UUID defaultCashItem;

    @Test
    void voucherCommandsWaitForLedgerBeforeTakingPeriodLocks() throws Exception {
        for (String action : List.of("CREATE", "UPDATE", "DELETE")) {
            UUID actor = UUID.randomUUID();
            UUID ledger = ledgers.create(new CurrentUserResolver.ResolvedUser(actor, "lock-order", actor.toString()),
                    new LedgerRequests.Create("deterministic lock order", "SME", "v1", "CNY", LocalDate.of(2026, 1, 1), false)).id();
            UUID january = period(ledger, "2026-01");
            UUID cash = account(ledger, "1001");
            UUID capital = account(ledger, "3001");
            var initial = new VoucherRequests.Create(january, LocalDate.of(2026, 1, 15), "记", null,
                    "lock-order fixture", List.of(line(cash, "DEBIT", "100"), line(capital, "CREDIT", "100")));
            var previous = action.equals("CREATE") ? null : vouchers.create(actor, ledger, initial);
            var changed = new VoucherRequests.Update(previous == null ? 0L : previous.version(), january, LocalDate.of(2026, 1, 15),
                    "记", previous == null ? "1" : previous.voucherNumber(), "lock-order update",
                    List.of(line(cash, "DEBIT", "50"), line(capital, "CREDIT", "50")));
            var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
            var started = new java.util.concurrent.CountDownLatch(1);
            var writerPid = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.Future<?> writing = null;
            RuntimeException periodLockFailure = null;
            try (var connection = jdbc.getDataSource().getConnection()) {
                connection.setAutoCommit(false);
                var holder = new JdbcTemplate(new org.springframework.jdbc.datasource.SingleConnectionDataSource(connection, true));
                Integer holderPid = holder.queryForObject("select pg_backend_pid()", Integer.class);
                holder.queryForObject("select id from ledger where id = ? for update", UUID.class, ledger);
                try {
                    writing = executor.submit(() -> new org.springframework.transaction.support.TransactionTemplate(transactions).execute(status -> {
                        writerPid.set(jdbc.queryForObject("select pg_backend_pid()", Integer.class));
                        started.countDown();
                        return switch (action) {
                            case "CREATE" -> vouchers.create(actor, ledger, initial);
                            case "UPDATE" -> vouchers.update(actor, ledger, previous.id(), changed);
                            case "DELETE" -> { vouchers.delete(actor, ledger, previous.id()); yield null; }
                            default -> throw new IllegalStateException(action);
                        };
                    }));
                    assertThat(started.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                    boolean waitsForHolder = false;
                    for (int attempt = 0; attempt < 250; attempt++) {
                        waitsForHolder = Boolean.TRUE.equals(holder.queryForObject(
                                "select ? = any(pg_blocking_pids(?))", Boolean.class, holderPid, writerPid.get()));
                        if (waitsForHolder) break;
                        Thread.sleep(20);
                    }
                    assertThat(waitsForHolder).as("writer must reach the held ledger lock").isTrue();
                    holder.execute("set local lock_timeout = '250ms'");
                    try {
                        holder.queryForObject("select id from accounting_period where ledger_id = ? and id = ? for update",
                                UUID.class, ledger, january);
                    } catch (RuntimeException failure) {
                        periodLockFailure = failure;
                    }
                } finally {
                    // Release A before waiting for B, including the pre-fix timeout case.
                    connection.rollback();
                    if (writing != null) writing.get(10, java.util.concurrent.TimeUnit.SECONDS);
                }
            } finally {
                executor.shutdownNow();
            }
            assertThat(periodLockFailure).as(action + " must not hold the period while waiting for the ledger").isNull();
            assertThat(jdbc.queryForObject("select count(*) from voucher where ledger_id = ?", Integer.class, ledger))
                    .isEqualTo(action.equals("DELETE") ? 0 : 1);
        }
    }






    @Test
    void deletingPostedVoucherRecomputesItsPeriodAndLaterBalances() {
        UUID actorId = UUID.randomUUID();
        UUID ledgerId = ledgers.create(new CurrentUserResolver.ResolvedUser(actorId, "voucher-delete", actorId.toString()),
                new LedgerRequests.Create("voucher deletion balance", "SME", "v1", "CNY",
                        LocalDate.of(2026, 1, 1), false)).id();
        UUID capital = account(ledgerId, "3001");
        UUID payable = account(ledgerId, "2202");
        LedgerResponses.Account removed = ledgers.createAccount(actorId, ledgerId,
                new LedgerRequests.AccountCreate("220201", "Deleted voucher payable", "CURRENT_LIABILITY", "CREDIT",
                        payable, false, null, false, null, List.of()));
        LedgerResponses.Account retained = ledgers.createAccount(actorId, ledgerId,
                new LedgerRequests.AccountCreate("220202", "Retained voucher payable", "CURRENT_LIABILITY", "CREDIT",
                        payable, false, null, false, null, List.of()));
        vouchers.create(actorId, ledgerId, new VoucherRequests.Create(period(ledgerId, "2026-01"),
                LocalDate.of(2026, 1, 15), "记", "1", "January payable",
                List.of(line(capital, "DEBIT", "40"), line(retained.id(), "CREDIT", "40"))));
        var voucher = vouchers.create(actorId, ledgerId, new VoucherRequests.Create(period(ledgerId, "2026-02"),
                LocalDate.of(2026, 2, 15), "记", "1", "February payable",
                List.of(line(capital, "DEBIT", "100"), line(removed.id(), "CREDIT", "100"))));
        assertBalance(ledgerId, "2026-02", removed.id(), "0", "0", "0", "100");
        assertBalance(ledgerId, "2026-02", payable, "0", "40", "0", "140");
        assertBalance(ledgerId, "2026-03", payable, "0", "140", "0", "140");

        voucher = vouchers.update(actorId, ledgerId, voucher.id(), new VoucherRequests.Update(voucher.version(),
                period(ledgerId, "2026-02"), LocalDate.of(2026, 2, 15), "记", voucher.voucherNumber(), "Updated payable",
                List.of(line(capital, "DEBIT", "125"), line(removed.id(), "CREDIT", "125"))));
        assertBalance(ledgerId, "2026-02", removed.id(), "0", "0", "0", "125");
        assertBalance(ledgerId, "2026-03", payable, "0", "165", "0", "165");

        vouchers.delete(actorId, ledgerId, voucher.id());

        assertThat(state(ledgerId, "2026-02").get("applied"))
                .isEqualTo(state(ledgerId, "2026-02").get("enqueued"));
        for (String month : List.of("2026-02", "2026-03")) {
            assertThat(reports.trialBalance(actorId, ledgerId, month, true))
                    .filteredOn(line -> line.accountId().equals(payable)).singleElement().satisfies(line -> {
                        assertThat(line.periodCredit()).isZero();
                        assertThat(line.closingCredit()).isEqualByComparingTo("40");
                    });
        }
        assertBalance(ledgerId, "2026-01", payable, "0", "0", "0", "40");
        assertBalance(ledgerId, "2026-02", payable, "0", "40", "0", "40");
        assertBalance(ledgerId, "2026-03", payable, "0", "40", "0", "40");
        assertThat(jdbc.queryForObject("""
                select count(*) from account_period_balance where ledger_id = ? and account_id = ?
                """, Long.class, ledgerId, removed.id())).isZero();
        assertThat(jdbc.queryForObject("""
                select count(*) from balance_projection_event where ledger_id = ? and aggregate_type = 'VOUCHER'
                """, Long.class, ledgerId)).isZero();
        assertThat(projection.status(ledgerId, "2026-03").fresh()).isTrue();
        ledgers.deleteAccount(actorId, ledgerId, removed.id(), removed.version());
        assertBalance(ledgerId, "2026-03", payable, "0", "40", "0", "40");
    }

    @Test
    void rollsBackVoucherWritesWhenALaterPeriodCannotBeRecomputed() {
        UUID actorId = UUID.randomUUID();
        UUID ledgerId = ledgers.create(new CurrentUserResolver.ResolvedUser(actorId, "projection-rollback", actorId.toString()),
                new LedgerRequests.Create("synchronous projection rollback", "SME", "v1", "CNY",
                        LocalDate.of(2026, 1, 1), false)).id();
        UUID february = period(ledgerId, "2026-02");
        UUID cash = account(ledgerId, "1001");
        UUID capital = account(ledgerId, "3001");
        LocalDate date = LocalDate.of(2026, 2, 15);
        var voucher = vouchers.create(actorId, ledgerId, new VoucherRequests.Create(february, date, "记", "1", "Original",
                List.of(line(cash, "DEBIT", "50"), line(capital, "CREDIT", "50"))));
        var revisionCount = vouchers.listRevisions(actorId, ledgerId, voucher.id()).size();
        var before = state(ledgerId, "2026-02");
        jdbc.execute("""
                create function reject_later_balance() returns trigger language plpgsql as $$
                begin raise exception 'simulated later balance failure'; end $$
                """);
        jdbc.execute("""
                create trigger reject_later_balance_write before insert or update on account_period_balance
                for each row when (new.period_id = '%s') execute function reject_later_balance()
                """.formatted(period(ledgerId, "2026-03")));
        jdbc.execute("""
                create trigger reject_later_balance_delete before delete on account_period_balance
                for each row when (old.period_id = '%s') execute function reject_later_balance()
                """.formatted(period(ledgerId, "2026-03")));
        try {
            var lines = List.of(line(cash, "DEBIT", "80"), line(capital, "CREDIT", "80"));
            assertThatThrownBy(() -> vouchers.create(actorId, ledgerId,
                    new VoucherRequests.Create(february, date, "记", "2", "Rejected create", lines)))
                    .hasMessageContaining("simulated later balance failure");
            assertThatThrownBy(() -> vouchers.update(actorId, ledgerId, voucher.id(),
                    new VoucherRequests.Update(voucher.version(), february, date, "记", "1", "Rejected update", lines)))
                    .hasMessageContaining("simulated later balance failure");
            assertThatThrownBy(() -> vouchers.delete(actorId, ledgerId, voucher.id()))
                    .hasMessageContaining("simulated later balance failure");

            assertThat(vouchers.list(actorId, ledgerId)).singleElement().satisfies(actual -> {
                assertThat(actual.id()).isEqualTo(voucher.id());
                assertThat(actual.version()).isEqualTo(voucher.version());
                assertThat(actual.summary()).isEqualTo("Original");
            });
            assertThat(vouchers.listRevisions(actorId, ledgerId, voucher.id())).hasSize(revisionCount);
            assertThat(state(ledgerId, "2026-02")).isEqualTo(before);
            assertBalance(ledgerId, "2026-02", cash, "0", "0", "50", "0");
            assertBalance(ledgerId, "2026-03", cash, "50", "0", "50", "0");
        } finally {
            jdbc.execute("drop trigger reject_later_balance_write on account_period_balance");
            jdbc.execute("drop trigger reject_later_balance_delete on account_period_balance");
            jdbc.execute("drop function reject_later_balance()");
        }
    }

    @Test
    void rollsBackPostedVoucherWhenBalanceWriteFails() {
        UUID actorId = UUID.randomUUID();
        UUID ledgerId = ledgers.create(new CurrentUserResolver.ResolvedUser(
                        actorId, "projection-rollback", actorId.toString()),
                new LedgerRequests.Create("projection rollback", "SME", "v1", "CNY",
                        LocalDate.of(2022, 1, 1), false)).id();
        UUID periodId = period(ledgerId, "2022-01");
        UUID cash = account(ledgerId, "1001");
        UUID capital = account(ledgerId, "3001");
        jdbc.execute("""
                create function reject_balance_write() returns trigger language plpgsql as $$
                begin raise exception 'simulated balance write failure'; end $$
                """);
        jdbc.execute("""
                create trigger reject_balance_write before insert on account_period_balance
                for each row when (new.period_id = '%s') execute function reject_balance_write()
                """.formatted(periodId));
        try {
            assertThatThrownBy(() -> vouchers.create(actorId, ledgerId, new VoucherRequests.Create(
                    periodId, LocalDate.of(2022, 1, 10), "GENERAL", "rollback-1", "must rollback",
                    List.of(line(cash, "DEBIT", "50"), line(capital, "CREDIT", "50")))))
                    .hasMessageContaining("simulated balance write failure");
            assertThat(jdbc.queryForObject("""
                    select count(*) from voucher where ledger_id = ? and voucher_number = 'rollback-1'
                    """, Long.class, ledgerId)).isZero();
        } finally {
            jdbc.execute("drop trigger reject_balance_write on account_period_balance");
            jdbc.execute("drop function reject_balance_write()");
        }
    }

    @Test
    void rejectsSingleAndBatchVoucherWritesDuringActiveRebuildOrFailureWithoutOverwritingState() {
        UUID actorId = UUID.randomUUID();
        UUID ledgerId = ledgers.create(new CurrentUserResolver.ResolvedUser(
                        actorId, "guard-test", actorId.toString()),
                new LedgerRequests.Create("balance guard", "SME", "v1", "CNY",
                        LocalDate.of(2026, 1, 1), false)).id();
        UUID january = period(ledgerId, "2026-01");
        UUID july = period(ledgerId, "2026-07");
        UUID cash = account(ledgerId, "1001");
        UUID capital = account(ledgerId, "3001");

        var janVoucher = vouchers.create(actorId, ledgerId, new VoucherRequests.Create(
                january, LocalDate.of(2026, 1, 10), "记", "1", "January original",
                List.of(line(cash, "DEBIT", "100"), line(capital, "CREDIT", "100"))));

        // Case 1: Restored / full rebuild queued (period 1 is REBUILDING).
        balanceProjectionService.initializeRestoredLedger(ledgerId, actorId);
        var janRequest = new VoucherRequests.Create(
                january, LocalDate.of(2026, 1, 15), "记", "2", "Blocked during full rebuild",
                List.of(line(cash, "DEBIT", "20"), line(capital, "CREDIT", "20")));
        assertThatThrownBy(() -> vouchers.create(actorId, ledgerId, janRequest))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        error -> assertThat(error.code()).isEqualTo("BALANCE_PROJECTION_REBUILDING"));
        assertThatThrownBy(() -> vouchers.createBatch(actorId, ledgerId,
                List.of(new VoucherService.BatchCreateItem(janRequest, "blocked-batch:1"))))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        error -> assertThat(error.code()).isEqualTo("BALANCE_PROJECTION_REBUILDING"));
        assertThat(periodStatus(ledgerId, "2026-01")).isEqualTo("REBUILDING");
        while (rebuildRepository.processNextJob()) { }
        assertThat(periodStatus(ledgerId, "2026-01")).isEqualTo("READY");

        // Case 2: Partial rebuild starting in July queued -> both July and January writes are blocked.
        rebuilds.request(actorId, ledgerId, new BalanceRebuildRequests.Create("2026-07", "2026-07", "July rebuild"));
        var julyRequest = new VoucherRequests.Create(
                july, LocalDate.of(2026, 7, 10), "记", "1", "Blocked in July",
                List.of(line(cash, "DEBIT", "30"), line(capital, "CREDIT", "30")));
        assertThatThrownBy(() -> vouchers.create(actorId, ledgerId, julyRequest))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        error -> assertThat(error.code()).isEqualTo("BALANCE_PROJECTION_REBUILDING"));
        assertThatThrownBy(() -> vouchers.update(actorId, ledgerId, janVoucher.id(), new VoucherRequests.Update(
                janVoucher.version(), january, janVoucher.voucherDate(), "记", janVoucher.voucherNumber(),
                "Blocked Jan update", List.of(line(cash, "DEBIT", "120"), line(capital, "CREDIT", "120")))))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        error -> assertThat(error.code()).isEqualTo("BALANCE_PROJECTION_REBUILDING"));
        assertThat(periodStatus(ledgerId, "2026-07")).isEqualTo("REBUILDING");

        // Case 3: July rebuild FAILS -> editing January (propagates to July) is rejected and July stays FAILED.
        jdbc.execute("""
                create function reject_july_rebuild() returns trigger language plpgsql as $$
                begin raise exception 'simulated July rebuild failure'; end $$
                """);
        jdbc.execute("""
                create trigger reject_july_rebuild before insert on account_period_balance
                for each row when (new.period_id = '%s') execute function reject_july_rebuild()
                """.formatted(july));
        try {
            assertThatThrownBy(() -> rebuildRepository.processNextJob())
                    .hasMessageContaining("simulated July rebuild failure");
            rebuildRepository.failRunningJob();
        } finally {
            jdbc.execute("drop trigger reject_july_rebuild on account_period_balance");
            jdbc.execute("drop function reject_july_rebuild()");
        }
        assertThat(periodStatus(ledgerId, "2026-07")).isEqualTo("FAILED");
        assertThatThrownBy(() -> vouchers.update(actorId, ledgerId, janVoucher.id(), new VoucherRequests.Update(
                janVoucher.version(), january, janVoucher.voucherDate(), "记", janVoucher.voucherNumber(),
                "Must not whitewash July FAILED", List.of(line(cash, "DEBIT", "150"), line(capital, "CREDIT", "150")))))
                .isInstanceOfSatisfying(ApiProblemException.class, error -> {
                    assertThat(error.code()).isEqualTo("BALANCE_PROJECTION_FAILED");
                    assertThat(error.getMessage()).contains("2026-07").contains("BALANCE_REBUILD_FAILED");
                });
        assertThatThrownBy(() -> vouchers.createBatch(actorId, ledgerId,
                List.of(new VoucherService.BatchCreateItem(janRequest, "blocked-failed:1"))))
                .isInstanceOfSatisfying(ApiProblemException.class, error -> {
                    assertThat(error.code()).isEqualTo("BALANCE_PROJECTION_FAILED");
                    assertThat(error.getMessage()).contains("2026-07").contains("BALANCE_REBUILD_FAILED");
                });
        assertThat(periodStatus(ledgerId, "2026-07")).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("""
                select last_error_code from balance_projection_state
                where ledger_id = ? and period_id = ?
                """, String.class, ledgerId, july)).isEqualTo("BALANCE_REBUILD_FAILED");

        // Case 4: After recovery rebuild succeeds, single and batch writes work again.
        rebuilds.request(actorId, ledgerId, new BalanceRebuildRequests.Create("2026-07", "2026-07", "Recover July"));
        while (rebuildRepository.processNextJob()) { }
        assertThat(periodStatus(ledgerId, "2026-07")).isEqualTo("READY");
        vouchers.create(actorId, ledgerId, julyRequest);
        vouchers.createBatch(actorId, ledgerId,
                List.of(new VoucherService.BatchCreateItem(janRequest, "recovered-batch:1")));
        assertBalance(ledgerId, "2026-07", cash, "120", "0", "150", "0");
    }

    @Test
    void batchCreateMatchesSingleCreateAcrossPeriodsDimensionsAndCurrencies() {
        UUID actorId = UUID.randomUUID();
        UUID singleLedger = ledgers.create(new CurrentUserResolver.ResolvedUser(
                        actorId, "single-parity", actorId.toString()),
                new LedgerRequests.Create("single parity", "SME", "v1", "CNY",
                        LocalDate.of(2026, 1, 1), false)).id();
        UUID batchLedger = ledgers.create(new CurrentUserResolver.ResolvedUser(
                        actorId, "batch-parity", actorId.toString()),
                new LedgerRequests.Create("batch parity", "SME", "v1", "CNY",
                        LocalDate.of(2026, 1, 1), false)).id();

        var singleRequests = createDimensionSampleRequests(actorId, singleLedger);
        var batchRequests = createDimensionSampleRequests(actorId, batchLedger);

        for (int i = 0; i < singleRequests.size(); i++) {
            vouchers.create(actorId, singleLedger, singleRequests.get(i), "parity:" + i);
        }
        List<VoucherService.BatchCreateItem> batchItems = java.util.stream.IntStream.range(0, batchRequests.size())
                .mapToObj(i -> new VoucherService.BatchCreateItem(batchRequests.get(i), "parity:" + i))
                .toList();
        var batchResult = vouchers.createBatch(actorId, batchLedger, batchItems);
        assertThat(batchResult).hasSize(batchRequests.size());

        // Idempotent replay produces no duplicate vouchers or balance drift.
        var replayResult = vouchers.createBatch(actorId, batchLedger, batchItems);
        assertThat(replayResult).extracting(VoucherResponses.Voucher::id)
                .containsExactlyElementsOf(batchResult.stream().map(VoucherResponses.Voucher::id).toList());

        for (String month : List.of("2026-01", "2026-02", "2026-03", "2026-04", "2026-06")) {
            assertThat(accountBalanceSnapshot(batchLedger, month))
                    .isEqualTo(accountBalanceSnapshot(singleLedger, month));
            assertThat(dimensionBalanceSnapshot(batchLedger, month))
                    .isEqualTo(dimensionBalanceSnapshot(singleLedger, month));
        }
    }

    @Test
    void batchCreateAndKingdeeImportRollBackAtomicallyOnMidBatchAndBalanceFailures() throws Exception {
        UUID actorId = UUID.randomUUID();
        UUID ledgerId = ledgers.create(new CurrentUserResolver.ResolvedUser(
                        actorId, "batch-atomic", actorId.toString()),
                new LedgerRequests.Create("batch atomic", "SME", "v1", "CNY",
                        LocalDate.of(2026, 1, 1), false)).id();
        UUID jan = period(ledgerId, "2026-01");
        UUID feb = period(ledgerId, "2026-02");
        UUID mar = period(ledgerId, "2026-03");
        UUID cash = account(ledgerId, "1001");
        UUID capital = account(ledgerId, "3001");

        // Mid-batch failure (second voucher unbalanced) -> 0 vouchers persisted.
        var validVoucher = new VoucherRequests.Create(jan, LocalDate.of(2026, 1, 10), "记", "1", "Valid first",
                List.of(line(cash, "DEBIT", "50"), line(capital, "CREDIT", "50")));
        var invalidVoucher = new VoucherRequests.Create(feb, LocalDate.of(2026, 2, 10), "记", "1", "Unbalanced second",
                List.of(line(cash, "DEBIT", "50"), line(capital, "CREDIT", "40")));
        assertThatThrownBy(() -> vouchers.createBatch(actorId, ledgerId, List.of(
                new VoucherService.BatchCreateItem(validVoucher, "mid-fail:1"),
                new VoucherService.BatchCreateItem(invalidVoucher, "mid-fail:2"))))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        error -> assertThat(error.code()).isEqualTo("VOUCHER_NOT_BALANCED"));
        assertThat(vouchers.list(actorId, ledgerId)).isEmpty();
        assertThat(jdbc.queryForObject("select count(*) from account_period_balance where ledger_id = ?",
                Long.class, ledgerId)).isZero();

        // End-of-batch balance recomputation failure -> 0 vouchers persisted.
        var secondValid = new VoucherRequests.Create(feb, LocalDate.of(2026, 2, 10), "记", "1", "Valid second",
                List.of(line(cash, "DEBIT", "75"), line(capital, "CREDIT", "75")));
        jdbc.execute("""
                create function reject_batch_march_balance() returns trigger language plpgsql as $$
                begin raise exception 'simulated batch march balance failure'; end $$
                """);
        jdbc.execute("""
                create trigger reject_batch_march_balance before insert on account_period_balance
                for each row when (new.period_id = '%s') execute function reject_batch_march_balance()
                """.formatted(mar));
        try {
            assertThatThrownBy(() -> vouchers.createBatch(actorId, ledgerId, List.of(
                    new VoucherService.BatchCreateItem(validVoucher, "end-fail:1"),
                    new VoucherService.BatchCreateItem(secondValid, "end-fail:2"))))
                    .hasMessageContaining("simulated batch march balance failure");
            assertThat(vouchers.list(actorId, ledgerId)).isEmpty();
            assertThat(jdbc.queryForObject("select count(*) from account_period_balance where ledger_id = ?",
                    Long.class, ledgerId)).isZero();
        } finally {
            jdbc.execute("drop trigger reject_batch_march_balance on account_period_balance");
            jdbc.execute("drop function reject_batch_march_balance()");
        }

        // End-to-end Kingdee cross-month Excel import (using non-cash accounts so cash-flow items aren't required).
        byte[] workbook = kingdeeWorkbook(List.of(
                new String[]{"2026-01-15", "记", "1", "1", "一月暂估", "1122", "100", "", "CNY", "1"},
                new String[]{"2026-01-15", "记", "1", "2", "一月暂估", "2202", "", "100", "CNY", "1"},
                new String[]{"2026-02-20", "记", "1", "1", "二月暂估", "1122", "250", "", "CNY", "1"},
                new String[]{"2026-02-20", "记", "1", "2", "二月暂估", "2202", "", "250", "CNY", "1"}));
        var imported = kingdeeExchange.importKingdee(actorId, ledgerId, "kd-batch", workbook.length,
                new ByteArrayInputStream(workbook));
        assertThat(imported).isEqualTo(new KingdeeExchange.ImportResult(2, 4));
        assertBalance(ledgerId, "2026-01", account(ledgerId, "1122"), "0", "0", "100", "0");
        assertBalance(ledgerId, "2026-02", account(ledgerId, "1122"), "100", "0", "350", "0");
        assertBalance(ledgerId, "2026-03", account(ledgerId, "1122"), "350", "0", "350", "0");
    }

    @Test
    void kingdeeImportResolvesAccountCodesUnderLedgerLockWhenAccountCodeChangesConcurrently() throws Exception {
        UUID actorId = UUID.randomUUID();
        UUID ledgerId = ledgers.create(new CurrentUserResolver.ResolvedUser(
                        actorId, "kingdee-race", actorId.toString()),
                new LedgerRequests.Create("kingdee code race", "SME", "v1", "CNY",
                        LocalDate.of(2026, 1, 1), false)).id();
        UUID arParent = account(ledgerId, "1122");
        LedgerResponses.Account original = ledgers.createAccount(actorId, ledgerId,
                new LedgerRequests.AccountCreate("112201", "Original 112201", "CURRENT_ASSET", "DEBIT",
                        arParent, false, null, false, null, List.of()));
        byte[] workbook = kingdeeWorkbook(List.of(
                new String[]{"2026-01-15", "记", "1", "1", "竞态测试", "112201", "180", "", "CNY", "1"},
                new String[]{"2026-01-15", "记", "1", "2", "竞态测试", "2202", "", "180", "CNY", "1"}));

        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        var importerStarted = new java.util.concurrent.CountDownLatch(1);
        UUID replacementId;
        try {
            java.util.concurrent.Future<KingdeeExchange.ImportResult> importFuture;
            try (var connection = jdbc.getDataSource().getConnection()) {
                connection.setAutoCommit(false);
                var holder = new JdbcTemplate(new org.springframework.jdbc.datasource.SingleConnectionDataSource(connection, true));
                holder.queryForObject("select id from ledger where id = ? for no key update", UUID.class, ledgerId);
                importFuture = executor.submit(() -> {
                    importerStarted.countDown();
                    return kingdeeExchange.importKingdee(actorId, ledgerId, "race-import", workbook.length,
                            new ByteArrayInputStream(workbook));
                });
                assertThat(importerStarted.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                // Wait briefly so parseWorkbook completes lock-free and createBatch waits on the ledger lock.
                Thread.sleep(250);
                // Rename original 112201 -> 112202 and create a fresh 112201 inside the holding transaction.
                holder.update("update ledger_account set code = '112202', version = version + 1 where ledger_id = ? and id = ?",
                        ledgerId, original.id());
                replacementId = UUID.randomUUID();
                holder.update("""
                        insert into ledger_account (id, ledger_id, code, name, category, normal_balance,
                            parent_id, level, standard_account_key, is_template, cash_flow_required, quantity_enabled)
                        values (?, ?, '112201', 'Replacement 112201', 'CURRENT_ASSET', 'DEBIT',
                            ?, 2, 'ASSET.ACCOUNTS_RECEIVABLE', false, false, false)
                        """, replacementId, ledgerId, arParent);
                connection.commit();
            }
            KingdeeExchange.ImportResult imported = importFuture.get(15, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(imported).isEqualTo(new KingdeeExchange.ImportResult(1, 2));
        } finally {
            executor.shutdownNow();
        }
        // Must have posted to the replacement 112201, NOT the renamed 112202.
        assertBalance(ledgerId, "2026-01", replacementId, "0", "0", "180", "0");
        assertThat(jdbc.queryForObject("""
                select count(*) from account_period_balance where ledger_id = ? and account_id = ?
                """, Long.class, ledgerId, original.id())).isZero();
    }

    @Test
    void idempotentBatchRetrySucceedsDuringActiveRebuildWhileNewBatchIsBlocked() {
        UUID actorId = UUID.randomUUID();
        UUID ledgerId = ledgers.create(new CurrentUserResolver.ResolvedUser(
                        actorId, "batch-retry-rebuild", actorId.toString()),
                new LedgerRequests.Create("batch retry during rebuild", "SME", "v1", "CNY",
                        LocalDate.of(2026, 1, 1), false)).id();
        UUID january = period(ledgerId, "2026-01");
        UUID cash = account(ledgerId, "1001");
        UUID capital = account(ledgerId, "3001");
        var first = new VoucherService.BatchCreateItem(
                new VoucherRequests.Create(january, LocalDate.of(2026, 1, 10), "记", "1", "First",
                        List.of(line(cash, "DEBIT", "60"), line(capital, "CREDIT", "60"))),
                "retry-rebuild:1");
        var second = new VoucherService.BatchCreateItem(
                new VoucherRequests.Create(january, LocalDate.of(2026, 1, 11), "记", "2", "Second",
                        List.of(line(cash, "DEBIT", "40"), line(capital, "CREDIT", "40"))),
                "retry-rebuild:2");
        List<VoucherResponses.Voucher> committed = vouchers.createBatch(actorId, ledgerId, List.of(first, second));
        assertThat(committed).hasSize(2);

        rebuilds.request(actorId, ledgerId, new BalanceRebuildRequests.Create("2026-01", "2026-01", "Active rebuild"));

        // Full idempotent retry returns existing vouchers without hitting 409.
        List<VoucherResponses.Voucher> retried = vouchers.createBatch(actorId, ledgerId, List.of(first, second));
        assertThat(retried).extracting(VoucherResponses.Voucher::id)
                .containsExactlyElementsOf(committed.stream().map(VoucherResponses.Voucher::id).toList());

        // Mixed batch with a new voucher is rejected atomically with 409 and writes nothing.
        var third = new VoucherService.BatchCreateItem(
                new VoucherRequests.Create(january, LocalDate.of(2026, 1, 12), "记", "3", "Third",
                        List.of(line(cash, "DEBIT", "10"), line(capital, "CREDIT", "10"))),
                "retry-rebuild:3");
        assertThatThrownBy(() -> vouchers.createBatch(actorId, ledgerId, List.of(first, third)))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        error -> assertThat(error.code()).isEqualTo("BALANCE_PROJECTION_REBUILDING"));
        assertThat(vouchers.list(actorId, ledgerId)).hasSize(2);
    }

    @Test
    void pendingInitializeEndingBeforeModifiedPeriodDoesNotSkipLaterPeriodRecompute() {
        UUID actorId = UUID.randomUUID();
        UUID ledgerId = ledgers.create(new CurrentUserResolver.ResolvedUser(
                        actorId, "partial-init-tail", actorId.toString()),
                new LedgerRequests.Create("partial init tail", "SME", "v1", "CNY",
                        LocalDate.of(2026, 1, 1), false)).id();
        UUID january = period(ledgerId, "2026-01");
        UUID april = period(ledgerId, "2026-04");
        UUID cash = account(ledgerId, "1001");
        UUID capital = account(ledgerId, "3001");

        // Simulate a legacy pending INITIALIZE event whose pending watermark only covers 2026-01..2026-03.
        long initEventId = jdbc.queryForObject("""
                insert into balance_projection_event
                    (ledger_id, period_id, aggregate_type, aggregate_id, aggregate_version, event_type, scope_mode)
                values (?, ?, 'OPENING_BALANCE', ?, 1, 'OPENING_CONFIRM', 'INITIALIZE') returning id
                """, Long.class, ledgerId, january, UUID.randomUUID());
        jdbc.update("""
                update balance_projection_state s
                set last_enqueued_event_id = ?,
                    last_applied_event_id = case when p.period_code <= '2026-03' then 0 else ? end,
                    status = 'READY'
                from accounting_period p
                where s.ledger_id = ? and p.ledger_id = s.ledger_id and p.id = s.period_id
                """, initEventId, initEventId, ledgerId);

        // Posting in 2026-04 must NOT return early after draining 2026-01..2026-03.
        vouchers.create(actorId, ledgerId, new VoucherRequests.Create(
                april, LocalDate.of(2026, 4, 15), "记", "1", "April after partial init",
                List.of(line(cash, "DEBIT", "88"), line(capital, "CREDIT", "88"))));

        assertBalance(ledgerId, "2026-04", cash, "0", "0", "88", "0");
        assertBalance(ledgerId, "2026-12", cash, "88", "0", "88", "0");
    }

    @Test
    void largeBatchCrossingFullRangeThresholdMatchesSingleCreateAcrossPeriodsDimensionsAndCurrencies() {
        UUID actorId = UUID.randomUUID();
        UUID singleLedger = ledgers.create(new CurrentUserResolver.ResolvedUser(
                        actorId, "full-range-single", actorId.toString()),
                new LedgerRequests.Create("full range single", "SME", "v1", "CNY",
                        LocalDate.of(2026, 1, 1), false)).id();
        UUID batchLedger = ledgers.create(new CurrentUserResolver.ResolvedUser(
                        actorId, "full-range-batch", actorId.toString()),
                new LedgerRequests.Create("full range batch", "SME", "v1", "CNY",
                        LocalDate.of(2026, 1, 1), false)).id();

        var singleRequests = createThresholdCrossingRequests(actorId, singleLedger);
        var batchRequests = createThresholdCrossingRequests(actorId, batchLedger);

        for (int i = 0; i < singleRequests.size(); i++) {
            vouchers.create(actorId, singleLedger, singleRequests.get(i), "fr:" + i);
        }
        List<VoucherService.BatchCreateItem> batchItems = java.util.stream.IntStream.range(0, batchRequests.size())
                .mapToObj(i -> new VoucherService.BatchCreateItem(batchRequests.get(i), "fr:" + i))
                .toList();
        vouchers.createBatch(actorId, batchLedger, batchItems);

        for (String month : List.of("2026-01", "2026-02", "2026-03", "2026-06", "2026-12")) {
            assertThat(accountBalanceSnapshot(batchLedger, month))
                    .isEqualTo(accountBalanceSnapshot(singleLedger, month));
            assertThat(dimensionBalanceSnapshot(batchLedger, month))
                    .isEqualTo(dimensionBalanceSnapshot(singleLedger, month));
        }
    }

    @Test
    void windowFunctionRebuildPreservesNonZeroOpeningMidPeriodRebuildCrossYearIdlePeriodsAndOperatingRole() {
        UUID actorId = UUID.randomUUID();
        UUID ledgerId = ledgers.create(new CurrentUserResolver.ResolvedUser(
                        actorId, "window-edge", actorId.toString()),
                new LedgerRequests.Create("window edge cases", "SME", "v1", "CNY",
                        LocalDate.of(2025, 11, 1), false)).id();
        UUID nov2025 = period(ledgerId, "2025-11");
        UUID jan2026 = period(ledgerId, "2026-01");
        UUID mar2026 = period(ledgerId, "2026-03");

        UUID arParent = account(ledgerId, "1122");
        UUID revenue = account(ledgerId, "5001");
        UUID profit = account(ledgerId, "3103");
        UUID capital = account(ledgerId, "3001");

        LedgerResponses.DimensionType customer = customerType(actorId, ledgerId);
        LedgerResponses.DimensionValue customerA = ledgers.createDimensionValue(actorId, ledgerId,
                customer.id(), new LedgerRequests.DimensionValueCreate("WE-A", "边界客户A"));
        LedgerResponses.DimensionValue customerB = ledgers.createDimensionValue(actorId, ledgerId,
                customer.id(), new LedgerRequests.DimensionValueCreate("WE-B", "边界客户B"));
        UUID arLeaf = ledgers.createAccount(actorId, ledgerId,
                new LedgerRequests.AccountCreate("112201", "应收客户", "CURRENT_ASSET", "DEBIT",
                        arParent, false, null, false, null,
                        List.of(new LedgerRequests.DimensionRequirement(customer.id(), true)))).id();

        // Non-zero opening balances: USD + dimension on AR leaf (100 * 7 = 700), CNY on Capital (700).
        ledgers.replaceOpeningBalances(actorId, ledgerId, List.of(
                new LedgerRequests.OpeningBalanceLine(arLeaf, nov2025, "USD", "",
                        new BigDecimal("100"), BigDecimal.ZERO, new BigDecimal("7"),
                        List.of(new LedgerRequests.OpeningBalanceDimension(customer.id(), customerA.id()))),
                new LedgerRequests.OpeningBalanceLine(capital, nov2025, "CNY", "",
                        BigDecimal.ZERO, new BigDecimal("700"), BigDecimal.ONE, List.of())));
        ledgers.confirmOpeningBalances(actorId, ledgerId);
        drainProjection();

        // 2025-11: operating revenue + P&L transfer to 3103 (tests operating vs period separation).
        vouchers.create(actorId, ledgerId, new VoucherRequests.Create(
                nov2025, LocalDate.of(2025, 11, 10), "记", "1", "Nov USD sale",
                List.of(dimensionLine(arLeaf, "DEBIT", "USD", "20", "7", customerA),
                        line(revenue, "CREDIT", "140"))));
        vouchers.create(actorId, ledgerId, new VoucherRequests.Create(
                nov2025, LocalDate.of(2025, 11, 30), "记", "2", "Nov P&L transfer",
                List.of(line(revenue, "DEBIT", "140"), line(profit, "CREDIT", "140"))));

        // 2025-12: idle period (no vouchers) across year boundary.
        // 2026-01: new currency/customer combination + settlement on customerA.
        vouchers.create(actorId, ledgerId, new VoucherRequests.Create(
                jan2026, LocalDate.of(2026, 1, 15), "记", "1", "Jan CNY sale",
                List.of(dimensionLine(arLeaf, "DEBIT", "CNY", "50", "1", customerB),
                        line(revenue, "CREDIT", "50"))));
        vouchers.create(actorId, ledgerId, new VoucherRequests.Create(
                jan2026, LocalDate.of(2026, 1, 20), "记", "2", "Jan partial collect",
                List.of(line(capital, "DEBIT", "70"),
                        dimensionLine(arLeaf, "CREDIT", "USD", "10", "7", customerA))));

        // 2026-02: idle period (no vouchers).
        // 2026-03: later activity on customerB.
        vouchers.create(actorId, ledgerId, new VoucherRequests.Create(
                mar2026, LocalDate.of(2026, 3, 5), "记", "1", "Mar sale",
                List.of(dimensionLine(arLeaf, "DEBIT", "CNY", "30", "1", customerB),
                        line(revenue, "CREDIT", "30"))));

        // Full rebuild from first period establishes ground truth.
        snapshotRebuilder.rebuildAll(ledgerId);
        List<String> checkedMonths = List.of("2025-11", "2025-12", "2026-01", "2026-02", "2026-03");
        Map<String, List<Map<String, Object>>> fullAccounts = new java.util.LinkedHashMap<>();
        Map<String, List<Map<String, Object>>> fullDims = new java.util.LinkedHashMap<>();
        for (String month : checkedMonths) {
            fullAccounts.put(month, fullAccountBalanceSnapshot(ledgerId, month));
            fullDims.put(month, fullDimensionBalanceSnapshot(ledgerId, month));
        }

        // Verify key accounting invariants:
        // 1) Non-zero opening + Nov debit rolled into idle 2025-12 and parent 1122.
        assertBalance(ledgerId, "2025-12", arLeaf, "840", "0", "840", "0");
        assertBalance(ledgerId, "2025-12", arParent, "840", "0", "840", "0");
        // 2) Revenue in 2025-11 has period_debit=140 (transfer) but operating_debit=0, operating_credit=140.
        Map<String, Object> novRev = jdbc.queryForMap("""
                select period_debit_base, period_credit_base, operating_debit_base, operating_credit_base
                from account_period_balance b
                join accounting_period p on p.ledger_id = b.ledger_id and p.id = b.period_id
                where b.ledger_id = ? and p.period_code = '2025-11' and b.account_id = ?
                """, ledgerId, revenue);
        assertThat((BigDecimal) novRev.get("period_debit_base")).isEqualByComparingTo("140");
        assertThat((BigDecimal) novRev.get("period_credit_base")).isEqualByComparingTo("140");
        assertThat((BigDecimal) novRev.get("operating_debit_base")).isEqualByComparingTo("0");
        assertThat((BigDecimal) novRev.get("operating_credit_base")).isEqualByComparingTo("140");
        // 3) Idle 2026-02 carries both USD (debit 840 / credit 70) and CNY (debit 50) on parent & leaf.
        assertBalance(ledgerId, "2026-02", arLeaf, "890", "70", "890", "70");
        assertBalance(ledgerId, "2026-02", arParent, "890", "70", "890", "70");

        // Mid-period rebuild starting from 2026-01 must match full rebuild with zero diff on every column
        // (verifies anchor inheritance and that opening_facts are not double-counted).
        snapshotRebuilder.rebuildFrom(ledgerId, jan2026, mar2026);
        for (String month : checkedMonths) {
            assertThat(fullAccountBalanceSnapshot(ledgerId, month)).isEqualTo(fullAccounts.get(month));
            assertThat(fullDimensionBalanceSnapshot(ledgerId, month)).isEqualTo(fullDims.get(month));
        }
    }

    @Test
    void batchCreatePreservesAuditSnapshotsApprovalsAccountingRolesAndAllControlChecks() throws Exception {
        UUID actorId = UUID.randomUUID();
        UUID ledgerId = ledgers.create(new CurrentUserResolver.ResolvedUser(
                        actorId, "batch-controls-audit", actorId.toString()),
                new LedgerRequests.Create("batch controls and audit", "SME", "v1", "CNY",
                        LocalDate.of(2026, 1, 1), false)).id();
        jdbc.update("update ledger set enable_cash_flow_check = true where id = ?", ledgerId);
        UUID jan = period(ledgerId, "2026-01");
        UUID cash = account(ledgerId, "1001");
        UUID revenue = account(ledgerId, "5001");
        UUID profit = account(ledgerId, "3103");
        UUID salesItem = jdbc.queryForObject(
                "select id from cash_flow_item where ledger_id = ? and code = 'SME_CF_01_SALES_RECEIPTS'",
                UUID.class, ledgerId);
        LedgerResponses.DimensionType customer = customerType(actorId, ledgerId);
        LedgerResponses.DimensionType project = projectType(actorId, ledgerId);
        LedgerResponses.DimensionValue customerA = ledgers.createDimensionValue(actorId, ledgerId,
                customer.id(), new LedgerRequests.DimensionValueCreate("BC-A", "批量客户A"));
        LedgerResponses.DimensionValue projectA = ledgers.createDimensionValue(actorId, ledgerId,
                project.id(), new LedgerRequests.DimensionValueCreate("BP-A", "批量项目A"));
        UUID controlled = ledgers.createAccount(actorId, ledgerId, new LedgerRequests.AccountCreate(
                "1418", "批量受控科目", "ASSET.ACCOUNTS_RECEIVABLE", "CURRENT_ASSET", "DEBIT", null,
                true, null, true, "件",
                List.of(new LedgerRequests.DimensionRequirement(customer.id(), true),
                        new LedgerRequests.DimensionRequirement(project.id(), false)))).id();

        // 1. Missing required dimension -> VOUCHER_CONTROL_INCOMPLETE
        assertThatThrownBy(() -> vouchers.createBatch(actorId, ledgerId, List.of(
                new VoucherService.BatchCreateItem(new VoucherRequests.Create(
                        jan, LocalDate.of(2026, 1, 10), "记", "1", "missing required dim",
                        List.of(new VoucherRequests.Line(controlled, "DEBIT", "CNY", new BigDecimal("20"),
                                        BigDecimal.ONE, "line", salesItem, new BigDecimal("2"), new BigDecimal("10"),
                                        List.of(new VoucherRequests.Dimension(project.id(), projectA.id()))),
                                line(revenue, "CREDIT", "20"))),
                        "ctrl-missing-dim"))))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        err -> assertThat(err.code()).isEqualTo("VOUCHER_CONTROL_INCOMPLETE"));

        // 2. Missing quantity/unitPrice on quantity-enabled account -> VOUCHER_CONTROL_INCOMPLETE
        assertThatThrownBy(() -> vouchers.createBatch(actorId, ledgerId, List.of(
                new VoucherService.BatchCreateItem(new VoucherRequests.Create(
                        jan, LocalDate.of(2026, 1, 10), "记", "1", "missing quantity",
                        List.of(new VoucherRequests.Line(controlled, "DEBIT", "CNY", new BigDecimal("20"),
                                        BigDecimal.ONE, "line", salesItem, null, null,
                                        List.of(new VoucherRequests.Dimension(customer.id(), customerA.id()))),
                                line(revenue, "CREDIT", "20"))),
                        "ctrl-missing-qty"))))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        err -> assertThat(err.code()).isEqualTo("VOUCHER_CONTROL_INCOMPLETE"));

        // 3. Missing required cashFlowItemId when ledger cash flow check is enabled -> VOUCHER_CONTROL_INCOMPLETE
        assertThatThrownBy(() -> vouchers.createBatch(actorId, ledgerId, List.of(
                new VoucherService.BatchCreateItem(new VoucherRequests.Create(
                        jan, LocalDate.of(2026, 1, 10), "记", "1", "missing cash flow item",
                        List.of(new VoucherRequests.Line(controlled, "DEBIT", "CNY", new BigDecimal("20"),
                                        BigDecimal.ONE, "line", null, new BigDecimal("2"), new BigDecimal("10"),
                                        List.of(new VoucherRequests.Dimension(customer.id(), customerA.id()))),
                                line(revenue, "CREDIT", "20"))),
                        "ctrl-missing-cf"))))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        err -> assertThat(err.code()).isEqualTo("VOUCHER_CONTROL_INCOMPLETE"));

        // 4. Valid batch with controlled operating voucher + genuine P&L transfer voucher + mixed non-transfer voucher
        VoucherRequests.Create operatingReq = new VoucherRequests.Create(
                jan, LocalDate.of(2026, 1, 15), "记", "1", "Operating revenue",
                List.of(new VoucherRequests.Line(controlled, "DEBIT", "CNY", new BigDecimal("100"),
                                BigDecimal.ONE, "qty+dims", salesItem, new BigDecimal("4"), new BigDecimal("25"),
                                List.of(new VoucherRequests.Dimension(project.id(), projectA.id()),
                                        new VoucherRequests.Dimension(customer.id(), customerA.id()))),
                        new VoucherRequests.Line(revenue, "CREDIT", "CNY", new BigDecimal("100"),
                                BigDecimal.ONE, "rev", null, null, null, List.of())));
        VoucherRequests.Create closingReq = new VoucherRequests.Create(
                jan, LocalDate.of(2026, 1, 31), "记", "2", "Close revenue to profit",
                List.of(new VoucherRequests.Line(revenue, "DEBIT", "CNY", new BigDecimal("100"),
                                BigDecimal.ONE, "close rev", null, null, null, List.of()),
                        new VoucherRequests.Line(profit, "CREDIT", "CNY", new BigDecimal("100"),
                                BigDecimal.ONE, "to profit", null, null, null, List.of())));
        VoucherRequests.Create mixedReq = new VoucherRequests.Create(
                jan, LocalDate.of(2026, 1, 31), "记", "3", "Mixed non-transfer",
                List.of(new VoucherRequests.Line(cash, "DEBIT", "CNY", new BigDecimal("50"),
                                BigDecimal.ONE, "cash", salesItem, null, null, List.of()),
                        new VoucherRequests.Line(profit, "CREDIT", "CNY", new BigDecimal("50"),
                                BigDecimal.ONE, "profit", null, null, null, List.of())));

        List<VoucherResponses.Voucher> batch = vouchers.createBatch(actorId, ledgerId, List.of(
                new VoucherService.BatchCreateItem(operatingReq, "audit-batch:1"),
                new VoucherService.BatchCreateItem(closingReq, "audit-batch:2"),
                new VoucherService.BatchCreateItem(mixedReq, "audit-batch:3")));
        assertThat(batch).hasSize(3);

        // Verify accounting_role classification
        assertThat(jdbc.queryForObject("select accounting_role from voucher where id = ?", String.class,
                batch.get(0).id())).isEqualTo("OPERATING");
        assertThat(jdbc.queryForObject("select accounting_role from voucher where id = ?", String.class,
                batch.get(1).id())).isEqualTo("PROFIT_LOSS_TRANSFER");
        assertThat(jdbc.queryForObject("select accounting_role from voucher where id = ?", String.class,
                batch.get(2).id())).isEqualTo("OPERATING");

        // Verify version/current_revision, 5 audit_revisions, 2 voucher_approvals, and JSON snapshot fidelity
        var opVoucher = batch.get(0);
        assertThat(opVoucher.version()).isEqualTo(4L);
        assertThat(jdbc.queryForObject("select current_revision from voucher where id = ?", Integer.class,
                opVoucher.id())).isEqualTo(5);
        assertThat(jdbc.queryForObject("select count(*) from voucher_approval where ledger_id = ?", Long.class,
                ledgerId)).isEqualTo(6L);
        List<VoucherResponses.Revision> revisions = vouchers.listRevisions(actorId, ledgerId, opVoucher.id());
        assertThat(revisions).extracting(VoucherResponses.Revision::action)
                .containsExactly("CREATE", "VALIDATE", "SUBMIT", "APPROVE", "POST");
        assertThat(revisions).extracting(VoucherResponses.Revision::revision)
                .containsExactly(1, 2, 3, 4, 5);
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var postAfter = mapper.readTree(revisions.get(4).afterData());
        assertThat(postAfter.path("status").asText()).isEqualTo("POSTED");
        assertThat(postAfter.path("version").asLong()).isEqualTo(4L);
        var controlledJson = postAfter.path("lines").get(0);
        assertThat(controlledJson.path("quantity").decimalValue()).isEqualByComparingTo("4");
        assertThat(controlledJson.path("unitPrice").decimalValue()).isEqualByComparingTo("25");
        assertThat(controlledJson.path("dimensions")).hasSize(2);
        // Stored revision must be restorable via restoreRevision
        VoucherResponses.Voucher restored = vouchers.restoreRevision(actorId, ledgerId, opVoucher.id(), 5);
        assertThat(restored.summary()).isEqualTo("Operating revenue");
        assertThat(restored.lines().get(0).quantity()).isEqualByComparingTo("4");
    }

    private List<Map<String, Object>> fullAccountBalanceSnapshot(UUID ledgerId, String periodCode) {
        return jdbc.queryForList("""
                select a.code, b.opening_debit_base, b.opening_credit_base,
                    b.period_debit_base, b.period_credit_base,
                    b.operating_debit_base, b.operating_credit_base,
                    b.closing_debit_base, b.closing_credit_base
                from account_period_balance b
                join ledger_account a on a.ledger_id = b.ledger_id and a.id = b.account_id
                join accounting_period p on p.ledger_id = b.ledger_id and p.id = b.period_id
                where b.ledger_id = ? and p.period_code = ?
                order by a.code
                """, ledgerId, periodCode);
    }

    private List<Map<String, Object>> fullDimensionBalanceSnapshot(UUID ledgerId, String periodCode) {
        return jdbc.queryForList("""
                select a.code, dc.canonical_key, b.currency,
                    b.opening_debit_original, b.opening_credit_original,
                    b.period_debit_original, b.period_credit_original,
                    b.closing_debit_original, b.closing_credit_original,
                    b.opening_debit_base, b.opening_credit_base,
                    b.period_debit_base, b.period_credit_base,
                    b.operating_debit_base, b.operating_credit_base,
                    b.closing_debit_base, b.closing_credit_base
                from dimension_period_balance b
                join ledger_account a on a.ledger_id = b.ledger_id and a.id = b.account_id
                join accounting_period p on p.ledger_id = b.ledger_id and p.id = b.period_id
                join dimension_combination dc on dc.ledger_id = b.ledger_id and dc.id = b.dimension_combination_id
                where b.ledger_id = ? and p.period_code = ?
                order by a.code, dc.canonical_key, b.currency
                """, ledgerId, periodCode);
    }

    private List<VoucherRequests.Create> createThresholdCrossingRequests(UUID actorId, UUID ledgerId) {
        UUID arParent = account(ledgerId, "1122");
        UUID apParent = account(ledgerId, "2202");
        LedgerResponses.DimensionType customer = customerType(actorId, ledgerId);
        LedgerResponses.DimensionValue customerA = ledgers.createDimensionValue(actorId, ledgerId,
                customer.id(), new LedgerRequests.DimensionValueCreate("FR-A", "大批量客户A"));
        LedgerResponses.DimensionValue customerB = ledgers.createDimensionValue(actorId, ledgerId,
                customer.id(), new LedgerRequests.DimensionValueCreate("FR-B", "大批量客户B"));

        // 21 AR children + 21 AP children = 42 distinct leaf accounts (> FULL_REBUILD_MIN_DISTINCT_ACCOUNTS = 40).
        List<UUID> arLeaves = new java.util.ArrayList<>();
        List<UUID> apLeaves = new java.util.ArrayList<>();
        for (int i = 1; i <= 21; i++) {
            List<LedgerRequests.DimensionRequirement> reqs = i <= 3
                    ? List.of(new LedgerRequests.DimensionRequirement(customer.id(), true))
                    : List.of();
            arLeaves.add(ledgers.createAccount(actorId, ledgerId,
                    new LedgerRequests.AccountCreate(String.format("1122%02d", i), "应收" + i,
                            "CURRENT_ASSET", "DEBIT", arParent, false, null, false, null, reqs)).id());
            apLeaves.add(ledgers.createAccount(actorId, ledgerId,
                    new LedgerRequests.AccountCreate(String.format("2202%02d", i), "应付" + i,
                            "CURRENT_LIABILITY", "CREDIT", apParent, false, null, false, null, List.of())).id());
        }
        List<String> months = List.of("2026-01", "2026-03", "2026-06");
        List<VoucherRequests.Create> requests = new java.util.ArrayList<>();
        for (int i = 0; i < 21; i++) {
            String month = months.get(i % months.size());
            UUID pId = period(ledgerId, month);
            LocalDate date = LocalDate.parse(month + "-10").plusDays(i % 10);
            UUID ar = arLeaves.get(i);
            UUID ap = apLeaves.get(i);
            if (i < 3) {
                LedgerResponses.DimensionValue cust = i % 2 == 0 ? customerA : customerB;
                String currency = i == 0 ? "USD" : "CNY";
                String orig = i == 0 ? "15" : "105";
                String rate = i == 0 ? "7" : "1";
                requests.add(new VoucherRequests.Create(pId, date, "记", String.valueOf(i + 1), "Dim " + i,
                        List.of(dimensionLine(ar, "DEBIT", currency, orig, rate, cust),
                                line(ap, "CREDIT", "105"))));
            } else {
                String amt = String.valueOf(50 + i * 5);
                requests.add(new VoucherRequests.Create(pId, date, "记", String.valueOf(i + 1), "Leaf " + i,
                        List.of(line(ar, "DEBIT", amt), line(ap, "CREDIT", amt))));
            }
        }
        return requests;
    }

    private List<VoucherRequests.Create> createDimensionSampleRequests(UUID actorId, UUID ledgerId) {
        UUID january = period(ledgerId, "2026-01");
        UUID february = period(ledgerId, "2026-02");
        UUID april = period(ledgerId, "2026-04");
        UUID capital = account(ledgerId, "3001");
        LedgerResponses.DimensionType customer = customerType(actorId, ledgerId);
        LedgerResponses.DimensionType project = projectType(actorId, ledgerId);
        UUID controlled = ledgers.createAccount(actorId, ledgerId,
                new LedgerRequests.AccountCreate("1410", "客户往来", "ASSET.ACCOUNTS_RECEIVABLE", "CURRENT_ASSET",
                        "DEBIT", null, false, null, false, null,
                        List.of(new LedgerRequests.DimensionRequirement(customer.id(), true),
                                new LedgerRequests.DimensionRequirement(project.id(), true)))).id();
        LedgerResponses.DimensionValue customerA = ledgers.createDimensionValue(actorId, ledgerId,
                customer.id(), new LedgerRequests.DimensionValueCreate("C-A", "客户 A"));
        LedgerResponses.DimensionValue customerB = ledgers.createDimensionValue(actorId, ledgerId,
                customer.id(), new LedgerRequests.DimensionValueCreate("C-B", "客户 B"));
        LedgerResponses.DimensionValue projectA = ledgers.createDimensionValue(actorId, ledgerId,
                project.id(), new LedgerRequests.DimensionValueCreate("P-A", "项目 A"));
        return List.of(
                new VoucherRequests.Create(january, LocalDate.of(2026, 1, 10), "记", "1", "Jan USD",
                        List.of(dimensionLine(controlled, "DEBIT", "USD", "10", "7", customerA, projectA),
                                line(capital, "CREDIT", "70"))),
                new VoucherRequests.Create(february, LocalDate.of(2026, 2, 12), "记", "1", "Feb CNY",
                        List.of(dimensionLine(controlled, "DEBIT", "CNY", "25", "1", customerB, projectA),
                                line(capital, "CREDIT", "25"))),
                new VoucherRequests.Create(april, LocalDate.of(2026, 4, 5), "记", "1", "Apr settle",
                        List.of(line(capital, "DEBIT", "35"),
                                dimensionLine(controlled, "CREDIT", "USD", "5", "7", customerA, projectA))));
    }

    private String periodStatus(UUID ledgerId, String periodCode) {
        return jdbc.queryForObject("""
                select s.status from balance_projection_state s
                join accounting_period p on p.ledger_id = s.ledger_id and p.id = s.period_id
                where s.ledger_id = ? and p.period_code = ?
                """, String.class, ledgerId, periodCode);
    }

    private List<Map<String, Object>> accountBalanceSnapshot(UUID ledgerId, String periodCode) {
        return jdbc.queryForList("""
                select a.code, b.opening_debit_base, b.opening_credit_base,
                    b.period_debit_base, b.period_credit_base, b.closing_debit_base, b.closing_credit_base
                from account_period_balance b
                join ledger_account a on a.ledger_id = b.ledger_id and a.id = b.account_id
                join accounting_period p on p.ledger_id = b.ledger_id and p.id = b.period_id
                where b.ledger_id = ? and p.period_code = ?
                order by a.code
                """, ledgerId, periodCode);
    }

    private List<Map<String, Object>> dimensionBalanceSnapshot(UUID ledgerId, String periodCode) {
        return jdbc.queryForList("""
                select a.code, b.currency, b.opening_debit_original, b.opening_credit_original,
                    b.closing_debit_original, b.closing_credit_original,
                    b.opening_debit_base, b.opening_credit_base, b.closing_debit_base, b.closing_credit_base
                from dimension_period_balance b
                join ledger_account a on a.ledger_id = b.ledger_id and a.id = b.account_id
                join accounting_period p on p.ledger_id = b.ledger_id and p.id = b.period_id
                where b.ledger_id = ? and p.period_code = ?
                order by a.code, b.currency, b.closing_debit_base, b.closing_credit_base
                """, ledgerId, periodCode);
    }

    private byte[] kingdeeWorkbook(List<String[]> rows) throws Exception {
        List<String> headers = List.of(
                "日期", "凭证字", "凭证号", "附件数", "分录序号", "摘要", "科目代码", "科目名称",
                "借方金额", "贷方金额", "客户", "供应商", "职员", "项目", "部门", "存货", "是否限定",
                "自定义辅助核算类别", "自定义辅助核算编码", "数量", "单价", "原币金额", "币别", "汇率");
        try (var workbook = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet("AccountEntries");
            var headerRow = sheet.createRow(0);
            for (int c = 0; c < headers.size(); c++) {
                headerRow.createCell(c).setCellValue(headers.get(c));
            }
            for (int r = 0; r < rows.size(); r++) {
                String[] data = rows.get(r);
                var row = sheet.createRow(r + 1);
                row.createCell(0).setCellValue(data[0]);
                row.createCell(1).setCellValue(data[1]);
                row.createCell(2).setCellValue(data[2]);
                row.createCell(4).setCellValue(Integer.parseInt(data[3]));
                row.createCell(5).setCellValue(data[4]);
                row.createCell(6).setCellValue(data[5]);
                if (!data[6].isBlank()) row.createCell(8).setCellValue(Double.parseDouble(data[6]));
                if (!data[7].isBlank()) row.createCell(9).setCellValue(Double.parseDouble(data[7]));
                row.createCell(22).setCellValue(data[8]);
                row.createCell(23).setCellValue(Double.parseDouble(data[9]));
            }
            workbook.write(output);
            return output.toByteArray();
        }
    }

    @Test
    void rejectsOpeningBalancesOutsideTheFirstAccountingPeriod() {
        UUID actorId = UUID.randomUUID();
        UUID ledgerId = ledgers.create(new CurrentUserResolver.ResolvedUser(
                        actorId, "opening-period", actorId.toString()),
                new LedgerRequests.Create("opening period", "SME", "v1", "CNY",
                        LocalDate.of(2023, 1, 1), false)).id();
        UUID february = period(ledgerId, "2023-02");
        assertThatThrownBy(() -> ledgers.replaceOpeningBalances(actorId, ledgerId, List.of(
                opening(account(ledgerId, "1001"), february, "10", "0"),
                opening(account(ledgerId, "3001"), february, "0", "10"))))
                .isInstanceOf(ApiProblemException.class)
                .satisfies(error -> assertThat(((ApiProblemException) error).code())
                        .isEqualTo("OPENING_BALANCE_PERIOD_INVALID"));
    }

    private LedgerRequests.OpeningBalanceLine opening(
            UUID accountId, UUID periodId, String debit, String credit) {
        return new LedgerRequests.OpeningBalanceLine(accountId, periodId, "CNY", "",
                new BigDecimal(debit), new BigDecimal(credit), BigDecimal.ONE);
    }

    private VoucherRequests.Line line(UUID accountId, String side, String amount) {
        return new VoucherRequests.Line(accountId, side, "CNY", new BigDecimal(amount), BigDecimal.ONE,
                "projection", defaultCashItem, null, null, null);
    }

    private VoucherRequests.Line dimensionLine(UUID accountId, String side, String currency, String amount,
                                               String rate, LedgerResponses.DimensionValue... dimensions) {
        return new VoucherRequests.Line(accountId, side, currency, new BigDecimal(amount), new BigDecimal(rate),
                "dimension projection", null, null, null,
                java.util.Arrays.stream(dimensions)
                        .map(dimension -> new VoucherRequests.Dimension(dimension.dimensionTypeId(), dimension.id()))
                        .toList());
    }

    private LedgerResponses.DimensionType customerType(UUID actorId, UUID ledgerId) {
        return ledgers.listDimensionTypes(actorId, ledgerId).stream()
                .filter(type -> type.code().equals("CUSTOMER")).findFirst().orElseThrow();
    }

    private LedgerResponses.DimensionType projectType(UUID actorId, UUID ledgerId) {
        return ledgers.listDimensionTypes(actorId, ledgerId).stream()
                .filter(type -> type.code().equals("PROJECT")).findFirst().orElseThrow();
    }

    private UUID combination(UUID ledgerId, UUID voucherId, UUID accountId) {
        return jdbc.queryForObject("""
                select dimension_combination_id from voucher_line
                where ledger_id = ? and voucher_id = ? and account_id = ?
                """, UUID.class, ledgerId, voucherId, accountId);
    }

    private UUID period(UUID ledgerId, String code) {
        return jdbc.queryForObject("""
                select id from accounting_period where ledger_id = ? and period_code = ?
                """, UUID.class, ledgerId, code);
    }

    private UUID account(UUID ledgerId, String code) {
        List<UUID> items = jdbc.queryForList(
                "select id from cash_flow_item where ledger_id = ? and code = 'SME_CF_01_SALES_RECEIPTS'",
                UUID.class, ledgerId);
        defaultCashItem = items.isEmpty() ? null : items.getFirst();
        return jdbc.queryForObject("""
                select id from ledger_account where ledger_id = ? and code = ?
                """, UUID.class, ledgerId, code);
    }

    private Map<String, Object> state(UUID ledgerId, String periodCode) {
        return jdbc.queryForMap("""
                select coalesce(last_enqueued_event_id, 0) enqueued,
                    coalesce(last_applied_event_id, 0) applied
                from balance_projection_state s
                join accounting_period p on p.ledger_id = s.ledger_id and p.id = s.period_id
                where s.ledger_id = ? and p.period_code = ?
                """, ledgerId, periodCode);
    }

    private void drainProjection() {
        while (projection.applyPendingBatch(200, 5000)) {
            // A pass catches up one ledger; shared integration contexts may contain several ledgers.
        }
    }

    private void assertBalance(UUID ledgerId, String periodCode, UUID accountId,
                               String openingDebit, String openingCredit,
                               String closingDebit, String closingCredit) {
        Map<String, Object> row = jdbc.queryForMap("""
                select opening_debit_base, opening_credit_base,
                    closing_debit_base, closing_credit_base
                from account_period_balance b
                join accounting_period p on p.ledger_id = b.ledger_id and p.id = b.period_id
                where b.ledger_id = ? and p.period_code = ? and b.account_id = ?
                """, ledgerId, periodCode, accountId);
        assertThat((BigDecimal) row.get("opening_debit_base")).isEqualByComparingTo(openingDebit);
        assertThat((BigDecimal) row.get("opening_credit_base")).isEqualByComparingTo(openingCredit);
        assertThat((BigDecimal) row.get("closing_debit_base")).isEqualByComparingTo(closingDebit);
        assertThat((BigDecimal) row.get("closing_credit_base")).isEqualByComparingTo(closingCredit);
    }

    private void assertDimensionBalance(UUID ledgerId, String periodCode, UUID accountId, UUID combinationId,
                                        String currency, String closingOriginal, String closingBase) {
        Map<String, Object> row = jdbc.queryForMap("""
                select closing_debit_original, closing_debit_base
                from dimension_period_balance b
                join accounting_period p on p.ledger_id = b.ledger_id and p.id = b.period_id
                where b.ledger_id = ? and p.period_code = ? and b.account_id = ?
                  and b.dimension_combination_id = ? and b.currency = ?
                """, ledgerId, periodCode, accountId, combinationId, currency);
        assertThat((BigDecimal) row.get("closing_debit_original")).isEqualByComparingTo(closingOriginal);
        assertThat((BigDecimal) row.get("closing_debit_base")).isEqualByComparingTo(closingBase);
    }

    private int dimensionBalanceCount(UUID ledgerId, String periodCode, UUID accountId, UUID combinationId) {
        return jdbc.queryForObject("""
                select count(*) from dimension_period_balance b
                join accounting_period p on p.ledger_id = b.ledger_id and p.id = b.period_id
                where b.ledger_id = ? and p.period_code = ? and b.account_id = ?
                  and b.dimension_combination_id = ?
                """, Integer.class, ledgerId, periodCode, accountId, combinationId);
    }

    private void assertDimensionBalancesMatchAccount(UUID ledgerId, String periodCode, UUID accountId) {
        BigDecimal dimensionClosing = jdbc.queryForObject("""
                select coalesce(sum(b.closing_debit_base - b.closing_credit_base), 0)
                from dimension_period_balance b
                join accounting_period p on p.ledger_id = b.ledger_id and p.id = b.period_id
                where b.ledger_id = ? and p.period_code = ? and b.account_id = ?
                """, BigDecimal.class, ledgerId, periodCode, accountId);
        BigDecimal accountClosing = jdbc.queryForObject("""
                select closing_debit_base - closing_credit_base from account_period_balance b
                join accounting_period p on p.ledger_id = b.ledger_id and p.id = b.period_id
                where b.ledger_id = ? and p.period_code = ? and b.account_id = ?
                """, BigDecimal.class, ledgerId, periodCode, accountId);
        assertThat(dimensionClosing).isEqualByComparingTo(accountClosing);
    }
}
