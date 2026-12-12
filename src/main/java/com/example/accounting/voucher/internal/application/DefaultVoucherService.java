package com.example.accounting.voucher.internal.application;

import com.example.accounting.shared.json.ApplicationJsonConfiguration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.example.accounting.ledger.LedgerAccessService;
import com.example.accounting.ledger.LedgerRole;
import com.example.accounting.reporting.CashFlowClassificationReader;
import com.example.accounting.shared.balance.BalanceProjectionService;
import com.example.accounting.shared.accounting.DimensionCombinationKey;
import com.example.accounting.shared.accounting.DimensionCombinationStore;
import com.example.accounting.shared.web.ApiProblemException;
import com.example.accounting.voucher.VoucherRequests;
import com.example.accounting.voucher.VoucherResponses;
import com.example.accounting.voucher.VoucherService;
import com.example.accounting.voucher.GeneratedVoucherCommandService;
import com.example.accounting.voucher.internal.port.VoucherRepository;
import com.example.accounting.voucher.internal.port.VoucherRepository.Idempotency;
import com.example.accounting.voucher.internal.port.VoucherRepository.LedgerContext;
import com.example.accounting.voucher.internal.port.VoucherRepository.VoucherState;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.HexFormat;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DefaultVoucherService implements VoucherService, GeneratedVoucherCommandService {

    private static final Logger LOGGER = LoggerFactory.getLogger(DefaultVoucherService.class);

    // 同时审批记账开关：改为 false 即恢复原有的人工提交、审批和记账流程。
    private static final boolean AUTO_APPROVE_AND_POST_ON_SAVE = true;
    private static final int BATCH_AUDIT_FLUSH_SIZE = 1000;
    private static final Set<String> PROFIT_LOSS_CATEGORIES = Set.of(
            "OPERATING_REVENUE", "OTHER_INCOME", "OPERATING_COST_AND_TAX",
            "OTHER_EXPENSE", "PERIOD_EXPENSE", "INCOME_TAX", "PRIOR_YEAR_ADJUSTMENT");

    private final VoucherRepository vouchers;
    private final LedgerAccessService ledgerAccess;
    private final BalanceProjectionService balanceProjection;
    private final DimensionCombinationStore dimensionCombinations;
    private final CashFlowClassificationReader cashFlowPolicy;
    private final ObjectMapper objectMapper;

    @Autowired
    public DefaultVoucherService(VoucherRepository vouchers, LedgerAccessService ledgerAccess,
                                 BalanceProjectionService balanceProjection,
                                 DimensionCombinationStore dimensionCombinations,
                                 CashFlowClassificationReader cashFlowPolicy,
            @Qualifier(ApplicationJsonConfiguration.MAPPER_BEAN) ObjectMapper applicationJson) {
        this.vouchers = vouchers;
        this.ledgerAccess = ledgerAccess;
        this.balanceProjection = balanceProjection;
        this.dimensionCombinations = dimensionCombinations;
        this.cashFlowPolicy = cashFlowPolicy;
        this.objectMapper = applicationJson;
    }

    public DefaultVoucherService(VoucherRepository vouchers, LedgerAccessService ledgerAccess,
                                 BalanceProjectionService balanceProjection,
                                 DimensionCombinationStore dimensionCombinations,
                                 CashFlowClassificationReader cashFlowPolicy) {
        this(vouchers, ledgerAccess, balanceProjection, dimensionCombinations, cashFlowPolicy, ApplicationJsonConfiguration.newMapper());
    }

    @Transactional
    @Override
    public VoucherResponses.Voucher create(UUID actorId, UUID ledgerId, VoucherRequests.Create request) {
        return create(actorId, ledgerId, request, null);
    }

    @Transactional
    @Override
    public VoucherResponses.Voucher create(UUID actorId, UUID ledgerId, VoucherRequests.Create request,
                                           String idempotencyKey) {
        return create(actorId, ledgerId, request, idempotencyKey, Set.of(LedgerRole.OWNER, LedgerRole.EDITOR));
    }

    @Transactional
    @Override
    public VoucherResponses.Voucher createGenerated(UUID actorId, UUID ledgerId, VoucherRequests.Create request,
                                                    String idempotencyKey, String sourceType, UUID sourceId) {
        requireCommandRole(actorId, ledgerId, Set.of(LedgerRole.OWNER, LedgerRole.EDITOR));
        if (sourceType == null || sourceType.isBlank() || sourceId == null) {
            throw problem(422, "VOUCHER_SOURCE_REQUIRED", "Voucher source is required",
                    "Generated vouchers must identify their owning business process");
        }
        return create(actorId, ledgerId, request, idempotencyKey,
                Set.of(LedgerRole.OWNER, LedgerRole.EDITOR), sourceType.trim(), sourceId);
    }

    @Transactional
    @Override
    public VoucherResponses.Voucher createAgentDraft(UUID actorId, UUID ledgerId, VoucherRequests.Create request,
                                                     String idempotencyKey) {
        return create(actorId, ledgerId, request, idempotencyKey,
                Set.of(LedgerRole.OWNER, LedgerRole.EDITOR, LedgerRole.AGENT));
    }

    @Transactional
    @Override
    public List<VoucherResponses.Voucher> createBatch(UUID actorId, UUID ledgerId, List<BatchCreateItem> items) {
        return createBatch(actorId, ledgerId, () -> items);
    }

    @Transactional
    @Override
    public List<VoucherResponses.Voucher> createBatch(UUID actorId, UUID ledgerId,
                                                      java.util.function.Supplier<List<BatchCreateItem>> itemsSupplier) {
        Set<LedgerRole> roles = Set.of(LedgerRole.OWNER, LedgerRole.EDITOR);
        requireCommandRole(actorId, ledgerId, roles);
        List<BatchCreateItem> items = itemsSupplier == null ? List.of() : itemsSupplier.get();
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        BatchLookupCache cache = null;
        boolean projectionGuardChecked = false;
        List<VoucherResponses.Voucher> created = new ArrayList<>(items.size());
        Map<UUID, List<BalanceProjectionService.ScopeKey>> scopesByPeriod = new LinkedHashMap<>();
        List<VoucherRepository.RevisionInsert> pendingRevisions = new ArrayList<>();
        List<VoucherRepository.ApprovalInsert> pendingApprovals = new ArrayList<>();
        for (BatchCreateItem item : items) {
            VoucherRequests.Create request = item.request();
            String key = item.idempotencyKey() == null || item.idempotencyKey().isBlank()
                    ? null : item.idempotencyKey().trim();
            UUID voucherId = UUID.randomUUID();
            if (key != null) {
                if (key.length() > 128) {
                    throw problem(400, "IDEMPOTENCY_KEY_INVALID", "Invalid idempotency key",
                            "The idempotency key is too long");
                }
                String hash = requestHash(request);
                if (!vouchers.reserveIdempotency(ledgerId, actorId, key, hash, voucherId)) {
                    Idempotency existing = vouchers.findIdempotency(ledgerId, actorId, key).orElseThrow();
                    if (!hash.equals(existing.requestHash())) {
                        throw problem(409, "IDEMPOTENCY_KEY_REUSED", "Idempotency key reused",
                                "The idempotency key was used with a different request");
                    }
                    created.add(find(actorId, ledgerId, existing.voucherId()));
                    continue;
                }
            }
            if (!projectionGuardChecked) {
                balanceProjection.requireReadyForVoucherWrite(ledgerId);
                projectionGuardChecked = true;
            }
            if (cache == null) {
                cache = preloadBatchCache(ledgerId, items);
            }
            LedgerContext context = resolveBatchLedgerContext(ledgerId, request.periodId(), request.voucherDate(), cache);
            UUID periodId = context.periodId();
            String voucherType = "记";
            String voucherNumber = resolveVoucherNumber(ledgerId, periodId, request.voucherNumber());
            vouchers.createVoucher(voucherId, ledgerId, periodId, request.voucherDate(),
                    voucherType, voucherNumber, request.summary(), context.approvalRequired(), null, actorId);
            InsertedLines inserted =
                    insertLinesWithCache(ledgerId, voucherId, context, request.lines(), List.of(), cache);
            VoucherSnapshot draftSnapshot = new VoucherSnapshot(
                    voucherId, ledgerId, periodId, request.voucherDate(), voucherType, voucherNumber,
                    request.summary(), "DRAFT", context.approvalRequired(), 0L, null, null,
                    inserted.snapshotLines());
            String draftJson = toJson(draftSnapshot);
            pendingRevisions.add(new VoucherRepository.RevisionInsert(
                    ledgerId, voucherId, 1, "CREATE", actorId, null, null, draftJson));
            VoucherResponses.Voucher finalized = finalizeBatchOnSave(
                    actorId, ledgerId, voucherId, context, draftSnapshot, draftJson, inserted.lineInserts(),
                    cache, scopesByPeriod, pendingRevisions, pendingApprovals);
            created.add(finalized);
            if (pendingRevisions.size() >= BATCH_AUDIT_FLUSH_SIZE) {
                flushBatchAuditRecords(pendingApprovals, pendingRevisions);
            }
        }
        flushBatchAuditRecords(pendingApprovals, pendingRevisions);
        if (!scopesByPeriod.isEmpty()) {
            balanceProjection.applyVoucherBatch(ledgerId, scopesByPeriod);
        }
        return List.copyOf(created);
    }

    private VoucherResponses.Voucher create(UUID actorId, UUID ledgerId, VoucherRequests.Create request,
                                             String idempotencyKey, Set<LedgerRole> roles) {
        return create(actorId, ledgerId, request, idempotencyKey, roles, null, null);
    }

    private VoucherResponses.Voucher create(UUID actorId, UUID ledgerId, VoucherRequests.Create request,
                                             String idempotencyKey, Set<LedgerRole> roles,
                                             String sourceType, UUID sourceId) {
        requireCommandRole(actorId, ledgerId, roles);
        String key = idempotencyKey == null || idempotencyKey.isBlank() ? null : idempotencyKey.trim();
        UUID voucherId = UUID.randomUUID();
        if (key != null) {
            if (key.length() > 128) {
                throw problem(400, "IDEMPOTENCY_KEY_INVALID", "Invalid idempotency key", "The idempotency key is too long");
            }
            String hash = requestHash(request);
            if (!vouchers.reserveIdempotency(ledgerId, actorId, key, hash, voucherId)) {
                Idempotency existing = vouchers.findIdempotency(ledgerId, actorId, key).orElseThrow();
                if (!hash.equals(existing.requestHash())) {
                    throw problem(409, "IDEMPOTENCY_KEY_REUSED", "Idempotency key reused",
                            "The idempotency key was used with a different request");
                }
                return find(actorId, ledgerId, existing.voucherId());
            }
        }
        LedgerContext context = createLedgerContext(ledgerId, request.periodId(), request.voucherDate());
        UUID periodId = context.periodId();
        String voucherType = "记";
        // Business identifiers belong in source fields and idempotency keys, never in the voucher number.
        String voucherNumber = resolveVoucherNumber(ledgerId, periodId,
                sourceType == null ? request.voucherNumber() : null);
        if (sourceType == null) {
            vouchers.createVoucher(voucherId, ledgerId, periodId, request.voucherDate(),
                    voucherType, voucherNumber, request.summary(),
                    context.approvalRequired(), null, actorId);
        } else {
            vouchers.createGeneratedVoucher(voucherId, ledgerId, periodId, request.voucherDate(),
                    voucherType, voucherNumber, request.summary(),
                    context.approvalRequired(), null, actorId, sourceType, sourceId);
        }
        insertLines(ledgerId, voucherId, context, request.lines());
        audit(ledgerId, voucherId, "CREATE", actorId, null, null, snapshot(ledgerId, voucherId));
        return finalizeOnSave(actorId, ledgerId, voucherId, roles, List.of());
    }

    private String resolveVoucherNumber(UUID ledgerId, UUID periodId, String requestedNumber) {
        if (requestedNumber != null && requestedNumber.trim().matches("[0-9]+")) {
            return requestedNumber.trim();
        }
        return vouchers.nextVoucherNumber(ledgerId, periodId, "记");
    }

    @Transactional
    @Override
    public VoucherResponses.Voucher update(UUID actorId, UUID ledgerId, UUID voucherId,
                                           VoucherRequests.Update request) {
        requireCommandRole(actorId, ledgerId, Set.of(LedgerRole.OWNER, LedgerRole.EDITOR));
        VoucherState state = stateWithVersion(ledgerId, voucherId);
        ensureManual(state);
        VoucherSnapshot before = snapshot(ledgerId, voucherId);
        ensurePeriodUnchanged(before.periodId(), request.periodId());
        requireOpenPeriods(ledgerId, before.periodId(), request.periodId());
        LedgerContext context = ledgerContext(ledgerId, request.periodId(), request.voucherDate());
        if (!vouchers.updateVoucher(ledgerId, voucherId, request.periodId(), request.voucherDate(),
                "记", resolveVoucherNumber(ledgerId, request.periodId(), request.voucherNumber()), request.summary(),
                context.approvalRequired(), actorId, request.expectedVersion())) {
            throw problem(409, "RESOURCE_VERSION_CONFLICT", "Resource version conflict",
                    "The voucher was changed by another request");
        }
        vouchers.deleteLines(ledgerId, voucherId);
        insertLines(ledgerId, voucherId, context, request.lines(), before.lines());
        if ("POSTED".equals(state.status())) {
            ensurePostable(ledgerId, voucherId, before.lines());
        } else if (!"DRAFT".equals(state.status())) {
            ensureBalancedVoucher(ledgerId, voucherId);
        }
        vouchers.reclassifyAccountingRole(ledgerId, voucherId);
        VoucherSnapshot after = snapshot(ledgerId, voucherId);
        audit(ledgerId, voucherId, "UPDATE", actorId, null, before, after);
        if ("POSTED".equals(state.status())) {
            applyBalanceUpdate(ledgerId, voucherId, state.version() + 1, before, after);
            return find(actorId, ledgerId, voucherId);
        }
        if ("DRAFT".equals(state.status())) {
            return finalizeOnSave(actorId, ledgerId, voucherId, Set.of(LedgerRole.OWNER, LedgerRole.EDITOR),
                    before.lines());
        }
        return find(actorId, ledgerId, voucherId);
    }

    @Transactional
    @Override
    public VoucherResponses.Voucher replaceGenerated(UUID actorId, UUID ledgerId, UUID voucherId,
                                                     VoucherRequests.Update request, String sourceType,
                                                     UUID expectedSourceId, UUID nextSourceId) {
        requireCommandRole(actorId, ledgerId, Set.of(LedgerRole.OWNER, LedgerRole.EDITOR));
        VoucherState state = stateWithVersion(ledgerId, voucherId);
        if (!state.generated() || !Objects.equals(sourceType, state.sourceType())
                || !Objects.equals(expectedSourceId, state.sourceId()) || nextSourceId == null) {
            throw problem(409, "VOUCHER_SOURCE_MISMATCH", "Voucher source mismatch",
                    "The generated voucher is owned by another process");
        }
        VoucherSnapshot before = snapshot(ledgerId, voucherId);
        ensurePeriodUnchanged(before.periodId(), request.periodId());
        requireOpenPeriods(ledgerId, before.periodId(), request.periodId());
        LedgerContext context = ledgerContext(ledgerId, request.periodId(), request.voucherDate());
        if (!vouchers.replaceGeneratedVoucher(ledgerId, voucherId, request.periodId(), request.voucherDate(),
                "记", resolveVoucherNumber(ledgerId, request.periodId(), before.voucherNumber()), request.summary(),
                context.approvalRequired(), actorId, request.expectedVersion(), sourceType, expectedSourceId,
                nextSourceId)) {
            throw problem(409, "RESOURCE_VERSION_CONFLICT", "Resource version conflict",
                    "The generated voucher was changed by another request");
        }
        vouchers.deleteLines(ledgerId, voucherId);
        insertLines(ledgerId, voucherId, context, request.lines(), before.lines());
        if ("POSTED".equals(state.status())) {
            ensurePostable(ledgerId, voucherId, before.lines());
        } else {
            ensureBalancedVoucher(ledgerId, voucherId);
        }
        vouchers.reclassifyAccountingRole(ledgerId, voucherId);
        VoucherSnapshot after = snapshot(ledgerId, voucherId);
        audit(ledgerId, voucherId, "UPDATE_GENERATED", actorId, sourceType, before, after);
        if ("POSTED".equals(state.status())) {
            applyBalanceUpdate(ledgerId, voucherId, state.version() + 1, before, after);
        }
        return find(actorId, ledgerId, voucherId);
    }

    private void insertLines(UUID ledgerId, UUID voucherId, LedgerContext context, List<VoucherRequests.Line> lines) {
        insertLines(ledgerId, voucherId, context, lines, List.of());
    }

    private void insertLines(UUID ledgerId, UUID voucherId, LedgerContext context, List<VoucherRequests.Line> lines,
                             List<VoucherLineSnapshot> previousLines) {
        insertLinesWithCache(ledgerId, voucherId, context, lines, previousLines, null);
    }

    private InsertedLines insertLinesWithCache(
            UUID ledgerId, UUID voucherId, LedgerContext context, List<VoucherRequests.Line> lines,
            List<VoucherLineSnapshot> previousLines, BatchLookupCache cache) {
        List<VoucherRequests.Line> effectiveLines = lines.stream().filter(line -> !isBlankLine(line)).toList();
        if (effectiveLines.isEmpty()) {
            throw problem(422, "VOUCHER_LINES_REQUIRED", "Voucher lines required",
                    "At least one completed voucher line is required");
        }
        for (VoucherRequests.Line line : effectiveLines) {
            if (line.accountId() == null || line.originalAmount() == null || line.currency() == null
                    || line.exchangeRate() == null) {
                throw problem(422, "INVALID_VOUCHER_LINE", "Invalid voucher line",
                        "A non-empty voucher line requires an account, currency, amount and exchange rate");
            }
        }
        int lineNo = 1;
        Map<UUID, VoucherRepository.AccountControls> controlsByAccount;
        Set<UUID> activeAccounts;
        Set<UUID> activeCashFlowItems;
        Set<String> activeDimensionBindings;
        Map<String, DimensionCombinationStore.Resolved> combinations;
        if (cache != null) {
            controlsByAccount = cache.controlsByAccount();
            activeAccounts = cache.activeAccounts();
            activeCashFlowItems = cache.activeCashFlowItems();
            activeDimensionBindings = cache.activeDimensionBindings();
            combinations = cache.combinations();
        } else {
            List<UUID> accountIds = effectiveLines.stream().map(VoucherRequests.Line::accountId).distinct().toList();
            controlsByAccount = new HashMap<>(vouchers.accountControlsByAccounts(ledgerId, accountIds));
            activeAccounts = vouchers.activeAccountIds(ledgerId, accountIds);
            activeCashFlowItems = Set.of();
            if (context.cashFlowCheckEnabled()) {
                Set<UUID> cashFlowIds = effectiveLines.stream().map(VoucherRequests.Line::cashFlowItemId)
                        .filter(Objects::nonNull).collect(java.util.stream.Collectors.toSet());
                controlsByAccount.values().stream().map(VoucherRepository.AccountControls::defaultCashFlowItemId)
                        .filter(Objects::nonNull).forEach(cashFlowIds::add);
                activeCashFlowItems = vouchers.activeCashFlowItemIds(ledgerId, cashFlowIds);
            }
            Set<String> requestedDimensionBindings = effectiveLines.stream()
                    .flatMap(line -> (line.dimensions() == null ? List.<VoucherRequests.Dimension>of() : line.dimensions()).stream())
                    .map(dimension -> dimension.dimensionTypeId() + ":" + dimension.dimensionValueId())
                    .collect(java.util.stream.Collectors.toSet());
            activeDimensionBindings = vouchers.activeDimensionBindings(ledgerId, requestedDimensionBindings);
            combinations = new HashMap<>();
        }
        List<VoucherRepository.LineInsert> inserts = new ArrayList<>(effectiveLines.size());
        List<VoucherLineSnapshot> snapshotLines = new ArrayList<>(effectiveLines.size());
        List<VoucherRepository.LineDimensionInsert> dimensionInserts = new ArrayList<>();
        for (VoucherRequests.Line line : effectiveLines) {
            if (line.accountId() == null || line.originalAmount() == null) {
                throw problem(422, "INVALID_VOUCHER_LINE", "Invalid voucher line",
                        "A non-empty voucher line requires both an account and an amount");
            }
            BigDecimal original = amount(line.originalAmount());
            BigDecimal rate = rate(line.exchangeRate());
            if (original.signum() == 0 || rate.signum() <= 0) {
                throw problem(422, "INVALID_VOUCHER_AMOUNT", "Invalid voucher amount",
                        "Original amount must be non-zero and exchange rate must be positive");
            }
            if (line.currency().equals(context.baseCurrency()) && rate.compareTo(BigDecimal.ONE) != 0) {
                throw problem(422, "INVALID_BASE_CURRENCY_RATE", "Invalid base currency rate",
                        "The base currency exchange rate must be 1");
            }
            if (!activeAccounts.contains(line.accountId())) {
                ensureAccount(ledgerId, line.accountId());
            }
            VoucherRepository.AccountControls controls = controlsByAccount.get(line.accountId());
            if (controls == null) {
                ensureAccount(ledgerId, line.accountId());
                throw problem(422, "INVALID_VOUCHER_ACCOUNT", "Invalid voucher account",
                        "The voucher account could not be resolved");
            }
            UUID cashFlowItemId = line.cashFlowItemId() == null
                    ? controls.defaultCashFlowItemId() : line.cashFlowItemId();
            List<VoucherRequests.Dimension> dimensions =
                    line.dimensions() == null ? List.of() : line.dimensions();
            int currentLineNo = lineNo;
            Set<String> preservedBindingsOnLine = previousLines.stream()
                    .filter(previous -> previous.lineNo() == currentLineNo
                            && previous.accountId().equals(line.accountId()))
                    .flatMap(previous -> previous.dimensions().stream())
                    .map(dimension -> dimension.dimensionTypeId() + ":" + dimension.dimensionValueId())
                    .collect(java.util.stream.Collectors.toSet());
            validateLineControls(ledgerId, line, original, cashFlowItemId, controls, dimensions,
                    preservedBindingsOnLine, context.cashFlowCheckEnabled(), activeCashFlowItems,
                    activeDimensionBindings);
            boolean usesHistoricalDimension = dimensions.stream()
                    .map(dimension -> dimension.dimensionTypeId() + ":" + dimension.dimensionValueId())
                    .anyMatch(binding -> !activeDimensionBindings.contains(binding)
                            && preservedBindingsOnLine.contains(binding));
            String combinationKey = (usesHistoricalDimension ? "H:" : "A:")
                    + combinationDimensions(dimensions).toString();
            DimensionCombinationStore.Resolved combination = combinations.computeIfAbsent(combinationKey, ignored ->
                    (usesHistoricalDimension
                            ? dimensionCombinations.resolveHistorical(ledgerId, combinationDimensions(dimensions))
                            : dimensionCombinations.resolveActive(ledgerId, combinationDimensions(dimensions)))
                            .orElse(null));
            if (combination == null) {
                throw problem(422, "INVALID_DIMENSION_VALUE", "Invalid dimension value",
                        usesHistoricalDimension
                                ? "The historical dimension value is no longer available to this ledger"
                                : "Every dimension value must be active and belong to its ledger and type");
            }
            UUID lineId = UUID.randomUUID();
            BigDecimal baseAmount = original.multiply(rate).setScale(2, RoundingMode.HALF_UP);
            inserts.add(new VoucherRepository.LineInsert(lineId, ledgerId, voucherId, lineNo++, line.accountId(),
                    line.side(), line.currency(), original, rate, baseAmount,
                    line.summary(), cashFlowItemId, line.quantity(), line.unitPrice(), combination.id()));
            List<VoucherResponses.Dimension> snapshotDimensions = dimensions.isEmpty()
                    ? List.of()
                    : dimensions.stream()
                            .map(dimension -> new VoucherResponses.Dimension(
                                    dimension.dimensionTypeId(), dimension.dimensionValueId()))
                            .sorted(java.util.Comparator.comparing(dimension -> dimension.dimensionTypeId().toString()))
                            .toList();
            BigDecimal normalizedQuantity = line.quantity() == null
                    ? null : line.quantity().setScale(6, RoundingMode.HALF_UP);
            BigDecimal normalizedUnitPrice = line.unitPrice() == null
                    ? null : line.unitPrice().setScale(8, RoundingMode.HALF_UP);
            snapshotLines.add(new VoucherLineSnapshot(lineId, currentLineNo, line.accountId(),
                    line.side(), line.currency(), original, rate, baseAmount,
                    line.summary(), cashFlowItemId, normalizedQuantity, normalizedUnitPrice, snapshotDimensions));
            for (VoucherRequests.Dimension dimension : dimensions) {
                dimensionInserts.add(new VoucherRepository.LineDimensionInsert(lineId, ledgerId,
                        dimension.dimensionTypeId(), dimension.dimensionValueId()));
            }
        }
        vouchers.createLines(inserts);
        vouchers.createLineDimensionsBatch(dimensionInserts);
        return new InsertedLines(inserts, snapshotLines);
    }

    private void ensureBalancedVoucher(UUID ledgerId, UUID voucherId) {
        int lineCount = vouchers.lineCount(ledgerId, voucherId);
        BigDecimal debit = total(ledgerId, voucherId, "DEBIT");
        BigDecimal credit = total(ledgerId, voucherId, "CREDIT");
        if (lineCount < 2 || debit.compareTo(credit) != 0) {
            throw problem(422, "VOUCHER_NOT_BALANCED", "Voucher is not balanced",
                    "A voucher needs at least two lines and equal debit and credit base amounts");
        }
    }

    private boolean isBlankLine(VoucherRequests.Line line) {
        return line.accountId() == null
                && line.originalAmount() == null
                && (line.summary() == null || line.summary().isBlank())
                && line.cashFlowItemId() == null
                && line.quantity() == null
                && line.unitPrice() == null
                && (line.dimensions() == null || line.dimensions().isEmpty());
    }

    private void validateLineControls(
            UUID ledgerId, VoucherRequests.Line line, BigDecimal original,
            UUID cashFlowItemId, VoucherRepository.AccountControls controls,
            List<VoucherRequests.Dimension> dimensions, Set<String> preservedBindingsOnLine,
            boolean cashFlowCheckEnabled, Set<UUID> activeCashFlowItems, Set<String> activeDimensionBindings) {
        if (cashFlowCheckEnabled && cashFlowItemId != null && !activeCashFlowItems.contains(cashFlowItemId)) {
            throw problem(422, "INVALID_CASH_FLOW_ITEM", "Invalid cash-flow item",
                    "The cash-flow item must be active in this ledger");
        }
        if (controls.quantityEnabled()) {
            boolean bothMissing = line.quantity() == null && line.unitPrice() == null;
            boolean bothValid = line.quantity() != null && line.unitPrice() != null
                    && line.quantity().signum() > 0 && line.unitPrice().signum() > 0
                    && line.quantity().multiply(line.unitPrice()).setScale(4, RoundingMode.HALF_UP)
                    .compareTo(original) == 0;
            if (!bothMissing && !bothValid) {
                throw problem(422, "INVALID_QUANTITY_AMOUNT", "Invalid quantity amount",
                        "Quantity and unit price must be positive and multiply to the line amount");
            }
        } else if (line.quantity() != null || line.unitPrice() != null) {
            throw problem(422, "QUANTITY_ACCOUNT_REQUIRED", "Quantity accounting is not enabled",
                    "Quantity and unit price are only accepted for quantity-enabled accounts");
        }
        Set<UUID> seen = new HashSet<>();
        for (VoucherRequests.Dimension dimension : dimensions) {
            String bindingKey = dimension.dimensionTypeId() + ":" + dimension.dimensionValueId();
            boolean validBinding = activeDimensionBindings.contains(bindingKey)
                    || preservedBindingsOnLine.contains(bindingKey);
            if (!seen.add(dimension.dimensionTypeId())
                    || !controls.dimensionTypeIds().contains(dimension.dimensionTypeId())
                    || !validBinding) {
                throw problem(422, "INVALID_VOUCHER_DIMENSION", "Invalid voucher dimension",
                        "Dimensions must be unique bindings with active values in this ledger");
            }
        }
    }

    private String requestHash(VoucherRequests.Create request) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(request.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (Exception exception) {
            throw problem(500, "IDEMPOTENCY_HASH_FAILED", "Idempotency hash failed", "The request could not be hashed");
        }
    }

    @Transactional(readOnly = true)
    @Override
    public List<VoucherResponses.Voucher> list(UUID actorId, UUID ledgerId) {
        return list(actorId, ledgerId, 100, 0);
    }

    @Transactional(readOnly = true)
    @Override
    public List<VoucherResponses.Voucher> list(UUID actorId, UUID ledgerId, int limit, int offset) {
        return list(actorId, ledgerId, new VoucherRequests.Search(null, null, null, null), limit, offset);
    }

    @Transactional(readOnly = true)
    @Override
    public List<VoucherResponses.Voucher> list(
            UUID actorId, UUID ledgerId, String periodCode, int limit, int offset) {
        return list(actorId, ledgerId, new VoucherRequests.Search(periodCode, null, null, null), limit, offset);
    }

    @Transactional(readOnly = true)
    @Override
    public List<VoucherResponses.Voucher> list(
            UUID actorId, UUID ledgerId, VoucherRequests.Search search, int limit, int offset) {
        requireRole(actorId, ledgerId, Set.of(LedgerRole.OWNER, LedgerRole.EDITOR, LedgerRole.REVIEWER,
                LedgerRole.VIEWER, LedgerRole.AGENT));
        if (limit < 1 || limit > 500 || offset < 0) {
            throw problem(400, "PAGINATION_INVALID", "Invalid pagination",
                    "limit must be between 1 and 500 and offset must be non-negative");
        }
        VoucherRequests.Search normalizedSearch = normalizeSearch(search);
        List<VoucherResponses.Voucher> result = vouchers.list(ledgerId, normalizedSearch, limit, offset);
        if (result.isEmpty()) {
            return result;
        }
        Map<UUID, List<VoucherResponses.Line>> linesByVoucher = vouchers.linesByVoucher(ledgerId,
                result.stream().map(VoucherResponses.Voucher::id).toList());
        return result.stream().map(voucher -> new VoucherResponses.Voucher(
                voucher.id(), voucher.ledgerId(), voucher.periodId(), voucher.voucherDate(), voucher.voucherType(),
                voucher.voucherNumber(), voucher.summary(), voucher.status(), voucher.approvalRequired(),
                voucher.version(), linesByVoucher.getOrDefault(voucher.id(), List.of()),
                voucher.sourceType(), voucher.sourceId())).toList();
    }

    @Transactional(readOnly = true)
    @Override
    public long count(UUID actorId, UUID ledgerId, String periodCode) {
        return count(actorId, ledgerId, new VoucherRequests.Search(periodCode, null, null, null));
    }

    @Transactional(readOnly = true)
    @Override
    public long count(UUID actorId, UUID ledgerId, VoucherRequests.Search search) {
        requireRole(actorId, ledgerId, Set.of(LedgerRole.OWNER, LedgerRole.EDITOR, LedgerRole.REVIEWER,
                LedgerRole.VIEWER, LedgerRole.AGENT));
        return vouchers.count(ledgerId, normalizeSearch(search));
    }

    private VoucherRequests.Search normalizeSearch(VoucherRequests.Search search) {
        VoucherRequests.Search source = search == null
                ? new VoucherRequests.Search(null, null, null, null) : search;
        if (source.startDate() != null && source.endDate() != null && source.startDate().isAfter(source.endDate())) {
            throw problem(400, "VOUCHER_DATE_RANGE_INVALID", "Invalid voucher date range",
                    "startDate must not be after endDate");
        }
        String keyword = source.keyword() == null || source.keyword().isBlank() ? null : source.keyword().trim();
        if (keyword != null && keyword.length() > 100) {
            throw problem(400, "VOUCHER_KEYWORD_INVALID", "Invalid voucher keyword",
                    "keyword must not exceed 100 characters");
        }
        return new VoucherRequests.Search(normalizePeriodCode(source.periodCode()), source.startDate(),
                source.endDate(), keyword);
    }

    private String normalizePeriodCode(String periodCode) {
        if (periodCode == null || periodCode.isBlank()) {
            return null;
        }
        String normalized = periodCode.trim();
        if (!normalized.matches("\\d{4}-(0[1-9]|1[0-2])")) {
            throw problem(400, "PERIOD_CODE_INVALID", "Invalid period code",
                    "periodCode must use YYYY-MM format");
        }
        return normalized;
    }

    @Transactional(readOnly = true)
    @Override
    public VoucherResponses.Voucher find(UUID actorId, UUID ledgerId, UUID voucherId) {
        requireRole(actorId, ledgerId, Set.of(LedgerRole.OWNER, LedgerRole.EDITOR, LedgerRole.REVIEWER,
                LedgerRole.VIEWER, LedgerRole.AGENT));
        return vouchers.find(ledgerId, voucherId, false).orElseThrow(() ->
                problem(404, "VOUCHER_NOT_FOUND", "Voucher not found",
                        "The voucher is not available to this ledger"));
    }

    @Transactional
    @Override
    public VoucherResponses.Voucher validate(UUID actorId, UUID ledgerId, UUID voucherId) {
        return validate(actorId, ledgerId, voucherId, Set.of(LedgerRole.OWNER, LedgerRole.EDITOR));
    }

    @Transactional
    @Override
    public VoucherResponses.Voucher validateAgentDraft(UUID actorId, UUID ledgerId, UUID voucherId) {
        return validate(actorId, ledgerId, voucherId,
                Set.of(LedgerRole.OWNER, LedgerRole.EDITOR, LedgerRole.AGENT));
    }

    private VoucherResponses.Voucher validate(UUID actorId, UUID ledgerId, UUID voucherId, Set<LedgerRole> roles) {
        return validate(actorId, ledgerId, voucherId, roles, List.of());
    }

    private VoucherResponses.Voucher validate(UUID actorId, UUID ledgerId, UUID voucherId, Set<LedgerRole> roles,
                                              List<VoucherLineSnapshot> previousLines) {
        requireCommandRole(actorId, ledgerId, roles);
        VoucherState state = state(ledgerId, voucherId);
        if (!"DRAFT".equals(state.status())) {
            throw problem(409, "VOUCHER_STATE_INVALID", "Invalid voucher state",
                    "Only draft vouchers can be validated");
        }
        ensurePostable(ledgerId, voucherId, previousLines);
        VoucherSnapshot before = snapshot(ledgerId, voucherId);
        changeStatus(ledgerId, voucherId, "DRAFT", "VALIDATED", actorId);
        audit(ledgerId, voucherId, "VALIDATE", actorId, null, before, snapshot(ledgerId, voucherId));
        return find(actorId, ledgerId, voucherId);
    }

    private VoucherResponses.Voucher finalizeOnSave(
            UUID actorId, UUID ledgerId, UUID voucherId, Set<LedgerRole> roles,
            List<VoucherLineSnapshot> previousLines) {
        VoucherResponses.Voucher validated = validate(actorId, ledgerId, voucherId, roles, previousLines);
        if (!AUTO_APPROVE_AND_POST_ON_SAVE) {
            return validated;
        }
        VoucherSnapshot beforeSubmit = snapshot(ledgerId, voucherId);
        changeStatus(ledgerId, voucherId, "VALIDATED", "SUBMITTED", actorId);
        approval(ledgerId, voucherId, "SUBMIT", null, actorId);
        audit(ledgerId, voucherId, "SUBMIT", actorId, null, beforeSubmit, snapshot(ledgerId, voucherId));

        String comment = "Automatically approved on save";
        VoucherSnapshot beforeApprove = snapshot(ledgerId, voucherId);
        changeStatus(ledgerId, voucherId, "SUBMITTED", "APPROVED", actorId);
        approval(ledgerId, voucherId, "APPROVE", comment, actorId);
        audit(ledgerId, voucherId, "APPROVE", actorId, comment, beforeApprove, snapshot(ledgerId, voucherId));
        return completePost(actorId, ledgerId, voucherId, state(ledgerId, voucherId), "APPROVED");
    }

    private VoucherResponses.Voucher finalizeBatchOnSave(
            UUID actorId, UUID ledgerId, UUID voucherId, LedgerContext context,
            VoucherSnapshot draftSnapshot, String draftJson,
            List<VoucherRepository.LineInsert> insertedLines, BatchLookupCache cache,
            Map<UUID, List<BalanceProjectionService.ScopeKey>> scopesByPeriod,
            List<VoucherRepository.RevisionInsert> pendingRevisions,
            List<VoucherRepository.ApprovalInsert> pendingApprovals) {
        ensureBatchPostable(context, draftSnapshot, insertedLines, cache);
        VoucherSnapshot validatedSnapshot = draftSnapshot.withStatusAndVersion("VALIDATED", draftSnapshot.version() + 1);
        String validatedJson = toJson(validatedSnapshot);
        pendingRevisions.add(new VoucherRepository.RevisionInsert(
                ledgerId, voucherId, 2, "VALIDATE", actorId, null, draftJson, validatedJson));
        if (!AUTO_APPROVE_AND_POST_ON_SAVE) {
            changeStatus(ledgerId, voucherId, "DRAFT", "VALIDATED", actorId);
            return validatedSnapshot.toResponse();
        }
        VoucherSnapshot submittedSnapshot = validatedSnapshot.withStatusAndVersion("SUBMITTED", validatedSnapshot.version() + 1);
        String submittedJson = toJson(submittedSnapshot);
        pendingApprovals.add(new VoucherRepository.ApprovalInsert(ledgerId, voucherId, "SUBMIT", null, actorId));
        pendingRevisions.add(new VoucherRepository.RevisionInsert(
                ledgerId, voucherId, 3, "SUBMIT", actorId, null, validatedJson, submittedJson));

        String comment = "Automatically approved on save";
        VoucherSnapshot approvedSnapshot = submittedSnapshot.withStatusAndVersion("APPROVED", submittedSnapshot.version() + 1);
        String approvedJson = toJson(approvedSnapshot);
        pendingApprovals.add(new VoucherRepository.ApprovalInsert(ledgerId, voucherId, "APPROVE", comment, actorId));
        pendingRevisions.add(new VoucherRepository.RevisionInsert(
                ledgerId, voucherId, 4, "APPROVE", actorId, comment, submittedJson, approvedJson));

        if (isProfitLossTransferCandidate(insertedLines, cache.profitAccountId(), cache.controlsByAccount())) {
            vouchers.reclassifyAccountingRole(ledgerId, voucherId);
        }
        if (!vouchers.postFromDraft(ledgerId, voucherId, actorId, 4, 4L)) {
            throw problem(409, "VOUCHER_STATE_INVALID", "Invalid voucher state", "The voucher state has changed");
        }
        VoucherSnapshot postedSnapshot = approvedSnapshot.withStatusAndVersion("POSTED", approvedSnapshot.version() + 1);
        String postedJson = toJson(postedSnapshot);
        pendingRevisions.add(new VoucherRepository.RevisionInsert(
                ledgerId, voucherId, 5, "POST", actorId, null, approvedJson, postedJson));
        List<BalanceProjectionService.ScopeKey> periodScope = scopesByPeriod.computeIfAbsent(
                draftSnapshot.periodId(), ignored -> new ArrayList<>());
        for (VoucherRepository.LineInsert line : insertedLines) {
            periodScope.add(new BalanceProjectionService.ScopeKey(
                    line.accountId(), line.dimensionCombinationId(), line.currency()));
        }
        return postedSnapshot.toResponse();
    }

    private void flushBatchAuditRecords(
            List<VoucherRepository.ApprovalInsert> pendingApprovals,
            List<VoucherRepository.RevisionInsert> pendingRevisions) {
        if (!pendingApprovals.isEmpty()) {
            vouchers.recordApprovalsBatch(pendingApprovals);
            pendingApprovals.clear();
        }
        if (!pendingRevisions.isEmpty()) {
            vouchers.recordRevisionsBatch(pendingRevisions);
            pendingRevisions.clear();
        }
    }

    private boolean isProfitLossTransferCandidate(
            List<VoucherRepository.LineInsert> insertedLines, UUID profitAccountId,
            Map<UUID, VoucherRepository.AccountControls> controlsByAccount) {
        if (profitAccountId == null) {
            return false;
        }
        boolean hasProfitAccount = false;
        boolean hasProfitLossAccount = false;
        for (VoucherRepository.LineInsert line : insertedLines) {
            if (profitAccountId.equals(line.accountId())) {
                hasProfitAccount = true;
                continue;
            }
            VoucherRepository.AccountControls controls = controlsByAccount.get(line.accountId());
            if (controls == null || controls.category() == null
                    || !PROFIT_LOSS_CATEGORIES.contains(controls.category())) {
                return false;
            }
            hasProfitLossAccount = true;
        }
        return hasProfitAccount && hasProfitLossAccount;
    }

    private BatchLookupCache preloadBatchCache(UUID ledgerId, List<BatchCreateItem> items) {
        List<UUID> accountIds = items.stream()
                .flatMap(item -> item.request().lines().stream())
                .filter(line -> !isBlankLine(line) && line.accountId() != null)
                .map(VoucherRequests.Line::accountId)
                .distinct().toList();
        Map<UUID, VoucherRepository.AccountControls> controlsByAccount = accountIds.isEmpty()
                ? Map.of() : new HashMap<>(vouchers.accountControlsByAccounts(ledgerId, accountIds));
        Set<UUID> activeAccounts = accountIds.isEmpty()
                ? Set.of() : vouchers.activeAccountIds(ledgerId, accountIds);
        Set<UUID> cashFlowIds = new HashSet<>();
        Set<String> requestedDimensionBindings = new HashSet<>();
        for (BatchCreateItem item : items) {
            for (VoucherRequests.Line line : item.request().lines()) {
                if (isBlankLine(line)) {
                    continue;
                }
                if (line.cashFlowItemId() != null) {
                    cashFlowIds.add(line.cashFlowItemId());
                }
                if (line.dimensions() != null) {
                    for (VoucherRequests.Dimension dimension : line.dimensions()) {
                        requestedDimensionBindings.add(dimension.dimensionTypeId() + ":" + dimension.dimensionValueId());
                    }
                }
            }
        }
        controlsByAccount.values().stream()
                .map(VoucherRepository.AccountControls::defaultCashFlowItemId)
                .filter(Objects::nonNull).forEach(cashFlowIds::add);
        Set<UUID> activeCashFlowItems = cashFlowIds.isEmpty()
                ? Set.of() : vouchers.activeCashFlowItemIds(ledgerId, cashFlowIds);
        Set<String> activeDimensionBindings = requestedDimensionBindings.isEmpty()
                ? Set.of() : vouchers.activeDimensionBindings(ledgerId, requestedDimensionBindings);
        CashFlowClassificationReader.Contract cashFlowContract = cashFlowPolicy.contract(ledgerId);
        UUID profitAccountId = vouchers.resolveProfitAccountId(ledgerId).orElse(null);
        return new BatchLookupCache(controlsByAccount, activeAccounts, activeCashFlowItems,
                activeDimensionBindings, new HashMap<>(), cashFlowContract, profitAccountId,
                new HashMap<>(), new HashSet<>());
    }

    private LedgerContext resolveBatchLedgerContext(
            UUID ledgerId, UUID requestedPeriodId, LocalDate voucherDate, BatchLookupCache cache) {
        LedgerContext context = cache.contextsByDate().computeIfAbsent(voucherDate, date -> {
            List<LedgerContext> matches = vouchers.findLedgerContextsByDate(ledgerId, date);
            if (matches.isEmpty()) {
                throw problem(422, "VOUCHER_PERIOD_NOT_FOUND", "Voucher period not found",
                        "No accounting period contains the voucher date");
            }
            if (matches.size() > 1) {
                throw problem(409, "ACCOUNTING_PERIOD_DATE_OVERLAP", "Accounting period configuration conflict",
                        "More than one accounting period contains the voucher date");
            }
            return matches.getFirst();
        });
        if (requestedPeriodId != null && !requestedPeriodId.equals(context.periodId())) {
            throw problem(422, "VOUCHER_PERIOD_DATE_MISMATCH", "Voucher period does not match date",
                    "The supplied period does not contain the voucher date");
        }
        if (cache.lockedOpenPeriods().add(context.periodId())) {
            balanceProjection.requireOpenPeriod(ledgerId, context.periodId());
        }
        return context;
    }

    private void ensureBatchPostable(
            LedgerContext context, VoucherSnapshot draftSnapshot,
            List<VoucherRepository.LineInsert> insertedLines, BatchLookupCache cache) {
        BigDecimal debit = BigDecimal.ZERO;
        BigDecimal credit = BigDecimal.ZERO;
        for (VoucherRepository.LineInsert line : insertedLines) {
            if ("DEBIT".equals(line.side())) {
                debit = debit.add(line.baseAmount());
            } else {
                credit = credit.add(line.baseAmount());
            }
        }
        if (insertedLines.size() < 2 || debit.compareTo(credit) != 0) {
            throw problem(422, "VOUCHER_NOT_BALANCED", "Voucher is not balanced",
                    "A voucher needs at least two lines and equal debit and credit base amounts");
        }
        ensureBatchControlsComplete(context.cashFlowCheckEnabled(), draftSnapshot.lines(), cache.controlsByAccount());
        requireCashFlowClassificationForLines(cache.cashFlowContract(), insertedLines);
    }

    private void ensureBatchControlsComplete(
            boolean cashFlowCheckEnabled, List<VoucherLineSnapshot> lines,
            Map<UUID, VoucherRepository.AccountControls> controlsByAccount) {
        for (VoucherLineSnapshot line : lines) {
            VoucherRepository.AccountControls controls = controlsByAccount.get(line.accountId());
            if (controls == null) {
                throw problem(422, "VOUCHER_CONTROL_INCOMPLETE", "Voucher controls are incomplete",
                        "Complete required cash flow, quantity, and account dimensions before validation");
            }
            if (cashFlowCheckEnabled && controls.cashFlowRequired() && line.cashFlowItemId() == null) {
                throw problem(422, "VOUCHER_CONTROL_INCOMPLETE", "Voucher controls are incomplete",
                        "Complete required cash flow, quantity, and account dimensions before validation");
            }
            if (controls.quantityEnabled()) {
                if (line.quantity() == null || line.unitPrice() == null
                        || line.quantity().signum() <= 0 || line.unitPrice().signum() <= 0
                        || line.quantity().multiply(line.unitPrice()).setScale(4, RoundingMode.HALF_UP)
                        .compareTo(line.originalAmount()) != 0) {
                    throw problem(422, "VOUCHER_CONTROL_INCOMPLETE", "Voucher controls are incomplete",
                            "Complete required cash flow, quantity, and account dimensions before validation");
                }
            }
            Set<UUID> requiredDimensions = controls.requiredDimensionTypeIds();
            if (!requiredDimensions.isEmpty()) {
                if (line.dimensions().size() < requiredDimensions.size()) {
                    throw problem(422, "VOUCHER_CONTROL_INCOMPLETE", "Voucher controls are incomplete",
                            "Complete required cash flow, quantity, and account dimensions before validation");
                }
                for (UUID requiredTypeId : requiredDimensions) {
                    boolean present = false;
                    for (VoucherResponses.Dimension actual : line.dimensions()) {
                        if (requiredTypeId.equals(actual.dimensionTypeId())) {
                            present = true;
                            break;
                        }
                    }
                    if (!present) {
                        throw problem(422, "VOUCHER_CONTROL_INCOMPLETE", "Voucher controls are incomplete",
                                "Complete required cash flow, quantity, and account dimensions before validation");
                    }
                }
            }
        }
    }

    private void requireCashFlowClassificationForLines(
            CashFlowClassificationReader.Contract contract, List<VoucherRepository.LineInsert> lines) {
        if (!contract.required() || contract.cashAccountLeafIds().isEmpty()) {
            return;
        }
        List<VoucherRepository.LineInsert> cashLines = lines.stream()
                .filter(line -> contract.cashAccountLeafIds().contains(line.accountId()))
                .toList();
        if (cashLines.isEmpty()) {
            return;
        }
        boolean hasNonCashLine = lines.stream()
                .anyMatch(line -> !contract.cashAccountLeafIds().contains(line.accountId()));
        if (!hasNonCashLine) {
            return;
        }
        Set<String> reportableCodes = contract.reportableItemCodes();
        for (VoucherRepository.LineInsert line : cashLines) {
            if (line.cashFlowItemId() == null) {
                throw problem(422, "CASH_FLOW_CLASSIFICATION_REQUIRED", "现金流项目未分类",
                        "第 " + line.lineNo() + " 行的现金收支必须选择详细的现金流项目");
            }
            CashFlowClassificationReader.CashFlowItemState item =
                    contract.itemsById().get(line.cashFlowItemId());
            if (item == null || !item.active()) {
                throw problem(422, "CASH_FLOW_ITEM_NOT_REPORTABLE", "现金流项目不可用",
                        "第 " + line.lineNo() + " 行使用的现金流项目已停用");
            }
            String code = item.code();
            if (code == null || !reportableCodes.contains(code)) {
                throw problem(422, "CASH_FLOW_ITEM_NOT_REPORTABLE", "现金流项目不可用",
                        "第 " + line.lineNo() + " 行使用的现金流项目不在当前报表公式中"
                                + (code == null ? "" : "：" + code));
            }
        }
    }

    @Transactional
    @Override
    public VoucherResponses.Voucher submit(UUID actorId, UUID ledgerId, UUID voucherId) {
        requireCommandRole(actorId, ledgerId, Set.of(LedgerRole.OWNER, LedgerRole.EDITOR));
        VoucherState state = state(ledgerId, voucherId);
        ensureManual(state);
        if (!state.approvalRequired() || !"VALIDATED".equals(state.status())) {
            throw problem(409, "VOUCHER_STATE_INVALID", "Invalid voucher state",
                    "Only validated vouchers with approval enabled can be submitted");
        }
        ensurePostable(ledgerId, voucherId, List.of());
        VoucherSnapshot before = snapshot(ledgerId, voucherId);
        changeStatus(ledgerId, voucherId, "VALIDATED", "SUBMITTED", actorId);
        approval(ledgerId, voucherId, "SUBMIT", null, actorId);
        audit(ledgerId, voucherId, "SUBMIT", actorId, null, before, snapshot(ledgerId, voucherId));
        return find(actorId, ledgerId, voucherId);
    }

    @Transactional
    @Override
    public VoucherResponses.Voucher approve(UUID actorId, UUID ledgerId, UUID voucherId, String comment) {
        requireCommandRole(actorId, ledgerId, Set.of(LedgerRole.OWNER, LedgerRole.REVIEWER));
        ensureManual(state(ledgerId, voucherId));
        ensureComment(comment);
        VoucherSnapshot before = snapshot(ledgerId, voucherId);
        changeStatus(ledgerId, voucherId, "SUBMITTED", "APPROVED", actorId);
        approval(ledgerId, voucherId, "APPROVE", comment.trim(), actorId);
        audit(ledgerId, voucherId, "APPROVE", actorId, comment.trim(), before, snapshot(ledgerId, voucherId));
        return find(actorId, ledgerId, voucherId);
    }

    @Transactional
    @Override
    public VoucherResponses.Voucher reject(UUID actorId, UUID ledgerId, UUID voucherId, String comment) {
        requireCommandRole(actorId, ledgerId, Set.of(LedgerRole.OWNER, LedgerRole.REVIEWER));
        ensureManual(state(ledgerId, voucherId));
        ensureComment(comment);
        VoucherSnapshot before = snapshot(ledgerId, voucherId);
        changeStatus(ledgerId, voucherId, "SUBMITTED", "DRAFT", actorId);
        approval(ledgerId, voucherId, "REJECT", comment.trim(), actorId);
        audit(ledgerId, voucherId, "REJECT", actorId, comment.trim(), before, snapshot(ledgerId, voucherId));
        return find(actorId, ledgerId, voucherId);
    }

    @Transactional
    @Override
    public VoucherResponses.Voucher post(UUID actorId, UUID ledgerId, UUID voucherId) {
        ensureManual(state(ledgerId, voucherId));
        return post(actorId, ledgerId, voucherId, Set.of(LedgerRole.OWNER, LedgerRole.EDITOR), false);
    }

    @Transactional
    @Override
    public VoucherResponses.Voucher postAgentVoucher(UUID actorId, UUID ledgerId, UUID voucherId) {
        ensureManual(state(ledgerId, voucherId));
        return post(actorId, ledgerId, voucherId,
                Set.of(LedgerRole.OWNER, LedgerRole.EDITOR, LedgerRole.AGENT), true);
    }

    private VoucherResponses.Voucher post(
            UUID actorId, UUID ledgerId, UUID voucherId, Set<LedgerRole> roles, boolean idempotent) {
        requireCommandRole(actorId, ledgerId, roles);
        VoucherState state = state(ledgerId, voucherId);
        if (idempotent && "POSTED".equals(state.status())) {
            return find(actorId, ledgerId, voucherId);
        }
        String requiredStatus = "APPROVED".equals(state.status()) || state.approvalRequired()
                ? "APPROVED" : "VALIDATED";
        if (!requiredStatus.equals(state.status())) {
            throw problem(409, "VOUCHER_STATE_INVALID", "Invalid voucher state",
                    "The voucher must be " + requiredStatus + " before posting");
        }
        ensurePostable(ledgerId, voucherId, List.of());
        return completePost(actorId, ledgerId, voucherId, state, requiredStatus);
    }

    private VoucherResponses.Voucher completePost(
            UUID actorId, UUID ledgerId, UUID voucherId, VoucherState state, String requiredStatus) {
        VoucherSnapshot before = snapshot(ledgerId, voucherId);
        balanceProjection.requireOpenPeriod(ledgerId, before.periodId());
        vouchers.reclassifyAccountingRole(ledgerId, voucherId);
        if (!vouchers.post(ledgerId, voucherId, requiredStatus, actorId)) {
            throw problem(409, "VOUCHER_STATE_INVALID", "Invalid voucher state", "The voucher state has changed");
        }
        balanceProjection.applyVoucher(new BalanceProjectionService.VoucherEvent(
                ledgerId, before.periodId(), voucherId, state.version() + 1,
                BalanceProjectionService.EventType.POST, balanceEntries(before.lines(), BigDecimal.ONE),
                balanceScope(ledgerId, before.lines())));
        audit(ledgerId, voucherId, "POST", actorId, null, before, snapshot(ledgerId, voucherId));
        return find(actorId, ledgerId, voucherId);
    }

    @Transactional
    @Override
    public void delete(UUID actorId, UUID ledgerId, UUID voucherId) {
        requireCommandRole(actorId, ledgerId, Set.of(LedgerRole.OWNER, LedgerRole.EDITOR));
        VoucherState state = state(ledgerId, voucherId);
        ensureManual(state);
        deleteVoucher(actorId, ledgerId, voucherId, state, state.version(), null);
    }

    @Transactional
    @Override
    public void deleteGenerated(UUID actorId, UUID ledgerId, UUID voucherId, String sourceType, UUID sourceId,
                                long expectedVersion, String reason) {
        requireCommandRole(actorId, ledgerId, Set.of(LedgerRole.OWNER, LedgerRole.EDITOR));
        VoucherState state = state(ledgerId, voucherId);
        if (!state.generated() || !Objects.equals(sourceType, state.sourceType())
                || !Objects.equals(sourceId, state.sourceId())) {
            throw problem(409, "VOUCHER_SOURCE_MISMATCH", "Voucher source mismatch",
                    "The generated voucher is owned by another process");
        }
        if (state.version() != expectedVersion) {
            throw problem(409, "RESOURCE_VERSION_CONFLICT", "Resource version conflict",
                    "The generated voucher was changed by another request");
        }
        deleteVoucher(actorId, ledgerId, voucherId, state, expectedVersion,
                reason == null || reason.isBlank() ? null : reason.trim());
    }

    private void deleteVoucher(UUID actorId, UUID ledgerId, UUID voucherId, VoucherState state,
                               long expectedVersion, String reason) {
        VoucherSnapshot before = snapshot(ledgerId, voucherId);
        String beforeData = toJson(before);
        String afterData = toJson(VoucherDeletionTombstone.from(before));
        balanceProjection.requireOpenPeriod(ledgerId, before.periodId());
        vouchers.recordRevision(ledgerId, voucherId, vouchers.currentRevision(ledgerId, voucherId) + 1,
                "DELETE", actorId, reason, beforeData, afterData);
        try {
            if (!vouchers.deleteVoucher(ledgerId, voucherId, expectedVersion)) {
                throw problem(409, "VOUCHER_STATE_INVALID", "Invalid voucher state", "The voucher state has changed");
            }
        } catch (DataIntegrityViolationException exception) {
            throw problem(409, "VOUCHER_REFERENCED_BY_BUSINESS_RECORD", "Voucher is still referenced",
                    "The owning business workflow must clear its voucher reference before deletion");
        }
        if ("POSTED".equals(state.status())) {
            balanceProjection.applyVoucher(new BalanceProjectionService.VoucherEvent(
                    ledgerId, before.periodId(), voucherId, state.version() + 1,
                    BalanceProjectionService.EventType.UPDATE, balanceEntries(before.lines(), BigDecimal.ONE.negate()),
                    balanceScope(ledgerId, before.lines())));
        }
        LOGGER.info("Voucher deleted: ledgerId={}, voucherId={}, actorId={}", ledgerId, voucherId, actorId);
    }

    @Transactional(readOnly = true)
    @Override
    public List<VoucherResponses.Revision> listRevisions(UUID actorId, UUID ledgerId, UUID voucherId) {
        requireRole(actorId, ledgerId, Set.of(LedgerRole.OWNER, LedgerRole.EDITOR, LedgerRole.REVIEWER,
                LedgerRole.VIEWER, LedgerRole.AGENT));
        return vouchers.listRevisions(ledgerId, voucherId);
    }

    @Transactional
    @Override
    public VoucherResponses.Voucher restoreRevision(UUID actorId, UUID ledgerId, UUID voucherId, int revision) {
        requireCommandRole(actorId, ledgerId, Set.of(LedgerRole.OWNER, LedgerRole.EDITOR));
        VoucherState state = state(ledgerId, voucherId);
        ensureManual(state);
        String targetData = vouchers.findRevisionData(ledgerId, voucherId, revision).orElseThrow(() ->
                problem(404, "REVISION_NOT_FOUND", "Revision not found",
                        "The requested voucher revision does not exist"));
        VoucherSnapshot target = fromJson(targetData);
        VoucherSnapshot before = snapshot(ledgerId, voucherId);
        ensurePeriodUnchanged(before.periodId(), target.periodId());
        requireOpenPeriods(ledgerId, before.periodId(), target.periodId());
        ledgerContext(ledgerId, target.periodId(), target.voucherDate());
        try {
            vouchers.restoreHeader(ledgerId, voucherId, target.periodId(), target.voucherDate(), "记",
                    resolveVoucherNumber(ledgerId, target.periodId(),
                            "记".equals(target.voucherType()) && target.voucherNumber().matches("[0-9]+")
                                    ? target.voucherNumber() : before.voucherNumber()),
                    target.summary(), target.approvalRequired(), actorId);
        } catch (DataIntegrityViolationException exception) {
            if (String.valueOf(exception.getMostSpecificCause().getMessage()).contains("uk_voucher_business_key")) {
                throw problem(409, "VOUCHER_NUMBER_CONFLICT", "凭证号冲突",
                        "历史凭证号已被其他凭证使用，无法恢复此版本");
            }
            throw exception;
        }
        vouchers.deleteLines(ledgerId, voucherId);
        insertSnapshotLines(ledgerId, voucherId, target.lines());
        if ("POSTED".equals(state.status())) {
            ensurePostable(ledgerId, voucherId, before.lines());
        } else if (!"DRAFT".equals(state.status())) {
            ensureBalancedVoucher(ledgerId, voucherId);
        }
        vouchers.reclassifyAccountingRole(ledgerId, voucherId);
        VoucherSnapshot after = snapshot(ledgerId, voucherId);
        audit(ledgerId, voucherId, "RESTORE_REVISION", actorId, "revision:" + revision, before, after);
        if ("POSTED".equals(state.status())) {
            applyBalanceUpdate(ledgerId, voucherId, state.version() + 1, before, after);
            return find(actorId, ledgerId, voucherId);
        }
        if ("DRAFT".equals(state.status())) {
            return finalizeOnSave(actorId, ledgerId, voucherId, Set.of(LedgerRole.OWNER, LedgerRole.EDITOR),
                    before.lines());
        }
        return find(actorId, ledgerId, voucherId);
    }

    private VoucherState state(UUID ledgerId, UUID voucherId) {
        return vouchers.findState(ledgerId, voucherId, false).orElseThrow(() ->
                problem(404, "VOUCHER_NOT_FOUND", "Voucher not found",
                        "The voucher is not available to this ledger"));
    }

    private VoucherState stateWithVersion(UUID ledgerId, UUID voucherId) {
        return state(ledgerId, voucherId);
    }

    private void ensureManual(VoucherState state) {
        if (state.generated()) {
            throw problem(409, "GENERATED_VOUCHER_MANAGED_BY_SOURCE", "Voucher is managed by a source process",
                    "Generated vouchers can only be changed by their owning asset or settlement workflow");
        }
    }

    private List<BalanceProjectionService.Entry> balanceEntries(List<VoucherLineSnapshot> lines,
                                                                BigDecimal sign) {
        return lines.stream().map(line -> {
            BigDecimal debit = "DEBIT".equals(line.side()) ? line.baseAmount().multiply(sign) : BigDecimal.ZERO;
            BigDecimal credit = "CREDIT".equals(line.side()) ? line.baseAmount().multiply(sign) : BigDecimal.ZERO;
            return new BalanceProjectionService.Entry(line.accountId(), BigDecimal.ZERO, BigDecimal.ZERO,
                    debit, credit);
        }).toList();
    }

    private void applyBalanceUpdate(UUID ledgerId, UUID voucherId, long version,
                                    VoucherSnapshot before, VoucherSnapshot after) {
        if (before.periodId().equals(after.periodId())) {
            balanceProjection.applyVoucher(new BalanceProjectionService.VoucherEvent(
                    ledgerId, after.periodId(), voucherId, version, BalanceProjectionService.EventType.UPDATE,
                    balanceDelta(before.lines(), after.lines()),
                    java.util.stream.Stream.concat(balanceScope(ledgerId, before.lines()).stream(),
                            balanceScope(ledgerId, after.lines()).stream()).distinct().toList()));
            return;
        }
        balanceProjection.applyVoucher(new BalanceProjectionService.VoucherEvent(
                ledgerId, before.periodId(), voucherId, version, BalanceProjectionService.EventType.UPDATE,
                balanceEntries(before.lines(), BigDecimal.ONE.negate()), balanceScope(ledgerId, before.lines())));
        balanceProjection.applyVoucher(new BalanceProjectionService.VoucherEvent(
                ledgerId, after.periodId(), voucherId, version, BalanceProjectionService.EventType.UPDATE,
                balanceEntries(after.lines(), BigDecimal.ONE), balanceScope(ledgerId, after.lines())));
    }

    private List<BalanceProjectionService.ScopeKey> balanceScope(UUID ledgerId, List<VoucherLineSnapshot> lines) {
        return lines.stream().map(line -> {
            UUID combinationId = dimensionCombinations.resolveHistorical(ledgerId,
                    line.dimensions().stream().map(d -> new DimensionCombinationKey.Dimension(
                            d.dimensionTypeId(), d.dimensionValueId())).toList()).orElseThrow(() ->
                    new IllegalStateException("Cannot resolve projection scope combination")).id();
            return new BalanceProjectionService.ScopeKey(line.accountId(), combinationId, line.currency());
        }).distinct().toList();
    }

    private List<BalanceProjectionService.Entry> balanceDelta(List<VoucherLineSnapshot> before,
                                                              List<VoucherLineSnapshot> after) {
        Map<UUID, BigDecimal[]> amounts = new HashMap<>();
        addBalance(amounts, before, BigDecimal.ONE.negate());
        addBalance(amounts, after, BigDecimal.ONE);
        return amounts.entrySet().stream().sorted(Map.Entry.comparingByKey()).map(entry ->
                new BalanceProjectionService.Entry(entry.getKey(), BigDecimal.ZERO, BigDecimal.ZERO,
                        entry.getValue()[0], entry.getValue()[1])).toList();
    }

    private void addBalance(Map<UUID, BigDecimal[]> amounts, List<VoucherLineSnapshot> lines, BigDecimal sign) {
        for (VoucherLineSnapshot line : lines) {
            BigDecimal[] current = amounts.computeIfAbsent(line.accountId(), ignored ->
                    new BigDecimal[]{BigDecimal.ZERO, BigDecimal.ZERO});
            if ("DEBIT".equals(line.side())) {
                current[0] = current[0].add(line.baseAmount().multiply(sign));
            } else {
                current[1] = current[1].add(line.baseAmount().multiply(sign));
            }
        }
    }

    private void requireOpenPeriods(UUID ledgerId, UUID firstPeriodId, UUID secondPeriodId) {
        if (firstPeriodId.equals(secondPeriodId)) {
            balanceProjection.requireOpenPeriod(ledgerId, firstPeriodId);
            return;
        }
        if (firstPeriodId.compareTo(secondPeriodId) < 0) {
            balanceProjection.requireOpenPeriod(ledgerId, firstPeriodId);
            balanceProjection.requireOpenPeriod(ledgerId, secondPeriodId);
        } else {
            balanceProjection.requireOpenPeriod(ledgerId, secondPeriodId);
            balanceProjection.requireOpenPeriod(ledgerId, firstPeriodId);
        }
    }

    private void ensurePeriodUnchanged(UUID persistedPeriodId, UUID requestedPeriodId) {
        if (!persistedPeriodId.equals(requestedPeriodId)) {
            throw problem(422, "VOUCHER_PERIOD_IMMUTABLE", "Voucher period is immutable",
                    "A saved voucher cannot be moved to another accounting period");
        }
    }

    private void changeStatus(UUID ledgerId, UUID voucherId, String expected, String next, UUID actorId) {
        if (!vouchers.changeStatus(ledgerId, voucherId, expected, next, actorId)) {
            throw problem(409, "VOUCHER_STATE_INVALID", "Invalid voucher state", "The voucher state has changed");
        }
    }

    private void approval(UUID ledgerId, UUID voucherId, String action, String comment, UUID actorId) {
        vouchers.recordApproval(ledgerId, voucherId, action, comment, actorId);
    }

    private void ensureComment(String comment) {
        if (comment == null || comment.isBlank()) {
            throw problem(422, "APPROVAL_COMMENT_REQUIRED", "Approval comment is required",
                    "A comment is required for approval actions");
        }
    }

    private void audit(UUID ledgerId, UUID voucherId, String action, UUID actorId, String reason,
                       VoucherSnapshot before, VoucherSnapshot after) {
        vouchers.recordRevision(ledgerId, voucherId, vouchers.currentRevision(ledgerId, voucherId), action,
                actorId, reason, toJson(before), toJson(after));
    }

    private VoucherSnapshot snapshot(UUID ledgerId, UUID voucherId) {
        VoucherResponses.Voucher voucher = vouchers.find(ledgerId, voucherId, true).orElseThrow(() ->
                problem(404, "VOUCHER_NOT_FOUND", "Voucher not found",
                        "The voucher is not available to this ledger"));
        return new VoucherSnapshot(voucher.id(), voucher.ledgerId(), voucher.periodId(), voucher.voucherDate(), voucher.voucherType(),
                voucher.voucherNumber(), voucher.summary(), voucher.status(), voucher.approvalRequired(),
                voucher.version(), voucher.sourceType(), voucher.sourceId(),
                voucher.lines().stream().map(VoucherLineSnapshot::from).toList());
    }

    private void insertSnapshotLines(UUID ledgerId, UUID voucherId, List<VoucherLineSnapshot> lines) {
        int lineNo = 1;
        for (VoucherLineSnapshot line : lines) {
            List<VoucherRequests.Dimension> dimensions = line.dimensions().stream()
                    .map(dimension -> new VoucherRequests.Dimension(
                            dimension.dimensionTypeId(), dimension.dimensionValueId()))
                    .toList();
            DimensionCombinationStore.Resolved combination = dimensionCombinations.resolveHistorical(
                    ledgerId, combinationDimensions(dimensions)).orElseThrow(() ->
                    problem(422, "INVALID_DIMENSION_VALUE", "Invalid dimension value",
                            "The historical dimension value is no longer available to this ledger"));
            UUID lineId = UUID.randomUUID();
            vouchers.createLine(lineId, ledgerId, voucherId, lineNo++, line.accountId(), line.side(),
                    line.currency(), line.originalAmount(), line.exchangeRate(), line.baseAmount(), line.summary(),
                    line.cashFlowItemId(), line.quantity(), line.unitPrice(), combination.id());
            vouchers.createLineDimensions(lineId, ledgerId, dimensions);
        }
    }

    private List<DimensionCombinationKey.Dimension> combinationDimensions(
            List<VoucherRequests.Dimension> dimensions) {
        return dimensions.stream().map(dimension -> new DimensionCombinationKey.Dimension(
                dimension.dimensionTypeId(), dimension.dimensionValueId())).toList();
    }

    private String toJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw problem(500, "VOUCHER_SNAPSHOT_FAILED", "Voucher snapshot failed",
                    "The voucher revision could not be serialized");
        }
    }

    private VoucherSnapshot fromJson(String json) {
        try {
            return objectMapper.readValue(json, VoucherSnapshot.class);
        } catch (JsonProcessingException exception) {
            throw problem(422, "REVISION_NOT_RESTORABLE", "Revision cannot be restored",
                    "The requested revision does not contain a complete voucher snapshot");
        }
    }

    private BigDecimal total(UUID ledgerId, UUID voucherId, String side) {
        return vouchers.total(ledgerId, voucherId, side);
    }

    private LedgerContext ledgerContext(UUID ledgerId, UUID periodId, LocalDate voucherDate) {
        LedgerContext context = vouchers.findLedgerContext(ledgerId, periodId).orElseThrow(() ->
                problem(422, "INVALID_VOUCHER_PERIOD", "Invalid voucher period",
                        "The period must belong to this ledger"));
        if (!"OPEN".equals(context.status()) || voucherDate.isBefore(context.startDate())
                || voucherDate.isAfter(context.endDate())) {
            throw problem(422, "INVALID_VOUCHER_PERIOD", "Invalid voucher period",
                    "The voucher date must be inside an open period");
        }
        return context;
    }

    private LedgerContext createLedgerContext(UUID ledgerId, UUID requestedPeriodId, LocalDate voucherDate) {
        List<LedgerContext> matches = vouchers.findLedgerContextsByDate(ledgerId, voucherDate);
        if (matches.isEmpty()) {
            throw problem(422, "VOUCHER_PERIOD_NOT_FOUND", "Voucher period not found",
                    "No accounting period contains the voucher date");
        }
        if (matches.size() > 1) {
            throw problem(409, "ACCOUNTING_PERIOD_DATE_OVERLAP", "Accounting period configuration conflict",
                    "More than one accounting period contains the voucher date");
        }
        LedgerContext context = matches.getFirst();
        if (requestedPeriodId != null && !requestedPeriodId.equals(context.periodId())) {
            throw problem(422, "VOUCHER_PERIOD_DATE_MISMATCH", "Voucher period does not match date",
                    "The supplied period does not contain the voucher date");
        }
        balanceProjection.requireOpenPeriod(ledgerId, context.periodId());
        return context;
    }

    private void ensureAccount(UUID ledgerId, UUID accountId) {
        if (!vouchers.activeAccountExists(ledgerId, accountId)) {
            throw problem(422, "INVALID_VOUCHER_ACCOUNT", "Invalid voucher account",
                    "The account must be an active leaf in this ledger");
        }
    }

    /**
     * Centralized posting invariant for every path that writes or transitions into {@code POSTED}:
     * debit/credit balance, active leaf accounts, quantity accounting, required/active dimensions
     * (preserving unchanged historical inactive bindings on the original line), and statutory
     * cash-flow classification.
     */
    private void ensurePostable(UUID ledgerId, UUID voucherId, List<VoucherLineSnapshot> previousLines) {
        ensureBalancedVoucher(ledgerId, voucherId);
        ensureControlsComplete(ledgerId, voucherId, previousLines);
        requireCashFlowClassification(ledgerId, voucherId);
    }

    private void ensureControlsComplete(UUID ledgerId, UUID voucherId, List<VoucherLineSnapshot> previousLines) {
        Set<String> preservedHistoricalBindings = previousLines.stream()
                .flatMap(line -> line.dimensions().stream().map(dimension ->
                        line.lineNo() + ":" + line.accountId() + ":"
                                + dimension.dimensionTypeId() + ":" + dimension.dimensionValueId()))
                .collect(java.util.stream.Collectors.toSet());
        if (!vouchers.controlsComplete(ledgerId, voucherId, preservedHistoricalBindings)) {
            throw problem(422, "VOUCHER_CONTROL_INCOMPLETE", "Voucher controls are incomplete",
                    "Complete required cash flow, quantity, and account dimensions before validation");
        }
    }

    /**
     * 法定现金流量表分类约束：SME 账套中，含外部现金收支的凭证在离开 DRAFT 前，
     * 每条现金行必须引用当前已发布 CASH_FLOW 公式所接收的详细现金流项目。纯现金
     * 账户之间的内部划转（整张凭证只有现金行）豁免；复合凭证中所有现金行按外部
     * 现金行处理。
     */
    private void requireCashFlowClassification(UUID ledgerId, UUID voucherId) {
        CashFlowClassificationReader.Contract contract = cashFlowPolicy.contract(ledgerId);
        if (!contract.required() || contract.cashAccountLeafIds().isEmpty()) {
            return;
        }
        List<VoucherResponses.Line> lines = vouchers.lines(ledgerId, voucherId);
        List<VoucherResponses.Line> cashLines = lines.stream()
                .filter(line -> contract.cashAccountLeafIds().contains(line.accountId()))
                .toList();
        if (cashLines.isEmpty()) {
            return;
        }
        boolean hasNonCashLine = lines.stream()
                .anyMatch(line -> !contract.cashAccountLeafIds().contains(line.accountId()));
        if (!hasNonCashLine) {
            // 库存现金、银行存款、其他货币资金之间的内部划转。
            return;
        }
        Set<String> reportableCodes = contract.reportableItemCodes();
        for (VoucherResponses.Line line : cashLines) {
            if (line.cashFlowItemId() == null) {
                throw problem(422, "CASH_FLOW_CLASSIFICATION_REQUIRED", "现金流项目未分类",
                        "第 " + line.lineNo() + " 行的现金收支必须选择详细的现金流项目");
            }
            CashFlowClassificationReader.CashFlowItemState item =
                    contract.itemsById().get(line.cashFlowItemId());
            if (item == null || !item.active()) {
                throw problem(422, "CASH_FLOW_ITEM_NOT_REPORTABLE", "现金流项目不可用",
                        "第 " + line.lineNo() + " 行使用的现金流项目已停用");
            }
            String code = item.code();
            if (code == null || !reportableCodes.contains(code)) {
                throw problem(422, "CASH_FLOW_ITEM_NOT_REPORTABLE", "现金流项目不可用",
                        "第 " + line.lineNo() + " 行使用的现金流项目不在当前报表公式中"
                                + (code == null ? "" : "：" + code));
            }
        }
    }

    private void requireCommandRole(UUID actorId, UUID ledgerId, Set<LedgerRole> roles) {
        requireRole(actorId, ledgerId, roles);
        vouchers.lockLedger(ledgerId);
        requireRole(actorId, ledgerId, roles);
    }

    private void requireRole(UUID actorId, UUID ledgerId, Set<LedgerRole> roles) {
        if (!roles.contains(ledgerAccess.requireMembership(actorId, ledgerId))) {
            throw problem(403, "INSUFFICIENT_LEDGER_ROLE", "Insufficient ledger role",
                    "The current user cannot perform this operation");
        }
    }

    private BigDecimal amount(BigDecimal value) {
        return value.setScale(4, RoundingMode.HALF_UP);
    }

    private BigDecimal rate(BigDecimal value) {
        return value.setScale(8, RoundingMode.HALF_UP);
    }

    private ApiProblemException problem(int status, String code, String title, String detail) {
        return new ApiProblemException(status, code, title, detail, false);
    }

    private record InsertedLines(
            List<VoucherRepository.LineInsert> lineInserts,
            List<VoucherLineSnapshot> snapshotLines) {
    }

    private record BatchLookupCache(
            Map<UUID, VoucherRepository.AccountControls> controlsByAccount,
            Set<UUID> activeAccounts,
            Set<UUID> activeCashFlowItems,
            Set<String> activeDimensionBindings,
            Map<String, DimensionCombinationStore.Resolved> combinations,
            CashFlowClassificationReader.Contract cashFlowContract,
            UUID profitAccountId,
            Map<LocalDate, LedgerContext> contextsByDate,
            Set<UUID> lockedOpenPeriods) {
    }

    private record VoucherSnapshot(UUID id, UUID ledgerId, UUID periodId, LocalDate voucherDate,
                                   String voucherType, String voucherNumber, String summary, String status,
                                   boolean approvalRequired, long version, String sourceType, UUID sourceId,
                                   List<VoucherLineSnapshot> lines) {
        private VoucherSnapshot withStatusAndVersion(String nextStatus, long nextVersion) {
            return new VoucherSnapshot(id, ledgerId, periodId, voucherDate, voucherType, voucherNumber,
                    summary, nextStatus, approvalRequired, nextVersion, sourceType, sourceId, lines);
        }

        private VoucherResponses.Voucher toResponse() {
            return new VoucherResponses.Voucher(id, ledgerId, periodId, voucherDate, voucherType, voucherNumber,
                    summary, status, approvalRequired, version,
                    lines.stream().map(VoucherLineSnapshot::toResponse).toList(), sourceType, sourceId);
        }
    }

    private record VoucherDeletionTombstone(boolean deleted, UUID id, UUID ledgerId, String status,
                                             String previousStatus, long version, String sourceType, UUID sourceId) {
        private static VoucherDeletionTombstone from(VoucherSnapshot snapshot) {
            return new VoucherDeletionTombstone(true, snapshot.id(), snapshot.ledgerId(), "DELETED",
                    snapshot.status(), snapshot.version(), snapshot.sourceType(), snapshot.sourceId());
        }
    }

    private record VoucherLineSnapshot(UUID id, int lineNo, UUID accountId, String side, String currency,
                                       BigDecimal originalAmount, BigDecimal exchangeRate, BigDecimal baseAmount,
                                       String summary, UUID cashFlowItemId, BigDecimal quantity,
                                       BigDecimal unitPrice, List<VoucherResponses.Dimension> dimensions) {
        private static VoucherLineSnapshot from(VoucherResponses.Line line) {
            return new VoucherLineSnapshot(line.id(), line.lineNo(), line.accountId(), line.side(), line.currency(),
                    line.originalAmount(), line.exchangeRate(), line.baseAmount(), line.summary(),
                    line.cashFlowItemId(), line.quantity(), line.unitPrice(), line.dimensions());
        }

        private VoucherResponses.Line toResponse() {
            return new VoucherResponses.Line(id, lineNo, accountId, side, currency, originalAmount, exchangeRate,
                    baseAmount, summary, cashFlowItemId, quantity, unitPrice, dimensions);
        }
    }
}
