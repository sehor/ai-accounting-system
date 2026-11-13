-- Existing events cannot recover deleted/replaced keys from current voucher facts.
-- They remain LEGACY and require an explicit balance-rebuild job before consumption.
alter table balance_projection_event add column scope_mode varchar(16) not null default 'LEGACY';
alter table balance_projection_event add constraint ck_projection_scope_mode
    check (scope_mode in ('LEGACY', 'LOCAL', 'INITIALIZE'));

create table balance_projection_event_scope (
    event_id bigint not null references balance_projection_event(id) on delete cascade,
    ledger_id uuid not null,
    account_id uuid not null,
    dimension_combination_id uuid not null,
    currency varchar(3) not null,
    primary key (event_id, account_id, dimension_combination_id, currency),
    foreign key (ledger_id, account_id) references ledger_account(ledger_id, id),
    foreign key (ledger_id, dimension_combination_id) references dimension_combination(ledger_id, id)
);

create index ix_projection_event_ledger_id on balance_projection_event(ledger_id, id);
create index ix_voucher_line_projection_key
    on voucher_line(ledger_id, account_id, dimension_combination_id, currency, voucher_id);
