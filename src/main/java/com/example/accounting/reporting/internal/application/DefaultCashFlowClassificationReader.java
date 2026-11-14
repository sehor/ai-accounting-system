package com.example.accounting.reporting.internal.application;

import com.example.accounting.ledger.formula.FormulaParser;
import com.example.accounting.ledger.formula.ReportFormulaDefinition;
import com.example.accounting.ledger.formula.ReportFormulaDefinition.AccountReference;
import com.example.accounting.ledger.formula.ReportFormulaDefinition.CashFlowItemAmountExpression;
import com.example.accounting.ledger.LedgerReportSettingsReader;
import com.example.accounting.ledger.LedgerReportSettingsReader.PublishedFormula;
import com.example.accounting.reporting.CashFlowClassificationReader;
import com.example.accounting.reporting.ReportResponses;
import com.example.accounting.reporting.formula.FormulaAccountResolver;
import com.example.accounting.reporting.internal.port.ReportingRepository;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Default projection of the published CASH_FLOW formula into the voucher-side contract. */
@Component
public class DefaultCashFlowClassificationReader implements CashFlowClassificationReader {

    private final ReportingRepository reports;
    private final LedgerReportSettingsReader ledgerSettings;
    private final FormulaParser parser;
    private final FormulaAccountResolver resolver;

    public DefaultCashFlowClassificationReader(
            ReportingRepository reports,
            LedgerReportSettingsReader ledgerSettings,
            FormulaParser parser,
            FormulaAccountResolver resolver) {
        this.reports = reports;
        this.ledgerSettings = ledgerSettings;
        this.parser = parser;
        this.resolver = resolver;
    }

    @Override
    public Contract contract(UUID ledgerId) {
        ReportResponses.LedgerProfile profile = reports.ledgerProfile(ledgerId);
        if (!"SME".equalsIgnoreCase(profile.accountingStandardCode())
                || !reports.cashFlowCheckEnabled(ledgerId)) {
            return Contract.none();
        }
        ReportFormulaDefinition definition = publishedDefinition(ledgerId);
        if (definition == null) {
            return Contract.none();
        }
        Set<AccountReference> references = new LinkedHashSet<>();
        references.add(new AccountReference(ReportFormulaDefinition.REF_STANDARD_ACCOUNT_KEY, "ASSET.CASH"));
        references.add(new AccountReference(ReportFormulaDefinition.REF_STANDARD_ACCOUNT_KEY, "ASSET.BANK_DEPOSIT"));
        references.add(new AccountReference(ReportFormulaDefinition.REF_STANDARD_ACCOUNT_KEY, "ASSET.OTHER_MONETARY_FUNDS"));
        Set<String> codes = new LinkedHashSet<>();
        for (ReportFormulaDefinition.FormulaGroup group : definition.groups()) {
            for (ReportFormulaDefinition.FormulaLine line : group.lines()) {
                if (line.expression() instanceof CashFlowItemAmountExpression cashFlow) {
                    codes.addAll(cashFlow.itemCodes());
                    references.addAll(cashFlow.cashAccounts());
                } else if (line.expression() instanceof ReportFormulaDefinition.AccountAmountExpression account) {
                    references.addAll(account.accounts());
                }
            }
        }
        Map<UUID, CashFlowItemState> items = new LinkedHashMap<>();
        ledgerSettings.cashFlowItems(ledgerId).forEach(item -> items.put(item.id(),
                new CashFlowItemState(item.code(), item.status())));
        Set<UUID> cashAccounts = new LinkedHashSet<>(reports.cashFlowCashAccountLeafIds(ledgerId));
        cashAccounts.addAll(resolver.expandToLeafIds(ledgerId, List.copyOf(references)));
        return new Contract(true, cashAccounts,
                codes, items);
    }

    private ReportFormulaDefinition publishedDefinition(UUID ledgerId) {
        PublishedFormula snapshot = ledgerSettings.publishedFormula(
                ledgerId, ReportFormulaDefinition.REPORT_CASH_FLOW).orElse(null);
        return snapshot == null ? null : parser.parse(snapshot.formulaJson());
    }
}
