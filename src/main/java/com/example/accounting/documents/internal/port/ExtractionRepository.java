package com.example.accounting.documents.internal.port;

import com.example.accounting.documents.ExtractionResponses;
import java.util.List;
import java.util.UUID;

public interface ExtractionRepository {

    void create(UUID extractionId, UUID ledgerId, UUID documentId, DocumentExtractor.Result result,
                String inputHash, String outputHash);

    List<ExtractionResponses.Extraction> list(UUID ledgerId, UUID documentId);

}
