"""R09-B mutation, ordering, legacy and deterministic snapshot HTTP acceptance."""
import sys
sys.dont_write_bytecode = True
import argparse
import json
import time
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime
from verify_r09b import api, create, verify, gold, rebuild, EVIDENCE
from verify_r04 import db_connect, check, checks
from verify_r09 import wait_ready


def main():
    parser=argparse.ArgumentParser();parser.add_argument('--fixture');parser.add_argument('--output',default='r09b-changes.json')
    args=parser.parse_args()
    with db_connect() as db:
        f=json.loads((EVIDENCE/args.fixture).read_text())['fixture'] if args.fixture else create(db,120)
        lid=f['ledgerId'];root='/ledgers/'+lid
        assert db.execute('select name from ledger where id=%s',(lid,)).fetchone()[0].startswith('R09B-pagination-')
        (EVIDENCE/args.output).write_text(json.dumps({'fixture':f},indent=2)+'\n')
        path=root+'/books/dimension-ledger:query'
        q={'accountId':f['accountId'],'periodFrom':'2026-01','periodTo':'2026-12','page':1,'pageSize':50}
        template=api('GET',root+'/vouchers/'+f['templates'][0])
        def copied_lines(v):
            return [{k:line[k] for k in ['accountId','side','currency','originalAmount','exchangeRate']} |
                {'dimensions':[{k:d[k] for k in ['dimensionTypeId','dimensionValueId']} for d in line['dimensions']]}
                for line in v['lines']]
        for number in ['02','9'*64]:
            api('POST',root+'/vouchers',{'periodId':template['periodId'],'voucherDate':template['voucherDate'],
                'voucherType':'记','voucherNumber':number,'lines':copied_lines(template)},201)
        wait_ready(db,lid)
        expected=gold(db,f,q,True)
        for page in list(range(1,9))+[len(expected)]:
            got=api('POST',path,q|{'pageSize':1,'page':page})
            assert [r['lineId'] for r in got['entries']]==[expected[page-1][0]],page
        first=api('POST',path,q)['entries'];numbers=[r['voucherNumber'] for r in first]
        assert numbers.index('1')<numbers.index('02')<numbers.index('2')<numbers.index('10')
        check('numeric 1/2/10, equal numeric text tie, 64 digit number and one-row boundaries',True)
        lines=copied_lines(template)
        for line in lines:
            line.update(currency='USD',originalAmount='6',exchangeRate='7',
                dimensions=[{'dimensionTypeId':f['dimensionTypeId'],'dimensionValueId':f['values'][1]}])
        extra=copied_lines(template)
        for line in extra:line.update(originalAmount='-2')
        changed=api('PUT',root+'/vouchers/'+template['id'],{'expectedVersion':template['version'],
            'periodId':template['periodId'],'voucherDate':template['voucherDate'],'voucherType':'记',
            'voucherNumber':template['voucherNumber'],'lines':lines+extra})
        wait_ready(db,lid);verify(db,f,True)
        all_rows=gold(db,f,q,True)
        for page in [1,2,3]:
            got=api('POST',path,q|{'pageSize':1,'page':page})
            row=got['entries'][0];totals=all_rows[page-1][2]
            assert [DecimalValue(row[k]) for k in ['runningOriginalDebit','runningOriginalCredit','runningBaseDebit','runningBaseCredit']]==totals
        check('historical combination/currency replacement, negative multi-line voucher and page split',True)
        api('DELETE',root+'/vouchers/'+template['id'],{'expectedVersion':changed['version']},204)
        wait_ready(db,lid);verify(db,f,True)
        check('historical deletion rebuilds following monthly checkpoints and accurate count',True)
        legacy_nullable=db.execute("""select is_nullable from information_schema.columns
            where table_schema=current_schema() and table_name='voucher_line' and column_name='dimension_combination_id'""").fetchone()[0]
        assert legacy_nullable=='NO'
        print('NOTE legacy null combination IDs cannot be seeded under the current NOT NULL schema; fallback retained, not HTTP tested',flush=True)
        for invalid in [{'page':0},{'pageSize':201},{'accountId':f['dimensionTypeId']}]:
            api('POST',path,q|invalid,404 if 'accountId' in invalid else 400)
        check('page validation and ledger-owned account validation retained',True)
        before=api('POST',path,q)
        # The query has established its RR snapshot in requireView/validateRange before
        # blocking at the balance/member read. Commit a newer fact + NOT_READY atomically.
        # No old READY projection is exposed with new facts; the next request must return 409.
        with ThreadPoolExecutor(max_workers=1) as pool:
            with db_connect() as gate, gate.transaction():
                gate.execute("set local lock_timeout='3s'")
                gate.execute('lock table dimension_combination_member in access exclusive mode')
                holder=gate.info.backend_pid
                pending=pool.submit(api,'POST',path,q)
                blocked=None
                for _ in range(300):
                    blocked=db.execute('''select pid from pg_stat_activity where datname=current_database()
                        and application_name='PostgreSQL JDBC Driver' and %s=any(pg_blocking_pids(pid))
                        and query like '%%dimension_period_balance%%' ''',(holder,)).fetchone()
                    if blocked:break
                    time.sleep(.01)
                assert blocked,'query did not reach deterministic snapshot gate'
                with db.transaction():
                    db.execute("update voucher set deleted_at=now(),version=version+1 where ledger_id=%s and id=%s",
                        (lid,f['templates'][2]))
                    db.execute("update balance_projection_state set status='FAILED' where ledger_id=%s",(lid,))
            old=pending.result(timeout=30)
        check('concurrent commit retains old READY balances, lines and count in one RR snapshot',old==before)
        api('POST',path,q,409)
        check('next snapshot rejects dirty projection instead of mixing new facts with old balances',True)
        rebuild(db,lid);verify(db,f,True)
        check('explicit recovery restores new fact-consistent pages after concurrent deletion',True)
        cache_count=db.execute('select count(*) from sub_ledger_checkpoint_state where ledger_id=%s',(lid,)).fetchone()[0]
        check('all dimension queries create zero ordinary checkpoint states',cache_count==0)
        result={'time':datetime.now().isoformat(),'fixture':f,'checks':checks,'count':len(checks),
            'snapshotGate':{'holderPid':holder,'readerPid':blocked[0]},'ordinaryCacheStates':cache_count,
            'legacyNullIds':'Not HTTP tested: current schema forbids null combination IDs; no schema weakening performed'}
        (EVIDENCE/args.output).write_text(json.dumps(result,indent=2)+'\n')
        print('checks',len(checks),flush=True)


def DecimalValue(value):
    from decimal import Decimal
    return Decimal(str(value))


if __name__=='__main__':main()
