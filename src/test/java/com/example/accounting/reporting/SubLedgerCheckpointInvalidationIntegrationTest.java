package com.example.accounting.reporting;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.accounting.identity.CurrentUserResolver;
import com.example.accounting.ledger.LedgerRequests;
import com.example.accounting.ledger.LedgerService;
import com.example.accounting.voucher.VoucherRequests;
import com.example.accounting.voucher.VoucherResponses;
import com.example.accounting.voucher.VoucherService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(properties = "accounting.balance.worker-enabled=false")
class SubLedgerCheckpointInvalidationIntegrationTest {

    @Autowired
    private LedgerService ledgers;

    @Autowired
    private VoucherService vouchers;

    @Autowired
    private ReportingService reports;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void draftMutationsDoNotInvalidateCleanCachesOrBumpEpochWhilePostInvalidatesLeafAndParentOnlyForAffectedPeriod() {
        UUID actor = UUID.randomUUID();
        UUID ledger = createLedger(actor, "checkpoint-draft-and-post");
        UUID jan = period(ledger, "2026-01");
        UUID feb = period(ledger, "2026-02");
        UUID cashParent = account(ledger, "1001");
        UUID cashLeaf = ledgers.createAccount(actor, ledger, new LedgerRequests.AccountCreate(
                "100101", "人民币现金", "CURRENT_ASSET", "DEBIT")).id();
        UUID capital = account(ledger, "3001");
        UUID cashItem = cashItem(ledger);

        vouchers.create(actor, ledger, new VoucherRequests.Create(
                jan, LocalDate.of(2026, 1, 10), "记", "1", "Jan seed",
                List.of(line(cashLeaf, "DEBIT", "100", cashItem), line(capital, "CREDIT", "100", null))));
        vouchers.create(actor, ledger, new VoucherRequests.Create(
                feb, LocalDate.of(2026, 2, 10), "记", "1", "Feb seed",
                List.of(line(cashLeaf, "DEBIT", "200", cashItem), line(capital, "CREDIT", "200", null))));

        assertThat(reports.subLedgerBook(actor, ledger, "2026-01", cashLeaf, 1, 50).periodDebit())
                .isEqualByComparingTo("100");
        assertThat(reports.subLedgerBook(actor, ledger, "2026-01", cashParent, 1, 50).periodDebit())
                .isEqualByComparingTo("100");
        assertThat(reports.subLedgerBook(actor, ledger, "2026-02", cashLeaf, 1, 50).periodDebit())
                .isEqualByComparingTo("200");

        long epochBeforeDraft = epoch(ledger);
        assertThat(isDirty(ledger, cashLeaf, "2026-01")).isFalse();
        assertThat(isDirty(ledger, cashParent, "2026-01")).isFalse();
        assertThat(isDirty(ledger, cashLeaf, "2026-02")).isFalse();

        // Draft insert, line inserts, intermediate status changes, and draft deletion must not dirty caches or bump epoch.
        UUID draftId = UUID.randomUUID();
        jdbc.update("""
                insert into voucher (id, ledger_id, period_id, voucher_date, voucher_type, voucher_number,
                    summary, status, approval_required, created_by, updated_by)
                values (?, ?, ?, ?, '记', '99', 'Draft only', 'DRAFT', false, ?, ?)
                """, draftId, ledger, jan, LocalDate.of(2026, 1, 12), actor, actor);
        UUID comboId = jdbc.queryForObject(
                "select dimension_combination_id from voucher_line where ledger_id = ? limit 1", UUID.class, ledger);
        jdbc.update("""
                insert into voucher_line (id, ledger_id, voucher_id, line_no, account_id, side, currency,
                    original_amount, exchange_rate, base_amount, summary, dimension_combination_id)
                values (?, ?, ?, 1, ?, 'DEBIT', 'CNY', 50, 1, 50, 'draft debit', ?),
                       (?, ?, ?, 2, ?, 'CREDIT', 'CNY', 50, 1, 50, 'draft credit', ?)
                """, UUID.randomUUID(), ledger, draftId, cashLeaf, comboId,
                UUID.randomUUID(), ledger, draftId, capital, comboId);
        jdbc.update("update voucher set status = 'VALIDATED' where ledger_id = ? and id = ?", ledger, draftId);
        jdbc.update("update voucher set status = 'SUBMITTED' where ledger_id = ? and id = ?", ledger, draftId);
        jdbc.update("update voucher set status = 'APPROVED' where ledger_id = ? and id = ?", ledger, draftId);
        jdbc.update("delete from voucher where ledger_id = ? and id = ?", ledger, draftId);

        assertThat(epoch(ledger)).isEqualTo(epochBeforeDraft);
        assertThat(isDirty(ledger, cashLeaf, "2026-01")).isFalse();
        assertThat(isDirty(ledger, cashParent, "2026-01")).isFalse();
        assertThat(isDirty(ledger, cashLeaf, "2026-02")).isFalse();

        // Posting a new January voucher via createBatch bumps epoch and dirties January leaf + parent, not February.
        vouchers.createBatch(actor, ledger, List.of(new VoucherService.BatchCreateItem(
                new VoucherRequests.Create(
                        jan, LocalDate.of(2026, 1, 20), "记", "2", "Jan batch",
                        List.of(line(cashLeaf, "DEBIT", "40", cashItem), line(capital, "CREDIT", "40", null))),
                "cp-batch-1")));

        assertThat(epoch(ledger)).isGreaterThan(epochBeforeDraft);
        assertThat(isDirty(ledger, cashLeaf, "2026-01")).isTrue();
        assertThat(isDirty(ledger, cashParent, "2026-01")).isTrue();
        assertThat(isDirty(ledger, cashLeaf, "2026-02")).isFalse();

        assertThat(reports.subLedgerBook(actor, ledger, "2026-01", cashParent, 1, 50).periodDebit())
                .isEqualByComparingTo("140");
        assertThat(reports.subLedgerBook(actor, ledger, "2026-01", cashLeaf, 1, 50).periodDebit())
                .isEqualByComparingTo("140");
    }

    @Test
    void postedUpdateCrossPeriodMoveDeleteAndDirtyOnlyEpochBumpRemainConsistent() {
        UUID actor = UUID.randomUUID();
        UUID ledger = createLedger(actor, "checkpoint-posted-mutations");
        UUID jan = period(ledger, "2026-01");
        UUID feb = period(ledger, "2026-02");
        UUID mar = period(ledger, "2026-03");
        UUID cash = account(ledger, "1001");
        UUID capital = account(ledger, "3001");
        UUID cashItem = cashItem(ledger);

        VoucherResponses.Voucher janVoucher = vouchers.create(actor, ledger, new VoucherRequests.Create(
                jan, LocalDate.of(2026, 1, 15), "记", "1", "Initial summary",
                List.of(line(cash, "DEBIT", "75", cashItem), line(capital, "CREDIT", "75", null))));
        vouchers.create(actor, ledger, new VoucherRequests.Create(
                mar, LocalDate.of(2026, 3, 15), "记", "1", "March seed",
                List.of(line(cash, "DEBIT", "30", cashItem), line(capital, "CREDIT", "30", null))));

        // Warm Jan, Feb, Mar caches.
        assertThat(reports.subLedgerBook(actor, ledger, "2026-01", cash, 1, 50).pagination().totalItems()).isEqualTo(1);
        assertThat(reports.subLedgerBook(actor, ledger, "2026-02", cash, 1, 50).pagination().totalItems()).isZero();
        assertThat(reports.subLedgerBook(actor, ledger, "2026-03", cash, 1, 50).pagination().totalItems()).isEqualTo(1);

        // 1. Cross-period UPDATE on a POSTED voucher invalidates BOTH old (Jan) and new (Feb) periods, not Mar.
        long epochBeforeMove = epoch(ledger);
        jdbc.update("update voucher set period_id = ?, voucher_date = ? where ledger_id = ? and id = ?",
                feb, LocalDate.of(2026, 2, 15), ledger, janVoucher.id());
        assertThat(epoch(ledger)).isGreaterThan(epochBeforeMove);
        assertThat(isDirty(ledger, cash, "2026-01")).isTrue();
        assertThat(isDirty(ledger, cash, "2026-02")).isTrue();
        assertThat(isDirty(ledger, cash, "2026-03")).isFalse();
        assertThat(reports.subLedgerBook(actor, ledger, "2026-01", cash, 1, 50).pagination().totalItems()).isZero();
        assertThat(reports.subLedgerBook(actor, ledger, "2026-02", cash, 1, 50).pagination().totalItems()).isEqualTo(1);

        // 2. Hard delete of POSTED voucher invalidates Feb before cascade, keeps Mar clean.
        long epochBeforeDelete = epoch(ledger);
        vouchers.delete(actor, ledger, janVoucher.id());
        assertThat(epoch(ledger)).isGreaterThan(epochBeforeDelete);
        assertThat(isDirty(ledger, cash, "2026-02")).isTrue();
        assertThat(isDirty(ledger, cash, "2026-03")).isFalse();
        assertThat(reports.subLedgerBook(actor, ledger, "2026-02", cash, 1, 50).pagination().totalItems()).isZero();

        // 3. Even when every state row is already dirty = true (e.g. during an in-flight rebuild),
        //    posting a voucher MUST still bump epoch.
        jdbc.update("update sub_ledger_checkpoint_state set dirty = true where ledger_id = ?", ledger);
        long epochWhileAllDirty = epoch(ledger);
        vouchers.create(actor, ledger, new VoucherRequests.Create(
                jan, LocalDate.of(2026, 1, 25), "记", "5", "Bump while dirty",
                List.of(line(cash, "DEBIT", "10", cashItem), line(capital, "CREDIT", "10", null))));
        assertThat(epoch(ledger)).isGreaterThan(epochWhileAllDirty);
        assertThat(reports.subLedgerBook(actor, ledger, "2026-01", cash, 1, 50).periodDebit())
                .isEqualByComparingTo("10");
    }

    private UUID createLedger(UUID actor, String name) {
        return ledgers.create(new CurrentUserResolver.ResolvedUser(actor, name, actor.toString()),
                new LedgerRequests.Create(name, "SME", "v1", "CNY", LocalDate.of(2026, 1, 1), false)).id();
    }

    private UUID period(UUID ledger, String code) {
        return jdbc.queryForObject(
                "select id from accounting_period where ledger_id = ? and period_code = ?",
                UUID.class, ledger, code);
    }

    private UUID account(UUID ledger, String code) {
        return jdbc.queryForObject(
                "select id from ledger_account where ledger_id = ? and code = ?",
                UUID.class, ledger, code);
    }

    private UUID cashItem(UUID ledger) {
        return jdbc.queryForObject(
                "select id from cash_flow_item where ledger_id = ? and code = 'SME_CF_01_SALES_RECEIPTS'",
                UUID.class, ledger);
    }

    private long epoch(UUID ledger) {
        return jdbc.queryForObject(
                "select epoch from sub_ledger_checkpoint_epoch where ledger_id = ?",
                Long.class, ledger);
    }

    private boolean isDirty(UUID ledger, UUID accountId, String periodCode) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                select dirty from sub_ledger_checkpoint_state
                where ledger_id = ? and account_id = ? and period_from = ? and period_to = ?
                """, Boolean.class, ledger, accountId, periodCode, periodCode));
    }

    private VoucherRequests.Line line(UUID accountId, String side, String amount, UUID cashItemId) {
        return new VoucherRequests.Line(accountId, side, "CNY", new BigDecimal(amount), BigDecimal.ONE,
                "checkpoint test", cashItemId, null, null, List.of());
    }
}
