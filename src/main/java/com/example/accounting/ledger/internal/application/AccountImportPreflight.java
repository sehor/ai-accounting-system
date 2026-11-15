package com.example.accounting.ledger.internal.application;

import static com.example.accounting.ledger.internal.domain.AccountImportText.bool;
import static com.example.accounting.ledger.internal.domain.AccountImportText.trimName;

import com.example.accounting.ledger.AccountCategory;
import com.example.accounting.ledger.AccountCodeRule;
import com.example.accounting.ledger.AccountingStandardCatalog;
import com.example.accounting.ledger.LedgerResponses;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** Enriches and validates parsed account rows against caller-supplied ledger snapshots. */
@Component
public class AccountImportPreflight {

    public enum Format { STANDARD, KINGDEE }
    public enum Mode { APPEND, OVERWRITE }

    private static final Map<String, String> KINGDEE_SME_KEYS_BY_NAME = Map.ofEntries(
            Map.entry("消耗性生物资产", "ASSET.CONSUMABLE_BIOLOGICAL_ASSET"),
            Map.entry("在建工程", "ASSET.CONSTRUCTION_IN_PROGRESS"),
            Map.entry("工程物资", "ASSET.CONSTRUCTION_MATERIAL"),
            Map.entry("生产性生物资产累计折旧", "ASSET.PRODUCTIVE_BIOLOGICAL_ACCUMULATED_DEPRECIATION"),
            Map.entry("长期待摊费用", "ASSET.LONG_TERM_DEFERRED_EXPENSE"),
            Map.entry("待处理财产损溢", "ASSET.PENDING_PROPERTY_LOSS_SURPLUS"),
            Map.entry("制造费用", "COST.MANUFACTURING_OVERHEAD"),
            Map.entry("工程施工", "COST.CONSTRUCTION"),
            Map.entry("机械作业", "COST.MECHANICAL_OPERATION"),
            Map.entry("劳务成本", "COST.LABOR"),
            Map.entry("其他业务成本", "EXPENSE.OTHER_BUSINESS_COST"),
            Map.entry("以前年度损益调整", "EXPENSE.PRIOR_YEAR_ADJUSTMENT"));

    private final AccountingStandardCatalog standards;

    public AccountImportPreflight(AccountingStandardCatalog standards) {
        this.standards = standards;
    }

    public void validate(Format format, LedgerResponses.Ledger ledger, AccountCodeRule targetRule,
                         List<Row> parsed, Mode effectiveMode,
                         Map<String, LedgerResponses.Account> existingAccounts) {
        // Kingdee 4-column category/direction inheritance
        Map<String, Row> byCode = parsed.stream()
                .collect(Collectors.toMap(Row::code, row -> row, (a, b) -> a));
        parsed.stream().sorted(Comparator.comparingInt(row -> row.code().length())).forEach(row -> {
            String inferredParent = targetRule.parentCode(row.code()).orElse("");
            Row parent = byCode.get(inferredParent);
            if (parent != null) {
                if (row.cleaned().get("category").isBlank() || !AccountCategory.isValid(row.cleaned().get("category"))) {
                    row.cleaned().put("category", parent.cleaned().get("category"));
                    row.issues().remove("ERROR:INVALID_CATEGORY");
                }
                if (row.cleaned().get("normalBalance").isBlank() || !Set.of("DEBIT", "CREDIT").contains(row.cleaned().get("normalBalance"))) {
                    row.cleaned().put("normalBalance", parent.cleaned().get("normalBalance"));
                    row.issues().remove("ERROR:INVALID_NORMAL_BALANCE");
                }
            }
        });

        // Duplicate code detection inside file
        Set<String> duplicateCodes = parsed.stream().collect(Collectors.groupingBy(
                        Row::code, Collectors.counting())).entrySet().stream()
                .filter(entry -> !entry.getKey().isBlank() && entry.getValue() > 1)
                .map(Map.Entry::getKey).collect(Collectors.toSet());

        Set<String> availableParentCodes = effectiveMode == Mode.APPEND
                ? new HashSet<>(existingAccounts.keySet())
                : new HashSet<>();
        parsed.forEach(row -> availableParentCodes.add(row.code()));

        // Validate each row against targetRule and mode
        for (Row account : parsed) {
            String code = account.code();
            String name = account.cleaned().get("name");
            int level = targetRule.levelOf(code);

            if (duplicateCodes.contains(code)) {
                account.issues().add("ERROR:DUPLICATE_CODE");
            }
            if (name == null || name.isBlank()) {
                account.issues().add("ERROR:NAME_REQUIRED");
            } else if (name.contains("-")) {
                account.issues().add("ERROR:INVALID_NAME");
            }
            if (!AccountCategory.isValid(account.cleaned().get("category"))) {
                account.issues().add("ERROR:INVALID_CATEGORY");
            }
            if (!Set.of("DEBIT", "CREDIT").contains(account.cleaned().get("normalBalance"))) {
                account.issues().add("ERROR:INVALID_NORMAL_BALANCE");
            }
            String rowStatus = account.cleaned().get("status");
            if (rowStatus != null && !rowStatus.isBlank() && !Set.of("ACTIVE", "INACTIVE").contains(rowStatus)) {
                account.issues().add("ERROR:INVALID_STATUS");
            }
            if (bool(account.cleaned().get("quantityEnabled"))
                    && (account.cleaned().get("unitName") == null || account.cleaned().get("unitName").isBlank())) {
                account.issues().add("ERROR:UNIT_REQUIRED");
            }

            if (level == 0) {
                account.issues().add("ERROR:INVALID_CODE");
            } else if (level > 1) {
                String inferredParent = targetRule.parentCode(code).orElse("");
                String explicitParent = account.cleaned().get("parentCode");
                if (explicitParent != null && !explicitParent.isBlank() && !explicitParent.equals(inferredParent)) {
                    account.issues().add("ERROR:PARENT_CODE_MISMATCH");
                }
                if (!availableParentCodes.contains(inferredParent)) {
                    account.issues().add("ERROR:PARENT_NOT_FOUND");
                } else if (effectiveMode == Mode.APPEND) {
                    LedgerResponses.Account existingParent = existingAccounts.get(inferredParent);
                    if (existingParent != null && existingParent.hasBusinessUsage()) {
                        account.issues().add("ERROR:USED_ACCOUNT_CANNOT_BECOME_PARENT");
                    }
                }

                // Check hierarchy attribute inheritance with parent
                Row fileParent = byCode.get(inferredParent);
                String parentCategory = fileParent != null ? fileParent.cleaned().get("category")
                        : existingAccounts.containsKey(inferredParent) ? existingAccounts.get(inferredParent).category() : null;

                if (parentCategory != null && !account.cleaned().get("category").isBlank()
                        && !parentCategory.equals(account.cleaned().get("category"))) {
                    account.issues().add("ERROR:CATEGORY_PARENT_MISMATCH");
                }
            }

            if (effectiveMode == Mode.APPEND && existingAccounts.containsKey(code)) {
                account.issues().add("ERROR:CODE_EXISTS");
            }
        }

        // Same-parent name uniqueness check
        validateNameUniqueness(parsed, targetRule, effectiveMode, existingAccounts);

        // Standard account keys mapping
        if (effectiveMode == Mode.OVERWRITE) {
            applyStandardMappings(format, ledger, targetRule, parsed, Map.of());
        } else {
            applyStandardMappings(format, ledger, targetRule, parsed, existingAccounts);
        }
    }

    private void validateNameUniqueness(
            List<Row> parsed, AccountCodeRule rule, Mode mode,
            Map<String, LedgerResponses.Account> existingAccounts) {
        // Group existing accounts by parent code
        Map<String, Set<String>> existingNamesByParent = new HashMap<>();
        if (mode == Mode.APPEND) {
            for (LedgerResponses.Account account : existingAccounts.values()) {
                String parentCode = account.parentId() == null ? ""
                        : existingAccounts.values().stream()
                        .filter(candidate -> candidate.id().equals(account.parentId()))
                        .map(LedgerResponses.Account::code).findFirst().orElse("");
                existingNamesByParent.computeIfAbsent(parentCode, k -> new HashSet<>())
                        .add(trimName(account.name()));
            }
        }

        // Group file accounts by parent code
        Map<String, Set<String>> fileNamesByParent = new HashMap<>();
        for (Row account : parsed) {
            String code = account.code();
            String name = trimName(account.cleaned().get("name"));
            if (name.isBlank()) continue;

            String parentCode = rule.levelOf(code) > 1 ? rule.parentCode(code).orElse("") : "";
            Set<String> existingNames = existingNamesByParent.getOrDefault(parentCode, Set.of());
            Set<String> fileNames = fileNamesByParent.computeIfAbsent(parentCode, k -> new HashSet<>());

            if (existingNames.contains(name) || !fileNames.add(name)) {
                account.issues().add("ERROR:SAME_NAME_EXISTS");
            }
        }
    }

    private void applyStandardMappings(
            Format format, LedgerResponses.Ledger ledger, AccountCodeRule rule,
            List<Row> parsed, Map<String, LedgerResponses.Account> existingAccounts) {
        Map<String, String> resolvedKeys = new HashMap<>();
        for (LedgerResponses.Account existing : existingAccounts.values()) {
            if (existing.standardAccountKey() != null && !existing.standardAccountKey().isBlank()) {
                resolvedKeys.put(existing.code(), existing.standardAccountKey());
            }
        }

        List<Row> sorted = new ArrayList<>(parsed);
        sorted.sort(Comparator.comparingInt(a -> rule.levelOf(a.code())));

        for (Row account : sorted) {
            String code = account.code();
            int level = rule.levelOf(code);
            LedgerResponses.Account existing = existingAccounts.get(code);
            String importedKey = account.cleaned().get("standardAccountKey");

            if (existing != null) {
                if (format == Format.STANDARD && !importedKey.isBlank()
                        && !java.util.Objects.equals(importedKey, existing.standardAccountKey())) {
                    account.issues().add("ERROR:STANDARD_ACCOUNT_KEY_CONFLICT");
                } else {
                    String key = existing.standardAccountKey() == null ? "" : existing.standardAccountKey();
                    account.cleaned().put("standardAccountKey", key);
                    if (!key.isBlank()) resolvedKeys.put(code, key);
                }
                continue;
            }

            if (level > 1) {
                String parentCode = rule.parentCode(code).orElse("");
                String parentKey = resolvedKeys.get(parentCode);
                if (parentKey != null && !parentKey.isBlank()) {
                    if (format == Format.STANDARD && !importedKey.isBlank() && !importedKey.equals(parentKey)) {
                        account.issues().add("ERROR:STANDARD_ACCOUNT_KEY_CONFLICT");
                    } else {
                        account.cleaned().put("standardAccountKey", parentKey);
                        resolvedKeys.put(code, parentKey);
                    }
                    continue;
                }
            }

            if (format == Format.STANDARD) {
                if (importedKey.isBlank() || !standards.containsStandardAccountKey(
                        ledger.accountingStandardCode(), ledger.accountingStandardVersion(), importedKey)) {
                    account.issues().add("ERROR:STANDARD_ACCOUNT_KEY_INVALID");
                } else {
                    resolvedKeys.put(code, importedKey);
                }
                continue;
            }

            String namedKey = "SME".equalsIgnoreCase(ledger.accountingStandardCode())
                    && level == 1
                    ? KINGDEE_SME_KEYS_BY_NAME.get(account.cleaned().get("name")) : null;
            if (namedKey != null && standards.containsStandardAccountKey(
                    ledger.accountingStandardCode(), ledger.accountingStandardVersion(), namedKey)) {
                account.cleaned().put("standardAccountKey", namedKey);
                resolvedKeys.put(code, namedKey);
                continue;
            }
            Optional<String> packageKey = level == 1
                    ? standards.packageAccountKey(ledger.accountingStandardCode(), ledger.accountingStandardVersion(), code)
                    : Optional.empty();
            if (packageKey.isPresent()) {
                account.cleaned().put("standardAccountKey", packageKey.get());
                resolvedKeys.put(code, packageKey.get());
                continue;
            }
            List<String> matches = standards.legacyCodeMatches(
                    ledger.accountingStandardCode(), ledger.accountingStandardVersion(), account.code());
            if (matches.size() == 1) {
                account.cleaned().put("standardAccountKey", matches.getFirst());
                resolvedKeys.put(code, matches.getFirst());
            } else if (matches.size() > 1) {
                account.issues().add("ERROR:STANDARD_ACCOUNT_KEY_AMBIGUOUS");
            } else if (level == 1) {
                account.issues().add("ERROR:STANDARD_ACCOUNT_KEY_REQUIRED");
            }
        }
    }

    public record Row(String code, Map<String, String> cleaned, List<String> issues) {
    }
}
