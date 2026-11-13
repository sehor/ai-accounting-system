package com.example.accounting.documents.internal.persistence;

import com.example.accounting.documents.ExtractionResponses;
import com.example.accounting.documents.internal.port.ExtractionRepository;
import com.example.accounting.documents.internal.port.DocumentExtractor;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcExtractionRepository implements ExtractionRepository {

    private final JdbcTemplate jdbc;

    public JdbcExtractionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void create(UUID extractionId, UUID ledgerId, UUID documentId, DocumentExtractor.Result result,
                       String inputHash, String outputHash) {
        jdbc.update("""
                insert into document_extraction (id, ledger_id, document_id, provider, provider_version,
                    structured_result, source_references, input_hash, output_hash)
                values (?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?)
                """, extractionId, ledgerId, documentId, result.provider(), result.providerVersion(),
                result.structuredResult(), result.sourceReferences(), inputHash, outputHash);
    }

    @Override
    public List<ExtractionResponses.Extraction> list(UUID ledgerId, UUID documentId) {
        return jdbc.query("""
                select id, document_id, provider, status, structured_result::text
                from document_extraction where ledger_id = ? and document_id = ? order by created_at, id
                """, (rs, rowNum) -> new ExtractionResponses.Extraction(rs.getObject("id", UUID.class),
                rs.getObject("document_id", UUID.class), rs.getString("provider"), rs.getString("status"),
                rs.getString("structured_result")), ledgerId, documentId);
    }

}
