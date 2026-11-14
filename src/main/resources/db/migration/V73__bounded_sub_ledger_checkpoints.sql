alter table sub_ledger_checkpoint_state
    add column last_accessed_at timestamptz not null default now();
update sub_ledger_checkpoint_state
set last_accessed_at = coalesce(refreshed_at, now()), dirty = true;
create index ix_sub_ledger_checkpoint_lru on sub_ledger_checkpoint_state (ledger_id, last_accessed_at desc);
alter table sub_ledger_checkpoint alter column voucher_number type varchar(64);

-- Cache rows contain movements within the requested interval, not its opening.
-- A January edit changes a February opening fetched separately, not February's cached movements.
create function mark_sub_ledger_checkpoint_account_dirty(target_ledger uuid, target_account uuid, target_period uuid)
returns void language plpgsql as $$
declare changed_period varchar(7);
begin
    select period_code into changed_period from accounting_period where ledger_id=target_ledger and id=target_period;
    with recursive ancestors as (
        select id,parent_id from ledger_account where ledger_id=target_ledger and id=target_account
        union all
        select parent.id,parent.parent_id from ledger_account parent join ancestors child on child.parent_id=parent.id
        where parent.ledger_id=target_ledger
    ) update sub_ledger_checkpoint_state set dirty=true
      where ledger_id=target_ledger and account_id in (select id from ancestors)
        and (changed_period is null or changed_period between period_from and period_to);
end $$;

create or replace function mark_sub_ledger_checkpoints_for_line() returns trigger language plpgsql as $$
declare changed_period uuid;
begin
    if tg_op <> 'DELETE' then
        perform bump_sub_ledger_checkpoint_epoch(new.ledger_id);
        select period_id into changed_period from voucher where ledger_id=new.ledger_id and id=new.voucher_id;
        perform mark_sub_ledger_checkpoint_account_dirty(new.ledger_id,new.account_id,changed_period);
    end if;
    if tg_op <> 'INSERT' then
        if tg_op='DELETE' or old.ledger_id is distinct from new.ledger_id then
            perform bump_sub_ledger_checkpoint_epoch(old.ledger_id);
        end if;
        select period_id into changed_period from voucher where ledger_id=old.ledger_id and id=old.voucher_id;
        perform mark_sub_ledger_checkpoint_account_dirty(old.ledger_id,old.account_id,changed_period);
    end if;
    return coalesce(new,old);
end $$;

create or replace function mark_sub_ledger_checkpoints_for_voucher() returns trigger language plpgsql as $$
begin
    if tg_op='UPDATE' and new.status is not distinct from old.status
       and new.period_id is not distinct from old.period_id
       and new.voucher_date is not distinct from old.voucher_date
       and new.voucher_number is not distinct from old.voucher_number
       and new.summary is not distinct from old.summary
       and new.deleted_at is not distinct from old.deleted_at then
        return new;
    end if;
    if tg_op <> 'DELETE' then
        perform bump_sub_ledger_checkpoint_epoch(new.ledger_id);
        perform mark_sub_ledger_checkpoint_account_dirty(new.ledger_id,line.account_id,new.period_id)
            from (select distinct account_id from voucher_line where ledger_id=new.ledger_id and voucher_id=new.id) line;
    end if;
    if tg_op <> 'INSERT' then
        if tg_op='DELETE' or old.ledger_id is distinct from new.ledger_id then
            perform bump_sub_ledger_checkpoint_epoch(old.ledger_id);
        end if;
        perform mark_sub_ledger_checkpoint_account_dirty(old.ledger_id,line.account_id,old.period_id)
            from (select distinct account_id from voucher_line where ledger_id=old.ledger_id and voucher_id=old.id) line;
    end if;
    return coalesce(new,old);
end $$;

create or replace function mark_sub_ledger_checkpoints_for_account_hierarchy() returns trigger language plpgsql as $$
begin
    if tg_op='UPDATE' and new.ledger_id is not distinct from old.ledger_id
       and new.parent_id is not distinct from old.parent_id then
        return new;
    end if;
    if tg_op <> 'DELETE' then
        perform bump_sub_ledger_checkpoint_epoch(new.ledger_id);
        perform mark_sub_ledger_checkpoint_account_dirty(new.ledger_id,new.id);
    end if;
    if tg_op <> 'INSERT' then
        if tg_op='DELETE' or old.ledger_id is distinct from new.ledger_id then
            perform bump_sub_ledger_checkpoint_epoch(old.ledger_id);
        end if;
        -- The old parent is still addressable after reparenting/deletion of the child.
        perform mark_sub_ledger_checkpoint_account_dirty(old.ledger_id,old.parent_id);
    end if;
    return coalesce(new,old);
end $$;
