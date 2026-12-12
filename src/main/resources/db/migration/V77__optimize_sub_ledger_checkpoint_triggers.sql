-- Optimize sub-ledger checkpoint invalidation triggers:
-- 1. Only invalidate when a POSTED (non-deleted) voucher is affected; DRAFT creation and
--    pre-post status transitions are invisible to sub-ledger caches.
-- 2. Deduplicate UPDATE invalidation when ledger/period/account scope is unchanged.
-- 3. Always bump the ledger epoch on POSTED mutations (preserving concurrent rebuild safety),
--    but short-circuit voucher_line / accounting_period / recursive ancestor work when the
--    ledger has no clean (dirty = false) checkpoint covering the affected period.
-- 4. Replace per-account voucher invalidation loops with one set-based ancestor CTE.

create or replace function mark_sub_ledger_checkpoint_account_dirty(target_ledger uuid, target_account uuid)
returns void language plpgsql as $$
begin
    if target_account is null then
        return;
    end if;
    if not exists (
        select 1 from sub_ledger_checkpoint_state
        where ledger_id = target_ledger and not dirty
    ) then
        return;
    end if;
    with recursive ancestors as (
        select id, parent_id from ledger_account where ledger_id = target_ledger and id = target_account
        union
        select parent.id, parent.parent_id from ledger_account parent
        join ancestors child on child.parent_id = parent.id
        where parent.ledger_id = target_ledger
    ) update sub_ledger_checkpoint_state state set dirty = true
      where state.ledger_id = target_ledger and not state.dirty
        and state.account_id in (select id from ancestors);
end $$;

create or replace function mark_sub_ledger_checkpoint_account_dirty(
    target_ledger uuid, target_account uuid, target_period uuid)
returns void language plpgsql as $$
declare changed_period varchar(7);
begin
    if target_account is null then
        return;
    end if;
    if not exists (
        select 1 from sub_ledger_checkpoint_state
        where ledger_id = target_ledger and not dirty
    ) then
        return;
    end if;
    if target_period is not null then
        select period_code into changed_period
        from accounting_period where ledger_id = target_ledger and id = target_period;
    end if;
    if not exists (
        select 1 from sub_ledger_checkpoint_state
        where ledger_id = target_ledger and not dirty
          and (changed_period is null or changed_period between period_from and period_to)
    ) then
        return;
    end if;
    with recursive ancestors as (
        select id, parent_id from ledger_account where ledger_id = target_ledger and id = target_account
        union
        select parent.id, parent.parent_id from ledger_account parent
        join ancestors child on child.parent_id = parent.id
        where parent.ledger_id = target_ledger
    ) update sub_ledger_checkpoint_state set dirty = true
      where ledger_id = target_ledger and not dirty
        and account_id in (select id from ancestors)
        and (changed_period is null or changed_period between period_from and period_to);
end $$;

create or replace function mark_sub_ledger_checkpoint_voucher_dirty(
    target_ledger uuid, target_voucher uuid, target_period uuid)
returns void language plpgsql as $$
declare changed_period varchar(7);
begin
    if not exists (
        select 1 from sub_ledger_checkpoint_state
        where ledger_id = target_ledger and not dirty
    ) then
        return;
    end if;
    if target_period is not null then
        select period_code into changed_period
        from accounting_period where ledger_id = target_ledger and id = target_period;
    end if;
    if not exists (
        select 1 from sub_ledger_checkpoint_state
        where ledger_id = target_ledger and not dirty
          and (changed_period is null or changed_period between period_from and period_to)
    ) then
        return;
    end if;
    with recursive ancestors as (
        select distinct account.id, account.parent_id
        from voucher_line line
        join ledger_account account
          on account.ledger_id = line.ledger_id and account.id = line.account_id
        where line.ledger_id = target_ledger and line.voucher_id = target_voucher
        union
        select parent.id, parent.parent_id
        from ledger_account parent
        join ancestors child on child.parent_id = parent.id
        where parent.ledger_id = target_ledger
    ) update sub_ledger_checkpoint_state set dirty = true
      where ledger_id = target_ledger and not dirty
        and account_id in (select id from ancestors)
        and (changed_period is null or changed_period between period_from and period_to);
end $$;

create or replace function mark_sub_ledger_checkpoints_for_line() returns trigger language plpgsql as $$
declare
    new_period uuid;
    new_posted boolean;
    old_period uuid;
    old_posted boolean;
begin
    if tg_op = 'INSERT' then
        select period_id, (status = 'POSTED' and deleted_at is null)
        into new_period, new_posted
        from voucher where ledger_id = new.ledger_id and id = new.voucher_id;
        if coalesce(new_posted, false) then
            perform bump_sub_ledger_checkpoint_epoch(new.ledger_id);
            perform mark_sub_ledger_checkpoint_account_dirty(new.ledger_id, new.account_id, new_period);
        end if;
        return new;
    end if;

    if tg_op = 'DELETE' then
        select period_id, (status = 'POSTED' and deleted_at is null)
        into old_period, old_posted
        from voucher where ledger_id = old.ledger_id and id = old.voucher_id;
        if coalesce(old_posted, false) then
            perform bump_sub_ledger_checkpoint_epoch(old.ledger_id);
            perform mark_sub_ledger_checkpoint_account_dirty(old.ledger_id, old.account_id, old_period);
        end if;
        return old;
    end if;

    if new.ledger_id is not distinct from old.ledger_id
       and new.voucher_id is not distinct from old.voucher_id
       and new.account_id is not distinct from old.account_id
       and new.line_no is not distinct from old.line_no
       and new.summary is not distinct from old.summary
       and new.side is not distinct from old.side
       and new.base_amount is not distinct from old.base_amount then
        return new;
    end if;

    select period_id, (status = 'POSTED' and deleted_at is null)
    into new_period, new_posted
    from voucher where ledger_id = new.ledger_id and id = new.voucher_id;

    if new.ledger_id = old.ledger_id and new.voucher_id = old.voucher_id then
        if coalesce(new_posted, false) then
            perform bump_sub_ledger_checkpoint_epoch(new.ledger_id);
            perform mark_sub_ledger_checkpoint_account_dirty(new.ledger_id, new.account_id, new_period);
            if old.account_id is distinct from new.account_id then
                perform mark_sub_ledger_checkpoint_account_dirty(old.ledger_id, old.account_id, new_period);
            end if;
        end if;
        return new;
    end if;

    if coalesce(new_posted, false) then
        perform bump_sub_ledger_checkpoint_epoch(new.ledger_id);
        perform mark_sub_ledger_checkpoint_account_dirty(new.ledger_id, new.account_id, new_period);
    end if;
    select period_id, (status = 'POSTED' and deleted_at is null)
    into old_period, old_posted
    from voucher where ledger_id = old.ledger_id and id = old.voucher_id;
    if coalesce(old_posted, false) then
        if old.ledger_id is distinct from new.ledger_id or not coalesce(new_posted, false) then
            perform bump_sub_ledger_checkpoint_epoch(old.ledger_id);
        end if;
        perform mark_sub_ledger_checkpoint_account_dirty(old.ledger_id, old.account_id, old_period);
    end if;
    return new;
end $$;

create or replace function mark_sub_ledger_checkpoints_for_voucher() returns trigger language plpgsql as $$
declare
    old_visible boolean;
    new_visible boolean;
begin
    if tg_op = 'INSERT' then
        if new.status = 'POSTED' and new.deleted_at is null then
            perform bump_sub_ledger_checkpoint_epoch(new.ledger_id);
            perform mark_sub_ledger_checkpoint_voucher_dirty(new.ledger_id, new.id, new.period_id);
        end if;
        return new;
    end if;

    if tg_op = 'DELETE' then
        if old.status = 'POSTED' and old.deleted_at is null then
            perform bump_sub_ledger_checkpoint_epoch(old.ledger_id);
            perform mark_sub_ledger_checkpoint_voucher_dirty(old.ledger_id, old.id, old.period_id);
        end if;
        return old;
    end if;

    if new.ledger_id is not distinct from old.ledger_id
       and new.status is not distinct from old.status
       and new.period_id is not distinct from old.period_id
       and new.voucher_date is not distinct from old.voucher_date
       and new.voucher_number is not distinct from old.voucher_number
       and new.summary is not distinct from old.summary
       and new.deleted_at is not distinct from old.deleted_at then
        return new;
    end if;

    old_visible := (old.status = 'POSTED' and old.deleted_at is null);
    new_visible := (new.status = 'POSTED' and new.deleted_at is null);
    if not old_visible and not new_visible then
        return new;
    end if;

    if new_visible then
        perform bump_sub_ledger_checkpoint_epoch(new.ledger_id);
        perform mark_sub_ledger_checkpoint_voucher_dirty(new.ledger_id, new.id, new.period_id);
    end if;

    if old_visible then
        if not new_visible or old.ledger_id is distinct from new.ledger_id then
            perform bump_sub_ledger_checkpoint_epoch(old.ledger_id);
        end if;
        if not new_visible
           or old.ledger_id is distinct from new.ledger_id
           or old.period_id is distinct from new.period_id then
            perform mark_sub_ledger_checkpoint_voucher_dirty(old.ledger_id, old.id, old.period_id);
        end if;
    end if;

    return new;
end $$;
