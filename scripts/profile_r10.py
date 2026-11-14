"""EXPLAIN actual cache rebuild; all measured insert/delete work is rolled back."""
import sys
sys.dont_write_bytecode=True
import argparse
import json
import re
from datetime import datetime
from verify_r09b import EVIDENCE,SOURCE
from verify_r04 import db_connect
from profile_r09 import write_evidence


def main():
    p=argparse.ArgumentParser();p.add_argument('--fixture',default='r10-baseline.json');p.add_argument('--output',required=True);args=p.parse_args()
    f=json.loads((EVIDENCE/args.fixture).read_text())['fixture'];lid=f['ledgerId'];account=f['accountId']
    source=SOURCE.read_text();query=next(q for q in re.findall(r'"""(.*?)"""',source,re.S) if 'insert into sub_ledger_checkpoint (' in q)
    params=[lid,account,lid,lid,'2026-01','2026-12',lid,account,'2026-01','2026-12']
    with db_connect() as db:
        assert db.execute('select name from ledger where id=%s',(lid,)).fetchone()[0].startswith('R10-checkpoint-')
        with db.transaction(force_rollback=True):
            db.execute("set local statement_timeout='10s'")
            db.execute("delete from sub_ledger_checkpoint where ledger_id=%s and account_id=%s and period_from='2026-01' and period_to='2026-12'",(lid,account))
            plan=db.execute('explain (analyze,buffers,format json) '+query.replace('?','%s'),params).fetchone()[0][0]
        write_evidence(EVIDENCE/args.output,{'time':datetime.now().isoformat(),'fixture':f,'plan':plan,'rolledBack':True})
        print('rebuild SQL ms',plan['Execution Time'],'buffers',plan['Plan'].get('Shared Hit Blocks'),
            'temp written',plan['Plan'].get('Temp Written Blocks'),flush=True)


if __name__=='__main__':main()
