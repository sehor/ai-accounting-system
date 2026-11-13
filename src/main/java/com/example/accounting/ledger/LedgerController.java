package com.example.accounting.ledger;

import com.example.accounting.identity.CurrentUserResolver;
import com.example.accounting.identity.UserResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import static com.example.accounting.ledger.LedgerResponses.Ledger;
import static com.example.accounting.ledger.LedgerResponses.Member;

@RestController
@RequestMapping("/v1/ledgers")
public class LedgerController {

    private final CurrentUserResolver currentUserResolver;
    private final LedgerService ledgerService;

    public LedgerController(CurrentUserResolver currentUserResolver, LedgerService ledgerService) {
        this.currentUserResolver = currentUserResolver;
        this.ledgerService = ledgerService;
    }

    @GetMapping
    public List<Ledger> list(HttpServletRequest request) {
        return ledgerService.list(user(request));
    }

    @PostMapping("/{ledgerId}/periods:extend")
    public List<LedgerResponses.Period> extendPeriods(HttpServletRequest request, @PathVariable UUID ledgerId,
            @Valid @RequestBody LedgerRequests.PeriodExtension body) {
        return ledgerService.extendPeriods(user(request), ledgerId, body);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Ledger create(HttpServletRequest request, @Valid @RequestBody LedgerRequests.Create body) {
        return ledgerService.create(currentUserResolver.resolveUser(request), body);
    }

    @GetMapping("/{ledgerId}")
    public Ledger get(HttpServletRequest request, @PathVariable UUID ledgerId) {
        return ledgerService.findLedger(user(request), ledgerId);
    }

    @PatchMapping("/{ledgerId}")
    public Ledger update(HttpServletRequest request, @PathVariable UUID ledgerId,
                         @Valid @RequestBody LedgerRequests.Rename body) {
        return ledgerService.renameLedger(user(request), ledgerId, body);
    }

    @GetMapping("/{ledgerId}/role")
    public Map<String, String> role(HttpServletRequest request, @PathVariable UUID ledgerId) {
        return Map.of("role", ledgerService.role(user(request), ledgerId).name());
    }

    @GetMapping("/{ledgerId}/members")
    public List<Member> listMembers(HttpServletRequest request, @PathVariable UUID ledgerId) {
        return ledgerService.listMembers(user(request), ledgerId);
    }

    @GetMapping("/{ledgerId}/member-candidates")
    public List<UserResponse> findMemberCandidates(HttpServletRequest request, @PathVariable UUID ledgerId,
                                                   @RequestParam String email) {
        return ledgerService.findMemberCandidates(user(request), ledgerId, email);
    }

    @GetMapping("/{ledgerId}/accounts")
    public List<LedgerResponses.Account> listAccounts(HttpServletRequest request, @PathVariable UUID ledgerId) {
        return ledgerService.listAccounts(user(request), ledgerId);
    }

    @GetMapping("/{ledgerId}/accounts/search")
    public List<LedgerResponses.AccountSearchResult> searchAccounts(
            HttpServletRequest request,
            @PathVariable UUID ledgerId,
            @RequestParam String query,
            @RequestParam(defaultValue = "FUZZY") LedgerRequests.AccountMatchMode matchMode,
            @RequestParam(defaultValue = "20") Integer limit) {
        return ledgerService.searchAccounts(user(request), ledgerId, query, matchMode, limit);
    }

    @GetMapping("/{ledgerId}/accounts/{accountId}")
    public LedgerResponses.Account getAccount(HttpServletRequest request, @PathVariable UUID ledgerId,
                                               @PathVariable UUID accountId) {
        return ledgerService.findAccount(user(request), ledgerId, accountId);
    }

    @PostMapping("/{ledgerId}/accounts")
    @ResponseStatus(HttpStatus.CREATED)
    public LedgerResponses.Account createAccount(HttpServletRequest request, @PathVariable UUID ledgerId,
                                                  @Valid @RequestBody LedgerRequests.AccountCreate body) {
        return ledgerService.createAccount(user(request), ledgerId, body);
    }

    @PatchMapping("/{ledgerId}/accounts/{accountId}")
    public LedgerResponses.Account updateAccount(HttpServletRequest request, @PathVariable UUID ledgerId,
                                                  @PathVariable UUID accountId,
                                                  @Valid @RequestBody LedgerRequests.AccountPatch body) {
        return ledgerService.updateAccount(user(request), ledgerId, accountId, body);
    }

    @DeleteMapping("/{ledgerId}/accounts/{accountId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteAccount(HttpServletRequest request, @PathVariable UUID ledgerId,
                              @PathVariable UUID accountId, @RequestParam long expectedVersion) {
        ledgerService.deleteAccount(user(request), ledgerId, accountId, expectedVersion);
    }

    @GetMapping("/{ledgerId}/accounts/{accountId}/next-child-code")
    public LedgerResponses.NextAccountCodeResponse nextChildAccountCode(
            HttpServletRequest request,
            @PathVariable UUID ledgerId,
            @PathVariable UUID accountId) {
        String code = ledgerService.nextChildAccountCode(user(request), ledgerId, accountId);
        return new LedgerResponses.NextAccountCodeResponse(code);
    }

    @GetMapping("/{ledgerId}/account-code-rule")
    public AccountCodeRule getAccountCodeRule(HttpServletRequest request, @PathVariable UUID ledgerId) {
        return ledgerService.getAccountCodeRule(user(request), ledgerId);
    }

    @PutMapping("/{ledgerId}/account-code-rule")
    public AccountCodeRule updateAccountCodeRule(HttpServletRequest request, @PathVariable UUID ledgerId,
                                                  @Valid @RequestBody LedgerRequests.AccountCodeRuleUpdate body) {
        return ledgerService.updateAccountCodeRule(user(request), ledgerId, body);
    }

    @GetMapping("/{ledgerId}/cash-flow-items")
    public List<LedgerResponses.CashFlowItem> listCashFlowItems(
            HttpServletRequest request, @PathVariable UUID ledgerId) {
        return ledgerService.listCashFlowItems(user(request), ledgerId);
    }

    @GetMapping("/{ledgerId}/periods")
    public List<LedgerResponses.Period> listPeriods(HttpServletRequest request, @PathVariable UUID ledgerId) {
        return ledgerService.listPeriods(user(request), ledgerId);
    }

    @PostMapping("/{ledgerId}/periods/{periodId}:close")
    public LedgerResponses.Period closePeriod(HttpServletRequest request, @PathVariable UUID ledgerId,
                                               @PathVariable UUID periodId,
                                               @Valid @RequestBody LedgerRequests.PeriodAction body) {
        return ledgerService.closePeriod(user(request), ledgerId, periodId, body);
    }

    @PostMapping("/{ledgerId}/periods/{periodId}:reopen")
    public LedgerResponses.Period reopenPeriod(HttpServletRequest request, @PathVariable UUID ledgerId,
                                                @PathVariable UUID periodId,
                                                @Valid @RequestBody LedgerRequests.PeriodAction body) {
        return ledgerService.reopenPeriod(user(request), ledgerId, periodId, body);
    }

    @GetMapping("/{ledgerId}/dimension-types")
    public List<LedgerResponses.DimensionType> listDimensionTypes(HttpServletRequest request,
                                                                    @PathVariable UUID ledgerId) {
        return ledgerService.listDimensionTypes(user(request), ledgerId);
    }

    @PostMapping("/{ledgerId}/dimension-types")
    @ResponseStatus(HttpStatus.CREATED)
    public LedgerResponses.DimensionType createDimensionType(HttpServletRequest request,
                                                              @PathVariable UUID ledgerId,
                                                              @Valid @RequestBody LedgerRequests.DimensionTypeCreate body) {
        return ledgerService.createDimensionType(user(request), ledgerId, body);
    }

    @PatchMapping("/{ledgerId}/dimension-types/{typeId}")
    public LedgerResponses.DimensionType updateDimensionType(
            HttpServletRequest request, @PathVariable UUID ledgerId, @PathVariable UUID typeId,
            @Valid @RequestBody LedgerRequests.DimensionTypePatch body) {
        return ledgerService.updateDimensionType(user(request), ledgerId, typeId, body);
    }

    @GetMapping("/{ledgerId}/dimension-types/{typeId}/values")
    public List<LedgerResponses.DimensionValue> listDimensionValues(HttpServletRequest request,
                                                                      @PathVariable UUID ledgerId,
                                                                      @PathVariable UUID typeId) {
        return ledgerService.listDimensionValues(user(request), ledgerId, typeId);
    }

    @PostMapping("/{ledgerId}/dimension-values:batch")
    public LedgerResponses.DimensionValuesBatch listDimensionValues(
            HttpServletRequest request, @PathVariable UUID ledgerId,
            @Valid @RequestBody LedgerRequests.DimensionValuesBatch body) {
        return ledgerService.listDimensionValues(user(request), ledgerId, body);
    }

    @PostMapping("/{ledgerId}/dimension-types/{typeId}/values")
    @ResponseStatus(HttpStatus.CREATED)
    public LedgerResponses.DimensionValue createDimensionValue(HttpServletRequest request,
                                                                @PathVariable UUID ledgerId,
                                                                @PathVariable UUID typeId,
                                                                @Valid @RequestBody LedgerRequests.DimensionValueCreate body) {
        return ledgerService.createDimensionValue(user(request), ledgerId, typeId, body);
    }

    @PatchMapping("/{ledgerId}/dimension-types/{typeId}/values/{valueId}")
    public LedgerResponses.DimensionValue updateDimensionValue(
            HttpServletRequest request, @PathVariable UUID ledgerId, @PathVariable UUID typeId,
            @PathVariable UUID valueId, @Valid @RequestBody LedgerRequests.DimensionValuePatch body) {
        return ledgerService.updateDimensionValue(user(request), ledgerId, typeId, valueId, body);
    }

    @GetMapping("/{ledgerId}/opening-balances")
    public List<LedgerResponses.OpeningBalance> listOpeningBalances(HttpServletRequest request,
                                                                      @PathVariable UUID ledgerId) {
        return ledgerService.listOpeningBalances(user(request), ledgerId);
    }

    @PutMapping("/{ledgerId}/opening-balances")
    public List<LedgerResponses.OpeningBalance> replaceOpeningBalances(HttpServletRequest request,
                                                                         @PathVariable UUID ledgerId,
                                                                         @Valid @RequestBody LedgerRequests.OpeningBalances body) {
        return ledgerService.replaceOpeningBalances(user(request), ledgerId, body.lines(), body.reason());
    }

    @PostMapping(value = "/{ledgerId}/opening-balances:import-csv", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public List<LedgerResponses.OpeningBalance> importOpeningBalances(HttpServletRequest request,
                                                                        @PathVariable UUID ledgerId,
                                                                        @RequestPart("file") MultipartFile file,
                                                                        @RequestPart(value = "reason", required = false) String reason)
            throws java.io.IOException {
        return ledgerService.importOpeningBalances(user(request), ledgerId, file.getInputStream(), reason);
    }

    @PostMapping("/{ledgerId}/opening-balances:confirm")
    public java.util.Map<String, Integer> confirmOpeningBalances(HttpServletRequest request,
                                                                  @PathVariable UUID ledgerId,
                                                                  @org.springframework.web.bind.annotation.RequestParam(
                                                                          required = false) String reason) {
        return java.util.Map.of("confirmedCount",
                ledgerService.confirmOpeningBalances(user(request), ledgerId, reason));
    }

    @PostMapping("/{ledgerId}/members")
    @ResponseStatus(HttpStatus.CREATED)
    public Member addMember(HttpServletRequest request, @PathVariable UUID ledgerId,
                            @Valid @RequestBody LedgerRequests.AddMember body) {
        return ledgerService.addMember(user(request), ledgerId, body);
    }

    @PatchMapping("/{ledgerId}/members/{userId}")
    public Member updateMember(HttpServletRequest request, @PathVariable UUID ledgerId, @PathVariable UUID userId,
                               @Valid @RequestBody LedgerRequests.UpdateMember body) {
        return ledgerService.updateMember(user(request), ledgerId, userId, body);
    }

    @DeleteMapping("/{ledgerId}/members/{userId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeMember(HttpServletRequest request, @PathVariable UUID ledgerId, @PathVariable UUID userId) {
        ledgerService.removeMember(user(request), ledgerId, userId);
    }

    private UUID user(HttpServletRequest request) {
        return currentUserResolver.resolve(request);
    }
}
