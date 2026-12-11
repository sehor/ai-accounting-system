package com.example.accounting.ledger.internal.persistence;

import com.example.accounting.ledger.LedgerResponses;
import com.example.accounting.ledger.LedgerRole;
import com.example.accounting.ledger.MembershipStatus;
import com.example.accounting.ledger.internal.port.LedgerRepository;
import com.example.accounting.shared.web.ApiProblemException;
import org.postgresql.util.PSQLException;
import org.springframework.dao.DataAccessException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcLedgerRepository implements LedgerRepository {

    private final JdbcTemplate jdbc;

    public JdbcLedgerRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void createLedger(UUID ledgerId, String name, String description, String standardCode, String standardVersion,
                             String baseCurrency, LocalDate startDate, boolean approvalEnabled, UUID actorId) {
        jdbc.update("""
                insert into ledger (id, name, description, accounting_standard_code, accounting_standard_version,
                    base_currency, start_date, approval_enabled, created_by, updated_by)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, ledgerId, name, description, standardCode, standardVersion, baseCurrency, startDate,
                approvalEnabled, actorId, actorId);
    }

    @Override
    public void createOwner(UUID ledgerId, UUID actorId) {
        jdbc.update("""
                insert into ledger_membership (id, ledger_id, user_id, role, created_by, updated_by)
                values (?, ?, ?, 'OWNER', ?, ?)
                """, UUID.randomUUID(), ledgerId, actorId, actorId, actorId);
    }

    @Override
    public void createAccount(UUID ledgerId, String code, String name, String category, String normalBalance,
                              String standardAccountKey) {
        jdbc.update("""
                insert into ledger_account (id, ledger_id, code, name, category, normal_balance, standard_account_key)
                values (?, ?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID(), ledgerId, code, name, category, normalBalance, standardAccountKey);
    }

    @Override
    public boolean createAccountIfAbsent(
            UUID ledgerId, String code, String name, String category, String normalBalance,
            String standardAccountKey) {
        return jdbc.update("""
                insert into ledger_account (id, ledger_id, code, name, category, normal_balance, standard_account_key)
                values (?, ?, ?, ?, ?, ?, ?)
                on conflict (ledger_id, code) do nothing
                """, UUID.randomUUID(), ledgerId, code, name, category, normalBalance, standardAccountKey) == 1;
    }

    @Override
    public void createPeriod(UUID ledgerId, String periodCode, LocalDate startDate, LocalDate endDate) {
        UUID periodId = UUID.randomUUID();
        jdbc.update("""
                insert into accounting_period (id, ledger_id, period_code, start_date, end_date)
                values (?, ?, ?, ?, ?)
                """, periodId, ledgerId, periodCode, startDate, endDate);
        Long watermark = jdbc.queryForObject("""
                select greatest(
                    (select coalesce(max(id), 0) from balance_projection_event where ledger_id = ?),
                    (select coalesce(max(last_enqueued_event_id), 0) from balance_projection_state where ledger_id = ?))
                """, Long.class, ledgerId, ledgerId);
        jdbc.update("""
                insert into balance_projection_state (
                    ledger_id, period_id, last_enqueued_event_id, last_applied_event_id,
                    status, projected_at, updated_at)
                values (?, ?, ?, ?, 'READY', now(), now())
                on conflict (ledger_id, period_id) do nothing
                """, ledgerId, periodId, watermark, watermark);
        jdbc.update("""
                insert into account_period_balance (
                    ledger_id, period_id, account_id,
                    opening_debit_base, opening_credit_base,
                    period_debit_base, period_credit_base,
                    closing_debit_base, closing_credit_base, updated_at)
                select previous.ledger_id, ?, previous.account_id,
                    previous.closing_debit_base, previous.closing_credit_base,
                    0, 0, previous.closing_debit_base, previous.closing_credit_base, now()
                from account_period_balance previous
                join accounting_period prior
                  on prior.ledger_id = previous.ledger_id and prior.id = previous.period_id
                where previous.ledger_id = ? and prior.period_code = (
                    select max(period_code) from accounting_period
                    where ledger_id = ? and period_code < ?)
                  and (previous.closing_debit_base <> 0 or previous.closing_credit_base <> 0)
                on conflict (ledger_id, period_id, account_id) do nothing
                """, periodId, ledgerId, ledgerId, periodCode);
    }

    @Override
    public boolean periodChainReady(UUID ledgerId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                select not exists (
                    select 1 from accounting_period p left join balance_projection_state s
                    on s.ledger_id=p.ledger_id and s.period_id=p.id
                    where p.ledger_id=? and (s.period_id is null or s.status <> 'READY'
                    or coalesce(s.last_enqueued_event_id,0) <> coalesce(s.last_applied_event_id,0)))
                and not exists (select 1 from balance_rebuild_job where ledger_id=?
                    and status in ('QUEUED','RUNNING'))
                """, Boolean.class, ledgerId, ledgerId));
    }

    @Override
    public void carryForwardDimensions(UUID ledgerId, UUID previousPeriodId, UUID nextPeriodId) {
        jdbc.update("""
                insert into dimension_period_balance (ledger_id,period_id,account_id,dimension_combination_id,
                    currency,opening_debit_original,opening_credit_original,closing_debit_original,closing_credit_original,
                    opening_debit_base,opening_credit_base,closing_debit_base,closing_credit_base)
                select ledger_id,?,account_id,dimension_combination_id,currency,
                    closing_debit_original,closing_credit_original,closing_debit_original,closing_credit_original,
                    closing_debit_base,closing_credit_base,closing_debit_base,closing_credit_base
                from dimension_period_balance where ledger_id=? and period_id=?
                and (closing_debit_original<>0 or closing_credit_original<>0
                    or closing_debit_base<>0 or closing_credit_base<>0)
                """, nextPeriodId, ledgerId, previousPeriodId);
    }

    @Override
    public List<LedgerResponses.Ledger> list(UUID actorId) {
        return jdbc.query("""
                select l.id, l.name, l.description, l.accounting_standard_code, l.accounting_standard_version,
                    l.base_currency, l.start_date, l.approval_enabled, l.enable_cash_flow_check, l.status
                from ledger l
                join ledger_membership m on m.ledger_id = l.id
                join app_user u on u.id = m.user_id
                where m.user_id = ? and m.status = 'ACTIVE' and l.status = 'ACTIVE' and l.deleted_at is null
                    and u.status = 'ACTIVE' and u.deleted_at is null
                order by l.name, l.id
                """, (rs, rowNum) -> mapLedger(rs), actorId);
    }

    @Override
    public List<LedgerResponses.Ledger> listAllActive() {
        return jdbc.query("""
                select id, name, description, accounting_standard_code, accounting_standard_version,
                    base_currency, start_date, approval_enabled, enable_cash_flow_check, status
                from ledger
                where status = 'ACTIVE' and deleted_at is null
                order by name, id
                """, (rs, rowNum) -> mapLedger(rs));
    }

    @Override
    public List<UUID> listAllLedgerIds() {
        return jdbc.query("select id from ledger where deleted_at is null order by id",
                (rs, rowNum) -> rs.getObject("id", UUID.class));
    }

    @Override
    public Optional<LedgerResponses.Ledger> findLedger(UUID ledgerId) {
        return Optional.ofNullable(jdbc.query("""
                select id, name, description, accounting_standard_code, accounting_standard_version,
                    base_currency, start_date, approval_enabled, enable_cash_flow_check, status
                from ledger where id = ? and deleted_at is null
                """, rs -> rs.next() ? mapLedger(rs) : null, ledgerId));
    }

    @Override
    public void updateLedger(UUID ledgerId, String name, String description, Boolean cashFlowCheckEnabled, UUID actorId) {
        jdbc.update("update ledger set name = ?, description = coalesce(?, description), "
                        + "enable_cash_flow_check = coalesce(?, enable_cash_flow_check), updated_at = now(), "
                        + "updated_by = ?, version = version + 1 where id = ? and deleted_at is null",
                name, description, cashFlowCheckEnabled, actorId, ledgerId);
    }

    @Override
    public List<LedgerResponses.Member> listMembers(UUID ledgerId) {
        return jdbc.query("""
                select m.user_id, m.role, m.status, u.display_name, u.email
                from ledger_membership m join app_user u on u.id = m.user_id
                where m.ledger_id = ? and m.deleted_at is null order by m.user_id
                """, (rs, rowNum) -> mapMember(rs), ledgerId);
    }

    @Override
    public List<LedgerResponses.Account> listAccounts(UUID ledgerId) {
        return jdbc.query("""
                select id, ledger_id, code, name, standard_account_key, category, normal_balance, status, created_at
                from ledger_account where ledger_id = ? order by code
                """, (rs, rowNum) -> mapAccount(rs), ledgerId);
    }

    @Override
    public Optional<LedgerResponses.Account> findAccount(UUID ledgerId, String code) {
        return Optional.ofNullable(jdbc.query("""
                select id, ledger_id, code, name, standard_account_key, category, normal_balance, status, created_at
                from ledger_account where ledger_id = ? and code = ?
                """, rs -> rs.next() ? mapAccount(rs) : null, ledgerId, code));
    }

    @Override
    public List<LedgerResponses.Period> listPeriods(UUID ledgerId) {
        return jdbc.query("""
                select p.id, p.ledger_id, p.period_code, p.start_date, p.end_date, p.status,
                    exists (select 1 from voucher v where v.ledger_id = p.ledger_id
                        and v.period_id = p.id and v.deleted_at is null) has_vouchers
                from accounting_period p where p.ledger_id = ? order by p.period_code
                """, (rs, rowNum) -> mapPeriod(rs), ledgerId);
    }

    @Override
    public Optional<LedgerResponses.Period> findPeriod(UUID ledgerId, UUID periodId) {
        return Optional.ofNullable(jdbc.query("""
                select p.id, p.ledger_id, p.period_code, p.start_date, p.end_date, p.status,
                    exists (select 1 from voucher v where v.ledger_id = p.ledger_id
                        and v.period_id = p.id and v.deleted_at is null) has_vouchers
                from accounting_period p where p.ledger_id = ? and p.id = ?
                """, rs -> rs.next() ? mapPeriod(rs) : null, ledgerId, periodId));
    }

    @Override
    public void updatePeriodStatus(UUID ledgerId, UUID periodId, String status) {
        jdbc.update("update accounting_period set status = ? where ledger_id = ? and id = ?",
                status, ledgerId, periodId);
    }

    @Override
    public void recordPeriodAction(UUID ledgerId, UUID periodId, String action, String reason, UUID actorId) {
        jdbc.update("""
                insert into period_action_audit (id, ledger_id, period_id, action, reason, actor_id)
                values (?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID(), ledgerId, periodId, action, reason, actorId);
    }

    @Override
    public List<LedgerResponses.DimensionType> listDimensionTypes(UUID ledgerId) {
        return jdbc.query("""
                select id, ledger_id, code, name, required, status, version
                from dimension_type where ledger_id = ? order by code
                """, (rs, rowNum) -> mapDimensionType(rs), ledgerId);
    }

    @Override
    public void createDimensionType(UUID id, UUID ledgerId, String code, String name, boolean required) {
        try {
            jdbc.update("""
                    insert into dimension_type (id, ledger_id, code, name, required)
                    values (?, ?, ?, ?, ?)
                    """, id, ledgerId, code, name, required);
        } catch (DataAccessException exception) {
            throw dimensionCodeConflict(exception, "uk_dimension_type_ledger_code", "DIMENSION_TYPE_CODE_CONFLICT",
                    "Dimension type code conflict", "The dimension type code already exists in this ledger");
        }
    }

    @Override
    public boolean updateDimensionType(UUID ledgerId, UUID typeId, String name, String status,
                                       boolean required, long expectedVersion) {
        return jdbc.update("""
                update dimension_type set name = ?, status = ?, required = ?,
                    version = version + 1, updated_at = now()
                where ledger_id = ? and id = ? and version = ?
                """, name, status, required, ledgerId, typeId, expectedVersion) == 1;
    }

    @Override
    public Optional<LedgerResponses.DimensionType> findDimensionType(UUID ledgerId, UUID typeId) {
        return Optional.ofNullable(jdbc.query("""
                select id, ledger_id, code, name, required, status, version
                from dimension_type where ledger_id = ? and id = ?
                """, rs -> rs.next() ? mapDimensionType(rs) : null, ledgerId, typeId));
    }

    @Override
    public boolean activeDimensionTypeExists(UUID ledgerId, UUID typeId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists (
                    select 1 from dimension_type where id = ? and ledger_id = ? and status = 'ACTIVE')
                """, Boolean.class, typeId, ledgerId));
    }

    @Override
    public List<LedgerResponses.DimensionValue> listDimensionValues(UUID ledgerId, UUID typeId) {
        return jdbc.query("""
                select id, ledger_id, dimension_type_id, code, name, status, version
                from dimension_value where ledger_id = ? and dimension_type_id = ? order by code
                """, (rs, rowNum) -> mapDimensionValue(rs), ledgerId, typeId);
    }

    @Override
    public void createDimensionValue(UUID id, UUID ledgerId, UUID typeId, String code, String name) {
        try {
            jdbc.update("""
                    insert into dimension_value (id, ledger_id, dimension_type_id, code, name)
                    values (?, ?, ?, ?, ?)
                    """, id, ledgerId, typeId, code, name);
        } catch (DataAccessException exception) {
            throw dimensionCodeConflict(exception, "uk_dimension_value_type_code", "DIMENSION_VALUE_CODE_CONFLICT",
                    "Dimension value code conflict", "The dimension value code already exists in this type");
        }
    }

    @Override
    public boolean updateDimensionValue(UUID ledgerId, UUID typeId, UUID valueId, String name, String status,
                                        long expectedVersion) {
        return jdbc.update("""
                update dimension_value set name = ?, status = ?, version = version + 1, updated_at = now()
                where ledger_id = ? and dimension_type_id = ? and id = ? and version = ?
                """, name, status, ledgerId, typeId, valueId, expectedVersion) == 1;
    }

    @Override
    public Optional<LedgerResponses.DimensionValue> findDimensionValue(UUID ledgerId, UUID valueId) {
        return Optional.ofNullable(jdbc.query("""
                select id, ledger_id, dimension_type_id, code, name, status, version
                from dimension_value where ledger_id = ? and id = ?
                """, rs -> rs.next() ? mapDimensionValue(rs) : null, ledgerId, valueId));
    }

    @Override
    public void recordDimensionRevision(UUID ledgerId, String aggregateType, UUID aggregateId,
                                        String action, UUID actorId, String beforeJson, String afterJson) {
        jdbc.update("""
                insert into audit_revision (
                    id, ledger_id, aggregate_type, aggregate_id, revision, action,
                    actor_id, before_data, after_data)
                values (?, ?, ?, ?, (
                    select coalesce(max(revision), 0) + 1 from audit_revision
                    where ledger_id = ? and aggregate_type = ? and aggregate_id = ?
                ), ?, ?, ?::jsonb, ?::jsonb)
                """, UUID.randomUUID(), ledgerId, aggregateType, aggregateId,
                ledgerId, aggregateType, aggregateId, action, actorId, beforeJson, afterJson);
    }

    @Override
    public void recordOpeningBalanceRevision(UUID ledgerId, String action, UUID actorId, String reason,
                                             String beforeJson, String afterJson) {
        jdbc.update("""
                insert into audit_revision (
                    id, ledger_id, aggregate_type, aggregate_id, revision, action,
                    actor_id, reason, before_data, after_data)
                values (?, ?, 'OPENING_BALANCE', ?, (
                    select coalesce(max(revision), 0) + 1 from audit_revision
                    where ledger_id = ? and aggregate_type = 'OPENING_BALANCE' and aggregate_id = ?
                ), ?, ?, ?, ?::jsonb, ?::jsonb)
                """, UUID.randomUUID(), ledgerId, ledgerId, ledgerId, ledgerId,
                action, actorId, reason, beforeJson, afterJson);
    }

    @Override
    public List<LedgerResponses.OpeningBalance> listOpeningBalances(UUID ledgerId) {
        List<LedgerResponses.OpeningBalance> balances = jdbc.query("""
                select id, ledger_id, period_id, account_id, currency, dimension_key,
                    debit_original, credit_original, exchange_rate, debit_base, credit_base, confirmed
                from opening_balance where ledger_id = ? order by period_id, account_id, currency, dimension_key
                """, (rs, rowNum) -> mapOpeningBalance(rs), ledgerId);
        if (balances.isEmpty()) {
            return balances;
        }
        Map<UUID, List<LedgerResponses.OpeningBalanceDimension>> dimensions = new LinkedHashMap<>();
        jdbc.query("""
                select relation.opening_balance_id, member.dimension_type_id, member.dimension_value_id,
                    member.dimension_type_code, member.dimension_type_name,
                    member.dimension_value_code, member.dimension_value_name
                from opening_balance_dimension relation
                join dimension_combination_member member
                  on member.ledger_id = relation.ledger_id
                 and member.combination_id = relation.dimension_combination_id
                 and member.dimension_type_id = relation.dimension_type_id
                where relation.ledger_id = ?
                order by relation.opening_balance_id, member.dimension_type_code
                """, rs -> {
            while (rs.next()) {
                dimensions.computeIfAbsent(
                        rs.getObject("opening_balance_id", UUID.class), ignored -> new ArrayList<>()).add(
                        new LedgerResponses.OpeningBalanceDimension(
                                rs.getObject("dimension_type_id", UUID.class),
                                rs.getObject("dimension_value_id", UUID.class),
                                rs.getString("dimension_type_code"), rs.getString("dimension_type_name"),
                                rs.getString("dimension_value_code"), rs.getString("dimension_value_name")));
            }
            return null;
        }, ledgerId);
        return balances.stream().map(balance -> new LedgerResponses.OpeningBalance(
                balance.id(), balance.ledgerId(), balance.periodId(), balance.accountId(), balance.currency(),
                balance.dimensionKey(), balance.debitOriginal(), balance.creditOriginal(), balance.exchangeRate(),
                balance.debitBase(), balance.creditBase(), balance.confirmed(),
                dimensions.getOrDefault(balance.id(), List.of()))).toList();
    }

    @Override
    public boolean hasConfirmedOpeningBalances(UUID ledgerId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "select exists (select 1 from opening_balance where ledger_id = ? and confirmed)",
                Boolean.class, ledgerId));
    }

    @Override
    public void deleteUnconfirmedOpeningBalances(UUID ledgerId) {
        jdbc.update("delete from opening_balance where ledger_id = ? and confirmed = false", ledgerId);
    }

    @Override
    public Optional<UUID> upsertOpeningBalance(
            LedgerResponses.OpeningBalance balance, UUID dimensionCombinationId) {
        UUID openingBalanceId = jdbc.query("""
                insert into opening_balance (id, ledger_id, period_id, account_id, currency, dimension_key,
                    dimension_combination_id, debit_original, credit_original, exchange_rate, debit_base, credit_base)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                on conflict (ledger_id, period_id, account_id, currency, dimension_combination_id)
                do update set debit_original = excluded.debit_original, credit_original = excluded.credit_original,
                    exchange_rate = excluded.exchange_rate, debit_base = excluded.debit_base,
                    credit_base = excluded.credit_base, dimension_key = excluded.dimension_key, updated_at = now()
                where opening_balance.confirmed = false
                returning id
                """, rs -> rs.next() ? rs.getObject(1, UUID.class) : null,
                balance.id(), balance.ledgerId(), balance.periodId(), balance.accountId(), balance.currency(),
                balance.dimensionKey(), dimensionCombinationId, balance.debitOriginal(), balance.creditOriginal(),
                balance.exchangeRate(), balance.debitBase(), balance.creditBase());
        return Optional.ofNullable(openingBalanceId);
    }

    @Override
    public void replaceOpeningBalanceDimensions(
            UUID ledgerId, UUID openingBalanceId,
            List<LedgerResponses.OpeningBalanceDimension> dimensions) {
        jdbc.update("delete from opening_balance_dimension where ledger_id = ? and opening_balance_id = ?",
                ledgerId, openingBalanceId);
        for (LedgerResponses.OpeningBalanceDimension dimension : dimensions) {
            jdbc.update("""
                    insert into opening_balance_dimension (
                        opening_balance_id, ledger_id, dimension_combination_id,
                        dimension_type_id, dimension_value_id)
                    select ?, ?, balance.dimension_combination_id, ?, ?
                    from opening_balance balance
                    where balance.ledger_id = ? and balance.id = ?
                    """, openingBalanceId, ledgerId, dimension.dimensionTypeId(), dimension.dimensionValueId(),
                    ledgerId, openingBalanceId);
        }
    }

    @Override
    public boolean validOpeningReference(UUID ledgerId, UUID accountId, UUID periodId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                select exists (
                    select 1 from ledger_account a join accounting_period p on p.ledger_id = a.ledger_id
                    where a.ledger_id = ? and a.id = ? and a.status = 'ACTIVE'
                      and not exists (
                          select 1 from ledger_account child
                          where child.ledger_id = a.ledger_id and child.parent_id = a.id)
                      and p.id = ? and p.status = 'OPEN')
                """, Boolean.class, ledgerId, accountId, periodId));
    }

    @Override
    public OpeningTotals openingTotals(UUID ledgerId) {
        return jdbc.queryForObject("""
                select coalesce(sum(debit_base), 0) debit, coalesce(sum(credit_base), 0) credit
                from opening_balance where ledger_id = ?
                """, (rs, rowNum) -> new OpeningTotals(rs.getBigDecimal("debit"), rs.getBigDecimal("credit")),
                ledgerId);
    }

    @Override
    public int confirmOpeningBalances(UUID ledgerId) {
        return jdbc.update("update opening_balance set confirmed = true, updated_at = now() "
                + "where ledger_id = ? and confirmed = false", ledgerId);
    }

    @Override
    public Optional<UUID> findAccountId(UUID ledgerId, String code) {
        return Optional.ofNullable(jdbc.query("select id from ledger_account where ledger_id = ? and code = ?",
                rs -> rs.next() ? rs.getObject(1, UUID.class) : null, ledgerId, code));
    }

    @Override
    public Optional<UUID> findPeriodId(UUID ledgerId, String periodCode) {
        return Optional.ofNullable(jdbc.query(
                "select id from accounting_period where ledger_id = ? and period_code = ?",
                rs -> rs.next() ? rs.getObject(1, UUID.class) : null, ledgerId, periodCode));
    }

    @Override
    public boolean userExists(UUID userId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "select exists (select 1 from app_user where id = ? and deleted_at is null)",
                Boolean.class, userId));
    }

    @Override
    public void upsertMember(UUID ledgerId, UUID userId, LedgerRole role, UUID actorId) {
        jdbc.update("""
                insert into ledger_membership (id, ledger_id, user_id, role, created_by, updated_by, deleted_at)
                values (?, ?, ?, ?, ?, ?, null)
                on conflict (ledger_id, user_id) do update set role = excluded.role, status = 'ACTIVE',
                    updated_at = now(), updated_by = excluded.updated_by, deleted_at = null
                """, UUID.randomUUID(), ledgerId, userId, role.name(), actorId, actorId);
    }

    @Override
    public Optional<LedgerResponses.Member> findMember(UUID ledgerId, UUID userId) {
        return Optional.ofNullable(jdbc.query("""
                select m.user_id, m.role, m.status, u.display_name, u.email
                from ledger_membership m join app_user u on u.id = m.user_id
                where m.ledger_id = ? and m.user_id = ?
                """, rs -> rs.next() ? mapMember(rs) : null, ledgerId, userId));
    }

    @Override
    public boolean updateMember(UUID ledgerId, UUID userId, LedgerRole role,
                                MembershipStatus status, UUID actorId) {
        return jdbc.update("""
                update ledger_membership set role = ?, status = ?, updated_at = now(), updated_by = ?
                where ledger_id = ? and user_id = ? and deleted_at is null
                """, role.name(), status.name(), actorId, ledgerId, userId) == 1;
    }

    @Override
    public boolean removeMember(UUID ledgerId, UUID userId, UUID actorId) {
        return jdbc.update("""
                update ledger_membership set status = 'INACTIVE', deleted_at = now(), updated_at = now(), updated_by = ?
                where ledger_id = ? and user_id = ? and deleted_at is null
                """, actorId, ledgerId, userId) == 1;
    }

    @Override
    public boolean isSoleActiveOwner(UUID ledgerId, UUID userId) {
        Integer owners = jdbc.queryForObject("""
                select count(*) from ledger_membership where ledger_id = ? and role = 'OWNER'
                    and status = 'ACTIVE' and deleted_at is null
                """, Integer.class, ledgerId);
        Integer targetOwners = jdbc.queryForObject("""
                select count(*) from ledger_membership where ledger_id = ? and user_id = ?
                    and role = 'OWNER' and status = 'ACTIVE' and deleted_at is null
                """, Integer.class, ledgerId, userId);
        return owners != null && targetOwners != null && owners == 1 && targetOwners == 1;
    }

    @Override
    public void lockLedger(UUID ledgerId) {
        jdbc.queryForObject("select id from ledger where id = ? for no key update", UUID.class, ledgerId);
    }

    private LedgerResponses.Ledger mapLedger(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new LedgerResponses.Ledger(rs.getObject("id", UUID.class), rs.getString("name"),
                rs.getString("description"), rs.getString("accounting_standard_code"),
                rs.getString("accounting_standard_version"),
                rs.getString("base_currency"), rs.getObject("start_date", LocalDate.class),
                rs.getBoolean("approval_enabled"), rs.getBoolean("enable_cash_flow_check"), rs.getString("status"));
    }

    private LedgerResponses.Account mapAccount(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new LedgerResponses.Account(rs.getObject("id", UUID.class),
                rs.getObject("ledger_id", UUID.class), rs.getString("code"), rs.getString("name"),
                rs.getString("standard_account_key"), rs.getString("category"),
                rs.getString("normal_balance"), rs.getString("status"),
                rs.getObject("created_at", OffsetDateTime.class));
    }

    private LedgerResponses.Member mapMember(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new LedgerResponses.Member(rs.getObject("user_id", UUID.class),
                LedgerRole.valueOf(rs.getString("role")), MembershipStatus.valueOf(rs.getString("status")),
                rs.getString("display_name"), rs.getString("email"));
    }

    private LedgerResponses.Period mapPeriod(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new LedgerResponses.Period(rs.getObject("id", UUID.class),
                rs.getObject("ledger_id", UUID.class), rs.getString("period_code"),
                rs.getObject("start_date", LocalDate.class), rs.getObject("end_date", LocalDate.class),
                rs.getString("status"), rs.getBoolean("has_vouchers"));
    }

    private LedgerResponses.DimensionType mapDimensionType(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new LedgerResponses.DimensionType(rs.getObject("id", UUID.class),
                rs.getObject("ledger_id", UUID.class), rs.getString("code"), rs.getString("name"),
                rs.getBoolean("required"), rs.getString("status"), rs.getLong("version"));
    }

    private LedgerResponses.DimensionValue mapDimensionValue(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new LedgerResponses.DimensionValue(rs.getObject("id", UUID.class),
                rs.getObject("ledger_id", UUID.class), rs.getObject("dimension_type_id", UUID.class),
                rs.getString("code"), rs.getString("name"), rs.getString("status"), rs.getLong("version"));
    }

    private RuntimeException dimensionCodeConflict(DataAccessException failure, String constraint, String code,
                                                   String title, String detail) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof PSQLException postgres && "23505".equals(postgres.getSQLState())) {
                var server = postgres.getServerErrorMessage();
                if (server != null && constraint.equals(server.getConstraint())) {
                    var conflict = new ApiProblemException(409, code, title, detail, false);
                    conflict.initCause(failure);
                    return conflict;
                }
            }
        }
        return failure;
    }

    private LedgerResponses.OpeningBalance mapOpeningBalance(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new LedgerResponses.OpeningBalance(rs.getObject("id", UUID.class),
                rs.getObject("ledger_id", UUID.class), rs.getObject("period_id", UUID.class),
                rs.getObject("account_id", UUID.class), rs.getString("currency"), rs.getString("dimension_key"),
                rs.getBigDecimal("debit_original"), rs.getBigDecimal("credit_original"),
                rs.getBigDecimal("exchange_rate"), rs.getBigDecimal("debit_base"),
                rs.getBigDecimal("credit_base"), rs.getBoolean("confirmed"));
    }
}
