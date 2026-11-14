package com.example.accounting.ledger.internal.application;

import com.example.accounting.ledger.LedgerRequests;
import com.example.accounting.ledger.LedgerResponses;
import com.example.accounting.ledger.internal.port.LedgerRepository;
import com.example.accounting.shared.audit.AuditSnapshotSerializer;
import com.example.accounting.shared.web.ApiProblemException;
import java.util.Locale;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Dimension mutations after the facade's write-role checks and ledger lock. */
@Component
public class LedgerDimensionCommands {
    private final LedgerRepository ledgers;
    private final AuditSnapshotSerializer auditSnapshots;

    public LedgerDimensionCommands(LedgerRepository ledgers, AuditSnapshotSerializer auditSnapshots) {
        this.ledgers = ledgers;
        this.auditSnapshots = auditSnapshots;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public LedgerResponses.DimensionType createDimensionType(
            UUID actorId, UUID ledgerId, LedgerRequests.DimensionTypeCreate request) {
        UUID id = UUID.randomUUID();
        ledgers.createDimensionType(id, ledgerId, request.code().trim().toUpperCase(Locale.ROOT),
                request.name().trim(), Boolean.TRUE.equals(request.required()));
        LedgerResponses.DimensionType created = ledgers.findDimensionType(ledgerId, id).orElseThrow();
        ledgers.recordDimensionRevision(
                ledgerId, "DIMENSION_TYPE", id, "CREATE", actorId, "null", json(created));
        return created;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public LedgerResponses.DimensionType updateDimensionType(
            UUID actorId, UUID ledgerId, UUID typeId, LedgerRequests.DimensionTypePatch request) {
        LedgerResponses.DimensionType before = ledgers.findDimensionType(ledgerId, typeId).orElseThrow(() ->
                problem(404, "DIMENSION_TYPE_NOT_FOUND", "Dimension type not found",
                        "The dimension type is not available to this ledger"));
        if (request.name() == null && request.status() == null && request.required() == null) {
            throw problem(422, "DIMENSION_TYPE_PATCH_EMPTY", "Dimension type patch is empty",
                    "At least one mutable dimension type field is required");
        }
        String name = request.name() == null ? before.name() : request.name().trim();
        String status = request.status() == null ? before.status() : request.status();
        boolean required = request.required() == null ? before.required() : request.required();
        if (!ledgers.updateDimensionType(
                ledgerId, typeId, name, status, required, request.expectedVersion())) {
            throw problem(409, "DIMENSION_VERSION_CONFLICT", "Dimension version conflict",
                    "The dimension type was changed by another request");
        }
        LedgerResponses.DimensionType after = ledgers.findDimensionType(ledgerId, typeId).orElseThrow();
        ledgers.recordDimensionRevision(
                ledgerId, "DIMENSION_TYPE", typeId, "UPDATE", actorId, json(before), json(after));
        return after;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public LedgerResponses.DimensionValue createDimensionValue(
            UUID actorId, UUID ledgerId, UUID typeId, LedgerRequests.DimensionValueCreate request) {
        requireActiveDimensionType(ledgerId, typeId);
        UUID id = UUID.randomUUID();
        ledgers.createDimensionValue(id, ledgerId, typeId, request.code().trim(), request.name().trim());
        LedgerResponses.DimensionValue created = ledgers.findDimensionValue(ledgerId, id).orElseThrow();
        ledgers.recordDimensionRevision(
                ledgerId, "DIMENSION_VALUE", id, "CREATE", actorId, "null", json(created));
        return created;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public LedgerResponses.DimensionValue updateDimensionValue(
            UUID actorId, UUID ledgerId, UUID typeId, UUID valueId,
            LedgerRequests.DimensionValuePatch request) {
        LedgerResponses.DimensionValue before = ledgers.findDimensionValue(ledgerId, valueId)
                .filter(value -> value.dimensionTypeId().equals(typeId))
                .orElseThrow(() -> problem(404, "DIMENSION_VALUE_NOT_FOUND", "Dimension value not found",
                        "The dimension value is not available to this ledger and type"));
        if (request.name() == null && request.status() == null) {
            throw problem(422, "DIMENSION_VALUE_PATCH_EMPTY", "Dimension value patch is empty",
                    "At least one mutable dimension value field is required");
        }
        String name = request.name() == null ? before.name() : request.name().trim();
        String status = request.status() == null ? before.status() : request.status();
        if (!ledgers.updateDimensionValue(
                ledgerId, typeId, valueId, name, status, request.expectedVersion())) {
            throw problem(409, "DIMENSION_VERSION_CONFLICT", "Dimension version conflict",
                    "The dimension value was changed by another request");
        }
        LedgerResponses.DimensionValue after = ledgers.findDimensionValue(ledgerId, valueId).orElseThrow();
        ledgers.recordDimensionRevision(
                ledgerId, "DIMENSION_VALUE", valueId, "UPDATE", actorId, json(before), json(after));
        return after;
    }

    private String json(Object value) {
        return auditSnapshots.serialize(value, "ACCOUNT_AUDIT_FAILED", "Account audit failed",
                "The account change could not be serialized for audit");
    }

    private ApiProblemException problem(int status, String code, String title, String detail) {
        return new ApiProblemException(status, code, title, detail, false);
    }

    private void requireActiveDimensionType(UUID ledgerId, UUID typeId) {
        if (!ledgers.activeDimensionTypeExists(ledgerId, typeId)) {
            throw problem(404, "DIMENSION_TYPE_NOT_FOUND", "Dimension type not found",
                    "The dimension type is not available to this ledger");
        }
    }
}
