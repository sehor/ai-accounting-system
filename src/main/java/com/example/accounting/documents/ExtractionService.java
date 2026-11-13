package com.example.accounting.documents;

import java.util.List;
import java.util.UUID;

public interface ExtractionService {

    ExtractionResponses.Extraction extract(UUID actorId, UUID ledgerId, UUID documentId);

    List<ExtractionResponses.Extraction> list(UUID actorId, UUID ledgerId, UUID documentId);

    DocumentDraft createVoucherDraft(UUID actorId, UUID ledgerId, UUID documentId);

    DocumentDraft createAgentVoucherDraft(UUID actorId, UUID ledgerId, UUID documentId);
}
