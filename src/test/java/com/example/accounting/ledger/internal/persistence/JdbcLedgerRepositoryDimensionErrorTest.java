package com.example.accounting.ledger.internal.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.accounting.shared.web.ApiProblemException;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

class JdbcLedgerRepositoryDimensionErrorTest {
    @ParameterizedTest
    @CsvSource({"TYPE, ERROR", "TYPE, 错误", "VALUE, ERROR", "VALUE, 错误"})
    void classifiesStructuredConstraintRegardlessOfLocalizedMessage(String operation, String severity) {
        String constraint = operation.equals("TYPE") ? "uk_dimension_type_ledger_code" : "uk_dimension_value_type_code";
        var failure = failure("23505", constraint, severity);
        assertThatThrownBy(() -> insert(operation, failure)).isInstanceOfSatisfying(ApiProblemException.class, problem -> {
            assertThat(problem.status()).isEqualTo(409);
            assertThat(problem.code()).isEqualTo("DIMENSION_" + operation + "_CODE_CONFLICT");
            assertThat(problem.retryable()).isFalse();
            assertThat(problem.getMessage()).doesNotContain(constraint, "sensitive SQL");
            assertThat(problem.getCause()).isSameAs(failure);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"dimension_type_pkey", "uk_dimension_value_type_code"})
    void unrelatedConstraintRemainsTheOriginalFailure(String constraint) {
        var failure = failure("23505", constraint, "ERROR");
        assertThatThrownBy(() -> insert("TYPE", failure)).isSameAs(failure);
    }

    @Test
    void matchingConstraintWithWrongSqlStateIsNotAClientConflict() {
        var failure = failure("08006", "uk_dimension_type_ledger_code", "ERROR");
        assertThatThrownBy(() -> insert("TYPE", failure)).isSameAs(failure);
    }

    @Test
    void absentServerMetadataIsNotClassifiedFromMessageText() {
        var failure = new DuplicateKeyException("jdbc", new PSQLException("uk_dimension_type_ledger_code", PSQLState.UNIQUE_VIOLATION));
        assertThatThrownBy(() -> insert("TYPE", failure)).isSameAs(failure);
    }

    @Test
    void genericSqlExceptionIsNotClassifiedFromConstraintText() {
        var failure = new DuplicateKeyException("jdbc", new SQLException("uk_dimension_type_ledger_code", "23505"));
        assertThatThrownBy(() -> insert("TYPE", failure)).isSameAs(failure);
    }

    private DuplicateKeyException failure(String state, String constraint, String severity) {
        var server = mock(ServerErrorMessage.class);
        when(server.getSQLState()).thenReturn(state);
        when(server.getConstraint()).thenReturn(constraint);
        when(server.toString()).thenReturn(severity + ": sensitive SQL and " + constraint);
        return new DuplicateKeyException("jdbc", new PSQLException(server));
    }

    private void insert(String operation, DuplicateKeyException failure) {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.update(anyString(), any(Object[].class))).thenThrow(failure);
        var repository = new JdbcLedgerRepository(jdbc);
        if (operation.equals("TYPE")) repository.createDimensionType(UUID.randomUUID(), UUID.randomUUID(), "D", "D", false);
        else repository.createDimensionValue(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "A", "A");
    }
}
