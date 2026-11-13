package com.example.accounting.ledger.internal.port;

import com.example.accounting.ledger.LedgerResponses;
import com.example.accounting.ledger.LedgerRole;
import com.example.accounting.ledger.MembershipStatus;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface LedgerRepository {

    void createLedger(UUID ledgerId, String name, String description, String standardCode, String standardVersion,
                      String baseCurrency, LocalDate startDate, boolean approvalEnabled, UUID actorId);

    void createOwner(UUID ledgerId, UUID actorId);

    void createAccount(UUID ledgerId, String code, String name, String category, String normalBalance,
                       String standardAccountKey);

    boolean createAccountIfAbsent(UUID ledgerId, String code, String name, String category, String normalBalance,
                                  String standardAccountKey);

    void createPeriod(UUID ledgerId, String periodCode, LocalDate startDate, LocalDate endDate);

    List<LedgerResponses.Ledger> list(UUID actorId);

    List<LedgerResponses.Ledger> listAllActive();

    List<UUID> listAllLedgerIds();

    Optional<LedgerResponses.Ledger> findLedger(UUID ledgerId);

    void updateLedger(UUID ledgerId, String name, String description, Boolean cashFlowCheckEnabled, UUID actorId);

    List<LedgerResponses.Member> listMembers(UUID ledgerId);

    List<LedgerResponses.Account> listAccounts(UUID ledgerId);

    Optional<LedgerResponses.Account> findAccount(UUID ledgerId, String code);

    List<LedgerResponses.Period> listPeriods(UUID ledgerId);

    boolean periodChainReady(UUID ledgerId);

    void carryForwardDimensions(UUID ledgerId, UUID previousPeriodId, UUID nextPeriodId);

    Optional<LedgerResponses.Period> findPeriod(UUID ledgerId, UUID periodId);

    void updatePeriodStatus(UUID ledgerId, UUID periodId, String status);

    void recordPeriodAction(UUID ledgerId, UUID periodId, String action, String reason, UUID actorId);

    List<LedgerResponses.DimensionType> listDimensionTypes(UUID ledgerId);

    void createDimensionType(UUID id, UUID ledgerId, String code, String name, boolean required);

    boolean updateDimensionType(UUID ledgerId, UUID typeId, String name, String status,
                                boolean required, long expectedVersion);

    Optional<LedgerResponses.DimensionType> findDimensionType(UUID ledgerId, UUID typeId);

    boolean activeDimensionTypeExists(UUID ledgerId, UUID typeId);

    List<LedgerResponses.DimensionValue> listDimensionValues(UUID ledgerId, UUID typeId);

    void createDimensionValue(UUID id, UUID ledgerId, UUID typeId, String code, String name);

    boolean updateDimensionValue(UUID ledgerId, UUID typeId, UUID valueId, String name, String status,
                                 long expectedVersion);

    Optional<LedgerResponses.DimensionValue> findDimensionValue(UUID ledgerId, UUID valueId);

    void recordDimensionRevision(UUID ledgerId, String aggregateType, UUID aggregateId,
                                 String action, UUID actorId, String beforeJson, String afterJson);

    void recordOpeningBalanceRevision(UUID ledgerId, String action, UUID actorId, String reason,
                                      String beforeJson, String afterJson);

    List<LedgerResponses.OpeningBalance> listOpeningBalances(UUID ledgerId);

    boolean hasConfirmedOpeningBalances(UUID ledgerId);

    void deleteUnconfirmedOpeningBalances(UUID ledgerId);

    Optional<UUID> upsertOpeningBalance(LedgerResponses.OpeningBalance balance, UUID dimensionCombinationId);

    void replaceOpeningBalanceDimensions(
            UUID ledgerId, UUID openingBalanceId,
            List<LedgerResponses.OpeningBalanceDimension> dimensions);

    boolean validOpeningReference(UUID ledgerId, UUID accountId, UUID periodId);

    OpeningTotals openingTotals(UUID ledgerId);

    int confirmOpeningBalances(UUID ledgerId);

    Optional<UUID> findAccountId(UUID ledgerId, String code);

    Optional<UUID> findPeriodId(UUID ledgerId, String periodCode);

    boolean userExists(UUID userId);

    void upsertMember(UUID ledgerId, UUID userId, LedgerRole role, UUID actorId);

    Optional<LedgerResponses.Member> findMember(UUID ledgerId, UUID userId);

    boolean updateMember(UUID ledgerId, UUID userId, LedgerRole role, MembershipStatus status, UUID actorId);

    boolean removeMember(UUID ledgerId, UUID userId, UUID actorId);

    boolean isSoleActiveOwner(UUID ledgerId, UUID userId);

    /** Hold the ledger NO KEY UPDATE command lock until transaction end, before child records. */
    void lockLedger(UUID ledgerId);

    record OpeningTotals(BigDecimal debit, BigDecimal credit) {
    }
}
