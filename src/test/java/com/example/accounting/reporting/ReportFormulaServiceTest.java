package com.example.accounting.reporting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.accounting.identity.CurrentUserResolver;
import com.example.accounting.ledger.LedgerRequests;
import com.example.accounting.ledger.LedgerRole;
import com.example.accounting.ledger.LedgerService;
import com.example.accounting.reporting.internal.port.BalanceProjectionRepository;
import com.example.accounting.shared.web.ApiProblemException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(properties = "accounting.balance.worker-enabled=false")
class ReportFormulaServiceTest {

    @Autowired
    private LedgerService ledgers;

    @Autowired
    private ReportFormulaService service;

    @Autowired
    private ReportingService reporting;

    @Autowired
    private com.example.accounting.voucher.VoucherService vouchers;

    @Autowired
    private com.example.accounting.identity.IdentityService identities;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private BalanceProjectionRepository projection;

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();


    @Test
    void staleVersionsConflictAndPreviewIsRequiredBeforePublish() {
        UUID userId = UUID.randomUUID();
        UUID ledgerId = createLedger(userId, "SME", "v1");
        service.createDraft(userId, ledgerId, "BALANCE_SHEET");

        assertThatThrownBy(() -> service.updateDraft(userId, ledgerId, "BALANCE_SHEET",
                new ReportFormulaRequests.DraftUpdate(99L, null, null)))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        error -> assertThat(error.code()).isEqualTo("REPORT_FORMULA_VERSION_CONFLICT"));
        assertThatThrownBy(() -> service.publish(userId, ledgerId, "BALANCE_SHEET",
                new ReportFormulaRequests.PublishRequest(1, 1L, false)))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        error -> assertThat(error.code()).isEqualTo("REPORT_FORMULA_PREVIEW_REQUIRED"));
    }

    @Test
    void publishesPreviewedDraftVersionsBeyondTheLongBoxCache() {
        UUID userId = UUID.randomUUID();
        UUID ledgerId = createLedger(userId, "SME", "v1");
        service.createDraft(userId, ledgerId, "BALANCE_SHEET");
        jdbc.update("""
                update report_formula_revision revision
                set draft_version = 128, last_previewed_draft_version = 128
                from report_formula_snapshot snapshot
                where snapshot.id = revision.formula_id and snapshot.ledger_id = ?
                  and snapshot.code = 'BALANCE_SHEET' and revision.state = 'DRAFT'
                """, ledgerId);

        ReportFormulaResponses.PublishResult result = service.publish(
                userId, ledgerId, "BALANCE_SHEET",
                new ReportFormulaRequests.PublishRequest(1, 128L, false));

        assertThat(result.publishedVersion()).isEqualTo(2);
    }

    @Test
    void incomeFormulaPreviewRequiresAnOperatingProjection() {
        UUID userId = UUID.randomUUID();
        UUID ledgerId = createLedger(userId, "CAS", "2006-18");
        postVoucher(userId, ledgerId, "2026-01", "1", List.of(
                line(ledgerId, "1001", "DEBIT", "70"), line(ledgerId, "4001", "CREDIT", "70")));
        jdbc.update("update balance_projection_state set status = 'FAILED' where ledger_id = ?", ledgerId);
        service.createDraft(userId, ledgerId, "INCOME_STATEMENT");

        assertThatThrownBy(() -> service.preview(userId, ledgerId, "INCOME_STATEMENT",
                new ReportFormulaRequests.PreviewRequest(1L, null, "2026-01", "2026-01")))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        error -> assertThat(error.code())
                                .isEqualTo("REPORT_FORMULA_PROJECTION_NOT_READY"));
    }


    @Test
    void discardResetAndRollbackFollowTheStateMachine() {
        UUID userId = UUID.randomUUID();
        UUID ledgerId = createLedger(userId, "SME", "v1");

        service.createDraft(userId, ledgerId, "BALANCE_SHEET");
        service.updateDraft(userId, ledgerId, "BALANCE_SHEET",
                new ReportFormulaRequests.DraftUpdate(1L,
                        List.of(new ReportFormulaRequests.LineEdit(
                                "bs-1", "改名", expression("ACCOUNT_BALANCE", "DEBIT",
                                        List.of(json("STANDARD_ACCOUNT_KEY", "ASSET.CASH"))))), null));

        ReportFormulaResponses.Draft reset = service.resetDraft(userId, ledgerId, "BALANCE_SHEET",
                new ReportFormulaRequests.DraftReset(2L));
        assertThat(reset.version()).isEqualTo(3);
        assertThat(reset.lastPreviewedDraftVersion()).isNull();
        assertThat(mapper.valueToTree(reset.definition()).path("groups").path(0).path("lines").path(1).path("name").asText())
                .isNotEqualTo("改名");

        service.deleteDraft(userId, ledgerId, "BALANCE_SHEET");
        assertThatThrownBy(() -> service.publish(userId, ledgerId, "BALANCE_SHEET",
                new ReportFormulaRequests.PublishRequest(1, 3L, false)))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        error -> assertThat(error.code()).isEqualTo("REPORT_FORMULA_DRAFT_NOT_FOUND"));
        assertThat(auditActions(ledgerId)).contains("SAVE", "RESET", "DISCARD");

        // Rollback requires no draft; v1 -> new published v2 with source ROLLBACK.
        ReportFormulaResponses.RollbackResult rollback = service.rollback(userId, ledgerId,
                "BALANCE_SHEET", 1, new ReportFormulaRequests.RollbackRequest(1));
        assertThat(rollback.publishedVersion()).isEqualTo(2);
        ReportFormulaResponses.VersionInfo v2 = service.version(userId, ledgerId, "BALANCE_SHEET", 2);
        assertThat(v2.source()).isEqualTo("ROLLBACK");
        assertThat(v2.rollbackOfVersion()).isEqualTo(1);
        assertThat(auditActions(ledgerId)).contains("ROLLBACK");

        assertThatThrownBy(() -> service.rollback(userId, ledgerId, "BALANCE_SHEET", 1,
                new ReportFormulaRequests.RollbackRequest(1)))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        error -> assertThat(error.code()).isEqualTo("REPORT_FORMULA_VERSION_CONFLICT"));
    }


    @Test
    void viewersReadAndOnlyOwnersAndEditorsWrite() {
        UUID ownerId = UUID.randomUUID();
        UUID viewerId = UUID.randomUUID();
        UUID ledgerId = createLedger(ownerId, "SME", "v1");
        identities.ensureUser(new CurrentUserResolver.ResolvedUser(viewerId, "viewer", viewerId.toString()));
        ledgers.addMember(ownerId, ledgerId, new LedgerRequests.AddMember(viewerId, LedgerRole.VIEWER));

        assertThat(service.workspace(viewerId, ledgerId, "BALANCE_SHEET")).isNotNull();
        assertThatThrownBy(() -> service.createDraft(viewerId, ledgerId, "BALANCE_SHEET"))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        error -> assertThat(error.code()).isEqualTo("INSUFFICIENT_LEDGER_ROLE"));
        assertThatThrownBy(() -> service.publish(viewerId, ledgerId, "BALANCE_SHEET",
                new ReportFormulaRequests.PublishRequest(1, 1L, false)))
                .isInstanceOfSatisfying(ApiProblemException.class,
                        error -> assertThat(error.code()).isEqualTo("INSUFFICIENT_LEDGER_ROLE"));
    }

    private List<String> auditActions(UUID ledgerId) {
        return jdbc.queryForList("""
                select action from audit_revision
                where ledger_id = ? and aggregate_type = 'REPORT_FORMULA' order by created_at, id
                """, String.class, ledgerId);
    }

    private JsonNode expression(String operation, String side, List<ObjectNode> accounts) {
        ObjectNode node = mapper.createObjectNode();
        node.put("type", "ACCOUNT_AMOUNT");
        node.put("operation", operation);
        node.put("side", side);
        ArrayNode accountArray = node.putArray("accounts");
        accounts.forEach(accountArray::add);
        return node;
    }

    private JsonNode combination(List<JsonNode> components) {
        ObjectNode node = mapper.createObjectNode();
        node.put("type", "LINEAR_COMBINATION");
        ArrayNode array = node.putArray("components");
        components.forEach(array::add);
        return node;
    }


    @Test
    void invalidFormulaEnumsReturnTheFormulaValidationProblem() {
        UUID userId = UUID.randomUUID();
        UUID ledgerId = createLedger(userId, "SME", "v1");
        service.createDraft(userId, ledgerId, "CASH_FLOW");

        assertThatThrownBy(() -> service.updateDraft(userId, ledgerId, "CASH_FLOW",
                new ReportFormulaRequests.DraftUpdate(1L,
                        List.of(new ReportFormulaRequests.LineEdit(
                                "cf-1", "非法方向",
                                cashFlowExpression("SIDEWAYS",
                                        List.of("SME_CF_01_SALES_RECEIPTS")))),
                        null)))
                .isInstanceOfSatisfying(ApiProblemException.class, error -> {
                    assertThat(error.status()).isEqualTo(422);
                    assertThat(error.code()).isEqualTo("REPORT_FORMULA_INVALID");
                });
    }

    private StatutoryReportResponses.Line line(StatutoryReportResponses.Statement statement, String key) {
        return statement.groups().stream()
                .flatMap(group -> group.lines().stream())
                .filter(row -> key.equals(row.key())).findFirst().orElseThrow();
    }

    private ObjectNode cashFlowExpression(String direction, List<String> itemCodes) {
        ObjectNode node = mapper.createObjectNode();
        node.put("type", "CASH_FLOW_ITEM_AMOUNT");
        node.put("direction", direction);
        ArrayNode codes = node.putArray("itemCodes");
        itemCodes.forEach(codes::add);
        ArrayNode accounts = node.putArray("cashAccounts");
        accounts.add(json("STANDARD_ACCOUNT_KEY", "ASSET.CASH"));
        accounts.add(json("STANDARD_ACCOUNT_KEY", "ASSET.BANK_DEPOSIT"));
        accounts.add(json("STANDARD_ACCOUNT_KEY", "ASSET.OTHER_MONETARY_FUNDS"));
        return node;
    }

    private ObjectNode json(String type, String value) {
        ObjectNode node = mapper.createObjectNode();
        node.put("type", type);
        node.put("value", value);
        return node;
    }

    private void postVoucher(UUID userId, UUID ledgerId, String periodCode, String number,
                             List<com.example.accounting.voucher.VoucherRequests.Line> lines) {
        UUID periodId = jdbc.queryForObject(
                "select id from accounting_period where ledger_id = ? and period_code = ?",
                UUID.class, ledgerId, periodCode);
        vouchers.create(userId, ledgerId, new com.example.accounting.voucher.VoucherRequests.Create(
                periodId, LocalDate.of(2026, 1, 15), "GENERAL", number, "formula test", lines));
    }

    private com.example.accounting.voucher.VoucherRequests.Line line(
            UUID ledgerId, String code, String side, String amount) {
        UUID accountId = jdbc.queryForObject(
                "select id from ledger_account where ledger_id = ? and code = ?",
                UUID.class, ledgerId, code);
        List<UUID> items = jdbc.queryForList(
                "select id from cash_flow_item where ledger_id = ? and code = 'SME_CF_01_SALES_RECEIPTS'",
                UUID.class, ledgerId);
        UUID cashItem = items.isEmpty() ? null : items.getFirst();
        return new com.example.accounting.voucher.VoucherRequests.Line(accountId, side, "CNY",
                new BigDecimal(amount), BigDecimal.ONE, "test", cashItem, null, null, null);
    }

    private UUID createLedger(UUID userId, String standardCode, String standardVersion) {
        CurrentUserResolver.ResolvedUser user =
                new CurrentUserResolver.ResolvedUser(userId, "test", UUID.randomUUID().toString());
        return ledgers.create(user, new LedgerRequests.Create("公式生命周期 " + standardCode,
                standardCode, standardVersion, "CNY", LocalDate.of(2026, 1, 1), false)).id();
    }

    private void applyProjection(UUID ledgerId) {
        for (int attempt = 0; attempt < 50 && !projection.status(ledgerId, "2026-01").fresh(); attempt++) {
            if (!projection.applyPendingBatch(200, 5000)) {
                Thread.onSpinWait();
            }
        }
        assertThat(projection.status(ledgerId, "2026-01").fresh()).isTrue();
    }
}
