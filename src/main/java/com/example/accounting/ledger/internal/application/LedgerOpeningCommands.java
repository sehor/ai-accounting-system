package com.example.accounting.ledger.internal.application;

import com.example.accounting.ledger.LedgerAccessService;
import com.example.accounting.ledger.LedgerRequests;
import com.example.accounting.ledger.LedgerResponses;
import com.example.accounting.ledger.LedgerRole;
import com.example.accounting.shared.balance.BalanceProjectionService;
import com.example.accounting.shared.audit.AuditSnapshotSerializer;
import com.example.accounting.shared.accounting.DimensionCombinationKey;
import com.example.accounting.shared.accounting.DimensionCombinationStore;
import com.example.accounting.ledger.internal.port.AccountManagementRepository;
import com.example.accounting.ledger.internal.port.LedgerRepository;
import com.example.accounting.shared.web.ApiProblemException;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.transaction.annotation.Transactional;
import com.example.accounting.ledger.internal.domain.OpeningBalanceAmounts;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;

/** Opening use cases retain their original authorization positions, including the CSV recheck. */
@Component
public class LedgerOpeningCommands {
    private static final Set<LedgerRole> WRITE_ROLES = Set.of(LedgerRole.OWNER, LedgerRole.EDITOR);
    private final LedgerRepository ledgers;
    private final AccountManagementRepository accounts;
    private final LedgerAccessService ledgerAccess;
    private final BalanceProjectionService balanceProjection;
    private final DimensionCombinationStore dimensionCombinations;
    private final AuditSnapshotSerializer auditSnapshots;

    public LedgerOpeningCommands(LedgerRepository ledgers, AccountManagementRepository accounts,
                                 LedgerAccessService ledgerAccess, BalanceProjectionService balanceProjection,
                                 DimensionCombinationStore dimensionCombinations, AuditSnapshotSerializer auditSnapshots) {
        this.ledgers = ledgers;
        this.accounts = accounts;
        this.ledgerAccess = ledgerAccess;
        this.balanceProjection = balanceProjection;
        this.dimensionCombinations = dimensionCombinations;
        this.auditSnapshots = auditSnapshots;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public List<LedgerResponses.OpeningBalance> replaceOpeningBalances(
            UUID actorId, UUID ledgerId, List<LedgerRequests.OpeningBalanceLine> lines) {
        return replaceOpeningBalances(actorId, ledgerId, lines, null);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public List<LedgerResponses.OpeningBalance> replaceOpeningBalances(
            UUID actorId, UUID ledgerId, List<LedgerRequests.OpeningBalanceLine> lines, String reason) {
        return replaceOpeningBalances(actorId, ledgerId, lines, "REPLACE",
                normalizeOpeningAuditReason(reason, "Opening balances replaced"));
    }

    private List<LedgerResponses.OpeningBalance> replaceOpeningBalances(
            UUID actorId, UUID ledgerId, List<LedgerRequests.OpeningBalanceLine> lines,
            String operation, String reason) {
        requireCommandRole(actorId, ledgerId, WRITE_ROLES);
        List<LedgerResponses.OpeningBalance> before = ledgers.listOpeningBalances(ledgerId);
        if (ledgers.hasConfirmedOpeningBalances(ledgerId)) {
            throw confirmedOpeningBalance();
        }
        ledgers.deleteUnconfirmedOpeningBalances(ledgerId);
        for (LedgerRequests.OpeningBalanceLine line : lines) {
            balanceProjection.requireOpenPeriod(ledgerId, line.periodId());
            validateOpeningBalanceLine(ledgerId, line);
            DimensionCombinationStore.Resolved combination = resolveOpeningDimensions(ledgerId, line);
            OpeningBalanceAmounts amounts = OpeningBalanceAmounts.convert(
                    line.debitOriginal(), line.creditOriginal(), line.exchangeRate());
            BigDecimal debit = amounts.debitOriginal();
            BigDecimal credit = amounts.creditOriginal();
            BigDecimal rate = amounts.exchangeRate();
            List<LedgerResponses.OpeningBalanceDimension> dimensions = combination.members().stream()
                    .map(member -> new LedgerResponses.OpeningBalanceDimension(
                            member.dimensionTypeId(), member.dimensionValueId(),
                            member.dimensionTypeCode(), member.dimensionTypeName(),
                            member.dimensionValueCode(), member.dimensionValueName()))
                    .toList();
            LedgerResponses.OpeningBalance balance = new LedgerResponses.OpeningBalance(
                    UUID.randomUUID(), ledgerId, line.periodId(), line.accountId(), line.currency(),
                    combination.dimensionKey(), debit, credit, rate,
                    amounts.debitBase(),
                    amounts.creditBase(), false, dimensions);
            UUID openingBalanceId = ledgers.upsertOpeningBalance(balance, combination.id())
                    .orElseThrow(this::confirmedOpeningBalance);
            ledgers.replaceOpeningBalanceDimensions(ledgerId, openingBalanceId, dimensions);
        }
        List<LedgerResponses.OpeningBalance> after = ledgers.listOpeningBalances(ledgerId);
        recordOpeningBalanceRevision(ledgerId, actorId, operation, reason, before, after);
        return after;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public int confirmOpeningBalances(UUID actorId, UUID ledgerId) {
        return confirmOpeningBalances(actorId, ledgerId, null);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public int confirmOpeningBalances(UUID actorId, UUID ledgerId, String reason) {
        requireCommandRole(actorId, ledgerId, WRITE_ROLES);
        List<LedgerResponses.OpeningBalance> before = ledgers.listOpeningBalances(ledgerId);
        LedgerRepository.OpeningTotals totals = ledgers.openingTotals(ledgerId);
        if (totals.debit().compareTo(totals.credit()) != 0) {
            throw problem(422, "OPENING_BALANCE_UNBALANCED", "Opening balance is not balanced",
                    "Opening balance debit and credit totals must balance");
        }
        int confirmed = ledgers.confirmOpeningBalances(ledgerId);
        if (confirmed > 0) {
            ledgers.listOpeningBalances(ledgerId).stream().filter(LedgerResponses.OpeningBalance::confirmed)
                    .forEach(balance -> balanceProjection.publishOpeningBalances(
                            new BalanceProjectionService.OpeningBalanceEvent(
                                    ledgerId, balance.periodId(), balance.id(), 1,
                                    List.of(new BalanceProjectionService.Entry(balance.accountId(),
                                            balance.debitBase(),
                                            balance.creditBase(),
                                            BigDecimal.ZERO,
                                            BigDecimal.ZERO)))));
        }
        List<LedgerResponses.OpeningBalance> after = ledgers.listOpeningBalances(ledgerId);
        recordOpeningBalanceRevision(ledgerId, actorId, "CONFIRM",
                normalizeOpeningAuditReason(reason, "Opening balances confirmed"), before, after);
        return confirmed;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public List<LedgerResponses.OpeningBalance> importOpeningBalances(
            UUID actorId, UUID ledgerId, InputStream input) {
        return importOpeningBalances(actorId, ledgerId, input, null);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public List<LedgerResponses.OpeningBalance> importOpeningBalances(
            UUID actorId, UUID ledgerId, InputStream input, String reason) {
        requireCommandRole(actorId, ledgerId, WRITE_ROLES);
        List<LedgerRequests.OpeningBalanceLine> lines = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String header = reader.readLine();
            String legacyHeader =
                    "periodCode,accountCode,currency,dimensionKey,debitOriginal,creditOriginal,exchangeRate";
            String structuredHeader =
                    "periodCode,accountCode,currency,dimensionKey,dimensionValues,debitOriginal,creditOriginal,exchangeRate";
            boolean structured = structuredHeader.equals(header);
            if (!structured && !legacyHeader.equals(header)) {
                throw csvProblem(1, "header", "expected " + legacyHeader + " or " + structuredHeader);
            }
            String row;
            int rowNumber = 1;
            while ((row = reader.readLine()) != null) {
                rowNumber++;
                if (row.isBlank()) {
                    continue;
                }
                // ponytail: v1 accepts simple CSV cells; add a CSV parser when quoted commas are required.
                String[] cells = row.split(",", -1);
                int expectedColumns = structured ? 8 : 7;
                if (cells.length != expectedColumns) {
                    throw csvProblem(rowNumber, "row", "expected " + expectedColumns + " columns");
                }
                UUID period = lookupPeriod(ledgerId, cells[0].trim(), rowNumber);
                UUID account = lookupAccount(ledgerId, cells[1].trim(), rowNumber);
                String currency = cells[2].trim();
                if (!currency.matches("[A-Z]{3}")) {
                    throw csvProblem(rowNumber, "currency", "must be three uppercase letters");
                }
                int amountOffset = structured ? 5 : 4;
                List<LedgerRequests.OpeningBalanceDimension> dimensions = structured
                        ? openingDimensionsFromCsv(ledgerId, cells[4], rowNumber) : List.of();
                lines.add(new LedgerRequests.OpeningBalanceLine(account, period, currency, cells[3].trim(),
                        csvDecimal(cells[amountOffset], rowNumber, "debitOriginal"),
                        csvDecimal(cells[amountOffset + 1], rowNumber, "creditOriginal"),
                        csvDecimal(cells[amountOffset + 2], rowNumber, "exchangeRate"), dimensions));
            }
        } catch (IOException exception) {
            throw problem(422, "OPENING_BALANCE_CSV_INVALID", "Invalid CSV", "The CSV could not be read");
        }
        return replaceOpeningBalances(actorId, ledgerId, lines, "IMPORT",
                normalizeOpeningAuditReason(reason, "Opening balances imported"));
    }

    private void recordOpeningBalanceRevision(
            UUID ledgerId, UUID actorId, String operation, String reason,
            List<LedgerResponses.OpeningBalance> before, List<LedgerResponses.OpeningBalance> after) {
        OpeningBalanceAuditSnapshot beforeSnapshot = new OpeningBalanceAuditSnapshot(
                ledgerId, actorId, operation, reason, allConfirmed(before), before);
        OpeningBalanceAuditSnapshot afterSnapshot = new OpeningBalanceAuditSnapshot(
                ledgerId, actorId, operation, reason, allConfirmed(after), after);
        ledgers.recordOpeningBalanceRevision(ledgerId, operation, actorId, reason,
                auditSnapshots.serialize(beforeSnapshot), auditSnapshots.serialize(afterSnapshot));
    }

    private boolean allConfirmed(List<LedgerResponses.OpeningBalance> balances) {
        return !balances.isEmpty() && balances.stream().allMatch(LedgerResponses.OpeningBalance::confirmed);
    }

    private String normalizeOpeningAuditReason(String reason, String defaultReason) {
        String normalized = reason == null || reason.isBlank() ? defaultReason : reason.trim();
        if (normalized.length() > 1000) {
            throw problem(422, "OPENING_BALANCE_REASON_INVALID", "Opening balance reason is invalid",
                    "Opening balance reason must contain at most 1000 characters");
        }
        return normalized;
    }

    private void validateOpeningBalanceLine(UUID ledgerId, LedgerRequests.OpeningBalanceLine line) {
        if ((line.debitOriginal().signum() != 0 && line.creditOriginal().signum() != 0)
                || line.exchangeRate().signum() <= 0) {
            throw problem(422, "INVALID_OPENING_BALANCE", "Invalid opening balance",
                    "Only one side may be populated and exchange rate must be positive");
        }
        if (!ledgers.validOpeningReference(ledgerId, line.accountId(), line.periodId())) {
            throw problem(422, "INVALID_OPENING_BALANCE_REFERENCE", "Invalid opening balance reference",
                    "The account and period must belong to this ledger and the period must be open");
        }
        UUID firstPeriodId = ledgers.listPeriods(ledgerId).stream()
                .findFirst().map(LedgerResponses.Period::id).orElse(null);
        if (!line.periodId().equals(firstPeriodId)) {
            throw problem(422, "OPENING_BALANCE_PERIOD_INVALID", "Invalid opening balance period",
                    "Opening balances may only be recorded in the ledger's first accounting period");
        }
    }

    private List<LedgerRequests.OpeningBalanceDimension> openingDimensionsFromCsv(
            UUID ledgerId, String raw, int rowNumber) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        Map<String, LedgerResponses.DimensionType> types = ledgers.listDimensionTypes(ledgerId).stream()
                .filter(type -> "ACTIVE".equals(type.status()))
                .collect(Collectors.toMap(LedgerResponses.DimensionType::code, Function.identity()));
        List<LedgerRequests.OpeningBalanceDimension> result = new ArrayList<>();
        Set<UUID> seenTypes = new java.util.HashSet<>();
        for (String token : raw.trim().split("\\|", -1)) {
            String[] pair = token.split("=", -1);
            if (pair.length != 2 || pair[0].isBlank() || pair[1].isBlank()) {
                throw csvProblem(rowNumber, "dimensionValues", "expected TYPE_CODE=VALUE_CODE entries");
            }
            LedgerResponses.DimensionType type = types.get(pair[0].trim());
            if (type == null) {
                throw csvProblem(rowNumber, "dimensionValues", "unknown or inactive type " + pair[0].trim());
            }
            LedgerResponses.DimensionValue value = ledgers.listDimensionValues(ledgerId, type.id()).stream()
                    .filter(candidate -> "ACTIVE".equals(candidate.status()))
                    .filter(candidate -> candidate.code().equals(pair[1].trim()))
                    .findFirst().orElseThrow(() -> csvProblem(
                            rowNumber, "dimensionValues", "unknown or inactive value " + pair[1].trim()));
            if (!seenTypes.add(type.id())) {
                throw csvProblem(rowNumber, "dimensionValues", "each dimension type may appear only once");
            }
            result.add(new LedgerRequests.OpeningBalanceDimension(type.id(), value.id()));
        }
        return List.copyOf(result);
    }

    private DimensionCombinationStore.Resolved resolveOpeningDimensions(
            UUID ledgerId, LedgerRequests.OpeningBalanceLine line) {
        List<LedgerRequests.OpeningBalanceDimension> requested = line.dimensions();
        if (requested.isEmpty() && line.dimensionKey() != null && !line.dimensionKey().isBlank()) {
            throw problem(422, "OPENING_BALANCE_DIMENSIONS_REQUIRED", "Structured dimensions are required",
                    "A legacy dimensionKey cannot create a new opening balance; provide dimensions instead");
        }
        Set<UUID> actualTypes = requested.stream()
                .map(LedgerRequests.OpeningBalanceDimension::dimensionTypeId)
                .collect(Collectors.toSet());
        if (actualTypes.size() != requested.size()) {
            throw invalidOpeningDimensions("Each dimension type may appear only once");
        }
        LedgerResponses.Account account = accounts.find(ledgerId, line.accountId())
                .orElseThrow(() -> invalidOpeningDimensions("The account is not available to this ledger"));
        Set<UUID> allowedTypes = account.dimensionRequirements().stream()
                .map(LedgerResponses.DimensionRequirement::dimensionTypeId)
                .collect(Collectors.toSet());
        boolean disallowed = actualTypes.stream().anyMatch(typeId -> !allowedTypes.contains(typeId));
        boolean missingRequired = account.dimensionRequirements().stream()
                .filter(LedgerResponses.DimensionRequirement::required)
                .map(LedgerResponses.DimensionRequirement::dimensionTypeId)
                .anyMatch(typeId -> !actualTypes.contains(typeId));
        if (disallowed || missingRequired) {
            throw invalidOpeningDimensions(
                    "Dimensions must match the account's allowed and required dimension types");
        }
        List<DimensionCombinationKey.Dimension> dimensions = requested.stream()
                .map(dimension -> new DimensionCombinationKey.Dimension(
                        dimension.dimensionTypeId(), dimension.dimensionValueId()))
                .toList();
        try {
            return dimensionCombinations.resolveActive(ledgerId, dimensions)
                    .orElseThrow(() -> invalidOpeningDimensions(
                            "Every dimension value must be active and belong to its ledger and type"));
        } catch (IllegalArgumentException exception) {
            throw invalidOpeningDimensions(exception.getMessage());
        }
    }

    private ApiProblemException invalidOpeningDimensions(String detail) {
        return problem(422, "INVALID_OPENING_BALANCE_DIMENSIONS", "Invalid opening balance dimensions", detail);
    }

    private UUID lookupAccount(UUID ledgerId, String code, int rowNumber) {
        return ledgers.findAccountId(ledgerId, code).orElseThrow(() ->
                csvProblem(rowNumber, "accountCode", "account does not exist: " + code));
    }

    private UUID lookupPeriod(UUID ledgerId, String code, int rowNumber) {
        return ledgers.findPeriodId(ledgerId, code).orElseThrow(() ->
                csvProblem(rowNumber, "periodCode", "period does not exist: " + code));
    }

    private BigDecimal csvDecimal(String value, int rowNumber, String field) {
        try {
            return new BigDecimal(value.trim());
        } catch (NumberFormatException exception) {
            throw csvProblem(rowNumber, field, "must be a decimal number");
        }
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

    private ApiProblemException confirmedOpeningBalance() {
        return problem(409, "OPENING_BALANCE_CONFIRMED", "Opening balance is confirmed",
                "Confirmed opening balances cannot be changed");
    }

    private ApiProblemException csvProblem(int rowNumber, String field, String detail) {
        return problem(422, "OPENING_BALANCE_CSV_INVALID", "Invalid opening balance CSV",
                "row " + rowNumber + " field " + field + ": " + detail);
    }

    private ApiProblemException problem(int status, String code, String title, String detail) {
        return new ApiProblemException(status, code, title, detail, false);
    }

    private record OpeningBalanceAuditSnapshot(
            UUID ledgerId, UUID actorId, String operation, String reason,
            boolean confirmed, List<LedgerResponses.OpeningBalance> balances) {
    }
}
