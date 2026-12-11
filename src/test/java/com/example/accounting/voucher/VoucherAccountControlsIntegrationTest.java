package com.example.accounting.voucher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.accounting.identity.CurrentUserResolver;
import com.example.accounting.ledger.LedgerRequests;
import com.example.accounting.ledger.LedgerResponses;
import com.example.accounting.ledger.LedgerService;
import com.example.accounting.shared.web.ApiProblemException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(properties = "accounting.balance.worker-enabled=false")
class VoucherAccountControlsIntegrationTest {

    @Autowired
    private LedgerService ledgers;

    @Autowired
    private VoucherService vouchers;

    @Autowired
    private GeneratedVoucherCommandService generatedVouchers;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void requiresCompleteControlsBeforeSavingAndPosting() {
        UUID owner = UUID.randomUUID();
        UUID ledgerId = ledgers.create(user(owner), new LedgerRequests.Create(
                "voucher-controls", "SME", "2011-17", "CNY",
                LocalDate.of(2026, 1, 1), false)).id();
        LedgerResponses.DimensionType customer = ledgers.listDimensionTypes(owner, ledgerId).stream()
                .filter(type -> type.code().equals("CUSTOMER")).findFirst().orElseThrow();
        LedgerResponses.DimensionValue customerValue = ledgers.createDimensionValue(
                owner, ledgerId, customer.id(),
                new LedgerRequests.DimensionValueCreate("C001", "测试客户"));
        LedgerResponses.CashFlowItem cashFlow = ledgers.listCashFlowItems(owner, ledgerId).getFirst();
        LedgerResponses.Account controlled = ledgers.createAccount(owner, ledgerId,
                new LedgerRequests.AccountCreate(
                        "1410", "受控资产", "ASSET.ACCOUNTS_RECEIVABLE", "CURRENT_ASSET", "DEBIT", null,
                        true, cashFlow.id(), true, "件",
                        List.of(new LedgerRequests.DimensionRequirement(customer.id(), true))));
        LedgerResponses.Account cash = ledgers.listAccounts(owner, ledgerId).stream()
                .filter(account -> account.code().equals("1001")).findFirst().orElseThrow();
        UUID periodId = ledgers.listPeriods(owner, ledgerId).getFirst().id();

        assertThatThrownBy(() -> vouchers.create(owner, ledgerId, new VoucherRequests.Create(
                periodId, LocalDate.of(2026, 1, 10), "记", UUID.randomUUID().toString().substring(0, 8),
                "受控凭证", List.of(
                line(controlled.id(), "DEBIT", "20"),
                cashLine(cash.id(), "CREDIT", "20", cashFlow.id())))))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        exception -> assertThat(exception.code()).isEqualTo("VOUCHER_CONTROL_INCOMPLETE"));

        VoucherRequests.Line controlledLine = new VoucherRequests.Line(
                controlled.id(), "DEBIT", "CNY", new BigDecimal("20"), BigDecimal.ONE,
                "受控行", null, new BigDecimal("2"), new BigDecimal("10"),
                List.of(new VoucherRequests.Dimension(customer.id(), customerValue.id())));
        VoucherResponses.Voucher posted = vouchers.create(owner, ledgerId, new VoucherRequests.Create(
                periodId, LocalDate.of(2026, 1, 10), "记", UUID.randomUUID().toString().substring(0, 8),
                "完整控制项", List.of(controlledLine, cashLine(cash.id(), "CREDIT", "20", cashFlow.id()))));

        assertThat(posted.status()).isEqualTo("POSTED");
        VoucherResponses.Line saved = posted.lines().getFirst();
        assertThat(saved.cashFlowItemId()).isEqualTo(cashFlow.id());
        assertThat(saved.quantity()).isEqualByComparingTo("2");
        assertThat(saved.unitPrice()).isEqualByComparingTo("10");
        assertThat(saved.dimensions()).containsExactly(
                new VoucherResponses.Dimension(customer.id(), customerValue.id()));
        UUID combinationId = jdbc.queryForObject(
                "select dimension_combination_id from voucher_line where ledger_id = ? and id = ?",
                UUID.class, ledgerId, saved.id());
        assertThat(combinationId).isNotNull();
        assertThat(jdbc.queryForObject("""
                select count(*) from dimension_combination_member
                where ledger_id = ? and combination_id = ?
                """, Integer.class, ledgerId, combinationId)).isEqualTo(1);
    }

    @Test
    void preservesAnUnchangedInactiveDimensionCombinationWhenUpdatingAnExistingLine() {
        UUID owner = UUID.randomUUID();
        UUID ledgerId = ledgers.create(user(owner), new LedgerRequests.Create(
                "voucher-inactive-dimension-update", "SME", "2011-17", "CNY",
                LocalDate.of(2026, 1, 1), false)).id();
        LedgerResponses.DimensionType customer = ledgers.listDimensionTypes(owner, ledgerId).stream()
                .filter(type -> type.code().equals("CUSTOMER")).findFirst().orElseThrow();
        LedgerResponses.DimensionValue customerValue = ledgers.createDimensionValue(
                owner, ledgerId, customer.id(),
                new LedgerRequests.DimensionValueCreate("C001", "Historical customer"));
        LedgerResponses.CashFlowItem cashFlow = ledgers.listCashFlowItems(owner, ledgerId).getFirst();
        LedgerResponses.Account controlled = ledgers.createAccount(owner, ledgerId,
                new LedgerRequests.AccountCreate(
                        "1411", "Controlled asset", "ASSET.ACCOUNTS_RECEIVABLE", "CURRENT_ASSET", "DEBIT", null,
                        true, cashFlow.id(), false, null,
                        List.of(new LedgerRequests.DimensionRequirement(customer.id(), true))));
        LedgerResponses.Account cash = ledgers.listAccounts(owner, ledgerId).stream()
                .filter(account -> account.code().equals("1001")).findFirst().orElseThrow();
        UUID periodId = ledgers.listPeriods(owner, ledgerId).getFirst().id();
        VoucherRequests.Line controlledLine = new VoucherRequests.Line(
                controlled.id(), "DEBIT", "CNY", new BigDecimal("20"), BigDecimal.ONE,
                "controlled line", null, null, null,
                List.of(new VoucherRequests.Dimension(customer.id(), customerValue.id())));
        VoucherResponses.Voucher posted = vouchers.create(owner, ledgerId, new VoucherRequests.Create(
                periodId, LocalDate.of(2026, 1, 10), "记", UUID.randomUUID().toString().substring(0, 8),
                "before", List.of(controlledLine, cashLine(cash.id(), "CREDIT", "20", cashFlow.id()))));

        ledgers.updateDimensionValue(owner, ledgerId, customer.id(), customerValue.id(),
                new LedgerRequests.DimensionValuePatch(customerValue.version(), customerValue.name(), "INACTIVE"));

        VoucherResponses.Voucher updated = vouchers.update(owner, ledgerId, posted.id(),
                new VoucherRequests.Update(posted.version(), periodId, posted.voucherDate(), posted.voucherType(),
                        posted.voucherNumber(), "after",
                        List.of(controlledLine, cashLine(cash.id(), "CREDIT", "20", cashFlow.id()))));

        assertThat(updated.version()).isEqualTo(posted.version() + 1);
        assertThat(updated.summary()).isEqualTo("after");
        assertThat(updated.lines().getFirst().dimensions()).containsExactly(
                new VoucherResponses.Dimension(customer.id(), customerValue.id()));

        LedgerResponses.DimensionValue replacement = ledgers.createDimensionValue(
                owner, ledgerId, customer.id(),
                new LedgerRequests.DimensionValueCreate("C002", "Inactive replacement"));
        ledgers.updateDimensionValue(owner, ledgerId, customer.id(), replacement.id(),
                new LedgerRequests.DimensionValuePatch(replacement.version(), replacement.name(), "INACTIVE"));
        VoucherRequests.Line replacementLine = new VoucherRequests.Line(
                controlled.id(), "DEBIT", "CNY", new BigDecimal("20"), BigDecimal.ONE,
                "controlled line", null, null, null,
                List.of(new VoucherRequests.Dimension(customer.id(), replacement.id())));

        assertThatThrownBy(() -> vouchers.update(owner, ledgerId, updated.id(),
                new VoucherRequests.Update(updated.version(), periodId, updated.voucherDate(), updated.voucherType(),
                        updated.voucherNumber(), "must roll back",
                        List.of(replacementLine, cashLine(cash.id(), "CREDIT", "20", cashFlow.id())))))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        exception -> assertThat(exception.code()).isEqualTo("INVALID_VOUCHER_DIMENSION"));
    }

    @Test
    void requiresDetailedCashFlowClassificationForExternalCashLines() {
        UUID owner = UUID.randomUUID();
        UUID ledgerId = ledgers.create(user(owner), new LedgerRequests.Create(
                "cash-flow-classification", "SME", "2011-17", "CNY",
                LocalDate.of(2026, 1, 1), false)).id();
        jdbc.update("update ledger set enable_cash_flow_check = true where id = ?", ledgerId);
        LedgerResponses.Account cash = ledgers.listAccounts(owner, ledgerId).stream()
                .filter(account -> account.code().equals("1001")).findFirst().orElseThrow();
        LedgerResponses.Account bank = ledgers.listAccounts(owner, ledgerId).stream()
                .filter(account -> account.code().equals("1002")).findFirst().orElseThrow();
        LedgerResponses.Account capital = ledgers.listAccounts(owner, ledgerId).stream()
                .filter(account -> account.code().equals("3001")).findFirst().orElseThrow();
        UUID periodId = ledgers.listPeriods(owner, ledgerId).getFirst().id();
        UUID salesItem = itemId(ledgerId, "SME_CF_01_SALES_RECEIPTS");
        UUID legacyCoarse = insertItem(ledgerId, "OPERATING", "经营现金流", true);
        UUID customItem = insertItem(ledgerId, "CUSTOM_CF_ITEM", "自定义项目", false);

        // 外部现金收支缺分类 → 422。
        assertThatThrownBy(() -> vouchers.create(owner, ledgerId, new VoucherRequests.Create(
                periodId, LocalDate.of(2026, 1, 10), "记", "1", "missing",
                List.of(cashLine(cash.id(), "DEBIT", "100", null),
                        line(capital.id(), "CREDIT", "100")))))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        exception -> assertThat(exception.code())
                                .isEqualTo("CASH_FLOW_CLASSIFICATION_REQUIRED"));
        // 旧粗分类项目 → 422。
        assertThatThrownBy(() -> vouchers.create(owner, ledgerId, new VoucherRequests.Create(
                periodId, LocalDate.of(2026, 1, 10), "记", "2", "legacy",
                List.of(cashLine(cash.id(), "DEBIT", "100", legacyCoarse),
                        line(capital.id(), "CREDIT", "100")))))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        exception -> assertThat(exception.code())
                                .isEqualTo("CASH_FLOW_ITEM_NOT_REPORTABLE"));
        // 公式不接收的项目 → 422。
        assertThatThrownBy(() -> vouchers.create(owner, ledgerId, new VoucherRequests.Create(
                periodId, LocalDate.of(2026, 1, 10), "记", "3", "custom",
                List.of(cashLine(cash.id(), "DEBIT", "100", customItem),
                        line(capital.id(), "CREDIT", "100")))))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        exception -> assertThat(exception.code())
                                .isEqualTo("CASH_FLOW_ITEM_NOT_REPORTABLE"));
        // 复合凭证（含非现金行）要求每条现金行分类：银行行缺项目 → 422。
        LedgerResponses.Account expense = ledgers.listAccounts(owner, ledgerId).stream()
                .filter(account -> account.code().equals("5603")).findFirst().orElseThrow();
        assertThatThrownBy(() -> vouchers.create(owner, ledgerId, new VoucherRequests.Create(
                periodId, LocalDate.of(2026, 1, 10), "记", "4", "mixed",
                List.of(cashLine(cash.id(), "DEBIT", "50", null),
                        line(expense.id(), "DEBIT", "50"),
                        cashLine(bank.id(), "CREDIT", "100", salesItem)))))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        exception -> assertThat(exception.code())
                                .isEqualTo("CASH_FLOW_CLASSIFICATION_REQUIRED"));
        // 纯现金内部划转：无项目也可过账。
        VoucherResponses.Voucher transfer = vouchers.create(owner, ledgerId, new VoucherRequests.Create(
                periodId, LocalDate.of(2026, 1, 10), "记", "5", "transfer",
                List.of(line(cash.id(), "DEBIT", "50"), line(bank.id(), "CREDIT", "50"))));
        assertThat(transfer.status()).isEqualTo("POSTED");
        // 非现金凭证不受影响。
        VoucherResponses.Voucher nonCash = vouchers.create(owner, ledgerId, new VoucherRequests.Create(
                periodId, LocalDate.of(2026, 1, 10), "记", "6", "non-cash",
                List.of(line(capital.id(), "DEBIT", "30"), line(capital.id(), "CREDIT", "30"))));
        assertThat(nonCash.status()).isEqualTo("POSTED");
        // 外部现金行完整分类后可过账。
        VoucherResponses.Voucher posted = vouchers.create(owner, ledgerId, new VoucherRequests.Create(
                periodId, LocalDate.of(2026, 1, 10), "记", "7", "classified",
                List.of(cashLine(cash.id(), "DEBIT", "100", salesItem),
                        line(capital.id(), "CREDIT", "100"))));
        assertThat(posted.status()).isEqualTo("POSTED");
    }

    @Test
    void appliesCashFlowCompletenessControlsOnlyWhenTheLedgerSwitchIsEnabled() {
        UUID owner = UUID.randomUUID();
        UUID ledgerId = ledgers.create(user(owner), new LedgerRequests.Create(
                "cash-flow-control-switch", "SME", "2011-17", "CNY",
                LocalDate.of(2026, 1, 1), false)).id();
        LedgerResponses.Account controlled = ledgers.createAccount(owner, ledgerId,
                new LedgerRequests.AccountCreate(
                        "1412", "现金流受控资产", "ASSET.ACCOUNTS_RECEIVABLE", "CURRENT_ASSET", "DEBIT", null,
                        true, null, false, null, List.of()));
        LedgerResponses.Account capital = ledgers.listAccounts(owner, ledgerId).stream()
                .filter(account -> account.code().equals("3001")).findFirst().orElseThrow();
        UUID periodId = ledgers.listPeriods(owner, ledgerId).getFirst().id();
        UUID inactiveItem = insertItem(ledgerId, "INACTIVE_FOR_SWITCH_TEST", "停用项目", false);
        jdbc.update("update cash_flow_item set status = 'INACTIVE' where ledger_id = ? and id = ?",
                ledgerId, inactiveItem);

        VoucherResponses.Voucher withoutItem = vouchers.create(owner, ledgerId, new VoucherRequests.Create(
                periodId, LocalDate.of(2026, 1, 10), "记", "switch-off-1", "disabled missing item",
                List.of(line(controlled.id(), "DEBIT", "10"), line(capital.id(), "CREDIT", "10"))));
        VoucherResponses.Voucher withInactiveItem = vouchers.create(owner, ledgerId, new VoucherRequests.Create(
                periodId, LocalDate.of(2026, 1, 10), "记", "switch-off-2", "disabled inactive item",
                List.of(cashLine(controlled.id(), "DEBIT", "10", inactiveItem),
                        line(capital.id(), "CREDIT", "10"))));
        assertThat(withoutItem.status()).isEqualTo("POSTED");
        assertThat(withInactiveItem.status()).isEqualTo("POSTED");

        jdbc.update("update ledger set enable_cash_flow_check = true where id = ?", ledgerId);
        assertThatThrownBy(() -> vouchers.create(owner, ledgerId, new VoucherRequests.Create(
                periodId, LocalDate.of(2026, 1, 10), "记", "switch-on-1", "enabled missing item",
                List.of(line(controlled.id(), "DEBIT", "10"), line(capital.id(), "CREDIT", "10")))))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        exception -> assertThat(exception.code()).isEqualTo("VOUCHER_CONTROL_INCOMPLETE"));
        assertThatThrownBy(() -> vouchers.create(owner, ledgerId, new VoucherRequests.Create(
                periodId, LocalDate.of(2026, 1, 10), "记", "switch-on-2", "enabled inactive item",
                List.of(cashLine(controlled.id(), "DEBIT", "10", inactiveItem),
                        line(capital.id(), "CREDIT", "10")))))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        exception -> assertThat(exception.code()).isEqualTo("INVALID_CASH_FLOW_ITEM"));
    }

    @Test
    void rollsBackPostedVoucherUpdatesWhenControlsOrCashFlowFail() {
        UUID owner = UUID.randomUUID();
        UUID ledgerId = ledgers.create(user(owner), new LedgerRequests.Create(
                "posted-update-controls-rollback", "SME", "2011-17", "CNY",
                LocalDate.of(2026, 1, 1), false)).id();
        jdbc.update("update ledger set enable_cash_flow_check = true where id = ?", ledgerId);
        LedgerResponses.DimensionType customer = ledgers.listDimensionTypes(owner, ledgerId).stream()
                .filter(type -> type.code().equals("CUSTOMER")).findFirst().orElseThrow();
        LedgerResponses.DimensionValue customerValue = ledgers.createDimensionValue(
                owner, ledgerId, customer.id(),
                new LedgerRequests.DimensionValueCreate("C100", "有效客户"));
        UUID salesItem = itemId(ledgerId, "SME_CF_01_SALES_RECEIPTS");
        LedgerResponses.Account controlled = ledgers.createAccount(owner, ledgerId,
                new LedgerRequests.AccountCreate(
                        "1415", "受控数量维度科目", "ASSET.ACCOUNTS_RECEIVABLE", "CURRENT_ASSET", "DEBIT", null,
                        false, null, true, "件",
                        List.of(new LedgerRequests.DimensionRequirement(customer.id(), true))));
        LedgerResponses.Account cash = ledgers.listAccounts(owner, ledgerId).stream()
                .filter(account -> account.code().equals("1001")).findFirst().orElseThrow();
        UUID periodId = ledgers.listPeriods(owner, ledgerId).getFirst().id();
        VoucherRequests.Line validControlled = new VoucherRequests.Line(
                controlled.id(), "DEBIT", "CNY", new BigDecimal("40"), BigDecimal.ONE,
                "受控行", null, new BigDecimal("4"), new BigDecimal("10"),
                List.of(new VoucherRequests.Dimension(customer.id(), customerValue.id())));
        VoucherRequests.Line validCash = cashLine(cash.id(), "CREDIT", "40", salesItem);
        VoucherResponses.Voucher posted = vouchers.create(owner, ledgerId, new VoucherRequests.Create(
                periodId, LocalDate.of(2026, 1, 10), "记", "1", "原始记账",
                List.of(validControlled, validCash)));
        long revisionsBefore = auditCount(ledgerId, posted.id());
        long eventsBefore = projectionEventCount(ledgerId, posted.id());

        // 1. 删除必填维度 → 422 且整体回滚
        VoucherRequests.Line missingDimension = new VoucherRequests.Line(
                controlled.id(), "DEBIT", "CNY", new BigDecimal("40"), BigDecimal.ONE,
                "删维度", null, new BigDecimal("4"), new BigDecimal("10"), List.of());
        assertThatThrownBy(() -> vouchers.update(owner, ledgerId, posted.id(),
                new VoucherRequests.Update(posted.version(), periodId, posted.voucherDate(),
                        posted.voucherType(), posted.voucherNumber(), "删维度",
                        List.of(missingDimension, validCash))))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        exception -> assertThat(exception.code()).isEqualTo("VOUCHER_CONTROL_INCOMPLETE"));
        assertPostedUnchanged(owner, ledgerId, posted, revisionsBefore, eventsBefore);

        // 2. 清空必填数量和单价 → 422 且整体回滚
        VoucherRequests.Line missingQuantity = new VoucherRequests.Line(
                controlled.id(), "DEBIT", "CNY", new BigDecimal("40"), BigDecimal.ONE,
                "清数量", null, null, null,
                List.of(new VoucherRequests.Dimension(customer.id(), customerValue.id())));
        assertThatThrownBy(() -> vouchers.update(owner, ledgerId, posted.id(),
                new VoucherRequests.Update(posted.version(), periodId, posted.voucherDate(),
                        posted.voucherType(), posted.voucherNumber(), "清数量",
                        List.of(missingQuantity, validCash))))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        exception -> assertThat(exception.code()).isEqualTo("VOUCHER_CONTROL_INCOMPLETE"));
        assertPostedUnchanged(owner, ledgerId, posted, revisionsBefore, eventsBefore);

        // 3. 清空现金流分类 → 422 且整体回滚
        assertThatThrownBy(() -> vouchers.update(owner, ledgerId, posted.id(),
                new VoucherRequests.Update(posted.version(), periodId, posted.voucherDate(),
                        posted.voucherType(), posted.voucherNumber(), "缺现金流",
                        List.of(validControlled, cashLine(cash.id(), "CREDIT", "40", null)))))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        exception -> assertThat(exception.code()).isEqualTo("CASH_FLOW_CLASSIFICATION_REQUIRED"));
        assertPostedUnchanged(owner, ledgerId, posted, revisionsBefore, eventsBefore);
    }

    @Test
    void enforcesPostedControlsOnReplaceGeneratedAndRestoreRevision() {
        UUID owner = UUID.randomUUID();
        UUID ledgerId = ledgers.create(user(owner), new LedgerRequests.Create(
                "posted-replace-restore-controls", "SME", "2011-17", "CNY",
                LocalDate.of(2026, 1, 1), false)).id();
        LedgerResponses.DimensionType customer = ledgers.listDimensionTypes(owner, ledgerId).stream()
                .filter(type -> type.code().equals("CUSTOMER")).findFirst().orElseThrow();
        LedgerResponses.DimensionValue customerValue = ledgers.createDimensionValue(
                owner, ledgerId, customer.id(),
                new LedgerRequests.DimensionValueCreate("C200", "客户"));
        LedgerResponses.Account controlled = ledgers.createAccount(owner, ledgerId,
                new LedgerRequests.AccountCreate(
                        "1416", "替换与恢复受控科目", "ASSET.ACCOUNTS_RECEIVABLE", "CURRENT_ASSET", "DEBIT", null,
                        false, null, true, "件",
                        List.of(new LedgerRequests.DimensionRequirement(customer.id(), true))));
        LedgerResponses.Account capital = ledgers.listAccounts(owner, ledgerId).stream()
                .filter(account -> account.code().equals("3001")).findFirst().orElseThrow();
        UUID periodId = ledgers.listPeriods(owner, ledgerId).getFirst().id();
        UUID sourceId = UUID.randomUUID();
        VoucherRequests.Line validControlled = new VoucherRequests.Line(
                controlled.id(), "DEBIT", "CNY", new BigDecimal("20"), BigDecimal.ONE,
                "受控行", null, new BigDecimal("2"), new BigDecimal("10"),
                List.of(new VoucherRequests.Dimension(customer.id(), customerValue.id())));
        VoucherRequests.Line capitalLine = line(capital.id(), "CREDIT", "20");

        VoucherResponses.Voucher generated = generatedVouchers.createGenerated(owner, ledgerId,
                new VoucherRequests.Create(periodId, LocalDate.of(2026, 1, 10), "记", "1", "来源凭证",
                        List.of(validControlled, capitalLine)),
                "replace-controls-key", "FIXED_ASSET", sourceId);
        long genRevisions = auditCount(ledgerId, generated.id());
        long genEvents = projectionEventCount(ledgerId, generated.id());

        VoucherRequests.Line missingQty = new VoucherRequests.Line(
                controlled.id(), "DEBIT", "CNY", new BigDecimal("20"), BigDecimal.ONE,
                "缺失数量", null, null, null,
                List.of(new VoucherRequests.Dimension(customer.id(), customerValue.id())));
        assertThatThrownBy(() -> generatedVouchers.replaceGenerated(owner, ledgerId, generated.id(),
                new VoucherRequests.Update(generated.version(), periodId, generated.voucherDate(),
                        generated.voucherType(), generated.voucherNumber(), "替换失败",
                        List.of(missingQty, capitalLine)),
                "FIXED_ASSET", sourceId, UUID.randomUUID()))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        exception -> assertThat(exception.code()).isEqualTo("VOUCHER_CONTROL_INCOMPLETE"));
        assertPostedUnchanged(owner, ledgerId, generated, genRevisions, genEvents);

        // 恢复已记账修订：先以无现金流约束创建并记账，随后开启现金流校验并修改为带分类，再尝试恢复旧修订须被拒绝且回滚
        LedgerResponses.Account cash = ledgers.listAccounts(owner, ledgerId).stream()
                .filter(account -> account.code().equals("1001")).findFirst().orElseThrow();
        UUID salesItem = itemId(ledgerId, "SME_CF_01_SALES_RECEIPTS");
        VoucherResponses.Voucher manual = vouchers.create(owner, ledgerId, new VoucherRequests.Create(
                periodId, LocalDate.of(2026, 1, 11), "记", "2", "旧修订无现金流",
                List.of(cashLine(cash.id(), "DEBIT", "50", null), line(capital.id(), "CREDIT", "50"))));
        int oldRevision = vouchers.listRevisions(owner, ledgerId, manual.id()).stream()
                .filter(rev -> "POST".equals(rev.action()))
                .mapToInt(VoucherResponses.Revision::revision).max().orElseThrow();
        jdbc.update("update ledger set enable_cash_flow_check = true where id = ?", ledgerId);
        VoucherResponses.Voucher classified = vouchers.update(owner, ledgerId, manual.id(),
                new VoucherRequests.Update(manual.version(), periodId, manual.voucherDate(),
                        manual.voucherType(), manual.voucherNumber(), "已分类",
                        List.of(cashLine(cash.id(), "DEBIT", "50", salesItem), line(capital.id(), "CREDIT", "50"))));
        long manualRevisions = auditCount(ledgerId, classified.id());
        long manualEvents = projectionEventCount(ledgerId, classified.id());

        assertThatThrownBy(() -> vouchers.restoreRevision(owner, ledgerId, classified.id(), oldRevision))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        exception -> assertThat(exception.code()).isEqualTo("CASH_FLOW_CLASSIFICATION_REQUIRED"));
        assertPostedUnchanged(owner, ledgerId, classified, manualRevisions, manualEvents);
    }

    @Test
    void idempotentCreateRetryProducesOnlyOneVoucherAndOnePostingImpact() {
        UUID owner = UUID.randomUUID();
        UUID ledgerId = ledgers.create(user(owner), new LedgerRequests.Create(
                "idempotent-single-post", "SME", "2011-17", "CNY",
                LocalDate.of(2026, 1, 1), false)).id();
        UUID periodId = ledgers.listPeriods(owner, ledgerId).getFirst().id();
        LedgerResponses.Account cash = ledgers.listAccounts(owner, ledgerId).stream()
                .filter(account -> account.code().equals("1001")).findFirst().orElseThrow();
        LedgerResponses.Account capital = ledgers.listAccounts(owner, ledgerId).stream()
                .filter(account -> account.code().equals("3001")).findFirst().orElseThrow();
        VoucherRequests.Create request = new VoucherRequests.Create(
                periodId, LocalDate.of(2026, 1, 15), "记", null, "防重提交",
                List.of(line(cash.id(), "DEBIT", "88"), line(capital.id(), "CREDIT", "88")));

        VoucherResponses.Voucher first = vouchers.create(owner, ledgerId, request, "retry-key-1");
        VoucherResponses.Voucher retry = vouchers.create(owner, ledgerId, request, "retry-key-1");

        assertThat(retry.id()).isEqualTo(first.id());
        assertThat(retry.version()).isEqualTo(first.version());
        assertThat(jdbc.queryForObject(
                "select count(*) from voucher where ledger_id = ? and deleted_at is null",
                Long.class, ledgerId)).isEqualTo(1L);
        assertThat(projectionEventCount(ledgerId, first.id())).isZero();
        assertThat(jdbc.queryForObject("""
                select period_debit_base from account_period_balance
                where ledger_id = ? and period_id = ? and account_id = ?
                """, BigDecimal.class, ledgerId, periodId, cash.id())).isEqualByComparingTo("88");
        assertThat(vouchers.listRevisions(owner, ledgerId, first.id()))
                .extracting(VoucherResponses.Revision::action)
                .containsExactly("CREATE", "VALIDATE", "SUBMIT", "APPROVE", "POST");
    }

    private void assertPostedUnchanged(UUID owner, UUID ledgerId, VoucherResponses.Voucher expected,
                                       long expectedRevisions, long expectedEvents) {
        VoucherResponses.Voucher current = vouchers.find(owner, ledgerId, expected.id());
        assertThat(current.version()).isEqualTo(expected.version());
        assertThat(current.summary()).isEqualTo(expected.summary());
        assertThat(current.lines()).hasSize(expected.lines().size());
        assertThat(auditCount(ledgerId, expected.id())).isEqualTo(expectedRevisions);
        assertThat(projectionEventCount(ledgerId, expected.id())).isEqualTo(expectedEvents);
    }

    private long auditCount(UUID ledgerId, UUID voucherId) {
        return jdbc.queryForObject("""
                select count(*) from audit_revision
                where ledger_id = ? and aggregate_type = 'VOUCHER' and aggregate_id = ?
                """, Long.class, ledgerId, voucherId);
    }

    private long projectionEventCount(UUID ledgerId, UUID voucherId) {
        return jdbc.queryForObject("""
                select count(*) from balance_projection_event
                where ledger_id = ? and aggregate_id = ?
                """, Long.class, ledgerId, voucherId);
    }

    private UUID itemId(UUID ledgerId, String code) {
        return jdbc.queryForObject(
                "select id from cash_flow_item where ledger_id = ? and code = ?", UUID.class, ledgerId, code);
    }

    private UUID insertItem(UUID ledgerId, String code, String name, boolean template) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                insert into cash_flow_item (id, ledger_id, code, name, is_template)
                values (?, ?, ?, ?, ?)
                """, id, ledgerId, code, name, template);
        return id;
    }

    private VoucherRequests.Line line(UUID accountId, String side, String amount) {
        return new VoucherRequests.Line(
                accountId, side, "CNY", new BigDecimal(amount), BigDecimal.ONE, "line");
    }

    private VoucherRequests.Line cashLine(UUID accountId, String side, String amount, UUID itemId) {
        return new VoucherRequests.Line(
                accountId, side, "CNY", new BigDecimal(amount), BigDecimal.ONE, "cash line",
                itemId, null, null, null);
    }

    private CurrentUserResolver.ResolvedUser user(UUID id) {
        return new CurrentUserResolver.ResolvedUser(id, "test", id.toString());
    }
}
