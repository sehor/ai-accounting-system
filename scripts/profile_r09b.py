"""Bounded custom/generic SQL-plan diagnosis for the named R09B fixture only."""
import sys
sys.dont_write_bytecode = True
import argparse
import json
import time
from datetime import datetime
from psycopg import sql
from verify_r09b import query_sql, EVIDENCE
from verify_r04 import db_connect


def main():
    parser=argparse.ArgumentParser();parser.add_argument('--fixture',default='r09b-baseline.json')
    parser.add_argument('--output',required=True);args=parser.parse_args()
    f=json.loads((EVIDENCE/args.fixture).read_text())['fixture'];query,params=query_sql(f,1,50)
    with db_connect() as db:
        assert db.execute('select name from ledger where id=%s',(f['ledgerId'],)).fetchone()[0].startswith('R09B-pagination-')
        db.execute("set statement_timeout='10s'")
        parts=query.split('%s');prepared=parts[0]+''.join('$'+str(i)+part for i,part in enumerate(parts[1:],1))
        db.execute('prepare r09b_plan as '+prepared)
        execute=sql.SQL('execute r09b_plan ({})').format(sql.SQL(',').join(map(sql.Literal,params)))
        results=[]
        for mode in ['force_custom_plan','force_generic_plan']:
            db.execute('set plan_cache_mode='+mode)
            plan=db.execute(sql.SQL('explain (format json) ')+execute).fetchone()[0][0]
            start=time.perf_counter()
            try:
                with db.transaction():
                    actual=db.execute(sql.SQL('explain (analyze,buffers,format json) ')+execute).fetchone()[0][0]
                result={'mode':mode,'plan':actual,'completed':True}
            except Exception as exc:
                result={'mode':mode,'estimatedPlan':plan,'completed':False,'error':type(exc).__name__,
                    'elapsedMs':round((time.perf_counter()-start)*1000,2),'timeoutMs':10000}
            results.append(result)
            print(mode,'completed',result['completed'],'ms',result.get('elapsedMs',result.get('plan',{}).get('Execution Time')),flush=True)
        (EVIDENCE/args.output).write_text(json.dumps({'time':datetime.now().isoformat(),'fixture':f,'results':results},indent=2)+'\n')


if __name__=='__main__':main()
