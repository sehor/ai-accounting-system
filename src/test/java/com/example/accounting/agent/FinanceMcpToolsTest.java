package com.example.accounting.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.accounting.identity.CurrentUserResolver;
import com.example.accounting.reporting.ReportingService;
import com.example.accounting.reporting.FinanceQueryRequests;
import com.example.accounting.agent.internal.AsyncAgentToolAuditService;
import com.example.accounting.shared.json.ApplicationJsonConfiguration;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;

class FinanceMcpToolsTest {

    @Test
    void exposesOnlyTheWhitelistedTools() {
        Set<String> names = Arrays.stream(FinanceMcpTools.class.getDeclaredMethods())
                .map(method -> method.getAnnotation(McpTool.class))
                .filter(annotation -> annotation != null)
                .map(McpTool::name)
                .collect(Collectors.toSet());

        assertThat(names).containsExactlyInAnyOrder(
                "approve_voucher", "archive_accounting_experience", "backup_ledger", "close_period",
                "commit_account_import",
                "confirm_opening_balances", "create_account", "create_dimension_type",
                "create_dimension_value", "create_accounting_experience", "create_ledger",
                "create_voucher", "create_voucher_draft",
                "create_voucher_draft_from_document", "create_voucher_draft_from_document_standard",
                "get_document_voucher_draft", "update_document_voucher_draft", "confirm_document_voucher_draft",
                "extend_accounting_periods",
                "check_account_reconstruction_eligibility", "delete_account", "delete_voucher", "download_document",
                "ensure_account", "export_account_template", "export_accounts", "export_kingdee_vouchers",
                "export_report", "export_report_range", "extract_document", "finance_query", "finance_query_advanced",
                "get_account", "get_account_import", "get_accounting_standard", "get_current_user",
                "get_document", "get_job_status", "get_ledger", "get_ledger_context", "get_ledger_role",
                "get_operator_context", "get_voucher",
                "list_fixed_asset_categories", "create_fixed_asset_category", "update_fixed_asset_category",
                "list_fixed_assets", "get_fixed_asset", "create_fixed_asset", "update_fixed_asset",
                "export_fixed_asset_template", "import_fixed_assets", "import_kingdee_vouchers", "import_opening_balances", "list_accounting_standards",
                "search_accounting_experiences", "search_accounts",
                "list_accounts", "list_cash_flow_items", "list_dimension_types", "list_dimension_values",
                "list_document_extractions", "list_documents", "list_ledgers", "list_opening_balances",
                "update_ledger",
                "list_periods", "list_voucher_revisions", "list_vouchers", "post_voucher",
                "post_voucher_standard", "preview_account_import", "reject_voucher", "reopen_period",
                "replace_opening_balances", "restore_ledger",
                "restore_voucher_revision", "submit_voucher",
                "update_account", "update_account_code_rule", "update_accounting_experience", "update_voucher",
                "upload_document",
                "validate_voucher", "validate_voucher_standard");
        assertThat(names).doesNotContain("decide_account_import_row", "decide_account_import_rows");
        assertThat(names).noneMatch(name -> name.matches(".*(audit|member).*")
                || name.equals("list_members") || name.equals("update_member") || name.equals("remove_member"));
    }

    @Test
    void advancedQueryForwardsDimensionGroupingAndPreservesLegacyCalls() {
        var users = mock(CurrentUserResolver.class);
        var reports = mock(ReportingService.class);
        UUID actor = UUID.randomUUID(), ledger = UUID.randomUUID(), dimension = UUID.randomUUID();
        when(users.resolveAuthenticatedUser()).thenReturn(actor);
        var tools = new FinanceMcpTools(users, null, null, null, null, null, null, null, null,
                reports, null, null, null, null, null, mock(AsyncAgentToolAuditService.class), null,
                ApplicationJsonConfiguration.newMapper());

        tools.financeQueryAdvanced(ledger, "BALANCE", "2026-06", "2026-10",
                List.of("ACCOUNT", "DIMENSION"), null, List.of(dimension));
        verify(reports).financeQuery(eq(actor), eq(ledger), argThat(request ->
                request.dimensionGroupTypeIds().equals(List.of(dimension))));
        tools.financeQueryAdvanced(ledger, "DEBIT", "2026-06", "2026-10", List.of("ACCOUNT"), null);
        verify(reports).financeQuery(eq(actor), eq(ledger), argThat(request ->
                request.metric().equals("DEBIT") && request.dimensionGroupTypeIds().isEmpty()));
    }

    @Test
    void advancedQuerySchemaRequiresPeriodsButKeepsDimensionGroupingOptional() throws Exception {
        var method = FinanceMcpTools.class.getMethod("financeQueryAdvanced", UUID.class, String.class,
                String.class, String.class, List.class, FinanceQueryRequests.Filters.class, List.class);
        var parameters = method.getParameters();
        assertThat(parameters[2].getAnnotation(McpToolParam.class).required()).isTrue();
        assertThat(parameters[3].getAnnotation(McpToolParam.class).required()).isTrue();
        assertThat(parameters[6].getName()).isEqualTo("dimensionGroupTypeIds");
        assertThat(parameters[6].getAnnotation(McpToolParam.class).required()).isFalse();
    }

    @Test
    void operatorContextContainsOnlyTheCategorizedToolCatalog() {
        assertThat(Arrays.stream(AgentContextResponses.OperatorContext.class.getRecordComponents())
                .map(component -> component.getName()).toList()).containsExactly("tools");

        List<String> catalogNames = AgentContextResponses.toolCatalog().tools().stream()
                .flatMap(group -> group.names().stream())
                .toList();
        Set<String> exposedNames = Arrays.stream(FinanceMcpTools.class.getDeclaredMethods())
                .map(method -> method.getAnnotation(McpTool.class))
                .filter(annotation -> annotation != null)
                .map(McpTool::name)
                .collect(Collectors.toSet());

        assertThat(catalogNames).doesNotHaveDuplicates();
        assertThat(catalogNames).containsExactlyInAnyOrderElementsOf(exposedNames);
    }

    @Test
    void toolDescriptionsStayShortAndRouteFocused() {
        List<String> descriptions = Arrays.stream(FinanceMcpTools.class.getDeclaredMethods())
                .map(method -> method.getAnnotation(McpTool.class))
                .filter(annotation -> annotation != null)
                // Existing voucher tools document source-managed write restrictions.
                .filter(annotation -> !Set.of("update_voucher", "delete_voucher").contains(annotation.name()))
                .map(McpTool::description)
                .toList();

        assertThat(descriptions).allMatch(description -> !description.isBlank() && description.length() <= 48);
        assertThat(descriptions).noneMatch(description -> description.matches(
                "(?i).*(authenticated|available to|visible in|base64 encoded|one installed|every ledger).*"));
    }
}
