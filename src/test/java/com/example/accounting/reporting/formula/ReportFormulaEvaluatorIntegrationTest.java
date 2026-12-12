package com.example.accounting.reporting.formula;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.accounting.identity.CurrentUserResolver;
import com.example.accounting.ledger.LedgerRequests;
import com.example.accounting.ledger.LedgerService;
import com.example.accounting.ledger.formula.FormulaParser;
import com.example.accounting.ledger.formula.ReportFormulaDefinition;
import com.example.accounting.ledger.formula.ReportFormulaDefinition.AmountBasis;
import com.example.accounting.ledger.internal.port.ReportFormulaRepository;
import com.example.accounting.reporting.PeriodRange;
import com.example.accounting.reporting.ReportResponses;
import com.example.accounting.reporting.ReportingService;
import com.example.accounting.reporting.StatutoryReportResponses;
import com.example.accounting.reporting.internal.port.BalanceProjectionRepository;
import com.example.accounting.reporting.internal.port.ReportingRepository;
import com.example.accounting.voucher.VoucherRequests;
import com.example.accounting.voucher.VoucherService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Equivalence of the new evaluator with the pre-cutover calculators on a real
 * ledger: SME fixed lines must match the legacy statutory calculator and CAS
 * detail rows must match the legacy category-based statements.
 */
@SpringBootTest(properties = "accounting.balance.worker-enabled=false")
class ReportFormulaEvaluatorIntegrationTest {

    @Autowired
    private LedgerService ledgers;

    @Autowired
    private VoucherService vouchers;

    @Autowired
    private ReportingService reporting;

    @Autowired
    private ReportingRepository reports;

    @Autowired
    private ReportFormulaRepository formulas;

    @Autowired
    private ReportFormulaEvaluator evaluator;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private BalanceProjectionRepository projection;

    private final FormulaParser parser = new FormulaParser();

    /** Detailed cash flow item attached to test lines so external cash vouchers stay classified. */
    private UUID defaultCashItem;



    private StatutoryReportResponses.Statement evaluateBalanceSheet(
            UUID ledgerId, ReportFormulaDefinition definition,
            ReportFormulaEvaluator.FixedLinesMetadata metadata) {
        String firstPeriod = reports.firstPeriodOfYear(ledgerId, "2026-02");
        List<FormulaAccountAmount> primary = reports.formulaAccountAmounts(
                ledgerId, PeriodRange.single("2026-02"), false);
        List<FormulaAccountAmount> comparative = reports.formulaAccountAmounts(
                ledgerId, PeriodRange.single(firstPeriod), false);
        return evaluator.evaluateFixedLines(ledgerId, definition, primary, comparative, metadata);
    }

    private StatutoryReportResponses.Statement evaluateIncomeStatement(
            UUID ledgerId, ReportFormulaDefinition definition,
            ReportFormulaEvaluator.FixedLinesMetadata metadata) {
        String firstPeriod = reports.firstPeriodOfYear(ledgerId, "2026-02");
        List<FormulaAccountAmount> primary = reports.formulaAccountAmounts(
                ledgerId, new PeriodRange(firstPeriod, "2026-02"), true);
        List<FormulaAccountAmount> comparative = reports.formulaAccountAmounts(
                ledgerId, PeriodRange.single("2026-02"), true);
        return evaluator.evaluateFixedLines(ledgerId, definition, primary, comparative, metadata);
    }

    private void applyProjection(UUID ledgerId, String period) {
        for (int attempt = 0; attempt < 50 && !projection.status(ledgerId, period).fresh(); attempt++) {
            if (!projection.applyPendingBatch(200, 5000)) {
                Thread.onSpinWait();
            }
        }
        assertThat(projection.status(ledgerId, period).fresh()).isTrue();
    }

    private UUID createLedger(UUID userId, String standardCode, String standardVersion, String name) {
        CurrentUserResolver.ResolvedUser user =
                new CurrentUserResolver.ResolvedUser(userId, "test", UUID.randomUUID().toString());
        return ledgers.create(user, new LedgerRequests.Create(name,
                standardCode, standardVersion, "CNY", LocalDate.of(2026, 1, 1), false)).id();
    }

    private UUID periodId(UUID ledgerId, String periodCode) {
        return jdbc.queryForObject("select id from accounting_period where ledger_id = ? and period_code = ?",
                UUID.class, ledgerId, periodCode);
    }

    private UUID accountId(UUID ledgerId, String code) {
        List<UUID> items = jdbc.queryForList(
                "select id from cash_flow_item where ledger_id = ? and code = 'SME_CF_01_SALES_RECEIPTS'",
                UUID.class, ledgerId);
        defaultCashItem = items.isEmpty() ? null : items.getFirst();
        return jdbc.queryForObject("select id from ledger_account where ledger_id = ? and code = ?",
                UUID.class, ledgerId, code);
    }

    private VoucherRequests.Line line(UUID accountId, String side, String amount) {
        return new VoucherRequests.Line(accountId, side, "CNY", new BigDecimal(amount), BigDecimal.ONE,
                "equivalence", defaultCashItem, null, null, null);
    }
}
