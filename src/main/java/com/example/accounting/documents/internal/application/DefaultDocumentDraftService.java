package com.example.accounting.documents.internal.application;

import com.example.accounting.shared.json.ApplicationJsonConfiguration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import com.example.accounting.documents.DocumentDraft;
import com.example.accounting.documents.DocumentDraftService;
import com.example.accounting.documents.DocumentService;
import com.example.accounting.documents.internal.port.DocumentDraftRepository;
import com.example.accounting.documents.internal.port.ExtractionRepository;
import com.example.accounting.ledger.LedgerAccessService;
import com.example.accounting.ledger.LedgerRole;
import com.example.accounting.shared.web.ApiProblemException;
import com.example.accounting.voucher.GeneratedVoucherCommandService;
import com.example.accounting.voucher.VoucherRequests;
import com.example.accounting.voucher.VoucherResponses;
import com.example.accounting.voucher.VoucherService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validator;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DefaultDocumentDraftService implements DocumentDraftService {
    private static final Set<LedgerRole> EDIT_ROLES = Set.of(LedgerRole.OWNER, LedgerRole.EDITOR, LedgerRole.AGENT);
    private final DocumentDraftRepository drafts;
    private final ExtractionRepository extractions;
    private final DocumentService documents;
    private final VoucherService vouchers;
    private final GeneratedVoucherCommandService generatedVouchers;
    private final LedgerAccessService access;
    private final Validator validator;
    private final ObjectMapper mapper;

    @Autowired
    public DefaultDocumentDraftService(DocumentDraftRepository drafts, ExtractionRepository extractions,
            DocumentService documents, VoucherService vouchers, GeneratedVoucherCommandService generatedVouchers,
            LedgerAccessService access, Validator validator,
            @Qualifier(ApplicationJsonConfiguration.MAPPER_BEAN) ObjectMapper applicationJson) {
        this.drafts = drafts;
        this.extractions = extractions;
        this.documents = documents;
        this.vouchers = vouchers;
        this.generatedVouchers = generatedVouchers;
        this.access = access;
        this.validator = validator;
        this.mapper = applicationJson;
    }

    public DefaultDocumentDraftService(DocumentDraftRepository drafts, ExtractionRepository extractions,
            DocumentService documents, VoucherService vouchers, GeneratedVoucherCommandService generatedVouchers,
            LedgerAccessService access, Validator validator) {
        this(drafts, extractions, documents, vouchers, generatedVouchers, access, validator,
                ApplicationJsonConfiguration.newMapper());
    }

    @Override
    @Transactional
    public DocumentDraft create(UUID actorId, UUID ledgerId, UUID documentId) {
        requireEdit(actorId, ledgerId);
        documents.find(actorId, ledgerId, documentId);
        var existing = drafts.find(ledgerId, documentId, false);
        if (existing.isPresent()) return withPending(existing.get());
        requireNoLegacyVoucher(ledgerId, documentId);
        var extraction = extractions.list(ledgerId, documentId).stream()
                .filter(item -> "SUCCEEDED".equals(item.status()) && !"mock".equalsIgnoreCase(item.provider()))
                .reduce((first, second) -> second)
                .orElseThrow(() -> problem(422, "EXTRACTION_DRAFT_UNSUPPORTED", "票据尚无成功的真实提取结果"));
        DocumentDraft.Content content;
        try {
            var result = mapper.readTree(extraction.structuredResult());
            LocalDate date = null;
            // Only a supplied business date is evidence. Never substitute today's date or an open period.
            String rawDate = result.path("documentDate").asText("");
            if (rawDate.isBlank()) rawDate = result.path("invoiceDate").asText("");
            if (!rawDate.isBlank()) {
                try { date = LocalDate.parse(rawDate); } catch (java.time.format.DateTimeParseException ignored) { }
            }
            BigDecimal amount = decimal(result.path("totalAmount").asText());
            BigDecimal rate = decimal(result.path("exchangeRate").asText());
            String currency = result.path("currency").asText("");
            content = new DocumentDraft.Content(date, "票据提取：待确认科目及业务日期",
                    List.of(new VoucherRequests.Line(null, "DEBIT", currency, amount, rate, "票据提取"),
                            new VoucherRequests.Line(null, "CREDIT", currency, amount, rate, "票据提取")));
        } catch (Exception e) {
            throw problem(422, "EXTRACTION_DRAFT_UNSUPPORTED", "提取结果无法转换为可编辑草稿");
        }
        drafts.create(actorId, ledgerId, documentId, extraction.id(), content);
        return withPending(load(ledgerId, documentId, false));
    }

    @Override
    @Transactional(readOnly = true)
    public DocumentDraft find(UUID actorId, UUID ledgerId, UUID documentId) {
        documents.find(actorId, ledgerId, documentId);
        return withPending(load(ledgerId, documentId, false));
    }

    @Override
    @Transactional
    public DocumentDraft update(UUID actorId, UUID ledgerId, UUID documentId, DocumentDraft.Update request) {
        requireEdit(actorId, ledgerId);
        documents.find(actorId, ledgerId, documentId);
        if (request == null || request.expectedVersion() == null || request.content() == null
                || request.content().lines() == null || request.content().lines().size() > 1000
                || request.content().lines().stream().anyMatch(java.util.Objects::isNull)
                || (request.content().summary() != null && request.content().summary().length() > 1000)) {
            throw problem(422, "DOCUMENT_DRAFT_INVALID", "请提供草稿版本、内容及有效分录列表");
        }
        if (!drafts.update(actorId, ledgerId, documentId, request.expectedVersion(), request.content())) {
            throw problem(409, "DOCUMENT_DRAFT_CONFLICT", "草稿已变更或已确认，请重新读取");
        }
        return withPending(load(ledgerId, documentId, false));
    }

    @Override
    @Transactional
    public VoucherResponses.Voucher confirm(UUID actorId, UUID ledgerId, UUID documentId, Long expectedVersion) {
        requirePostingRole(actorId, ledgerId);
        // Same ledger-first order as voucher commands and closing. Serialize confirmation across actors.
        drafts.lockLedger(ledgerId);
        requirePostingRole(actorId, ledgerId);
        documents.find(actorId, ledgerId, documentId);
        DocumentDraft draft = load(ledgerId, documentId, true);
        if (draft.voucherId() != null) return vouchers.find(actorId, ledgerId, draft.voucherId());
        requireNoLegacyVoucher(ledgerId, documentId);
        if (expectedVersion == null || draft.version() != expectedVersion) {
            throw problem(409, "DOCUMENT_DRAFT_CONFLICT", "草稿版本已变更，请重新读取后确认");
        }
        List<String> pending = pending(draft.content());
        if (!pending.isEmpty()) throw problem(422, "DOCUMENT_DRAFT_INCOMPLETE", String.join("；", pending));
        UUID periodId = drafts.openPeriodForDate(ledgerId, draft.content().voucherDate())
                .orElseThrow(() -> problem(422, "DOCUMENT_DRAFT_PERIOD_INVALID", "业务日期不属于开放期间，请核对日期或期间状态"));
        var request = new VoucherRequests.Create(periodId, draft.content().voucherDate(), "记", null,
                draft.content().summary(), draft.content().lines());
        if (!validator.validate(request).isEmpty()) {
            throw problem(422, "DOCUMENT_DRAFT_INCOMPLETE", "请补全有效的分录金额、币种、汇率及辅助信息");
        }
        var voucher = generatedVouchers.createGenerated(actorId, ledgerId, request,
                "document-draft:" + draft.id(), "DOCUMENT", documentId);
        drafts.confirm(actorId, ledgerId, documentId, voucher.id());
        return voucher;
    }

    private DocumentDraft load(UUID ledgerId, UUID documentId, boolean lock) {
        return drafts.find(ledgerId, documentId, lock)
                .orElseThrow(() -> problem(404, "DOCUMENT_DRAFT_NOT_FOUND", "票据草稿不存在"));
    }

    private DocumentDraft withPending(DocumentDraft draft) {
        List<String> fields = draft.voucherId() == null ? pending(draft.content()) : List.of();
        return new DocumentDraft(draft.id(), draft.documentId(), draft.extractionId(), draft.status(),
                draft.version(), draft.content(), fields, draft.voucherId());
    }

    private List<String> pending(DocumentDraft.Content content) {
        List<String> fields = new ArrayList<>();
        if (content.voucherDate() == null) fields.add("业务日期待确认");
        if (content.lines() == null || content.lines().size() < 2) fields.add("至少需要两条分录");
        if (content.lines() != null) {
            for (int i = 0; i < content.lines().size(); i++) {
                var line = content.lines().get(i);
                if (line.accountId() == null) fields.add("第 " + (i + 1) + " 行科目待确认");
                if (line.originalAmount() == null || line.originalAmount().signum() <= 0
                        || line.exchangeRate() == null || line.exchangeRate().signum() <= 0
                        || line.currency() == null || !line.currency().matches("[A-Z]{3}")
                        || !Set.of("DEBIT", "CREDIT").contains(line.side() == null ? "" : line.side())) {
                    fields.add("第 " + (i + 1) + " 行金额、币种、汇率或方向待确认");
                }
            }
        }
        return fields;
    }

    private BigDecimal decimal(String value) {
        try { return new BigDecimal(value); } catch (NumberFormatException e) { return null; }
    }

    private void requireNoLegacyVoucher(UUID ledgerId, UUID documentId) {
        if (drafts.hasLegacyVoucher(ledgerId, documentId)) {
            throw problem(409, "DOCUMENT_LEGACY_VOUCHER_REVIEW_REQUIRED", "票据已有旧流程凭证关联，请先核对历史凭证，避免重复记账");
        }
    }

    private void requireEdit(UUID actorId, UUID ledgerId) {
        if (!EDIT_ROLES.contains(access.requireMembership(actorId, ledgerId))) {
            throw problem(403, "INSUFFICIENT_LEDGER_ROLE", "当前用户不能编辑票据草稿");
        }
    }

    private void requirePostingRole(UUID actorId, UUID ledgerId) {
        if (!Set.of(LedgerRole.OWNER, LedgerRole.EDITOR).contains(access.requireMembership(actorId, ledgerId))) {
            throw problem(403, "INSUFFICIENT_LEDGER_ROLE", "需要账套所有者或编辑者确认记账");
        }
    }

    private ApiProblemException problem(int status, String code, String detail) {
        return new ApiProblemException(status, code, "Document voucher draft", detail, false);
    }
}
