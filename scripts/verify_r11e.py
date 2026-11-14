"""Period-command HTTP/DB equivalence, using a new fixture and the existing 8080."""
import sys
sys.dont_write_bytecode=True
import argparse
import gzip
import hashlib
import json
import re
import uuid
from concurrent.futures import ThreadPoolExecutor
from verify_r09b import api,SESSION,EVIDENCE
from verify_r04 import db_connect,BASE,HEADERS


def main():
    parser=argparse.ArgumentParser();parser.add_argument('--baseline',action='store_true')
    parser.add_argument('--output',default='r11e-http-after');args=parser.parse_args()
    lid=api('POST','/ledgers',{'name':'R11E-period-commands-'+str(uuid.uuid4()),'accountingStandardCode':'SME',
        'accountingStandardVersion':'v1','baseCurrency':'CNY','startDate':'2026-01-01','approvalEnabled':False},201)['id']
    root='/ledgers/'+lid;cases=[];ids={lid:'<ledger>'}
    def norm(value):
        if isinstance(value,dict):return {k:'<time>' if k in ('timestamp','createdAt','updatedAt') else norm(v) for k,v in value.items() if k!='traceId'}
        if isinstance(value,(list,tuple)):return [norm(v) for v in value]
        if isinstance(value,str):
            value=re.sub(r'(/ledgers/)[0-9a-f-]{36}',r'\1<ledger>',ids.get(value,value))
            return re.sub(r'(/periods/)[0-9a-f-]{36}',r'\1<period>',value)
        return value
    def register(value):
        if isinstance(value,list):
            for item in value:register(item)
        elif isinstance(value,dict) and 'periodCode' in value and 'id' in value:ids[value['id']]='<period:'+value['periodCode']+'>'
    def call(name,path,body=None,status=200,headers=None,method='POST'):
        r=SESSION.request(method,BASE+root+path,json=body,headers=headers or HEADERS,timeout=60)
        assert r.status_code==status,(name,r.status_code,r.text[:700])
        value=r.json() if r.content else None;register(value)
        cases.append({'case':name,'status':status,'body':norm(value)})
        return value
    with db_connect() as db:
        assert db.execute('select name from ledger where id=%s',(lid,)).fetchone()[0].startswith('R11E-period-commands-')
        periods=call('initial periods','/periods',method='GET');first,second=periods[:2]
        fp='/periods/'+first['id'];sp='/periods/'+second['id']
        reason={'reason':'R11E verify'}
        for role in ['EDITOR','VIEWER','AGENT']:
            uid=str(uuid.uuid4());ids[uid]='<actor:'+role+'>'
            db.execute("insert into app_user(id,issuer,subject,display_name) values (%s,'local',%s,%s)",(uid,uid,'R11E-'+uid))
            api('POST',root+'/members',{'userId':uid,'role':role},201)
            headers={'X-User-Id':uid}
            call(role+' close forbidden',fp+':close',reason,403,headers)
            call(role+' reopen forbidden',fp+':reopen',reason,403,headers)
            call(role+' no-op extend forbidden','/periods:extend',{'targetMonth':first['periodCode']},403,headers)
        call('missing period','/periods/00000000-0000-4000-8000-000000000000:close',reason,404)
        call('blank reason',fp+':close',{'reason':''},400)
        call('close order protected',sp+':close',reason,409)
        call('reopen open period',fp+':reopen',reason,409)
        call('close first',fp+':close',reason)
        call('double close',fp+':close',reason,409)
        call('close second',sp+':close',reason)
        call('reopen order protected',fp+':reopen',reason,409)
        def state(name):
            audits=db.execute('''select p.period_code,a.action,a.reason from period_action_audit a
                join accounting_period p on p.id=a.period_id where a.ledger_id=%s order by p.period_code,a.action,a.reason''',(lid,)).fetchall()
            finalized=db.execute('''select p.period_code,count(b.account_id),count(b.account_id) filter(where b.finalized_at is not null)
                from accounting_period p left join account_period_balance b on b.period_id=p.id and b.ledger_id=p.ledger_id
                where p.ledger_id=%s group by p.period_code order by p.period_code''',(lid,)).fetchall()
            data={'audits':audits,'finalized':finalized}
            cases.append({'case':'DB '+name,'status':None,'body':norm(data)})
        state('closed')
        call('reopen second',sp+':reopen',reason)
        call('reopen first',fp+':reopen',reason)
        state('reopened')
        call('no-op extension','/periods:extend',{'targetMonth':periods[-1]['periodCode']})
        target=str(int(periods[-1]['periodCode'][:4])+1)+'-02'
        extended=call('extend next year','/periods:extend',{'targetMonth':target})
        assert len(extended)==len(periods)+2
        call('idempotent extension','/periods:extend',{'targetMonth':target})
        call('bad month','/periods:extend',{'targetMonth':'2026-13'},400)
        call('too large','/periods:extend',{'targetMonth':'9999-12'},422)
        target=target[:4]+'-04'
        def concurrent():
            r=SESSION.post(BASE+root+'/periods:extend',headers=HEADERS,json={'targetMonth':target},timeout=60)
            assert r.status_code==200,r.text[:500]
            return r.json()
        with ThreadPoolExecutor(max_workers=3) as pool:answers=list(pool.map(lambda _:concurrent(),range(3)))
        for answer in answers:register(answer)
        assert all(a==answers[0] for a in answers)
        cases.append({'case':'concurrent extension','status':200,'body':norm(answers[0])})
        state('extended')
    baseline=EVIDENCE/'r11e-http-before.full.json.gz'
    if not args.baseline:
        old=norm(json.loads(gzip.decompress(baseline.read_bytes())))
        assert cases==old,[a['case'] for a,b in zip(cases,old) if a!=b]
    name='r11e-http-before' if args.baseline else args.output
    (EVIDENCE/(name+'.full.json.gz')).write_bytes(gzip.compress(json.dumps(cases).encode(),mtime=0))
    (EVIDENCE/(name+'.json')).write_text(json.dumps({'ledgerId':lid,'count':len(cases),'matchesBefore':not args.baseline,
        'cases':[{'case':c['case'],'status':c['status'],'sha256':hashlib.sha256(json.dumps(c['body'],sort_keys=True).encode()).hexdigest()} for c in cases]},indent=2)+'\n')
    print(len(cases),'period command HTTP/DB checks passed',flush=True)


if __name__=='__main__':main()
