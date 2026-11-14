package com.example.accounting.ledger.internal.application;

import com.example.accounting.ledger.LedgerReportFormulaLifecycle;
import com.example.accounting.ledger.internal.port.ReportFormulaRepository;
import com.example.accounting.shared.web.ApiProblemException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Ledger-owned state transitions; formula validation and trial calculation are supplied by the caller. */
@Service
public class DefaultLedgerReportFormulaLifecycle implements LedgerReportFormulaLifecycle {
    private final ReportFormulaRepository formulas;

    public DefaultLedgerReportFormulaLifecycle(ReportFormulaRepository formulas) {
        this.formulas = formulas;
    }

    @Override
    @Transactional(readOnly = true)
    public Workspace workspace(UUID ledgerId, String code) {
        ReportFormulaRepository.Snapshot snapshot = formulas.findSnapshot(ledgerId, code)
                .orElseThrow(() -> problem(404, "REPORT_FORMULA_NOT_FOUND", "Report formula not found",
                        "The ledger has no " + code + " formula"));
        ReportFormulaRepository.Revision draft = formulas.findDraft(ledgerId, code).orElse(null);
        return new Workspace(publishedView(snapshot), draft == null ? null : draftView(draft));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Draft createDraft(UUID actorId, UUID ledgerId, String code) {
        ReportFormulaRepository.Snapshot snapshot = formulas.findSnapshot(ledgerId, code)
                .orElseThrow(() -> problem(404, "REPORT_FORMULA_NOT_FOUND", "Report formula not found",
                        "The ledger has no " + code + " formula"));
        if (formulas.findDraft(ledgerId, code).isPresent()) {
            throw problem(409, "REPORT_FORMULA_DRAFT_EXISTS", "Draft already exists",
                    "A draft already exists for this formula; discard or update it");
        }
        formulas.createDraft(snapshot.id(), snapshot.formulaJson(),
                snapshot.publishedVersion(), actorId);
        ReportFormulaRepository.Revision draft = formulas.findDraft(ledgerId, code).orElseThrow();
        return draftView(draft);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Draft saveDraft(UUID actorId, UUID ledgerId, String code, long expectedDraftVersion,
                           Function<Workspace, String> edit) {
        ReportFormulaRepository.Snapshot snapshot = formulas.findSnapshot(ledgerId, code)
                .orElseThrow(() -> problem(404, "REPORT_FORMULA_NOT_FOUND", "Report formula not found",
                        "The ledger has no " + code + " formula"));
        ReportFormulaRepository.Revision draft = formulas.findDraft(ledgerId, code)
                .orElseThrow(() -> problem(404, "REPORT_FORMULA_DRAFT_NOT_FOUND", "Draft not found",
                        "Create a draft before editing this formula"));
        requireDraftVersion(draft, expectedDraftVersion);
        String mergedJson = edit.apply(new Workspace(publishedView(snapshot), draftView(draft)));
        if (!formulas.updateDraft(draft.id(), mergedJson, draft.draftVersion(), actorId)) {
            throw versionConflict();
        }
        formulas.recordAudit(ledgerId, snapshot.id(), "SAVE", actorId, draft.definitionJson(), mergedJson);
        return draftView(formulas.findDraft(ledgerId, code).orElseThrow());
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void discardDraft(UUID actorId, UUID ledgerId, String code) {
        ReportFormulaRepository.Snapshot snapshot = formulas.findSnapshot(ledgerId, code)
                .orElseThrow(() -> problem(404, "REPORT_FORMULA_NOT_FOUND", "Report formula not found",
                        "The ledger has no " + code + " formula"));
        ReportFormulaRepository.Revision draft = formulas.findDraft(ledgerId, code)
                .orElseThrow(() -> problem(404, "REPORT_FORMULA_DRAFT_NOT_FOUND", "Draft not found",
                        "There is no draft to discard"));
        formulas.deleteDraft(draft.id());
        formulas.recordAudit(ledgerId, snapshot.id(), "DISCARD", actorId, draft.definitionJson(), null);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Draft resetDraft(UUID actorId, UUID ledgerId, String code, long expectedDraftVersion) {
        ReportFormulaRepository.Snapshot snapshot = formulas.findSnapshot(ledgerId, code)
                .orElseThrow(() -> problem(404, "REPORT_FORMULA_NOT_FOUND", "Report formula not found",
                        "The ledger has no " + code + " formula"));
        ReportFormulaRepository.Revision draft = formulas.findDraft(ledgerId, code)
                .orElseThrow(() -> problem(404, "REPORT_FORMULA_DRAFT_NOT_FOUND", "Draft not found",
                        "Create a draft before resetting it to the published definition"));
        requireDraftVersion(draft, expectedDraftVersion);
        if (!formulas.updateDraft(draft.id(), snapshot.formulaJson(), draft.draftVersion(), actorId)) {
            throw versionConflict();
        }
        formulas.recordAudit(ledgerId, snapshot.id(), "RESET", actorId, draft.definitionJson(),
                snapshot.formulaJson());
        return draftView(formulas.findDraft(ledgerId, code).orElseThrow());
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public <T> T preview(UUID ledgerId, String code, long expectedDraftVersion,
                         Function<Workspace, Trial<T>> trial) {
        ReportFormulaRepository.Snapshot snapshot = formulas.findSnapshot(ledgerId, code)
                .orElseThrow(() -> problem(404, "REPORT_FORMULA_NOT_FOUND", "Report formula not found",
                        "The ledger has no " + code + " formula"));
        ReportFormulaRepository.Revision draft = formulas.findDraft(ledgerId, code)
                .orElseThrow(() -> problem(404, "REPORT_FORMULA_DRAFT_NOT_FOUND", "Draft not found",
                        "Create a draft before previewing this formula"));
        requireDraftVersion(draft, expectedDraftVersion);
        Trial<T> outcome = trial.apply(new Workspace(publishedView(snapshot), draftView(draft)));
        if (outcome.successful()) {
            formulas.updateDraftPreviewState(draft.id(), draft.draftVersion(), outcome.hasWarnings());
        }
        return outcome.result();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public int publish(UUID actorId, UUID ledgerId, String code, int expectedPublishedVersion,
                       long expectedDraftVersion, boolean acknowledgeWarnings,
                       Function<Workspace, Publication> prepare) {
        ReportFormulaRepository.Snapshot snapshot = formulas.lockSnapshot(ledgerId, code)
                .orElseThrow(() -> problem(404, "REPORT_FORMULA_NOT_FOUND", "Report formula not found",
                        "The ledger has no " + code + " formula"));
        if (snapshot.publishedVersion() != expectedPublishedVersion) {
            throw versionConflict();
        }
        ReportFormulaRepository.Revision draft = formulas.lockDraft(ledgerId, code)
                .orElseThrow(() -> problem(404, "REPORT_FORMULA_DRAFT_NOT_FOUND", "Draft not found",
                        "There is no draft to publish"));
        if (!Objects.equals(draft.draftVersion(), expectedDraftVersion)) {
            throw versionConflict();
        }
        if (!Objects.equals(draft.lastPreviewedDraftVersion(), draft.draftVersion())) {
            throw problem(409, "REPORT_FORMULA_PREVIEW_REQUIRED", "Preview required",
                    "Preview the draft before publishing it");
        }
        if (draft.previewHasWarnings() && !acknowledgeWarnings) {
            throw problem(422, "REPORT_FORMULA_WARNING_ACK_REQUIRED", "Warning acknowledgement required",
                    "The preview reported unbalanced checks; acknowledge the warnings to publish");
        }
        Publication publication = prepare.apply(new Workspace(publishedView(snapshot), draftView(draft)));
        String publishedJson = publication.definitionJson();
        int newVersion = snapshot.publishedVersion() + 1;
        UUID revisionId = formulas.insertPublished(snapshot.id(), publishedJson,
                snapshot.publishedVersion(), newVersion, "USER", null, actorId);
        formulas.replaceAccountReferences(revisionId, ledgerId, publication.accountIds());
        formulas.publishSnapshot(snapshot.id(), publication.kind(), publishedJson,
                newVersion, actorId);
        formulas.deleteDraft(draft.id());
        formulas.recordAudit(ledgerId, snapshot.id(), "PUBLISH", actorId,
                snapshot.formulaJson(), publishedJson);
        return newVersion;
    }

    @Override
    @Transactional(readOnly = true)
    public History versions(UUID ledgerId, String code, int page, int pageSize) {
        if (page < 1 || pageSize < 1 || pageSize > 100) {
            throw problem(400, "PAGINATION_INVALID", "Invalid pagination",
                    "page must be positive and pageSize must be between 1 and 100");
        }
        if (!formulas.findSnapshot(ledgerId, code).isPresent()) {
            throw problem(404, "REPORT_FORMULA_NOT_FOUND", "Report formula not found",
                    "The ledger has no " + code + " formula");
        }
        List<ReportFormulaRepository.Revision> revisions =
                formulas.listPublishedVersions(ledgerId, code, page, pageSize);
        long total = formulas.countPublishedVersions(ledgerId, code);
        return new History(revisions.stream().map(this::versionView).toList(), total);
    }

    @Override
    @Transactional(readOnly = true)
    public Version version(UUID ledgerId, String code, int version) {
        return formulas.findPublishedVersion(ledgerId, code, version)
                .map(this::versionView)
                .orElseThrow(() -> problem(404, "REPORT_FORMULA_NOT_FOUND", "Report formula version not found",
                        "The ledger has no published version " + version + " of " + code));
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public int rollback(UUID actorId, UUID ledgerId, String code, int version, int expectedPublishedVersion,
                        Function<RollbackContext, Publication> prepare) {
        ReportFormulaRepository.Snapshot snapshot = formulas.lockSnapshot(ledgerId, code)
                .orElseThrow(() -> problem(404, "REPORT_FORMULA_NOT_FOUND", "Report formula not found",
                        "The ledger has no " + code + " formula"));
        if (snapshot.publishedVersion() != expectedPublishedVersion) {
            throw versionConflict();
        }
        if (formulas.findDraft(ledgerId, code).isPresent()) {
            throw problem(409, "REPORT_FORMULA_DRAFT_EXISTS", "Draft already exists",
                    "Discard the existing draft before rolling back");
        }
        ReportFormulaRepository.Revision historical = formulas.findPublishedVersion(ledgerId, code, version)
                .orElseThrow(() -> problem(404, "REPORT_FORMULA_NOT_FOUND", "Report formula version not found",
                        "The ledger has no published version " + version + " of " + code));
        Publication publication = prepare.apply(new RollbackContext(publishedView(snapshot), versionView(historical)));
        String rollbackJson = publication.definitionJson();
        int newVersion = snapshot.publishedVersion() + 1;
        UUID revisionId = formulas.insertPublished(snapshot.id(), rollbackJson,
                snapshot.publishedVersion(), newVersion, "ROLLBACK", version, actorId);
        formulas.replaceAccountReferences(revisionId, ledgerId, publication.accountIds());
        formulas.publishSnapshot(snapshot.id(), publication.kind(), rollbackJson,
                newVersion, actorId);
        formulas.recordAudit(ledgerId, snapshot.id(), "ROLLBACK", actorId,
                snapshot.formulaJson(), rollbackJson);
        return newVersion;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<String> initialDefinition(UUID ledgerId, String code) {
        return formulas.findPublishedVersion(ledgerId, code, 1)
                .map(ReportFormulaRepository.Revision::definitionJson);
    }

    private Published publishedView(ReportFormulaRepository.Snapshot snapshot) {
        return new Published(snapshot.code(), snapshot.name(), snapshot.formulaJson(), snapshot.publishedVersion());
    }

    private Draft draftView(ReportFormulaRepository.Revision draft) {
        return new Draft(draft.definitionJson(), draft.basePublishedVersion(), draft.draftVersion(),
                draft.lastPreviewedDraftVersion(), draft.previewHasWarnings(), draft.updatedAt());
    }

    private Version versionView(ReportFormulaRepository.Revision revision) {
        return new Version(revision.definitionJson(), revision.publishedVersion(), revision.source(),
                revision.rollbackOfVersion(), revision.createdBy(), revision.createdAt());
    }

    private void requireDraftVersion(ReportFormulaRepository.Revision draft, long expected) {
        if (draft.draftVersion() != expected) {
            throw versionConflict();
        }
    }

    private ApiProblemException versionConflict() {
        return problem(409, "REPORT_FORMULA_VERSION_CONFLICT", "Version conflict",
                "The draft or published version changed; reload and retry");
    }

    private ApiProblemException problem(int status, String code, String title, String detail) {
        return new ApiProblemException(status, code, title, detail, false);
    }
}
