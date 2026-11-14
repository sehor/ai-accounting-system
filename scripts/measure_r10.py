"""R10 ordinary cache growth/invalidation baseline, newly owned fixture only."""
import sys
sys.dont_write_bytecode=True
import argparse
import json
import math
import time
import uuid
from datetime import datetime
from verify_r09b import api, create, EVIDENCE
from verify_r04 import db_connect
from verify_r09 import wait_ready


def main():
    p=argparse.ArgumentParser();p.add_argument('--fixture');p.add_argument('--output',default='r10-baseline.json')
    p.add_argument('--budget',action='store_true');args=p.parse_args()
    with db_connect() as db:
        if args.fixture:
            f=json.loads((EVIDENCE/args.fixture).read_text())['fixture']
        else:
            f=create(db,1200)
            changed=db.execute("update ledger set name=%s where id=%s and name like 'R09B-pagination-%%'",
                ('R10-checkpoint-'+str(uuid.uuid4()),f['ledgerId'])).rowcount
            assert changed==1
        lid=f['ledgerId'];root='/ledgers/'+lid
        assert db.execute('select name from ledger where id=%s',(lid,)).fetchone()[0].startswith('R10-checkpoint-')
        (EVIDENCE/args.output).write_text(json.dumps({'fixture':f},indent=2)+'\n')
        def query(start,end,account=None):
            return api('GET',root+'/books/sub-ledger?accountId='+(account or f['accountId'])+
                f'&periodFrom=2026-{start:02}&periodTo=2026-{end:02}&pageSize=5')
        def stats():
            return dict(zip(['states','rows','estimatedRowBytes','dirtyStates'],db.execute('''select
                (select count(*) from sub_ledger_checkpoint_state where ledger_id=%s),
                count(*),coalesce(sum(pg_column_size(c)),0),
                (select count(*) from sub_ledger_checkpoint_state where ledger_id=%s and dirty)
                from sub_ledger_checkpoint c where ledger_id=%s''',(lid,lid,lid)).fetchone()))
        before=stats();cold=[];hot=[]
        for start in range(1,13):
            for end in range(start,13):
                began=time.perf_counter();query(start,end);cold.append((time.perf_counter()-began)*1000)
                began=time.perf_counter();query(start,end);hot.append((time.perf_counter()-began)*1000)
            print('ranges through month',start,'states/rows',stats()['states'],stats()['rows'],flush=True)
        grown=stats()
        # An unrelated account/range is warmed before editing a January voucher on the original pair.
        empty=next(str(r[0]) for r in db.execute('''select id from ledger_account a where ledger_id=%s
            and not exists(select 1 from voucher_line l where l.ledger_id=a.ledger_id and l.account_id=a.id)
            and not exists(select 1 from ledger_account c where c.ledger_id=a.ledger_id and c.parent_id=a.id)''',(lid,)))
        query(1,12,empty)
        old=api('GET',root+'/vouchers/'+f['templates'][0])
        lines=[{k:l[k] for k in ['accountId','side','currency','originalAmount','exchangeRate']}|
            {'dimensions':[{k:d[k] for k in ['dimensionTypeId','dimensionValueId']} for d in l['dimensions']]} for l in old['lines']]
        for l in lines:l['originalAmount']='11'
        api('PUT',root+'/vouchers/'+old['id'],{'expectedVersion':old['version'],'periodId':old['periodId'],
            'voucherDate':old['voucherDate'],'voucherType':'记','voucherNumber':old['voucherNumber'],'lines':lines})
        wait_ready(db,lid)
        dirty=[{'accountId':str(a),'periodFrom':p,'periodTo':q} for a,p,q in db.execute('''select account_id,period_from,period_to
            from sub_ledger_checkpoint_state where ledger_id=%s and dirty order by account_id,period_from,period_to''',(lid,))]
        began=time.perf_counter();query(1,12);rebuild_ms=(time.perf_counter()-began)*1000
        def distribution(values):
            ordered=sorted(values)
            return {f'p{p}Ms':round(ordered[min(len(ordered)-1,math.ceil(len(ordered)*p/100)-1)],2) for p in [50,95,99]}
        result={'time':datetime.now().isoformat(),'fixture':f,'before':before,'after78Ranges':grown,
            'cold':distribution(cold),'hot':distribution(hot),'rebuildMs':round(rebuild_ms,2),
            'dirtyAfterJanuaryEdit':dirty,'unrelatedEmptyAccount':empty,
            'coldSamplesMs':[round(x,2) for x in cold],'hotSamplesMs':[round(x,2) for x in hot],
            'notes':'78 different intervals and immediate repeat reads, one account, 12 months. Row bytes via pg_column_size exclude index/page overhead.'}
        for start in range(1,13):
            for end in range(start,13):query(start,end)
        current=api('GET',root+'/vouchers/'+old['id'])
        api('PUT',root+'/vouchers/'+old['id'],{'expectedVersion':current['version'],'periodId':current['periodId'],
            'voucherDate':current['voucherDate'],'voucherType':'记','voucherNumber':current['voucherNumber'],
            'summary':'R10 summary-only invalidation','lines':[
                {k:l[k] for k in ['accountId','side','currency','originalAmount','exchangeRate']}|
                {'dimensions':[{k:d[k] for k in ['dimensionTypeId','dimensionValueId']} for d in l['dimensions']]}
                for l in current['lines']]})
        wait_ready(db,lid)
        result['summaryEditDirtyStates']=[{'accountId':str(a),'periodFrom':p,'periodTo':q} for a,p,q in db.execute('''select account_id,period_from,period_to
            from sub_ledger_checkpoint_state where ledger_id=%s and dirty order by account_id,period_from,period_to''',(lid,))]
        if args.budget:
            budget={'statesAtMost32':grown['states']<=32,'rowsAtMost100000':grown['rows']<=100000,
                'coldP95AtMost100ms':result['cold']['p95Ms']<=100,'hotP95AtMost20ms':result['hot']['p95Ms']<=20,
                'coldP99AtMost400ms':result['cold']['p99Ms']<=400,'hotP99AtMost400ms':result['hot']['p99Ms']<=400,
                'rebuildAtMost150ms':result['rebuildMs']<=150}
            result['budget']={'checks':budget,'passed':all(budget.values()),'scope':'local fixture only, not a production SLA'}
        (EVIDENCE/args.output).write_text(json.dumps(result,indent=2)+'\n')
        print(json.dumps({k:v for k,v in result.items() if k not in ['fixture','dirtyAfterJanuaryEdit','coldSamplesMs','hotSamplesMs','summaryEditDirtyStates']}),flush=True)
        if args.budget:assert result['budget']['passed'],result['budget']


if __name__=='__main__':main()
