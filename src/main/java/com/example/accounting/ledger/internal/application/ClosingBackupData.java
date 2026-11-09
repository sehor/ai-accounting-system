package com.example.accounting.ledger.internal.application;

import com.example.accounting.shared.web.ApiProblemException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Validates closing ownership before UUID remapping; never infers entries from amounts or summaries. */
public final class ClosingBackupData {
    public static final String REVIEW_REQUIRED = "PERIOD_CLOSING_RESTORE_REVIEW_REQUIRED";
    private static final Set<String> TYPES = Set.of("DEPRECIATION", "EXPENSE_TRANSFER", "REVENUE_TRANSFER", "YEAR_END_PROFIT_TRANSFER");

    private ClosingBackupData() { }

    public static void prepare(ObjectNode source, ObjectNode tables, int version) {
        if (version < 6) {
            tables.putArray("period_closing_setting");
            tables.putArray("period_closing_step");
        }
        Map<String, JsonNode> periods = indexed(tables.path("accounting_period"));
        Map<String, JsonNode> vouchers = indexed(tables.path("voucher"));
        Map<String, JsonNode> steps = indexed(tables.path("period_closing_step"));
        Map<String, JsonNode> runs = indexed(tables.path("fixed_asset_depreciation_run"));
        Set<String> pendingPeriods = new HashSet<>();
        String ledger = source.path("id").asText();
        for (JsonNode setting : tables.path("period_closing_setting")) {
            require(ledger.equals(setting.path("ledger_id").asText()), "Closing settings belong to another ledger");
        }
        for (JsonNode step : steps.values()) {
            require(ledger.equals(step.path("ledger_id").asText()) && periods.containsKey(step.path("period_id").asText())
                    && TYPES.contains(step.path("step_type").asText()), "Invalid closing step ledger, period or type");
            if (REVIEW_REQUIRED.equals(step.path("blocker_code").asText())) {
                require("BLOCKED".equals(step.path("status").asText()), "A closing restore review must remain blocked");
                pendingPeriods.add(step.path("period_id").asText());
            }
            if (step.hasNonNull("voucher_id")) {
                JsonNode voucher = vouchers.get(step.path("voucher_id").asText());
                require(voucher != null && samePeriod(step, voucher), "Closing step voucher belongs to another period");
                if ("DEPRECIATION".equals(step.path("step_type").asText())) {
                    JsonNode run = runs.get(voucher.path("source_id").asText());
                    require("FIXED_ASSET_DEPRECIATION".equals(voucher.path("source_type").asText()) && run != null
                            && samePeriod(step, run) && step.path("voucher_id").equals(run.path("voucher_id")),
                            "Closing depreciation source is inconsistent");
                } else {
                    require("PERIOD_CLOSING".equals(voucher.path("source_type").asText())
                            && step.path("id").equals(voucher.path("source_id")), "Closing voucher ownership is inconsistent");
                }
            }
        }
        for (JsonNode value : vouchers.values()) {
            if (!"PERIOD_CLOSING".equals(value.path("source_type").asText())) continue;
            ObjectNode voucher = (ObjectNode) value;
            String period = voucher.path("period_id").asText();
            require(periods.containsKey(period), "Closing voucher period is missing");
            JsonNode step = steps.get(voucher.path("source_id").asText());
            if (step == null) {
                boolean deleted = voucher.hasNonNull("deleted_at");
                require(version < 6 || !voucher.hasNonNull("source_id") && (deleted || pendingPeriods.contains(period)),
                        "Closing source identifier is missing from the archive");
                // Keep source_type: the ordinary voucher API must still reject edits.
                voucher.putNull("source_id");
                if (!deleted) pendingPeriods.add(period);
            } else {
                require(samePeriod(step, voucher), "Closing source belongs to another period");
                if (!voucher.hasNonNull("deleted_at") && !voucher.path("id").equals(step.path("voucher_id"))) {
                    // Existing orphaned generated vouchers (e.g. pre-R02) need explicit review.
                    pendingPeriods.add(period);
                }
            }
        }
        ArrayNode stepRows = (ArrayNode) tables.path("period_closing_step");
        for (String period : pendingPeriods) {
            for (String type : TYPES) {
                if (type.equals("YEAR_END_PROFIT_TRANSFER") && !periods.get(period).path("period_code").asText().endsWith("-12")) continue;
                ObjectNode row = null;
                for (JsonNode candidate : stepRows) {
                    if (period.equals(candidate.path("period_id").asText()) && type.equals(candidate.path("step_type").asText())) {
                        row = (ObjectNode) candidate;
                        break;
                    }
                }
                if (row == null) {
                    row = stepRows.addObject();
                    row.put("id", UUID.randomUUID().toString()).put("ledger_id", ledger).put("period_id", period).put("step_type", type);
                }
                row.put("status", "BLOCKED").put("blocker_code", REVIEW_REQUIRED)
                        .put("blocker_detail", "恢复的结账生成凭证缺少已确认来源；请依据原始备份和审计核对，确认前不能重新生成或关账");
            }
        }
    }

    private static Map<String, JsonNode> indexed(JsonNode rows) {
        Map<String, JsonNode> result = new HashMap<>();
        for (JsonNode row : rows) {
            String id = row.path("id").asText();
            require(!id.isBlank() && result.putIfAbsent(id, row) == null, "Duplicate or missing closing-related identifier");
        }
        return result;
    }

    private static boolean samePeriod(JsonNode first, JsonNode second) {
        return first.path("period_id").equals(second.path("period_id")) && first.path("ledger_id").equals(second.path("ledger_id"));
    }

    private static void require(boolean valid, String detail) {
        if (!valid) throw new ApiProblemException(422, "LEDGER_BACKUP_INVALID", "Invalid ledger backup", detail, false);
    }
}
