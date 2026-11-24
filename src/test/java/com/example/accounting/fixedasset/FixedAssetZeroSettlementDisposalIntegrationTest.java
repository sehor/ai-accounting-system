package com.example.accounting.fixedasset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.accounting.identity.CurrentUserResolver;
import com.example.accounting.ledger.LedgerBackupService;
import com.example.accounting.ledger.LedgerRequests;
import com.example.accounting.ledger.LedgerResponses;
import com.example.accounting.ledger.LedgerService;
import com.example.accounting.reporting.internal.port.BalanceProjectionRepository;
import com.example.accounting.reporting.internal.port.BalanceRebuildRepository;
import com.example.accounting.shared.balance.BalanceProjectionService;
import com.example.accounting.shared.web.ApiProblemException;
import com.example.accounting.voucher.VoucherResponses;
import com.example.accounting.voucher.VoucherService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(properties = {"storage.local.root=target/fixed-asset-disposal-test-files", "accounting.balance.worker-enabled=false"})
class FixedAssetZeroSettlementDisposalIntegrationTest {

    @Autowired private LedgerService ledgers;
    @Autowired private FixedAssetService fixedAssets;
    @Autowired private FixedAssetDisposalReversalCommand disposalReversal;
    @Autowired private VoucherService vouchers;
    @Autowired private LedgerBackupService backups;
    @Autowired private BalanceProjectionRepository projection;
    @Autowired private BalanceRebuildRepository rebuildJobs;
    @Autowired private BalanceProjectionService projectionStatus;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private DataSource dataSource;
    @Autowired private ObjectMapper objectMapper;

    @Test
    void zeroNbvZeroConsiderationGeneratesTransferVoucherOnlyRestoresAndReversesCleanly() {
        var owner = user();
        Fixture f = createFixture(owner, "zero-nbv-zero-proceeds-" + UUID.randomUUID());
        FixedAssetResponses.Asset asset = createAsset(owner, f, "FA-ZERO-0",
                new BigDecimal("3600"), new BigDecimal("3600"), 36);

        FixedAssetResponses.Disposal disposal = fixedAssets.disposeAsset(owner.id(), f.ledgerId(), asset.id(),
                new FixedAssetRequests.Disposal(f.periodId(), LocalDate.of(2026, 1, 20), "报废清理",
                        BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                        f.bankId(), f.bankId(), f.taxId(), f.taxId()));

        assertThat(disposal.carryingAmount()).isEqualByComparingTo("0.00");
        assertThat(disposal.gainOrLoss()).isEqualByComparingTo("0.00");
        assertThat(disposal.depreciationVoucherId()).isNull();
        assertThat(disposal.transferVoucherId()).isNotNull();
        assertThat(disposal.settlementVoucherId()).isNull();
        assertThat(voucherCount(f.ledgerId())).isEqualTo(1L);

        VoucherResponses.Voucher transfer = vouchers.find(owner.id(), f.ledgerId(), disposal.transferVoucherId());
        assertThat(transfer.lines()).hasSize(2);
        assertThat(sideTotal(transfer, "DEBIT")).isEqualByComparingTo("3600.00");
        assertThat(sideTotal(transfer, "CREDIT")).isEqualByComparingTo("3600.00");
        assertThat(fixedAssets.findAsset(owner.id(), f.ledgerId(), asset.id(), f.periodId()).status())
                .isEqualTo("DISPOSED");

        // 备份恢复：保留零结算生效处置记录，可在恢复账套中撤销。
        byte[] activeBackup = backups.backup(owner.id(), f.ledgerId());
        LedgerResponses.Ledger restored = backups.restore(owner, "零净值报废恢复-" + UUID.randomUUID(),
                activeBackup.length, new ByteArrayInputStream(activeBackup));
        drainRebuilds(restored.id());
        UUID restoredAssetId = jdbc.queryForObject(
                "select id from fixed_asset where ledger_id = ? and code = 'FA-ZERO-0'", UUID.class, restored.id());
        UUID restoredPeriodId = ledgers.periodId(restored.id(), "2026-01");
        assertThat(voucherCount(restored.id())).isEqualTo(1L);
        assertThat(jdbc.queryForObject(
                "select settlement_voucher_id from fixed_asset_disposal where ledger_id = ? and asset_id = ? and status = 'ACTIVE'",
                UUID.class, restored.id(), restoredAssetId)).isNull();
        FixedAssetResponses.Asset restoredDisposed = fixedAssets.findAsset(owner.id(), restored.id(), restoredAssetId, restoredPeriodId);
        assertThat(restoredDisposed.status()).isEqualTo("DISPOSED");

        // 撤销原因必填。
        assertThatThrownBy(() -> disposalReversal.cancelDisposal(
                owner.id(), restored.id(), restoredAssetId, restoredDisposed.version(), "   "))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        ex -> assertThat(ex.code()).isEqualTo("FIXED_ASSET_DISPOSAL_CANCELLATION_REASON_REQUIRED"));

        // 撤销零结算报废：仅删除转销凭证，恢复资产为 ACTIVE，记录变更审计，余额净额归零。
        FixedAssetResponses.Asset reversed = disposalReversal.cancelDisposal(
                owner.id(), restored.id(), restoredAssetId, restoredDisposed.version(), "误报废撤销");
        assertThat(reversed.status()).isEqualTo("ACTIVE");
        assertThat(reversed.disposalDate()).isNull();
        assertThat(voucherCount(restored.id())).isZero();
        assertThat(jdbc.queryForObject("""
                select count(*) from fixed_asset_disposal
                where ledger_id = ? and asset_id = ? and status = 'CANCELLED'
                  and transfer_voucher_id is null and settlement_voucher_id is null
                  and cancelled_transfer_voucher_id is not null and cancelled_settlement_voucher_id is null
                  and cancellation_reason = '误报废撤销'
                """, Integer.class, restored.id(), restoredAssetId)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select count(*) from fixed_asset_change where ledger_id = ? and asset_id = ? and reason = '误报废撤销'",
                Integer.class, restored.id(), restoredAssetId)).isEqualTo(1);

        drainProjection();
        assertAccountPeriodNetZero(restored.id(), restoredPeriodId, ledgers.accountId(restored.id(), "1601"));
        assertAccountPeriodNetZero(restored.id(), restoredPeriodId, ledgers.accountId(restored.id(), "1602"));

        // 已撤销的零结算处置记录也应能完整通过备份恢复。
        byte[] cancelledBackup = backups.backup(owner.id(), restored.id());
        LedgerResponses.Ledger restoredAfterCancel = backups.restore(owner, "零净值撤销后恢复-" + UUID.randomUUID(),
                cancelledBackup.length, new ByteArrayInputStream(cancelledBackup));
        assertThat(jdbc.queryForObject(
                "select count(*) from fixed_asset_disposal where ledger_id = ? and status = 'CANCELLED' and cancelled_settlement_voucher_id is null",
                Integer.class, restoredAfterCancel.id())).isEqualTo(1);
    }

    @Test
    void zeroNbvWithProceedsGeneratesTransferAndSettlementVouchersAndReversesCleanly() {
        var owner = user();
        Fixture f = createFixture(owner, "zero-nbv-with-proceeds-" + UUID.randomUUID());
        FixedAssetResponses.Asset asset = createAsset(owner, f, "FA-ZERO-INC",
                new BigDecimal("3600"), new BigDecimal("3600"), 36);

        FixedAssetResponses.Disposal disposal = fixedAssets.disposeAsset(owner.id(), f.ledgerId(), asset.id(),
                new FixedAssetRequests.Disposal(f.periodId(), LocalDate.of(2026, 1, 20), "残值变卖",
                        new BigDecimal("500"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                        f.bankId(), f.bankId(), f.taxId(), f.taxId()));

        assertThat(disposal.carryingAmount()).isEqualByComparingTo("0.00");
        assertThat(disposal.gainOrLoss()).isEqualByComparingTo("500.00");
        assertThat(disposal.transferVoucherId()).isNotNull();
        assertThat(disposal.settlementVoucherId()).isNotNull();
        assertThat(voucherCount(f.ledgerId())).isEqualTo(2L);

        VoucherResponses.Voucher transfer = vouchers.find(owner.id(), f.ledgerId(), disposal.transferVoucherId());
        VoucherResponses.Voucher settlement = vouchers.find(owner.id(), f.ledgerId(), disposal.settlementVoucherId());
        assertThat(sideTotal(transfer, "DEBIT")).isEqualByComparingTo("3600.00");
        assertThat(sideTotal(transfer, "CREDIT")).isEqualByComparingTo("3600.00");
        assertThat(sideTotal(settlement, "DEBIT")).isEqualByComparingTo("1000.00");
        assertThat(sideTotal(settlement, "CREDIT")).isEqualByComparingTo("1000.00");

        FixedAssetResponses.Asset disposedAsset = fixedAssets.findAsset(owner.id(), f.ledgerId(), asset.id(), f.periodId());
        assertThat(disposedAsset.status()).isEqualTo("DISPOSED");
        FixedAssetResponses.Asset reversed = disposalReversal.cancelDisposal(
                owner.id(), f.ledgerId(), asset.id(), disposedAsset.version(), "撤销有收入处置");
        assertThat(reversed.status()).isEqualTo("ACTIVE");
        assertThat(voucherCount(f.ledgerId())).isZero();
        drainProjection();
        assertAccountPeriodNetZero(f.ledgerId(), f.periodId(), f.assetAccountId());
        assertAccountPeriodNetZero(f.ledgerId(), f.periodId(), f.accumulatedAccountId());
        assertAccountPeriodNetZero(f.ledgerId(), f.periodId(), f.bankId());
        assertAccountPeriodNetZero(f.ledgerId(), f.periodId(), f.gainAccountId());
    }

    @Test
    void positiveNbvZeroProceedsRequiresSettlementVoucherAndReversesCleanly() {
        var owner = user();
        Fixture f = createFixture(owner, "pos-nbv-zero-proceeds-" + UUID.randomUUID());
        FixedAssetResponses.Asset asset = createAsset(owner, f, "FA-POS-0",
                new BigDecimal("3600"), new BigDecimal("2000"), 36);

        FixedAssetResponses.Disposal disposal = fixedAssets.disposeAsset(owner.id(), f.ledgerId(), asset.id(),
                new FixedAssetRequests.Disposal(f.periodId(), LocalDate.of(2026, 1, 20), "有净值报废",
                        BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                        f.bankId(), f.bankId(), f.taxId(), f.taxId()));

        assertThat(disposal.carryingAmount()).isEqualByComparingTo("1600.00");
        assertThat(disposal.gainOrLoss()).isEqualByComparingTo("-1600.00");
        assertThat(disposal.transferVoucherId()).isNotNull();
        assertThat(disposal.settlementVoucherId()).isNotNull();
        assertThat(voucherCount(f.ledgerId())).isEqualTo(2L);

        VoucherResponses.Voucher transfer = vouchers.find(owner.id(), f.ledgerId(), disposal.transferVoucherId());
        VoucherResponses.Voucher settlement = vouchers.find(owner.id(), f.ledgerId(), disposal.settlementVoucherId());
        assertThat(sideTotal(transfer, "DEBIT")).isEqualByComparingTo("3600.00");
        assertThat(sideTotal(transfer, "CREDIT")).isEqualByComparingTo("3600.00");
        assertThat(sideTotal(settlement, "DEBIT")).isEqualByComparingTo("1600.00");
        assertThat(sideTotal(settlement, "CREDIT")).isEqualByComparingTo("1600.00");

        // 数据库约束仍禁止非零结算业务缺少结算凭证。
        assertThatThrownBy(() -> jdbc.update(
                "update fixed_asset_disposal set settlement_voucher_id = null where id = ?", disposal.id()))
                .isInstanceOf(DataIntegrityViolationException.class);

        FixedAssetResponses.Asset disposedAsset = fixedAssets.findAsset(owner.id(), f.ledgerId(), asset.id(), f.periodId());
        assertThat(disposedAsset.status()).isEqualTo("DISPOSED");
        FixedAssetResponses.Asset reversed = disposalReversal.cancelDisposal(
                owner.id(), f.ledgerId(), asset.id(), disposedAsset.version(), "撤销有净值报废");
        assertThat(reversed.status()).isEqualTo("ACTIVE");
        assertThat(voucherCount(f.ledgerId())).isZero();
        drainProjection();
        assertAccountPeriodNetZero(f.ledgerId(), f.periodId(), f.assetAccountId());
        assertAccountPeriodNetZero(f.ledgerId(), f.periodId(), f.accumulatedAccountId());
        assertAccountPeriodNetZero(f.ledgerId(), f.periodId(), f.clearingAccountId());
        assertAccountPeriodNetZero(f.ledgerId(), f.periodId(), f.lossAccountId());
    }

    @Test
    void v75ToV76MigrationBackfillsLegacyZeroDefaultedDisposalsAndPreservesPostV75ZeroSettlement() throws Exception {
        String schema = "v76_upgrade_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("create schema " + schema);
        }
        try {
            Flyway.configure()
                    .dataSource(dataSource)
                    .schemas(schema)
                    .defaultSchema(schema)
                    .locations("classpath:db/migration")
                    .target("74")
                    .load()
                    .migrate();

            UUID userId = UUID.randomUUID();
            UUID ledgerId = UUID.randomUUID();
            UUID periodId = UUID.randomUUID();
            UUID acc1601 = UUID.randomUUID();
            UUID acc1602 = UUID.randomUUID();
            UUID acc1606 = UUID.randomUUID();
            UUID acc5602 = UUID.randomUUID();
            UUID acc5301 = UUID.randomUUID();
            UUID acc5711 = UUID.randomUUID();
            UUID categoryId = UUID.randomUUID();

            UUID activePositiveDisposalId = UUID.randomUUID();
            UUID activeZeroDisposalId = UUID.randomUUID();
            UUID cancelledPositiveDisposalId = UUID.randomUUID();
            UUID cancelledUnknownDisposalId = UUID.randomUUID();
            UUID activeUnknownDisposalId = UUID.randomUUID();
            UUID postV75ActiveZeroSettlementId = UUID.randomUUID();
            UUID postV75CancelledZeroSettlementId = UUID.randomUUID();

            try (Connection conn = dataSource.getConnection()) {
                conn.setAutoCommit(false);
                try (Statement stmt = conn.createStatement()) {
                    stmt.execute("set local search_path to " + schema);
                }
                exec(conn, "insert into app_user (id, issuer, subject, display_name) values (?, 'test', ?, 'tester')",
                        userId, userId.toString());
                exec(conn, """
                        insert into ledger (id, name, accounting_standard_code, accounting_standard_version,
                            base_currency, start_date, created_by, updated_by)
                        values (?, 'legacy-v74', 'SME', '2011-17', 'CNY', date '2026-01-01', ?, ?)
                        """, ledgerId, userId, userId);
                exec(conn, """
                        insert into accounting_period (id, ledger_id, period_code, start_date, end_date, status)
                        values (?, ?, '2026-01', date '2026-01-01', date '2026-01-31', 'OPEN')
                        """, periodId, ledgerId);

                insertLegacyAccount(conn, acc1601, ledgerId, "1601", "固定资产", "NON_CURRENT_ASSET", "DEBIT");
                insertLegacyAccount(conn, acc1602, ledgerId, "1602", "累计折旧", "NON_CURRENT_ASSET", "CREDIT");
                insertLegacyAccount(conn, acc1606, ledgerId, "1606", "固定资产清理", "NON_CURRENT_ASSET", "DEBIT");
                insertLegacyAccount(conn, acc5602, ledgerId, "5602", "管理费用", "PERIOD_EXPENSE", "DEBIT");
                insertLegacyAccount(conn, acc5301, ledgerId, "5301", "营业外收入", "OTHER_INCOME", "CREDIT");
                insertLegacyAccount(conn, acc5711, ledgerId, "5711", "营业外支出", "OTHER_EXPENSE", "DEBIT");

                exec(conn, """
                        insert into fixed_asset_category (id, ledger_id, code, name, useful_life_months, residual_rate,
                            asset_account_id, accumulated_depreciation_account_id, depreciation_expense_account_id,
                            clearing_account_id, disposal_gain_account_id, disposal_loss_account_id, created_by, updated_by)
                        values (?, ?, 'EQUIP', '设备', 36, 0, ?, ?, ?, ?, ?, ?, ?, ?)
                        """, categoryId, ledgerId, acc1601, acc1602, acc5602, acc1606, acc5301, acc5711, userId, userId);

                // 1. Legacy active positive-NBV disposal (carrying = 1600.00, proceeds = 0)
                UUID asset1 = insertLegacyAsset(conn, ledgerId, categoryId, "FA-LEG-POS", "DISPOSED",
                        LocalDate.of(2026, 1, 20), acc1601, acc1602, acc5602, acc1606, acc5301, acc5711, userId);
                UUID transfer1 = insertLegacyVoucher(conn, ledgerId, periodId, "FA-CLEAR-1", "FIXED_ASSET_DISPOSAL", asset1, userId);
                insertLegacyVoucherLine(conn, ledgerId, transfer1, 1, acc1602, "DEBIT", new BigDecimal("2000.00"), "结转累计折旧");
                insertLegacyVoucherLine(conn, ledgerId, transfer1, 2, acc1606, "DEBIT", new BigDecimal("1600.00"), "转入固定资产清理");
                insertLegacyVoucherLine(conn, ledgerId, transfer1, 3, acc1601, "CREDIT", new BigDecimal("3600.00"), "结转固定资产原值");
                UUID settle1 = insertLegacyVoucher(conn, ledgerId, periodId, "FA-SETTLE-1", "FIXED_ASSET_DISPOSAL", asset1, userId);
                insertLegacyVoucherLine(conn, ledgerId, settle1, 1, acc5711, "DEBIT", new BigDecimal("1600.00"), "处置损失");
                insertLegacyVoucherLine(conn, ledgerId, settle1, 2, acc1606, "CREDIT", new BigDecimal("1600.00"), "结转处置损失");
                exec(conn, """
                        insert into fixed_asset_disposal (id, ledger_id, asset_id, period_id, disposal_date, reason,
                            proceeds, output_tax, clearing_cost, clearing_input_tax,
                            transfer_voucher_id, settlement_voucher_id, status, created_by)
                        values (?, ?, ?, ?, date '2026-01-20', '旧版正净值报废', 0, 0, 0, 0, ?, ?, 'ACTIVE', ?)
                        """, activePositiveDisposalId, ledgerId, asset1, periodId, transfer1, settle1, userId);

                // 2. Legacy active zero-NBV disposal (carrying = 0.00, proceeds = 500)
                UUID asset2 = insertLegacyAsset(conn, ledgerId, categoryId, "FA-LEG-ZERO", "DISPOSED",
                        LocalDate.of(2026, 1, 21), acc1601, acc1602, acc5602, acc1606, acc5301, acc5711, userId);
                UUID transfer2 = insertLegacyVoucher(conn, ledgerId, periodId, "FA-CLEAR-2", "FIXED_ASSET_DISPOSAL", asset2, userId);
                insertLegacyVoucherLine(conn, ledgerId, transfer2, 1, acc1602, "DEBIT", new BigDecimal("3600.00"), "结转累计折旧");
                insertLegacyVoucherLine(conn, ledgerId, transfer2, 2, acc1601, "CREDIT", new BigDecimal("3600.00"), "结转固定资产原值");
                UUID settle2 = insertLegacyVoucher(conn, ledgerId, periodId, "FA-SETTLE-2", "FIXED_ASSET_DISPOSAL", asset2, userId);
                insertLegacyVoucherLine(conn, ledgerId, settle2, 1, acc1606, "DEBIT", new BigDecimal("500.00"), "结转处置收益");
                insertLegacyVoucherLine(conn, ledgerId, settle2, 2, acc5301, "CREDIT", new BigDecimal("500.00"), "处置收益");
                exec(conn, """
                        insert into fixed_asset_disposal (id, ledger_id, asset_id, period_id, disposal_date, reason,
                            proceeds, output_tax, clearing_cost, clearing_input_tax,
                            transfer_voucher_id, settlement_voucher_id, status, created_by)
                        values (?, ?, ?, ?, date '2026-01-21', '旧版零净值变卖', 500, 0, 0, 0, ?, ?, 'ACTIVE', ?)
                        """, activeZeroDisposalId, ledgerId, asset2, periodId, transfer2, settle2, userId);

                // 3. Legacy cancelled positive-NBV disposal reconstructible via DELETE audit_revision (carrying = 1200.00)
                UUID asset3 = insertLegacyAsset(conn, ledgerId, categoryId, "FA-LEG-CAN-POS", "ACTIVE",
                        null, acc1601, acc1602, acc5602, acc1606, acc5301, acc5711, userId);
                UUID cancelledTransfer3 = UUID.randomUUID();
                UUID cancelledSettle3 = UUID.randomUUID();
                String deleteSnapshot = """
                        {
                          "id": "%s",
                          "sourceType": "FIXED_ASSET_DISPOSAL",
                          "sourceId": "%s",
                          "lines": [
                            {"side": "DEBIT", "accountId": "%s", "baseAmount": 2400.00, "summary": "结转累计折旧"},
                            {"side": "DEBIT", "accountId": "%s", "baseAmount": 1200.00, "summary": "转入固定资产清理"},
                            {"side": "CREDIT", "accountId": "%s", "baseAmount": 3600.00, "summary": "结转固定资产原值"}
                          ]
                        }
                        """.formatted(cancelledTransfer3, asset3, acc1602, acc1606, acc1601);
                exec(conn, """
                        insert into audit_revision (id, ledger_id, aggregate_type, aggregate_id, revision, action,
                            actor_id, reason, before_data)
                        values (?, ?, 'VOUCHER', ?, 2, 'DELETE', ?, '撤销旧版处置', ?::jsonb)
                        """, UUID.randomUUID(), ledgerId, cancelledTransfer3, userId, deleteSnapshot);
                exec(conn, """
                        insert into fixed_asset_disposal (id, ledger_id, asset_id, period_id, disposal_date, reason,
                            proceeds, output_tax, clearing_cost, clearing_input_tax,
                            status, cancelled_at, cancelled_by, cancellation_reason,
                            cancelled_transfer_voucher_id, cancelled_settlement_voucher_id, created_by)
                        values (?, ?, ?, ?, date '2026-01-22', '旧版已撤销正净值', 0, 0, 0, 0,
                            'CANCELLED', now(), ?, '撤销旧版处置', ?, ?, ?)
                        """, cancelledPositiveDisposalId, ledgerId, asset3, periodId, userId,
                        cancelledTransfer3, cancelledSettle3, userId);

                // 4. Legacy cancelled disposal without audit snapshot -> stays NULL ("unknown") after V76
                UUID asset4 = insertLegacyAsset(conn, ledgerId, categoryId, "FA-LEG-CAN-UNK", "ACTIVE",
                        null, acc1601, acc1602, acc5602, acc1606, acc5301, acc5711, userId);
                exec(conn, """
                        insert into fixed_asset_disposal (id, ledger_id, asset_id, period_id, disposal_date, reason,
                            proceeds, output_tax, clearing_cost, clearing_input_tax,
                            status, cancelled_at, cancelled_by, cancellation_reason,
                            cancelled_transfer_voucher_id, cancelled_settlement_voucher_id, created_by)
                        values (?, ?, ?, ?, date '2026-01-23', '旧版无法还原已撤销', 0, 0, 0, 0,
                            'CANCELLED', now(), ?, '历史撤销', ?, ?, ?)
                        """, cancelledUnknownDisposalId, ledgerId, asset4, periodId, userId,
                        UUID.randomUUID(), UUID.randomUUID(), userId);

                // 5. Legacy active disposal whose transfer voucher has non-standard lines -> stays NULL ("unknown") after V76
                UUID asset5 = insertLegacyAsset(conn, ledgerId, categoryId, "FA-LEG-ACT-UNK", "DISPOSED",
                        LocalDate.of(2026, 1, 24), acc1601, acc1602, acc5602, acc1606, acc5301, acc5711, userId);
                UUID transfer5 = insertLegacyVoucher(conn, ledgerId, periodId, "FA-CLEAR-5", "FIXED_ASSET_DISPOSAL", asset5, userId);
                insertLegacyVoucherLine(conn, ledgerId, transfer5, 1, acc1606, "DEBIT", new BigDecimal("3600.00"), "历史手工清理摘要");
                insertLegacyVoucherLine(conn, ledgerId, transfer5, 2, acc1601, "CREDIT", new BigDecimal("3600.00"), "结转固定资产原值");
                UUID settle5 = insertLegacyVoucher(conn, ledgerId, periodId, "FA-SETTLE-5", "FIXED_ASSET_DISPOSAL", asset5, userId);
                insertLegacyVoucherLine(conn, ledgerId, settle5, 1, acc5711, "DEBIT", new BigDecimal("3600.00"), "处置损失");
                insertLegacyVoucherLine(conn, ledgerId, settle5, 2, acc1606, "CREDIT", new BigDecimal("3600.00"), "结转处置损失");
                exec(conn, """
                        insert into fixed_asset_disposal (id, ledger_id, asset_id, period_id, disposal_date, reason,
                            proceeds, output_tax, clearing_cost, clearing_input_tax,
                            transfer_voucher_id, settlement_voucher_id, status, created_by)
                        values (?, ?, ?, ?, date '2026-01-24', '旧版无法还原生效处置', 0, 0, 0, 0, ?, ?, 'ACTIVE', ?)
                        """, activeUnknownDisposalId, ledgerId, asset5, periodId, transfer5, settle5, userId);

                conn.commit();
            }

            // Stage 1: Upgrade V74 -> old V75 (which defaults all pre-V75 rows to 0.00).
            Flyway.configure()
                    .dataSource(dataSource)
                    .schemas(schema)
                    .defaultSchema(schema)
                    .locations("classpath:db/migration")
                    .target("75")
                    .load()
                    .migrate();

            // Verify old V75 defaulted legacy rows to 0 and also insert post-V75 zero-settlement rows before V76 runs.
            try (Connection conn = dataSource.getConnection()) {
                conn.setAutoCommit(false);
                try (Statement stmt = conn.createStatement()) {
                    stmt.execute("set local search_path to " + schema);
                }
                assertThat(queryCarryingAmount(conn, schema, activePositiveDisposalId)).isEqualByComparingTo("0.00");
                assertThat(queryCarryingAmount(conn, schema, cancelledPositiveDisposalId)).isEqualByComparingTo("0.00");
                assertThat(queryCarryingAmount(conn, schema, cancelledUnknownDisposalId)).isEqualByComparingTo("0.00");
                assertThat(queryCarryingAmount(conn, schema, activeUnknownDisposalId)).isEqualByComparingTo("0.00");

                // 6. Post-V75 active zero-settlement disposal (no settlement voucher, carrying = 0.00)
                UUID asset6 = insertLegacyAsset(conn, ledgerId, categoryId, "FA-POST75-ACT", "DISPOSED",
                        LocalDate.of(2026, 1, 25), acc1601, acc1602, acc5602, acc1606, acc5301, acc5711, userId);
                UUID transfer6 = insertLegacyVoucher(conn, ledgerId, periodId, "FA-CLEAR-6", "FIXED_ASSET_DISPOSAL", asset6, userId);
                insertLegacyVoucherLine(conn, ledgerId, transfer6, 1, acc1602, "DEBIT", new BigDecimal("3600.00"), "结转累计折旧");
                insertLegacyVoucherLine(conn, ledgerId, transfer6, 2, acc1601, "CREDIT", new BigDecimal("3600.00"), "结转固定资产原值");
                exec(conn, """
                        insert into fixed_asset_disposal (id, ledger_id, asset_id, period_id, disposal_date, reason,
                            carrying_amount, proceeds, output_tax, clearing_cost, clearing_input_tax,
                            transfer_voucher_id, settlement_voucher_id, status, created_by)
                        values (?, ?, ?, ?, date '2026-01-25', 'V75后零结算生效', 0, 0, 0, 0, 0, ?, null, 'ACTIVE', ?)
                        """, postV75ActiveZeroSettlementId, ledgerId, asset6, periodId, transfer6, userId);

                // 7. Post-V75 cancelled zero-settlement disposal (no settlement voucher, even without audit row)
                UUID asset7 = insertLegacyAsset(conn, ledgerId, categoryId, "FA-POST75-CAN", "ACTIVE",
                        null, acc1601, acc1602, acc5602, acc1606, acc5301, acc5711, userId);
                exec(conn, """
                        insert into fixed_asset_disposal (id, ledger_id, asset_id, period_id, disposal_date, reason,
                            carrying_amount, proceeds, output_tax, clearing_cost, clearing_input_tax,
                            status, cancelled_at, cancelled_by, cancellation_reason,
                            cancelled_transfer_voucher_id, cancelled_settlement_voucher_id, created_by)
                        values (?, ?, ?, ?, date '2026-01-26', 'V75后零结算已撤销', 0, 0, 0, 0, 0,
                            'CANCELLED', now(), ?, '撤销零结算', ?, null, ?)
                        """, postV75CancelledZeroSettlementId, ledgerId, asset7, periodId, userId,
                        UUID.randomUUID(), userId);

                conn.commit();
            }

            // Stage 2: Upgrade V75 -> V76 forward migration.
            Flyway.configure()
                    .dataSource(dataSource)
                    .schemas(schema)
                    .defaultSchema(schema)
                    .locations("classpath:db/migration")
                    .target("76")
                    .load()
                    .migrate();

            try (Connection conn = dataSource.getConnection()) {
                assertThat(queryCarryingAmount(conn, schema, activePositiveDisposalId)).isEqualByComparingTo("1600.00");
                assertThat(queryCarryingAmount(conn, schema, activeZeroDisposalId)).isEqualByComparingTo("0.00");
                assertThat(queryCarryingAmount(conn, schema, cancelledPositiveDisposalId)).isEqualByComparingTo("1200.00");
                assertThat(queryCarryingAmount(conn, schema, cancelledUnknownDisposalId)).isNull();
                assertThat(queryCarryingAmount(conn, schema, activeUnknownDisposalId)).isNull();
                assertThat(queryCarryingAmount(conn, schema, postV75ActiveZeroSettlementId)).isEqualByComparingTo("0.00");
                assertThat(queryCarryingAmount(conn, schema, postV75CancelledZeroSettlementId)).isEqualByComparingTo("0.00");

                // Unknown carrying_amount records MUST retain a settlement voucher.
                assertThatThrownBy(() -> exec(conn,
                        "update " + schema + ".fixed_asset_disposal set settlement_voucher_id = null where id = ?",
                        activeUnknownDisposalId))
                        .isInstanceOf(SQLException.class);
                assertThatThrownBy(() -> exec(conn,
                        "update " + schema + ".fixed_asset_disposal set cancelled_settlement_voucher_id = null where id = ?",
                        cancelledUnknownDisposalId))
                        .isInstanceOf(SQLException.class);
                // Reconstructed positive-NBV disposal MUST also retain a settlement voucher.
                assertThatThrownBy(() -> exec(conn,
                        "update " + schema + ".fixed_asset_disposal set settlement_voucher_id = null where id = ?",
                        activePositiveDisposalId))
                        .isInstanceOf(SQLException.class);
            }
        } finally {
            try (Connection conn = dataSource.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("drop schema if exists " + schema + " cascade");
            }
        }
    }

    @Test
    void legacyPositiveNbvDisposalSurvivesBackupRoundTripWithPreservedAndUnknownCarryingAmount() throws Exception {
        var owner = user();
        Fixture f = createFixture(owner, "legacy-pos-nbv-backup-" + UUID.randomUUID());
        FixedAssetResponses.Asset asset = createAsset(owner, f, "FA-POS-BACKUP",
                new BigDecimal("3600"), new BigDecimal("2000"), 36);

        FixedAssetResponses.Disposal disposal = fixedAssets.disposeAsset(owner.id(), f.ledgerId(), asset.id(),
                new FixedAssetRequests.Disposal(f.periodId(), LocalDate.of(2026, 1, 20), "正净值处置备份往返",
                        BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                        f.bankId(), f.bankId(), f.taxId(), f.taxId()));
        assertThat(disposal.carryingAmount()).isEqualByComparingTo("1600.00");

        // 1. Normal backup round-trip preserves exact carrying_amount = 1600.00 (never coerced to 0).
        byte[] backupBytes = backups.backup(owner.id(), f.ledgerId());
        LedgerResponses.Ledger restored = backups.restore(owner, "正净值备份恢复-" + UUID.randomUUID(),
                backupBytes.length, new ByteArrayInputStream(backupBytes));
        drainRebuilds(restored.id());
        UUID restoredAssetId = jdbc.queryForObject(
                "select id from fixed_asset where ledger_id = ? and code = 'FA-POS-BACKUP'",
                UUID.class, restored.id());
        BigDecimal restoredCarrying = jdbc.queryForObject(
                "select carrying_amount from fixed_asset_disposal where ledger_id = ? and asset_id = ? and status = 'ACTIVE'",
                BigDecimal.class, restored.id(), restoredAssetId);
        assertThat(restoredCarrying).isEqualByComparingTo("1600.00");
        assertThatThrownBy(() -> jdbc.update(
                "update fixed_asset_disposal set settlement_voucher_id = null where ledger_id = ? and asset_id = ?",
                restored.id(), restoredAssetId))
                .isInstanceOf(DataIntegrityViolationException.class);

        // 2. Pre-V75 backup archive (without carrying_amount key in data.json) restores carrying_amount as NULL ("unknown"),
        // requires settlement voucher, and still reverses cleanly.
        byte[] preV75Archive = stripDisposalCarryingAmount(backupBytes);
        LedgerResponses.Ledger restoredLegacy = backups.restore(owner, "旧版备份恢复-" + UUID.randomUUID(),
                preV75Archive.length, new ByteArrayInputStream(preV75Archive));
        drainRebuilds(restoredLegacy.id());
        UUID legacyAssetId = jdbc.queryForObject(
                "select id from fixed_asset where ledger_id = ? and code = 'FA-POS-BACKUP'",
                UUID.class, restoredLegacy.id());
        BigDecimal legacyCarrying = jdbc.queryForObject(
                "select carrying_amount from fixed_asset_disposal where ledger_id = ? and asset_id = ? and status = 'ACTIVE'",
                BigDecimal.class, restoredLegacy.id(), legacyAssetId);
        assertThat(legacyCarrying).isNull();
        assertThatThrownBy(() -> jdbc.update(
                "update fixed_asset_disposal set settlement_voucher_id = null where ledger_id = ? and asset_id = ?",
                restoredLegacy.id(), legacyAssetId))
                .isInstanceOf(DataIntegrityViolationException.class);

        UUID legacyPeriodId = ledgers.periodId(restoredLegacy.id(), "2026-01");
        FixedAssetResponses.Asset legacyDisposed = fixedAssets.findAsset(owner.id(), restoredLegacy.id(), legacyAssetId, legacyPeriodId);
        FixedAssetResponses.Asset legacyReversed = disposalReversal.cancelDisposal(
                owner.id(), restoredLegacy.id(), legacyAssetId, legacyDisposed.version(), "撤销旧版备份恢复处置");
        assertThat(legacyReversed.status()).isEqualTo("ACTIVE");
        assertThat(voucherCount(restoredLegacy.id())).isZero();
    }

    private byte[] stripDisposalCarryingAmount(byte[] archiveBytes) throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(archiveBytes))) {
            ZipEntry entry;
            while ((entry = zin.getNextEntry()) != null) {
                entries.put(entry.getName(), zin.readAllBytes());
            }
        }
        ObjectNode data = (ObjectNode) objectMapper.readTree(entries.get("data.json"));
        ArrayNode rows = (ArrayNode) data.path("tables").path("fixed_asset_disposal");
        for (int i = 0; i < rows.size(); i++) {
            ((ObjectNode) rows.get(i)).remove("carrying_amount");
        }
        byte[] updatedData = objectMapper.writeValueAsBytes(data);
        entries.put("data.json", updatedData);

        ObjectNode manifest = (ObjectNode) objectMapper.readTree(entries.get("manifest.json"));
        manifest.put("dataSha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(updatedData)));
        entries.put("manifest.json", objectMapper.writeValueAsBytes(manifest));

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zout = new ZipOutputStream(out)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zout.putNextEntry(new ZipEntry(entry.getKey()));
                zout.write(entry.getValue());
                zout.closeEntry();
            }
        }
        return out.toByteArray();
    }

    private void insertLegacyAccount(Connection conn, UUID id, UUID ledgerId, String code, String name,
                                     String category, String normalBalance) throws SQLException {
        exec(conn, """
                insert into ledger_account (id, ledger_id, code, name, category, normal_balance, level)
                values (?, ?, ?, ?, ?, ?, 1)
                """, id, ledgerId, code, name, category, normalBalance);
    }

    private UUID insertLegacyAsset(Connection conn, UUID ledgerId, UUID categoryId, String code, String status,
                                   LocalDate disposalDate, UUID acc1601, UUID acc1602, UUID acc5602,
                                   UUID acc1606, UUID acc5301, UUID acc5711, UUID userId) throws SQLException {
        UUID assetId = UUID.randomUUID();
        exec(conn, """
                insert into fixed_asset (id, ledger_id, category_id, code, name, service_date, original_cost,
                    useful_life_months, residual_rate, asset_account_id, accumulated_depreciation_account_id,
                    depreciation_expense_account_id, clearing_account_id, disposal_gain_account_id,
                    disposal_loss_account_id, status, disposal_date, created_by, updated_by)
                values (?, ?, ?, ?, ?, date '2023-01-01', 3600.00, 36, 0, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, assetId, ledgerId, categoryId, code, code + " 资产",
                acc1601, acc1602, acc5602, acc1606, acc5301, acc5711, status, disposalDate, userId, userId);
        return assetId;
    }

    private UUID insertLegacyVoucher(Connection conn, UUID ledgerId, UUID periodId, String number,
                                     String sourceType, UUID sourceId, UUID userId) throws SQLException {
        UUID voucherId = UUID.randomUUID();
        exec(conn, """
                insert into voucher (id, ledger_id, period_id, voucher_date, voucher_type, voucher_number,
                    summary, status, source_type, source_id, created_by, updated_by)
                values (?, ?, ?, date '2026-01-20', '记', ?, '固定资产处置', 'POSTED', ?, ?, ?, ?)
                """, voucherId, ledgerId, periodId, number, sourceType, sourceId, userId, userId);
        return voucherId;
    }

    private void insertLegacyVoucherLine(Connection conn, UUID ledgerId, UUID voucherId, int lineNo, UUID accountId,
                                         String side, BigDecimal amount, String summary) throws SQLException {
        exec(conn, """
                insert into voucher_line (id, ledger_id, voucher_id, line_no, account_id, side, currency,
                    original_amount, exchange_rate, base_amount, summary)
                values (?, ?, ?, ?, ?, ?, 'CNY', ?, 1, ?, ?)
                """, UUID.randomUUID(), ledgerId, voucherId, lineNo, accountId, side, amount, amount, summary);
    }

    private BigDecimal queryCarryingAmount(Connection conn, String schema, UUID disposalId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "select carrying_amount from " + schema + ".fixed_asset_disposal where id = ?")) {
            ps.setObject(1, disposalId);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                return rs.getBigDecimal(1);
            }
        }
    }

    private void exec(Connection conn, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            ps.executeUpdate();
        }
    }

    private Fixture createFixture(CurrentUserResolver.ResolvedUser owner, String name) {
        UUID ledgerId = ledgers.create(owner, new LedgerRequests.Create(
                name, "SME", "2011-17", "CNY", LocalDate.of(2026, 1, 1), false)).id();
        UUID periodId = ledgers.periodId(ledgerId, "2026-01");
        UUID assetAccount = ledgers.accountId(ledgerId, "1601");
        UUID accumulatedAccount = ledgers.createAccount(owner.id(), ledgerId, new LedgerRequests.AccountCreate(
                "1602", "累计折旧", "ASSET.ACCUMULATED_DEPRECIATION", "NON_CURRENT_ASSET", "CREDIT",
                null, false, null, false, null, java.util.List.of())).id();
        UUID clearingAccount = ledgers.createAccount(owner.id(), ledgerId, new LedgerRequests.AccountCreate(
                "1606", "固定资产清理", "ASSET.FIXED_ASSET", "NON_CURRENT_ASSET", "DEBIT",
                null, false, null, false, null, java.util.List.of())).id();
        UUID expenseAccount = ledgers.accountId(ledgerId, "5602");
        UUID gainAccount = ledgers.createAccount(owner.id(), ledgerId, new LedgerRequests.AccountCreate(
                "5301", "营业外收入", "INCOME.NON_OPERATING", "OTHER_INCOME", "CREDIT",
                null, false, null, false, null, java.util.List.of())).id();
        UUID lossAccount = ledgers.createAccount(owner.id(), ledgerId, new LedgerRequests.AccountCreate(
                "5711", "营业外支出", "EXPENSE.NON_OPERATING", "OTHER_EXPENSE", "DEBIT",
                null, false, null, false, null, java.util.List.of())).id();
        UUID bankAccount = ledgers.accountId(ledgerId, "1002");
        UUID taxAccount = ledgers.accountId(ledgerId, "2241");
        UUID categoryId = fixedAssets.createCategory(owner.id(), ledgerId, new FixedAssetRequests.CategoryCreate(
                "EQUIP", "设备", 36, BigDecimal.ZERO,
                assetAccount, accumulatedAccount, expenseAccount, null,
                clearingAccount, gainAccount, lossAccount)).id();
        return new Fixture(ledgerId, periodId, categoryId, assetAccount, accumulatedAccount,
                clearingAccount, expenseAccount, gainAccount, lossAccount, bankAccount, taxAccount);
    }

    private FixedAssetResponses.Asset createAsset(CurrentUserResolver.ResolvedUser owner, Fixture f,
                                                  String code, BigDecimal originalCost,
                                                  BigDecimal openingAccumulated, int openingMonths) {
        return fixedAssets.createAsset(owner.id(), f.ledgerId(), new FixedAssetRequests.AssetCreate(
                f.categoryId(), code, code + " 资产", BigDecimal.ONE, LocalDate.of(2023, 1, 1),
                originalCost, BigDecimal.ZERO, 36, BigDecimal.ZERO, openingAccumulated, openingMonths,
                BigDecimal.ZERO, null, null, null, null, null, null, null, null, null, null));
    }

    private long voucherCount(UUID ledgerId) {
        return jdbc.queryForObject(
                "select count(*) from voucher where ledger_id = ? and deleted_at is null",
                Long.class, ledgerId);
    }

    private BigDecimal sideTotal(VoucherResponses.Voucher voucher, String side) {
        return voucher.lines().stream()
                .filter(line -> side.equals(line.side()))
                .map(VoucherResponses.Line::baseAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private void assertAccountPeriodNetZero(UUID ledgerId, UUID periodId, UUID accountId) {
        BigDecimal net = jdbc.queryForObject("""
                select coalesce(sum(period_debit_base - period_credit_base), 0)
                from account_period_balance
                where ledger_id = ? and period_id = ? and account_id = ?
                """, BigDecimal.class, ledgerId, periodId, accountId);
        assertThat(net).isEqualByComparingTo("0.00");
    }

    private void drainProjection() {
        for (int i = 0; i < 100 && projection.applyPendingBatch(100); i++) { }
    }

    private void drainRebuilds(UUID ledgerId) {
        for (int i = 0; i < 100 && !projectionStatus.status(ledgerId, "2026-12").fresh(); i++) {
            assertThat(rebuildJobs.processNextJob()).isTrue();
        }
        assertThat(projectionStatus.status(ledgerId, "2026-12").fresh()).isTrue();
    }

    private CurrentUserResolver.ResolvedUser user() {
        UUID id = UUID.randomUUID();
        return new CurrentUserResolver.ResolvedUser(id, "test", id.toString());
    }

    private record Fixture(UUID ledgerId, UUID periodId, UUID categoryId, UUID assetAccountId,
                           UUID accumulatedAccountId, UUID clearingAccountId, UUID expenseAccountId,
                           UUID gainAccountId, UUID lossAccountId, UUID bankId, UUID taxId) {
    }
}
