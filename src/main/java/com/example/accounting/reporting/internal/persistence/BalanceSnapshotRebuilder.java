package com.example.accounting.reporting.internal.persistence;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Rebuilds rolling leaf and parent account snapshots from an affected period onward. */
@Component
public class BalanceSnapshotRebuilder {

    private static final String REBUILD_SQL = """
            with recursive input as (
                select cast(? as uuid) ledger_id, cast(? as uuid) source_period_id,
                    cast(? as uuid) through_period_id, cast(? as jsonb) scope
            ), scope_keys as materialized (
                select key.* from input i,
                    jsonb_to_recordset(i.scope) as key(account_id uuid, combination_id uuid, currency text)
            ), source_period as (
                select p.ledger_id, p.period_code source_period_code, through.period_code through_period_code
                from accounting_period p
                join input i on i.ledger_id = p.ledger_id and i.source_period_id = p.id
                join accounting_period through
                  on through.ledger_id = i.ledger_id and through.id = i.through_period_id
            ), periods as materialized (
                select p.ledger_id, p.id period_id, p.period_code, p.status,
                    row_number() over (order by p.period_code) period_no
                from accounting_period p
                join source_period source on source.ledger_id = p.ledger_id
                where p.period_code >= source.source_period_code
                  and p.period_code <= source.through_period_code
            ), previous_period as (
                select p.id period_id
                from accounting_period p
                join source_period source on source.ledger_id = p.ledger_id
                where p.period_code < source.source_period_code
                order by p.period_code desc limit 1
            ) %s, anchor as materialized (
                select b.account_id, b.closing_debit_base opening_debit,
                    b.closing_credit_base opening_credit
                from source_balances b
                join input i on i.ledger_id = b.ledger_id
                join previous_period previous on previous.period_id = b.period_id
                where i.scope is null or b.account_id in (select account_id from scope_keys)
            ), leaf_accounts as materialized (
                select a.ledger_id, a.id account_id
                from source_accounts a
                join input i on i.ledger_id = a.ledger_id
                where (i.scope is null or a.id in (select account_id from scope_keys))
                  and not exists (
                    select 1 from ledger_account child
                    where child.ledger_id = a.ledger_id and child.parent_id = a.id)
            ), opening_facts as materialized (
                select ob.account_id, sum(ob.debit_base) opening_debit,
                    sum(ob.credit_base) opening_credit
                from source_openings ob
                join input i on i.ledger_id = ob.ledger_id
                where ob.confirmed and (i.scope is null or ob.account_id in (select account_id from scope_keys))
                group by ob.account_id
            ), seed_openings as materialized (
                select account_id, opening_debit, opening_credit
                from anchor
                union all
                select account_id, opening_debit, opening_credit
                from opening_facts
                where not exists (select 1 from previous_period)
            ), raw_movements as materialized (
                select vl.ledger_id, vl.period_id, vl.period_no, vl.period_status status, vl.account_id,
                    sum(case when vl.side = 'DEBIT' then vl.base_amount else 0 end) period_debit,
                    sum(case when vl.side = 'CREDIT' then vl.base_amount else 0 end) period_credit,
                    sum(case when vl.accounting_role = 'OPERATING' and vl.side = 'DEBIT'
                             then vl.base_amount else 0 end) operating_debit,
                    sum(case when vl.accounting_role = 'OPERATING' and vl.side = 'CREDIT'
                             then vl.base_amount else 0 end) operating_credit
                from source_lines vl
                join input i on i.ledger_id = vl.ledger_id
                where i.scope is null or vl.account_id in (select account_id from scope_keys)
                group by vl.ledger_id, vl.period_id, vl.period_no, vl.period_status, vl.account_id
            ), movements as materialized (
                select m.*
                from raw_movements m
                where not exists (
                    select 1 from ledger_account child
                    where child.ledger_id = m.ledger_id and child.parent_id = m.account_id)
            ), active_leaves as materialized (
                select leaf.ledger_id, leaf.account_id, min(seen.first_period_no) first_period_no
                from leaf_accounts leaf
                join (
                    select account_id, 1::bigint first_period_no from seed_openings
                    union all
                    select account_id, min(period_no) first_period_no from movements group by account_id
                ) seen on seen.account_id = leaf.account_id
                group by leaf.ledger_id, leaf.account_id
            ), period_facts as (
                select ledger_id, period_id, period_no, status, account_id,
                    sum(seed_debit) seed_debit,
                    sum(seed_credit) seed_credit,
                    sum(period_debit) period_debit,
                    sum(period_credit) period_credit,
                    sum(operating_debit) operating_debit,
                    sum(operating_credit) operating_credit
                from (
                    select p.ledger_id, p.period_id, p.period_no, p.status, leaf.account_id,
                        0::numeric seed_debit, 0::numeric seed_credit,
                        0::numeric period_debit, 0::numeric period_credit,
                        0::numeric operating_debit, 0::numeric operating_credit
                    from periods p
                    join active_leaves leaf
                      on leaf.ledger_id = p.ledger_id and p.period_no >= leaf.first_period_no
                    union all
                    select p.ledger_id, p.period_id, p.period_no, p.status, s.account_id,
                        s.opening_debit, s.opening_credit,
                        0::numeric, 0::numeric, 0::numeric, 0::numeric
                    from periods p
                    join seed_openings s on p.period_no = 1
                    join leaf_accounts leaf on leaf.account_id = s.account_id
                    union all
                    select m.ledger_id, m.period_id, m.period_no, m.status, m.account_id,
                        0::numeric, 0::numeric,
                        m.period_debit, m.period_credit, m.operating_debit, m.operating_credit
                    from movements m
                ) combined
                group by ledger_id, period_id, period_no, status, account_id
            ), leaf_rollup as (
                select ledger_id, period_id, period_no, status, account_id,
                    sum(seed_debit + period_debit) over w - period_debit opening_debit,
                    sum(seed_credit + period_credit) over w - period_credit opening_credit,
                    period_debit,
                    period_credit,
                    operating_debit,
                    operating_credit,
                    sum(seed_debit + period_debit) over w closing_debit,
                    sum(seed_credit + period_credit) over w closing_credit
                from period_facts
                window w as (
                    partition by account_id
                    order by period_no
                    rows between unbounded preceding and current row
                )
            ), non_zero_leaves as (
                select *
                from leaf_rollup
                where opening_debit <> 0
                   or opening_credit <> 0
                   or period_debit <> 0
                   or period_credit <> 0
                   or operating_debit <> 0
                   or operating_credit <> 0
                   or closing_debit <> 0
                   or closing_credit <> 0
            ), account_path as (
                select a.ledger_id, a.id source_id, a.id account_id, a.parent_id
                from source_accounts a
                join input i on i.ledger_id = a.ledger_id
                where i.scope is null or a.id in (select account_id from scope_keys)

                union all

                select path.ledger_id, path.source_id, parent.id, parent.parent_id
                from account_path path
                join ledger_account parent
                  on parent.ledger_id = path.ledger_id and parent.id = path.parent_id
                where (select scope from input) is null
            ), snapshots as (
                select leaf.ledger_id, leaf.period_id, leaf.status, path.account_id,
                    sum(leaf.opening_debit) opening_debit,
                    sum(leaf.opening_credit) opening_credit,
                    sum(leaf.period_debit) period_debit,
                    sum(leaf.period_credit) period_credit,
                    sum(leaf.operating_debit) operating_debit,
                    sum(leaf.operating_credit) operating_credit,
                    sum(leaf.closing_debit) closing_debit,
                    sum(leaf.closing_credit) closing_credit
                from non_zero_leaves leaf
                join account_path path
                  on path.ledger_id = leaf.ledger_id and path.source_id = leaf.account_id
                group by leaf.ledger_id, leaf.period_id, leaf.status, path.account_id
            )
            insert into account_period_balance (
                ledger_id, period_id, account_id,
                opening_debit_base, opening_credit_base,
                period_debit_base, period_credit_base,
                operating_debit_base, operating_credit_base,
                closing_debit_base, closing_credit_base,
                finalized_at, version, updated_at)
            select ledger_id, period_id, account_id,
                opening_debit, opening_credit,
                period_debit, period_credit,
                operating_debit, operating_credit,
                closing_debit, closing_credit,
                case when status = 'CLOSED' then now() else null end,
                1, now()
            from snapshots
            where opening_debit <> 0
               or opening_credit <> 0
               or period_debit <> 0
               or period_credit <> 0
               or operating_debit <> 0
               or operating_credit <> 0
               or closing_debit <> 0
               or closing_credit <> 0
            """.formatted(ProjectionScopeSql.sources(false));

    private final JdbcTemplate jdbc;
    private final DimensionBalanceSnapshotRebuilder dimensionSnapshots;

    public BalanceSnapshotRebuilder(JdbcTemplate jdbc, DimensionBalanceSnapshotRebuilder dimensionSnapshots) {
        this.jdbc = jdbc;
        this.dimensionSnapshots = dimensionSnapshots;
    }

    public int rebuildAll(UUID ledgerId) {
        UUID firstPeriodId = jdbc.query("""
                select id from accounting_period where ledger_id = ? order by period_code limit 1
                """, rs -> rs.next() ? rs.getObject(1, UUID.class) : null, ledgerId);
        UUID lastPeriodId = jdbc.query("""
                select id from accounting_period where ledger_id = ? order by period_code desc limit 1
                """, rs -> rs.next() ? rs.getObject(1, UUID.class) : null, ledgerId);
        return firstPeriodId == null ? 0 : rebuildFrom(ledgerId, firstPeriodId, lastPeriodId);
    }

    public int rebuildFrom(UUID ledgerId, UUID sourcePeriodId) {
        UUID lastPeriodId = jdbc.query("""
                select id from accounting_period where ledger_id = ? order by period_code desc limit 1
                """, rs -> rs.next() ? rs.getObject(1, UUID.class) : null, ledgerId);
        return rebuildFrom(ledgerId, sourcePeriodId, lastPeriodId);
    }

    public int rebuildFrom(UUID ledgerId, UUID sourcePeriodId, UUID throughPeriodId) {
        return rebuildFromWithStats(ledgerId, sourcePeriodId, throughPeriodId).accountRows();
    }

    public RebuildResult rebuildFromWithStats(UUID ledgerId, UUID sourcePeriodId, UUID throughPeriodId) {
        // Equal (including empty) projections are not proof that preceding periods
        // were initialized. Require a ready chain before using the rolling anchor.
        sourcePeriodId = consistentSourcePeriod(ledgerId, sourcePeriodId);
        jdbc.update("""
                delete from account_period_balance b
                using accounting_period target, accounting_period source
                where b.ledger_id = ? and target.ledger_id = b.ledger_id and target.id = b.period_id
                  and source.ledger_id = b.ledger_id and source.id = ?
                  and target.period_code >= source.period_code
                  and target.period_code <= (select period_code from accounting_period
                                               where ledger_id = ? and id = ?)
                """, ledgerId, sourcePeriodId, ledgerId, throughPeriodId);
        int rebuilt = jdbc.update(REBUILD_SQL, ledgerId, sourcePeriodId, throughPeriodId, null);
        int dimensionRows = dimensionSnapshots.rebuildFrom(ledgerId, sourcePeriodId, throughPeriodId);
        return new RebuildResult(sourcePeriodId, rebuilt, dimensionRows);
    }

    /** Called only after the local coordinator has checked the preceding readiness chain. */
    int rebuildLocalLeaves(UUID ledgerId, UUID periodId, String scopeJson) {
        jdbc.update("""
                with input as (select cast(? as uuid) ledger_id, cast(? as uuid) period_id),
                keys as (select distinct account_id from jsonb_to_recordset(cast(? as jsonb)) as key(account_id uuid)),
                targets as materialized (
                    select target.row_id from input i cross join keys k
                    join lateral (select b.ctid row_id from account_period_balance b
                        where b.ledger_id = i.ledger_id and b.period_id = i.period_id
                          and b.account_id = k.account_id offset 0) target on true)
                delete from account_period_balance b using targets where b.ctid = targets.row_id
                """, ledgerId, periodId, scopeJson);
        return jdbc.update(REBUILD_SQL, ledgerId, periodId, periodId, scopeJson);
    }

    private UUID consistentSourcePeriod(UUID ledgerId, UUID sourcePeriodId) {
        return jdbc.queryForObject("""
                with input as (
                    select cast(? as uuid) ledger_id, cast(? as uuid) source_period_id
                ), previous_period as (
                    select p.id from accounting_period p join input i on i.ledger_id = p.ledger_id
                    where p.period_code < (select period_code from accounting_period where id = i.source_period_id
                                           and ledger_id = i.ledger_id)
                    order by p.period_code desc limit 1
                ), leaves as (
                    select a.id from ledger_account a join input i on i.ledger_id = a.ledger_id
                    where not exists (select 1 from ledger_account child
                                      where child.ledger_id = a.ledger_id and child.parent_id = a.id)
                ), accounts as (
                    select b.account_id, b.closing_debit_base debit, b.closing_credit_base credit
                    from account_period_balance b join input i on i.ledger_id = b.ledger_id
                    where b.period_id = (select id from previous_period) and b.account_id in (select id from leaves)
                ), details as (
                    select b.account_id, sum(b.closing_debit_base) debit, sum(b.closing_credit_base) credit
                    from dimension_period_balance b join input i on i.ledger_id = b.ledger_id
                    where b.period_id = (select id from previous_period) and b.account_id in (select id from leaves)
                    group by b.account_id
                )
                select case when exists (
                    select 1 from accounting_period p join input i on i.ledger_id = p.ledger_id
                    left join balance_projection_state s on s.ledger_id = p.ledger_id and s.period_id = p.id
                    where p.period_code < (select period_code from accounting_period
                                          where ledger_id = i.ledger_id and id = i.source_period_id)
                      and (s.period_id is null or s.status <> 'READY'
                           or coalesce(s.last_enqueued_event_id, 0) <> coalesce(s.last_applied_event_id, 0))
                ) or exists (
                    select 1 from accounts a full join details d on d.account_id = a.account_id
                    where coalesce(a.debit, 0) <> coalesce(d.debit, 0)
                       or coalesce(a.credit, 0) <> coalesce(d.credit, 0)
                ) then (select p.id from accounting_period p join input i on i.ledger_id = p.ledger_id
                        order by p.period_code limit 1)
                  else (select source_period_id from input) end
                """, UUID.class, ledgerId, sourcePeriodId);
    }

    public record RebuildResult(UUID sourcePeriodId, int accountRows, int dimensionRows) {
        public int totalRows() {
            return accountRows + dimensionRows;
        }
    }
}
