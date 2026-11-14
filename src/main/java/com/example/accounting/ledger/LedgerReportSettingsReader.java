package com.example.accounting.ledger;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Published formula and cash-flow configuration needed by authorized report use cases.
 * The caller owns authorization and the transaction snapshot. Reads have no side effects
 * and do not open a separate transaction or expose persistence identities/draft state.
 */
public interface LedgerReportSettingsReader {

    Optional<PublishedFormula> publishedFormula(UUID ledgerId, String code);

    List<CashFlowItem> cashFlowItems(UUID ledgerId);

    record PublishedFormula(String formulaJson, int publishedVersion) {
    }

    record CashFlowItem(UUID id, String code, String status) {
    }
}
