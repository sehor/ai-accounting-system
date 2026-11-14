-- Hard deletion cascades to lines after the voucher is no longer visible there.
-- Capture its period/account scope before that cascade; unknown-parent line deletes
-- then need no broad invalidation. Standalone line deletes still see their parent.
drop trigger tr_sub_ledger_checkpoint_voucher_dirty on voucher;
create trigger tr_sub_ledger_checkpoint_voucher_dirty after insert or update on voucher
for each row execute function mark_sub_ledger_checkpoints_for_voucher();
create trigger tr_sub_ledger_checkpoint_voucher_delete_dirty before delete on voucher
for each row execute function mark_sub_ledger_checkpoints_for_voucher();

create or replace function mark_sub_ledger_checkpoints_for_line() returns trigger language plpgsql as $$
declare changed_period uuid;
begin
    if tg_op <> 'DELETE' then
        perform bump_sub_ledger_checkpoint_epoch(new.ledger_id);
        select period_id into changed_period from voucher where ledger_id=new.ledger_id and id=new.voucher_id;
        if changed_period is not null then
            perform mark_sub_ledger_checkpoint_account_dirty(new.ledger_id,new.account_id,changed_period);
        end if;
    end if;
    if tg_op <> 'INSERT' then
        if tg_op='DELETE' or old.ledger_id is distinct from new.ledger_id then
            perform bump_sub_ledger_checkpoint_epoch(old.ledger_id);
        end if;
        select period_id into changed_period from voucher where ledger_id=old.ledger_id and id=old.voucher_id;
        if changed_period is not null then
            perform mark_sub_ledger_checkpoint_account_dirty(old.ledger_id,old.account_id,changed_period);
        end if;
    end if;
    return coalesce(new,old);
end $$;
