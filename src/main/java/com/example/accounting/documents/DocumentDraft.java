package com.example.accounting.documents;

import com.example.accounting.voucher.VoucherRequests;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/** Incomplete source material, deliberately separate from accounting vouchers. */
@Schema(name = "DocumentVoucherDraft", requiredProperties = {
        "id", "documentId", "extractionId", "status", "version", "content", "pendingFields", "voucherId"})
public record DocumentDraft(UUID id, UUID documentId, UUID extractionId, String status,
                            long version, Content content, List<String> pendingFields,
                            @Schema(nullable = true) UUID voucherId) {
    @Schema(name = "DocumentDraftContent", requiredProperties = {"voucherDate", "summary", "lines"})
    public record Content(@Schema(nullable = true) LocalDate voucherDate,
                          @Schema(nullable = true) String summary, List<VoucherRequests.Line> lines) {}

    @Schema(name = "DocumentDraftUpdate", requiredProperties = {"expectedVersion", "content"})
    public record Update(Long expectedVersion, Content content) {}

    @Schema(name = "DocumentDraftConfirmation", requiredProperties = {"expectedVersion"})
    public record Confirmation(Long expectedVersion) {}
}
