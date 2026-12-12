package com.example.accounting.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.accounting.identity.CurrentUserResolver;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DataIntegrityViolationException;

@SpringBootTest
class AccountManagementSchemaTest {

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private LedgerService ledgers;



    private boolean columnExists(String table, String column) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists (
                    select 1 from information_schema.columns
                    where table_schema = current_schema() and table_name = ? and column_name = ?)
                """, Boolean.class, table, column));
    }

    private boolean tableExists(String table) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists (
                    select 1 from information_schema.tables
                    where table_schema = current_schema() and table_name = ?)
                """, Boolean.class, table));
    }

    private boolean foreignKeyExists(String table, String constraint) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists (
                    select 1 from information_schema.table_constraints
                    where table_schema = current_schema() and table_name = ?
                      and constraint_name = ? and constraint_type = 'FOREIGN KEY')
                """, Boolean.class, table, constraint));
    }

    private boolean indexExists(String table, String index) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists (
                    select 1 from pg_indexes
                    where schemaname = current_schema() and tablename = ? and indexname = ?)
                """, Boolean.class, table, index));
    }

    private String triggerDefinition(String trigger) {
        return jdbc.queryForObject("""
                select pg_get_triggerdef(oid) from pg_trigger
                where tgname = ? and not tgisinternal
                """, String.class, trigger);
    }
}
