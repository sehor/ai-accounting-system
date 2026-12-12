package com.example.accounting.reporting.internal.persistence;

/** Indexable scope sources shared by full and local rolling calculations.
 * LATERAL/OFFSET 0 keeps scoped index probes ahead of fact joins: otherwise the planner
 * may scan all period vouchers before applying JSON scope filters (see R09 plan evidence).
 */
final class ProjectionScopeSql {
    private ProjectionScopeSql() {
    }

    static String sources(boolean dimensions) {
        String keys = dimensions ? "scope_keys" : "scope_accounts";
        String balance = dimensions ? "dimension_period_balance" : "account_period_balance";
        String balanceKey = dimensions
                ? " and b.dimension_combination_id = k.combination_id and b.currency = k.currency" : "";
        String openingKey = dimensions
                ? """
                   and ob.dimension_combination_id = k.combination_id and ob.currency = k.currency and ob.confirmed
                   union all
                   select ob.* from opening_balance ob where ob.ledger_id = i.ledger_id
                     and ob.account_id = k.account_id and ob.dimension_combination_id is null and ob.currency = k.currency
                  """ : "";
        String voucherKey = dimensions
                ? """
                   and vl.dimension_combination_id = k.combination_id and vl.currency = k.currency
                   union all
                   select vl.* from voucher_line vl where vl.ledger_id = i.ledger_id
                     and vl.account_id = k.account_id and vl.dimension_combination_id is null and vl.currency = k.currency
                  """ : "";
        return """
                , scope_accounts as materialized (select distinct account_id from scope_keys),
                source_accounts as materialized (
                    select a.* from input i cross join scope_accounts k
                    join lateral (select a.* from ledger_account a
                        where a.ledger_id = i.ledger_id and a.id = k.account_id offset 0) a on true
                    union all
                    select a.* from input i join ledger_account a on a.ledger_id = i.ledger_id where i.scope is null
                ), source_balances as materialized (
                    select b.* from input i cross join %s k cross join previous_period previous
                    join lateral (select b.* from %s b
                        where b.ledger_id = i.ledger_id and b.period_id = previous.period_id
                          and b.account_id = k.account_id %s offset 0) b on true
                    union all
                    select b.* from input i cross join previous_period previous
                    join %s b on b.ledger_id = i.ledger_id and b.period_id = previous.period_id where i.scope is null
                ), source_openings as materialized (
                    select distinct ob.* from input i cross join %s k
                    join lateral (select ob.* from opening_balance ob
                        where ob.ledger_id = i.ledger_id and ob.account_id = k.account_id %s
                          and ob.confirmed offset 0) ob on true
                    union all
                    select ob.* from input i join opening_balance ob on ob.ledger_id = i.ledger_id
                    where i.scope is null and ob.confirmed
                ), source_lines as materialized (
                    select distinct vl.*, p.period_id, p.period_no, p.status period_status, v.accounting_role
                    from input i cross join %s k
                    join lateral (select vl.* from voucher_line vl
                        where vl.ledger_id = i.ledger_id and vl.account_id = k.account_id %s offset 0) vl on true
                    join voucher v on v.ledger_id = vl.ledger_id and v.id = vl.voucher_id
                    join periods p on p.period_id = v.period_id
                    where v.status = 'POSTED' and v.deleted_at is null
                    union all
                    select vl.*, p.period_id, p.period_no, p.status period_status, v.accounting_role
                    from input i join voucher v on v.ledger_id = i.ledger_id
                    join periods p on p.period_id = v.period_id
                    join voucher_line vl on vl.ledger_id = v.ledger_id and vl.voucher_id = v.id
                    where i.scope is null and v.status = 'POSTED' and v.deleted_at is null
                )
                """.formatted(keys, balance, balanceKey, balance, keys, openingKey, keys, voucherKey);
    }
}
