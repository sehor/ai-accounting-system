"""Record/compare reporting HTTP behavior across R11-A; full bodies stay gzip-only."""
import sys
sys.dont_write_bytecode=True
import argparse
import gzip
import hashlib
import json
import uuid
from datetime import datetime
from verify_r09b import api,create,EVIDENCE,SESSION
from verify_r04 import db_connect,BASE,HEADERS


def main():
    p=argparse.ArgumentParser();p.add_argument('--baseline',action='store_true')
    p.add_argument('--output',default='r11a-http-after');args=p.parse_args()
    before_path=EVIDENCE/'r11a-http-before.full.json.gz'
    with db_connect() as db:
        if args.baseline:
            f=create(db,120);lid=f['ledgerId']
            assert db.execute("update ledger set name=%s where id=%s and name like 'R09B-pagination-%%'",
                ('R11A-read-contracts-'+str(uuid.uuid4()),lid)).rowcount==1
        else:
            before=json.loads(gzip.decompress(before_path.read_bytes()));f=before['fixture'];lid=f['ledgerId']
        assert db.execute('select name from ledger where id=%s',(lid,)).fetchone()[0].startswith('R11A-read-contracts-')
        root='/ledgers/'+lid;cases=[]
        def read(name,path,method='GET',body=None,expected=200):
            response=SESSION.request(method,BASE+root+path,json=body,headers=HEADERS,timeout=60)
            assert response.status_code==expected,(name,response.status_code,response.text[:500])
            payload=response.json()
            if expected>=400:payload={k:v for k,v in payload.items() if k not in ['traceId','timestamp']}
            cases.append({'case':name,'status':response.status_code,'body':payload,
                'cacheControl':response.headers.get('Cache-Control'),'balanceSource':response.headers.get('X-Balance-Source')})
        for enabled in [False,True]:
            api('PATCH',root,{'cashFlowCheckEnabled':enabled})
            prefix='enabled' if enabled else 'disabled'
            for report in ['balance-sheet','income-statement']:
                read(prefix+' dynamic '+report,'/reports/'+report+'?periodFrom=2026-01&periodTo=2026-02')
                read(prefix+' statutory '+report,'/reports/statutory/'+report+'?periodCode=2026-02')
            for source in ['FORMULA','VOUCHER']:
                read(prefix+' cash flow '+source,'/reports/statutory/cash-flow?periodCode=2026-02&cashFlowSource='+source)
            read(prefix+' invalid cash flow source','/reports/statutory/cash-flow?periodCode=2026-02&cashFlowSource=INVALID',expected=422)
        for code in ['BALANCE_SHEET','INCOME_STATEMENT','CASH_FLOW']:
            read('published '+code,'/report-formulas/'+code)
        cash=db.execute("""select id from ledger_account a where ledger_id=%s and standard_account_key='ASSET.CASH'
            and not exists(select 1 from ledger_account c where c.ledger_id=a.ledger_id and c.parent_id=a.id) limit 1""",(lid,)).fetchone()[0]
        cash_ids={str(r[0]) for r in db.execute("""select id from ledger_account where ledger_id=%s
            and standard_account_key in ('ASSET.CASH','ASSET.BANK_DEPOSIT','ASSET.OTHER_MONETARY_FUNDS')""",(lid,))}
        counter=next(a['id'] for a in api('GET',root+'/accounts') if a['isLeaf'] and not a['cashFlowRequired']
            and not a['quantityEnabled'] and not a['dimensionRequirements'] and a['id'] not in cash_ids)
        period=db.execute("select id from accounting_period where ledger_id=%s and period_code='2026-01'",(lid,)).fetchone()[0]
        read('enabled voucher missing classification','/vouchers','POST',{'periodId':str(period),'voucherDate':'2026-01-15',
            'voucherType':'记','voucherNumber':'900000','lines':[{'accountId':a,'side':s,'currency':'CNY',
                'originalAmount':'1','exchangeRate':'1'} for a,s in [(str(cash),'DEBIT'),(counter,'CREDIT')]]},422)
        result={'time':datetime.now().isoformat(),'fixture':f,'cases':cases,'count':len(cases)}
        if not args.baseline:
            assert cases==before['cases'],'HTTP response or public error semantics changed'
            result['matchesBefore']=True
        output='r11a-http-before' if args.baseline else args.output
        (EVIDENCE/(output+'.full.json.gz')).write_bytes(gzip.compress(json.dumps(result,separators=(',',':')).encode(),mtime=0))
        summary={k:v for k,v in result.items() if k!='cases'}
        summary['cases']=[{k:v for k,v in c.items() if k!='body'}|
            {'bodySha256':hashlib.sha256(json.dumps(c['body'],sort_keys=True,separators=(',',':')).encode()).hexdigest()} for c in cases]
        (EVIDENCE/(output+'.json')).write_text(json.dumps(summary,indent=2)+'\n')
        print('HTTP cases',len(cases),'baseline recorded' if args.baseline else 'all exactly match baseline',flush=True)


if __name__=='__main__':main()
