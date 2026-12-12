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
