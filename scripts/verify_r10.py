"""R10 HTTP facts, scoped invalidation, eviction and lock-safety acceptance."""
import sys
sys.dont_write_bytecode=True
import json
import argparse
import uuid
import time
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime
from decimal import Decimal
from verify_r09b import api,create,EVIDENCE
from verify_r04 import db_connect,check,checks
from verify_r09 import wait_ready


def main():
    parser=argparse.ArgumentParser();parser.add_argument('--output',default='r10-correctness.json');args=parser.parse_args()
    with db_connect() as db:
        f=create(db,1200);lid=f['ledgerId'];root='/ledgers/'+lid
        assert db.execute("update ledger set name=%s where id=%s and name like 'R09B-pagination-%%'",
            ('R10-acceptance-'+str(uuid.uuid4()),lid)).rowcount==1
        path=EVIDENCE/args.output;path.write_text(json.dumps({'fixture':f},indent=2)+'\n')
        def query(start=1,end=12,account=None,page=1,size=17):
            return api('GET',root+'/books/sub-ledger?accountId='+(account or f['accountId'])+
                f'&periodFrom=2026-{start:02}&periodTo=2026-{end:02}&page={page}&pageSize={size}')
        def gold(start=1,end=12,account=None,page=1,size=17):
            account=account or f['accountId'];scope={account}
            while True:
                expanded=scope|{str(a) for a,p in db.execute('select id,parent_id from ledger_account where ledger_id=%s',(lid,)) if str(p) in scope}
                if expanded==scope:break
                scope=expanded
            normal=db.execute('select normal_balance from ledger_account where ledger_id=%s and id=%s',(lid,account)).fetchone()[0]
            sign=1 if normal=='DEBIT' else -1
            balance=sum((d-c for d,c in db.execute('''select debit_base,credit_base from opening_balance
                where ledger_id=%s and account_id=any(%s::uuid[]) and confirmed''',(lid,list(scope)))),Decimal(0))
            rows=db.execute('''select v.id,v.voucher_number,v.voucher_date,l.line_no,l.id,l.account_id,l.side,l.base_amount,
                coalesce(l.summary,v.summary,''),p.period_code from voucher v join voucher_line l
                on l.ledger_id=v.ledger_id and l.voucher_id=v.id join accounting_period p on p.ledger_id=v.ledger_id and p.id=v.period_id
                where v.ledger_id=%s and l.account_id=any(%s::uuid[]) and v.status='POSTED' and v.deleted_at is null''',(lid,list(scope))).fetchall()
            rows.sort(key=lambda r:(r[2],int(r[1]),r[1],r[3],r[4]))
            selected=[];debit=credit=Decimal(0)
            for r in rows:
                if r[9]<f'2026-{start:02}':balance+=r[7] if r[6]=='DEBIT' else -r[7]
            opening=balance
            for r in rows:
                if not f'2026-{start:02}'<=r[9]<=f'2026-{end:02}':continue
                d=r[7] if r[6]=='DEBIT' else Decimal(0);c=r[7] if r[6]=='CREDIT' else Decimal(0)
                debit+=d;credit+=c;balance+=d-c
                selected.append((str(r[0]),r[1],str(r[2]),str(r[5]),r[8],d,c,normal,sign*balance))
            got=query(start,end,account,page,size);offset=(page-1)*size
            actual=[(r['voucherId'],r['voucherNumber'],r['voucherDate'],r['postingAccountId'],r['summary'],
                Decimal(str(r['debit'])),Decimal(str(r['credit'])),r['direction'],Decimal(str(r['balance']))) for r in got['data']]
            assert actual==selected[offset:offset+size],(start,end,account,page,actual[:2],selected[offset:offset+2])
            assert got['pagination']['totalItems']==len(selected)
            assert [Decimal(str(got[k])) for k in ['openingBalance','periodDebit','periodCredit','endingBalance']]==[sign*opening,debit,credit,sign*balance]
            return got
        for start,end,page in [(1,12,1),(1,12,7),(1,12,71),(1,12,2147483647),(6,8,2),(2,2,1)]:gold(start,end,page=page)
        check('ordinary page order, totals, opening and running balances match independent facts',True)
        template=api('GET',root+'/vouchers/'+f['templates'][0])
        def lines(v):
            return [{k:l[k] for k in ['accountId','side','currency','originalAmount','exchangeRate']}|
                {'dimensions':[{k:d[k] for k in ['dimensionTypeId','dimensionValueId']} for d in l['dimensions']]} for l in v['lines']]
        huge=api('POST',root+'/vouchers',{'periodId':template['periodId'],'voucherDate':template['voucherDate'],
            'voucherType':'记','voucherNumber':'9'*64,'lines':lines(template)},201)
        wait_ready(db,lid);gold();gold(page=71);gold(1,1,page=7)
        assert any(r['voucherNumber']=='9'*64 for r in query(1,1,page=1,size=500)['data'])
        check('numeric 1/2/10 and 64 digit voucher numbers fit cache and page ordering',True)
        empty=next(str(a) for a in db.execute('''select a.id from ledger_account a where ledger_id=%s
            and not exists(select 1 from voucher_line l where l.ledger_id=a.ledger_id and l.account_id=a.id)
            and not exists(select 1 from ledger_account c where c.ledger_id=a.ledger_id and c.parent_id=a.id)''',(lid,)) for a in [a[0]])
        scopes=[(1,1,f['accountId']),(2,2,f['accountId']),(6,8,f['accountId']),(1,12,f['accountId']),
            (1,1,f['otherAccountId']),(1,12,empty)]
        def warm():
            for s,e,a in scopes:gold(s,e,a)
            return {(str(a),p,q):ref for a,p,q,ref in db.execute('select account_id,period_from,period_to,refreshed_at from sub_ledger_checkpoint_state where ledger_id=%s',(lid,))}
        def assert_scope(label, prior):
            rows=db.execute('select account_id,period_from,period_to,dirty,refreshed_at from sub_ledger_checkpoint_state where ledger_id=%s',(lid,)).fetchall()
            for a,p,q,dirty,ref in rows:
                key=(str(a),p,q)
                affected=str(a) in [f['accountId'],f['otherAccountId']] and p<='2026-01'<=q
                assert dirty==affected,(label,key,dirty,affected)
                if not affected:assert ref==prior[key]
            for s,e,a in scopes:gold(s,e,a)
            after={(str(a),p,q):ref for a,p,q,ref in db.execute('select account_id,period_from,period_to,refreshed_at from sub_ledger_checkpoint_state where ledger_id=%s',(lid,))}
            for key,value in prior.items():
                if key[0]==empty or key[1]>'2026-01':assert after[key]==value,(label,'unrelated rebuilt',key)
            check(label+' invalidates only matching accounts/months; future openings update without cache rebuild',True)
        prior=warm();new_lines=lines(template)
        for l in new_lines:l['originalAmount']='12.3456'
        changed=api('PUT',root+'/vouchers/'+template['id'],{'expectedVersion':template['version'],'periodId':template['periodId'],
            'voucherDate':template['voucherDate'],'voucherType':'记','voucherNumber':template['voucherNumber'],'lines':new_lines})
        wait_ready(db,lid);assert_scope('historical amount replacement',prior)
        prior=warm()
        changed=api('PUT',root+'/vouchers/'+template['id'],{'expectedVersion':changed['version'],'periodId':template['periodId'],
            'voucherDate':template['voucherDate'],'voucherType':'记','voucherNumber':template['voucherNumber'],
            'summary':'R10 updated summary','lines':lines(changed)})
        wait_ready(db,lid);assert_scope('summary edit',prior)
        prior=warm();api('DELETE',root+'/vouchers/'+template['id'],{'expectedVersion':changed['version']},204)
        wait_ready(db,lid);assert_scope('historical deletion',prior)
        # Hold an expired state exactly as a reader/builder does. Another query's evictor must skip it.
        gold(2,2);db.execute("update sub_ledger_checkpoint_state set last_accessed_at=now()-interval '2 days' where ledger_id=%s and account_id=%s and period_from='2026-02' and period_to='2026-02'",(lid,f['accountId']))
        with db_connect() as holder, holder.transaction():
            holder.execute("select 1 from sub_ledger_checkpoint_state where ledger_id=%s and account_id=%s and period_from='2026-02' and period_to='2026-02' for update",(lid,f['accountId']))
            gold()
            assert db.execute("select count(*) from sub_ledger_checkpoint_state where ledger_id=%s and account_id=%s and period_from='2026-02' and period_to='2026-02'",(lid,f['accountId'])).fetchone()[0]==1
        check('expired state held by another reader/builder is skipped without blocking',True)
        gold();assert db.execute("select count(*) from sub_ledger_checkpoint_state where ledger_id=%s and account_id=%s and period_from='2026-02' and period_to='2026-02'",(lid,f['accountId'])).fetchone()[0]==0
        gold(2,2);check('expired unlocked state is removed and subsequent query rebuilds exact facts',True)
        for start in range(1,13):
            for end in range(start,13):query(start,end)
        states,rows=db.execute('''select (select count(*) from sub_ledger_checkpoint_state where ledger_id=%s),count(*)
            from sub_ledger_checkpoint where ledger_id=%s''',(lid,lid)).fetchone()
        assert states<=32 and rows<=100000,(states,rows)
        gold();check('78 intervals stay within state/row budget and evicted interval recovers',True)
        with ThreadPoolExecutor(max_workers=2) as pool:
            with db_connect() as gate, gate.transaction():
                gate.execute("select pg_advisory_xact_lock(hashtextextended('sub-ledger-cache:' || %s::text, 0))",(lid,))
                pending=[pool.submit(query,m,m,f['otherAccountId']) for m in [2,3]]
                for _ in range(300):
                    blocked=db.execute("""select count(*) from pg_stat_activity where datname=current_database()
                        and application_name='PostgreSQL JDBC Driver' and query like 'select pg_advisory_xact_lock%%'
                        and cardinality(pg_blocking_pids(pid))>0""").fetchone()[0]
                    if blocked>=2:break
                    time.sleep(.01)
                assert blocked>=2,'concurrent builders did not reach prune serialization gate'
            for p in pending:p.result(timeout=30)
        concurrent_states=db.execute('select count(*) from sub_ledger_checkpoint_state where ledger_id=%s',(lid,)).fetchone()[0]
        assert concurrent_states<=32,concurrent_states
        for m in [2,3]:gold(m,m,f['otherAccountId'])
        check('two concurrently created ranges serialize pruning and finish within capacity',True)
        # Inject an oversized derived cache, keeping its first page untouched. The two
        # waiting UPSERTs must survive the first reader deleting this state at commit.
        ordinary=gold(1,1);query(1,1)
        with db.transaction():
            db.execute('''insert into sub_ledger_checkpoint(ledger_id,account_id,period_from,period_to,row_ordinal,
                voucher_id,voucher_number,voucher_date,posting_account_id,line_no,line_id,summary,debit,credit,cumulative_debit,cumulative_credit)
                select c.ledger_id,c.account_id,c.period_from,c.period_to,1000+n,c.voucher_id,'R10S'||n,c.voucher_date,
                    c.posting_account_id,1,gen_random_uuid(),'synthetic derived cache capacity fixture',1,0,1,0
                from (select * from sub_ledger_checkpoint where ledger_id=%s and account_id=%s
                    and period_from='2026-01' and period_to='2026-01' limit 1) c cross join generate_series(1,100001) n''',(lid,f['accountId']))
            oversized=db.execute("select count(*) from sub_ledger_checkpoint where ledger_id=%s and account_id=%s and period_from='2026-01' and period_to='2026-01'",(lid,f['accountId'])).fetchone()[0]
            db.execute("update sub_ledger_checkpoint_state set total_items=%s where ledger_id=%s and account_id=%s and period_from='2026-01' and period_to='2026-01'",(oversized,lid,f['accountId']))
        with ThreadPoolExecutor(max_workers=2) as pool:
            with db_connect() as gate, gate.transaction():
                gate.execute("select 1 from sub_ledger_checkpoint_state where ledger_id=%s and account_id=%s and period_from='2026-01' and period_to='2026-01' for update",(lid,f['accountId']))
                pending=[pool.submit(query,1,1) for _ in range(2)]
                for _ in range(300):
                    blocked=db.execute("""select count(*) from pg_stat_activity where datname=current_database()
                        and application_name='PostgreSQL JDBC Driver' and query like 'insert into sub_ledger_checkpoint_state%%'
                        and cardinality(pg_blocking_pids(pid))>0""").fetchone()[0]
                    if blocked>=2:break
                    time.sleep(.01)
                assert blocked>=2,'two readers did not reach state gate'
            answers=[p.result(timeout=30) for p in pending]
        assert sorted(r['pagination']['totalItems'] for r in answers)==sorted([ordinary['pagination']['totalItems'],oversized])
        assert all(r['data']==ordinary['data'] for r in answers)
        gold(1,1)
        check('oversized cache is not retained; a waiting reader atomically recreates it and returns exact facts',True)
        base=next(a for a in api('GET',root+'/accounts') if a['isLeaf'] and a.get('parentId') is None
            and not a['cashFlowRequired'] and not a['quantityEnabled'] and not a['dimensionRequirements']
            and a['id'] not in [f['accountId'],f['otherAccountId']])
        # Sibling parents share the immutable standard-account mapping, so an
        # empty child can legally move between them after its posting is deleted.
        roots=[api('POST',root+'/accounts',{'code':base['code']+suffix,'name':'R10 parent '+suffix,
            'category':base['category'],'normalBalance':base['normalBalance'],'parentId':base['id'],
            'cashFlowRequired':False,'quantityEnabled':False},201) for suffix in ['01','02']]
        child=api('POST',root+'/accounts',{'code':roots[0]['code']+'01','name':'R10 child',
            'category':roots[0]['category'],'normalBalance':roots[0]['normalBalance'],'parentId':roots[0]['id'],
            'cashFlowRequired':False,'quantityEnabled':False},201)
        child_voucher=api('POST',root+'/vouchers',{'periodId':template['periodId'],'voucherDate':template['voucherDate'],
            'voucherType':'记','voucherNumber':'900000','lines':[{'accountId':a,'side':s,'currency':'CNY',
                'originalAmount':'7','exchangeRate':'1'} for a,s in [(child['id'],'DEBIT'),(f['otherAccountId'],'CREDIT')]]},201)
        wait_ready(db,lid)
        for r in roots:gold(account=r['id'])
        child=api('GET',root+'/accounts/'+child['id'])
        api('PATCH',root+'/accounts/'+child['id'],{'expectedVersion':child['version'],
            'code':roots[1]['code']+'01','parentId':roots[1]['id']},409)
        # Both API and database protect posted core attributes. Delete the fixture
        # posting normally, then exercise only the supported empty-account move.
        api('DELETE',root+'/vouchers/'+child_voucher['id'],{'expectedVersion':child_voucher['version']},204)
        wait_ready(db,lid)
        for r in roots:gold(account=r['id'])
        child=api('GET',root+'/accounts/'+child['id'])
        api('PATCH',root+'/accounts/'+child['id'],{'expectedVersion':child['version'],
            'code':roots[1]['code']+'01','parentId':roots[1]['id']})
        for r in roots:
            assert db.execute("select dirty from sub_ledger_checkpoint_state where ledger_id=%s and account_id=%s and period_from='2026-01' and period_to='2026-12'",(lid,r['id'])).fetchone()[0]
        api('POST',root+'/vouchers',{'periodId':template['periodId'],'voucherDate':template['voucherDate'],
            'voucherType':'记','voucherNumber':'900001','lines':[{'accountId':a,'side':s,'currency':'CNY',
                'originalAmount':'9','exchangeRate':'1'} for a,s in [(child['id'],'DEBIT'),(f['otherAccountId'],'CREDIT')]]},201)
        wait_ready(db,lid)
        for r in roots:gold(account=r['id'])
        check('parent ledgers follow descendants; reparenting invalidates old and new ancestor caches',True)
        final_states,final_rows=db.execute('''select (select count(*) from sub_ledger_checkpoint_state where ledger_id=%s),count(*)
            from sub_ledger_checkpoint where ledger_id=%s''',(lid,lid)).fetchone()
        assert final_states<=32 and final_rows<=100000,(final_states,final_rows)
        result={'time':datetime.now().isoformat(),'fixture':f,'checks':checks,'count':len(checks),'states':states,'rows':rows,
            'finalStates':final_states,'finalRows':final_rows,'oversizedFixtureCacheRows':oversized,
            'twoReaderTotals':[r['pagination']['totalItems'] for r in answers],'afterConcurrentBuildersStates':concurrent_states}
        path.write_text(json.dumps(result,indent=2)+'\n');print(json.dumps(result),flush=True)


if __name__=='__main__':main()
