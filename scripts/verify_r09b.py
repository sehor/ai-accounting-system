"""R09-B: repeatable HTTP gold and SQL/latency baseline, dedicated fixture only.

uv run --with 'psycopg[binary]' --with requests scripts/verify_r09b.py --create --output r09b-baseline.json
Later runs reuse --fixture r09b-baseline.json; no service is launched by this script.
"""
import sys
sys.dont_write_bytecode = True
import argparse
import json
import math
import re
import time
import uuid
from collections import defaultdict
from datetime import datetime
from decimal import Decimal
import requests
from verify_r04 import check, checks, db_connect, ROOT, BASE, HEADERS
from verify_r09 import wait_ready
from profile_r09 import write_evidence

EVIDENCE = ROOT / 'docs/plans/execution-records/evidence'
SOURCE = ROOT / 'src/main/java/com/example/accounting/reporting/internal/persistence/JdbcReportingRepository.java'
SESSION = requests.Session()
SESSION.trust_env = False


def api(method, path, body=None, expected=200):
    response=SESSION.request(method,BASE+path,json=body,headers=HEADERS,timeout=60)
    assert response.status_code==expected,(path,response.status_code,response.text[:1000])
    return response.json() if 'json' in response.headers.get('Content-Type','') else response.content


def rebuild(db, lid):
    job = api('POST', f'/ledgers/{lid}/balance-rebuilds', {'reason': 'R09-B dedicated fixture initialization'}, 202)
    for _ in range(1200):
        result = api('GET', f"/ledgers/{lid}/balance-rebuilds/{job['id']}")
        if result['status'] == 'SUCCEEDED':
            wait_ready(db, lid)
            return
        assert result['status'] != 'FAILED', result
        time.sleep(.1)
    raise AssertionError('fixture rebuild timeout')


def create(db, size):
    ledger = api('POST', '/ledgers', {'name': 'R09B-pagination-' + str(uuid.uuid4()),
        'accountingStandardCode': 'SME', 'accountingStandardVersion': 'v1', 'baseCurrency': 'CNY',
        'startDate': '2026-01-01', 'approvalEnabled': False}, 201)
    lid = ledger['id']; root = '/ledgers/' + lid
    periods = api('GET', root + '/periods')
    accounts = [a for a in api('GET', root + '/accounts') if a['isLeaf'] and not a['cashFlowRequired']
                and not a['quantityEnabled'] and not a['dimensionRequirements']][:2]
    dtype = api('POST', root + '/dimension-types', {'code': 'R09B', 'name': 'R09B项目', 'required': False}, 201)
    values = [api('POST', root + f"/dimension-types/{dtype['id']}/values", {'code': c, 'name': c}, 201) for c in ['A','B','EMPTY']]
    for a in accounts:
        api('PATCH', root + '/accounts/' + a['id'], {'expectedVersion': a['version'],
            'dimensionRequirements': [{'dimensionTypeId': dtype['id'], 'required': False}]})
    def lines(amount, val, currency):
        return [{'accountId': a['id'], 'side': side, 'currency': currency, 'originalAmount': str(amount),
            'exchangeRate': '7' if currency == 'USD' else '1',
            'dimensions': [{'dimensionTypeId': dtype['id'], 'dimensionValueId': values[val]['id']}]} for a,side in zip(accounts,['DEBIT','CREDIT'])]
    api('PUT', root + '/opening-balances', {'lines': [dict(accountId=a['id'],periodId=periods[0]['id'],currency='CNY',
        debitOriginal='13' if i==0 else '0',creditOriginal='13' if i==1 else '0',exchangeRate='1',
        dimensions=[{'dimensionTypeId':dtype['id'],'dimensionValueId':values[0]['id']}]) for i,a in enumerate(accounts)]})
    api('POST', root + '/opening-balances:confirm')
    templates = []
    for n,(amount,val,currency) in enumerate([(10,0,'CNY'),(-3,1,'CNY'),(5,0,'USD'),(2,1,'USD')],1):
        templates.append(api('POST', root + '/vouchers', {'periodId': periods[0]['id'], 'voucherDate':'2026-01-15',
            'voucherType':'记','voucherNumber':str(n),'lines':lines(amount,val,currency)},201)['id'])
    # Fixture bulk rows copy validated accounts, combinations and dimensions. All writes guarded by new ledger ID.
    with db.transaction():
        db.execute('create temporary table r09b_seed(n int,v uuid,p uuid,d date,t uuid) on commit drop')
        db.execute('''insert into r09b_seed select n,gen_random_uuid(),p.id,p.start_date+14,
            (%s::uuid[])[1+(n%%4)] from generate_series(10,%s) n
            join (select id,start_date,row_number() over(order by period_code) rn from accounting_period where ledger_id=%s) p
            on p.rn=1+((n-10)%%12)''',(templates,size+9,lid))
        db.execute('''insert into voucher(id,ledger_id,period_id,voucher_date,voucher_type,voucher_number,status,
            created_by,updated_by,posted_by,posted_at,version)
            select s.v,v.ledger_id,s.p,s.d,'记',s.n::text,'POSTED',v.created_by,v.updated_by,v.posted_by,now(),1
            from r09b_seed s join voucher v on v.id=s.t where v.ledger_id=%s''',(lid,))
        db.execute('''insert into voucher_line(id,ledger_id,voucher_id,line_no,account_id,side,currency,
            original_amount,exchange_rate,base_amount,dimension_combination_id)
            select gen_random_uuid(),l.ledger_id,s.v,l.line_no,l.account_id,l.side,l.currency,
            l.original_amount,l.exchange_rate,l.base_amount,l.dimension_combination_id
            from r09b_seed s join voucher_line l on l.voucher_id=s.t where l.ledger_id=%s''',(lid,))
        db.execute('''insert into voucher_line_dimension(ledger_id,voucher_line_id,dimension_type_id,dimension_value_id)
            select l.ledger_id,l.id,m.dimension_type_id,m.dimension_value_id from r09b_seed s
            join voucher_line l on l.voucher_id=s.v join dimension_combination_member m
            on m.ledger_id=l.ledger_id and m.combination_id=l.dimension_combination_id where l.ledger_id=%s''',(lid,))
    rebuild(db,lid)
    for table in ['voucher','voucher_line','dimension_period_balance','dimension_combination_member']:
        db.execute('analyze ' + table)
    return {'ledgerId':lid,'accountId':accounts[0]['id'],'otherAccountId':accounts[1]['id'],
        'dimensionTypeId':dtype['id'],'values':[v['id'] for v in values],'templates':templates,'size':size}


def gold(db, f, query, numeric, include_balances=False):
    lid=f['ledgerId']; account=query['accountId']
    # Read facts independently; never use a projection/checkpoint to calculate expected cumulative amounts.
    rows=db.execute('''select v.id,v.voucher_number,v.voucher_date,l.line_no,l.id,l.dimension_combination_id,
        l.currency,l.side,l.original_amount,l.base_amount,p.period_code
        from voucher v join voucher_line l on l.ledger_id=v.ledger_id and l.voucher_id=v.id
        join accounting_period p on p.ledger_id=v.ledger_id and p.id=v.period_id
        where v.ledger_id=%s and l.account_id=%s and v.status='POSTED' and v.deleted_at is null''',(lid,account)).fetchall()
    members=defaultdict(set)
    for c,t,v in db.execute('select combination_id,dimension_type_id,dimension_value_id from dimension_combination_member where ledger_id=%s',(lid,)):
        members[c].add((str(t),str(v)))
    # Resolve pre-ID legacy lines independently through their dimension member sets.
    by_members={frozenset(v):k for k,v in members.items()}
    legacy=defaultdict(set)
    for line,t,v in db.execute('select voucher_line_id,dimension_type_id,dimension_value_id from voucher_line_dimension where ledger_id=%s',(lid,)):
        legacy[line].add((str(t),str(v)))
    rows=[tuple(list(r[:5])+[by_members.get(frozenset(legacy[r[4]]))]+list(r[6:])) if r[5] is None else r for r in rows]
    filters={(x['dimensionTypeId'],x['dimensionValueId']) for x in query.get('dimensionValues',[])}
    rows=[r for r in rows if (not query.get('currency') or r[6]==query['currency']) and filters<=members[r[5]]]
    rows.sort(key=lambda r:(r[2],int(r[1]) if numeric else r[1],r[1],r[3],r[4]))
    sums=defaultdict(lambda:[Decimal(0)]*4)
    openings=defaultdict(lambda:[Decimal(0)]*4)
    movements=defaultdict(lambda:[Decimal(0)]*4)
    for c,curr,od,oc,bd,bc in db.execute('''select dimension_combination_id,currency,debit_original,credit_original,
        debit_base,credit_base from opening_balance where ledger_id=%s and account_id=%s and confirmed''',(lid,account)):
        if (not query.get('currency') or curr==query['currency']) and filters<=members[c]:
            sums[(c,curr)]=[od,oc,bd,bc];openings[(c,curr)]=[od,oc,bd,bc]
    result=[]
    for r in rows:
        if r[10]>query['periodTo']:continue
        amounts=[Decimal(0)]*4; side=0 if r[7]=='DEBIT' else 1
        amounts[side]=r[8];amounts[side+2]=r[9]
        totals=sums[(r[5],r[6])]
        for i,v in enumerate(amounts):totals[i]+=v
        if r[10]>=query['periodFrom']:
            for i,v in enumerate(amounts):movements[(r[5],r[6])][i]+=v
            result.append((str(r[4]),amounts,list(totals)))
        else:
            for i,v in enumerate(amounts):openings[(r[5],r[6])][i]+=v
    balances={}
    for key in sums.keys() | openings.keys() | movements.keys():
        opening=openings[key];movement=movements[key];closing=sums[key]
        if any(opening+movement+closing):
            balances[(str(key[0]),key[1])]=[
                [opening[i],opening[i+1],movement[i],movement[i+1],closing[i],closing[i+1]] for i in (0,2)]
    return (result,balances) if include_balances else result


def verify(db,f,numeric):
    base={'accountId':f['accountId'],'periodFrom':'2026-01','periodTo':'2026-12','page':1,'pageSize':50}
    cases=[('first',{}),('deep',{'page':max(2,f['size']//100)}),('last',{'page':math.ceil((f['size']+4)/50)}),
        ('out of range',{'page':2147483647}),('currency',{'currency':'USD','page':2}),
        ('filter',{'dimensionValues':[{'dimensionTypeId':f['dimensionTypeId'],'dimensionValueId':f['values'][1]}]}),
        ('empty',{'dimensionValues':[{'dimensionTypeId':f['dimensionTypeId'],'dimensionValueId':f['values'][2]}]}),
        ('later opening',{'periodFrom':'2026-06','periodTo':'2026-08','page':2}),
        ('cross month page',{'pageSize':127,'page':16})]
    for label,overrides in cases:
        q=base|overrides; expected,balances=gold(db,f,q,numeric,True)
        response=api('POST',f"/ledgers/{f['ledgerId']}/books/dimension-ledger:query",q)
        start=(q['page']-1)*q['pageSize'];selected=expected[start:start+q['pageSize']]
        assert response['pagination']['totalItems']==len(expected),(label,response['pagination'],len(expected))
        actual=response['entries'];assert [r['lineId'] for r in actual]==[r[0] for r in selected],label
        for row,(_,amounts,totals) in zip(actual,selected):
            for field,value in zip(['originalDebit','originalCredit','baseDebit','baseCredit',
                'runningOriginalDebit','runningOriginalCredit','runningBaseDebit','runningBaseCredit'],amounts+totals):
                assert Decimal(str(row[field]))==value,(label,field,row[field],value)
        actual_balances={(r['combinationId'],r['currency']):[[Decimal(str(r[k][field])) for field in
            ['openingDebit','openingCredit','periodDebit','periodCredit','closingDebit','closingCredit']] for k in ['original','base']]
            for r in response['balances']}
        assert actual_balances==balances,(label,actual_balances,balances)
        check(label+' page IDs, eight amounts, twelve balance fields and exact total match facts',True)
    return base


def query_sql(f,page,size):
    source=SOURCE.read_text();method=source.split('public DimensionLedgerEntryPage dimensionLedgerEntries(')[1].split('private String dimensionFilterClause')[0]
    query=''.join(re.findall(r'"""(.*?)"""',method.split('jdbc.query(',1)[1].split('ResultSetExtractor',1)[0],re.S))
    optimized='page_keys as' in query
    if optimized:
        params=[f['ledgerId'],f['accountId'],'2026-01','2026-12',size,(page-1)*size]
    else:
        params=[f['ledgerId'],f['accountId'],'2026-01','2026-12',f['ledgerId'],f['accountId'],'2026-01',size,(page-1)*size,f['ledgerId']]
    return query.replace('?','%s'),params


def measure(db,f,base,samples):
    results=[]
    for label,page in [('first',1),('middle',max(2,f['size']//100)),('last',math.ceil((f['size']+4)/50))]:
        q=base|{'page':page}; path=f"/ledgers/{f['ledgerId']}/books/dimension-ledger:query"
        for _ in range(3):api('POST',path,q)
        times=[]
        for _ in range(samples):
            start=time.perf_counter();api('POST',path,q);times.append((time.perf_counter()-start)*1000)
        ordered=sorted(times)
        pct=lambda p:round(ordered[min(len(ordered)-1,math.ceil(len(ordered)*p)-1)],2)
        sql,params=query_sql(f,page,50)
        plan=db.execute('explain (analyze,buffers,format json) '+sql,params).fetchone()[0][0]
        result={'case':label,'page':page,'samplesMs':[round(x,2) for x in times],
            'p50Ms':pct(.5),'p95Ms':pct(.95),'p99Ms':pct(.99),'plan':plan}
        results.append(result)
        print(label,'p50/p95/p99',result['p50Ms'],result['p95Ms'],result['p99Ms'],'SQL',plan['Execution Time'],flush=True)
        assert result['p95Ms']<=400 and result['p99Ms']<=750,result
        assert plan['Plan'].get('Temp Written Blocks',0)==0,plan['Plan']
    return results


def main():
    p=argparse.ArgumentParser();p.add_argument('--create',action='store_true');p.add_argument('--size',type=int,default=24000)
    p.add_argument('--fixture',default='r09b-baseline.json');p.add_argument('--output',required=True)
    p.add_argument('--numeric',action='store_true');p.add_argument('--samples',type=int,default=20)
    args=p.parse_args()
    with db_connect() as db:
        f=create(db,args.size) if args.create else json.loads((EVIDENCE/args.fixture).read_text())['fixture']
        assert db.execute('select name from ledger where id=%s',(f['ledgerId'],)).fetchone()[0].startswith('R09B-pagination-')
        # Save fixture immediately so interrupted measurements can resume without creating another ledger.
        if args.create:(EVIDENCE/args.output).write_text(json.dumps({'fixture':f},indent=2)+'\n')
        wait_ready(db,f['ledgerId']);base=verify(db,f,args.numeric)
        results=measure(db,f,base,args.samples)
        evidence={'time':datetime.now().isoformat(),'fixture':f,'numericOrder':args.numeric,'checks':checks,
            'results':results,'method':'3 warmups, sequential HTTP, exact SQL EXPLAIN ANALYZE BUFFERS; local fixture, not production SLA'}
        write_evidence(EVIDENCE/args.output,evidence)


if __name__=='__main__':main()
