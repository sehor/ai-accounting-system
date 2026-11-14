"""R12 acceptance: only new fixture ledgers; reuse the running 8080 backend."""
import sys
sys.dont_write_bytecode = True
import concurrent.futures
import argparse
import json
import time
import uuid
from datetime import date, datetime
from pathlib import Path
from verify_r04 import api, check, checks, db_connect, ROOT


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--output', default='r12-http.json')
    args = parser.parse_args()
    ledger = api('POST', '/ledgers', {'name': 'R12-acceptance-' + str(uuid.uuid4()),
        'accountingStandardCode': 'SME', 'accountingStandardVersion': 'v1', 'baseCurrency': 'CNY',
        'startDate': '2026-01-01', 'approvalEnabled': False}, 201)
    lid = ledger['id']; root = '/ledgers/' + lid
    periods = api('GET', root + '/periods'); last = periods[-1]
    target = f"{int(last['periodCode'][:4])+1}-03"
    extension = root + '/periods:extend'
    with db_connect() as db:
        assert db.execute('select name from ledger where id=%s', (lid,)).fetchone()[0].startswith('R12-acceptance-')
        accounts = api('GET', root + '/accounts')
        eligible = [a for a in accounts if a['isLeaf'] and not a['cashFlowRequired'] and not a['dimensionRequirements'] and not a['quantityEnabled']]
        debit = next(a for a in eligible if a['normalBalance'] == 'DEBIT')
        credit = next(a for a in eligible if a['normalBalance'] == 'CREDIT')
        lines = [{'accountId': a['id'], 'side': side, 'currency': 'CNY', 'originalAmount': '123.45', 'exchangeRate': '1'}
            for a, side in [(debit, 'DEBIT'), (credit, 'CREDIT')]]
        voucher = api('POST', root + '/vouchers', {'periodId': last['id'], 'voucherDate': last['startDate'], 'voucherType': '记', 'lines': lines}, 201)
        for _ in range(100):
            if db.execute("select count(*) from balance_projection_state where ledger_id=%s and (status<>'READY' or last_enqueued_event_id<>last_applied_event_id)", (lid,)).fetchone()[0] == 0: break
            time.sleep(.1)
        else: raise AssertionError('fixture did not catch up')
        db.execute("update accounting_period set status='CLOSED' where ledger_id=%s and id=%s", (lid,last['id']))
        periods = api('GET', root + '/periods')
        original = db.execute('select status,last_enqueued_event_id,last_applied_event_id,attempts from balance_projection_state where ledger_id=%s and period_id=%s', (lid,last['id'])).fetchone()
        for label, status, enqueued, applied in [('pending','READY',original[1]+1,original[2]),('failed','FAILED',original[1],original[2])]:
            db.execute('update balance_projection_state set status=%s,last_enqueued_event_id=%s,last_applied_event_id=%s,attempts=5 where ledger_id=%s and period_id=%s', (status,enqueued,applied,lid,last['id']))
            error = api('POST', extension, {'targetMonth': target}, 409)
            check(label + ' predecessor blocks extension atomically', error['code']=='PERIOD_PROJECTION_NOT_READY' and len(api('GET',root+'/periods'))==len(periods))
            db.execute('update balance_projection_state set status=%s,last_enqueued_event_id=%s,last_applied_event_id=%s,attempts=%s where ledger_id=%s and period_id=%s', (*original,lid,last['id']))
        db.execute('update accounting_period set end_date=end_date-1 where ledger_id=%s and id=%s', (lid,last['id']))
        check('invalid existing boundary is rejected', api('POST',extension,{'targetMonth':target},409)['code']=='PERIOD_CHAIN_INVALID')
        db.execute('update accounting_period set end_date=%s where ledger_id=%s and id=%s',(last['endDate'],lid,last['id']))
        result = api('POST',extension,{'targetMonth':target})
        added = result[len(periods):]
        check('cross-year extension creates exactly three continuous months', len(added)==3 and [p['periodCode'] for p in added]==[target[:4]+'-01',target[:4]+'-02',target])
        check('closed predecessor stays closed', result[len(periods)-1]['status']=='CLOSED')
        check('existing periods stay identical', result[:len(periods)]==periods)
        for p in added:
            base = db.execute('select opening_debit_base,closing_debit_base,period_debit_base from account_period_balance where ledger_id=%s and period_id=%s and account_id=%s',(lid,p['id'],debit['id'])).fetchone()
            detail = db.execute('select sum(opening_debit_base),sum(closing_debit_base),sum(period_debit_base) from dimension_period_balance where ledger_id=%s and period_id=%s and account_id=%s',(lid,p['id'],debit['id'])).fetchone()
            check(p['periodCode']+' carries ordinary and auxiliary balances without movement', base==detail and float(base[0])==123.45 and base[0]==base[1] and base[2]==0)
        check('same target is idempotent', api('POST',extension,{'targetMonth':target})==result)
        check('past existing target is a no-op', api('POST',extension,{'targetMonth':last['periodCode']})==result)
        api('POST',extension,{'targetMonth':'2026-13'},400)
        api('POST',extension,{'targetMonth':'0000-01'},422)
        api('POST',extension,{'targetMonth':'9999-12'},422)
        check('invalid and excessively large targets rejected', len(api('GET',root+'/periods'))==len(result))
        next_target=target[:4]+'-06'
        with concurrent.futures.ThreadPoolExecutor(max_workers=5) as pool:
            results=list(pool.map(lambda _: api('POST',extension,{'targetMonth':next_target}), range(5)))
        check('five concurrent retries create one continuous extension', all(len(r)==len(result)+3 for r in results) and len({p['id'] for p in results[0]})==len(results[0]))
        count=db.execute("select count(*) from period_action_audit where ledger_id=%s and action='APPEND'",(lid,)).fetchone()[0]
        check('one audit event per appended month', count==6)
        uid=str(uuid.uuid4())
        db.execute("insert into app_user(id,issuer,subject,display_name) values (%s,'local',%s,%s)",(uid,uid,'R12-fixture-'+uid))
        api('POST',root+'/members',{'userId':uid,'role':'EDITOR'},201)
        api('POST',extension,{'targetMonth':next_target},403,headers={'X-User-Id':uid})
        check('editor cannot extend even on no-op retry', True)
        api('PATCH',root+'/members/'+uid,{'role':'AGENT','status':'ACTIVE'})
        api('POST',extension,{'targetMonth':next_target},403,headers={'X-User-Id':uid})
        check('agent cannot extend',True)
        posted=api('POST',root+'/vouchers',{'periodId':added[0]['id'],'voucherDate':added[0]['startDate'],'voucherType':'记','lines':lines},201)
        check('normal posting in appended month works',posted['status']=='POSTED')
        evidence={'time':datetime.now().isoformat(),'ledgerId':lid,'fixtureUserId':uid,'voucherId':posted['id'],'checks':checks,'count':len(checks)}
        (ROOT/'docs/plans/execution-records/evidence'/args.output).write_text(json.dumps(evidence,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
        print(json.dumps(evidence,ensure_ascii=False))


if __name__=='__main__': main()
