package com.example.accounting.documents;

import com.example.accounting.voucher.VoucherResponses;
import java.util.UUID;

public interface DocumentDraftService {
    DocumentDraft create(UUID actorId, UUID ledgerId, UUID documentId);
    DocumentDraft find(UUID actorId, UUID ledgerId, UUID documentId);
    DocumentDraft update(UUID actorId, UUID ledgerId, UUID documentId, DocumentDraft.Update request);
    VoucherResponses.Voucher confirm(UUID actorId, UUID ledgerId, UUID documentId, Long expectedVersion);
}
