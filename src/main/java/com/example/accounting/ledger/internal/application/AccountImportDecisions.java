package com.example.accounting.ledger.internal.application;

import com.example.accounting.ledger.LedgerResponses;
import com.example.accounting.ledger.LedgerService;
import com.example.accounting.ledger.internal.port.AccountImportRepository;
import com.example.accounting.shared.web.ApiProblemException;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** Applies row decisions; the calling use case owns transaction, access and import-state checks. */
public class AccountImportDecisions {
    private final LedgerService ledgers;
    private final AccountImportRepository imports;

    public AccountImportDecisions(LedgerService ledgers, AccountImportRepository imports) {
        this.ledgers = ledgers;
        this.imports = imports;
    }

    public void decide(UUID actorId, UUID ledgerId, UUID importId, int rowNo, Decision decision) {
        applyDecision(actorId, ledgerId, importId, rowNo, decision);
    }

    public void decideAll(UUID actorId, UUID ledgerId, UUID importId, List<RowDecision> decisions) {
        if (decisions == null || decisions.isEmpty()) {
            throw problem(422, "ACCOUNT_IMPORT_DECISIONS_REQUIRED", "Import decisions are required",
                    "Provide one decision for every account import row");
        }
        Set<Integer> rowNumbers = new HashSet<>();
        for (RowDecision rowDecision : decisions) {
            if (rowDecision == null || !rowNumbers.add(rowDecision.rowNo())) {
                throw problem(422, "ACCOUNT_IMPORT_DECISION_INVALID", "Invalid import decision",
                        "Each import row must have exactly one decision");
            }
        }
        Set<Integer> expectedRowNumbers = imports.previewRows(importId).stream()
                .map(AccountImportRepository.PreviewRow::rowNo)
                .collect(Collectors.toSet());
        if (!expectedRowNumbers.containsAll(rowNumbers)) {
            throw problem(404, "ACCOUNT_IMPORT_ROW_NOT_FOUND", "Import row not found",
                    "Every decision must target a row in this import");
        }
        if (rowNumbers.size() != expectedRowNumbers.size()
                || !rowNumbers.containsAll(expectedRowNumbers)) {
            throw problem(422, "ACCOUNT_IMPORT_DECISIONS_INCOMPLETE", "Import decisions are incomplete",
                    "Submit exactly one decision for every preview row in a single call");
        }
        for (RowDecision rowDecision : decisions) {
            applyDecision(actorId, ledgerId, importId, rowDecision.rowNo(), rowDecision.decision());
        }
    }

    private void applyDecision(
            UUID actorId, UUID ledgerId, UUID importId, int rowNo, Decision decision) {
        if (decision == null) {
            throw problem(422, "ACCOUNT_IMPORT_DECISION_INVALID", "Invalid import decision",
                    "Every import row decision needs an action");
        }
        String action = decision.action() == null ? "CREATE" : decision.action().toUpperCase(Locale.ROOT);
        if ("UPDATE".equals(action)) {
            throw problem(422, "ACCOUNT_IMPORT_DECISION_UNSUPPORTED", "Unsupported import decision",
                    "当前导入模式不支持 UPDATE 决策，如需更新科目请在科目管理页面修改或使用 OVERWRITE 全量重构");
        }
        UUID target = "MAP".equals(action) ? decision.targetAccountId() : null;
        Long targetVersion = null;
        if ("MAP".equals(action) && target != null) {
            LedgerResponses.Account account = ledgers.findAccount(actorId, ledgerId, target);
            targetVersion = account.version();
        }
        if (decision.accountCode() != null) {
            String originalCode = imports.previewRows(importId).stream()
                    .filter(row -> row.rowNo() == rowNo)
                    .map(AccountImportRepository.PreviewRow::accountCode)
                    .findFirst().orElse(null);
            if (!decision.accountCode().equals(originalCode)) {
                throw problem(422, "ACCOUNT_IMPORT_CODE_IMMUTABLE", "Import account code cannot be changed",
                        "预检后不能修改科目编码，请修改文件并重新上传");
            }
        }
        int updated = imports.decide(importId, rowNo, action, target, targetVersion);
        if (updated != 1) {
            throw problem(404, "ACCOUNT_IMPORT_ROW_NOT_FOUND", "Import row not found",
                    "The import row does not exist");
        }
    }

    private ApiProblemException problem(int status, String code, String title, String detail) {
        return new ApiProblemException(status, code, title, detail, false);
    }

    public record Decision(String action, UUID targetAccountId, String accountCode) {
    }

    public record RowDecision(int rowNo, Decision decision) {
    }
}
