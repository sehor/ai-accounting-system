"""Late audit failure must roll back account, dimensions and ledger version as one use case."""
import sys
sys.dont_write_bytecode=True
import json
import uuid
from verify_r09b import api,SESSION,EVIDENCE
from verify_r04 import db_connect,BASE,HEADERS


def main():
    lid=api('POST','/ledgers',{'name':'R11D-atomicity-'+str(uuid.uuid4()),'accountingStandardCode':'SME',
        'accountingStandardVersion':'v1','baseCurrency':'CNY','startDate':'2026-01-01','approvalEnabled':False},201)['id']
    root='/ledgers/'+lid
    with db_connect() as db:
        assert db.execute('select name from ledger where id=%s',(lid,)).fetchone()[0].startswith('R11D-atomicity-')
        parent=next(a for a in api('GET',root+'/accounts') if a['isLeaf'] and a['parentId'] is None
            and not a['cashFlowRequired'] and not a['quantityEnabled'] and not a['dimensionRequirements'])
        def body(suffix):
            return {'code':parent['code']+suffix,'name':'R11D atomic account','category':parent['category'],
                'normalBalance':parent['normalBalance'],'parentId':parent['id'],'cashFlowRequired':False,'quantityEnabled':False}
        child=api('POST',root+'/accounts',body('01'),201)
        dimension=api('POST',root+'/dimension-types',{'code':'R11DFAULT','name':'R11D atomic dimension'},201)
        requirements=[{'dimensionTypeId':dimension['id'],'required':True}]
        def facts():
            return {'accounts':db.execute('select to_jsonb(a) from ledger_account a where ledger_id=%s order by code',(lid,)).fetchall(),
                'dimensions':db.execute('select account_id,dimension_type_id,required from ledger_account_dimension where ledger_id=%s order by account_id,dimension_type_id',(lid,)).fetchall(),
                'ledger':db.execute('select version,updated_at from ledger where id=%s',(lid,)).fetchone(),
                'audits':db.execute('select count(*) from audit_revision where ledger_id=%s',(lid,)).fetchone()[0]}
        results=[]
        for action,method,path,payload in [
            ('UPDATE','PATCH',root+'/accounts/'+child['id'],{'expectedVersion':child['version'],'name':'must roll back','dimensionRequirements':requirements}),
            ('CREATE','POST',root+'/accounts',body('02')|{'dimensionRequirements':requirements})]:
            before=facts(); marker='r11d_'+uuid.uuid4().hex
            db.execute(f"create function {marker}() returns trigger language plpgsql as $$ begin raise exception 'R11D dedicated audit failure'; end $$")
            try:
                db.execute(f"create trigger {marker} before insert on audit_revision for each row when (NEW.ledger_id='{lid}'::uuid and NEW.aggregate_type='ACCOUNT' and NEW.action='{action}') execute function {marker}()")
                try:
                    response=SESSION.request(method,BASE+path,json=payload,headers=HEADERS,timeout=60)
                    assert response.status_code==500,(action,response.status_code,response.text[:500])
                    assert facts()==before,action+' failed audit left partial account/dimension/version/audit changes'
                    results.append({'action':action,'status':500,'allFactsExactlyUnchanged':True})
                finally:
                    db.execute(f'drop trigger if exists {marker} on audit_revision')
            finally:
                db.execute(f'drop function if exists {marker}()')
        (EVIDENCE/'r11d-atomicity.json').write_text(json.dumps({'ledgerId':lid,'checks':results,'count':len(results),'injectionCleaned':True},indent=2)+'\n')
        print('2 late-audit-failure atomic rollback checks passed',flush=True)


if __name__=='__main__':main()
