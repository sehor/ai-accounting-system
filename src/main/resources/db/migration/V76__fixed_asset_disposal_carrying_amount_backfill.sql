-- V75 added carrying_amount as NOT NULL DEFAULT 0 without backfilling legacy rows.
-- Relax the column to nullable (unknown), drop default 0, re-verify rows that V75
-- could have defaulted to 0, and require unknown rows to keep a settlement voucher.
alter table fixed_asset_disposal
    alter column carrying_amount drop default,
    alter column carrying_amount drop not null,
    drop constraint ck_fixed_asset_disposal_amounts,
    drop constraint ck_fixed_asset_disposal_cancellation;

-- Any row carrying a settlement voucher with carrying_amount = 0 may have been defaulted
-- by V75. Reset it to NULL so we either reconstruct its true value below or leave it as
-- unknown (NULL). Rows without a settlement voucher could only have been created after
-- V75 under the zero-settlement rule (V50 forbade NULL settlement vouchers), so their
-- carrying_amount = 0 is genuine and must be preserved.
update fixed_asset_disposal
set carrying_amount = null
where carrying_amount = 0
  and (
      (status = 'ACTIVE' and settlement_voucher_id is not null)
      or (status = 'CANCELLED' and cancelled_settlement_voucher_id is not null)
  );

-- Backfill active historical disposals when their transfer voucher matches the standard
-- fixed-asset disposal transfer structure and balances to the transferred original cost.
update fixed_asset_disposal d
set carrying_amount = reconstructed.carrying_amount
from (
    select d2.id as disposal_id,
           round(coalesce(sum(case
               when vl.side = 'DEBIT' and vl.summary = '转入固定资产清理' then vl.base_amount
               else 0
           end), 0), 2)::numeric(19, 2) as carrying_amount
    from fixed_asset_disposal d2
    join voucher v
      on v.ledger_id = d2.ledger_id
     and v.id = d2.transfer_voucher_id
     and v.deleted_at is null
     and v.source_type = 'FIXED_ASSET_DISPOSAL'
     and v.source_id = d2.asset_id
    join voucher_line vl
      on vl.ledger_id = d2.ledger_id
     and vl.voucher_id = d2.transfer_voucher_id
    where d2.carrying_amount is null
      and d2.status = 'ACTIVE'
      and d2.transfer_voucher_id is not null
    group by d2.id
    having count(*) = count(*) filter (
               where (vl.side = 'CREDIT' and vl.summary = '结转固定资产原值')
                  or (vl.side = 'DEBIT' and vl.summary in ('结转累计折旧', '结转减值准备', '转入固定资产清理'))
           )
       and coalesce(sum(case
               when vl.side = 'CREDIT' and vl.summary = '结转固定资产原值' then vl.base_amount
               else 0
           end), 0) > 0
       and coalesce(sum(case
               when vl.side = 'DEBIT' and vl.summary in ('结转累计折旧', '结转减值准备', '转入固定资产清理') then vl.base_amount
               else 0
           end), 0)
         = coalesce(sum(case
               when vl.side = 'CREDIT' and vl.summary = '结转固定资产原值' then vl.base_amount
               else 0
           end), 0)
       and coalesce(sum(case
               when vl.side = 'DEBIT' and vl.summary = '转入固定资产清理' then vl.base_amount
               else 0
           end), 0) >= 0
) reconstructed
where d.id = reconstructed.disposal_id
  and d.carrying_amount is null;

-- Backfill cancelled historical disposals from the transfer voucher DELETE audit snapshot
-- when the snapshot matches the standard fixed-asset disposal transfer structure.
update fixed_asset_disposal d
set carrying_amount = reconstructed.carrying_amount
from (
    select d2.id as disposal_id,
           round(coalesce(sum(case
               when line->>'side' = 'DEBIT'
                    and line->>'summary' = '转入固定资产清理'
                    and (line->>'baseAmount') ~ '^-?[0-9]+(\.[0-9]+)?$'
                   then (line->>'baseAmount')::numeric(19, 4)
               else 0
           end), 0), 2)::numeric(19, 2) as carrying_amount
    from fixed_asset_disposal d2
    join lateral (
        select r.before_data
        from audit_revision r
        where r.ledger_id = d2.ledger_id
          and r.aggregate_type = 'VOUCHER'
          and r.aggregate_id = d2.cancelled_transfer_voucher_id
          and r.action = 'DELETE'
          and r.before_data->>'sourceType' = 'FIXED_ASSET_DISPOSAL'
          and r.before_data->>'sourceId' = d2.asset_id::text
          and jsonb_typeof(r.before_data->'lines') = 'array'
        order by r.revision desc
        limit 1
    ) rev on true
    cross join lateral jsonb_array_elements(rev.before_data->'lines') as line
    where d2.carrying_amount is null
      and d2.status = 'CANCELLED'
      and d2.cancelled_transfer_voucher_id is not null
    group by d2.id
    having count(*) = count(*) filter (
               where (line->>'baseAmount') ~ '^-?[0-9]+(\.[0-9]+)?$'
                 and (
                     (line->>'side' = 'CREDIT' and line->>'summary' = '结转固定资产原值')
                     or (line->>'side' = 'DEBIT' and line->>'summary' in ('结转累计折旧', '结转减值准备', '转入固定资产清理'))
                 )
           )
       and coalesce(sum(case
               when line->>'side' = 'CREDIT'
                    and line->>'summary' = '结转固定资产原值'
                    and (line->>'baseAmount') ~ '^-?[0-9]+(\.[0-9]+)?$'
                   then (line->>'baseAmount')::numeric(19, 4)
               else 0
           end), 0) > 0
       and coalesce(sum(case
               when line->>'side' = 'DEBIT'
                    and line->>'summary' in ('结转累计折旧', '结转减值准备', '转入固定资产清理')
                    and (line->>'baseAmount') ~ '^-?[0-9]+(\.[0-9]+)?$'
                   then (line->>'baseAmount')::numeric(19, 4)
               else 0
           end), 0)
         = coalesce(sum(case
               when line->>'side' = 'CREDIT'
                    and line->>'summary' = '结转固定资产原值'
                    and (line->>'baseAmount') ~ '^-?[0-9]+(\.[0-9]+)?$'
                   then (line->>'baseAmount')::numeric(19, 4)
               else 0
           end), 0)
       and coalesce(sum(case
               when line->>'side' = 'DEBIT'
                    and line->>'summary' = '转入固定资产清理'
                    and (line->>'baseAmount') ~ '^-?[0-9]+(\.[0-9]+)?$'
                   then (line->>'baseAmount')::numeric(19, 4)
               else 0
           end), 0) >= 0
) reconstructed
where d.id = reconstructed.disposal_id
  and d.carrying_amount is null;

-- Records whose historical carrying amount cannot be reconstructed stay NULL ("unknown")
-- and must always keep a settlement voucher.
alter table fixed_asset_disposal
    add constraint ck_fixed_asset_disposal_amounts check (
        (carrying_amount is null or carrying_amount >= 0)
        and proceeds >= 0 and output_tax >= 0
        and clearing_cost >= 0 and clearing_input_tax >= 0),
    add constraint ck_fixed_asset_disposal_cancellation check (
        (status = 'ACTIVE'
            and cancelled_at is null and cancelled_by is null and cancellation_reason is null
            and transfer_voucher_id is not null
            and (settlement_voucher_id is not null
                 or (carrying_amount is not null and carrying_amount = 0
                     and proceeds = 0 and output_tax = 0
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
                 or (carrying_amount is not null and carrying_amount = 0
                     and proceeds = 0 and output_tax = 0
                     and clearing_cost = 0 and clearing_input_tax = 0))));
