package com.example.accounting.voucher;

import java.util.UUID;

/**
 * Internal command boundary for source workflows that own generated vouchers.
 * Source workflows (fixed assets, period closing, document drafts) create, replace, and delete
 * their generated vouchers exclusively through this service, clearing their own business
 * references before invoking deletion.
 */
public interface GeneratedVoucherCommandService {

    VoucherResponses.Voucher createGenerated(UUID actorId, UUID ledgerId, VoucherRequests.Create request,
                                             String idempotencyKey, String sourceType, UUID sourceId);

    VoucherResponses.Voucher replaceGenerated(UUID actorId, UUID ledgerId, UUID voucherId,
                                              VoucherRequests.Update request, String sourceType,
                                              UUID expectedSourceId, UUID nextSourceId);

    void deleteGenerated(UUID actorId, UUID ledgerId, UUID voucherId, String sourceType, UUID sourceId,
                         long expectedVersion, String reason);
}
