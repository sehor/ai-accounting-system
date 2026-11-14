package com.example.accounting.ledger.internal.application;

import com.example.accounting.administration.PlatformAdminPolicy;
import com.example.accounting.identity.CurrentUserResolver;
import com.example.accounting.identity.IdentityService;
import com.example.accounting.identity.UserResponse;
import com.example.accounting.ledger.AccountCodeRule;
import com.example.accounting.ledger.AccountFullName;
import com.example.accounting.ledger.AccountingStandard;
import com.example.accounting.ledger.AccountingStandardCatalog;
import com.example.accounting.ledger.LedgerAccessService;
import com.example.accounting.ledger.LedgerRequests;
import com.example.accounting.ledger.LedgerResponses;
import com.example.accounting.ledger.LedgerRole;
import com.example.accounting.ledger.LedgerService;
import com.example.accounting.ledger.MembershipStatus;
import com.example.accounting.shared.audit.AuditSnapshotSerializer;
import com.example.accounting.ledger.formula.ReportFormulaDefinition;
import com.example.accounting.ledger.formula.StandardFormulaConverter;
import com.example.accounting.ledger.internal.port.AccountManagementRepository;
import com.example.accounting.ledger.internal.port.LedgerRepository;
import com.example.accounting.ledger.internal.port.ReportFormulaRepository;
import com.example.accounting.shared.web.ApiProblemException;
import java.io.InputStream;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DefaultLedgerService implements LedgerService {

    private static final Set<LedgerRole> VIEW_ROLES = Set.of(
            LedgerRole.OWNER, LedgerRole.EDITOR, LedgerRole.REVIEWER, LedgerRole.VIEWER, LedgerRole.AGENT);
    private static final Set<LedgerRole> MEMBER_VIEW_ROLES = Set.of(
            LedgerRole.OWNER, LedgerRole.EDITOR, LedgerRole.REVIEWER, LedgerRole.VIEWER);
    private static final Set<LedgerRole> WRITE_ROLES = Set.of(LedgerRole.OWNER, LedgerRole.EDITOR);
    private static final Set<LedgerRole> AGENT_ACCOUNT_ROLES = Set.of(
            LedgerRole.OWNER, LedgerRole.EDITOR, LedgerRole.AGENT);
    private static final Set<LedgerRole> OWNER_ROLE = Set.of(LedgerRole.OWNER);
    private final LedgerRepository ledgers;
    private final AccountManagementRepository accounts;
    private final LedgerAccessService ledgerAccess;
    private final IdentityService identityService;
    private final AccountingStandardCatalog standards;
    private final LocalSuperAgentPolicy localSuperAgent;
    private final PlatformAdminPolicy platformAdmin;
    private final AuditSnapshotSerializer auditSnapshots;
    private final ReportFormulaRepository reportFormulas;
    private final StandardFormulaConverter formulaConverter;
    private final LedgerAccountCommands accountCommands;
    private final LedgerPeriodCommands periodCommands;
    private final LedgerDimensionCommands dimensionCommands;
    private final LedgerOpeningCommands openingCommands;

    @Autowired
    public DefaultLedgerService(LedgerRepository ledgers, AccountManagementRepository accounts,
                                LedgerAccessService ledgerAccess, IdentityService identityService,
                                AccountingStandardCatalog standards,
                                LocalSuperAgentPolicy localSuperAgent,
                                PlatformAdminPolicy platformAdmin,
                                AuditSnapshotSerializer auditSnapshots,
                                ReportFormulaRepository reportFormulas,
                                StandardFormulaConverter formulaConverter, LedgerAccountCommands accountCommands,
                                LedgerPeriodCommands periodCommands, LedgerDimensionCommands dimensionCommands,
                                LedgerOpeningCommands openingCommands) {
        this.ledgers = ledgers;
        this.accounts = accounts;
        this.ledgerAccess = ledgerAccess;
        this.identityService = identityService;
        this.standards = standards;
        this.localSuperAgent = localSuperAgent;
        this.platformAdmin = platformAdmin;
        this.auditSnapshots = auditSnapshots;
        this.reportFormulas = reportFormulas;
        this.formulaConverter = formulaConverter;
        this.accountCommands = accountCommands;
        this.periodCommands = periodCommands;
        this.dimensionCommands = dimensionCommands;
        this.openingCommands = openingCommands;
    }

    @Override
    @Transactional
    public LedgerResponses.Ledger create(CurrentUserResolver.ResolvedUser actor, LedgerRequests.Create request) {
        UUID actorId = actor.id();
        identityService.ensureUser(actor);
        AccountingStandard.Package standard = requireStandard(
                request.accountingStandardCode().trim(), request.accountingStandardVersion().trim());
        AccountCodeRule rule = request.accountCodeRule() == null
                ? standard.accountCodeRule() : request.accountCodeRule();
        UUID ledgerId = UUID.randomUUID();
        String description = normalizeDescription(request.description());
        ledgers.createLedger(ledgerId, request.name().trim(), description, request.accountingStandardCode().trim(),
                request.accountingStandardVersion().trim(), request.baseCurrency(), request.startDate(),
                Boolean.TRUE.equals(request.approvalEnabled()), actorId);
        ledgers.createOwner(ledgerId, actorId);
        accounts.initializeCodeRule(ledgerId, rule);
        initializeLedger(ledgerId, request.startDate(), standard, actorId);
        return requireLedger(ledgerId);
    }

    @Override
    @Transactional(readOnly = true)
    public List<LedgerResponses.Ledger> list(UUID actorId) {
        return platformAdmin.isPlatformAdmin(actorId) ? ledgers.listAllActive() : ledgers.list(actorId);
    }

    @Override
    @Transactional(readOnly = true)
    public LedgerResponses.Ledger findLedger(UUID actorId, UUID ledgerId) {
        requireRole(actorId, ledgerId, VIEW_ROLES);
        return requireLedger(ledgerId);
    }

    @Override
    @Transactional
    public LedgerResponses.Ledger renameLedger(
            UUID actorId, UUID ledgerId, LedgerRequests.Rename request) {
        requireCommandRole(actorId, ledgerId, WRITE_ROLES);
        if (request == null || (request.name() == null && request.description() == null
                && request.cashFlowCheckEnabled() == null)) {
            throw problem(422, "EMPTY_LEDGER_UPDATE", "Ledger update is empty",
                    "Provide at least one ledger setting to update");
        }
        LedgerResponses.Ledger before = requireLedger(ledgerId);
        String name = request.name() == null ? before.name() : request.name().trim();
        if (name.isEmpty() || name.length() > 200) {
            throw problem(422, "INVALID_LEDGER_NAME", "Invalid ledger name",
                    "Ledger name must contain between 1 and 200 characters");
        }
        String description = request.description() == null ? null : normalizeDescription(request.description());
        ledgers.updateLedger(ledgerId, name, description, request.cashFlowCheckEnabled(), actorId);
        return requireLedger(ledgerId);
    }

    @Override
    @Transactional(readOnly = true)
    public LedgerRole role(UUID actorId, UUID ledgerId) {
        return ledgerAccess.requireMembership(actorId, ledgerId);
    }

    @Override
    @Transactional(readOnly = true)
    public List<LedgerResponses.Member> listMembers(UUID actorId, UUID ledgerId) {
        requireRole(actorId, ledgerId, MEMBER_VIEW_ROLES);
        return ledgers.listMembers(ledgerId);
    }

    @Override
    @Transactional(readOnly = true)
    public List<UserResponse> findMemberCandidates(UUID actorId, UUID ledgerId, String email) {
        localSuperAgent.requireUserManagementAllowed(actorId);
        requireRole(actorId, ledgerId, OWNER_ROLE);
        if (email == null || email.isBlank() || email.length() > 320 || !email.contains("@")) {
            throw problem(400, "EMAIL_INVALID", "Invalid email", "A valid email is required");
        }
        return identityService.findByEmail(email).map(List::of).orElseGet(List::of);
    }

    @Override
    @Transactional(readOnly = true)
    public List<LedgerResponses.Account> listAccounts(UUID actorId, UUID ledgerId) {
        requireRole(actorId, ledgerId, VIEW_ROLES);
        return AccountFullName.populate(accounts.list(ledgerId));
    }

    @Override
    @Transactional(readOnly = true)
    public List<LedgerResponses.AccountSearchResult> searchAccounts(
            UUID actorId, UUID ledgerId, String query,
            LedgerRequests.AccountMatchMode matchMode, Integer limit) {
        requireRole(actorId, ledgerId, VIEW_ROLES);
        String normalizedQuery = query == null ? "" : query.trim();
        if (normalizedQuery.isEmpty() || normalizedQuery.length() > 200) {
            throw problem(422, "ACCOUNT_SEARCH_QUERY_INVALID", "Invalid account search query",
                    "The account search query must contain 1 to 200 characters");
        }
        int actualLimit = limit == null ? 20 : limit;
        if (actualLimit < 1 || actualLimit > 100) {
            throw problem(422, "ACCOUNT_SEARCH_LIMIT_INVALID", "Invalid account search limit",
                    "The account search limit must be between 1 and 100");
        }
        LedgerRequests.AccountMatchMode actualMode = matchMode == null
                ? LedgerRequests.AccountMatchMode.FUZZY : matchMode;
        return accounts.search(ledgerId, normalizedQuery, actualMode, actualLimit);
    }

    @Override
    @Transactional(readOnly = true)
    public LedgerResponses.Account findAccount(UUID actorId, UUID ledgerId, UUID accountId) {
        requireRole(actorId, ledgerId, VIEW_ROLES);
        return requireAccount(ledgerId, accountId);
    }

    @Override
    @Transactional
    public LedgerResponses.Account createAccount(
            UUID actorId, UUID ledgerId, LedgerRequests.AccountCreate request) {
        requireCommandRole(actorId, ledgerId, WRITE_ROLES);
        return accountCommands.createAccount(actorId, ledgerId, request);
    }

    @Override
    @Transactional
    public LedgerResponses.Account updateAccount(
            UUID actorId, UUID ledgerId, UUID accountId, LedgerRequests.AccountPatch request) {
        requireCommandRole(actorId, ledgerId, WRITE_ROLES);
        return accountCommands.updateAccount(actorId, ledgerId, accountId, request);
    }

    @Override
    @Transactional
    public LedgerResponses.Account overwriteAccount(
            UUID actorId, UUID ledgerId, UUID accountId, LedgerRequests.AccountPatch request) {
        requireCommandRole(actorId, ledgerId, WRITE_ROLES);
        return accountCommands.overwriteAccount(actorId, ledgerId, accountId, request);
    }

    @Override
    @Transactional
    public void deleteAccount(UUID actorId, UUID ledgerId, UUID accountId, long expectedVersion) {
        requireCommandRole(actorId, ledgerId, WRITE_ROLES);
        accountCommands.deleteAccount(actorId, ledgerId, accountId, expectedVersion);
    }

    @Override
    @Transactional(readOnly = true)
    public AccountCodeRule getAccountCodeRule(UUID actorId, UUID ledgerId) {
        requireRole(actorId, ledgerId, VIEW_ROLES);
        return accounts.codeRule(ledgerId);
    }

    @Override
    @Transactional
    public AccountCodeRule updateAccountCodeRule(
            UUID actorId, UUID ledgerId, LedgerRequests.AccountCodeRuleUpdate request) {
        requireCommandRole(actorId, ledgerId, WRITE_ROLES);
        return accountCommands.updateAccountCodeRule(actorId, ledgerId, request);
    }

    @Override
    @Transactional(readOnly = true)
    public String nextChildAccountCode(UUID actorId, UUID ledgerId, UUID parentAccountId) {
        requireRole(actorId, ledgerId, VIEW_ROLES);
        LedgerResponses.Account parent = requireAccount(ledgerId, parentAccountId);
        if (parent.level() >= 4) {
            throw problem(422, "ACCOUNT_LEVEL_LIMIT_REACHED", "Account level limit reached",
                    "A level-four account cannot have child accounts");
        }
        AccountCodeRule rule = accounts.codeRule(ledgerId);
        List<String> existingSiblingCodes = accounts.listChildCodes(ledgerId, parentAccountId);
        try {
            return rule.nextChildCode(parent.code(), existingSiblingCodes);
        } catch (IllegalStateException exception) {
            throw problem(409, "ACCOUNT_CHILD_CODE_EXHAUSTED", "Child account codes exhausted",
                    exception.getMessage());
        } catch (IllegalArgumentException exception) {
            throw problem(422, "ACCOUNT_INVALID", "Account code invalid", exception.getMessage());
        }
    }

    @Override
    @Transactional(readOnly = true)
    public List<LedgerResponses.CashFlowItem> listCashFlowItems(UUID actorId, UUID ledgerId) {
        requireRole(actorId, ledgerId, VIEW_ROLES);
        return accounts.cashFlowItems(ledgerId);
    }

    @Override
    @Transactional
    public LedgerResponses.Account ensureAgentAccount(
            UUID actorId, UUID ledgerId, LedgerRequests.AccountCreate request) {
        requireCommandRole(actorId, ledgerId, AGENT_ACCOUNT_ROLES);
        return accountCommands.ensureAgentAccount(actorId, ledgerId, request);
    }

    @Override
    @Transactional(readOnly = true)
    public List<LedgerResponses.Period> listPeriods(UUID actorId, UUID ledgerId) {
        requireRole(actorId, ledgerId, VIEW_ROLES);
        return ledgers.listPeriods(ledgerId);
    }

    @Override
    @Transactional
    public List<LedgerResponses.Period> extendPeriods(UUID actorId, UUID ledgerId, LedgerRequests.PeriodExtension request) {
        requireCommandRole(actorId, ledgerId, OWNER_ROLE);
        return periodCommands.extendPeriods(actorId, ledgerId, request);
    }

    @Override
    @Transactional
    public LedgerResponses.Period closePeriod(UUID actorId, UUID ledgerId, UUID periodId,
                                              LedgerRequests.PeriodAction request) {
        requireCommandRole(actorId, ledgerId, OWNER_ROLE);
        return periodCommands.closePeriod(actorId, ledgerId, periodId, request);
    }

    @Override
    @Transactional
    public LedgerResponses.Period reopenPeriod(UUID actorId, UUID ledgerId, UUID periodId,
                                               LedgerRequests.PeriodAction request) {
        requireCommandRole(actorId, ledgerId, OWNER_ROLE);
        return periodCommands.reopenPeriod(actorId, ledgerId, periodId, request);
    }

    @Override
    @Transactional(readOnly = true)
    public List<LedgerResponses.DimensionType> listDimensionTypes(UUID actorId, UUID ledgerId) {
        requireRole(actorId, ledgerId, VIEW_ROLES);
        return ledgers.listDimensionTypes(ledgerId);
    }

    @Override
    @Transactional
    public LedgerResponses.DimensionType createDimensionType(
            UUID actorId, UUID ledgerId, LedgerRequests.DimensionTypeCreate request) {
        requireCommandRole(actorId, ledgerId, WRITE_ROLES);
        return dimensionCommands.createDimensionType(actorId, ledgerId, request);
    }

    @Override
    @Transactional
    public LedgerResponses.DimensionType updateDimensionType(
            UUID actorId, UUID ledgerId, UUID typeId, LedgerRequests.DimensionTypePatch request) {
        requireCommandRole(actorId, ledgerId, WRITE_ROLES);
        return dimensionCommands.updateDimensionType(actorId, ledgerId, typeId, request);
    }

    @Override
    @Transactional(readOnly = true)
    public List<LedgerResponses.DimensionValue> listDimensionValues(
            UUID actorId, UUID ledgerId, UUID typeId) {
        requireDimensionType(actorId, ledgerId, typeId);
        return ledgers.listDimensionValues(ledgerId, typeId);
    }

    @Override
    @Transactional(readOnly = true)
    public LedgerResponses.DimensionValuesBatch listDimensionValues(
            UUID actorId, UUID ledgerId, LedgerRequests.DimensionValuesBatch request) {
        List<LedgerResponses.DimensionValueGroup> groups = request.dimensionTypeIds().stream()
                .distinct()
                .map(typeId -> {
                    requireDimensionType(actorId, ledgerId, typeId);
                    return new LedgerResponses.DimensionValueGroup(
                            typeId, ledgers.listDimensionValues(ledgerId, typeId));
                })
                .toList();
        return new LedgerResponses.DimensionValuesBatch(groups);
    }

    @Override
    @Transactional
    public LedgerResponses.DimensionValue createDimensionValue(
            UUID actorId, UUID ledgerId, UUID typeId, LedgerRequests.DimensionValueCreate request) {
        requireCommandRole(actorId, ledgerId, WRITE_ROLES);
        return dimensionCommands.createDimensionValue(actorId, ledgerId, typeId, request);
    }

    @Override
    @Transactional
    public LedgerResponses.DimensionValue updateDimensionValue(
            UUID actorId, UUID ledgerId, UUID typeId, UUID valueId,
            LedgerRequests.DimensionValuePatch request) {
        requireCommandRole(actorId, ledgerId, WRITE_ROLES);
        return dimensionCommands.updateDimensionValue(actorId, ledgerId, typeId, valueId, request);
    }

    @Override
    @Transactional(readOnly = true)
    public List<LedgerResponses.OpeningBalance> listOpeningBalances(UUID actorId, UUID ledgerId) {
        requireRole(actorId, ledgerId, VIEW_ROLES);
        return ledgers.listOpeningBalances(ledgerId);
    }

    @Override
    @Transactional
    public List<LedgerResponses.OpeningBalance> replaceOpeningBalances(
            UUID actorId, UUID ledgerId, List<LedgerRequests.OpeningBalanceLine> lines) {
        return openingCommands.replaceOpeningBalances(actorId, ledgerId, lines);
    }

    @Override
    @Transactional
    public List<LedgerResponses.OpeningBalance> replaceOpeningBalances(
            UUID actorId, UUID ledgerId, List<LedgerRequests.OpeningBalanceLine> lines, String reason) {
        return openingCommands.replaceOpeningBalances(actorId, ledgerId, lines, reason);
    }

    @Override
    @Transactional
    public int confirmOpeningBalances(UUID actorId, UUID ledgerId) {
        return openingCommands.confirmOpeningBalances(actorId, ledgerId);
    }

    @Override
    @Transactional
    public int confirmOpeningBalances(UUID actorId, UUID ledgerId, String reason) {
        return openingCommands.confirmOpeningBalances(actorId, ledgerId, reason);
    }

    @Override
    @Transactional
    public List<LedgerResponses.OpeningBalance> importOpeningBalances(
            UUID actorId, UUID ledgerId, InputStream input) {
        return openingCommands.importOpeningBalances(actorId, ledgerId, input);
    }

    @Override
    @Transactional
    public List<LedgerResponses.OpeningBalance> importOpeningBalances(
            UUID actorId, UUID ledgerId, InputStream input, String reason) {
        return openingCommands.importOpeningBalances(actorId, ledgerId, input, reason);
    }

    @Override
    @Transactional(readOnly = true)
    public UUID accountId(UUID ledgerId, String code) {
        return ledgers.findAccountId(ledgerId, code).orElseThrow(() ->
                problem(404, "ACCOUNT_NOT_FOUND", "Account not found", "The account does not exist"));
    }

    @Override
    @Transactional(readOnly = true)
    public UUID periodId(UUID ledgerId, String periodCode) {
        return ledgers.findPeriodId(ledgerId, periodCode).orElseThrow(() ->
                problem(404, "PERIOD_NOT_FOUND", "Period not found", "The period does not exist"));
    }

    @Override
    @Transactional
    public LedgerResponses.Member addMember(UUID actorId, UUID ledgerId, LedgerRequests.AddMember request) {
        localSuperAgent.requireUserManagementAllowed(actorId);
        requireRole(actorId, ledgerId, OWNER_ROLE);
        if (!ledgers.userExists(request.userId())) {
            throw problem(404, "USER_NOT_FOUND", "User not found",
                    "The user must call /v1/me before being added");
        }
        ledgers.upsertMember(ledgerId, request.userId(), request.role(), actorId);
        return requireMember(ledgerId, request.userId());
    }

    @Override
    @Transactional
    public LedgerResponses.Member updateMember(
            UUID actorId, UUID ledgerId, UUID userId, LedgerRequests.UpdateMember request) {
        localSuperAgent.requireUserManagementAllowed(actorId);
        requireRole(actorId, ledgerId, OWNER_ROLE);
        ledgers.lockLedger(ledgerId);
        requireRole(actorId, ledgerId, OWNER_ROLE);
        ensureNotRemovingLastOwner(ledgerId, userId, request.role(), request.status());
        if (!ledgers.updateMember(ledgerId, userId, request.role(), request.status(), actorId)) {
            throw membershipNotFound();
        }
        return requireMember(ledgerId, userId);
    }

    @Override
    @Transactional
    public void removeMember(UUID actorId, UUID ledgerId, UUID userId) {
        localSuperAgent.requireUserManagementAllowed(actorId);
        requireRole(actorId, ledgerId, OWNER_ROLE);
        ledgers.lockLedger(ledgerId);
        requireRole(actorId, ledgerId, OWNER_ROLE);
        ensureNotRemovingLastOwner(ledgerId, userId, LedgerRole.OWNER, MembershipStatus.INACTIVE);
        if (!ledgers.removeMember(ledgerId, userId, actorId)) {
            throw membershipNotFound();
        }
    }

    private void requireDimensionType(UUID actorId, UUID ledgerId, UUID typeId) {
        requireRole(actorId, ledgerId, VIEW_ROLES);
        if (ledgers.findDimensionType(ledgerId, typeId).isEmpty()) {
            throw problem(404, "DIMENSION_TYPE_NOT_FOUND", "Dimension type not found",
                    "The dimension type is not available to this ledger");
        }
    }

    private void ensureNotRemovingLastOwner(
            UUID ledgerId, UUID userId, LedgerRole nextRole, MembershipStatus nextStatus) {
        if ((nextRole != LedgerRole.OWNER || nextStatus != MembershipStatus.ACTIVE)
                && ledgers.isSoleActiveOwner(ledgerId, userId)) {
            throw problem(409, "LAST_OWNER_REQUIRED", "The ledger needs an owner",
                    "Add another owner before removing or demoting the current owner");
        }
    }

    private void initializeLedger(
            UUID ledgerId, LocalDate startDate, AccountingStandard.Package standard, UUID actorId) {
        standard.cashFlowItems().forEach(item -> accounts.createCashFlowItem(
                UUID.randomUUID(), ledgerId, item.code(), item.name(), true));
        standard.dimensionTypes().forEach(type -> ledgers.createDimensionType(
                UUID.randomUUID(), ledgerId, type.code(), type.name(), type.required()));
        Map<String, UUID> accountIds = standard.accounts().stream().collect(Collectors.toMap(
                AccountingStandard.Account::code, ignored -> UUID.randomUUID()));
        standard.accounts().stream()
                .sorted(java.util.Comparator.comparingInt(
                        account -> standard.accountCodeRule().levelOf(account.code())))
                .forEach(account -> accounts.create(
                        accountIds.get(account.code()), ledgerId, account.code(), account.name(),
                        account.category(), account.normalBalance(), account.standardAccountKey(),
                        account.parentCode() == null ? null : accountIds.get(account.parentCode()),
                        standard.accountCodeRule().levelOf(account.code()), true,
                        account.cashFlowRequired(), null, account.quantityEnabled(),
                        account.quantityEnabled() ? account.unitName() : null));
        accountIds.values().forEach(accountId -> accounts.recordRevision(
                ledgerId, accountId, "CREATE", actorId, "null", json(requireAccount(ledgerId, accountId))));
        YearMonth periodStart = YearMonth.from(startDate);
        YearMonth periodEnd = YearMonth.of(YearMonth.now().getYear(), 12);
        if (periodEnd.isBefore(periodStart.plusMonths(11))) {
            periodEnd = periodStart.plusMonths(11);
        }
        for (YearMonth month = periodStart; !month.isAfter(periodEnd); month = month.plusMonths(1)) {
            LocalDate current = month.atDay(1);
            ledgers.createPeriod(ledgerId, current.toString().substring(0, 7),
                    current, current.plusMonths(1).minusDays(1));
        }
        for (AccountingStandard.Formula formula : standard.formulas()) {
            ReportFormulaDefinition canonical = formulaConverter.convert(standard, formula);
            reportFormulas.createSnapshotWithPublishedVersion(
                    ledgerId, formula.code(), formula.name(), canonical.kind(),
                    formulaConverter.canonicalJson(standard, formula), actorId);
        }
    }

    private LedgerResponses.Ledger requireLedger(UUID ledgerId) {
        return ledgers.findLedger(ledgerId).orElseThrow(() ->
                problem(404, "LEDGER_NOT_FOUND", "Ledger not found",
                        "The ledger is not available to this user"));
    }

    private AccountingStandard.Package requireStandard(String code, String version) {
        return standards.find(code, version)
                .or(() -> "SME".equals(code) && "v1".equals(version)
                        ? standards.find("SME", "2011-17") : java.util.Optional.empty())
                .orElseThrow(() -> problem(422, "ACCOUNTING_STANDARD_NOT_FOUND",
                        "Accounting standard not found",
                        "The requested accounting standard version is not installed"));
    }

    private LedgerResponses.Account requireAccount(UUID ledgerId, UUID accountId) {
        return accounts.find(ledgerId, accountId).orElseThrow(() ->
                problem(404, "ACCOUNT_NOT_FOUND", "Account not found",
                        "The account is not available to this ledger"));
    }

    private String normalizeDescription(String description) {
        String normalized = description == null ? "" : description.trim();
        if (normalized.length() > 2000) {
            throw problem(422, "INVALID_LEDGER_DESCRIPTION", "Invalid ledger description",
                    "Ledger description must contain at most 2000 characters");
        }
        return normalized;
    }

    private String json(Object value) {
        return auditSnapshots.serialize(value, "ACCOUNT_AUDIT_FAILED", "Account audit failed",
                "The account change could not be serialized for audit");
    }

    private LedgerResponses.Member requireMember(UUID ledgerId, UUID userId) {
        return ledgers.findMember(ledgerId, userId).orElseThrow(this::membershipNotFound);
    }

    private void requireCommandRole(UUID actorId, UUID ledgerId, Set<LedgerRole> roles) {
        requireRole(actorId, ledgerId, roles);
        ledgers.lockLedger(ledgerId);
        requireRole(actorId, ledgerId, roles);
    }

    private void requireRole(UUID actorId, UUID ledgerId, Set<LedgerRole> roles) {
        if (!roles.contains(ledgerAccess.requireMembership(actorId, ledgerId))) {
            throw problem(403, "INSUFFICIENT_LEDGER_ROLE", "Insufficient ledger role",
                    "The current user cannot perform this operation");
        }
    }

    private ApiProblemException membershipNotFound() {
        return problem(404, "MEMBERSHIP_NOT_FOUND", "Membership not found",
                "The ledger member does not exist");
    }

    private ApiProblemException problem(int status, String code, String title, String detail) {
        return new ApiProblemException(status, code, title, detail, false);
    }

}
