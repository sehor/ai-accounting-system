"""Dedicated account port/error-boundary HTTP and DB regression on existing 8080."""
import sys
sys.dont_write_bytecode = True
import argparse
import gzip
import hashlib
import json
import re
import uuid
from verify_r09b import api, SESSION, EVIDENCE
from verify_r04 import db_connect, BASE, HEADERS


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--baseline', action='store_true')
    parser.add_argument('--output', default='r11c-http-after')
    args = parser.parse_args()
    ledger = api('POST', '/ledgers', {'name': 'R11C-account-port-' + str(uuid.uuid4()),
        'accountingStandardCode': 'SME', 'accountingStandardVersion': 'v1', 'baseCurrency': 'CNY',
        'startDate': '2026-01-01', 'approvalEnabled': False}, 201)
    lid = ledger['id']; root = '/ledgers/' + lid
    cases = []; ids = {lid: '<ledger>'}
    def norm(value):
        if isinstance(value, dict):
            return {k: '<time>' if k in ('createdAt','updatedAt','timestamp') else norm(v)
                    for k,v in value.items() if k != 'traceId'}
        if isinstance(value, (list,tuple)):
            return [norm(v) for v in value]
        if isinstance(value,str):
            value = ids.get(value,value)
            value = re.sub(r'(/ledgers/)[0-9a-f-]{36}(?=/)', r'\1<ledger>', value)
            return re.sub(r'(/accounts/)[0-9a-f-]{36}', r'\1<account>', value)
        return value
    def call(name, method, path, body=None, status=200):
        r = SESSION.request(method, BASE+root+path, headers=HEADERS, json=body, timeout=60)
        assert r.status_code == status, (name,r.status_code,r.text[:800])
        value = r.json() if r.content else None
        cases.append({'case':name, 'status':status, 'body':norm(value)})
        return value
    with db_connect() as db:
        assert db.execute('select name from ledger where id=%s',(lid,)).fetchone()[0].startswith('R11C-account-port-')
        accounts = api('GET', root+'/accounts')
        for a in accounts: ids[a['id']] = '<template:'+a['code']+'>'
        roots = [a for a in accounts if a['isLeaf'] and a['parentId'] is None and a['category']=='CURRENT_ASSET'
                 and a['normalBalance']=='DEBIT' and not a['cashFlowRequired'] and not a['quantityEnabled'] and not a['dimensionRequirements']]
        base = roots[0]
        other = next(a for a in roots if a['standardAccountKey'] != base['standardAccountKey'])
        def create(parent,suffix,label):
            result = api('POST',root+'/accounts', {'code':parent['code']+suffix, 'name':label,
                'parentId':parent['id'],'category':parent['category'],'normalBalance':parent['normalBalance'],
                'cashFlowRequired':False,'quantityEnabled':False},201)
            ids[result['id']] = '<'+label+'>'
            return result
        p1 = create(base,'01','parent1'); p2 = create(base,'02','parent2'); child = create(p1,'01','child')
        childpath = '/accounts/'+child['id']
        def fact():
            return {'account': db.execute('select code,parent_id,standard_account_key,version from ledger_account where id=%s',(child['id'],)).fetchone(),
                    'ledgerVersion':db.execute('select version from ledger where id=%s',(lid,)).fetchone()[0],
                    'auditCount':db.execute('select count(*) from audit_revision where ledger_id=%s',(lid,)).fetchone()[0]}
        before = fact()
        call('cross mapping move', 'PATCH', childpath, {'expectedVersion':child['version'],
            'parentId':other['id'], 'code':other['code']+'01'}, 500 if args.baseline else 409)
        if not args.baseline:
            assert cases[-1]['body']['code'] == 'ACCOUNT_PARENT_MAPPING_MISMATCH'
            assert cases[-1]['body']['retryable'] is False
        assert fact() == before, 'failed update changed account, ledger version or audit'
        cases.append({'case':'failed mapping move unchanged', 'status':None, 'body':True})
        call('account after rejection','GET',childpath)
        moved = call('same mapping move','PATCH',childpath, {'expectedVersion':child['version'], 'parentId':p2['id'], 'code':p2['code']+'01'})
        call('stale account version','PATCH',childpath, {'expectedVersion':child['version'], 'name':'stale'},409)
        renamed = call('rename','PATCH',childpath, {'expectedVersion':moved['version'], 'name':'renamed'})
        call('lookup by search','GET','/accounts/search?query=renamed')
        call('delete','DELETE',childpath+'?expectedVersion='+str(renamed['version']), status=204)
        call('deleted account','GET',childpath,status=404)
        cases.append({'case':'deleted account absent in DB','status':None,'body':fact()['account'] is None})
        assert cases[-1]['body']
    path = EVIDENCE/'r11c-http-before.full.json.gz'
    if not args.baseline:
        before = norm(json.loads(gzip.decompress(path.read_bytes())))
        assert cases[1:] == before[1:], [a['case'] for a,b in zip(cases[1:],before[1:]) if a != b]
    name = 'r11c-http-before' if args.baseline else args.output
    (EVIDENCE/(name+'.full.json.gz')).write_bytes(gzip.compress(json.dumps(cases,default=str).encode(),mtime=0))
    (EVIDENCE/(name+'.json')).write_text(json.dumps({'ledgerId':lid,'count':len(cases),'compatibilityMatchesBefore':not args.baseline,
        'expectedChange':'cross mapping move 500 -> 409 ACCOUNT_PARENT_MAPPING_MISMATCH',
        'cases':[{'case':c['case'],'status':c['status'],'sha256':hashlib.sha256(json.dumps(c['body'],sort_keys=True).encode()).hexdigest()} for c in cases]},indent=2)+'\n')
    print(len(cases),'account checks passed',flush=True)


if __name__ == '__main__':
    main()
