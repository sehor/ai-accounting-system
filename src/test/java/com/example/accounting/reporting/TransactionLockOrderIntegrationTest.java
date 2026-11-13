package com.example.accounting.reporting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.accounting.fixedasset.*;
import com.example.accounting.identity.CurrentUserResolver;
import com.example.accounting.ledger.*;
import com.example.accounting.periodclosing.*;
import com.example.accounting.reporting.internal.port.BalanceProjectionRepository;
import com.example.accounting.reporting.internal.port.BalanceRebuildRepository;
import com.example.accounting.shared.web.ApiProblemException;
import com.example.accounting.voucher.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Real PostgreSQL interleavings: observe the wait, then acquire the formerly inverted resource. */
@SpringBootTest(properties = "accounting.balance.worker-enabled=false")
class TransactionLockOrderIntegrationTest {
    @Autowired LedgerService ledgers;
    @Autowired AccountExchangeService accountExchange;
    @Autowired VoucherService vouchers;
    @Autowired VoucherRenumberService renumber;
    @Autowired ReportingService reports;
    @Autowired PeriodClosingService closing;
    @Autowired FixedAssetService assets;
    @Autowired BalanceProjectionRepository projection;
    @Autowired BalanceRebuildRepository rebuildWorker;
    @Autowired BalanceRebuildService rebuilds;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;

    @Test
    void actualCloseAndReopenSerializeWithCreateUpdateAndDeleteAndRollbackRejectedWrites() throws Exception {
        for (boolean reopen : List.of(false, true)) {
            for (String command : List.of("CREATE", "UPDATE", "DELETE")) {
                Fixture f = fixture();
                var previous = command.equals("CREATE") ? null : vouchers.create(f.actor, f.ledger, request(f, "100"));
                drain();
                if (reopen) ledgers.closePeriod(f.actor, f.ledger, f.period, new LedgerRequests.PeriodAction("fixture close"));
                long events = count("balance_projection_event", f);
                long revisions = count("audit_revision", f);
                Outcome result = behindLedger(f, "no key update", () -> switch (command) {
                    case "CREATE" -> vouchers.create(f.actor, f.ledger, request(f, "50"), "close-interleaving");
                    case "UPDATE" -> vouchers.update(f.actor, f.ledger, previous.id(), update(f, previous, "50"));
                    case "DELETE" -> { vouchers.delete(f.actor, f.ledger, previous.id()); yield null; }
                    default -> throw new IllegalStateException(command);
                }, () -> {
                    if (reopen) ledgers.reopenPeriod(f.actor, f.ledger, f.period, new LedgerRequests.PeriodAction("interleaved reopen"));
                    else ledgers.closePeriod(f.actor, f.ledger, f.period, new LedgerRequests.PeriodAction("interleaved close"));
                });
                if (reopen) {
                    assertThat(result.failure).as(command + " after reopen").isNull();
                    assertThat(count("voucher", f)).isEqualTo(command.equals("DELETE") ? 0 : 1);
                    drain();
                    assertThat(jdbc.queryForObject("""
                            select coalesce(sum(closing_debit_base - closing_credit_base), 0) from account_period_balance
                            where ledger_id = ? and period_id = ? and account_id = ?
                            """, BigDecimal.class, f.ledger, f.period, f.cash))
                            .isEqualByComparingTo(command.equals("DELETE") ? "0" : "50");
                } else {
                    assertThat(result.failure).isInstanceOf(ApiProblemException.class);
                    assertThat(((ApiProblemException) result.failure).code()).isEqualTo("ACCOUNTING_PERIOD_CLOSED");
                    assertThat(count("balance_projection_event", f)).isEqualTo(events);
                    assertThat(count("audit_revision", f)).isEqualTo(revisions);
                    assertThat(count("voucher", f)).isEqualTo(command.equals("CREATE") ? 0 : 1);
                    assertThat(count("voucher_idempotency", f)).isZero();
                }
            }
        }
    }

    @Test
    void cacheWaitsBeforeStateAndEpochAndWriterWaitsBeforeCacheState() throws Exception {
        Fixture f = fixture();
        var previous = vouchers.create(f.actor, f.ledger, request(f, "100"));
        reports.subLedgerBook(f.actor, f.ledger, "2026-01", f.cash, 1, 20);
        Outcome cached = behindLedger(f, "no key update",
                () -> reports.subLedgerBook(f.actor, f.ledger, "2026-01", f.cash, 1, 20),
                () -> vouchers.update(f.actor, f.ledger, previous.id(), update(f, previous, "50")));
        assertThat(cached.failure).isNull();
        assertThat(((ReportResponses.SubLedgerPage) cached.value).periodDebit()).isEqualByComparingTo("50");
        Outcome written = behindLedger(f, "share", () -> vouchers.create(f.actor, f.ledger, request(f, "25")),
                () -> {
                    var page = reports.subLedgerBook(f.actor, f.ledger, "2026-01", f.cash, 1, 20);
                    assertThat(page.periodDebit()).isEqualByComparingTo("50");
                });
        assertThat(written.failure).isNull();
        assertThat(reports.subLedgerBook(f.actor, f.ledger, "2026-01", f.cash, 1, 20).periodDebit()).isEqualByComparingTo("75");
    }

    @Test
    void foreignKeyKeyShareDoesNotBlockLedgerCommandsOrCauseAnUpgrade() throws Exception {
        Fixture f = fixture();
        var executor = Executors.newSingleThreadExecutor();
        Future<?>[] running = new Future<?>[1];
        try {
            tx().executeWithoutResult(status -> {
                jdbc.queryForObject("select id from ledger where id = ? for key share", UUID.class, f.ledger);
                running[0] = executor.submit(() -> vouchers.create(f.actor, f.ledger, request(f, "10")));
                try { assertThat(running[0].get(5, TimeUnit.SECONDS)).isNotNull(); }
                catch (Exception failure) { throw new AssertionError("FK KEY SHARE must be compatible through event append", failure); }
            });
        } finally {
            if (running[0] != null) running[0].get(10, TimeUnit.SECONDS);
            executor.shutdown();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void workersSkipBusyLedgerBeforeClaimingJobOrProjectionRowsThenFinishCorrectly() throws Exception {
        drain();
        while (rebuildWorker.processNextJob()) { }
        Fixture f = fixture();
        vouchers.create(f.actor, f.ledger, request(f, "100"));
        Fixture ordinary = fixture();
        vouchers.create(ordinary.actor, ordinary.ledger, request(ordinary, "25"));
        var job = rebuilds.request(f.actor, f.ledger, new BalanceRebuildRequests.Create(null, null, "lock-order rebuild"));
        var executor = Executors.newSingleThreadExecutor();
        try {
            tx().executeWithoutResult(status -> {
                jdbc.queryForList("select id from ledger where id in (?, ?) order by id for no key update", f.ledger, ordinary.ledger);
                try {
                    assertThat(executor.submit(() -> projection.applyPendingBatchDetailed(10, true).processed()).get(5, TimeUnit.SECONDS)).isFalse();
                    assertThat(executor.submit(() -> rebuildWorker.processNextJob()).get(5, TimeUnit.SECONDS)).isFalse();
                } catch (Exception failure) { throw new AssertionError("workers must skip a busy ledger", failure); }
                jdbc.execute("set local lock_timeout = '500ms'");
                jdbc.queryForObject("select id from balance_rebuild_job where id = ? for update", UUID.class, job.id());
                jdbc.queryForList("select period_id from balance_projection_state where ledger_id = ? for update", f.ledger);
                jdbc.queryForObject("select id from accounting_period where id = ? for update", UUID.class, f.period);
            });
        } finally {
            executor.shutdown();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(rebuildWorker.processNextJob()).isTrue();
        assertThat(rebuilds.find(f.actor, f.ledger, job.id()).status()).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject("""
                select closing_debit_base from account_period_balance where ledger_id = ? and period_id = ? and account_id = ?
                """, BigDecimal.class, f.ledger, f.period, f.cash)).isEqualByComparingTo("100");
    }

    @Test
    void sourceStepsAssetsAccountsAndRenumberAcquireLedgerBeforeBusinessOrAdvisoryLocks() throws Exception {
        Fixture f = fixture();
        var voucher = vouchers.create(f.actor, f.ledger, request(f, "10"));
        assertThat(behindLedger(f, "no key update",
                () -> closing.generate(f.actor, f.ledger, f.period, PeriodClosingStepType.EXPENSE_TRANSFER),
                () -> jdbc.queryForObject("select id from accounting_period where id = ? for update", UUID.class, f.period)).failure).isNull();
        assertThat(behindLedger(f, "no key update",
                () -> ledgers.createAccount(f.actor, f.ledger, new LedgerRequests.AccountCreate("560101", "锁顺序测试科目", "PERIOD_EXPENSE", "DEBIT")),
                () -> lockEpochAndState(f)).failure).isNull();
        UUID expense = account(f.ledger, "560101");
        var category = assets.createCategory(f.actor, f.ledger, new FixedAssetRequests.CategoryCreate(
                "LOCK", "lock-order category", 36, BigDecimal.ZERO,
                f.capital, f.capital, expense, expense, expense, expense, expense));
        assertThat(behindLedger(f, "no key update", () -> assets.createAsset(f.actor, f.ledger,
                new FixedAssetRequests.AssetCreate(category.id(), "FA-LOCK", "lock-order asset", BigDecimal.ONE,
                        LocalDate.of(2025, 12, 1), new BigDecimal("3600"), BigDecimal.ZERO, 36, BigDecimal.ZERO,
                        BigDecimal.ZERO, 0, BigDecimal.ZERO, null, null, f.capital, f.capital, expense, expense,
                        expense, expense, expense, null)),
                () -> jdbc.queryForObject("select id from fixed_asset_category where id = ? for update", UUID.class, category.id())).failure).isNull();
        assertThat(behindLedger(f, "no key update", () -> assets.generateDepreciation(f.actor, f.ledger,
                new FixedAssetRequests.DepreciationAction(f.period, "initial generation")),
                () -> jdbc.queryForList("select id from fixed_asset where ledger_id = ? for update", f.ledger)).failure).isNull();
        var parameters = new VoucherRenumbering.Request(f.period, VoucherRenumbering.Mode.NUMBER_ORDER, "10");
        var preview = renumber.preview(f.actor, f.ledger, parameters);
        assertThat(behindLedger(f, "no key update", () -> renumber.execute(f.actor, f.ledger,
                new VoucherRenumbering.ExecuteRequest(f.period, parameters.mode(), "10", preview.previewFingerprint()), "lock-order-operation"),
                () -> assertThat(jdbc.queryForObject("select pg_try_advisory_xact_lock(hashtext(?))", Boolean.class,
                        "voucher-renumber:" + f.ledger + ":" + f.actor + ":lock-order-operation")).isTrue()).failure).isNull();
        assertThat(vouchers.find(f.actor, f.ledger, voucher.id()).voucherNumber()).isEqualTo("10");
    }

    @Test
    void importCommitAndSourceResetWaitBeforeHeaderStepVoucherAndCacheRows() throws Exception {
        Fixture f = fixture();
        byte[] content;
        try (var workbook = new org.apache.poi.hssf.usermodel.HSSFWorkbook();
             var output = new java.io.ByteArrayOutputStream()) {
            var sheet = workbook.createSheet("科目列表");
            var header = sheet.createRow(0);
            var row = sheet.createRow(1);
            String[] titles = {"编码", "名称", "类别", "余额方向"};
            String[] values = {"560101", "并发导入测试", "期间费用", "借"};
            for (int i = 0; i < titles.length; i++) {
                header.createCell(i).setCellValue(titles[i]);
                row.createCell(i).setCellValue(values[i]);
            }
            workbook.write(output);
            content = output.toByteArray();
        }
        var preview = accountExchange.preview(f.actor, f.ledger, AccountExchangeService.Format.KINGDEE,
                "r07.xls", content.length, new java.io.ByteArrayInputStream(content));
        assertThat(preview.errorCount()).isZero();
        assertThat(behindLedger(f, "no key update", () -> accountExchange.commit(f.actor, f.ledger, preview.id()),
                () -> {
                    jdbc.queryForObject("select id from account_import where id = ? for update", UUID.class, preview.id());
                    lockEpochAndState(f);
                }).failure).isNull();
        UUID expense = account(f.ledger, "560101");
        vouchers.create(f.actor, f.ledger, new VoucherRequests.Create(f.period, LocalDate.of(2026, 1, 15), "记", null,
                "expense for source reset", List.of(
                        new VoucherRequests.Line(expense, "DEBIT", "CNY", new BigDecimal("100"), BigDecimal.ONE, "expense"),
                        new VoucherRequests.Line(f.capital, "CREDIT", "CNY", new BigDecimal("100"), BigDecimal.ONE, "capital"))));
        var generated = closing.generate(f.actor, f.ledger, f.period, PeriodClosingStepType.EXPENSE_TRANSFER);
        assertThat(generated.voucherId()).isNotNull();
        assertThat(behindLedger(f, "no key update", () -> closing.resetStep(f.actor, f.ledger, f.period,
                PeriodClosingStepType.EXPENSE_TRANSFER, "deterministic reset"), () -> {
                    jdbc.queryForObject("select id from period_closing_step where ledger_id = ? and period_id = ? and step_type = 'EXPENSE_TRANSFER' for update",
                            UUID.class, f.ledger, f.period);
                    jdbc.queryForObject("select id from voucher where id = ? for update", UUID.class, generated.voucherId());
                    lockEpochAndState(f);
                }).failure).isNull();
        assertThat(jdbc.queryForObject("select count(*) from voucher where id = ?", Integer.class, generated.voucherId())).isZero();
    }

    @Test
    void concurrentAutoNumbersIdempotencyAndOptimisticUpdatesKeepTheirContracts() throws Exception {
        Fixture f = fixture();
        var numbered = pairBehindLedger(f,
                () -> vouchers.create(f.actor, f.ledger, request(f, "10")),
                () -> vouchers.create(f.actor, f.ledger, request(f, "20")));
        assertThat(numbered).allSatisfy(result -> assertThat(result.failure).isNull());
        assertThat(numbered.stream().map(result -> ((VoucherResponses.Voucher) result.value).voucherNumber())).containsExactlyInAnyOrder("1", "2");
        var idempotent = pairBehindLedger(f,
                () -> vouchers.create(f.actor, f.ledger, request(f, "30"), "concurrent-same"),
                () -> vouchers.create(f.actor, f.ledger, request(f, "30"), "concurrent-same"));
        assertThat(idempotent).allSatisfy(result -> assertThat(result.failure).isNull());
        var current = (VoucherResponses.Voucher) idempotent.get(0).value;
        assertThat(((VoucherResponses.Voucher) idempotent.get(1).value).id()).isEqualTo(current.id());
        assertThat(count("voucher", f)).isEqualTo(3);
        var reused = pairBehindLedger(f,
                () -> vouchers.create(f.actor, f.ledger, request(f, "35"), "concurrent-different"),
                () -> vouchers.create(f.actor, f.ledger, request(f, "36"), "concurrent-different"));
        assertThat(reused.stream().filter(result -> result.failure == null)).hasSize(1);
        assertThat(reused.stream().filter(result -> result.failure != null).map(result -> ((ApiProblemException) result.failure).code()))
                .containsExactly("IDEMPOTENCY_KEY_REUSED");
        var conflicting = pairBehindLedger(f,
                () -> vouchers.update(f.actor, f.ledger, current.id(), update(f, current, "40")),
                () -> vouchers.update(f.actor, f.ledger, current.id(), update(f, current, "50")));
        assertThat(conflicting.stream().filter(result -> result.failure == null)).hasSize(1);
        assertThat(conflicting.stream().filter(result -> result.failure != null).map(result -> ((ApiProblemException) result.failure).code()))
                .containsExactly("RESOURCE_VERSION_CONFLICT");
        drain();
        assertThat(jdbc.queryForObject("""
                select closing_debit_base - closing_credit_base from account_period_balance
                where ledger_id = ? and period_id = ? and account_id = ?
                """, BigDecimal.class, f.ledger, f.period, f.cash)).isEqualByComparingTo(jdbc.queryForObject("""
                select sum(case when l.side = 'DEBIT' then l.base_amount else -l.base_amount end)
                from voucher v join voucher_line l on l.ledger_id = v.ledger_id and l.voucher_id = v.id
                where v.ledger_id = ? and v.period_id = ? and l.account_id = ? and v.status = 'POSTED' and v.deleted_at is null
                """, BigDecimal.class, f.ledger, f.period, f.cash));
    }

    @Test
    void workerFailureRecordingLocksLedgerBeforeJobAndStateAndCanRecover() throws Exception {
        for (boolean rebuild : List.of(false, true)) {
            drain();
            while (rebuildWorker.processNextJob()) { }
            Fixture f = fixture();
            vouchers.create(f.actor, f.ledger, request(f, "100"));
            var job = rebuild ? rebuilds.request(f.actor, f.ledger, new BalanceRebuildRequests.Create(null, null, "injected failure")) : null;
            jdbc.execute("""
                    create function reject_r07_projection() returns trigger language plpgsql as $$
                    begin raise exception 'R07 injected worker failure'; end $$
                    """);
            jdbc.execute("create trigger reject_r07_projection before insert on account_period_balance for each row execute function reject_r07_projection()");
            var executor = Executors.newSingleThreadExecutor();
            var failed = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            var ready = new CountDownLatch(1);
            var pid = new java.util.concurrent.atomic.AtomicInteger();
            Future<Outcome> future = executor.submit(() -> {
                try {
                    assertThatThrownBy(() -> {
                        if (rebuild) rebuildWorker.processNextJob();
                        else projection.applyPendingBatch(100);
                    }).hasMessageContaining("R07 injected worker failure");
                    failed.countDown();
                    assertThat(resume.await(10, TimeUnit.SECONDS)).isTrue();
                    tx().executeWithoutResult(status -> {
                        pid.set(jdbc.queryForObject("select pg_backend_pid()", Integer.class));
                        ready.countDown();
                        if (rebuild) rebuildWorker.failRunningJob();
                        else projection.recordFailure();
                    });
                    return new Outcome(null, null);
                } finally { failed.countDown(); }
            });
            try {
                assertThat(failed.await(10, TimeUnit.SECONDS)).isTrue();
                tx().executeWithoutResult(status -> {
                    int holder = jdbc.queryForObject("select pg_backend_pid()", Integer.class);
                    jdbc.queryForObject("select id from ledger where id = ? for no key update", UUID.class, f.ledger);
                    resume.countDown();
                    awaitBlocked(holder, new Task(pid, ready, future));
                    jdbc.execute("set local lock_timeout = '500ms'");
                    if (rebuild) jdbc.queryForObject("select id from balance_rebuild_job where id = ? for update", UUID.class, job.id());
                    jdbc.queryForList("select period_id from balance_projection_state where ledger_id = ? for update", f.ledger);
                });
                assertThat(future.get(10, TimeUnit.SECONDS).failure).isNull();
                assertThat(jdbc.queryForObject("select status from balance_projection_state where ledger_id = ? and period_id = ?",
                        String.class, f.ledger, f.period)).isEqualTo("FAILED");
            } finally {
                resume.countDown();
                try { future.get(15, TimeUnit.SECONDS); }
                finally {
                    executor.shutdown();
                    assertThat(executor.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
                    jdbc.execute("drop trigger reject_r07_projection on account_period_balance");
                    jdbc.execute("drop function reject_r07_projection()");
                }
            }
            if (rebuild) {
                assertThat(rebuilds.find(f.actor, f.ledger, job.id()).status()).isEqualTo("FAILED");
                var retry = rebuilds.request(f.actor, f.ledger, new BalanceRebuildRequests.Create(null, null, "explicit recovery"));
                assertThat(rebuildWorker.processNextJob()).isTrue();
                assertThat(rebuilds.find(f.actor, f.ledger, retry.id()).status()).isEqualTo("SUCCEEDED");
            } else {
                jdbc.update("update balance_projection_state set next_attempt_at = now() where ledger_id = ?", f.ledger);
                drain();
            }
            assertThat(jdbc.queryForObject("select closing_debit_base from account_period_balance where ledger_id = ? and period_id = ? and account_id = ?",
                    BigDecimal.class, f.ledger, f.period, f.cash)).isEqualByComparingTo("100");
        }
    }

    private Outcome behindLedger(Fixture f, String mode, Callable<?> command, Runnable holderAction) throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        Task[] task = new Task[1];
        try {
            tx().executeWithoutResult(status -> {
                int holder = jdbc.queryForObject("select pg_backend_pid()", Integer.class);
                jdbc.queryForObject("select id from ledger where id = ? for " + mode, UUID.class, f.ledger);
                task[0] = start(executor, command);
                awaitBlocked(holder, task[0]);
                jdbc.execute("set local lock_timeout = '500ms'");
                holderAction.run();
            });
            return task[0].future.get(15, TimeUnit.SECONDS);
        } finally {
            if (task[0] != null) task[0].future.get(15, TimeUnit.SECONDS);
            executor.shutdown();
            assertThat(executor.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
        }
    }

    private List<Outcome> pairBehindLedger(Fixture f, Callable<?> first, Callable<?> second) throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        Task[] tasks = new Task[2];
        try {
            tx().executeWithoutResult(status -> {
                int holder = jdbc.queryForObject("select pg_backend_pid()", Integer.class);
                jdbc.queryForObject("select id from ledger where id = ? for no key update", UUID.class, f.ledger);
                tasks[0] = start(executor, first);
                tasks[1] = start(executor, second);
                awaitBlocked(holder, tasks[0]);
                awaitBlocked(holder, tasks[1]);
            });
            return List.of(tasks[0].future.get(15, TimeUnit.SECONDS), tasks[1].future.get(15, TimeUnit.SECONDS));
        } finally {
            for (Task task : tasks) if (task != null) task.future.get(15, TimeUnit.SECONDS);
            executor.shutdown();
            assertThat(executor.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
        }
    }

    private Task start(ExecutorService executor, Callable<?> command) {
        var pid = new java.util.concurrent.atomic.AtomicInteger();
        var ready = new CountDownLatch(1);
        Future<Outcome> future = executor.submit(() -> {
            try {
                Object value = tx().execute(status -> {
                    jdbc.execute("set local statement_timeout = '12s'");
                    pid.set(jdbc.queryForObject("select pg_backend_pid()", Integer.class));
                    ready.countDown();
                    try { return command.call(); }
                    catch (RuntimeException failure) { throw failure; }
                    catch (Exception failure) { throw new RuntimeException(failure); }
                });
                return new Outcome(value, null);
            } catch (RuntimeException failure) { return new Outcome(null, failure); }
        });
        return new Task(pid, ready, future);
    }

    private void awaitBlocked(int holder, Task task) {
        try {
            assertThat(task.ready.await(5, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < 250; i++) {
                // A second waiter can queue behind the first waiter on the same tuple.
                if (Boolean.TRUE.equals(jdbc.queryForObject("""
                        with recursive blockers(pid) as (
                            select unnest(pg_blocking_pids(?))
                            union select unnest(pg_blocking_pids(pid)) from blockers
                        ) select exists (select 1 from blockers where pid = ?)
                        """, Boolean.class, task.pid.get(), holder))) return;
                if (task.future.isDone()) break;
                Thread.sleep(20);
            }
            throw new AssertionError("command must wait for the ledger before touching child resources");
        } catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new AssertionError(failure); }
    }

    private void lockEpochAndState(Fixture f) {
        jdbc.queryForObject("select epoch from sub_ledger_checkpoint_epoch where ledger_id = ? for update", Long.class, f.ledger);
        jdbc.queryForList("select account_id from sub_ledger_checkpoint_state where ledger_id = ? for update", f.ledger);
    }

    private TransactionTemplate tx() { return new TransactionTemplate(transactions); }
    private void drain() { for (int i = 0; i < 200 && projection.applyPendingBatch(100); i++) { } }
    private long count(String table, Fixture f) { return jdbc.queryForObject("select count(*) from " + table + " where ledger_id = ?", Long.class, f.ledger); }
    private UUID account(UUID ledger, String code) { return jdbc.queryForObject("select id from ledger_account where ledger_id = ? and code = ?", UUID.class, ledger, code); }
    private Fixture fixture() {
        UUID actor = UUID.randomUUID();
        UUID ledger = ledgers.create(new CurrentUserResolver.ResolvedUser(actor, "lock-order", actor.toString()),
                new LedgerRequests.Create("R07 interleaving", "SME", "v1", "CNY", LocalDate.of(2026, 1, 1), false)).id();
        return new Fixture(actor, ledger, ledgers.periodId(ledger, "2026-01"), account(ledger, "1001"), account(ledger, "3001"));
    }
    private VoucherRequests.Create request(Fixture f, String amount) {
        var cashItems = jdbc.queryForList("select id from cash_flow_item where ledger_id = ? and code = 'SME_CF_01_SALES_RECEIPTS'", UUID.class, f.ledger);
        UUID cashFlow = cashItems.isEmpty() ? null : cashItems.getFirst();
        return new VoucherRequests.Create(f.period, LocalDate.of(2026, 1, 15), "记", null, "lock-order fixture", List.of(
                new VoucherRequests.Line(f.cash, "DEBIT", "CNY", new BigDecimal(amount), BigDecimal.ONE, "cash", cashFlow, null, null, List.of()),
                new VoucherRequests.Line(f.capital, "CREDIT", "CNY", new BigDecimal(amount), BigDecimal.ONE, "capital")));
    }
    private VoucherRequests.Update update(Fixture f, VoucherResponses.Voucher voucher, String amount) {
        return new VoucherRequests.Update(voucher.version(), f.period, voucher.voucherDate(), "记", voucher.voucherNumber(), "lock-order update", request(f, amount).lines());
    }
    private record Fixture(UUID actor, UUID ledger, UUID period, UUID cash, UUID capital) { }
    private record Outcome(Object value, RuntimeException failure) { }
    private record Task(java.util.concurrent.atomic.AtomicInteger pid, CountDownLatch ready, Future<Outcome> future) { }
}
