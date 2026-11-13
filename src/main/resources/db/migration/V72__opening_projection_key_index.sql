create index ix_opening_balance_projection_key
    on opening_balance(ledger_id, account_id, dimension_combination_id, currency)
    where confirmed;
