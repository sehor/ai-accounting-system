-- The former cleanup could delete an event after only its own period consumed it.
-- Mark pre-upgrade dirty periods unsafe even when their original events are already gone.
alter table balance_projection_state add column local_scope_ready boolean not null default false;
update balance_projection_state set local_scope_ready = true
where coalesce(last_applied_event_id,0) = coalesce(last_enqueued_event_id,0) and status = 'READY';
alter table balance_projection_state alter column local_scope_ready set default true;
