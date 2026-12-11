package com.example.accounting.reporting.internal.persistence;

import com.example.accounting.shared.balance.BalanceProjectionService;
import com.example.accounting.shared.json.ApplicationJsonConfiguration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Recomputes scoped leaves/keys, then applies their signed contribution changes to ancestors. */
@Component
public class LocalBalanceSnapshotRebuilder {
    private static final List<String> AMOUNTS = List.of("opening_debit_base", "opening_credit_base",
            "period_debit_base", "period_credit_base", "operating_debit_base", "operating_credit_base",
            "closing_debit_base", "closing_credit_base");
    private final JdbcTemplate jdbc;
    private final BalanceSnapshotRebuilder accounts;
    private final DimensionBalanceSnapshotRebuilder dimensions;
    private final ObjectMapper mapper;

    @Autowired
    public LocalBalanceSnapshotRebuilder(JdbcTemplate jdbc, BalanceSnapshotRebuilder accounts,
                                        DimensionBalanceSnapshotRebuilder dimensions,
            @Qualifier(ApplicationJsonConfiguration.MAPPER_BEAN) ObjectMapper applicationJson) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.dimensions = dimensions;
        this.mapper = applicationJson;
    }

    public LocalBalanceSnapshotRebuilder(JdbcTemplate jdbc, BalanceSnapshotRebuilder accounts,
                                        DimensionBalanceSnapshotRebuilder dimensions) {
        this(jdbc, accounts, dimensions, ApplicationJsonConfiguration.newMapper());
    }

    public int rebuild(UUID ledgerId, UUID periodId, long applied, long enqueued) {
        assertPrecedingChainReady(ledgerId, periodId);
        List<Map<String, Object>> keys = jdbc.query("""
                select distinct k.account_id, k.dimension_combination_id, k.currency
                from balance_projection_event e
                join accounting_period source on source.ledger_id = e.ledger_id and source.id = e.period_id
                join balance_projection_event_scope k on k.event_id = e.id
                where e.ledger_id = ? and e.id > ? and e.id <= ? and source.period_code <= (
                    select period_code from accounting_period where ledger_id = ? and id = ?)
                """, (rs, row) -> Map.<String, Object>of("account_id", rs.getString(1),
                "combination_id", rs.getString(2), "currency", rs.getString(3)),
                ledgerId, applied, enqueued, ledgerId, periodId);
        if (keys.isEmpty()) {
            throw recoveryRequired("Pending event scope is missing");
        }
        return rebuildSerializedScope(ledgerId, periodId, keys);
    }

    public int rebuildWithScope(UUID ledgerId, UUID periodId, List<BalanceProjectionService.ScopeKey> scopeKeys) {
        assertPrecedingChainReady(ledgerId, periodId);
        List<Map<String, Object>> keys = scopeKeys.stream().distinct()
                .map(key -> Map.<String, Object>of(
                        "account_id", key.accountId().toString(),
                        "combination_id", key.combinationId().toString(),
                        "currency", key.currency()))
                .toList();
        if (keys.isEmpty()) {
            return 0;
        }
        return rebuildSerializedScope(ledgerId, periodId, keys);
    }

    private void assertPrecedingChainReady(UUID ledgerId, UUID periodId) {
        boolean chainReady = Boolean.TRUE.equals(jdbc.queryForObject("""
                select not exists (
                    select 1 from accounting_period p left join balance_projection_state s
                      on s.ledger_id = p.ledger_id and s.period_id = p.id
                    where p.ledger_id = ? and p.period_code < (
                        select period_code from accounting_period where ledger_id = ? and id = ?)
                      and (s.period_id is null or s.status <> 'READY'
                           or coalesce(s.last_enqueued_event_id,0) <> coalesce(s.last_applied_event_id,0)))
                """, Boolean.class, ledgerId, ledgerId, periodId));
        if (!chainReady) {
            throw recoveryRequired("Preceding projection chain is not ready");
        }
    }

    private int rebuildSerializedScope(UUID ledgerId, UUID periodId, List<Map<String, Object>> keys) {
        String scope;
        try {
            scope = mapper.writeValueAsString(keys);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Cannot serialize projection scope", exception);
        }
        jdbc.execute("create temporary table if not exists local_projection_before "
                + "(like account_period_balance including defaults) on commit drop");
        jdbc.execute("truncate local_projection_before");
        jdbc.update("""
                insert into local_projection_before
                select target.* from (select cast(? as uuid) ledger_id, cast(? as uuid) period_id) i
                cross join (select distinct account_id from jsonb_to_recordset(cast(? as jsonb)) as key(account_id uuid)) k
                join lateral (select b.* from account_period_balance b
                    where b.ledger_id = i.ledger_id and b.period_id = i.period_id
                      and b.account_id = k.account_id offset 0) target on true
                """, ledgerId, periodId, scope);
        int rows = accounts.rebuildLocalLeaves(ledgerId, periodId, scope);
        rows += dimensions.rebuildLocalKeys(ledgerId, periodId, scope);
        rows += updateAncestors(ledgerId, periodId, scope);
        return rows;
    }

    private int updateAncestors(UUID ledgerId, UUID periodId, String scope) {
        String columns = String.join(", ", AMOUNTS);
        String negative = AMOUNTS.stream().map(c -> "-b." + c + " " + c).collect(Collectors.joining(", "));
        String positive = AMOUNTS.stream().map(c -> "b." + c).collect(Collectors.joining(", "));
        String sums = AMOUNTS.stream().map(c -> "sum(d." + c + ") " + c).collect(Collectors.joining(", "));
        String updates = AMOUNTS.stream().map(c -> c + " = excluded." + c)
                .collect(Collectors.joining(", "));
        String totals = AMOUNTS.stream().map(c -> "coalesce(current." + c + ",0) + changes." + c)
                .collect(Collectors.joining(", "));
        String nonzero = AMOUNTS.stream().map(c -> "sum(d." + c + ") <> 0").collect(Collectors.joining(" or "));
        int rows = jdbc.update("""
                with recursive input as (select cast(? as uuid) ledger_id, cast(? as uuid) period_id),
                keys as (select distinct account_id from jsonb_to_recordset(cast(? as jsonb))
                    as key(account_id uuid)),
                path as (
                    select a.id source_id, a.parent_id account_id from input i cross join keys k
                    join lateral (select a.id,a.parent_id from ledger_account a
                        where a.ledger_id = i.ledger_id and a.id = k.account_id offset 0) a on true
                    where a.parent_id is not null
                    union all
                    select p.source_id, a.parent_id from path p cross join input i
                    join lateral (select a.parent_id from ledger_account a
                        where a.ledger_id = i.ledger_id and a.id = p.account_id offset 0) a on true
                    where a.parent_id is not null
                ), delta as (
                    select b.account_id, %s from local_projection_before b
                    union all
                    select b.account_id, %s from input i cross join keys k
                    join lateral (select b.* from account_period_balance b
                        where b.ledger_id = i.ledger_id and b.period_id = i.period_id
                          and b.account_id = k.account_id offset 0) b on true
                ), changes as (
                select i.ledger_id, i.period_id, path.account_id, %s
                from delta d join path on path.source_id = d.account_id cross join input i
                group by i.ledger_id, i.period_id, path.account_id
                having %s
                )
                insert into account_period_balance (ledger_id, period_id, account_id, %s, finalized_at, version, updated_at)
                select changes.ledger_id, changes.period_id, changes.account_id, %s,
                    case when p.status = 'CLOSED' then now() else null end, 1, now()
                from changes
                join accounting_period p on p.ledger_id = changes.ledger_id and p.id = changes.period_id
                left join lateral (select current.* from account_period_balance current
                    where current.ledger_id = changes.ledger_id and current.period_id = changes.period_id
                      and current.account_id = changes.account_id offset 0) current on true
                on conflict (ledger_id, period_id, account_id) do update set %s,
                    version = account_period_balance.version + 1, updated_at = now(), finalized_at = excluded.finalized_at
                """.formatted(negative, positive, sums, nonzero, columns, totals, updates), ledgerId, periodId, scope);
        // Full rebuild uses sparse rows. Remove only zero ancestors on the affected paths.
        String zero = AMOUNTS.stream().map(c -> "b." + c + " = 0").collect(Collectors.joining(" and "));
        jdbc.update("""
                with recursive input as (select cast(? as uuid) ledger_id, cast(? as uuid) period_id),
                keys as (select distinct account_id from jsonb_to_recordset(cast(? as jsonb)) as key(account_id uuid)),
                path as (
                    select a.parent_id id from input i cross join keys k
                    join lateral (select a.parent_id from ledger_account a
                        where a.ledger_id = i.ledger_id and a.id = k.account_id offset 0) a on true
                    where a.parent_id is not null
                    union
                    select a.parent_id from path cross join input i
                    join lateral (select a.parent_id from ledger_account a
                        where a.ledger_id = i.ledger_id and a.id = path.id offset 0) a on true
                    where a.parent_id is not null),
                targets as materialized (
                    select target.row_id from input i cross join path
                    join lateral (select b.ctid row_id from account_period_balance b
                        where b.ledger_id = i.ledger_id and b.period_id = i.period_id
                          and b.account_id = path.id and %s offset 0) target on true)
                delete from account_period_balance b using targets where b.ctid = targets.row_id
                """.formatted(zero), ledgerId, periodId, scope);
        return rows;
    }

    private BalanceProjectionException recoveryRequired(String message) {
        return new BalanceProjectionException("BALANCE_PROJECTION_RECOVERY_REQUIRED", message
                + "; request an explicit balance rebuild");
    }
}
