package com.example.accounting.ledger.internal.port;

import com.example.accounting.ledger.AccountCodeRule;
import com.example.accounting.ledger.AccountExchangeService;
import com.example.accounting.ledger.LedgerRequests;
import com.example.accounting.ledger.LedgerResponses;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Account persistence used by ledger commands, import and template initialization. */
public interface AccountManagementRepository {

    AccountCodeRule codeRule(UUID ledgerId);

    boolean updateCodeRule(UUID ledgerId, AccountCodeRule rule);

    void initializeCodeRule(UUID ledgerId, AccountCodeRule rule);

    List<LedgerResponses.Account> list(UUID ledgerId);

    List<String> listChildCodes(UUID ledgerId, UUID parentAccountId);

    List<LedgerResponses.Account> listCreatedBetween(
            UUID ledgerId, OffsetDateTime startInclusive, OffsetDateTime endExclusive);

    List<LedgerResponses.AccountSearchResult> search(
            UUID ledgerId, String query, LedgerRequests.AccountMatchMode matchMode, int limit);

    Optional<LedgerResponses.Account> find(UUID ledgerId, UUID accountId);

    Optional<LedgerResponses.Account> findByCode(UUID ledgerId, String code);

    void create(UUID id, UUID ledgerId, String code, String name, String category,
                       String normalBalance, String standardAccountKey, UUID parentId, int level, boolean template,
                       boolean cashFlowRequired, UUID defaultCashFlowItemId,
                       boolean quantityEnabled, String unitName);

    boolean createIfAbsent(UUID id, UUID ledgerId, String code, String name, String category,
                                  String normalBalance, String standardAccountKey, UUID parentId, int level);

    boolean update(UUID ledgerId, UUID accountId, long expectedVersion,
                          String code, String name, String category, String normalBalance,
                          String status, UUID parentId, int level, boolean cashFlowRequired,
                          UUID defaultCashFlowItemId, boolean quantityEnabled, String unitName);

    boolean delete(UUID ledgerId, UUID accountId, long expectedVersion);

    boolean clearAppliedBalanceProjectionScopes(UUID ledgerId, UUID accountId);

    boolean hasVoucherLines(UUID ledgerId, UUID accountId);

    boolean hasOpeningBalances(UUID ledgerId, UUID accountId);

    boolean hasNonZeroBalance(UUID ledgerId, UUID accountId);

    Optional<String> findConfigurationReference(UUID ledgerId, UUID accountId);

    boolean hasActiveDescendants(UUID ledgerId, UUID accountId);

    boolean hasInactiveAncestors(UUID ledgerId, UUID accountId);

    boolean validDimensionTypes(UUID ledgerId, List<LedgerRequests.DimensionRequirement> requirements);

    void replaceDimensions(UUID ledgerId, UUID accountId,
                                  List<LedgerRequests.DimensionRequirement> requirements);

    void createCashFlowItem(UUID id, UUID ledgerId, String code, String name, boolean template);

    void insertTemplateCashFlowItemIfAbsent(UUID ledgerId, String code, String name);

    boolean nonTemplateCashFlowItemExists(UUID ledgerId, String code);

    void deactivateTemplateCashFlowItems(UUID ledgerId, Collection<String> codes);

    List<LedgerResponses.CashFlowItem> cashFlowItems(UUID ledgerId);

    boolean activeCashFlowItem(UUID ledgerId, UUID itemId);

    long ledgerVersion(UUID ledgerId);

    void recordRevision(UUID ledgerId, UUID accountId, String action, UUID actorId,
                               String beforeJson, String afterJson);

    Map<UUID, String> codesByIds(UUID ledgerId, Set<UUID> accountIds);

    void lockLedger(UUID ledgerId);

    List<AccountExchangeService.ImportBlocker> checkReconstructionEligibility(UUID ledgerId);

    ReconstructResult reconstructAccounts(
            UUID ledgerId, AccountCodeRule newRule, List<ReconstructAccountSeed> accountsToCreate,
            List<AccountDimensionRequirementSeed> dimensions, UUID currentImportId);

    int appendAccounts(
            UUID ledgerId, AccountCodeRule currentRule, List<ReconstructAccountSeed> accountsToCreate,
            List<AccountDimensionRequirementSeed> dimensions);

    public record ReconstructAccountSeed(
            String code, String name, String parentCode, String category, String normalBalance,
            String status,
            String standardAccountKey, boolean template, boolean cashFlowRequired,
            UUID defaultCashFlowItemId, boolean quantityEnabled, String unitName) {
    }

    public record AccountDimensionRequirementSeed(String accountCode, UUID dimensionTypeId, boolean required) {
    }

    public record ReconstructResult(int deletedCount, int insertedCount) {
    }
}
