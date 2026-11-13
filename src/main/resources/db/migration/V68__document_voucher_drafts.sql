-- Incomplete extraction data must never enter voucher facts or balance projections.
alter table document add constraint uk_document_ledger_id unique (ledger_id, id);
alter table document_extraction add constraint uk_document_extraction_ledger_id unique (ledger_id, id);
create table document_voucher_draft (
    id uuid primary key,
    ledger_id uuid not null references ledger(id),
    document_id uuid not null,
    extraction_id uuid not null,
    content jsonb not null,
    version bigint not null default 0,
    voucher_id uuid,
    created_by uuid not null references app_user(id),
    updated_by uuid not null references app_user(id),
    created_at timestamptz not null default now(),
    updated_at timestamptz not null default now(),
    constraint uk_document_voucher_draft unique (ledger_id, document_id),
    foreign key (ledger_id, document_id) references document(ledger_id, id),
    foreign key (ledger_id, extraction_id) references document_extraction(ledger_id, id),
    foreign key (ledger_id, voucher_id) references voucher(ledger_id, id)
);
