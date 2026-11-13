package com.example.accounting.documents.internal.application;

import com.example.accounting.documents.DocumentResponses;
import com.example.accounting.documents.DocumentService;
import com.example.accounting.documents.ExtractionResponses;
import com.example.accounting.documents.ExtractionService;
import com.example.accounting.documents.internal.port.DocumentExtractor;
import com.example.accounting.documents.internal.port.DocumentRepository;
import com.example.accounting.documents.internal.port.ExtractionRepository;
import com.example.accounting.ledger.LedgerAccessService;
import com.example.accounting.ledger.LedgerRole;
import com.example.accounting.shared.web.ApiProblemException;
import com.example.accounting.documents.DocumentDraft;
import com.example.accounting.documents.DocumentDraftService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DefaultExtractionService implements ExtractionService {

    private final DocumentService documentService;
    private final DocumentDraftService draftService;
    private final DocumentRepository documents;
    private final ExtractionRepository extractions;
    private final LedgerAccessService ledgerAccess;
    private final DocumentExtractor extractor;

    public DefaultExtractionService(DocumentService documentService, DocumentDraftService draftService,
                                    DocumentRepository documents, ExtractionRepository extractions,
                                    LedgerAccessService ledgerAccess, DocumentExtractor extractor) {
        this.documentService = documentService;
        this.draftService = draftService;
        this.documents = documents;
        this.extractions = extractions;
        this.ledgerAccess = ledgerAccess;
        this.extractor = extractor;
    }

    @Override
    @Transactional
    public ExtractionResponses.Extraction extract(UUID actorId, UUID ledgerId, UUID documentId) {
        requireWriteRole(actorId, ledgerId);
        DocumentResponses.Document document = documentService.find(actorId, ledgerId, documentId);
        var existing = extractions.list(ledgerId, documentId).stream()
                .filter(item -> !"mock".equals(item.provider())).reduce((first, second) -> second);
        if (existing.isPresent()) {
            return existing.get();
        }
        DocumentExtractor.Result result = extractor.extract(
                document, documentService.content(actorId, ledgerId, documentId).bytes());
        UUID extractionId = UUID.randomUUID();
        extractions.create(extractionId, ledgerId, documentId, result, document.sha256(),
                hash(result.structuredResult()));
        documents.markExtracted(ledgerId, documentId);
        return new ExtractionResponses.Extraction(
                extractionId, documentId, result.provider(), "SUCCEEDED", result.structuredResult());
    }

    @Override
    @Transactional(readOnly = true)
    public List<ExtractionResponses.Extraction> list(UUID actorId, UUID ledgerId, UUID documentId) {
        documentService.find(actorId, ledgerId, documentId);
        return extractions.list(ledgerId, documentId);
    }

    @Override
    @Transactional
    public DocumentDraft createVoucherDraft(UUID actorId, UUID ledgerId, UUID documentId) {
        return draftService.create(actorId, ledgerId, documentId);
    }

    @Override
    @Transactional
    public DocumentDraft createAgentVoucherDraft(UUID actorId, UUID ledgerId, UUID documentId) {
        return draftService.create(actorId, ledgerId, documentId);
    }

    private void requireWriteRole(UUID actorId, UUID ledgerId) {
        if (!Set.of(LedgerRole.OWNER, LedgerRole.EDITOR, LedgerRole.AGENT)
                .contains(ledgerAccess.requireMembership(actorId, ledgerId))) {
            throw problem("The current user cannot process documents");
        }
    }

    private ApiProblemException problem(String detail) {
        return new ApiProblemException(422, "EXTRACTION_DRAFT_UNSUPPORTED", "Extraction draft unsupported",
                detail, false);
    }

    private String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception exception) {
            throw new ApiProblemException(500, "EXTRACTION_HASH_FAILED", "Extraction hash failed",
                    "The extraction result could not be hashed", false);
        }
    }
}
