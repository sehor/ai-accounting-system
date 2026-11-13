package com.example.accounting.reporting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doAnswer;

import com.example.accounting.identity.CurrentUserResolver;
import com.example.accounting.ledger.*;
import com.example.accounting.reporting.internal.persistence.JdbcReportingRepository;
import com.example.accounting.reporting.internal.port.BalanceProjectionRepository;
import com.example.accounting.reporting.internal.port.BalanceRebuildRepository;
import com.example.accounting.shared.web.ApiProblemException;
import com.example.accounting.voucher.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;

/** Real commits between repository calls, without production test hooks. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "accounting.balance.worker-enabled=false", "app.security.local-user-header-enabled=true"})
class QuerySnapshotIntegrationTest {
    @Autowired LedgerService ledgers;
    @Autowired VoucherService vouchers;
    @Autowired ReportingService reports;
    @Autowired BalanceProjectionRepository projection;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired BalanceRebuildService rebuilds;
    @Autowired BalanceRebuildRepository rebuildWorker;
    @LocalServerPort int port;
    @MockitoSpyBean JdbcReportingRepository repository;

    @AfterEach void clearMetadata() { BalanceReadMetadata.clear(); }

    @Test
    void voucherCommitAfterReadyCannotMixOldBalancesAndNewEntries() throws Exception {
        Fixture f = fixture();
        doAnswer(call -> {
            Object ready = call.callRealMethod();
            commit(() -> vouchers.create(f.actor, f.ledger, request(f, "50")));
            return ready;
        }).when(repository).dimensionProjectionReady(eq(f.ledger), any(PeriodRange.class));
        assertOldDimensionPage(f);
    }

    @Test
    void workerCommitAfterBalancesCannotMixOldBalancesAndNewEntries() throws Exception {
        Fixture f = fixture();
        doAnswer(call -> {
            Object balances = call.callRealMethod();
            commit(() -> { vouchers.create(f.actor, f.ledger, request(f, "50")); drain(); });
            return balances;
        }).when(repository).dimensionLedgerBalances(eq(f.ledger), any(), any(), any(), anyList());
        assertOldDimensionPage(f);
    }

    @Test
    void outerReadCommittedTransactionDoesNotWeakenReportSnapshot() {
        Fixture f = fixture();
        doAnswer(call -> {
            Object ready = call.callRealMethod();
            commit(() -> { vouchers.create(f.actor, f.ledger, request(f, "50")); drain(); });
            return ready;
        }).when(repository).dimensionProjectionReady(eq(f.ledger), any());
        new TransactionTemplate(transactions).executeWithoutResult(ignored -> assertOldDimensionPage(f));
    }

    @Test void updatesAndDeletesAfterReadyAreInvisibleUntilTheNextQuery() throws Exception {
        for (boolean delete : List.of(false, true)) {
            Fixture f = fixture();
            UUID id = jdbc.queryForObject("select id from voucher where ledger_id = ?", UUID.class, f.ledger);
            var voucher = vouchers.find(f.actor, f.ledger, id);
            doAnswer(call -> {
                Object ready = call.callRealMethod();
                commit(() -> {
                    if (delete) vouchers.delete(f.actor, f.ledger, id);
                    else vouchers.update(f.actor, f.ledger, id, new VoucherRequests.Update(voucher.version(),
                            f.period, voucher.voucherDate(), "记", voucher.voucherNumber(), "snapshot update", request(f, "50").lines()));
                    drain();
                });
                return ready;
            }).when(repository).dimensionProjectionReady(eq(f.ledger), any());
            assertOldDimensionPage(f);
        }
    }

    @Test void rebuildAndFailedStateCommitsAfterReadyKeepOldSnapshotButNextQueryRejects() throws Exception {
        for (boolean failed : List.of(false, true)) {
            Fixture f = fixture();
            doAnswer(call -> {
                Object ready = call.callRealMethod();
                commit(() -> {
                    rebuilds.request(f.actor, f.ledger, new BalanceRebuildRequests.Create("2026-01", "2026-01", "R08 test"));
                    if (failed) {
                        // Fault injection only in the disposable schema, following the real command lock order.
                        new TransactionTemplate(transactions).executeWithoutResult(ignored -> {
                            rebuildWorker.lockLedger(f.ledger);
                            jdbc.update("update balance_projection_state set status = 'FAILED' where ledger_id = ?", f.ledger);
                            jdbc.update("update balance_rebuild_job set status = 'FAILED', completed_at = now() where ledger_id = ?", f.ledger);
                        });
                    }
                });
                return ready;
            }).when(repository).dimensionProjectionReady(eq(f.ledger), any());
            assertOldDimensionPage(f);
            org.mockito.Mockito.reset(repository);
            assertThatThrownBy(() -> reports.dimensionLedger(f.actor, f.ledger, dimensionRequest(f)))
                    .isInstanceOfSatisfying(ApiProblemException.class,
                            e -> assertThat(e.code()).isEqualTo("BALANCE_PROJECTION_NOT_READY"));
            if (!failed) {
                while (rebuildWorker.processNextJob()) { }
                assertOldDimensionPage(f);
            }
        }
    }

    @Test void monthlyFinanceQueryUsesOneSnapshotAndDoesNotHideEarlierFallback() throws Exception {
        Fixture f = fixture();
        // January pending; February remains READY. The last read must not erase fallback metadata.
        new TransactionTemplate(transactions).executeWithoutResult(ignored -> {
            rebuildWorker.lockLedger(f.ledger);
            jdbc.update("update balance_projection_state set status = 'FAILED' where ledger_id = ? and period_id = ?", f.ledger, f.period);
        });
        doAnswer(call -> {
            Object result = call.callRealMethod();
            commit(() -> { vouchers.create(f.actor, f.ledger, request(f, "50")); drain(); });
            return result;
        }).when(repository).trialBalance(eq(f.ledger), eq(PeriodRange.single("2026-01")), eq(false));
        var rows = reports.financeQuery(f.actor, f.ledger, new FinanceQueryRequests.Query("BALANCE", "2026-01", "2026-02",
                List.of("MONTH"), new FinanceQueryRequests.Filters(List.of("1001"), null)));
        assertThat(rows).hasSize(2);
        assertThat(rows).allSatisfy(row -> assertThat(row.amount()).isEqualByComparingTo("100"));
        assertThat(BalanceReadMetadata.current().source()).isEqualTo("live-fallback");
        org.mockito.Mockito.reset(repository);
        reports.trialBalance(f.actor, f.ledger, "2026-02");
        assertThat(BalanceReadMetadata.current().source()).isEqualTo("projection");
    }

    @Test void generalLedgerPeriodAndYearTotalsDoNotStraddleWorkerCommit() throws Exception {
        Fixture f = fixture();
        var once = new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(call -> {
            Object result = call.callRealMethod();
            if (once.compareAndSet(false, true)) commit(() -> { vouchers.create(f.actor, f.ledger, request(f, "50")); drain(); });
            return result;
        }).when(repository).trialBalance(eq(f.ledger), any(PeriodRange.class), eq(true));
        var page = reports.generalLedgerBook(f.actor, f.ledger, "2026-01", 1, 50);
        assertThat(page.data()).filteredOn(row -> row.accountId().equals(f.cash)).singleElement().satisfies(row -> {
            assertThat(row.periodDebit()).isEqualByComparingTo("100");
            assertThat(row.yearDebit()).isEqualByComparingTo("100");
            assertThat(row.endingBalance()).isEqualByComparingTo("100");
        });
    }

    @Test void statutoryCashFlowAmountsAndQualityRemainInTheSameSnapshot() throws Exception {
        Fixture f = fixture();
        var before = reports.statutoryStatement(f.actor, f.ledger, "cash-flow", "2026-01", "VOUCHER");
        var once = new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(call -> {
            Object result = call.callRealMethod();
            if (once.compareAndSet(false, true)) commit(() -> { vouchers.create(f.actor, f.ledger, request(f, "50")); drain(); });
            return result;
        }).when(repository).cashFlowAmounts(eq(f.ledger), any(), anySet(), anySet());
        assertThat(reports.statutoryStatement(f.actor, f.ledger, "cash-flow", "2026-01", "VOUCHER")).isEqualTo(before);
        assertThat(once).isTrue();
    }

    @Test void statutoryPrimaryAndComparativeAmountsKeepOneVersion() throws Exception {
        for (String type : List.of("balance-sheet", "income-statement")) {
            Fixture f = fixture();
            Fixture posting = "income-statement".equals(type)
                    ? new Fixture(f.actor, f.ledger, f.period, f.cash, account(f.ledger, "5001")) : f;
            var before = reports.statutoryStatement(f.actor, f.ledger, type, "2026-01");
            var once = new java.util.concurrent.atomic.AtomicBoolean();
            doAnswer(call -> {
                Object result = call.callRealMethod();
                if (once.compareAndSet(false, true)) commit(() -> { vouchers.create(f.actor, f.ledger, request(posting, "50")); drain(); });
                return result;
            }).when(repository).formulaAccountAmounts(eq(f.ledger), any(), anyBoolean());
            assertThat(reports.statutoryStatement(f.actor, f.ledger, type, "2026-01")).isEqualTo(before);
            assertThat(once).isTrue();
        }
    }

    @Test void dimensionFinanceQueryKeepsReadyCheckAndAmountsInOneSnapshot() throws Exception {
        Fixture f = fixture();
        doAnswer(call -> {
            Object ready = call.callRealMethod();
            commit(() -> { vouchers.create(f.actor, f.ledger, request(f, "50")); drain(); });
            return ready;
        }).when(repository).dimensionProjectionReady(eq(f.ledger), any());
        var rows = reports.financeQuery(f.actor, f.ledger, new FinanceQueryRequests.Query("BALANCE", "2026-01", "2026-01",
                List.of("ACCOUNT", "CURRENCY"), new FinanceQueryRequests.Filters(List.of("1001"), "CNY")));
        assertThat(rows).singleElement().satisfies(row -> assertThat(row.amount()).isEqualByComparingTo("100"));
    }

    @Test void legacyReadModeAlsoUsesOneSnapshotAcrossPeriods() throws Exception {
        Fixture f = fixture();
        Object oldMode = org.springframework.test.util.ReflectionTestUtils.getField(repository, "readMode");
        try {
            org.springframework.test.util.ReflectionTestUtils.setField(repository, "readMode", "legacy");
            doAnswer(call -> {
                Object result = call.callRealMethod();
                commit(() -> vouchers.create(f.actor, f.ledger, request(f, "50")));
                return result;
            }).when(repository).trialBalance(eq(f.ledger), eq(PeriodRange.single("2026-01")), eq(false));
            var rows = reports.financeQuery(f.actor, f.ledger, new FinanceQueryRequests.Query("BALANCE", "2026-01", "2026-02",
                    List.of("MONTH"), new FinanceQueryRequests.Filters(List.of("1001"), null)));
            assertThat(rows).hasSize(2).allSatisfy(row -> assertThat(row.amount()).isEqualByComparingTo("100"));
            assertThat(BalanceReadMetadata.current().source()).isEqualTo("live-fallback");
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(repository, "readMode", oldMode);
        }
    }

    @Test void httpMonthlyQueryRetainsFallbackHeaderWhenLastPeriodUsesProjection() throws Exception {
        Fixture f = fixture();
        new TransactionTemplate(transactions).executeWithoutResult(ignored -> {
            rebuildWorker.lockLedger(f.ledger);
            jdbc.update("update balance_projection_state set status = 'FAILED' where ledger_id = ? and period_id = ?", f.ledger, f.period);
        });
        String body = "{\"metric\":\"BALANCE\",\"periodFrom\":\"2026-01\",\"periodTo\":\"2026-02\","
                + "\"groupBy\":[\"MONTH\"],\"filters\":{\"accountCodes\":[\"1001\"]}}";
        var response = post(f, "/v1/ledgers/" + f.ledger + "/finance-query", body);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("X-Balance-Source")).contains("live-fallback");
        var rows = new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.body());
        assertThat(rows.size()).isEqualTo(2);
        assertThat(new BigDecimal(rows.get(0).get("amount").asText())).isEqualByComparingTo("100");
        assertThat(new BigDecimal(rows.get(1).get("amount").asText())).isEqualByComparingTo("100");
    }

    @Test void cacheWritingSubLedgerKeepsOpeningAndRunningTotalsConsistentWhileWriterWaits() throws Exception {
        for (boolean warm : List.of(false, true)) {
            Fixture f = fixture();
            Fixture feb = new Fixture(f.actor, f.ledger, ledgers.periodId(f.ledger, "2026-02"), f.cash, f.capital);
            var febRequest = request(feb, "50");
            vouchers.create(f.actor, f.ledger, new VoucherRequests.Create(feb.period, LocalDate.of(2026, 2, 15),
                    "记", null, "February", febRequest.lines()));
            drain();
            UUID id = jdbc.queryForObject("select id from voucher where ledger_id = ? and period_id = ?", UUID.class, f.ledger, f.period);
            var voucher = vouchers.find(f.actor, f.ledger, id);
            if (warm) reports.subLedgerBook(f.actor, f.ledger, "2026-02", f.cash, 1, 50);
            try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
                var pid = new java.util.concurrent.atomic.AtomicInteger();
                var ready = new CountDownLatch(1);
                var pending = new java.util.concurrent.atomic.AtomicReference<Future<?>>();
                new TransactionTemplate(transactions).executeWithoutResult(ignored -> {
                    int holder = jdbc.queryForObject("select pg_backend_pid()", Integer.class);
                    var page = reports.subLedgerBook(f.actor, f.ledger, "2026-02", f.cash, 1, 50);
                    pending.set(pool.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                        jdbc.execute("set local lock_timeout = '10s'");
                        pid.set(jdbc.queryForObject("select pg_backend_pid()", Integer.class));
                        ready.countDown();
                        vouchers.update(f.actor, f.ledger, id, new VoucherRequests.Update(voucher.version(), f.period,
                                voucher.voucherDate(), "记", voucher.voucherNumber(), "prior period update", request(f, "200").lines()));
                    })));
                    try {
                        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                        boolean blocked = false;
                        for (int i = 0; i < 100; i++) {
                            blocked = Boolean.TRUE.equals(jdbc.queryForObject(
                                    "select ? = any(pg_blocking_pids(?))", Boolean.class, holder, pid.get()));
                            if (blocked) break;
                            Thread.sleep(20);
                        }
                        assertThat(blocked).isTrue();
                    } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new AssertionError(e); }
                    assertThat(page.openingBalance()).isEqualByComparingTo("100");
                    assertThat(page.periodDebit()).isEqualByComparingTo("50");
                    assertThat(page.endingBalance()).isEqualByComparingTo("150");
                    assertThat(page.data()).singleElement().satisfies(row -> assertThat(row.balance()).isEqualByComparingTo("150"));
                });
                pending.get().get(15, TimeUnit.SECONDS);
            }
            // Pending projection uses facts; the cache remains valid for unchanged February entries.
            assertThat(reports.subLedgerBook(f.actor, f.ledger, "2026-02", f.cash, 1, 50).endingBalance()).isEqualByComparingTo("250");
            assertThat(BalanceReadMetadata.current().source()).isEqualTo("live-fallback");
            drain();
            assertThat(reports.subLedgerBook(f.actor, f.ledger, "2026-02", f.cash, 1, 50).endingBalance()).isEqualByComparingTo("250");
            assertThat(BalanceReadMetadata.current().source()).isEqualTo("projection");
        }
    }

    @Test void httpResponsePairsOldSnapshotWithOldWatermarkAndThenSeesNewVersion() throws Exception {
        Fixture f = fixture();
        reports.trialBalance(f.actor, f.ledger, "2026-01");
        var before = BalanceReadMetadata.current();
        doAnswer(call -> {
            Object result = call.callRealMethod();
            commit(() -> { vouchers.create(f.actor, f.ledger, request(f, "50")); drain(); });
            return result;
        }).when(repository).dimensionProjectionReady(eq(f.ledger), any());
        String path = "/v1/ledgers/" + f.ledger + "/books/dimension-ledger:query";
        String body = "{\"periodFrom\":\"2026-01\",\"periodTo\":\"2026-01\",\"accountId\":\"" + f.cash + "\"}";
        var response = post(f, path, body);
        assertThat(response.statusCode()).isEqualTo(200);
        var json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.body());
        assertThat(json.get("projectionStatus").asText()).isEqualTo("READY");
        BigDecimal balanceTotal = BigDecimal.ZERO;
        for (var row : json.get("balances")) balanceTotal = balanceTotal.add(new BigDecimal(row.get("base").get("periodDebit").asText()));
        assertThat(balanceTotal).isEqualByComparingTo("100");
        assertThat(json.get("entries").size()).isEqualTo(1);
        assertThat(new BigDecimal(json.get("entries").get(0).get("baseDebit").asText())).isEqualByComparingTo("100");
        assertThat(response.headers().firstValue("X-Balance-Source")).contains("projection");
        assertThat(response.headers().firstValue("X-Balance-As-Of")).contains(before.asOf().toString());
        assertThat(response.headers().firstValue("X-Balance-Lag-Ms")).contains(Long.toString(before.lagMs()));
        org.mockito.Mockito.reset(repository);
        assertThat(post(f, path, body).body()).contains("150");
    }

    private HttpResponse<String> post(Fixture f, String path, String body) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                    .timeout(Duration.ofSeconds(20)).header("X-User-Id", f.actor.toString())
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }

    private DimensionLedgerRequests.Query dimensionRequest(Fixture f) {
        return new DimensionLedgerRequests.Query("2026-01", "2026-01", f.cash, "CNY", null, null, 1, 50);
    }

    private void assertOldDimensionPage(Fixture f) {
        var page = reports.dimensionLedger(f.actor, f.ledger,
                dimensionRequest(f));
        assertThat(page.projectionStatus()).isEqualTo("READY");
        assertThat(page.balances().stream().map(row -> row.base().periodDebit())
                .reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo("100");
        assertThat(page.entries().stream().map(ReportResponses.DimensionLedgerEntry::baseDebit)
                .reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo("100");
        assertThat(page.pagination().totalItems()).isEqualTo(1);
    }

    private void commit(Runnable operation) throws Exception {
        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            pool.submit(() -> { try { operation.run(); } finally { BalanceReadMetadata.clear(); } })
                    .get(15, TimeUnit.SECONDS);
        }
    }

    private Fixture fixture() {
        UUID actor = UUID.randomUUID();
        UUID ledger = ledgers.create(new CurrentUserResolver.ResolvedUser(actor, "snapshot", actor.toString()),
                new LedgerRequests.Create("R08 snapshot", "SME", "v1", "CNY", LocalDate.of(2026, 1, 1), false)).id();
        Fixture f = new Fixture(actor, ledger, ledgers.periodId(ledger, "2026-01"),
                account(ledger, "1001"), account(ledger, "3001"));
        vouchers.create(actor, ledger, request(f, "100"));
        drain();
        BalanceReadMetadata.clear();
        return f;
    }

    private UUID account(UUID ledger, String code) {
        return jdbc.queryForObject("select id from ledger_account where ledger_id = ? and code = ?", UUID.class, ledger, code);
    }
    private void drain() { for (int i = 0; i < 200 && projection.applyPendingBatch(100); i++) { } }
    private VoucherRequests.Create request(Fixture f, String amount) {
        UUID item = jdbc.queryForObject("select id from cash_flow_item where ledger_id = ? and code = 'SME_CF_01_SALES_RECEIPTS'", UUID.class, f.ledger);
        return new VoucherRequests.Create(f.period, LocalDate.of(2026, 1, 15), "记", null, "snapshot fixture", List.of(
                new VoucherRequests.Line(f.cash, "DEBIT", "CNY", new BigDecimal(amount), BigDecimal.ONE, "cash", item, null, null, List.of()),
                new VoucherRequests.Line(f.capital, "CREDIT", "CNY", new BigDecimal(amount), BigDecimal.ONE, "capital")));
    }
    private record Fixture(UUID actor, UUID ledger, UUID period, UUID cash, UUID capital) { }
}
