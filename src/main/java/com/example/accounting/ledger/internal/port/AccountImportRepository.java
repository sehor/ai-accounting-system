package com.example.accounting.ledger.internal.port;

import com.example.accounting.ledger.AccountCodeRule;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/** Persistence boundary for account import previews, decisions and commit state. */
public interface AccountImportRepository {

    UUID findByHash(UUID ledgerId, String sha256);

    void create(UUID id, UUID ledgerId, String format, String mode, long ledgerVersion,
            String filename, String sha256, int rowCount, int errorCount,
            int insertedCount, int deletedCount,
            AccountCodeRule targetRule, String codeRuleSourcesJson,
            String blockersJson, String aiStatus, UUID actorId);

    void refreshPreview(UUID importId, UUID ledgerId, String format, String mode, long ledgerVersion,
            String filename, int rowCount, int errorCount,
            int insertedCount, int deletedCount,
            AccountCodeRule targetRule, String codeRuleSourcesJson,
            String blockersJson, String aiStatus);

    void addRow(UUID importId, int rowNo, String rawJson, String cleanedJson, String accountCode,
            UUID targetId, Long targetVersion, String action,
            BigDecimal confidence, String issuesJson);

    void setErrorCount(UUID importId, int errorCount);

    Header findHeader(UUID ledgerId, UUID importId);

    List<PreviewRow> previewRows(UUID importId);

    int decide(UUID importId, int rowNo, String action, UUID targetId,
            Long targetVersion);

    List<CommitRow> commitRows(UUID importId);

    void markCommitted(UUID importId, UUID ledgerId, int insertedCount, int deletedCount);

    record Header(
            UUID id, UUID ledgerId, String format, String mode, String status, long ledgerVersion,
            String filename, String contentSha256, int rowCount, int errorCount, int insertedCount, int deletedCount,
            Integer targetRuleLevel2Width, Integer targetRuleLevel3Width, Integer targetRuleLevel4Width,
            String codeRuleSourcesJson, String blockersJson, String aiStatus) {
    }

    record PreviewRow(
            int rowNo, String rawJson, String cleanedJson, String accountCode,
            UUID targetId, Long targetVersion, String action, boolean confirmed,
            BigDecimal confidence, String issuesJson) {
    }

    record CommitRow(
            int rowNo, String cleanedJson, UUID targetId, Long targetVersion,
            String action, boolean confirmed, String issuesJson) {
    }
}
