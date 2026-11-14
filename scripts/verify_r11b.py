"""Freeze formula lifecycle HTTP and DB semantics on fresh dedicated fixtures."""
import sys
sys.dont_write_bytecode = True
import argparse
import copy
import gzip
import hashlib
import json
import re
import uuid
from concurrent.futures import ThreadPoolExecutor
from verify_r09b import SESSION, EVIDENCE, api
from verify_r04 import db_connect, BASE, HEADERS


def main():
    p = argparse.ArgumentParser()
    p.add_argument('--baseline', action='store_true')
    p.add_argument('--output', default='r11b-http-after')
    args = p.parse_args()
    cases = []
    # Normalize only generated identities and timestamps, retaining every business field.
    identities = {}
    def normalize(value):
        if isinstance(value, dict):
            return {k: ('<time>' if k in ('createdAt', 'updatedAt', 'timestamp') else normalize(v))
                    for k, v in value.items() if k != 'traceId'}
        if isinstance(value, list):
            return [normalize(v) for v in value]
        if isinstance(value, str):
            value = identities.get(value, value)
            return re.sub(r'(/ledgers/)[0-9a-f-]{36}(?=/)', r'\1<ledger>', value)
        return value

    with db_connect() as db:
        for standard, version in [('SME', 'v1'), ('CAS', '2006-18')]:
            ledger = api('POST', '/ledgers', {'name': 'R11B-lifecycle-' + str(uuid.uuid4()),
                'accountingStandardCode': standard, 'accountingStandardVersion': version,
                'baseCurrency': 'CNY', 'startDate': '2026-01-01', 'approvalEnabled': False}, 201)
            lid = ledger['id']
            assert db.execute('select name from ledger where id=%s', (lid,)).fetchone()[0].startswith('R11B-lifecycle-')
            identities[lid] = '<ledger>'
            for aid, code in db.execute('select id,code from ledger_account where ledger_id=%s', (lid,)):
                identities[str(aid)] = '<account:' + code + '>'
            root = '/ledgers/' + lid + '/report-formulas/'
            def call(name, method, suffix, body=None, status=200):
                if suffix.endswith(':publish'):
                    body = {'acknowledgeWarnings': False, **body}
                response = SESSION.request(method, BASE + root + suffix, json=body, headers=HEADERS, timeout=60)
                assert response.status_code == status, (name, response.status_code, response.text[:800])
                data = response.json() if response.content else None
                cases.append({'case': standard + ' ' + name, 'status': status, 'body': normalize(data)})
                return data
            def state(name):
                snapshots = db.execute('select code,formula_json,published_version from report_formula_snapshot where ledger_id=%s order by code', (lid,)).fetchall()
                revisions = db.execute('''select s.code,r.state,r.definition_json,r.base_published_version,
                    r.draft_version,r.published_version,r.source,r.rollback_of_version,
                    r.last_previewed_draft_version,r.preview_has_warnings
                    from report_formula_revision r join report_formula_snapshot s on s.id=r.formula_id
                    where s.ledger_id=%s order by s.code,r.state,r.published_version''', (lid,)).fetchall()
                audits = db.execute("select action,before_data,after_data from audit_revision where ledger_id=%s and aggregate_type='REPORT_FORMULA' order by created_at,id", (lid,)).fetchall()
                refs = db.execute('''select s.code,r.published_version,a.code from report_formula_account_reference ref
                    join report_formula_revision r on r.id=ref.revision_id
                    join report_formula_snapshot s on s.id=r.formula_id join ledger_account a on a.id=ref.account_id
                    where ref.ledger_id=%s order by s.code,r.published_version,a.code''', (lid,)).fetchall()
                cases.append({'case': standard + ' DB ' + name, 'body': normalize(json.loads(json.dumps(
                    {'snapshots': snapshots, 'revisions': revisions, 'audits': audits, 'references': refs}, default=str)))})
                return cases[-1]['body']
            c = 'BALANCE_SHEET'
            w = call('workspace', 'GET', c)
            call('missing draft', 'DELETE', c + '/draft', status=404)
            call('invalid code', 'GET', 'INVALID', status=404)
            call('new draft', 'POST', c + '/draft')
            call('unique draft', 'POST', c + '/draft', status=409)
            call('publish requires preview', 'POST', c + ':publish',
                 {'expectedPublishedVersion': 1, 'expectedDraftVersion': 1}, 409)
            if standard == 'SME':
                line = w['publishedDefinition']['groups'][0]['lines'][1]
                edited = {'expectedDraftVersion': 1, 'lines': [{'lineKey': line['key'],
                    'name': 'R11B edited', 'expression': copy.deepcopy(line['expression'])}]}
                # Add a concrete reference, exercising publication indexing.
                aid = str(db.execute("select id from ledger_account where ledger_id=%s and code='1001'", (lid,)).fetchone()[0])
                edited['lines'][0]['expression']['accounts'] = [{'type': 'ACCOUNT_ID', 'value': aid}]
            else:
                edited = {'expectedDraftVersion': 1, 'rules': copy.deepcopy(w['publishedDefinition']['rules'])}
            call('save draft', 'PUT', c + '/draft', edited)
            call('stale draft', 'PUT', c + '/draft', edited, 409)
            call('stale preview', 'POST', c + '/draft:preview', {'expectedDraftVersion': 1, 'periodCode': '2026-01'}, 409)
            call('preview', 'POST', c + '/draft:preview', {'expectedDraftVersion': 2, 'periodCode': '2026-01'})
            before_failure = state('preview')
            # Scoped failure at the last write proves all earlier publication writes roll back.
            trigger = 'r11b_' + uuid.uuid4().hex
            db.execute(f"create function {trigger}() returns trigger language plpgsql as $$ begin raise exception 'R11B dedicated fixture audit failure'; end $$")
            try:
                db.execute(f"create trigger {trigger} before insert on audit_revision for each row when (NEW.ledger_id = '{lid}'::uuid and NEW.action = 'PUBLISH') execute function {trigger}()")
                try:
                    call('audit failure', 'POST', c + ':publish', {'expectedPublishedVersion': 1, 'expectedDraftVersion': 2, 'acknowledgeWarnings': True}, 500)
                    assert state('failed publication unchanged') == before_failure
                finally:
                    db.execute(f'drop trigger if exists {trigger} on audit_revision')
            finally:
                db.execute(f'drop function if exists {trigger}()')
            db.execute('''update report_formula_revision set preview_has_warnings=true where formula_id in
                (select id from report_formula_snapshot where ledger_id=%s and code=%s) and state='DRAFT' ''', (lid,c))
            call('warning acknowledgement required', 'POST', c + ':publish', {'expectedPublishedVersion': 1, 'expectedDraftVersion': 2}, 422)
            call('stale publish', 'POST', c + ':publish', {'expectedPublishedVersion': 0, 'expectedDraftVersion': 2}, 409)
            call('publish', 'POST', c + ':publish', {'expectedPublishedVersion': 1, 'expectedDraftVersion': 2, 'acknowledgeWarnings': True})
            call('published workspace', 'GET', c)
            call('history', 'GET', c + '/versions?page=1&pageSize=1')
            call('history invalid pagination', 'GET', c + '/versions?page=0', status=400)
            call('version', 'GET', c + '/versions/2')
            call('version missing', 'GET', c + '/versions/99', status=404)
            call('new second draft', 'POST', c + '/draft')
            call('rollback with draft', 'POST', c + '/versions/1:rollback', {'expectedPublishedVersion': 2}, 409)
            call('reset draft', 'POST', c + '/draft:reset', {'expectedDraftVersion': 1})
            call('reset stale', 'POST', c + '/draft:reset', {'expectedDraftVersion': 1}, 409)
            call('discard', 'DELETE', c + '/draft')
            call('rollback', 'POST', c + '/versions/1:rollback', {'expectedPublishedVersion': 2})
            call('stale rollback', 'POST', c + '/versions/1:rollback', {'expectedPublishedVersion': 2}, 409)
            call('rollback missing history', 'POST', c + '/versions/99:rollback', {'expectedPublishedVersion': 3}, 404)
            call('final workspace', 'GET', c)
            state('final')
            call('concurrent draft', 'POST', c + '/draft')
            call('concurrent preview', 'POST', c + '/draft:preview', {'expectedDraftVersion': 1, 'periodCode': '2026-01'})
            def publish_concurrently():
                r = SESSION.post(BASE + root + c + ':publish', headers=HEADERS,
                    json={'expectedPublishedVersion': 3, 'expectedDraftVersion': 1, 'acknowledgeWarnings': True}, timeout=60)
                return {'status': r.status_code, 'body': normalize(r.json())}
            with ThreadPoolExecutor(max_workers=2) as pool:
                results = sorted(pool.map(lambda _: publish_concurrently(), range(2)), key=lambda r: r['status'])
            assert [r['status'] for r in results] == [200,409], results
            cases.append({'case': standard + ' concurrent publish', 'body': results})
            state('after concurrent publish')
    baseline = EVIDENCE / 'r11b-http-before.full.json.gz'
    if not args.baseline:
        before = json.loads(gzip.decompress(baseline.read_bytes()))
        before = normalize(before)
        if cases != before:
            mismatches = [a['case'] for a,b in zip(cases,before) if a != b]
            raise AssertionError(('HTTP/DB lifecycle semantics changed', mismatches))
    name = 'r11b-http-before' if args.baseline else args.output
    (EVIDENCE / (name + '.full.json.gz')).write_bytes(gzip.compress(json.dumps(cases, ensure_ascii=False).encode(), mtime=0))
    summary = {'count': len(cases), 'matchesBefore': not args.baseline, 'cases': [
        {'case': c['case'], 'status': c.get('status'), 'sha256': hashlib.sha256(json.dumps(c['body'], sort_keys=True).encode()).hexdigest()} for c in cases]}
    (EVIDENCE / (name + '.json')).write_text(json.dumps(summary, indent=2) + '\n')
    print(len(cases), 'HTTP/DB checks', 'baseline recorded' if args.baseline else 'match baseline', flush=True)


if __name__ == '__main__':
    main()
