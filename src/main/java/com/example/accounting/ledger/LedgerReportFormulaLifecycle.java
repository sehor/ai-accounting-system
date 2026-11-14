package com.example.accounting.ledger;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * Business operations on ledger-owned formula drafts and published history.
 * Callers authorize the actor before invoking this contract. Writes require the
 * caller's existing transaction; callbacks run synchronously inside that same
 * transaction and must not publish externally or retain the supplied context.
 * Persistence identities, migration operations and individual audit/index writes
 * deliberately remain private to ledger.
 */
public interface LedgerReportFormulaLifecycle {
    record Published(String code, String name, String formulaJson, int publishedVersion) {}

    record Draft(String definitionJson, int basePublishedVersion, long draftVersion,
                 Long lastPreviewedDraftVersion, boolean previewHasWarnings, OffsetDateTime updatedAt) {}

    record Workspace(Published published, Draft draft) {}

    record Version(String definitionJson, int publishedVersion, String source,
                   Integer rollbackOfVersion, UUID createdBy, OffsetDateTime createdAt) {}

    record History(List<Version> items, long total) {
        public History { items = List.copyOf(items); }
    }

    /** Validated publication, including its concrete account-reference index. */
    record Publication(String kind, String definitionJson, Set<UUID> accountIds) {
        public Publication { accountIds = Set.copyOf(accountIds); }
    }

    /** A blocking validation result must not mark the draft as previewed. */
    record Trial<T>(T result, boolean successful, boolean hasWarnings) {}

    record RollbackContext(Published published, Version historical) {}

    Workspace workspace(UUID ledgerId, String code);
    Draft createDraft(UUID actorId, UUID ledgerId, String code);
    Draft saveDraft(UUID actorId, UUID ledgerId, String code, long expectedDraftVersion,
                    Function<Workspace, String> edit);
    void discardDraft(UUID actorId, UUID ledgerId, String code);
    Draft resetDraft(UUID actorId, UUID ledgerId, String code, long expectedDraftVersion);
    <T> T preview(UUID ledgerId, String code, long expectedDraftVersion,
                  Function<Workspace, Trial<T>> trial);

    /** Snapshot lock, draft lock, version/preview gates, then preparation and atomic publication. */
    int publish(UUID actorId, UUID ledgerId, String code, int expectedPublishedVersion,
                long expectedDraftVersion, boolean acknowledgeWarnings,
                Function<Workspace, Publication> prepare);

    History versions(UUID ledgerId, String code, int page, int pageSize);
    Version version(UUID ledgerId, String code, int version);

    /** Legacy category fields may be inherited from the initial published definition. */
    Optional<String> initialDefinition(UUID ledgerId, String code);

    /** Snapshot lock and version/draft gates precede validation of historical content. */
    int rollback(UUID actorId, UUID ledgerId, String code, int version, int expectedPublishedVersion,
                 Function<RollbackContext, Publication> prepare);
}
