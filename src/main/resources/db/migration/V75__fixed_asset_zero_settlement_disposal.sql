alter table fixed_asset_disposal
    add column carrying_amount numeric(19, 2) not null default 0,
    drop constraint ck_fixed_asset_disposal_amounts,
    drop constraint ck_fixed_asset_disposal_cancellation,
    add constraint ck_fixed_asset_disposal_amounts check (
        carrying_amount >= 0 and proceeds >= 0 and output_tax >= 0
        and clearing_cost >= 0 and clearing_input_tax >= 0),
    add constraint ck_fixed_asset_disposal_cancellation check (
        (status = 'ACTIVE'
            and cancelled_at is null and cancelled_by is null and cancellation_reason is null
            and transfer_voucher_id is not null
            and (settlement_voucher_id is not null
                 or (carrying_amount = 0 and proceeds = 0 and output_tax = 0
                     and clearing_cost = 0 and clearing_input_tax = 0))
            and cancelled_depreciation_voucher_id is null
            and cancelled_transfer_voucher_id is null
            and cancelled_settlement_voucher_id is null)
        or (status = 'CANCELLED'
            and cancelled_at is not null and cancelled_by is not null
            and cancellation_reason is not null
            and depreciation_voucher_id is null
            and transfer_voucher_id is null
            and settlement_voucher_id is null
            and cancelled_transfer_voucher_id is not null
            and (cancelled_settlement_voucher_id is not null
                 or (carrying_amount = 0 and proceeds = 0 and output_tax = 0
                     and clearing_cost = 0 and clearing_input_tax = 0))));
