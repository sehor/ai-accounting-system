package com.example.accounting.ledger.internal.application;

import com.example.accounting.ledger.LedgerReportSettingsReader;
import com.example.accounting.ledger.internal.persistence.AccountManagementRepository;
import com.example.accounting.ledger.internal.port.ReportFormulaRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Maps ledger-owned storage to the public, read-only report configuration contract. */
@Component
public class DefaultLedgerReportSettingsReader implements LedgerReportSettingsReader {

    private final ReportFormulaRepository formulas;
    private final AccountManagementRepository accounts;

    public DefaultLedgerReportSettingsReader(ReportFormulaRepository formulas, AccountManagementRepository accounts) {
        this.formulas = formulas;
        this.accounts = accounts;
    }

    @Override
    public Optional<PublishedFormula> publishedFormula(UUID ledgerId, String code) {
        return formulas.findSnapshot(ledgerId, code)
                .map(snapshot -> new PublishedFormula(snapshot.formulaJson(), snapshot.publishedVersion()));
    }

    @Override
    public List<CashFlowItem> cashFlowItems(UUID ledgerId) {
        return accounts.cashFlowItems(ledgerId).stream()
                .map(item -> new CashFlowItem(item.id(), item.code(), item.status())).toList();
    }
}
