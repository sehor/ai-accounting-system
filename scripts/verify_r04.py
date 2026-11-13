"""R04 HTTP/DB acceptance against the one running 8080 backend.

Run: uv run --with 'psycopg[binary]' --with requests scripts/verify_r04.py
Creates only new R04 fixture ledgers. Never starts a JVM or modifies existing ledgers.
"""
import base64
import concurrent.futures
import hashlib
import io
import json
import os
import uuid
import zipfile
from datetime import datetime
from pathlib import Path

import psycopg
import requests
from psycopg.types.json import Jsonb

ROOT = Path(__file__).resolve().parents[1]
BASE = "http://127.0.0.1:8080/v1"
HEADERS = {"X-User-Name": "admin"}
checks = []


def api(method, path, body=None, expected=200, headers=None, **kwargs):
    response = requests.request(method, BASE + path, json=body, headers=headers or HEADERS, timeout=60, **kwargs)
    assert response.status_code == expected, (method, path, response.status_code, response.text[:1000])
    return response.json() if "json" in response.headers.get("Content-Type", "") else response.content


def check(name, condition):
    assert condition, name
    checks.append(name)
    print("PASS", name, flush=True)


def db_connect():
    config = {}
    for line in (ROOT / ".env").read_text(encoding="utf-8-sig").splitlines():
        if "=" in line and not line.lstrip().startswith("#"):
            key, value = line.split("=", 1)
            config[key.strip()] = value.strip().strip('"').strip("'")
    config.update(os.environ)
    url = config.get("DB_URL", "jdbc:postgresql://localhost:5432/ai-accounting").removeprefix("jdbc:")
    return psycopg.connect(url, user=config.get("DB_USERNAME", "postgres"), password=config.get("DB_PASSWORD", "pzr123"), autocommit=True)


def main():
    ledger = api("POST", "/ledgers", {"name": "R04-acceptance-" + str(uuid.uuid4()), "accountingStandardCode": "SME",
        "accountingStandardVersion": "v1", "baseCurrency": "CNY", "startDate": "2026-01-01", "approvalEnabled": False}, 201)
    lid = ledger["id"]
    root = f"/ledgers/{lid}"
    with db_connect() as db:
        assert db.execute("select name from ledger where id=%s", (lid,)).fetchone()[0].startswith("R04-acceptance-")
        accounts = {a["code"]: a for a in api("GET", root + "/accounts")}
        debit = next(a for a in accounts.values() if a["isLeaf"] and a["normalBalance"] == "DEBIT" and not a["cashFlowRequired"] and not a["quantityEnabled"] and not a["dimensionRequirements"])
        credit = next(a for a in accounts.values() if a["isLeaf"] and a["normalBalance"] == "CREDIT" and not a["cashFlowRequired"] and not a["quantityEnabled"] and not a["dimensionRequirements"])

        def upload(date=None, extract=True):
            # Distinct valid tiny PNG fixtures; direct extraction seeding avoids an external paid provider.
            data = base64.b64decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jZ1cAAAAASUVORK5CYII=") + uuid.uuid4().bytes
            doc = api("POST", root + "/documents", expected=201, files={"file": ("R04.png", data, "image/png")})
            if extract:
                content = {"totalAmount": "12.34", "currency": "CNY", "exchangeRate": "1"}
                if date is not None: content["documentDate"] = date
                db.execute("""insert into document_extraction (id, ledger_id, document_id, provider, provider_version,
                    structured_result, input_hash, output_hash) values (%s,%s,%s,'r04-fixture','v1',%s,%s,%s)""",
                    (str(uuid.uuid4()), lid, doc["id"], Jsonb(content), hashlib.sha256(data).hexdigest(), hashlib.sha256(json.dumps(content).encode()).hexdigest()))
            return doc["id"]

        def draft_path(doc): return root + f"/documents/{doc}/voucher-draft"
        def create(doc): return api("POST", root + f"/documents/{doc}:create-voucher-draft")
        def save(doc, draft, date="2026-01-15", amount="12.34", account_id=None):
            return api("PUT", draft_path(doc), {"expectedVersion": draft["version"], "content": {"voucherDate": date,
                "summary": "R04 reviewed", "lines": [
                    {"accountId": account_id or debit["id"], "side": "DEBIT", "currency": "CNY", "originalAmount": amount, "exchangeRate": "1"},
                    {"accountId": credit["id"], "side": "CREDIT", "currency": "CNY", "originalAmount": "12.34", "exchangeRate": "1"}]}})

        doc = upload()
        before = db.execute("select count(*) from voucher where ledger_id=%s", (lid,)).fetchone()[0]
        draft = create(doc)
        check("incomplete extraction persists DRAFT without date or accounts", draft["status"] == "DRAFT" and draft["content"]["voucherDate"] is None and all(l["accountId"] is None for l in draft["content"]["lines"]))
        check("draft creation leaves voucher facts unchanged", before == 0 and db.execute("select count(*) from voucher where ledger_id=%s", (lid,)).fetchone()[0] == 0)
        check("draft creates no projection event", db.execute("select count(*) from balance_projection_event where ledger_id=%s", (lid,)).fetchone()[0] == 0)
        for table in ("account_period_balance", "dimension_period_balance"):
            total = db.execute("select coalesce(sum(period_debit_base + period_credit_base + closing_debit_base + closing_credit_base),0) from " + table + " where ledger_id=%s", (lid,)).fetchone()[0]
            check(table + " remains zero before confirmation", total == 0)
        check("retry returns same draft", create(doc)["id"] == draft["id"])
        err = api("POST", draft_path(doc) + ":confirm", {"expectedVersion": draft["version"]}, 422)
        check("incomplete draft cannot post", err["code"] == "DOCUMENT_DRAFT_INCOMPLETE")
        saved = save(doc, draft, date="2025-12-15")
        err = api("POST", draft_path(doc) + ":confirm", {"expectedVersion": saved["version"]}, 422)
        check("date outside open periods rejected without fallback", err["code"] == "DOCUMENT_DRAFT_PERIOD_INVALID")
        saved = save(doc, saved, amount="13")
        api("POST", draft_path(doc) + ":confirm", {"expectedVersion": saved["version"]}, 422)
        check("failed validation rolls back voucher and draft link", db.execute("select count(*) from voucher where ledger_id=%s", (lid,)).fetchone()[0] == 0 and api("GET", draft_path(doc))["voucherId"] is None)
        api("PUT", draft_path(doc), {"expectedVersion": 0, "content": saved["content"]}, 409)
        check("stale edits rejected", True)
        saved = save(doc, saved)
        api("POST", draft_path(doc) + ":confirm", {"expectedVersion": saved["version"] - 1}, 409)
        check("stale confirmation rejected before posting", True)
        with concurrent.futures.ThreadPoolExecutor(max_workers=6) as pool:
            confirmed = list(pool.map(lambda _: api("POST", draft_path(doc) + ":confirm", {"expectedVersion": saved["version"]}), range(6)))
        voucher = confirmed[0]
        check("six concurrent confirmations create one posted voucher", len({v["id"] for v in confirmed}) == 1 and voucher["status"] == "POSTED" and db.execute("select count(*) from voucher where ledger_id=%s", (lid,)).fetchone()[0] == 1)
        check("business date and source preserved", voucher["voucherDate"] == "2026-01-15" and voucher["sourceType"] == "DOCUMENT" and voucher["sourceId"] == doc)
        totals = db.execute("""select sum(case when side='DEBIT' then base_amount else 0 end),
            sum(case when side='CREDIT' then base_amount else 0 end) from voucher_line where ledger_id=%s""", (lid,)).fetchone()
        check("posted facts debit and credit both 12.34", str(totals[0]) == str(totals[1]) and float(totals[0]) == 12.34)
        api("PUT", draft_path(doc), {"expectedVersion": saved["version"] + 1, "content": saved["content"]}, 409)
        check("confirmed draft cannot be overwritten", True)

        dated_doc = upload("2026-02-14")
        dated = create(dated_doc)
        check("business date extracted without period substitution", dated["content"]["voucherDate"] == "2026-02-14")
        undated_doc = upload("not-a-date")
        check("invalid date retained as pending", create(undated_doc)["content"]["voucherDate"] is None)
        no_extract_doc = upload(extract=False)
        api("POST", root + f"/documents/{no_extract_doc}:create-voucher-draft", expected=422)
        check("no extraction cannot create accounting draft", True)

        # Another actor must reuse the document-level draft, not create an actor-specific duplicate.
        actor_id = str(uuid.uuid4())
        db.execute("insert into app_user (id,issuer,subject,display_name,user_type) values (%s,'local',%s,%s,'AGENT')",
            (actor_id, actor_id, "R04-agent-" + actor_id))
        actor_headers = {"X-User-Id": actor_id}
        actor = api("GET", "/me", headers=actor_headers)
        api("POST", root + "/members", {"userId": actor["id"], "role": "AGENT"}, 201)
        agent_draft = api("POST", root + f"/documents/{doc}:create-voucher-draft", headers=actor_headers)
        check("different actor reuses same draft", agent_draft["id"] == draft["id"])
        api("POST", draft_path(dated_doc) + ":confirm", {"expectedVersion": dated["version"]}, 403, headers=actor_headers)
        check("agent cannot confirm and post", True)

        # Simulate an old actor-scoped linkage using an existing fixture voucher only.
        legacy_doc = upload()
        owner = db.execute("select created_by from document where id=%s", (legacy_doc,)).fetchone()[0]
        db.execute("insert into voucher_idempotency (ledger_id,actor_id,idempotency_key,request_hash,voucher_id) values (%s,%s,%s,'legacy-fixture',%s)",
            (lid, owner, "document-extraction:" + legacy_doc, voucher["id"]))
        err = api("POST", root + f"/documents/{legacy_doc}:create-voucher-draft", expected=409, headers=actor_headers)
        check("legacy document linkage blocks duplicate across actors", err["code"] == "DOCUMENT_LEGACY_VOUCHER_REVIEW_REQUIRED")

        period = next(p for p in api("GET", root + "/periods") if p["periodCode"] == "2026-01")
        ordinary = api("POST", root + "/vouchers", {"periodId": period["id"], "voucherDate": "2026-01-20",
            "voucherType": "记", "summary": "R04 ordinary save regression", "lines": saved["content"]["lines"]}, 201)
        check("ordinary voucher save still posts immediately", ordinary["status"] == "POSTED" and ordinary["sourceType"] is None)

        saved_dated = save(dated_doc, dated, date="2026-02-14")
        archive = api("GET", root + "/backup")
        with zipfile.ZipFile(io.BytesIO(archive)) as zipped:
            manifest = json.loads(zipped.read("manifest.json"))
        check("backup v7 includes drafts", manifest["version"] == 7)
        restored = api("POST", "/ledger-restores", expected=201, files={"file": ("r04.aibackup", archive, "application/zip")}, data={"name": "R04-restored-" + str(uuid.uuid4())})
        restored_lid = restored["id"]
        restored_drafts = [api("GET", f"/ledgers/{restored_lid}/documents/{row[0]}/voucher-draft")
            for row in db.execute("select document_id from document_voucher_draft where ledger_id=%s and voucher_id is null", (restored_lid,)).fetchall()]
        rd = next(d for d in restored_drafts if d["content"]["voucherDate"] == "2026-02-14")
        restored_doc = rd["documentId"]
        new_account_ids = {a["id"] for a in api("GET", f"/ledgers/{restored_lid}/accounts")}
        check("restore remaps draft and account IDs", rd["id"] != saved_dated["id"] and all(l["accountId"] in new_account_ids for l in rd["content"]["lines"]))
        posted_link = db.execute("""select d.document_id, v.source_id, d.voucher_id, v.id from document_voucher_draft d
            join voucher v on v.ledger_id=d.ledger_id and v.id=d.voucher_id where d.ledger_id=%s""", (restored_lid,)).fetchone()
        check("restore preserves confirmed source ownership", posted_link[0] == posted_link[1] and posted_link[2] == posted_link[3])
        rv = api("POST", f"/ledgers/{restored_lid}/documents/{restored_doc}/voucher-draft:confirm", {"expectedVersion": rd["version"]})
        check("restored incomplete draft can finish posting once", rv["status"] == "POSTED" and rv["sourceId"] == restored_doc)

        def rewrite_archive(mutate, version=7):
            with zipfile.ZipFile(io.BytesIO(archive)) as zipped:
                entries = {name: zipped.read(name) for name in zipped.namelist()}
            data = json.loads(entries["data.json"])
            mutate(data["tables"])
            entries["data.json"] = json.dumps(data).encode()
            rewritten_manifest = json.loads(entries["manifest.json"])
            rewritten_manifest["version"] = version
            rewritten_manifest["dataSha256"] = hashlib.sha256(entries["data.json"]).hexdigest()
            entries["manifest.json"] = json.dumps(rewritten_manifest).encode()
            output = io.BytesIO()
            with zipfile.ZipFile(output, "w") as zipped:
                for name, data_bytes in entries.items(): zipped.writestr(name, data_bytes)
            return output.getvalue()

        def corrupt_source(tables):
            target = next(d for d in tables["document_voucher_draft"] if d["voucher_id"])
            target["document_id"] = dated_doc
        bad_archive = rewrite_archive(corrupt_source)
        api("POST", "/ledger-restores", expected=422, files={"file": ("r04-invalid.aibackup", bad_archive, "application/zip")}, data={"name": "R04-invalid-source"})
        check("corrupt draft provenance rejected on restore", True)
        def downgrade_without_new_sources(tables):
            tables.pop("document_voucher_draft")
            for v in tables["voucher"]:
                if v.get("source_type") == "DOCUMENT": v["source_type"] = v["source_id"] = None
        legacy_archive = rewrite_archive(downgrade_without_new_sources, version=6)
        legacy = api("POST", "/ledger-restores", expected=201, files={"file": ("r04-v6.aibackup", legacy_archive, "application/zip")}, data={"name": "R04-legacy-v6-" + str(uuid.uuid4())})
        check("v6 table-set compatibility retained", db.execute("select count(*) from document_voucher_draft where ledger_id=%s", (legacy["id"],)).fetchone()[0] == 0)
        result = {"time": datetime.now().isoformat(), "backend": BASE, "fixtureLedgerId": lid, "restoredLedgerId": restored_lid,
            "legacyRestoredLedgerId": legacy["id"], "fixtureAgentId": actor_id,
            "voucherId": voucher["id"], "checks": checks, "count": len(checks)}
        (ROOT / "docs/plans/execution-records/evidence/r04-http.json").write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(json.dumps(result, ensure_ascii=False), flush=True)


if __name__ == "__main__":
    main()
