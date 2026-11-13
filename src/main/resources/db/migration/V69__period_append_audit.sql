alter table period_action_audit drop constraint ck_period_action_action;
alter table period_action_audit add constraint ck_period_action_action
    check (action in ('CLOSE', 'REOPEN', 'APPEND'));
