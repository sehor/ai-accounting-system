package com.example.accounting.documents.internal.port;

import com.example.accounting.documents.DocumentDraft;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

public interface DocumentDraftRepository {
    void lockLedger(UUID ledgerId);
    boolean hasLegacyVoucher(UUID ledgerId, UUID documentId);
    Optional<DocumentDraft> find(UUID ledgerId, UUID documentId, boolean lock);
    void create(UUID actorId, UUID ledgerId, UUID documentId, UUID extractionId, DocumentDraft.Content content);
    boolean update(UUID actorId, UUID ledgerId, UUID documentId, long version, DocumentDraft.Content content);
    void confirm(UUID actorId, UUID ledgerId, UUID documentId, UUID voucherId);
    Optional<UUID> openPeriodForDate(UUID ledgerId, LocalDate date);
}
