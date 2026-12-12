package com.example.accounting.reporting.internal.persistence;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Rebuilds leaf-account rolling balances for every immutable dimension combination. */
@Component
public class DimensionBalanceSnapshotRebuilder {

    private static final String REBUILD_SQL = """
            with input as (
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
            ) %s, leaf_accounts as materialized (
                select a.id account_id
                from source_accounts a
                join input i on i.ledger_id = a.ledger_id
                where (i.scope is null or a.id in (select account_id from scope_keys))
                  and not exists (
                    select 1 from ledger_account child
                    where child.ledger_id = a.ledger_id and child.parent_id = a.id)
            ), anchor as materialized (
                select b.account_id, b.dimension_combination_id, b.currency,
                    b.closing_debit_original opening_debit_original,
                    b.closing_credit_original opening_credit_original,
                    b.closing_debit_base opening_debit_base,
                    b.closing_credit_base opening_credit_base
                from source_balances b
                join input i on i.ledger_id = b.ledger_id
                join previous_period previous on previous.period_id = b.period_id
                where i.scope is null or exists (select 1 from scope_keys key
                    where key.account_id = b.account_id and key.combination_id = b.dimension_combination_id
                      and key.currency = b.currency)
            ), opening_lines as materialized (
                select ob.account_id, ob.currency,
                    coalesce(ob.dimension_combination_id, fallback.id) dimension_combination_id,
                    ob.debit_original, ob.credit_original, ob.debit_base, ob.credit_base
                from source_openings ob
                join input i on i.ledger_id = ob.ledger_id
                left join lateral (
                    select combination.id
                    from dimension_combination combination
                    where ob.dimension_combination_id is null and combination.ledger_id = ob.ledger_id
                      and combination.canonical_key = case when ob.dimension_key = '' then 'v1;'
                          else 'legacy-v1;' || ob.dimension_key end
                    offset 0
                ) fallback on ob.dimension_combination_id is null
                where (i.scope is null or exists (select 1 from scope_keys key
                    where key.account_id = ob.account_id
                      and key.combination_id = coalesce(ob.dimension_combination_id, fallback.id)
                      and key.currency = ob.currency)) and ob.confirmed and coalesce(ob.dimension_combination_id, fallback.id) is not null
            ), opening_facts as materialized (
                select account_id, dimension_combination_id, currency,
                    sum(debit_original) opening_debit_original,
                    sum(credit_original) opening_credit_original,
                    sum(debit_base) opening_debit_base,
                    sum(credit_base) opening_credit_base
                from opening_lines
                group by account_id, dimension_combination_id, currency
            ), seed_openings as materialized (
                select account_id, dimension_combination_id, currency,
                    opening_debit_original, opening_credit_original,
                    opening_debit_base, opening_credit_base
                from anchor
                union all
                select account_id, dimension_combination_id, currency,
                    opening_debit_original, opening_credit_original,
                    opening_debit_base, opening_credit_base
                from opening_facts
                where not exists (select 1 from previous_period)
            ), voucher_lines as materialized (
                select vl.ledger_id, vl.period_id, vl.period_no, vl.period_status status, vl.accounting_role,
                    vl.account_id, vl.currency, vl.side, vl.original_amount, vl.base_amount,
                    coalesce(vl.dimension_combination_id, fallback.id) dimension_combination_id
                from source_lines vl
                join input i on i.ledger_id = vl.ledger_id
                left join lateral (
                    select combination.id
                    from dimension_combination combination
                    where vl.dimension_combination_id is null and combination.ledger_id = vl.ledger_id
                      and combination.canonical_key = 'v1;' || coalesce((
                          select string_agg(
                              member.dimension_type_id::text || '=' || member.dimension_value_id::text,
                              ';' order by member.dimension_type_id::text) || ';'
                          from voucher_line_dimension member
                          where member.ledger_id = vl.ledger_id and member.voucher_line_id = vl.id
                      ), '')
                    offset 0
                ) fallback on vl.dimension_combination_id is null
                where (i.scope is null or exists (select 1 from scope_keys key
                    where key.account_id = vl.account_id
                      and key.combination_id = coalesce(vl.dimension_combination_id, fallback.id)
                      and key.currency = vl.currency))
                  and coalesce(vl.dimension_combination_id, fallback.id) is not null
            ), raw_movements as materialized (
                select ledger_id, period_id, period_no, status, account_id, dimension_combination_id, currency,
                    sum(case when side = 'DEBIT' then original_amount else 0 end) period_debit_original,
                    sum(case when side = 'CREDIT' then original_amount else 0 end) period_credit_original,
                    sum(case when side = 'DEBIT' then base_amount else 0 end) period_debit_base,
                    sum(case when side = 'CREDIT' then base_amount else 0 end) period_credit_base,
                    sum(case when accounting_role = 'OPERATING' and side = 'DEBIT'
                             then base_amount else 0 end) operating_debit_base,
                    sum(case when accounting_role = 'OPERATING' and side = 'CREDIT'
                             then base_amount else 0 end) operating_credit_base
                from voucher_lines
                group by ledger_id, period_id, period_no, status, account_id, dimension_combination_id, currency
            ), movements as materialized (
                select m.*
                from raw_movements m
                where not exists (
                    select 1 from ledger_account child
                    where child.ledger_id = m.ledger_id and child.parent_id = m.account_id)
            ), keys as materialized (
                select account_id, dimension_combination_id, currency, min(first_period_no) first_period_no
                from (
                    select account_id, dimension_combination_id, currency, 1::bigint first_period_no
                    from seed_openings
                    union all
                    select account_id, dimension_combination_id, currency, min(period_no) first_period_no
                    from movements
                    group by account_id, dimension_combination_id, currency
                ) seen
                group by account_id, dimension_combination_id, currency
            ), leaf_keys as materialized (
                select keys.* from keys where keys.account_id in (select account_id from leaf_accounts)
            ), period_facts as (
                select ledger_id, period_id, period_no, status, account_id, dimension_combination_id, currency,
                    sum(seed_debit_original) seed_debit_original,
                    sum(seed_credit_original) seed_credit_original,
                    sum(period_debit_original) period_debit_original,
                    sum(period_credit_original) period_credit_original,
                    sum(seed_debit_base) seed_debit_base,
                    sum(seed_credit_base) seed_credit_base,
                    sum(period_debit_base) period_debit_base,
                    sum(period_credit_base) period_credit_base,
                    sum(operating_debit_base) operating_debit_base,
                    sum(operating_credit_base) operating_credit_base
                from (
                    select p.ledger_id, p.period_id, p.period_no, p.status,
                        key.account_id, key.dimension_combination_id, key.currency,
                        0::numeric seed_debit_original, 0::numeric seed_credit_original,
                        0::numeric period_debit_original, 0::numeric period_credit_original,
                        0::numeric seed_debit_base, 0::numeric seed_credit_base,
                        0::numeric period_debit_base, 0::numeric period_credit_base,
                        0::numeric operating_debit_base, 0::numeric operating_credit_base
                    from periods p
                    join leaf_keys key on p.period_no >= key.first_period_no
                    union all
                    select p.ledger_id, p.period_id, p.period_no, p.status,
                        s.account_id, s.dimension_combination_id, s.currency,
                        s.opening_debit_original, s.opening_credit_original,
                        0::numeric, 0::numeric,
                        s.opening_debit_base, s.opening_credit_base,
                        0::numeric, 0::numeric, 0::numeric, 0::numeric
                    from periods p
                    join seed_openings s on p.period_no = 1
                    join leaf_accounts leaf on leaf.account_id = s.account_id
                    union all
                    select m.ledger_id, m.period_id, m.period_no, m.status,
                        m.account_id, m.dimension_combination_id, m.currency,
                        0::numeric, 0::numeric,
                        m.period_debit_original, m.period_credit_original,
                        0::numeric, 0::numeric,
                        m.period_debit_base, m.period_credit_base,
                        m.operating_debit_base, m.operating_credit_base
                    from movements m
                ) combined
                group by ledger_id, period_id, period_no, status, account_id, dimension_combination_id, currency
            ), leaf_rollup as (
                select ledger_id, period_id, period_no, status, account_id, dimension_combination_id, currency,
                    sum(seed_debit_original + period_debit_original) over w - period_debit_original
                        opening_debit_original,
                    sum(seed_credit_original + period_credit_original) over w - period_credit_original
                        opening_credit_original,
                    period_debit_original,
                    period_credit_original,
                    sum(seed_debit_base + period_debit_base) over w - period_debit_base opening_debit_base,
                    sum(seed_credit_base + period_credit_base) over w - period_credit_base opening_credit_base,
                    period_debit_base,
                    period_credit_base,
                    operating_debit_base,
                    operating_credit_base
                from period_facts
                window w as (
                    partition by account_id, dimension_combination_id, currency
                    order by period_no
                    rows between unbounded preceding and current row
                )
            )
            insert into dimension_period_balance (
                ledger_id, period_id, account_id, dimension_combination_id, currency,
                opening_debit_original, opening_credit_original,
                period_debit_original, period_credit_original,
                closing_debit_original, closing_credit_original,
                opening_debit_base, opening_credit_base,
                period_debit_base, period_credit_base,
                operating_debit_base, operating_credit_base,
                closing_debit_base, closing_credit_base,
                finalized_at, version, updated_at)
            select ledger_id, period_id, account_id, dimension_combination_id, currency,
                opening_debit_original, opening_credit_original,
                period_debit_original, period_credit_original,
                opening_debit_original + period_debit_original,
                opening_credit_original + period_credit_original,
                opening_debit_base, opening_credit_base,
                period_debit_base, period_credit_base,
                operating_debit_base, operating_credit_base,
                opening_debit_base + period_debit_base,
                opening_credit_base + period_credit_base,
                case when status = 'CLOSED' then now() else null end,
                1, now()
            from leaf_rollup
            where opening_debit_original <> 0 or opening_credit_original <> 0
               or period_debit_original <> 0 or period_credit_original <> 0
               or opening_debit_base <> 0 or opening_credit_base <> 0
               or period_debit_base <> 0 or period_credit_base <> 0
               or operating_debit_base <> 0 or operating_credit_base <> 0
            """.formatted(ProjectionScopeSql.sources(true));

    private final JdbcTemplate jdbc;

    public DimensionBalanceSnapshotRebuilder(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public int rebuildFrom(UUID ledgerId, UUID sourcePeriodId) {
        UUID throughPeriodId = jdbc.query("""
                select id from accounting_period where ledger_id = ? order by period_code desc limit 1
                """, rs -> rs.next() ? rs.getObject(1, UUID.class) : null, ledgerId);
        return rebuildFrom(ledgerId, sourcePeriodId, throughPeriodId);
    }

    public int rebuildFrom(UUID ledgerId, UUID sourcePeriodId, UUID throughPeriodId) {
        jdbc.update("""
                delete from dimension_period_balance b
                using accounting_period target, accounting_period source
                where b.ledger_id = ? and target.ledger_id = b.ledger_id and target.id = b.period_id
                  and source.ledger_id = b.ledger_id and source.id = ?
                  and target.period_code >= source.period_code
                  and target.period_code <= (select period_code from accounting_period
                                               where ledger_id = ? and id = ?)
                """, ledgerId, sourcePeriodId, ledgerId, throughPeriodId);
        return jdbc.update(REBUILD_SQL, ledgerId, sourcePeriodId, throughPeriodId, null);
    }

    int rebuildLocalKeys(UUID ledgerId, UUID periodId, String scopeJson) {
        jdbc.update("""
                with input as (select cast(? as uuid) ledger_id, cast(? as uuid) period_id),
                keys as (select * from jsonb_to_recordset(cast(? as jsonb))
                    as key(account_id uuid, combination_id uuid, currency text)),
                targets as materialized (
                    select target.row_id from input i cross join keys k
                    join lateral (select b.ctid row_id from dimension_period_balance b
                        where b.ledger_id = i.ledger_id and b.period_id = i.period_id
                          and b.account_id = k.account_id and b.dimension_combination_id = k.combination_id
                          and b.currency = k.currency offset 0) target on true)
                delete from dimension_period_balance b using targets where b.ctid = targets.row_id
                """, ledgerId, periodId, scopeJson);
        return jdbc.update(REBUILD_SQL, ledgerId, periodId, periodId, scopeJson);
    }
}
