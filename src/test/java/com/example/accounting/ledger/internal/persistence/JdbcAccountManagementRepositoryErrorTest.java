package com.example.accounting.ledger.internal.persistence;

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
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;

/** Synthetic SQL failures cover cases that normal HTTP input cannot reliably produce. */
class JdbcAccountManagementRepositoryErrorTest {
    private static final String MAPPING_GUARD =
            "ERROR: child account must inherit its mapped parent standard account key";

    @ParameterizedTest
    @ValueSource(strings = {"ERROR", "错误"})
    void mapsOnlyTheKnownPostgresGuardWithoutLeakingSqlDetails(String severity) {
        var failure = failure(severity + ": child account must inherit its mapped parent standard account key"
                + "\n  Where: PL/pgSQL function enforce_account_hierarchy_and_lock()", "P0001");
        assertThatThrownBy(() -> update(failure)).isInstanceOfSatisfying(ApiProblemException.class, problem -> {
            org.assertj.core.api.Assertions.assertThat(problem.status()).isEqualTo(409);
            org.assertj.core.api.Assertions.assertThat(problem.code()).isEqualTo("ACCOUNT_PARENT_MAPPING_MISMATCH");
            org.assertj.core.api.Assertions.assertThat(problem.getMessage()).doesNotContain("PL/pgSQL", "update ledger_account");
            org.assertj.core.api.Assertions.assertThat(problem.getCause()).isSameAs(failure);
        });
    }

    @Test
    void retainsAnUnrelatedGuardFailure() {
        var failure = failure("ERROR: unrelated database guard", "P0001");
        assertThatThrownBy(() -> update(failure)).isSameAs(failure);
    }

    @Test
    void requiresTheExpectedSqlStateEvenWhenTheMessageMatches() {
        var failure = failure(MAPPING_GUARD, "08006");
        assertThatThrownBy(() -> update(failure)).isSameAs(failure);
    }

    private UncategorizedSQLException failure(String message, String state) {
        return new UncategorizedSQLException("account update", "update ledger_account", new SQLException(message, state));
    }

    private void update(UncategorizedSQLException failure) {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.update(anyString(), any(Object[].class))).thenThrow(failure);
        new JdbcAccountManagementRepository(jdbc).update(UUID.randomUUID(), UUID.randomUUID(), 0,
                "140301", "test", "CURRENT_ASSET", "DEBIT", "ACTIVE", UUID.randomUUID(), 2,
                false, null, false, null);
    }
}
