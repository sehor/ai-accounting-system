package com.example.accounting.ledger.internal.application;

import com.example.accounting.ledger.LedgerRequests;
import com.example.accounting.ledger.LedgerResponses;
import com.example.accounting.ledger.PeriodCloseGuard;
import com.example.accounting.ledger.internal.port.LedgerRepository;
import com.example.accounting.shared.balance.BalanceProjectionService;
import com.example.accounting.shared.web.ApiProblemException;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Period mutations after the facade's owner checks and ledger lock; guards remain lazily resolved. */
@Component
public class LedgerPeriodCommands {
    private final LedgerRepository ledgers;
    private final ObjectProvider<PeriodCloseGuard> periodCloseGuard;
    private final BalanceProjectionService balanceProjection;

    public LedgerPeriodCommands(LedgerRepository ledgers, ObjectProvider<PeriodCloseGuard> periodCloseGuard,
                                BalanceProjectionService balanceProjection) {
        this.ledgers = ledgers;
        this.periodCloseGuard = periodCloseGuard;
        this.balanceProjection = balanceProjection;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public List<LedgerResponses.Period> extendPeriods(UUID actorId, UUID ledgerId, LedgerRequests.PeriodExtension request) {
        YearMonth target;
        try {
            if (request == null || request.targetMonth() == null || !request.targetMonth().matches("[0-9]{4}-(0[1-9]|1[0-2])")) {
                throw new IllegalArgumentException();
            }
            target = YearMonth.parse(request.targetMonth());
            if (target.getYear() < 1) throw new IllegalArgumentException();
        } catch (RuntimeException e) {
            throw problem(422, "PERIOD_TARGET_INVALID", "Invalid target month", "请输入 YYYY-MM 格式的目标月份");
        }
        List<LedgerResponses.Period> periods = ledgers.listPeriods(ledgerId);
        if (periods.isEmpty()) throw problem(409, "PERIOD_CHAIN_INVALID", "Period chain invalid", "账套缺少起始期间，请先核对数据");
        YearMonth expected = YearMonth.from(ledgers.findLedger(ledgerId).orElseThrow().startDate());
        for (var period : periods) {
            if (!period.periodCode().equals(expected.toString()) || !period.startDate().equals(expected.atDay(1))
                    || !period.endDate().equals(expected.atEndOfMonth())) {
                throw problem(409, "PERIOD_CHAIN_INVALID", "Period chain invalid", "已有期间存在间隙、重叠或日期异常，请先核对");
            }
            expected = expected.plusMonths(1);
        }
        if (target.isBefore(YearMonth.from(periods.get(0).startDate()))) {
            throw problem(422, "PERIOD_TARGET_INVALID", "Invalid target month", "不能向账套起始月份之前扩展");
        }
        if (target.isBefore(expected)) return periods;
        if (java.time.temporal.ChronoUnit.MONTHS.between(expected, target) >= 120) {
            throw problem(422, "PERIOD_EXTENSION_TOO_LARGE", "Too many periods", "单次最多追加 120 个月");
        }
        if (!ledgers.periodChainReady(ledgerId)) {
            throw problem(409, "PERIOD_PROJECTION_NOT_READY", "Projection not ready", "前期余额投影未完成或重建中，请恢复后重试");
        }
        UUID previousId = periods.get(periods.size()-1).id();
        for (YearMonth month = expected; !month.isAfter(target); month = month.plusMonths(1)) {
            ledgers.createPeriod(ledgerId, month.toString(), month.atDay(1), month.atEndOfMonth());
            UUID nextId = ledgers.findPeriodId(ledgerId, month.toString()).orElseThrow();
            ledgers.carryForwardDimensions(ledgerId, previousId, nextId);
            ledgers.recordPeriodAction(ledgerId, nextId, "APPEND", "Append through " + target, actorId);
            previousId = nextId;
        }
        return ledgers.listPeriods(ledgerId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public LedgerResponses.Period closePeriod(UUID actorId, UUID ledgerId, UUID periodId,
                                              LedgerRequests.PeriodAction request) {
        return changePeriod(actorId, ledgerId, periodId, request, "OPEN", "CLOSED", "CLOSE");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public LedgerResponses.Period reopenPeriod(UUID actorId, UUID ledgerId, UUID periodId,
                                               LedgerRequests.PeriodAction request) {
        return changePeriod(actorId, ledgerId, periodId, request, "CLOSED", "OPEN", "REOPEN");
    }

    private LedgerResponses.Period changePeriod(
            UUID actorId, UUID ledgerId, UUID periodId, LedgerRequests.PeriodAction request,
            String expectedStatus, String nextStatus, String action) {
        LedgerResponses.Period period = ledgers.findPeriod(ledgerId, periodId).orElseThrow(() ->
                problem(404, "PERIOD_NOT_FOUND", "Period not found",
                        "The period is not available to this ledger"));
        if (!expectedStatus.equals(period.status())) {
            throw problem(409, "PERIOD_STATE_INVALID", "Invalid period state",
                    "The period must be " + expectedStatus + " before it can be changed");
        }
        String reason = request.reason() == null ? "" : request.reason().trim();
        if (reason.isEmpty()) {
            throw problem(422, "PERIOD_REASON_REQUIRED", "Reason is required",
                    "A reason is required for period changes");
        }
        if ("CLOSED".equals(nextStatus)) {
            List<LedgerResponses.Period> periods = ledgers.listPeriods(ledgerId);
            int index = java.util.stream.IntStream.range(0, periods.size())
                    .filter(i -> periods.get(i).id().equals(periodId)).findFirst().orElse(-1);
            if (index > 0 && !"CLOSED".equals(periods.get(index - 1).status())) {
                throw problem(409, "PERIOD_ORDER_INVALID", "Period order is invalid",
                        "Close the previous accounting period first");
            }
            balanceProjection.requireReadyForClose(ledgerId, periodId);
            List<String> blockers = periodCloseGuard.orderedStream()
                    .flatMap(guard -> guard.blockers(actorId, ledgerId, periodId).stream())
                    .distinct().toList();
            if (!blockers.isEmpty()) {
                String first = blockers.get(0);
                int separator = first.indexOf(':');
                String code = separator > 0 && first.substring(0, separator).matches("[A-Z0-9_]+")
                        ? first.substring(0, separator) : "FIXED_ASSET_PERIOD_INCOMPLETE";
                String detail = blockers.stream().map(value -> {
                    int split = value.indexOf(':');
                    return split > 0 ? value.substring(split + 1).trim() : value;
                }).collect(java.util.stream.Collectors.joining("; "));
                throw problem(409, code, "Period close is blocked", detail);
            }
        } else if ("OPEN".equals(nextStatus)) {
            List<LedgerResponses.Period> periods = ledgers.listPeriods(ledgerId);
            int index = java.util.stream.IntStream.range(0, periods.size())
                    .filter(i -> periods.get(i).id().equals(periodId)).findFirst().orElse(-1);
            boolean laterClosed = index >= 0 && periods.stream().skip(index + 1)
                    .anyMatch(candidate -> "CLOSED".equals(candidate.status()));
            if (laterClosed) {
                throw problem(409, "PERIOD_ORDER_INVALID", "Period order is invalid",
                        "Reopen the latest closed period first");
            }
        }
        ledgers.updatePeriodStatus(ledgerId, periodId, nextStatus);
        if ("CLOSED".equals(nextStatus)) {
            balanceProjection.markFinalized(ledgerId, periodId);
        } else if ("OPEN".equals(nextStatus)) {
            balanceProjection.markReopened(ledgerId, periodId);
        }
        ledgers.recordPeriodAction(ledgerId, periodId, action, reason, actorId);
        return new LedgerResponses.Period(period.id(), period.ledgerId(), period.periodCode(), period.startDate(),
                period.endDate(), nextStatus, period.hasVouchers());
    }

    private ApiProblemException problem(int status, String code, String title, String detail) {
        return new ApiProblemException(status, code, title, detail, false);
    }

}
