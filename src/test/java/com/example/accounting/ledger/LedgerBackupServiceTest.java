package com.example.accounting.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.accounting.agent.AccountingExperienceService;
import com.example.accounting.agent.ExperienceRequests;
import com.example.accounting.agent.ExperienceScope;
import com.example.accounting.documents.DocumentService;
import com.example.accounting.identity.CurrentUserResolver;
import com.example.accounting.identity.IdentityService;
import com.example.accounting.identity.UserType;
import com.example.accounting.shared.web.ApiProblemException;
import com.example.accounting.shared.balance.BalanceProjectionService;
import com.example.accounting.reporting.ReportingService;
import com.example.accounting.reporting.ReportFormulaRequests;
import com.example.accounting.reporting.ReportFormulaResponses;
import com.example.accounting.reporting.ReportFormulaService;
import com.example.accounting.reporting.StatutoryReportResponses;
import com.example.accounting.ledger.formula.ReportFormulaDefinition;
import com.example.accounting.reporting.DimensionLedgerRequests;
import com.example.accounting.reporting.BalanceRebuildService;
import com.example.accounting.reporting.BalanceRebuildRequests;
import com.example.accounting.reporting.internal.port.BalanceRebuildRepository;
import com.example.accounting.reporting.internal.port.BalanceProjectionRepository;
import com.example.accounting.periodclosing.PeriodClosingService;
import com.example.accounting.periodclosing.PeriodClosingRequests;
import com.example.accounting.periodclosing.PeriodClosingStepType;
import com.example.accounting.periodclosing.PeriodClosingStepStatus;
import com.example.accounting.fixedasset.FixedAssetService;
import com.example.accounting.fixedasset.FixedAssetRequests;
import com.example.accounting.voucher.VoucherRequests;
import com.example.accounting.voucher.VoucherService;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Savepoint;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.HexFormat;
import java.util.zip.ZipInputStream;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = {"storage.local.root=target/ledger-backup-test-files", "accounting.balance.worker-enabled=false"})
@Transactional
class LedgerBackupServiceTest {

    private static final List<String> BUSINESS_TABLES = List.of(
            "cash_flow_item", "dimension_type", "dimension_value", "dimension_combination",
            "dimension_combination_member", "ledger_account",
            "ledger_account_dimension", "accounting_period", "opening_balance", "opening_balance_dimension", "voucher",
            "voucher_line", "voucher_line_dimension", "voucher_approval", "period_action_audit",
            "report_formula_snapshot", "report_formula_revision", "report_formula_account_reference",
            "audit_revision", "document", "document_extraction",
            "agent_tool_audit", "accounting_experience", "fixed_asset_category", "fixed_asset",
            "fixed_asset_change", "fixed_asset_depreciation_run", "fixed_asset_depreciation_line",
            "fixed_asset_disposal", "fixed_asset_import_batch", "fixed_asset_import_row",
            "period_closing_setting", "period_closing_step", "document_voucher_draft");

    @Autowired
    private LedgerBackupService backups;

    @Autowired
    private LedgerService ledgers;

    @Autowired
    private DocumentService documents;

    @Autowired
    private VoucherService vouchers;

    @Autowired
    private IdentityService identities;

    @Autowired
    private AccountingExperienceService experiences;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private com.example.accounting.ledger.internal.port.ReportFormulaRepository formulas;

    @Autowired
    private com.example.accounting.ledger.internal.application.CashFlowTemplateProvisioner cashFlowProvisioner;

    @Autowired private BalanceProjectionService projectionStatus;
    @Autowired private BalanceProjectionRepository projection;
    @Autowired private BalanceRebuildRepository rebuildJobs;
    @Autowired private BalanceRebuildService rebuildService;
    @Autowired private ReportingService reports;
    @Autowired private ReportFormulaService formulaService;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private PeriodClosingService closing;
    @Autowired private FixedAssetService fixedAssets;

    @Test
    void restoresCustomClosingSettingsAndBidirectionalOwnershipThenRegeneratesAndResets() {
        var owner = user(UUID.randomUUID());
        UUID source = closingFixture(owner);
        UUID originalStep = jdbc.queryForObject("select id from period_closing_step where ledger_id = ? and step_type = 'EXPENSE_TRANSFER'", UUID.class, source);
        UUID restored = restoreLedger(owner, source);
        var settings = closing.settings(owner.id(), restored);
        assertThat(settings.profitAccountId()).isEqualTo(jdbc.queryForObject("select id from ledger_account where ledger_id = ? and name = 'custom profit'", UUID.class, restored));
        assertThat(settings.retainedEarningsAccountId()).isEqualTo(jdbc.queryForObject("select id from ledger_account where ledger_id = ? and name = 'custom retained'", UUID.class, restored));
        UUID period = ledgers.periodId(restored, "2026-01");
        var step = jdbc.queryForMap("select id, voucher_id from period_closing_step where ledger_id = ? and step_type = 'EXPENSE_TRANSFER'", restored);
        assertThat(step.get("id")).isNotEqualTo(originalStep);
        assertThat(jdbc.queryForObject("select source_id from voucher where ledger_id = ? and id = ?", UUID.class, restored, step.get("voucher_id")))
                .isEqualTo(step.get("id"));
        assertThatThrownBy(() -> vouchers.delete(owner.id(), restored, (UUID) step.get("voucher_id")))
                .isInstanceOfSatisfying(ApiProblemException.class, error -> assertThat(error.code()).isEqualTo("GENERATED_VOUCHER_MANAGED_BY_SOURCE"));
        // IDs changed, so the source fingerprint requires revalidation rather than being silently blessed.
        assertThat(closing.status(owner.id(), restored, period).steps().stream()
                .filter(value -> value.step() == PeriodClosingStepType.EXPENSE_TRANSFER).findFirst().orElseThrow().status())
                .isEqualTo(PeriodClosingStepStatus.STALE);
        var regenerated = closing.generate(owner.id(), restored, period, PeriodClosingStepType.EXPENSE_TRANSFER);
        assertThat(regenerated.voucherId()).isEqualTo(step.get("voucher_id"));
        assertThat(regenerated.amount()).isEqualByComparingTo("100");
        assertThat(closing.generate(owner.id(), restored, period, PeriodClosingStepType.EXPENSE_TRANSFER).voucherId()).isEqualTo(regenerated.voucherId());
        closing.resetStep(owner.id(), restored, period, PeriodClosingStepType.EXPENSE_TRANSFER, "verify restored ownership");
        assertThat(jdbc.queryForObject("select count(*) from voucher where id = ?", Integer.class, regenerated.voucherId())).isZero();
        assertThat(jdbc.queryForObject("select count(*) from audit_revision where ledger_id = ? and aggregate_id = ? and action = 'DELETE'",
                Integer.class, restored, regenerated.voucherId())).isPositive();
    }

    @Test
    void restoresLegacyVersionsAsExplicitPendingReviewWithoutOldSourcePointersOrDuplicateTransfers() throws Exception {
        var owner = user(UUID.randomUUID());
        UUID source = closingFixture(owner);
        byte[] archive = backups.backup(owner.id(), source);
        for (int version = 1; version <= 5; version++) {
            byte[] oldArchive = downgrade(archive, version);
            UUID restored = backups.restore(owner, null, oldArchive.length, new ByteArrayInputStream(oldArchive)).id();
            assertClosingReviewRequired(owner, restored);
            // A v6 backup of a degraded restore must preserve the explicit block.
            assertClosingReviewRequired(owner, restoreLedger(owner, restored));
        }
    }

    @Test
    void restoresFixedAssetDepreciationSourceAndAllowsItsOwningWorkflowToReset() {
        var owner = user(UUID.randomUUID());
        UUID source = ledgers.create(owner, createRequest("closing depreciation backup")).id();
        UUID cash = ledgers.accountId(source, "1001");
        UUID category = fixedAssets.createCategory(owner.id(), source, new FixedAssetRequests.CategoryCreate(
                "FA-BACKUP", "depreciation backup", 36, BigDecimal.ZERO, cash, cash, cash, cash, cash, cash, cash)).id();
        fixedAssets.createAsset(owner.id(), source, new FixedAssetRequests.AssetCreate(
                category, "FA-BACKUP-1", "backup asset", BigDecimal.ONE, LocalDate.of(2025, 12, 1),
                new BigDecimal("10000"), BigDecimal.ZERO, 36, BigDecimal.ZERO, BigDecimal.ZERO, 0, BigDecimal.ZERO,
                null, null, null, null, null, null, null, null, null, null));
        closing.generate(owner.id(), source, ledgers.periodId(source, "2026-01"), PeriodClosingStepType.DEPRECIATION);
        UUID restored = restoreLedger(owner, source);
        assertThat(jdbc.queryForObject("""
                select count(*) from period_closing_step s join voucher v on v.ledger_id = s.ledger_id and v.id = s.voucher_id
                join fixed_asset_depreciation_run r on r.ledger_id = v.ledger_id and r.id = v.source_id and r.voucher_id = v.id
                where s.ledger_id = ? and s.step_type = 'DEPRECIATION' and s.period_id = r.period_id
                """, Integer.class, restored)).isEqualTo(1);
        closing.resetStep(owner.id(), restored, ledgers.periodId(restored, "2026-01"), PeriodClosingStepType.DEPRECIATION, "verify restored depreciation source");
        assertThat(jdbc.queryForObject("select count(*) from fixed_asset_depreciation_run where ledger_id = ? and status = 'CANCELLED'", Integer.class, restored)).isEqualTo(1);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void rejectsAnUnmappedClosingSourceInVersionSixWithoutLeavingARestoredLedger() throws Exception {
        var owner = user(UUID.randomUUID());
        byte[] archive = new TransactionTemplate(transactions).execute(status -> backups.backup(owner.id(), closingFixture(owner)));
        byte[] corrupted = rewriteArchive(archive, 6, tables -> tables.path("voucher").forEach(value -> {
            if ("PERIOD_CLOSING".equals(value.path("source_type").asText())) ((ObjectNode) value).put("source_id", UUID.randomUUID().toString());
        }));
        String name = "invalid closing source " + UUID.randomUUID();
        assertThatThrownBy(() -> backups.restore(owner, name, corrupted.length, new ByteArrayInputStream(corrupted)))
                .isInstanceOfSatisfying(ApiProblemException.class, error -> assertThat(error.code()).isEqualTo("LEDGER_BACKUP_INVALID"));
        assertThat(jdbc.queryForObject("select count(*) from ledger where name = ?", Integer.class, name)).isZero();
    }

    private UUID closingFixture(CurrentUserResolver.ResolvedUser owner) {
        UUID ledger = ledgers.create(owner, createRequest("closing source backup")).id();
        var defaults = closing.settings(owner.id(), ledger);
        String profitParent = ledgers.findAccount(owner.id(), ledger, defaults.defaultProfitAccountId()).code();
        String retainedParent = ledgers.findAccount(owner.id(), ledger, defaults.defaultRetainedEarningsAccountId()).code();
        UUID profit = ledgers.createAccount(owner.id(), ledger, new LedgerRequests.AccountCreate(profitParent + "01", "custom profit", "EQUITY", "CREDIT")).id();
        UUID retained = ledgers.createAccount(owner.id(), ledger, new LedgerRequests.AccountCreate(retainedParent + "01", "custom retained", "EQUITY", "CREDIT")).id();
        closing.updateSettings(owner.id(), ledger, new PeriodClosingRequests.SettingsPatch(profit, retained));
        UUID period = ledgers.periodId(ledger, "2026-01");
        vouchers.create(owner.id(), ledger, new VoucherRequests.Create(period, LocalDate.of(2026, 1, 15), "记", "1", "closing backup facts", List.of(
                new VoucherRequests.Line(ledgers.accountId(ledger, "5601"), "DEBIT", "CNY", new BigDecimal("100"), BigDecimal.ONE, "expense"),
                new VoucherRequests.Line(ledgers.accountId(ledger, "3001"), "CREDIT", "CNY", new BigDecimal("100"), BigDecimal.ONE, "capital"))));
        closing.generate(owner.id(), ledger, period, PeriodClosingStepType.EXPENSE_TRANSFER);
        return ledger;
    }

    private void assertClosingReviewRequired(CurrentUserResolver.ResolvedUser owner, UUID ledger) {
        String code = "PERIOD_CLOSING_RESTORE_REVIEW_REQUIRED";
        UUID period = ledgers.periodId(ledger, "2026-01");
        assertThat(jdbc.queryForObject("select count(*) from voucher where ledger_id = ? and source_type = 'PERIOD_CLOSING' and source_id is not null", Integer.class, ledger)).isZero();
        var status = closing.status(owner.id(), ledger, period);
        assertThat(status.canClose()).isFalse();
        assertThat(status.blockers()).anyMatch(blocker -> code.equals(blocker.code()));
        assertThat(status.steps()).allMatch(step -> step.status() == PeriodClosingStepStatus.BLOCKED);
        UUID voucher = jdbc.queryForObject("select id from voucher where ledger_id = ? and source_type = 'PERIOD_CLOSING'", UUID.class, ledger);
        assertThatThrownBy(() -> closing.generate(owner.id(), ledger, period, PeriodClosingStepType.EXPENSE_TRANSFER))
                .isInstanceOfSatisfying(ApiProblemException.class, error -> assertThat(error.code()).isEqualTo(code));
        assertThatThrownBy(() -> closing.resetStep(owner.id(), ledger, period, PeriodClosingStepType.EXPENSE_TRANSFER, "cannot bypass restore review"))
                .isInstanceOfSatisfying(ApiProblemException.class, error -> assertThat(error.code()).isEqualTo(code));
        assertThatThrownBy(() -> vouchers.delete(owner.id(), ledger, voucher))
                .isInstanceOfSatisfying(ApiProblemException.class, error -> assertThat(error.code()).isEqualTo("GENERATED_VOUCHER_MANAGED_BY_SOURCE"));
        assertThat(jdbc.queryForObject("select count(*) from voucher where ledger_id = ? and source_type = 'PERIOD_CLOSING' and deleted_at is null", Integer.class, ledger)).isEqualTo(1);
    }


    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void initializesRestoredHistoryBeforeFurtherPostingIncludingClosedPeriods() {
        var owner = user(UUID.randomUUID());
        UUID source = restoreFixture(owner);
        jdbc.update("update accounting_period set status = 'CLOSED' where ledger_id = ? and period_code = '2026-01'", source);
        UUID restored = restoreLedger(owner, source);
        UUID cash = ledgers.accountId(restored, "100101");

        assertThat(projectionStatus.status(restored, "2026-09").status()).isEqualTo("REBUILDING");
        assertThat(reports.trialBalance(owner.id(), restored, "2026-09").stream()
                .filter(line -> line.code().equals("100101")).findFirst().orElseThrow().closingDebit())
                .isEqualByComparingTo("150");
        assertAuxiliaryUnavailable(owner, restored, cash);
        drainRebuilds(restored);
        assertProjectionAmounts(restored, "2026-09", "100101", "120", "30", "150");
        assertProjectionAmounts(restored, "2026-09", "1001", "120", "30", "150");
        assertThat(jdbc.queryForObject("select count(*) from account_period_balance where ledger_id = ? and finalized_at is not null",
                Integer.class, restored)).isPositive();

        postRestoreFixture(owner, restored, "2026-10", "40");
        drainProjection();
        assertProjectionAmounts(restored, "2026-10", "100101", "150", "40", "190");
        assertThat(reports.dimensionLedger(owner.id(), restored, new DimensionLedgerRequests.Query(
                "2026-10", "2026-10", cash, "CNY", List.of(), List.of(), 1, 50)).projectionStatus()).isEqualTo("READY");
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void rollsBackBothProjectionsOnAuxiliaryFailureThenExposesFailureAndAllowsRetry() {
        var owner = user(UUID.randomUUID());
        UUID restored = restoreLedger(owner, restoreFixture(owner));
        jdbc.execute("""
                create function reject_restore_dimension() returns trigger language plpgsql as $$
                begin raise exception 'injected auxiliary failure'; end $$
                """);
        jdbc.execute("create trigger reject_restore_dimension before insert on dimension_period_balance "
                + "for each row when (new.ledger_id = '" + restored + "'::uuid) execute function reject_restore_dimension()");
        try {
            assertThatThrownBy(() -> rebuildJobs.processNextJob()).hasMessageContaining("injected auxiliary failure");
            assertThat(count("account_period_balance", restored)).isZero();
            assertThat(count("dimension_period_balance", restored)).isZero();
            rebuildJobs.failRunningJob();
            assertThat(projectionStatus.status(restored, "2026-09").status()).isEqualTo("FAILED");
            assertAuxiliaryUnavailable(owner, restored, ledgers.accountId(restored, "100101"));
            assertThat(reports.trialBalance(owner.id(), restored, "2026-09").stream()
                    .filter(line -> line.code().equals("100101")).findFirst().orElseThrow().closingDebit())
                    .isEqualByComparingTo("150");
        } finally {
            jdbc.execute("drop trigger if exists reject_restore_dimension on dimension_period_balance");
            jdbc.execute("drop function if exists reject_restore_dimension()");
        }
        rebuildService.request(owner.id(), restored, new BalanceRebuildRequests.Create(null, null, "retry restore initialization"));
        drainRebuilds(restored);
        assertProjectionAmounts(restored, "2026-09", "100101", "120", "30", "150");
    }

    @Test
    void rebuildsFromFactsWhenBothPrecedingProjectionsAndInitializationStatesAreMissing() {
        var owner = user(UUID.randomUUID());
        UUID ledger = restoreFixture(owner);
        drainProjection();
        jdbc.update("delete from account_period_balance where ledger_id = ?", ledger);
        jdbc.update("delete from dimension_period_balance where ledger_id = ?", ledger);
        jdbc.update("delete from balance_projection_state where ledger_id = ?", ledger);
        postRestoreFixture(owner, ledger, "2026-10", "40");
        drainProjection();
        assertProjectionAmounts(ledger, "2026-10", "100101", "150", "40", "190");
        assertThat(projectionStatus.status(ledger, "2026-09").fresh()).isTrue();
    }

    @Test
    void preservesLegitimateSparseZeroHistoryWhenInitializationIsReady() {
        var owner = user(UUID.randomUUID());
        UUID ledger = ledgers.create(owner, createRequest("ready zero history")).id();
        projectionStatus.initializeRestoredLedger(ledger, owner.id());
        drainRebuilds(ledger);
        UUID cash = ledgers.accountId(ledger, "1001");
        jdbc.update("""
                insert into account_period_balance (ledger_id, period_id, account_id, version)
                values (?, ?, ?, 37)
                """, ledger, ledgers.periodId(ledger, "2026-01"), cash);
        vouchers.create(owner.id(), ledger, new VoucherRequests.Create(
                ledgers.periodId(ledger, "2026-10"), LocalDate.of(2026, 10, 15), "记", "1", "zero history", List.of(
                new VoucherRequests.Line(cash, "DEBIT", "CNY", new BigDecimal("40"), BigDecimal.ONE, "cash", cashItem(ledger), null, null, null),
                new VoucherRequests.Line(ledgers.accountId(ledger, "3001"), "CREDIT", "CNY", new BigDecimal("40"), BigDecimal.ONE, "capital"))));
        drainProjection();
        assertThat(jdbc.queryForObject("select version from account_period_balance where ledger_id = ? and period_id = ? and account_id = ?",
                Long.class, ledger, ledgers.periodId(ledger, "2026-01"), cash)).isEqualTo(37);
        assertProjectionAmounts(ledger, "2026-10", "1001", "0", "40", "40");
    }


    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void rollsBackRestoredFactsAndAttachmentsIfInitializationCannotBeRegistered() throws Exception {
        String name = "restore registration failure " + UUID.randomUUID();
        Path storage = Path.of("target/ledger-backup-test-files");
        Files.createDirectories(storage);
        java.util.Set<String> before;
        try (var files = Files.list(storage)) { before = files.map(path -> path.getFileName().toString()).collect(java.util.stream.Collectors.toSet()); }
        assertThatThrownBy(() -> new TransactionTemplate(transactions).execute(status -> {
            var owner = user(UUID.randomUUID());
            UUID source = ledgers.create(owner, createRequest(name)).id();
            documents.upload(owner.id(), source, "rollback.txt", "text/plain", 3, new ByteArrayInputStream(new byte[]{1, 2, 3}));
            byte[] archive = backups.backup(owner.id(), source);
            jdbc.execute("""
                    create function reject_restore_job() returns trigger language plpgsql as $$
                    begin raise exception 'injected restore registration failure'; end $$
                    """);
            jdbc.execute("create trigger reject_restore_job before insert on balance_rebuild_job for each row execute function reject_restore_job()");
            return backups.restore(owner, name + " restored", archive.length, new ByteArrayInputStream(archive));
        })).isInstanceOf(ApiProblemException.class);
        assertThat(jdbc.queryForObject("select count(*) from ledger where name in (?, ?)", Integer.class, name, name + " restored")).isZero();
        try (var files = Files.list(storage)) {
            assertThat(files.map(path -> path.getFileName().toString()).collect(java.util.stream.Collectors.toSet())).isEqualTo(before);
        }
    }

    private UUID restoreFixture(CurrentUserResolver.ResolvedUser owner) {
        UUID ledger = ledgers.create(owner, createRequest("restore projection fixture " + UUID.randomUUID())).id();
        UUID cash = ledgers.createAccount(owner.id(), ledger, new LedgerRequests.AccountCreate("100101", "Cash leaf", "CURRENT_ASSET", "DEBIT")).id();
        UUID january = ledgers.periodId(ledger, "2026-01");
        ledgers.replaceOpeningBalances(owner.id(), ledger, List.of(
                new LedgerRequests.OpeningBalanceLine(cash, january, "CNY", "", new BigDecimal("100"), BigDecimal.ZERO, BigDecimal.ONE),
                new LedgerRequests.OpeningBalanceLine(ledgers.accountId(ledger, "3001"), january, "CNY", "", BigDecimal.ZERO, new BigDecimal("100"), BigDecimal.ONE)));
        ledgers.confirmOpeningBalances(owner.id(), ledger);
        postRestoreFixture(owner, ledger, "2026-01", "20");
        postRestoreFixture(owner, ledger, "2026-09", "30");
        return ledger;
    }

    private void postRestoreFixture(CurrentUserResolver.ResolvedUser owner, UUID ledger, String period, String amount) {
        vouchers.create(owner.id(), ledger, new VoucherRequests.Create(ledgers.periodId(ledger, period), LocalDate.parse(period + "-15"),
                "记", "1", "restore facts", List.of(
                new VoucherRequests.Line(ledgers.accountId(ledger, "100101"), "DEBIT", "CNY", new BigDecimal(amount), BigDecimal.ONE, "cash", cashItem(ledger), null, null, null),
                new VoucherRequests.Line(ledgers.accountId(ledger, "3001"), "CREDIT", "CNY", new BigDecimal(amount), BigDecimal.ONE, "capital"))));
    }

    private UUID restoreLedger(CurrentUserResolver.ResolvedUser owner, UUID source) {
        byte[] archive = backups.backup(owner.id(), source);
        return backups.restore(owner, null, archive.length, new ByteArrayInputStream(archive)).id();
    }

    private void drainRebuilds(UUID ledger) {
        for (int i = 0; i < 100 && !projectionStatus.status(ledger, "2026-12").fresh(); i++) {
            assertThat(rebuildJobs.processNextJob()).isTrue();
        }
        assertThat(projectionStatus.status(ledger, "2026-12").fresh()).isTrue();
    }

    private void drainProjection() {
        for (int i = 0; i < 100; i++) { if (!projection.applyPendingBatch(100)) { return; } }
        throw new AssertionError("projection did not drain");
    }

    private void assertAuxiliaryUnavailable(CurrentUserResolver.ResolvedUser owner, UUID ledger, UUID cash) {
        assertThatThrownBy(() -> reports.dimensionLedger(owner.id(), ledger, new DimensionLedgerRequests.Query(
                "2026-09", "2026-09", cash, "CNY", List.of(), List.of(), 1, 50)))
                .isInstanceOfSatisfying(ApiProblemException.class, error -> assertThat(error.code()).isEqualTo("BALANCE_PROJECTION_NOT_READY"));
    }

    private void assertProjectionAmounts(UUID ledger, String period, String code, String opening, String movement, String closing) {
        UUID account = ledgers.accountId(ledger, code);
        var expected = List.of(opening, "0", movement, "0", movement, "0", closing, "0").stream().map(BigDecimal::new).toList();
        List<BigDecimal> actual = jdbc.queryForObject("""
                select opening_debit_base, opening_credit_base, period_debit_base, period_credit_base,
                    operating_debit_base, operating_credit_base, closing_debit_base, closing_credit_base
                from account_period_balance where ledger_id = ? and period_id = ? and account_id = ?
                """, (rs, row) -> java.util.stream.IntStream.rangeClosed(1, 8).mapToObj(column -> {
                    try { return rs.getBigDecimal(column); } catch (java.sql.SQLException error) { throw new IllegalStateException(error); }
                }).toList(), ledger, ledgers.periodId(ledger, period), account);
        assertThat(actual).usingElementComparator(BigDecimal::compareTo).containsExactlyElementsOf(expected);
        if (Boolean.TRUE.equals(jdbc.queryForObject("select not exists (select 1 from ledger_account where ledger_id = ? and parent_id = ?)",
                Boolean.class, ledger, account))) {
            List<BigDecimal> auxiliary = jdbc.queryForObject("""
                    select sum(opening_debit_base), sum(opening_credit_base), sum(period_debit_base), sum(period_credit_base),
                        sum(operating_debit_base), sum(operating_credit_base), sum(closing_debit_base), sum(closing_credit_base)
                    from dimension_period_balance where ledger_id = ? and period_id = ? and account_id = ?
                    """, (rs, row) -> java.util.stream.IntStream.rangeClosed(1, 8).mapToObj(column -> {
                        try { return rs.getBigDecimal(column); } catch (java.sql.SQLException error) { throw new IllegalStateException(error); }
                    }).toList(), ledger, ledgers.periodId(ledger, period), account);
            assertThat(auxiliary).usingElementComparator(BigDecimal::compareTo).containsExactlyElementsOf(expected);
        }
    }

    @Test
    void backsUpAndRestoresBusinessDataAndAttachmentsIntoANewLedger() {
        CurrentUserResolver.ResolvedUser owner = user(UUID.randomUUID());
        UUID sourceId = ledgers.create(owner, createRequest("源账套")).id();
        CurrentUserResolver.ResolvedUser agent = new CurrentUserResolver.ResolvedUser(
                UUID.randomUUID(), "test", UUID.randomUUID().toString(), "Agent", null, UserType.AGENT);
        identities.ensureUser(agent);
        ledgers.addMember(owner.id(), sourceId, new LedgerRequests.AddMember(agent.id(), LedgerRole.AGENT));
        experiences.create(agent.id(), new ExperienceRequests.Create(
                ExperienceScope.LEDGER, sourceId, "账套经验", "差旅费进入管理费用", List.of("差旅")));
        byte[] attachment = new byte[]{(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10};
        documents.upload(owner.id(), sourceId, "receipt.png", "image/png", attachment.length,
                new ByteArrayInputStream(attachment));
        vouchers.create(owner.id(), sourceId, new VoucherRequests.Create(
                ledgers.periodId(sourceId, "2026-01"), LocalDate.of(2026, 1, 15),
                "GENERAL", "1", "backup test", List.of(
                new VoucherRequests.Line(ledgers.accountId(sourceId, "1001"), "DEBIT", "CNY",
                        new BigDecimal("100"), BigDecimal.ONE, "debit",
                        cashItem(sourceId), null, null, null),
                new VoucherRequests.Line(ledgers.accountId(sourceId, "3001"), "CREDIT", "CNY",
                        new BigDecimal("100"), BigDecimal.ONE, "credit"))));
        jdbc.update("""
                insert into agent_tool_audit
                    (id, tool_name, ledger_id, actor_id, trace_id, input_hash, result_hash,
                     outcome, error_code, duration_ms)
                values (?, 'get_ledger_context', ?, ?, 'backup-trace', 'input', null,
                        'SUCCESS', null, 19)
                """, UUID.randomUUID(), sourceId, owner.id());

        byte[] archive = backups.backup(owner.id(), sourceId);
        LedgerResponses.Ledger restored = backups.restore(
                owner, null, archive.length, new ByteArrayInputStream(archive));

        assertThat(restored.id()).isNotEqualTo(sourceId);
        assertThat(restored.name()).isEqualTo("源账套（恢复）");
        assertThat(ledgers.role(owner.id(), restored.id())).isEqualTo(LedgerRole.OWNER);
        for (String table : BUSINESS_TABLES) {
            assertThat(count(table, restored.id()))
                    .as("restored row count for %s", table)
                    .isEqualTo(count(table, sourceId));
        }
        List<UUID> sourceAccounts = ids("ledger_account", sourceId);
        List<UUID> restoredAccounts = ids("ledger_account", restored.id());
        assertThat(restoredAccounts).doesNotContainAnyElementsOf(sourceAccounts);
        assertThat(jdbc.queryForObject("""
                select count(*) from ledger_account
                where ledger_id = ? and standard_account_key is null
                """, Integer.class, restored.id())).isZero();
        assertThat(jdbc.queryForObject("select title from accounting_experience where ledger_id = ?",
                String.class, restored.id())).isEqualTo("账套经验");
        assertThat(jdbc.queryForMap("""
                select result_hash, duration_ms from agent_tool_audit
                where ledger_id = ? and trace_id = 'backup-trace'
                """, restored.id())).containsEntry("result_hash", null)
                .containsEntry("duration_ms", 19L);

        UUID restoredDocumentId = ids("document", restored.id()).getFirst();
        assertThat(documents.content(owner.id(), restored.id(), restoredDocumentId).bytes())
                .containsExactly(attachment);
    }

    @Test
    void onlyAnOwnerCanDownloadABackup() {
        CurrentUserResolver.ResolvedUser owner = user(UUID.randomUUID());
        CurrentUserResolver.ResolvedUser viewer = user(UUID.randomUUID());
        UUID ledgerId = ledgers.create(owner, createRequest("权限测试")).id();
        identities.ensureUser(viewer);
        ledgers.addMember(owner.id(), ledgerId, new LedgerRequests.AddMember(viewer.id(), LedgerRole.VIEWER));

        assertThatThrownBy(() -> backups.backup(viewer.id(), ledgerId))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        exception -> assertThat(exception.code()).isEqualTo("INSUFFICIENT_LEDGER_ROLE"));
    }

    @Test
    void restoresVersionOneBackupsWithoutExperienceTable() throws Exception {
        CurrentUserResolver.ResolvedUser owner = user(UUID.randomUUID());
        UUID sourceId = ledgers.create(owner, createRequest("旧格式账套")).id();
        jdbc.update("""
                insert into agent_tool_audit
                    (id, tool_name, ledger_id, actor_id, trace_id, input_hash, result_hash,
                     outcome, error_code, duration_ms)
                values (?, 'get_ledger', ?, ?, 'legacy-audit', 'input', 'legacy-result',
                        'SUCCESS', null, 23)
                """, UUID.randomUUID(), sourceId, owner.id());
        byte[] versionOne = downgradeToVersionOne(backups.backup(owner.id(), sourceId));

        LedgerResponses.Ledger restored = backups.restore(
                owner, null, versionOne.length, new ByteArrayInputStream(versionOne));

        assertThat(restored.id()).isNotEqualTo(sourceId);
        assertThat(count("accounting_experience", restored.id())).isZero();
        assertThat(jdbc.queryForMap("""
                select result_hash, duration_ms from agent_tool_audit
                where ledger_id = ? and trace_id = 'legacy-audit'
                """, restored.id())).containsEntry("result_hash", "legacy-result")
                .containsEntry("duration_ms", 0L);
    }

    @Test
    void restoresVersionTwoBackupsAndBackfillsDimensionPointers() throws Exception {
        CurrentUserResolver.ResolvedUser owner = user(UUID.randomUUID());
        UUID sourceId = ledgers.create(owner, createRequest("V2账套")).id();
        UUID periodId = ledgers.periodId(sourceId, "2026-01");
        ledgers.replaceOpeningBalances(owner.id(), sourceId, List.of(
                new LedgerRequests.OpeningBalanceLine(
                        ledgers.accountId(sourceId, "1001"), periodId, "CNY", "",
                        new BigDecimal("10"), BigDecimal.ZERO, BigDecimal.ONE),
                new LedgerRequests.OpeningBalanceLine(
                        ledgers.accountId(sourceId, "3001"), periodId, "CNY", "",
                        BigDecimal.ZERO, new BigDecimal("10"), BigDecimal.ONE)));
        vouchers.create(owner.id(), sourceId, new VoucherRequests.Create(
                ledgers.periodId(sourceId, "2026-01"), LocalDate.of(2026, 1, 15),
                "GENERAL", "V2", "legacy dimensions", List.of(
                new VoucherRequests.Line(ledgers.accountId(sourceId, "1001"), "DEBIT", "CNY",
                        new BigDecimal("10"), BigDecimal.ONE, "debit",
                        cashItem(sourceId), null, null, null),
                new VoucherRequests.Line(ledgers.accountId(sourceId, "3001"), "CREDIT", "CNY",
                        new BigDecimal("10"), BigDecimal.ONE, "credit"))));
        byte[] versionTwo = downgrade(backups.backup(owner.id(), sourceId), 2);

        LedgerResponses.Ledger restored = backups.restore(
                owner, null, versionTwo.length, new ByteArrayInputStream(versionTwo));

        assertThat(jdbc.queryForObject("""
                select count(*) from voucher_line
                where ledger_id = ? and dimension_combination_id is null
                """, Integer.class, restored.id())).isZero();
        assertThat(count("dimension_combination", restored.id())).isGreaterThan(0);
        assertThat(jdbc.queryForObject("""
                select count(*) from opening_balance balance
                join dimension_combination combination
                  on combination.ledger_id = balance.ledger_id
                 and combination.id = balance.dimension_combination_id
                where balance.ledger_id = ?
                  and combination.kind = 'STRUCTURED' and combination.canonical_key = 'v1;'
                """, Integer.class, restored.id())).isEqualTo(2);
        assertThat(jdbc.queryForObject("""
                select count(*) from dimension_combination
                where ledger_id = ? and canonical_key = 'legacy-v1;' || md5('v1;')
                """, Integer.class, restored.id())).isZero();
    }

    @Test
    void restoresVersionThreeStructuredCombinationIdentityUsingRemappedMembers() throws Exception {
        CurrentUserResolver.ResolvedUser owner = user(UUID.randomUUID());
        UUID sourceId = ledgers.create(owner, createRequest("V3 structured dimensions")).id();
        LedgerResponses.DimensionType sourceType = ledgers.listDimensionTypes(owner.id(), sourceId).stream()
                .filter(type -> type.code().equals("CUSTOMER")).findFirst().orElseThrow();
        LedgerResponses.DimensionValue sourceValue = ledgers.createDimensionValue(
                owner.id(), sourceId, sourceType.id(),
                new LedgerRequests.DimensionValueCreate("RESTORE-C001", "Restore customer"));
        LedgerResponses.Account sourceReceivable = ledgers.createAccount(owner.id(), sourceId,
                new LedgerRequests.AccountCreate(
                        "1197", "Restore receivable", "ASSET.ACCOUNTS_RECEIVABLE", "CURRENT_ASSET", "DEBIT",
                        null, false, null, false, null,
                        List.of(new LedgerRequests.DimensionRequirement(sourceType.id(), true))));
        UUID sourcePeriodId = ledgers.periodId(sourceId, "2026-01");
        ledgers.replaceOpeningBalances(owner.id(), sourceId, List.of(
                new LedgerRequests.OpeningBalanceLine(
                        sourceReceivable.id(), sourcePeriodId, "CNY", null,
                        new BigDecimal("25.00"), BigDecimal.ZERO, BigDecimal.ONE,
                        List.of(new LedgerRequests.OpeningBalanceDimension(
                                sourceType.id(), sourceValue.id()))),
                new LedgerRequests.OpeningBalanceLine(
                        ledgers.accountId(sourceId, "3001"), sourcePeriodId, "CNY", "",
                        BigDecimal.ZERO, new BigDecimal("25.00"), BigDecimal.ONE)));

        byte[] archive = downgrade(backups.backup(owner.id(), sourceId), 3);
        LedgerResponses.Ledger restored = backups.restore(
                owner, null, archive.length, new ByteArrayInputStream(archive));

        assertThat(jdbc.queryForObject("""
                select count(*) from report_formula_snapshot
                where ledger_id = ? and schema_version = 1 and formula_kind <> 'LEGACY'
                """, Integer.class, restored.id())).isEqualTo(3);
        assertThat(count("report_formula_revision", restored.id())).isEqualTo(2);

        LedgerResponses.DimensionType restoredType = ledgers.listDimensionTypes(owner.id(), restored.id()).stream()
                .filter(type -> type.code().equals("CUSTOMER")).findFirst().orElseThrow();
        LedgerResponses.DimensionValue restoredValue = ledgers
                .listDimensionValues(owner.id(), restored.id(), restoredType.id()).stream()
                .filter(value -> value.code().equals("RESTORE-C001")).findFirst().orElseThrow();
        UUID restoredReceivableId = ledgers.accountId(restored.id(), "1197");
        UUID restoredPeriodId = ledgers.periodId(restored.id(), "2026-01");
        String expectedCanonical = "v1;" + restoredType.id() + "=" + restoredValue.id() + ";";
        Map<String, Object> restoredCombination = jdbc.queryForMap("""
                select combination.id, combination.canonical_key, combination.dimension_key
                from dimension_combination combination
                join dimension_combination_member member
                  on member.ledger_id = combination.ledger_id
                 and member.combination_id = combination.id
                where combination.ledger_id = ?
                  and member.dimension_type_id = ? and member.dimension_value_id = ?
                """, restored.id(), restoredType.id(), restoredValue.id());
        UUID restoredCombinationId = (UUID) restoredCombination.get("id");
        assertThat(restoredCombination.get("canonical_key")).isEqualTo(expectedCanonical);
        assertThat(restoredCombination.get("dimension_key"))
                .isEqualTo(jdbc.queryForObject("select md5(?)", String.class, expectedCanonical));
        assertThat(restoredCombination.get("canonical_key").toString())
                .doesNotContain(sourceType.id().toString(), sourceValue.id().toString());
        assertThat(jdbc.queryForObject("""
                select count(*)
                from opening_balance balance
                join opening_balance_dimension relation
                  on relation.ledger_id = balance.ledger_id
                 and relation.opening_balance_id = balance.id
                where balance.ledger_id = ? and balance.account_id = ?
                  and balance.dimension_combination_id = ?
                  and relation.dimension_type_id = ? and relation.dimension_value_id = ?
                """, Integer.class, restored.id(), restoredReceivableId, restoredCombinationId,
                restoredType.id(), restoredValue.id())).isEqualTo(1);

        int combinationCount = count("dimension_combination", restored.id());
        ledgers.replaceOpeningBalances(owner.id(), restored.id(), List.of(
                new LedgerRequests.OpeningBalanceLine(
                        restoredReceivableId, restoredPeriodId, "CNY", null,
                        new BigDecimal("30.00"), BigDecimal.ZERO, BigDecimal.ONE,
                        List.of(new LedgerRequests.OpeningBalanceDimension(
                                restoredType.id(), restoredValue.id()))),
                new LedgerRequests.OpeningBalanceLine(
                        ledgers.accountId(restored.id(), "3001"), restoredPeriodId, "CNY", "",
                        BigDecimal.ZERO, new BigDecimal("30.00"), BigDecimal.ONE)));

        assertThat(count("dimension_combination", restored.id())).isEqualTo(combinationCount);
        assertThat(jdbc.queryForObject("""
                select dimension_combination_id from opening_balance
                where ledger_id = ? and account_id = ?
                """, UUID.class, restored.id(), restoredReceivableId)).isEqualTo(restoredCombinationId);
    }

    @Test
    void rejectsZipEntriesThatEscapeTheArchiveRoot() throws Exception {
        byte[] archive;
        try (ByteArrayOutputStream output = new ByteArrayOutputStream();
             ZipOutputStream zip = new ZipOutputStream(output)) {
            zip.putNextEntry(new ZipEntry("../manifest.json"));
            zip.write("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.finish();
            archive = output.toByteArray();
        }

        CurrentUserResolver.ResolvedUser actor = user(UUID.randomUUID());
        assertThatThrownBy(() -> backups.restore(
                actor, null, archive.length, new ByteArrayInputStream(archive)))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        exception -> assertThat(exception.code()).isEqualTo("LEDGER_BACKUP_INVALID"));
    }

    @Test
    void legacyBackupRestoreProvisionsDetailedCashFlowTemplate() throws Exception {
        CurrentUserResolver.ResolvedUser owner = user(UUID.randomUUID());
        UUID sourceId = ledgers.create(owner, createRequest("pre-cash-flow")).id();
        // 把源账套回退成功能上线前的形态：三个粗分类项目、无 CASH_FLOW 公式。
        jdbc.update("""
                delete from report_formula_revision
                where formula_id in (
                    select id from report_formula_snapshot where ledger_id = ? and code = 'CASH_FLOW')
                """, sourceId);
        jdbc.update("delete from report_formula_snapshot where ledger_id = ? and code = 'CASH_FLOW'", sourceId);
        jdbc.update("delete from cash_flow_item where ledger_id = ?", sourceId);
        jdbc.update("""
                insert into cash_flow_item (id, ledger_id, code, name, is_template)
                values (?, ?, 'OPERATING', '经营活动产生的现金流量', true),
                       (?, ?, 'INVESTING', '投资活动产生的现金流量', true),
                       (?, ?, 'FINANCING', '筹资活动产生的现金流量', true)
                """, UUID.randomUUID(), sourceId, UUID.randomUUID(), sourceId, UUID.randomUUID(), sourceId);

        byte[] archive = downgrade(backups.backup(owner.id(), sourceId), 4);
        LedgerResponses.Ledger restored = backups.restore(
                owner, null, archive.length, new ByteArrayInputStream(archive));

        assertThat(jdbc.queryForObject("""
                select count(*) from cash_flow_item
                where ledger_id = ? and status = 'ACTIVE'
                """, Integer.class, restored.id())).isEqualTo(16);
        assertThat(jdbc.queryForObject("""
                select count(*) from cash_flow_item
                where ledger_id = ? and status = 'INACTIVE' and code in ('OPERATING','INVESTING','FINANCING')
                """, Integer.class, restored.id())).isEqualTo(3);
        assertThat(jdbc.queryForObject("""
                select count(*) from report_formula_snapshot
                where ledger_id = ? and code = 'CASH_FLOW' and schema_version = 1 and published_version = 1
                """, Integer.class, restored.id())).isEqualTo(1);
        assertThat(formulas.findPublishedVersion(restored.id(), "CASH_FLOW", 1)).isPresent();
        // 幂等：再次补齐不产生额外行或版本。
        cashFlowProvisioner.provision(restored.id());
        assertThat(jdbc.queryForObject("""
                select count(*) from cash_flow_item where ledger_id = ? and status = 'ACTIVE'
                """, Integer.class, restored.id())).isEqualTo(16);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void remapsVoucherAuditSnapshotsAndFormulaAccountIdsAcrossPublishedDraftAndHistory() throws Exception {
        CurrentUserResolver.ResolvedUser owner = user(UUID.randomUUID());
        UUID sourceId = ledgers.create(owner, createRequest("审计与公式恢复测试-" + UUID.randomUUID())).id();
        UUID sourcePeriodId = ledgers.periodId(sourceId, "2026-01");
        LedgerResponses.DimensionType sourceCustomer = ledgers.listDimensionTypes(owner.id(), sourceId).stream()
                .filter(type -> "CUSTOMER".equals(type.code())).findFirst().orElseThrow();
        LedgerResponses.DimensionValue sourceCustomerValue = ledgers.createDimensionValue(
                owner.id(), sourceId, sourceCustomer.id(),
                new LedgerRequests.DimensionValueCreate("B2-C01", "备份测试客户"));
        UUID sourceCashItem = cashItem(sourceId);
        LedgerResponses.Account customAsset = ledgers.createAccount(owner.id(), sourceId,
                new LedgerRequests.AccountCreate(
                        "1418", "专项资产科目", "ASSET.ACCOUNTS_RECEIVABLE", "CURRENT_ASSET", "DEBIT",
                        null, false, null, false, null,
                        List.of(new LedgerRequests.DimensionRequirement(sourceCustomer.id(), true))));
        UUID sourceCashId = ledgers.accountId(sourceId, "1001");

        // 1. 创建并修改凭证，产生含期间、科目、现金流和维度的历史审计快照。
        var v1 = vouchers.create(owner.id(), sourceId, new VoucherRequests.Create(
                sourcePeriodId, LocalDate.of(2026, 1, 10), "记", "1", "第一版摘要", List.of(
                new VoucherRequests.Line(customAsset.id(), "DEBIT", "CNY", new BigDecimal("100"), BigDecimal.ONE,
                        "专项借方", null, null, null,
                        List.of(new VoucherRequests.Dimension(sourceCustomer.id(), sourceCustomerValue.id()))),
                new VoucherRequests.Line(sourceCashId, "CREDIT", "CNY", new BigDecimal("100"), BigDecimal.ONE,
                        "现金贷方", sourceCashItem, null, null, null))));
        int firstPostedRevision = vouchers.listRevisions(owner.id(), sourceId, v1.id()).stream()
                .filter(rev -> "POST".equals(rev.action()))
                .mapToInt(com.example.accounting.voucher.VoucherResponses.Revision::revision)
                .max().orElseThrow();
        var v2 = vouchers.update(owner.id(), sourceId, v1.id(), new VoucherRequests.Update(
                v1.version(), sourcePeriodId, v1.voucherDate(), v1.voucherType(), v1.voucherNumber(), "第二版摘要",
                List.of(
                        new VoucherRequests.Line(customAsset.id(), "DEBIT", "CNY", new BigDecimal("250"),
                                BigDecimal.ONE, "专项借方更新", null, null, null,
                                List.of(new VoucherRequests.Dimension(sourceCustomer.id(), sourceCustomerValue.id()))),
                        new VoucherRequests.Line(sourceCashId, "CREDIT", "CNY", new BigDecimal("250"),
                                BigDecimal.ONE, "现金贷方更新", sourceCashItem, null, null, null))));

        // 记录一条包含已删除历史科目 UUID 的审计快照，验证恢复时保留该历史标识且不按名称/编码猜测。
        UUID deletedAccountId = UUID.randomUUID();
        UUID deletedVoucherId = UUID.randomUUID();
        jdbc.update("""
                insert into audit_revision (id, ledger_id, aggregate_type, aggregate_id, revision, action,
                    actor_id, before_data, after_data)
                values (?, ?, 'VOUCHER', ?, 1, 'DELETE', ?, ?::jsonb, '{}'::jsonb)
                """, UUID.randomUUID(), sourceId, deletedVoucherId, owner.id(),
                """
                {"id":"%s","ledgerId":"%s","periodId":"%s","summary":"1001 库存现金","lines":[{"id":"%s","lineNo":1,"accountId":"%s","originalAmount":12.34,"dimensions":[]}]}
                """.formatted(deletedVoucherId, sourceId, sourcePeriodId, UUID.randomUUID(), deletedAccountId));

        // 2. 发布使用具体 ACCOUNT_ID 的公式 v2 与 v3，并保留使用具体 ACCOUNT_ID 的草稿。
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        var draftV2 = formulaService.createDraft(owner.id(), sourceId, "BALANCE_SHEET");
        int initialPublishedVersion = formulaService.workspace(owner.id(), sourceId, "BALANCE_SHEET").publishedVersion();
        String targetLineKey = "bs-1";

        var exprV2 = Map.of(
                "type", "ACCOUNT_AMOUNT",
                "operation", "ACCOUNT_BALANCE",
                "side", "DEBIT",
                "accounts", List.of(
                        Map.of("type", ReportFormulaDefinition.REF_STANDARD_ACCOUNT_KEY, "value", "ASSET.CASH"),
                        Map.of("type", ReportFormulaDefinition.REF_ACCOUNT_ID, "value", customAsset.id().toString())));
        draftV2 = formulaService.updateDraft(owner.id(), sourceId, "BALANCE_SHEET",
                new ReportFormulaRequests.DraftUpdate(draftV2.version(),
                        List.of(new ReportFormulaRequests.LineEdit(targetLineKey, "货币及专项资产", exprV2)), null));
        drainProjection();
        formulaService.preview(owner.id(), sourceId, "BALANCE_SHEET",
                new ReportFormulaRequests.PreviewRequest(draftV2.version(), "2026-01", null, null));
        var publishedV2 = formulaService.publish(owner.id(), sourceId, "BALANCE_SHEET",
                new ReportFormulaRequests.PublishRequest(initialPublishedVersion, draftV2.version(), true));

        var draftV3 = formulaService.createDraft(owner.id(), sourceId, "BALANCE_SHEET");
        var exprV3 = Map.of(
                "type", "ACCOUNT_AMOUNT",
                "operation", "ACCOUNT_BALANCE",
                "side", "DEBIT",
                "accounts", List.of(
                        Map.of("type", ReportFormulaDefinition.REF_ACCOUNT_ID, "value", customAsset.id().toString())));
        draftV3 = formulaService.updateDraft(owner.id(), sourceId, "BALANCE_SHEET",
                new ReportFormulaRequests.DraftUpdate(draftV3.version(),
                        List.of(new ReportFormulaRequests.LineEdit(targetLineKey, "专项汇总行", exprV3)), null));
        formulaService.preview(owner.id(), sourceId, "BALANCE_SHEET",
                new ReportFormulaRequests.PreviewRequest(draftV3.version(), "2026-01", null, null));
        var publishedV3 = formulaService.publish(owner.id(), sourceId, "BALANCE_SHEET",
                new ReportFormulaRequests.PublishRequest(publishedV2.publishedVersion(), draftV3.version(), true));

        var pendingDraft = formulaService.createDraft(owner.id(), sourceId, "BALANCE_SHEET");
        pendingDraft = formulaService.updateDraft(owner.id(), sourceId, "BALANCE_SHEET",
                new ReportFormulaRequests.DraftUpdate(pendingDraft.version(),
                        List.of(new ReportFormulaRequests.LineEdit(targetLineKey, "草稿专用行", exprV2)), null));

        StatutoryReportResponses.Statement sourceStatement =
                reports.statutoryStatement(owner.id(), sourceId, "balance-sheet", "2026-01");

        // 3. 备份并恢复到新账套。
        byte[] archive = backups.backup(owner.id(), sourceId);
        LedgerResponses.Ledger restored = backups.restore(
                owner, "恢复后的测试账套", archive.length, new ByteArrayInputStream(archive));
        drainRebuilds(restored.id());

        UUID restoredCustomAccountId = ledgers.accountId(restored.id(), "1418");
        UUID restoredPeriodId = ledgers.periodId(restored.id(), "2026-01");
        UUID restoredCashItem = cashItem(restored.id());
        LedgerResponses.DimensionType restoredCustomer = ledgers.listDimensionTypes(owner.id(), restored.id()).stream()
                .filter(type -> "CUSTOMER".equals(type.code())).findFirst().orElseThrow();
        LedgerResponses.DimensionValue restoredCustomerValue = ledgers
                .listDimensionValues(owner.id(), restored.id(), restoredCustomer.id()).stream()
                .filter(value -> "B2-C01".equals(value.code())).findFirst().orElseThrow();

        // 3a. 报表金额与源账套一致。
        StatutoryReportResponses.Statement restoredStatement =
                reports.statutoryStatement(owner.id(), restored.id(), "balance-sheet", "2026-01");
        assertThat(restoredStatement.groups().getFirst().lines())
                .extracting(StatutoryReportResponses.Line::key, StatutoryReportResponses.Line::primaryAmount,
                        StatutoryReportResponses.Line::comparativeAmount)
                .containsExactlyElementsOf(sourceStatement.groups().getFirst().lines().stream()
                        .map(line -> org.assertj.core.groups.Tuple.tuple(
                                line.key(), line.primaryAmount(), line.comparativeAmount()))
                        .toList());

        // 3b. 公式已发布版本、草稿与历史版本均重映射 ACCOUNT_ID，保留 STANDARD_ACCOUNT_KEY 与用户文本；草稿可编辑、历史版本可回滚。
        ReportFormulaResponses.Workspace restoredWs = formulaService.workspace(owner.id(), restored.id(), "BALANCE_SHEET");
        assertThat(mapper.writeValueAsString(restoredWs.publishedDefinition()))
                .contains(restoredCustomAccountId.toString())
                .contains("专项汇总行")
                .doesNotContain(customAsset.id().toString());
        assertThat(restoredWs.draft()).isNotNull();
        assertThat(mapper.writeValueAsString(restoredWs.draft().definition()))
                .contains(restoredCustomAccountId.toString())
                .contains("ASSET.CASH")
                .contains("草稿专用行")
                .doesNotContain(customAsset.id().toString());
        var editedDraft = formulaService.updateDraft(owner.id(), restored.id(), "BALANCE_SHEET",
                new ReportFormulaRequests.DraftUpdate(restoredWs.draft().version(),
                        List.of(new ReportFormulaRequests.LineEdit(targetLineKey, "恢复后编辑草稿",
                                Map.of("type", "ACCOUNT_AMOUNT", "operation", "ACCOUNT_BALANCE", "side", "DEBIT",
                                        "accounts", List.of(Map.of("type", ReportFormulaDefinition.REF_ACCOUNT_ID,
                                                "value", restoredCustomAccountId.toString()))))), null));
        assertThat(editedDraft.version()).isGreaterThan(restoredWs.draft().version());

        var version2Info = formulaService.version(owner.id(), restored.id(), "BALANCE_SHEET", publishedV2.publishedVersion());
        assertThat(mapper.writeValueAsString(version2Info.definition()))
                .contains(restoredCustomAccountId.toString())
                .contains("ASSET.CASH")
                .doesNotContain(customAsset.id().toString());
        formulaService.deleteDraft(owner.id(), restored.id(), "BALANCE_SHEET");
        var rolledBackFormula = formulaService.rollback(owner.id(), restored.id(), "BALANCE_SHEET",
                publishedV2.publishedVersion(), new ReportFormulaRequests.RollbackRequest(publishedV3.publishedVersion()));
        assertThat(rolledBackFormula.publishedVersion()).isEqualTo(publishedV3.publishedVersion() + 1);

        // 3c. 恢复后可回退凭证修订，且所有引用均为新账套 ID。
        UUID restoredVoucherId = jdbc.queryForObject(
                "select id from voucher where ledger_id = ? and deleted_at is null", UUID.class, restored.id());
        var restoredRevisionVoucher = vouchers.restoreRevision(owner.id(), restored.id(), restoredVoucherId, firstPostedRevision);
        assertThat(restoredRevisionVoucher.summary()).isEqualTo("第一版摘要");
        assertThat(restoredRevisionVoucher.periodId()).isEqualTo(restoredPeriodId);
        assertThat(restoredRevisionVoucher.lines().get(0).accountId()).isEqualTo(restoredCustomAccountId);
        assertThat(restoredRevisionVoucher.lines().get(0).originalAmount()).isEqualByComparingTo("100");
        assertThat(restoredRevisionVoucher.lines().get(0).dimensions()).containsExactly(
                new com.example.accounting.voucher.VoucherResponses.Dimension(restoredCustomer.id(), restoredCustomerValue.id()));
        assertThat(restoredRevisionVoucher.lines().get(1).cashFlowItemId()).isEqualTo(restoredCashItem);

        // 3d. 已删除实体的历史标识保留用于审计查看，不猜测映射，且用户文本与历史金额不变。
        String deletedAuditBefore = jdbc.queryForObject("""
                select before_data::text from audit_revision
                where ledger_id = ? and aggregate_type = 'VOUCHER' and aggregate_id = ?
                """, String.class, restored.id(), deletedVoucherId);
        var deletedNode = mapper.readTree(deletedAuditBefore);
        assertThat(deletedNode.path("ledgerId").asText()).isEqualTo(restored.id().toString());
        assertThat(deletedNode.path("periodId").asText()).isEqualTo(restoredPeriodId.toString());
        assertThat(deletedNode.path("summary").asText()).isEqualTo("1001 库存现金");
        assertThat(deletedNode.path("lines").get(0).path("accountId").asText()).isEqualTo(deletedAccountId.toString());
        assertThat(deletedNode.path("lines").get(0).path("originalAmount").decimalValue()).isEqualByComparingTo("12.34");
    }

    @Test
    void enforcesSharedEntryCountAndTotalSizeLimitsOnBackupAndRestore() throws Exception {
        CurrentUserResolver.ResolvedUser owner = user(UUID.randomUUID());
        UUID ledgerId = ledgers.create(owner, createRequest("附件边界测试")).id();
        Path storage = Path.of("target/ledger-backup-test-files").toAbsolutePath().normalize();
        Files.createDirectories(storage);
        List<Path> createdFiles = new java.util.ArrayList<>();
        try {
            byte[] tiny = new byte[]{'o', 'k'};
            String tinySha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(tiny));
            Path tinyBase = storage.resolve("tiny-base-" + UUID.randomUUID() + ".bin");
            Files.write(tinyBase, tiny);
            createdFiles.add(tinyBase);

            // 998 个小附件 + manifest.json + data.json = 1,000 个条目，应可完整导出并恢复。
            for (int i = 0; i < 998; i++) {
                String key = "tiny-" + i + "-" + UUID.randomUUID() + ".bin";
                Path link = storage.resolve(key);
                Files.createLink(link, tinyBase);
                createdFiles.add(link);
                jdbc.update("""
                        insert into document (id, ledger_id, file_name, content_type, size_bytes, sha256,
                            object_key, status, created_by)
                        values (?, ?, ?, 'application/octet-stream', ?, ?, ?, 'UPLOADED', ?)
                        """, UUID.randomUUID(), ledgerId, "doc-" + i + ".bin", tiny.length, tinySha, key, owner.id());
            }
            byte[] archive998 = backups.backup(owner.id(), ledgerId);
            LedgerResponses.Ledger restored998 = backups.restore(
                    owner, "998附件恢复", archive998.length, new ByteArrayInputStream(archive998));
            assertThat(count("document", restored998.id())).isEqualTo(998);

            // 第 999 个附件使总条目达到 1,001，导出前直接拒绝。
            String extraKey = "tiny-999-" + UUID.randomUUID() + ".bin";
            Path extraLink = storage.resolve(extraKey);
            Files.createLink(extraLink, tinyBase);
            createdFiles.add(extraLink);
            jdbc.update("""
                    insert into document (id, ledger_id, file_name, content_type, size_bytes, sha256,
                        object_key, status, created_by)
                    values (?, ?, 'doc-999.bin', 'application/octet-stream', ?, ?, ?, 'UPLOADED', ?)
                    """, UUID.randomUUID(), ledgerId, tiny.length, tinySha, extraKey, owner.id());
            assertThatThrownBy(() -> backups.backup(owner.id(), ledgerId))
                    .isInstanceOfSatisfying(ApiProblemException.class, exception -> {
                        assertThat(exception.status()).isEqualTo(413);
                        assertThat(exception.code()).isEqualTo("LEDGER_BACKUP_TOO_LARGE");
                    });

            // 总大小边界：5 个 20 MiB 附件 + data.json 超过 100 MiB，读取附件累计超限时立即停止并拒绝。
            UUID sizeLedgerId = ledgers.create(owner, createRequest("容量边界测试")).id();
            byte[] twentyMiB = new byte[(int) LedgerBackupService.MAX_ATTACHMENT_BYTES];
            String bigSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(twentyMiB));
            Path bigFile = storage.resolve("big-base-" + UUID.randomUUID() + ".bin");
            Files.write(bigFile, twentyMiB);
            createdFiles.add(bigFile);
            for (int i = 0; i < 5; i++) {
                String key = "big-" + i + "-" + UUID.randomUUID() + ".bin";
                Path link = storage.resolve(key);
                Files.createLink(link, bigFile);
                createdFiles.add(link);
                jdbc.update("""
                        insert into document (id, ledger_id, file_name, content_type, size_bytes, sha256,
                            object_key, status, created_by)
                        values (?, ?, ?, 'application/octet-stream', ?, ?, ?, 'UPLOADED', ?)
                        """, UUID.randomUUID(), sizeLedgerId, "big-" + i + ".bin", twentyMiB.length, bigSha, key, owner.id());
            }
            // 第 6 个附件指向不存在的文件；设置更晚的创建时间使其排在最后，若导出在累计超过 100 MiB 时立即停止，则会返回 413 而不是 409。
            jdbc.update("""
                    insert into document (id, ledger_id, file_name, content_type, size_bytes, sha256,
                        object_key, status, created_at, created_by)
                    values (?, ?, 'missing-after-limit.bin', 'application/octet-stream', 10, ?, 'does-not-exist.bin',
                        'UPLOADED', now() + interval '10 seconds', ?)
                    """, UUID.randomUUID(), sizeLedgerId, tinySha, owner.id());

            assertThatThrownBy(() -> backups.backup(owner.id(), sizeLedgerId))
                    .isInstanceOfSatisfying(ApiProblemException.class, exception -> {
                        assertThat(exception.status()).isEqualTo(413);
                        assertThat(exception.code()).isEqualTo("LEDGER_BACKUP_TOO_LARGE");
                    });
        } finally {
            for (Path file : createdFiles) {
                Files.deleteIfExists(file);
            }
        }
    }

    private int count(String table, UUID ledgerId) {
        if ("report_formula_revision".equals(table)) {
            // The revision table carries no ledger_id; reach it through the snapshot.
            return jdbc.queryForObject("""
                    select count(*) from report_formula_revision revision
                    join report_formula_snapshot snapshot on snapshot.id = revision.formula_id
                    where snapshot.ledger_id = ?
                    """, Integer.class, ledgerId);
        }
        return jdbc.queryForObject("select count(*) from " + table + " where ledger_id = ?",
                Integer.class, ledgerId);
    }

    private List<UUID> ids(String table, UUID ledgerId) {
        return jdbc.queryForList("select id from " + table + " where ledger_id = ? order by id",
                UUID.class, ledgerId);
    }

    private byte[] downgradeToVersionOne(byte[] archive) throws Exception {
        return downgrade(archive, 1);
    }

    private byte[] downgrade(byte[] archive, int version) throws Exception {
        return rewriteArchive(archive, version, tables -> { });
    }

    private byte[] rewriteArchive(byte[] archive, int version, java.util.function.Consumer<ObjectNode> mutation) throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(archive))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                entries.put(entry.getName(), zip.readAllBytes());
            }
        }
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        ObjectNode data = (ObjectNode) mapper.readTree(entries.get("data.json"));
        ObjectNode tables = (ObjectNode) data.path("tables");
        if (version < 7) tables.remove("document_voucher_draft");
        if (version < 6) {
            tables.remove("period_closing_setting");
            tables.remove("period_closing_step");
        }
        if (version == 1) {
            tables.remove("accounting_experience");
        }
        if (version <= 2) {
            Map<String, String> combinationCanonicalKeys = new LinkedHashMap<>();
            tables.path("dimension_combination").forEach(row -> combinationCanonicalKeys.put(
                    row.path("id").asText(), row.path("canonical_key").asText()));
            tables.path("opening_balance").forEach(row -> {
                String canonical = combinationCanonicalKeys.get(row.path("dimension_combination_id").asText());
                if ("v1;".equals(canonical)) {
                    ((ObjectNode) row).put("dimension_key", "");
                } else if (canonical != null && canonical.startsWith("legacy-v1;")) {
                    ((ObjectNode) row).put("dimension_key", canonical.substring("legacy-v1;".length()));
                }
            });
            tables.remove("dimension_combination");
            tables.remove("dimension_combination_member");
            tables.remove("opening_balance_dimension");
            tables.path("opening_balance").forEach(
                    row -> ((ObjectNode) row).remove("dimension_combination_id"));
            tables.path("voucher_line").forEach(
                    row -> ((ObjectNode) row).remove("dimension_combination_id"));
        }
        if (version <= 3) {
            tables.remove("report_formula_revision");
            tables.remove("report_formula_account_reference");
        }
        if (version == 1) {
            data.path("tables").path("agent_tool_audit").forEach(
                    row -> ((ObjectNode) row).remove("duration_ms"));
        }
        mutation.accept(tables);
        byte[] dataBytes = mapper.writeValueAsBytes(data);
        ObjectNode manifest = (ObjectNode) mapper.readTree(entries.get("manifest.json"));
        manifest.put("version", version);
        manifest.put("dataSha256", HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(dataBytes)));
        entries.put("data.json", dataBytes);
        entries.put("manifest.json", mapper.writeValueAsBytes(manifest));

        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(output)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
            zip.finish();
        }
        return output.toByteArray();
    }

    private LedgerRequests.Create createRequest(String name) {
        return new LedgerRequests.Create(name, "SME", "2011-17", "CNY",
                LocalDate.of(2026, 1, 1), false);
    }

    private CurrentUserResolver.ResolvedUser user(UUID id) {
        return new CurrentUserResolver.ResolvedUser(id, "test", id.toString());
    }

    private UUID cashItem(UUID ledgerId) {
        return jdbc.queryForObject(
                "select id from cash_flow_item where ledger_id = ? and code = 'SME_CF_01_SALES_RECEIPTS'",
                UUID.class, ledgerId);
    }
}
