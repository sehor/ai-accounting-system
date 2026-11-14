"""Account-command extraction: HTTP, authorization and audit/DB equivalence on a fresh fixture."""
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
from verify_r09 import wait_ready


def main():
    p = argparse.ArgumentParser()
    p.add_argument('--baseline', action='store_true')
    p.add_argument('--output', default='r11d-http-after')
    args = p.parse_args()
    ledger = api('POST', '/ledgers', {'name':'R11D-account-commands-'+str(uuid.uuid4()),
        'accountingStandardCode':'SME','accountingStandardVersion':'v1','baseCurrency':'CNY',
        'startDate':'2026-01-01','approvalEnabled':False},201)
    lid=ledger['id']; root='/ledgers/'+lid; ids={lid:'<ledger>'}; cases=[]
    def norm(v):
        if isinstance(v,dict):
            return {k:'<time>' if k in ('createdAt','updatedAt','timestamp') else norm(x) for k,x in v.items() if k!='traceId'}
        if isinstance(v,(list,tuple)):return [norm(x) for x in v]
        if isinstance(v,str):
            return re.sub(r'(/(?:ledgers|accounts)/)[0-9a-f-]{36}',r'\1<id>',ids.get(v,v))
        return v
    def call(name,method,path,body=None,status=200,headers=None,identity=None):
        r=SESSION.request(method,BASE+root+path,json=body,headers=headers or HEADERS,timeout=60)
        assert r.status_code==status,(name,r.status_code,r.text[:700])
        value=r.json() if r.content else None
        if identity and value is not None:ids[value['id']]='<'+identity+'>'
        cases.append({'case':name,'status':status,'body':norm(value)})
        return value
    with db_connect() as db:
        assert db.execute('select name from ledger where id=%s',(lid,)).fetchone()[0].startswith('R11D-account-commands-')
        for aid,code in db.execute('select id,code from ledger_account where ledger_id=%s',(lid,)):ids[str(aid)]='<template:'+code+'>'
        roles={}
        for role in ['EDITOR','VIEWER','REVIEWER','AGENT']:
            uid=str(uuid.uuid4()); ids[uid]='<actor:'+role+'>'
            db.execute("insert into app_user(id,issuer,subject,display_name) values (%s,'local',%s,%s)",(uid,uid,'R11D-'+uid))
            api('POST',root+'/members',{'userId':uid,'role':role},201)
            roles[role]={'X-User-Id':uid}
        def state(name):
            rows=db.execute('''select code,name,category,normal_balance,status,standard_account_key,
                parent_id,level,version,cash_flow_required,quantity_enabled,unit_name
                from ledger_account where ledger_id=%s and not is_template order by code''',(lid,)).fetchall()
            audits=db.execute("""select action,before_data,after_data from audit_revision where ledger_id=%s
                and aggregate_type='ACCOUNT' and aggregate_id not in
                (select id from ledger_account where ledger_id=%s and is_template) order by created_at,id""",(lid,lid)).fetchall()
            body=norm(json.loads(json.dumps({'accounts':rows,'audits':audits},default=str)))
            cases.append({'case':'DB '+name,'status':None,'body':body})
            return body
        call('initial code rule','GET','/account-code-rule')
        call('change rule before child','PUT','/account-code-rule',{'level2Width':3,'level3Width':2,'level4Width':2})
        call('restore rule before child','PUT','/account-code-rule',{'level2Width':2,'level3Width':2,'level4Width':2})
        call('invalid code rule','PUT','/account-code-rule',{'level2Width':0,'level3Width':2,'level4Width':2},422)
        accounts=api('GET',root+'/accounts')
        base=next(a for a in accounts if a['isLeaf'] and a['parentId'] is None and not a['cashFlowRequired']
            and not a['quantityEnabled'] and not a['dimensionRequirements'] and a['normalBalance']=='DEBIT')
        def request(parent,code=None,name='R11D account',**extra):
            return {'code':code or parent['code']+'01','name':name,'category':parent['category'],
                'normalBalance':parent['normalBalance'],'parentId':parent['id'],
                'cashFlowRequired':False,'quantityEnabled':False,**extra}
        bad=request(base,name='bad-name')
        call('invalid name','POST','/accounts',bad,422)
        call('quantity requires unit','POST','/accounts',request(base,quantityEnabled=True),422)
        call('invalid dimension','POST','/accounts',request(base,dimensionRequirements=[{'dimensionTypeId':str(uuid.uuid4()),'required':True}]),422)
        call('invalid cashflow control','POST','/accounts',request(base,defaultCashFlowItemId=str(uuid.uuid4())),422)
        for role,headers in roles.items():
            if role=='EDITOR':continue
            call(role+' cannot create','POST','/accounts',request(base),403,headers)
            call(role+' cannot change rule','PUT','/account-code-rule',{'level2Width':2,'level3Width':2,'level4Width':2},403,headers)
        parent=call('editor creates parent','POST','/accounts',request(base),201,roles['EDITOR'],'parent')
        call('duplicate code','POST','/accounts',request(base),409)
        call('rule locked by child','PUT','/account-code-rule',{'level2Width':3,'level3Width':2,'level4Width':2},409)
        path='/accounts/'+parent['id']
        call('next child code','GET',path+'/next-child-code')
        disabled=call('disable parent','PATCH',path,{'expectedVersion':parent['version'],'status':'INACTIVE'})
        call('inactive parent rejects child','POST','/accounts',request(parent),409)
        enabled=call('enable parent','PATCH',path,{'expectedVersion':disabled['version'],'status':'ACTIVE'})
        child=call('create child','POST','/accounts',request(parent),201,identity='child')
        cp='/accounts/'+child['id']
        for role,headers in roles.items():
            call(role+' reads child','GET',cp,headers=headers)
            if role!='EDITOR':
                call(role+' cannot update','PATCH',cp,{'expectedVersion':child['version'],'name':'no'},403,headers)
                call(role+' cannot delete','DELETE',cp+'?expectedVersion='+str(child['version']),status=403,headers=headers)
        call('normal balance immutable','PATCH',cp,{'expectedVersion':child['version'],'normalBalance':'CREDIT'},409)
        call('template structure immutable','PATCH','/accounts/'+base['id'],{'expectedVersion':base['version'],'code':'9901'},409)
        call('parent with children immutable','PATCH',path,{'expectedVersion':enabled['version'],'code':base['code']+'02'},409)
        call('parent cannot be deleted','DELETE',path+'?expectedVersion='+str(enabled['version']),status=409)
        edited=call('rename child','PATCH',cp,{'expectedVersion':child['version'],'name':'R11D renamed'})
        call('stale update','PATCH',cp,{'expectedVersion':child['version'],'name':'stale'},409)
        before=state('before denied changes')
        call('stale delete','DELETE',cp+'?expectedVersion='+str(child['version']),status=409)
        assert state('after denied changes')==before
        period=api('GET',root+'/periods')[0]
        credit=next(a for a in accounts if a['isLeaf'] and a['normalBalance']=='CREDIT' and not a['cashFlowRequired']
            and not a['quantityEnabled'] and not a['dimensionRequirements'])
        voucher=api('POST',root+'/vouchers',{'periodId':period['id'],'voucherDate':'2026-01-15','voucherType':'记','voucherNumber':'1',
            'lines':[{'accountId':a,'side':side,'currency':'CNY','originalAmount':'7','exchangeRate':'1'}
                     for a,side in [(child['id'],'DEBIT'),(credit['id'],'CREDIT')]]},201)
        wait_ready(db,lid)
        call('posted core attributes locked','PATCH',cp,{'expectedVersion':edited['version'],'code':parent['code']+'02'},409)
        call('voucher reference prevents deletion','DELETE',cp+'?expectedVersion='+str(edited['version']),status=409)
        api('DELETE',root+'/vouchers/'+voucher['id'],{'expectedVersion':voucher['version']},204)
        wait_ready(db,lid)
        call('historical projection reference retains deletion guard','DELETE',cp+'?expectedVersion='+str(edited['version']),status=409)
        unused=call('create unused sibling','POST','/accounts',request(parent,code=parent['code']+'02'),201,identity='unused')
        up='/accounts/'+unused['id']
        call('delete unused child','DELETE',up+'?expectedVersion='+str(unused['version']),status=204)
        call('deleted child missing','GET',up,status=404)
        state('final')
    baseline=EVIDENCE/'r11d-http-before.full.json.gz'
    if not args.baseline:
        old=norm(json.loads(gzip.decompress(baseline.read_bytes())))
        assert cases==old,[a['case'] for a,b in zip(cases,old) if a!=b]
    name='r11d-http-before' if args.baseline else args.output
    (EVIDENCE/(name+'.full.json.gz')).write_bytes(gzip.compress(json.dumps(cases,ensure_ascii=False).encode(),mtime=0))
    (EVIDENCE/(name+'.json')).write_text(json.dumps({'ledgerId':lid,'count':len(cases),'matchesBefore':not args.baseline,
        'cases':[{'case':c['case'],'status':c['status'],'sha256':hashlib.sha256(json.dumps(c['body'],sort_keys=True).encode()).hexdigest()} for c in cases]},indent=2)+'\n')
    print(len(cases),'account command HTTP/DB checks passed',flush=True)


if __name__=='__main__':main()
