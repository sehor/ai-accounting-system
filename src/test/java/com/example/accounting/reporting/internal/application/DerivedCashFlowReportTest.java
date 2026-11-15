package com.example.accounting.reporting.internal.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.accounting.ledger.formula.ReportFormulaDefinition;
import com.example.accounting.reporting.StatutoryReportResponses;
import com.example.accounting.reporting.formula.FormulaAccountAmount;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class DerivedCashFlowReportTest {
    private final ReportFormulaDefinition definition = new ReportFormulaDefinition(1, "FIXED_LINES", "CASH_FLOW",
            "SME-CASH", null, List.of(), List.of(), List.of());

    @Test
    void reconcilesBothResidualDirectionsWithoutMixingColumns() {
        var ytd = List.of(amount("ASSET.CASH", 100, 0, 0, 135),
                amount("INCOME.MAIN_BUSINESS_REVENUE", 0, 0, 80, 0),
                amount("EXPENSE.MAIN_BUSINESS_COST", 0, 40, 0, 0));
        var monthly = List.of(amount("ASSET.CASH", 10, 0, 0, 20),
                amount("INCOME.MAIN_BUSINESS_REVENUE", 0, 0, 3, 0));

        var result = DerivedCashFlowReport.calculate(definition, "2026-02", "2011-17", ytd, monthly);

        assertThat(line(result, 6).primaryAmount()).isEqualByComparingTo("5");
        assertThat(line(result, 2).comparativeAmount()).isEqualByComparingTo("7");
        assertThat(line(result, 20).primaryAmount()).isEqualByComparingTo("35");
        assertThat(line(result, 20).comparativeAmount()).isEqualByComparingTo("10");
        assertThat(line(result, 21).primaryAmount()).isEqualByComparingTo("100");
        assertThat(line(result, 22).primaryAmount()).isEqualByComparingTo("135");
        assertThat(result.checks().getFirst().passed()).isTrue();
        assertThat(result.checks().getFirst().difference()).isEqualByComparingTo("0");
    }

    @Test
    void emptyDataRetainsAllStatutoryLinesAndZeroReconciliation() {
        var result = DerivedCashFlowReport.calculate(definition, "2026-01", "2011-17", List.of(), List.of());
        assertThat(result.groups()).hasSize(4);
        assertThat(result.groups().stream().flatMap(group -> group.lines().stream())).hasSize(22)
                .allSatisfy(line -> assertThat(line.primaryAmount()).isEqualByComparingTo("0"));
        assertThat(result.checks().getFirst().passed()).isTrue();
    }

    private StatutoryReportResponses.Line line(StatutoryReportResponses.Statement result, int number) {
        return result.groups().stream().flatMap(group -> group.lines().stream())
                .filter(line -> line.lineNo() == number).findFirst().orElseThrow();
    }

    private FormulaAccountAmount amount(String key, int opening, int debit, int credit, int closing) {
        return new FormulaAccountAmount(UUID.randomUUID(), "1001", "test", key, "CURRENT_ASSET",
                BigDecimal.valueOf(opening), BigDecimal.ZERO, BigDecimal.valueOf(debit), BigDecimal.valueOf(credit),
                BigDecimal.valueOf(closing), BigDecimal.ZERO);
    }
}
