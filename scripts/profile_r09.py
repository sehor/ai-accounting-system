"""Measure local SQL plans and unrelated-scale growth using only an R09 fixture ledger."""
import sys
sys.dont_write_bytecode=True
import json
import math
import re
import time
import uuid
import argparse
import subprocess
import gzip
from datetime import datetime
from psycopg import sql
from psycopg.types.json import Jsonb
from verify_r04 import api,db_connect,ROOT
from verify_r09 import wait_ready,observer,BASE_COLS


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument('--fixture')
    parser.add_argument('--output',default='r09-profile-latest.json')
    parser.add_argument('--skip-seed',action='store_true')
    parser.add_argument('--resources',action='store_true')
    parser.add_argument('--plans-only',action='store_true')
    args=parser.parse_args()
    if not args.fixture:
        args.fixture='r09-profile-fixture.json'
        subprocess.check_output([sys.executable,str(ROOT/'scripts/measure_r09.py'),'--samples','1','--output',args.fixture],text=True)
    fixture=json.loads((ROOT/'docs/plans/execution-records/evidence'/args.fixture).read_text())
    lid=fixture['ledgerId']; period=fixture['periodId']; voucher=fixture['voucherId']; root='/ledgers/'+lid
    with db_connect() as db:
        assert db.execute('select name from ledger where id=%s',(lid,)).fetchone()[0].startswith('R09-scope-')
        scope=[{'account_id':str(a),'combination_id':str(c),'currency':curr} for a,c,curr in db.execute('''select distinct account_id,
            dimension_combination_id,currency from balance_projection_event_scope where event_id=(
                select max(id) from balance_projection_event where ledger_id=%s)''',(lid,))]
        assert len(scope)==2
        def plans():
            result={}
            for name,table in [('BalanceSnapshotRebuilder','account_period_balance'),('DimensionBalanceSnapshotRebuilder','dimension_period_balance')]:
                source=(ROOT/f'src/main/java/com/example/accounting/reporting/internal/persistence/{name}.java').read_text()
                query=source.split('private static final String REBUILD_SQL = """')[1].split('"""')[0]
                helper=(ROOT/'src/main/java/com/example/accounting/reporting/internal/persistence/ProjectionScopeSql.java').read_text()
                ctes=helper.split('return """')[1].split('"""')[0]
                dimension=name.startswith('Dimension')
                keys='scope_keys' if dimension else 'scope_accounts'
                table='dimension_period_balance' if dimension else 'account_period_balance'
                bk=' and b.dimension_combination_id = k.combination_id and b.currency = k.currency' if dimension else ''
                # Use the exact static SQL fragments from the Java helper.
                ok=helper.split('String openingKey = dimensions')[1].split('"""')[1] if dimension else ''
                vk=helper.split('String voucherKey = dimensions')[1].split('"""')[1] if dimension else ''
                query=(query % (ctes % (keys,table,bk,table,keys,ok,keys,vk))).replace('?', '%s')
                with db.transaction(force_rollback=True):
                    db.execute(f'delete from {table} where ledger_id=%s and period_id=%s and account_id=any(%s::uuid[])',
                        (lid,period,fixture['affectedLeafIds']))
                    plan=db.execute('explain (analyze,buffers,format json) '+query,(lid,period,period,Jsonb(scope))).fetchone()[0][0]
                result[name]=plan
                july=db.execute("select id from accounting_period where ledger_id=%s and period_code='2026-07'",(lid,)).fetchone()[0]
                with db.transaction(force_rollback=True):
                    db.execute(f'delete from {table} where ledger_id=%s and period_id=%s and account_id=any(%s::uuid[])',
                        (lid,july,fixture['affectedLeafIds']))
                    result[name+'JulyAnchor']=db.execute('explain (analyze,buffers,format json) '+query,
                        (lid,july,july,Jsonb(scope))).fetchone()[0][0]
                delete=source.split('int rebuildLocal')[1].split('jdbc.update("""')[1].split('"""')[0].replace('?', '%s')
                with db.transaction(force_rollback=True):
                    result[name+'Delete']=db.execute('explain (analyze,buffers,format json) '+delete,
                        (lid,period,Jsonb(scope))).fetchone()[0][0]
            local=(ROOT/'src/main/java/com/example/accounting/reporting/internal/persistence/LocalBalanceSnapshotRebuilder.java').read_text()
            capture=local.split('jdbc.update("""')[1].split('"""')[0].replace('?', '%s')
            ancestor=local.split('private int updateAncestors')[1]
            update=ancestor.split('jdbc.update("""')[1].split('"""')[0]
            negative=', '.join('-b.'+c+' '+c for c in BASE_COLS)
            positive=', '.join('b.'+c for c in BASE_COLS)
            sums=', '.join('sum(d.'+c+') '+c for c in BASE_COLS)
            nonzero=' or '.join('sum(d.'+c+') <> 0' for c in BASE_COLS)
            totals=', '.join('coalesce(current.'+c+',0) + changes.'+c for c in BASE_COLS)
            updates=', '.join(c+' = excluded.'+c for c in BASE_COLS)
            update=(update % (negative,positive,sums,nonzero,', '.join(BASE_COLS),totals,updates)).replace('?', '%s')
            cleanup=ancestor.split('jdbc.update("""')[2].split('"""')[0]
            cleanup=(cleanup % ' and '.join('b.'+c+' = 0' for c in BASE_COLS)).replace('?', '%s')
            with db.transaction(force_rollback=True):
                db.execute('create temporary table local_projection_before (like account_period_balance including defaults) on commit drop')
                result['captureOldLeaves']=db.execute('explain (analyze,buffers,format json) '+capture,(lid,period,Jsonb(scope))).fetchone()[0][0]
                # A nonzero synthetic old contribution exercises the ancestor-update path, rolled back below.
                db.execute('update local_projection_before set period_debit_base=period_debit_base-1')
                result['ancestorUpdate']=db.execute('explain (analyze,buffers,format json) '+update,(lid,period,Jsonb(scope))).fetchone()[0][0]
                result['ancestorZeroCleanup']=db.execute('explain (analyze,buffers,format json) '+cleanup,(lid,period,Jsonb(scope))).fetchone()[0][0]
            repository=(ROOT/'src/main/java/com/example/accounting/reporting/internal/persistence/JdbcBalanceProjectionRepository.java').read_text()
            modes=repository.split('List<String> modes = jdbc.queryForList("""')[1].split('"""')[0].replace('?', '%s')
            keys_query=local.split('List<Map<String, Object>> keys = jdbc.query("""')[1].split('"""')[0].replace('?', '%s')
            latest=db.execute('select max(id) from balance_projection_event where ledger_id=%s',(lid,)).fetchone()[0]
            through=db.execute("select id from accounting_period where ledger_id=%s and period_code='2026-02'",(lid,)).fetchone()[0]
            with db.transaction(force_rollback=True):
                db.execute('update balance_projection_state set last_applied_event_id=%s where ledger_id=%s and period_id=any(%s::uuid[])',
                    (latest-1,lid,[str(period),str(through)]))
                result['pendingEventModes']=db.execute('explain (analyze,buffers,format json) '+modes,
                    (lid,lid,period,lid,through,lid)).fetchone()[0][0]
                result['pendingEventKeys']=db.execute('explain (analyze,buffers,format json) '+keys_query,
                    (lid,latest-1,latest,lid,period)).fetchone()[0][0]
            return result
        def measure(label):
            wait_ready(db,lid)
            samples=[]; lock_samples=0; wait_samples=0
            def resource_snapshot():
                if not args.resources:return {}
                assert db.info.host in ('localhost','127.0.0.1','::1'),db.info.host
                rows=json.loads(subprocess.check_output(['pwsh','-NoProfile','-File',str(ROOT/'scripts/read_r09_pg_metrics.ps1')],text=True))
                return {r['IDProcess']:r for r in rows}
            resource_before=resource_snapshot()
            with observer(db,lid) as obs:
                for i in range(20):
                    current=api('GET',root+'/vouchers/'+voucher)
                    # Read source lines to retain exact dimensions while changing only the fixed affected pair.
                    lines=[{'accountId':l['accountId'],'side':l['side'],'currency':l['currency'],
                        'originalAmount':str(100+i),'exchangeRate':str(l['exchangeRate']),
                        'dimensions':[{'dimensionTypeId':d['dimensionTypeId'],'dimensionValueId':d['dimensionValueId']} for d in l['dimensions']]} for l in current['lines']]
                    started=time.perf_counter()
                    api('PUT',root+'/vouchers/'+voucher,{'expectedVersion':current['version'],'periodId':period,
                        'voucherDate':current['voucherDate'],'voucherType':'记','voucherNumber':current['voucherNumber'],'lines':lines})
                    for _ in range(400):
                        waits=db.execute("""select count(*) from pg_stat_activity where datname=current_database()
                            and application_name like '%%JDBC%%' and wait_event_type='Lock'""").fetchone()[0]
                        lock_samples+=int(waits>0);wait_samples+=1
                        pending=db.execute("""select exists(select 1 from balance_projection_state where ledger_id=%s
                            and (status<>'READY' or last_enqueued_event_id<>last_applied_event_id))""",(lid,)).fetchone()[0]
                        if not pending:break
                        time.sleep(.05)
                    else:raise AssertionError('profile catch-up timeout')
                    samples.append(round((time.perf_counter()-started)*1000,2))
                writes=db.execute(sql.SQL('select count(*) from {}.writes').format(sql.Identifier(obs))).fetchone()[0]
                unrelated=db.execute(sql.SQL('select count(*) from {}.writes where account_id<>all(%s::uuid[])').format(sql.Identifier(obs)),
                    (fixture['affectedLeafIds'],)).fetchone()[0]
            resource_after=resource_snapshot()
            common=set(resource_before)&set(resource_after)
            resources={'persistentPostgresProcessCount':len(common),'lockWaitSamples':lock_samples,'waitSamples':wait_samples}
            if common:
                resources.update({'cpuMs':sum(int(resource_after[p]['PercentProcessorTime'])-int(resource_before[p]['PercentProcessorTime']) for p in common)/10000,
                    'processReadBytes':sum(int(resource_after[p]['IOReadBytesPersec'])-int(resource_before[p]['IOReadBytesPersec']) for p in common),
                    'processWriteBytes':sum(int(resource_after[p]['IOWriteBytesPersec'])-int(resource_before[p]['IOWriteBytesPersec']) for p in common),
                    'limits':'WMI raw process CPU and IO deltas for persistent local PostgreSQL processes; IO includes network/pipes and background activity, not disk-only or per-query attribution.'})
            return {'label':label,'samplesMs':samples,'p95Ms':sorted(samples)[math.ceil(.95*len(samples))-1],
                'writes':writes,'unrelatedWrites':unrelated,'resources':resources,'plans':plans()}
        if args.plans_only:
            result={'ledgerId':lid,'plans':plans()}
            write_evidence(ROOT/'docs/plans/execution-records/evidence'/args.output,result)
            for name,p in result['plans'].items(): print(name,'executionMs',p['Execution Time'],'buffers',p['Plan'].get('Shared Hit Blocks'),flush=True)
            return
        results=[measure('existing fixture scale' if args.skip_seed else 'baseline')]
        if args.skip_seed:
            evidence={'time':datetime.now().isoformat(),'ledgerId':lid,'results':results,'samplesPerScale':20}
            write_evidence(ROOT/'docs/plans/execution-records/evidence'/args.output,evidence)
            print(json.dumps({k:v for k,v in results[0].items() if k!='plans'}),flush=True)
            for name,p in results[0]['plans'].items(): print(name,'executionMs',p['Execution Time'],'buffers',p['Plan'].get('Shared Hit Blocks'),flush=True)
            return
        with db.transaction():
            db.execute('create temporary table r09_scale_input (n int,a uuid,c uuid,v uuid) on commit drop')
            with db.cursor() as cursor:
                cursor.executemany('insert into r09_scale_input values (%s,%s,%s,%s)',[(i,uuid.uuid4(),uuid.uuid4(),uuid.uuid4()) for i in range(1000)])
            db.execute("""insert into ledger_account(id,ledger_id,code,name,category,normal_balance,level)
                select a,%s,'R09S'||n,'R09 unrelated '||n,'CURRENT_ASSET','DEBIT',1 from r09_scale_input""",(lid,))
            db.execute("""insert into dimension_combination(id,ledger_id,kind,canonical_key,dimension_key)
                select c,%s,'LEGACY_UNMAPPED','legacy-v1;r09scale:'||n,md5('legacy-v1;r09scale:'||n) from r09_scale_input""",(lid,))
            db.execute("""insert into voucher(id,ledger_id,period_id,voucher_date,voucher_type,voucher_number,
                status,created_by,updated_by,posted_by,posted_at,version)
                select input.v,l.id,p.id,p.start_date,'R09S',input.n::text,'POSTED',l.created_by,l.created_by,l.created_by,now(),1
                from r09_scale_input input cross join ledger l join accounting_period p on p.ledger_id=l.id
                where l.id=%s and p.id=%s""",(lid,period))
            db.execute("""insert into voucher_line(id,ledger_id,voucher_id,line_no,account_id,side,currency,
                original_amount,exchange_rate,base_amount,dimension_combination_id)
                select gen_random_uuid(),%s,input.v,side.n,input.a,side.value,'CNY',1,1,1,input.c
                from r09_scale_input input cross join (values(1,'DEBIT'),(2,'CREDIT')) as side(n,value)""",(lid,))
            db.execute("""insert into balance_projection_event(ledger_id,period_id,aggregate_type,aggregate_id,
                aggregate_version,event_type,scope_mode)
                select %s,%s,'VOUCHER',v,1,'POST','LOCAL' from r09_scale_input""",(lid,period))
            db.execute("""insert into balance_projection_event_scope(event_id,ledger_id,account_id,dimension_combination_id,currency)
                select e.id,e.ledger_id,input.a,input.c,'CNY' from r09_scale_input input
                join balance_projection_event e on e.ledger_id=%s and e.aggregate_id=input.v""",(lid,))
        job=api('POST',root+'/balance-rebuilds',{'reason':'R09 scale fixture initialization'},202)
        for _ in range(600):
            state=api('GET',root+'/balance-rebuilds/'+job['id'])
            if state['status']=='SUCCEEDED':break
            assert state['status']!='FAILED',state
            time.sleep(.05)
        else:raise AssertionError('scale rebuild timeout')
        results.append(measure('plus 1000 unrelated accounts, combinations and balanced vouchers'))
        budget=assess_budget(results)
        evidence={'time':datetime.now().isoformat(),'ledgerId':lid,'samplesPerScale':20,'results':results,
            'budget':budget,
            'notes':'EXPLAIN ANALYZE buffer counts/rows measure SQL work and elapsed execution, not OS CPU utilization. All plan writes rolled back; all durable seeds belong only to named R09 fixture.'}
        write_evidence(ROOT/'docs/plans/execution-records/evidence'/args.output,evidence)
        for r in results:
            print(json.dumps({k:v for k,v in r.items() if k!='plans'}),flush=True)
            for name,p in r['plans'].items(): print(name,'executionMs',p['Execution Time'],'buffers',p['Plan'].get('Shared Hit Blocks'),flush=True)
        assert budget['passed'],budget


def assess_budget(results):
    before,after=results
    checks={'p95Under750ms':all(r['p95Ms']<750 for r in results),
        'noUnrelatedWrites':all(r['unrelatedWrites']==0 for r in results),
        'sameWriteCount':before['writes']==after['writes'],
        'p95GrowthUnder2x':after['p95Ms']<2*before['p95Ms']}
    for name in before['plans']:
        if name=='pendingEventModes':
            checks[name+'SmallIndexProbe']=after['plans'][name]['Plan'].get('Shared Hit Blocks',0)<=128
        else:
            checks[name+'BuffersBounded']=after['plans'][name]['Plan'].get('Shared Hit Blocks',0)<=max(16,2*before['plans'][name]['Plan'].get('Shared Hit Blocks',0))
    if 'cpuMs' in before.get('resources',{}):
        for field,ratio in [('cpuMs',2),('processReadBytes',2.5),('processWriteBytes',2.5)]:
            checks[field+'GrowthBounded']=after['resources'][field]<=ratio*before['resources'][field]
    checks['noSampledLockWaits']=all(r.get('resources',{}).get('lockWaitSamples',0)==0 for r in results)
    return {'scope':'Local machine fixture budget after scope baseline, not production SLA; 20 samples per scale',
        'checks':checks,'passed':all(checks.values())}


def write_evidence(path,evidence):
    """Keep readable actual plan nodes plus the complete unmodified EXPLAIN in a gzip archive."""
    raw=json.dumps(evidence,separators=(',',':')).encode()
    archive=path.with_suffix('.full.json.gz')
    archive.write_bytes(gzip.compress(raw,mtime=0))
    def compact(value):
        if isinstance(value,list):return [compact(v) for v in value]
        if not isinstance(value,dict):return value
        if 'Node Type' in value:
            nodes=[]
            def visit(node,parent=None):
                identity=len(nodes)
                fields={k:v for k,v in node.items() if k in (
                    'Node Type','Relation Name','Alias','Subplan Name','Index Name','Index Cond','Recheck Cond',
                    'Filter','Join Filter','Hash Cond','Merge Cond','Actual Rows','Actual Loops','Actual Total Time',
                    'Shared Hit Blocks','Shared Read Blocks','Rows Removed by Filter','Rows Removed by Join Filter',
                    'Temp Read Blocks','Temp Written Blocks')}
                nodes.append({'id':identity,'parent':parent,**fields})
                for child in node.get('Plans',[]):visit(child,identity)
            visit(value)
            return {**nodes[0],'Nodes':nodes}
        return {k:compact(v) for k,v in value.items()}
    readable=compact(evidence)
    readable['rawEvidenceArchive']=archive.name
    path.write_text(json.dumps(readable,indent=2)+'\n')


if __name__=='__main__':main()
