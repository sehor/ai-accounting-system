"""Isolated review fixtures. Run with uv run --with 'psycopg[binary]'.

Writes only to ai-accounting-test through the local 18080 backend. Keeps fixture
IDs and exact Decimal results in the supplied JSON evidence file for replay.
"""
import argparse
import json
import os
import time
import urllib.error
import urllib.request
import uuid
from datetime import datetime, timezone
from decimal import Decimal
from pathlib import Path

import psycopg
from psycopg.rows import dict_row


def api(method, path, body=None, raw=False, content_type=None):
    headers = {"X-User-Name": "admin"}
    if body is not None and not isinstance(body, bytes):
        body = json.dumps(body).encode()
        content_type = "application/json"
    if content_type:
        headers["Content-Type"] = content_type
    request = urllib.request.Request("http://127.0.0.1:18080" + path, body, headers, method=method)
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            data = response.read()
            return data if raw else json.loads(data) if data else None
    except urllib.error.HTTPError as error:
        raise RuntimeError(f"{method} {path}: {error.code} {error.read().decode()}") from error


def fixture(name, start="2026-01-01"):
    ledger = api("POST", "/v1/ledgers", {
        "name": f"review-{name}-{uuid.uuid4()}", "accountingStandardCode": "SME",
        "accountingStandardVersion": "v1", "baseCurrency": "CNY",
        "startDate": start, "approvalEnabled": False,
    })
    root = f"/v1/ledgers/{ledger['id']}"
    accounts = {a["code"]: a for a in api("GET", root + "/accounts")}
    periods = {p["periodCode"]: p["id"] for p in api("GET", root + "/periods")}
    return ledger["id"], root, accounts, periods


def opening(root, accounts, period, debit="1001", credit="3001", amount="100"):
    lines = [dict(accountId=accounts[code]["id"], periodId=period, currency="CNY",
                  debitOriginal=amount if side == "DEBIT" else "0",
                  creditOriginal=amount if side == "CREDIT" else "0", exchangeRate="1")
             for code, side in [(debit, "DEBIT"), (credit, "CREDIT")]]
    api("PUT", root + "/opening-balances", {"lines": lines})
    api("POST", root + "/opening-balances:confirm")


def voucher(root, accounts, period, date, debit="1001", credit="3001", amount="20"):
    body = dict(periodId=period, voucherDate=date, voucherType="记", summary="review baseline",
                lines=[dict(accountId=accounts[code]["id"], side=side, currency="CNY",
                            originalAmount=amount, exchangeRate="1")
                       for code, side in [(debit, "DEBIT"), (credit, "CREDIT")]])
    result = api("POST", root + "/vouchers", body)
    if result["status"] != "POSTED":
        result = api("POST", root + f"/vouchers/{result['id']}:validate")
        result = api("POST", root + f"/vouchers/{result['id']}:post")
    assert result["status"] == "POSTED"
    return result


def restore(archive):
    boundary = "review-" + str(uuid.uuid4())
    body = (f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="review.aibackup"'
            '\r\nContent-Type: application/octet-stream\r\n\r\n').encode()
    body += archive + f"\r\n--{boundary}--\r\n".encode()
    return api("POST", "/v1/ledger-restores", body, content_type="multipart/form-data; boundary=" + boundary)


def rows(db, query, args=()):
    return db.execute(query, args).fetchall()


def reconcile(db, ledger, period):
    # The oracle reads confirmed openings and valid posted voucher facts only.
    # No projection table or rebuilder expression contributes to expected values.
    return rows(db, """
        with facts as (
            select account_id, debit_base debit, credit_base credit
            from opening_balance where ledger_id = %s and confirmed
            union all
            select l.account_id, case when l.side = 'DEBIT' then l.base_amount else 0 end,
                case when l.side = 'CREDIT' then l.base_amount else 0 end
            from voucher v join voucher_line l on l.ledger_id = v.ledger_id and l.voucher_id = v.id
            join accounting_period p on p.ledger_id = v.ledger_id and p.id = v.period_id
            where v.ledger_id = %s and v.status = 'POSTED' and v.deleted_at is null and p.period_code <= %s
        ), expected as (select account_id, sum(debit) debit, sum(credit) credit from facts group by account_id),
        auxiliary as (select account_id, sum(closing_debit_base) debit, sum(closing_credit_base) credit
            from dimension_period_balance b join accounting_period p on p.ledger_id = b.ledger_id and p.id = b.period_id
            where b.ledger_id = %s and p.period_code = %s group by account_id)
        select a.code, coalesce(e.debit,0) expected_debit, coalesce(e.credit,0) expected_credit,
            coalesce(b.closing_debit_base,0) account_debit, coalesce(b.closing_credit_base,0) account_credit,
            coalesce(d.debit,0) dimension_debit, coalesce(d.credit,0) dimension_credit
        from ledger_account a left join expected e on e.account_id = a.id
        left join account_period_balance b on b.ledger_id = a.ledger_id and b.account_id = a.id
            and b.period_id = (select id from accounting_period where ledger_id = %s and period_code = %s)
        left join auxiliary d on d.account_id = a.id
        where a.ledger_id = %s and not exists (select 1 from ledger_account c where c.ledger_id = a.ledger_id and c.parent_id = a.id)
            and (coalesce(e.debit,0) <> coalesce(b.closing_debit_base,0)
              or coalesce(e.credit,0) <> coalesce(b.closing_credit_base,0)
              or coalesce(e.debit,0) <> coalesce(d.debit,0) or coalesce(e.credit,0) <> coalesce(d.credit,0))
        order by a.code
        """, (ledger, ledger, period, ledger, period, ledger, period, ledger))


def wait_ready(db, ledger):
    deadline = time.monotonic() + 45
    while time.monotonic() < deadline:
        state = rows(db, """select count(*) n from balance_projection_state where ledger_id = %s
            and (status <> 'READY' or coalesce(last_applied_event_id,0) <> coalesce(last_enqueued_event_id,0))""", (ledger,))
        jobs = rows(db, "select count(*) n from balance_rebuild_job where ledger_id = %s and status in ('QUEUED','RUNNING')", (ledger,))
        if state[0]["n"] == jobs[0]["n"] == 0:
            return
        time.sleep(.2)
    raise TimeoutError(f"projection did not catch up: {ledger}")


def run(db):
    evidence = {"timestamp": datetime.now(timezone.utc).isoformat(), "database": db.info.dbname,
                "isolation": rows(db, "show transaction_isolation"), "fixtures": {}}
    ledger, root, accounts, periods = fixture("restore")
    evidence["fixtures"]["restore_source"] = ledger
    # Non-cash accounts keep this fixture independent of cash flow configuration.
    debit = next(a["code"] for a in accounts.values() if a["category"] == "PERIOD_EXPENSE" and a["isLeaf"])
    opening(root, accounts, periods["2026-01"], debit=debit)
    wait_ready(db, ledger)
    for month, amount in [(1, "20"), (9, "30")]:
        voucher(root, accounts, periods[f"2026-{month:02}"], f"2026-{month:02}-15", debit=debit, amount=amount)
        wait_ready(db, ledger)
    wait_ready(db, ledger)
    assert not reconcile(db, ledger, "2026-09"), "source fixture oracle must reconcile"
    archive = api("GET", root + "/backup", raw=True)
    restored = restore(archive)["id"]
    evidence["fixtures"]["restored"] = restored
    wait_ready(db, restored)
    evidence["R01_before_post"] = reconcile(db, restored, "2026-09")
    evidence["R01_state_count"] = rows(db, "select count(*) n from balance_projection_state where ledger_id = %s", (restored,))
    restored_root = f"/v1/ledgers/{restored}"
    restored_accounts = {a["code"]: a for a in api("GET", restored_root + "/accounts")}
    restored_periods = {p["periodCode"]: p["id"] for p in api("GET", restored_root + "/periods")}
    voucher(restored_root, restored_accounts, restored_periods["2026-10"], "2026-10-15", debit=debit, amount="40")
    wait_ready(db, restored)
    evidence["R01_after_post"] = reconcile(db, restored, "2026-10")
    query = dict(metric="BALANCE", periodFrom="2026-09", periodTo="2026-10",
                 groupBy=["MONTH", "ACCOUNT"], filters={"accountCodes": [debit]})
    evidence["R05_plain"] = api("POST", restored_root + "/finance-query", query)
    evidence["R05_currency"] = api("POST", restored_root + "/finance-query", dict(query, groupBy=["MONTH", "ACCOUNT", "CURRENCY"]))

    ledger, root, accounts, periods = fixture("zero-transfer")
    evidence["fixtures"]["zero_transfer"] = ledger
    expense = next(a["code"] for a in accounts.values() if a["category"] == "PERIOD_EXPENSE" and a["isLeaf"])
    source = voucher(root, accounts, periods["2026-01"], "2026-01-15", debit=expense, amount="100")
    wait_ready(db, ledger)
    path = root + f"/period-closings/{periods['2026-01']}/steps/EXPENSE_TRANSFER:generate"
    generated = api("POST", path)
    wait_ready(db, ledger)
    api("DELETE", root + f"/vouchers/{source['id']}")
    # R07 tracks the existing worker/write lock inversion separately. Use a
    # controlled caught-up baseline for this serial R02 functional acceptance.
    wait_ready(db, ledger)
    zero = api("POST", path)
    wait_ready(db, ledger)
    evidence["R02"] = {"generated": generated, "zero": zero,
        "old_voucher": rows(db, "select id,status,deleted_at,source_type,source_id from voucher where id = %s", (generated["voucherId"],)),
        "fact_differences": reconcile(db, ledger, "2026-01")}
    ledger, root, accounts, periods = fixture("closing-backup")
    evidence["fixtures"]["closing_source"] = ledger
    expense = next(a["code"] for a in accounts.values() if a["category"] == "PERIOD_EXPENSE" and a["isLeaf"])
    voucher(root, accounts, periods["2026-01"], "2026-01-15", debit=expense, amount="100")
    wait_ready(db, ledger)
    api("POST", root + f"/period-closings/{periods['2026-01']}/steps/EXPENSE_TRANSFER:generate")
    wait_ready(db, ledger)
    configured = api("GET", root + "/period-closing-settings")
    api("PATCH", root + "/period-closing-settings", {"profitAccountId": configured["defaultProfitAccountId"],
        "retainedEarningsAccountId": configured["defaultRetainedEarningsAccountId"]})
    restored = restore(api("GET", root + "/backup", raw=True))["id"]
    evidence["fixtures"]["closing_restored"] = restored
    evidence["R06"] = {table: rows(db, f"select count(*) n from {table} where ledger_id = %s", (restored,))
                        for table in ["period_closing_setting", "period_closing_step"]}
    wait_ready(db, restored)
    evidence["R06_fact_differences"] = reconcile(db, restored, "2026-01")
    evidence["R06_sources"] = rows(db, """select s.id step_id, s.voucher_id, v.source_id,
        s.period_id = v.period_id same_period, s.ledger_id = v.ledger_id same_ledger
        from period_closing_step s join voucher v on v.id = s.voucher_id and v.ledger_id = s.ledger_id
        where s.ledger_id = %s""", (restored,))

    ledger, root, accounts, periods = fixture("opening-profit", "2026-12-01")
    evidence["fixtures"]["opening_profit"] = ledger
    settings = api("GET", root + "/period-closing-settings")
    profit = next(a["code"] for a in accounts.values() if a["id"] == settings["defaultProfitAccountId"])
    opening(root, accounts, periods["2026-12"], debit="3001", credit=profit)
    wait_ready(db, ledger)
    voucher(root, accounts, periods["2026-12"], "2026-12-15", debit="3001", credit=profit, amount="20")
    wait_ready(db, ledger)
    evidence["R03"] = api("POST", root + f"/period-closings/{periods['2026-12']}/steps/YEAR_END_PROFIT_TRANSFER:generate")
    wait_ready(db, ledger)
    evidence["R03_fact_differences"] = reconcile(db, ledger, "2026-12")
    evidence["R03_profit_net"] = rows(db, """select
        coalesce((select sum(debit_base - credit_base) from opening_balance
            where ledger_id = %s and account_id = %s and confirmed), 0)
        + coalesce((select sum(case when l.side = 'DEBIT' then l.base_amount else -l.base_amount end)
            from voucher v join voucher_line l on l.ledger_id = v.ledger_id and l.voucher_id = v.id
            join accounting_period p on p.ledger_id = v.ledger_id and p.id = v.period_id
            where v.ledger_id = %s and l.account_id = %s and v.status = 'POSTED'
                and v.deleted_at is null and p.period_code <= '2026-12'), 0) net""",
        (ledger, accounts[profit]["id"], ledger, accounts[profit]["id"]))
    evidence["cache_baseline"] = rows(db, "select relname,n_live_tup,pg_total_relation_size(relid) bytes from pg_stat_user_tables where schemaname = current_schema() and relname like '%%checkpoint%%'")
    return evidence


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True)
    args = parser.parse_args()
    with psycopg.connect(host="127.0.0.1", port=5432, dbname="ai-accounting-test", user="postgres",
                         password=os.environ.get("REVIEW_TEST_DB_PASSWORD", "pzr123"),
                         autocommit=True, row_factory=dict_row) as connection:
        assert connection.info.dbname == "ai-accounting-test"
        result = run(connection)
        Path(args.output).write_text(json.dumps(result, indent=2, default=str), encoding="utf-8")
        print(json.dumps(result, indent=2, default=str))
