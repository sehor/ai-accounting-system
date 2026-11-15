package com.example.accounting.documents.internal.persistence;

import com.example.accounting.shared.json.ApplicationJsonConfiguration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import com.example.accounting.documents.DocumentDraft;
import com.example.accounting.documents.internal.port.DocumentDraftRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcDocumentDraftRepository implements DocumentDraftRepository {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    @Autowired
    public JdbcDocumentDraftRepository(JdbcTemplate jdbc,
            @Qualifier(ApplicationJsonConfiguration.MAPPER_BEAN) ObjectMapper applicationJson) { this.jdbc = jdbc;
        this.mapper = applicationJson;
    }

    public JdbcDocumentDraftRepository(JdbcTemplate jdbc) {
        this(jdbc, ApplicationJsonConfiguration.newMapper());
    }

    @Override
    public void lockLedger(UUID ledgerId) {
        jdbc.queryForObject("select id from ledger where id = ? for no key update", UUID.class, ledgerId);
    }

    @Override
    public boolean hasLegacyVoucher(UUID ledgerId, UUID documentId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists (select 1 from voucher_idempotency
                where ledger_id = ? and idempotency_key = ?)
                """, Boolean.class, ledgerId, "document-extraction:" + documentId));
    }

    @Override
    public Optional<DocumentDraft> find(UUID ledgerId, UUID documentId, boolean lock) {
        return Optional.ofNullable(jdbc.query("""
                select id, document_id, extraction_id, content::text, version, voucher_id
                from document_voucher_draft where ledger_id = ? and document_id = ?
                """ + (lock ? " for update" : ""), rs -> {
            if (!rs.next()) return null;
            UUID voucherId = rs.getObject("voucher_id", UUID.class);
            try {
                return new DocumentDraft(rs.getObject("id", UUID.class), documentId,
                        rs.getObject("extraction_id", UUID.class), voucherId == null ? "DRAFT" : "CONFIRMED",
                        rs.getLong("version"), mapper.readValue(rs.getString("content"), DocumentDraft.Content.class),
                        List.of(), voucherId);
            } catch (JsonProcessingException e) { throw new IllegalStateException("Invalid stored document draft", e); }
        }, ledgerId, documentId));
    }

    @Override
    public void create(UUID actorId, UUID ledgerId, UUID documentId, UUID extractionId, DocumentDraft.Content content) {
        jdbc.update("""
                insert into document_voucher_draft
                (id, ledger_id, document_id, extraction_id, content, created_by, updated_by)
                values (?, ?, ?, ?, ?::jsonb, ?, ?) on conflict (ledger_id, document_id) do nothing
                """, UUID.randomUUID(), ledgerId, documentId, extractionId, json(content), actorId, actorId);
    }

    @Override
    public boolean update(UUID actorId, UUID ledgerId, UUID documentId, long version, DocumentDraft.Content content) {
        return jdbc.update("""
                update document_voucher_draft set content = ?::jsonb, version = version + 1,
                updated_by = ?, updated_at = now()
                where ledger_id = ? and document_id = ? and version = ? and voucher_id is null
                """, json(content), actorId, ledgerId, documentId, version) == 1;
    }

    @Override
    public void confirm(UUID actorId, UUID ledgerId, UUID documentId, UUID voucherId) {
        int count = jdbc.update("""
                update document_voucher_draft set voucher_id = ?, version = version + 1,
                updated_by = ?, updated_at = now()
                where ledger_id = ? and document_id = ? and voucher_id is null
                """, voucherId, actorId, ledgerId, documentId);
        if (count != 1) throw new IllegalStateException("Document draft confirmation lost its row lock");
    }

    @Override
    public Optional<UUID> openPeriodForDate(UUID ledgerId, LocalDate date) {
        return jdbc.query("""
                select id from accounting_period where ledger_id = ? and status = 'OPEN'
                and ? between start_date and end_date
                """, rs -> rs.next() ? Optional.of(rs.getObject(1, UUID.class)) : Optional.empty(), ledgerId, date);
    }

    private String json(Object value) {
        try { return mapper.writeValueAsString(value); }
        catch (JsonProcessingException e) { throw new IllegalArgumentException("Invalid document draft", e); }
    }
}
