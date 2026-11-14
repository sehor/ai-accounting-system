"""Period status/finalization and a multi-month append must roll back on the final audit failure."""
import sys
sys.dont_write_bytecode=True
import json
import uuid
from verify_r09b import api,SESSION,EVIDENCE
from verify_r04 import db_connect,BASE,HEADERS
from verify_r09 import wait_ready


def main():
    lid=api('POST','/ledgers',{'name':'R11E-atomicity-'+str(uuid.uuid4()),'accountingStandardCode':'SME',
        'accountingStandardVersion':'v1','baseCurrency':'CNY','startDate':'2026-01-01','approvalEnabled':False},201)['id']
    root='/ledgers/'+lid
    with db_connect() as db:
        assert db.execute('select name from ledger where id=%s',(lid,)).fetchone()[0].startswith('R11E-atomicity-')
        periods=api('GET',root+'/periods');first=periods[0]
        eligible=[a for a in api('GET',root+'/accounts') if a['isLeaf'] and not a['cashFlowRequired']
                  and not a['quantityEnabled'] and not a['dimensionRequirements']]
        debit=next(a for a in eligible if a['normalBalance']=='DEBIT')
        credit=next(a for a in eligible if a['normalBalance']=='CREDIT')
        api('POST',root+'/vouchers',{'periodId':first['id'],'voucherDate':first['startDate'],'voucherType':'记','voucherNumber':'1',
            'lines':[{'accountId':a['id'],'side':side,'currency':'CNY','originalAmount':'7','exchangeRate':'1'}
                     for a,side in [(debit,'DEBIT'),(credit,'CREDIT')]]},201)
        wait_ready(db,lid)
        def facts():
            return {'periods':db.execute('select to_jsonb(p) from accounting_period p where ledger_id=%s order by period_code',(lid,)).fetchall(),
                'ordinary':db.execute('select to_jsonb(b) from account_period_balance b where ledger_id=%s order by period_id,account_id',(lid,)).fetchall(),
                'dimensions':db.execute('select to_jsonb(b) from dimension_period_balance b where ledger_id=%s order by to_jsonb(b)::text',(lid,)).fetchall(),
                'projection':db.execute('select to_jsonb(s) from balance_projection_state s where ledger_id=%s order by period_id',(lid,)).fetchall(),
                'audits':db.execute('select count(*) from period_action_audit where ledger_id=%s',(lid,)).fetchone()[0]}
        target=str(int(periods[-1]['periodCode'][:4])+1)+'-02';results=[]
        for action,path,payload in [('CLOSE',root+'/periods/'+first['id']+':close',{'reason':'R11E fault'}),
                                    ('APPEND',root+'/periods:extend',{'targetMonth':target})]:
            before=facts();marker='r11e_'+uuid.uuid4().hex
            # For APPEND, reject the last month only after earlier months and carry-forwards have been written.
            predicate="true" if action=='CLOSE' else f"(select period_code from accounting_period where id=NEW.period_id) = '{target}'"
            db.execute(f"create function {marker}() returns trigger language plpgsql as $$ begin if {predicate} then raise exception 'R11E dedicated audit failure'; end if; return NEW; end $$")
            try:
                db.execute(f"create trigger {marker} before insert on period_action_audit for each row when (NEW.ledger_id='{lid}'::uuid and NEW.action='{action}') execute function {marker}()")
                try:
                    r=SESSION.post(BASE+path,headers=HEADERS,json=payload,timeout=60)
                    assert r.status_code==500,(action,r.status_code,r.text[:500])
                    assert facts()==before,action+' left partial period/projection/carry-forward/audit state'
                    results.append({'action':action,'allFactsExactlyUnchanged':True,'status':500})
                finally:db.execute(f'drop trigger if exists {marker} on period_action_audit')
            finally:db.execute(f'drop function if exists {marker}()')
        (EVIDENCE/'r11e-atomicity.json').write_text(json.dumps({'ledgerId':lid,'checks':results,'count':len(results),'injectionCleaned':True},indent=2)+'\n')
        print('2 period late-audit-failure atomic rollback checks passed',flush=True)


if __name__=='__main__':main()
