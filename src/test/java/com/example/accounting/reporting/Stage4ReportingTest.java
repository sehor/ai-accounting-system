package com.example.accounting.reporting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.accounting.identity.CurrentUserResolver;
import com.example.accounting.ledger.LedgerRequests;
import com.example.accounting.ledger.LedgerResponses;
import com.example.accounting.ledger.LedgerService;
import com.example.accounting.voucher.VoucherRequests;
import com.example.accounting.voucher.VoucherResponses;
import com.example.accounting.voucher.VoucherService;
import com.example.accounting.reporting.internal.port.BalanceProjectionRepository;
import com.example.accounting.shared.web.ApiProblemException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(properties = "accounting.balance.worker-enabled=false")
class Stage4ReportingTest {

    @Autowired
    private LedgerService ledgerService;

    @Autowired
    private VoucherService voucherService;

    @Autowired
    private ReportingService reportingService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private BalanceProjectionRepository projection;

    /** Detailed cash flow item attached to test lines so external cash vouchers stay classified. */
    private UUID defaultCashItem;


    @Test
    void optionallyRollsLeafAmountsIntoParentsWithoutChangingDirectTotals() {
        UUID userId = UUID.randomUUID();
        UUID ledgerId = ledgerService.create(new CurrentUserResolver.ResolvedUser(userId, "test", userId.toString()),
                new LedgerRequests.Create("parent reporting", "SME", "v1", "CNY",
                        LocalDate.of(2026, 1, 1), false)).id();
        UUID periodId = id("select id from accounting_period where ledger_id = ? and period_code = '2026-01'", ledgerId);
        UUID cash = ledgerService.createAccount(userId, ledgerId,
                new LedgerRequests.AccountCreate("100101", "人民币现金", "CURRENT_ASSET", "DEBIT")).id();
        UUID capital = id("select id from ledger_account where ledger_id = ? and code = '3001'", ledgerId);
        VoucherResponses.Voucher voucher = voucherService.create(userId, ledgerId, new VoucherRequests.Create(
                periodId, LocalDate.of(2026, 1, 15), "记", "2", "Parent rollup",
                List.of(line(cash, "DEBIT", "100"), line(capital, "CREDIT", "100"))));
        assertThat(voucher.status()).isEqualTo("POSTED");

        assertThat(reportingService.trialBalance(userId, ledgerId, "2026-01"))
                .extracting(ReportResponses.TrialBalanceLine::code)
                .containsExactlyInAnyOrder("100101", "3001");
        assertThat(reportingService.trialBalance(userId, ledgerId, "2026-01", true))
                .filteredOn(line -> line.code().equals("1001"))
                .singleElement()
                .extracting(ReportResponses.TrialBalanceLine::debit)
                .isEqualTo(new BigDecimal("100.00"));
    }





    @Test
    void mixedVoucherIsConservativelyOperatingEvenWhenItIncludesProfitAccount() {
        UUID userId = UUID.randomUUID();
        UUID ledgerId = ledgerService.create(new CurrentUserResolver.ResolvedUser(userId, "test", userId.toString()),
                new LedgerRequests.Create("mixed profit account voucher", "SME", "v1", "CNY",
                        LocalDate.of(2026, 1, 1), false)).id();
        UUID periodId = id("select id from accounting_period where ledger_id = ? and period_code = '2026-01'", ledgerId);
        UUID cashId = id("select id from ledger_account where ledger_id = ? and code = '1001'", ledgerId);
        UUID revenueId = id("select id from ledger_account where ledger_id = ? and code = '5001'", ledgerId);
        UUID profitId = id("select id from ledger_account where ledger_id = ? and code = '3103'", ledgerId);

        voucherService.create(userId, ledgerId, new VoucherRequests.Create(
                periodId, LocalDate.of(2026, 1, 15), "记", "1", "Revenue",
                List.of(line(cashId, "DEBIT", "100"), line(revenueId, "CREDIT", "100"))));
        VoucherResponses.Voucher mixed = voucherService.create(userId, ledgerId, new VoucherRequests.Create(
                periodId, LocalDate.of(2026, 1, 31), "记", "2", "Mixed voucher",
                List.of(line(revenueId, "DEBIT", "100"), line(profitId, "CREDIT", "50"),
                        line(cashId, "CREDIT", "50"))));

        assertThat(accountingRole(mixed.id())).isEqualTo("OPERATING");
    }

    @Test
    void configuredProfitAccountIsUsedForManualTransferClassification() {
        UUID userId = UUID.randomUUID();
        UUID ledgerId = ledgerService.create(new CurrentUserResolver.ResolvedUser(userId, "test", userId.toString()),
                new LedgerRequests.Create("configured profit transfer", "SME", "v1", "CNY",
                        LocalDate.of(2026, 1, 1), false)).id();
        UUID periodId = id("select id from accounting_period where ledger_id = ? and period_code = '2026-01'", ledgerId);
        UUID cashId = id("select id from ledger_account where ledger_id = ? and code = '1001'", ledgerId);
        UUID revenueId = id("select id from ledger_account where ledger_id = ? and code = '5001'", ledgerId);
        UUID configuredProfit = ledgerService.createAccount(userId, ledgerId,
                new LedgerRequests.AccountCreate("3999", "自定义本年利润",
                        "EQUITY.CURRENT_YEAR_PROFIT", "EQUITY", "CREDIT")).id();
        jdbcTemplate.update("insert into period_closing_setting (ledger_id, profit_account_id) values (?, ?)",
                ledgerId, configuredProfit);

        voucherService.create(userId, ledgerId, new VoucherRequests.Create(
                periodId, LocalDate.of(2026, 1, 15), "记", "1", "Revenue",
                List.of(line(cashId, "DEBIT", "100"), line(revenueId, "CREDIT", "100"))));
        VoucherResponses.Voucher transfer = voucherService.create(userId, ledgerId, new VoucherRequests.Create(
                periodId, LocalDate.of(2026, 1, 31), "记", "2", "Configured closing",
                List.of(line(revenueId, "DEBIT", "100"), line(configuredProfit, "CREDIT", "100"))));

        assertThat(accountingRole(transfer.id())).isEqualTo("PROFIT_LOSS_TRANSFER");
    }


    private void applyProjection(UUID ledgerId) {
        for (int attempt = 0; attempt < 50 && !projection.status(ledgerId, (String) null).fresh(); attempt++) {
            if (!projection.applyPendingBatch(200, 5000)) {
                Thread.onSpinWait();
            }
        }
        assertThat(projection.status(ledgerId, (String) null).fresh()).isTrue();
    }

    private String accountingRole(UUID voucherId) {
        return jdbcTemplate.queryForObject("select accounting_role from voucher where id = ?", String.class, voucherId);
    }

    private VoucherRequests.Line line(UUID accountId, String side, String amount) {
        return new VoucherRequests.Line(accountId, side, "CNY", new BigDecimal(amount), BigDecimal.ONE, "report",
                defaultCashItem, null, null, null);
    }

    private VoucherRequests.Line dimensionLine(UUID accountId, String side, String currency, String amount, String rate,
                                               List<VoucherRequests.Dimension> dimensions) {
        return new VoucherRequests.Line(accountId, side, currency, new BigDecimal(amount), new BigDecimal(rate),
                "dimension query", null, null, null, dimensions);
    }

    private UUID id(String sql, UUID ledgerId) {
        defaultCashItem = jdbcTemplate.queryForObject(
                "select id from cash_flow_item where ledger_id = ? and code = 'SME_CF_01_SALES_RECEIPTS'",
                UUID.class, ledgerId);
        return jdbcTemplate.queryForObject(sql, UUID.class, ledgerId);
    }
}
