package com.example.accounting.ledger.internal.application;

import com.example.accounting.ledger.AccountCodeRule;
import com.example.accounting.ledger.AccountExchangeService.ImportBlocker;
import com.example.accounting.ledger.LedgerBackupService;
import com.example.accounting.ledger.LedgerRequests;
import com.example.accounting.ledger.LedgerResponses;
import com.example.accounting.ledger.LedgerService;
import com.example.accounting.ledger.internal.port.AccountImportRepository;
import com.example.accounting.ledger.internal.port.AccountManagementRepository;
import com.example.accounting.shared.web.ApiProblemException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/** Executes reviewed import rows inside the caller's locked, authorized transaction. */
public class AccountImportCommit {
    private final LedgerService ledgers;
    private final AccountManagementRepository accounts;
    private final AccountImportRepository imports;
    private final LedgerBackupService backups;
    private final ObjectMapper objectMapper;

    public AccountImportCommit(LedgerService ledgers, AccountManagementRepository accounts,
                               AccountImportRepository imports, LedgerBackupService backups, ObjectMapper objectMapper) {
        this.ledgers = ledgers;
        this.accounts = accounts;
        this.imports = imports;
        this.backups = backups;
        this.objectMapper = objectMapper;
    }

    public void commit(UUID actorId, UUID ledgerId, UUID importId, Settings header) {
        List<CommitRow> rows = imports.commitRows(importId).stream()
                .map(row -> new CommitRow(row.rowNo(), imported(row.cleanedJson()), row.targetId(),
                        row.targetVersion(), row.action(), row.confirmed(), strings(row.issuesJson())))
                .toList();

        for (CommitRow row : rows) {
            if ("SKIP".equalsIgnoreCase(row.action()) || "MAP".equalsIgnoreCase(row.action())) {
                continue;
            }
            if ("UPDATE".equalsIgnoreCase(row.action())) {
                throw problem(422, "ACCOUNT_IMPORT_DECISION_UNSUPPORTED", "Unsupported import decision",
                        "当前导入模式不支持 UPDATE 决策");
            }
            if (row.issues().stream().anyMatch(issue -> issue.startsWith("ERROR:"))) {
                throw problem(422, "ACCOUNT_IMPORT_UNRESOLVED", "Account import has unresolved rows",
                        "Every row must be valid before commit");
            }
        }

        AccountCodeRule targetRule = header.targetRuleLevel2Width() != null
                ? new AccountCodeRule(header.targetRuleLevel2Width(), header.targetRuleLevel3Width(), header.targetRuleLevel4Width())
                : accounts.codeRule(ledgerId);

        Map<String, LedgerResponses.Account> existingByCode = existingAccountsByCode(actorId, ledgerId);
        Set<String> willExistCodes = header.mode() == Mode.APPEND
                ? new HashSet<>(existingByCode.keySet())
                : new HashSet<>();
        for (CommitRow row : rows) {
            if (!"SKIP".equalsIgnoreCase(row.action()) && !"MAP".equalsIgnoreCase(row.action())) {
                willExistCodes.add(row.account().values().get("code"));
            }
        }
        for (CommitRow row : rows) {
            if ("SKIP".equalsIgnoreCase(row.action()) || "MAP".equalsIgnoreCase(row.action())) {
                continue;
            }
            String code = row.account().values().get("code");
            int level = targetRule.levelOf(code);
            if (level > 1) {
                String parentCode = targetRule.parentCode(code).orElse("");
                if (!willExistCodes.contains(parentCode)) {
                    throw problem(422, "ACCOUNT_IMPORT_PARENT_SKIPPED", "Parent account skipped or missing",
                            "科目 " + code + " 的上级科目 " + parentCode + " 被跳过或不存在");
                }
            }
        }

        if (header.mode() == Mode.OVERWRITE) {
            List<ImportBlocker> blockers = accounts.checkReconstructionEligibility(ledgerId);
            if (!blockers.isEmpty()) {
                throw problem(409, "ACCOUNT_IMPORT_DISQUALIFIED", "Ledger is not eligible for overwrite",
                        blockers.getFirst().message());
            }
            backups.backupBeforeAccountOverwrite(actorId, ledgerId, importId);
        }

        // Prepare dimension types
        Map<String, UUID> dimensionIds = ledgers.listDimensionTypes(actorId, ledgerId).stream()
                .collect(Collectors.toMap(LedgerResponses.DimensionType::code, LedgerResponses.DimensionType::id));
        for (CommitRow row : rows) {
            if ("SKIP".equalsIgnoreCase(row.action()) || "MAP".equalsIgnoreCase(row.action())) {
                continue;
            }
            for (DimensionTypeSeed seed : row.account().dimensionTypes()) {
                if (!dimensionIds.containsKey(seed.code())) {
                    LedgerResponses.DimensionType created = ledgers.createDimensionType(actorId, ledgerId,
                            new LedgerRequests.DimensionTypeCreate(seed.code(), seed.name(), false));
                    dimensionIds.put(seed.code(), created.id());
                }
            }
        }

        Map<String, UUID> cashFlowIds = accounts.cashFlowItems(ledgerId).stream()
                .collect(Collectors.toMap(LedgerResponses.CashFlowItem::code, LedgerResponses.CashFlowItem::id));

        List<AccountManagementRepository.ReconstructAccountSeed> accountSeeds = new ArrayList<>();
        List<AccountManagementRepository.AccountDimensionRequirementSeed> dimSeeds = new ArrayList<>();

        for (CommitRow row : rows) {
            if ("SKIP".equalsIgnoreCase(row.action()) || "MAP".equalsIgnoreCase(row.action())) {
                continue;
            }
            Map<String, String> v = row.account().values();
            String code = v.get("code");
            String name = v.get("name");
            String parentCode = targetRule.parentCode(code).orElse(null);
            String category = v.get("category");
            String normalBalance = v.get("normalBalance");
            String status = v.get("status");
            if (status == null || status.isBlank()) {
                status = "ACTIVE";
            }
            String standardAccountKey = emptyToNull(v.get("standardAccountKey"));
            boolean cashFlowRequired = Boolean.parseBoolean(v.get("cashFlowRequired"));
            UUID defaultCashFlowItemId = cashFlowIds.get(v.get("defaultCashFlowItemCode"));
            boolean quantityEnabled = Boolean.parseBoolean(v.get("quantityEnabled"));
            String unitName = emptyToNull(v.get("unitName"));

            accountSeeds.add(new AccountManagementRepository.ReconstructAccountSeed(
                    code, name, parentCode, category, normalBalance, status, standardAccountKey,
                    false, cashFlowRequired, defaultCashFlowItemId, quantityEnabled, unitName));

            for (DimensionRequirementSeed req : row.account().dimensionRequirements()) {
                UUID dimTypeId = dimensionIds.get(req.code());
                if (dimTypeId != null) {
                    dimSeeds.add(new AccountManagementRepository.AccountDimensionRequirementSeed(
                            code, dimTypeId, req.required()));
                }
            }
        }

        int insertedCount;
        int deletedCount;

        if (header.mode() == Mode.OVERWRITE) {
            AccountManagementRepository.ReconstructResult result = accounts.reconstructAccounts(
                    ledgerId, targetRule, accountSeeds, dimSeeds, importId);
            insertedCount = result.insertedCount();
            deletedCount = result.deletedCount();
        } else {
            for (CommitRow row : rows) {
                if ("SKIP".equalsIgnoreCase(row.action()) || "MAP".equalsIgnoreCase(row.action())) {
                    continue;
                }
                String code = row.account().values().get("code");
                if (existingByCode.containsKey(code)) {
                    throw problem(409, "ACCOUNT_IMPORT_CODE_CONFLICT", "Account code already exists",
                            "Account code " + code + " already exists in the ledger");
                }
            }
            insertedCount = accounts.appendAccounts(ledgerId, targetRule, accountSeeds, dimSeeds);
            deletedCount = 0;
        }

        imports.markCommitted(importId, ledgerId, insertedCount, deletedCount);
    }

    private Map<String, String> map(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<>() {
            });
        } catch (JsonProcessingException exception) {
            throw workbookProblem("Saved import data is invalid");
        }
    }

    private List<String> strings(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<>() {
            });
        } catch (JsonProcessingException exception) {
            throw workbookProblem("Saved import issues are invalid");
        }
    }

    private Map<String, LedgerResponses.Account> existingAccountsByCode(UUID actorId, UUID ledgerId) {
        return ledgers.listAccounts(actorId, ledgerId).stream()
                .collect(Collectors.toMap(LedgerResponses.Account::code, account -> account));
    }

    private ImportedAccount imported(String json) {
        Map<String, String> values = map(json);
        return new ImportedAccount(values,
                typedList(values.get("dimensionTypes"), new TypeReference<>() {}),
                typedList(values.get("dimensionRequirements"), new TypeReference<>() {}));
    }

    private <T> List<T> typedList(String json, TypeReference<List<T>> type) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, type);
        } catch (JsonProcessingException exception) {
            throw workbookProblem("Saved import controls are invalid");
        }
    }

    private ApiProblemException workbookProblem(String detail) {
        return problem(422, "ACCOUNT_IMPORT_INVALID", "Invalid account workbook", detail);
    }

    private ApiProblemException problem(int status, String code, String title, String detail) {
        return new ApiProblemException(status, code, title, detail, false);
    }

    private record CommitRow(
            int rowNo, ImportedAccount account, UUID targetAccountId, Long expectedVersion,
            String action, boolean confirmed, List<String> issues) {
    }

    private record DimensionTypeSeed(String code, String name) {
    }

    private record DimensionRequirementSeed(String code, boolean required) {
    }

    private record ImportedAccount(
            Map<String, String> values,
            List<DimensionTypeSeed> dimensionTypes,
            List<DimensionRequirementSeed> dimensionRequirements) {

        private static String emptyToNull(String value) {
            return value == null || value.isBlank() ? null : value;
        }
    }

    private static String emptyToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    public enum Mode { APPEND, OVERWRITE }

    public record Settings(Mode mode, Integer targetRuleLevel2Width,
                           Integer targetRuleLevel3Width, Integer targetRuleLevel4Width) {
    }
}
