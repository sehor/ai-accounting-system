package com.example.accounting.ledger.internal.application;

import com.example.accounting.ledger.AccountCategory;
import com.example.accounting.ledger.AccountCodeRule;
import com.example.accounting.ledger.AccountingStandardCatalog;
import com.example.accounting.ledger.LedgerRequests;
import com.example.accounting.ledger.LedgerResponses;
import com.example.accounting.ledger.internal.port.AccountManagementRepository;
import com.example.accounting.ledger.internal.port.LedgerRepository;
import com.example.accounting.shared.audit.AuditSnapshotSerializer;
import com.example.accounting.shared.web.ApiProblemException;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Account mutations after the LedgerService facade has authorized and locked the ledger. */
@Component
public class LedgerAccountCommands {
    private static final Logger LOGGER = LoggerFactory.getLogger(LedgerAccountCommands.class);
    private final AccountManagementRepository accounts;
    private final LedgerRepository ledgers;
    private final AccountingStandardCatalog standards;
    private final AuditSnapshotSerializer auditSnapshots;

    public LedgerAccountCommands(AccountManagementRepository accounts, LedgerRepository ledgers,
                                 AccountingStandardCatalog standards, AuditSnapshotSerializer auditSnapshots) {
        this.accounts = accounts;
        this.ledgers = ledgers;
        this.standards = standards;
        this.auditSnapshots = auditSnapshots;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public LedgerResponses.Account createAccount(
            UUID actorId, UUID ledgerId, LedgerRequests.AccountCreate request) {
        return createAccount(actorId, ledgerId, request, false);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public LedgerResponses.Account updateAccount(
            UUID actorId, UUID ledgerId, UUID accountId, LedgerRequests.AccountPatch request) {
        return updateAccount(actorId, ledgerId, accountId, request, false);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public LedgerResponses.Account overwriteAccount(
            UUID actorId, UUID ledgerId, UUID accountId, LedgerRequests.AccountPatch request) {
        return updateAccount(actorId, ledgerId, accountId, request, true);
    }

    private LedgerResponses.Account updateAccount(
            UUID actorId, UUID ledgerId, UUID accountId, LedgerRequests.AccountPatch request,
            boolean overwrite) {
        LedgerResponses.Account before = requireAccount(ledgerId, accountId);
        String code = text(request.code(), before.code()).trim();
        String name = text(request.name(), before.name()).trim();
        String category = text(request.category(), before.category()).toUpperCase(Locale.ROOT);
        String normalBalance = text(request.normalBalance(), before.normalBalance()).toUpperCase(Locale.ROOT);
        if (!overwrite && request.normalBalance() != null
                && !request.normalBalance().trim().toUpperCase(Locale.ROOT).equals(before.normalBalance())) {
            throw problem(409, "ACCOUNT_NORMAL_BALANCE_IMMUTABLE", "Account normal balance is immutable",
                    "The balance direction of an account cannot change after it is created");
        }
        String status = text(request.status(), before.status()).toUpperCase(Locale.ROOT);
        boolean cashFlowRequired = request.cashFlowRequired() == null
                ? before.cashFlowRequired() : request.cashFlowRequired();
        UUID defaultCashFlowItemId = request.defaultCashFlowItemId() == null
                ? before.defaultCashFlowItemId() : request.defaultCashFlowItemId();
        boolean quantityEnabled = request.quantityEnabled() == null
                ? before.quantityEnabled() : request.quantityEnabled();
        String unitSource = text(request.unitName(), before.unitName());
        String unitName = quantityEnabled && unitSource != null ? unitSource.trim() : null;
        ParentResolution parent = resolveParent(ledgerId, accountId, code,
                request.parentId() == null ? before.parentId() : request.parentId(),
                category);
        category = parent.category();

        validateAccountValues(ledgerId, code, name, category, normalBalance, cashFlowRequired,
                defaultCashFlowItemId, quantityEnabled, unitName, request.dimensionRequirements());
        if (!Set.of("ACTIVE", "INACTIVE").contains(status)) {
            throw accountInvalid("Status must be ACTIVE or INACTIVE");
        }
        boolean structuralChange = !code.equals(before.code())
                || !java.util.Objects.equals(parent.parentId(), before.parentId())
                || !category.equals(before.category());
        boolean coreChange = structuralChange
                || cashFlowRequired != before.cashFlowRequired()
                || !java.util.Objects.equals(defaultCashFlowItemId, before.defaultCashFlowItemId())
                || quantityEnabled != before.quantityEnabled()
                || !java.util.Objects.equals(unitName, before.unitName())
                || request.dimensionRequirements() != null;
        if (!overwrite && before.isTemplate() && structuralChange) {
            throw problem(409, "ACCOUNT_TEMPLATE_LOCKED", "Template account is locked",
                    "Template account code, parent, category, and normal balance cannot be changed");
        }
        if (!overwrite && before.coreLocked() && coreChange) {
            throw problem(409, "ACCOUNT_CORE_LOCKED", "Account core attributes are locked",
                    "Posted vouchers or confirmed opening balances lock core account attributes");
        }
        if (!overwrite && !before.isLeaf() && structuralChange) {
            throw problem(409, "ACCOUNT_HAS_CHILDREN", "Account has children",
                    "A parent account cannot change its structural attributes");
        }
        if ("INACTIVE".equals(status) && !"INACTIVE".equals(before.status())
                && accounts.hasActiveDescendants(ledgerId, accountId)) {
            throw problem(409, "ACCOUNT_DESCENDANTS_ACTIVE", "Account descendants are active",
                    "Disable every descendant before disabling its parent");
        }
        if ("ACTIVE".equals(status) && !"ACTIVE".equals(before.status())
                && accounts.hasInactiveAncestors(ledgerId, accountId)) {
            throw problem(409, "ACCOUNT_ANCESTOR_INACTIVE", "Account ancestor is inactive",
                    "Enable every ancestor before enabling this account");
        }
        try {
            if (!accounts.update(ledgerId, accountId, request.expectedVersion(), code, name, category,
                    normalBalance, status, parent.parentId(), parent.level(), cashFlowRequired,
                    defaultCashFlowItemId, quantityEnabled, unitName)) {
                throw versionConflict();
            }
            if (request.dimensionRequirements() != null) {
                accounts.replaceDimensions(ledgerId, accountId, request.dimensionRequirements());
            }
        } catch (DataIntegrityViolationException exception) {
            throw problem(409, "ACCOUNT_CODE_CONFLICT", "Account code conflict",
                    "The account code already exists or a referenced control item is invalid");
        }
        LedgerResponses.Account after = requireAccount(ledgerId, accountId);
        accounts.recordRevision(ledgerId, accountId, "UPDATE", actorId, json(before), json(after));
        return after;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void deleteAccount(UUID actorId, UUID ledgerId, UUID accountId, long expectedVersion) {
        LedgerResponses.Account before = requireAccount(ledgerId, accountId);
        if (before.version() != expectedVersion) {
            throw versionConflict();
        }
        if (before.isTemplate() || !before.isLeaf()) {
            throw problem(409, "ACCOUNT_DELETE_FORBIDDEN", "Account cannot be deleted",
                    "Only an unused custom leaf account can be deleted; disable other accounts instead");
        }
        if (accounts.hasVoucherLines(ledgerId, accountId)) {
            throw problem(409, "ACCOUNT_HAS_VOUCHER_LINES", "Account cannot be deleted",
                    "The account is referenced by voucher lines");
        }
        if (accounts.hasOpeningBalances(ledgerId, accountId)) {
            throw problem(409, "ACCOUNT_HAS_OPENING_BALANCE", "Account cannot be deleted",
                    "The account is referenced by opening balances");
        }
        accounts.findConfigurationReference(ledgerId, accountId).ifPresent(reference -> {
            throw problem(409, "ACCOUNT_REFERENCED_BY_CONFIGURATION", "Account cannot be deleted",
                    "The account is referenced by " + reference);
        });
        try {
            if (!accounts.clearAppliedBalanceProjectionScopes(ledgerId, accountId)) {
                throw problem(409, "ACCOUNT_BALANCE_PROJECTION_PENDING", "Account cannot be deleted",
                        "The account is referenced by balance projection events that are not fully applied");
            }
            if (!accounts.delete(ledgerId, accountId, expectedVersion)) {
                throw problem(409, "ACCOUNT_DELETE_CONFLICT", "Account cannot be deleted",
                        "The account acquired a reference or changed before deletion");
            }
        } catch (DataIntegrityViolationException exception) {
            throw problem(409, "ACCOUNT_REFERENCED_BY_CONFIGURATION", "Account cannot be deleted",
                    "The account is still referenced by a business configuration");
        }
        LOGGER.info("Account deleted: ledgerId={}, accountId={}, actorId={}", ledgerId, accountId, actorId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public AccountCodeRule updateAccountCodeRule(
            UUID actorId, UUID ledgerId, LedgerRequests.AccountCodeRuleUpdate request) {
        AccountCodeRule rule;
        try {
            rule = request.toRule();
        } catch (IllegalArgumentException exception) {
            throw accountInvalid(exception.getMessage());
        }
        if (!accounts.updateCodeRule(ledgerId, rule)) {
            throw problem(409, "ACCOUNT_CODE_RULE_LOCKED", "Account code rule is locked",
                    "The account code rule cannot change after a subaccount exists");
        }
        return rule;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public LedgerResponses.Account ensureAgentAccount(
            UUID actorId, UUID ledgerId, LedgerRequests.AccountCreate request) {
        String code = request.code().trim();
        String name = request.name().trim();
        String category = request.category().trim().toUpperCase(Locale.ROOT);
        String normalBalance = request.normalBalance().trim().toUpperCase(Locale.ROOT);
        LedgerResponses.Account account = accounts.findByCode(ledgerId, code)
                .orElseGet(() -> createAccount(actorId, ledgerId, request, true));
        if (!account.name().equals(name) || !account.category().equals(category)
                || !account.normalBalance().equals(normalBalance)) {
            throw problem(409, "ACCOUNT_CODE_CONFLICT", "Account code conflict",
                    "The account code already exists with different attributes");
        }
        return account;
    }

    private LedgerResponses.Account createAccount(
            UUID actorId, UUID ledgerId, LedgerRequests.AccountCreate request, boolean idempotent) {
        String code = request.code() == null ? "" : request.code().trim();
        String name = request.name() == null ? "" : request.name().trim();
        String category = request.category() == null
                ? "" : request.category().trim().toUpperCase(Locale.ROOT);
        String normalBalance = request.normalBalance() == null
                ? "" : request.normalBalance().trim().toUpperCase(Locale.ROOT);
        boolean cashFlowRequired = Boolean.TRUE.equals(request.cashFlowRequired());
        boolean quantityEnabled = Boolean.TRUE.equals(request.quantityEnabled());
        String unitName = request.unitName() == null ? null : request.unitName().trim();
        ParentResolution parent = resolveParent(
                ledgerId, null, code, request.parentId(), category);
        category = parent.category();
        String standardAccountKey = resolveStandardAccountKey(
                ledgerId, parent.parentId(), request.standardAccountKey());
        validateAccountValues(ledgerId, code, name, category, normalBalance, cashFlowRequired,
                request.defaultCashFlowItemId(), quantityEnabled, unitName,
                request.dimensionRequirements());
        if (parent.parentId() != null) {
            LedgerResponses.Account parentAccount = requireAccount(ledgerId, parent.parentId());
            if (parentAccount.hasBusinessUsage()) {
                throw problem(409, "ACCOUNT_PARENT_HAS_BUSINESS_USAGE", "Parent account has business usage",
                        "An account used by a voucher or opening balance cannot become a parent");
            }
            if (!"ACTIVE".equals(parentAccount.status())) {
                throw problem(409, "ACCOUNT_ANCESTOR_INACTIVE", "Account ancestor is inactive",
                        "Enable the parent before creating an active child");
            }
        }
        UUID accountId = UUID.randomUUID();
        try {
            if (idempotent) {
                boolean inserted = accounts.createIfAbsent(
                        accountId, ledgerId, code, name, category, normalBalance,
                        standardAccountKey, parent.parentId(), parent.level());
                if (!inserted) {
                    return accounts.findByCode(ledgerId, code).orElseThrow();
                }
            } else {
                if (accounts.findByCode(ledgerId, code).isPresent()) {
                    throw problem(409, "ACCOUNT_CODE_CONFLICT", "Account code conflict",
                            "The account code already exists");
                }
                accounts.create(accountId, ledgerId, code, name, category, normalBalance,
                        standardAccountKey, parent.parentId(), parent.level(), false, cashFlowRequired,
                        request.defaultCashFlowItemId(), quantityEnabled,
                        quantityEnabled ? unitName : null);
            }
            accounts.replaceDimensions(ledgerId, accountId, request.dimensionRequirements());
        } catch (DataIntegrityViolationException exception) {
            throw problem(409, "ACCOUNT_CODE_CONFLICT", "Account code conflict",
                    "The account code already exists or a referenced control item is invalid");
        }
        LedgerResponses.Account created = requireAccount(ledgerId, accountId);
        accounts.recordRevision(ledgerId, accountId, "CREATE", actorId, "null", json(created));
        return created;
    }

    private ParentResolution resolveParent(
            UUID ledgerId, UUID accountId, String code, UUID requestedParentId,
            String category) {
        AccountCodeRule rule = accounts.codeRule(ledgerId);
        int level = rule.levelOf(code);
        if (level == 0) {
            throw accountInvalid("The code does not match this ledger's account code rule");
        }
        if (level == 1) {
            if (requestedParentId != null) {
                throw accountInvalid("A level-one account cannot have a parent");
            }
            return new ParentResolution(null, 1, category);
        }
        String parentCode = rule.parentCode(code).orElseThrow();
        LedgerResponses.Account parent = accounts.findByCode(ledgerId, parentCode).orElseThrow(() ->
                problem(422, "ACCOUNT_PARENT_NOT_FOUND", "Account parent not found",
                        "Create the parent account before creating its child"));
        if ((requestedParentId != null && !requestedParentId.equals(parent.id()))
                || (accountId != null && accountId.equals(parent.id()))
                || parent.level() + 1 != level) {
            throw accountInvalid("The parent does not match the account code");
        }
        if (!category.equals(parent.category())) {
            throw accountInvalid("A child must inherit its category from its parent");
        }
        return new ParentResolution(parent.id(), level, parent.category());
    }

    private String resolveStandardAccountKey(UUID ledgerId, UUID parentId, String requestedKey) {
        String normalized = requestedKey == null ? null : requestedKey.trim();
        if (parentId != null) {
            String inherited = requireAccount(ledgerId, parentId).standardAccountKey();
            if (inherited == null) {
                throw problem(422, "ACCOUNT_STANDARD_MAPPING_REQUIRED", "Account mapping required",
                        "A custom child requires a mapped parent account");
            }
            if (normalized != null && !normalized.equals(inherited)) {
                throw accountInvalid("A child must inherit its parent's standard account key");
            }
            return inherited;
        }
        LedgerResponses.Ledger ledger = requireLedger(ledgerId);
        if (normalized == null || normalized.isBlank()
                || !standards.containsStandardAccountKey(
                        ledger.accountingStandardCode(), ledger.accountingStandardVersion(), normalized)) {
            throw problem(422, "ACCOUNT_STANDARD_MAPPING_REQUIRED", "Account mapping required",
                    "A custom top-level account requires an allowed standard account key");
        }
        return normalized;
    }

    private void validateAccountValues(
            UUID ledgerId, String code, String name, String category, String normalBalance,
            boolean cashFlowRequired, UUID defaultCashFlowItemId, boolean quantityEnabled,
            String unitName, List<LedgerRequests.DimensionRequirement> dimensions) {
        if (name.contains("-")) {
            throw accountInvalid("科目名称不能包含半角连接符“-”，该字符用于分隔科目层级");
        }
        if (code.length() > 32 || name.isBlank() || name.length() > 200
                || !AccountCategory.isValid(category)
                || !Set.of("DEBIT", "CREDIT").contains(normalBalance)) {
            throw accountInvalid("Code, name, category, and normal balance are invalid");
        }
        if (quantityEnabled && (unitName == null || unitName.isBlank() || unitName.length() > 64)) {
            throw accountInvalid("A quantity account requires a unit name");
        }
        if (!accounts.activeCashFlowItem(ledgerId, defaultCashFlowItemId)) {
            throw accountInvalid("The default cash-flow item is not active in this ledger");
        }
        if (!accounts.validDimensionTypes(ledgerId, dimensions)) {
            throw accountInvalid("Dimension requirements must be unique active types in this ledger");
        }
    }

    private LedgerResponses.Ledger requireLedger(UUID ledgerId) {
        return ledgers.findLedger(ledgerId).orElseThrow(() ->
                problem(404, "LEDGER_NOT_FOUND", "Ledger not found",
                        "The ledger is not available to this user"));
    }

    private LedgerResponses.Account requireAccount(UUID ledgerId, UUID accountId) {
        return accounts.find(ledgerId, accountId).orElseThrow(() ->
                problem(404, "ACCOUNT_NOT_FOUND", "Account not found",
                        "The account is not available to this ledger"));
    }

    private String text(String provided, String fallback) {
        return provided == null ? fallback : provided;
    }

    private ApiProblemException accountInvalid(String detail) {
        return problem(422, "ACCOUNT_INVALID", "Invalid account", detail);
    }

    private ApiProblemException versionConflict() {
        return problem(409, "ACCOUNT_VERSION_CONFLICT", "Account version conflict",
                "Reload the account and retry with its current version");
    }

    private ApiProblemException problem(int status, String code, String title, String detail) {
        return new ApiProblemException(status, code, title, detail, false);
    }

    private String json(Object value) {
        return auditSnapshots.serialize(value, "ACCOUNT_AUDIT_FAILED", "Account audit failed",
                "The account change could not be serialized for audit");
    }

    private record ParentResolution(UUID parentId, int level, String category) {}
}
