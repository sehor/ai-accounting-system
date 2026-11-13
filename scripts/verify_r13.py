"""R13 HTTP/fact acceptance, new fixture ledgers only, no additional JVM."""
import sys
sys.dont_write_bytecode = True
import json
import time
import uuid
from datetime import datetime
from verify_r04 import api,check,checks,db_connect,ROOT


def fixture():
    ledger=api('POST','/ledgers',{'name':'R13-acceptance-'+str(uuid.uuid4()),'accountingStandardCode':'SME',
        'accountingStandardVersion':'v1','baseCurrency':'CNY','startDate':'2026-12-01','approvalEnabled':False},201)
    root='/ledgers/'+ledger['id']; accounts=api('GET',root+'/accounts')
    revenue=next(a for a in accounts if a['category']=='OPERATING_REVENUE' and a['isLeaf'])
    profit=next(a for a in accounts if '本年利润' in a['name'] and a['isLeaf'])
    retained=next(a for a in accounts if '未分配利润' in a['name'] and a['isLeaf'])
    contra=next(a for a in accounts if a['category']=='CURRENT_ASSET' and a['isLeaf'] and not a['cashFlowRequired'] and not a['dimensionRequirements'] and not a['quantityEnabled'])
    period=api('GET',root+'/periods')[0]
    api('PATCH',root+'/period-closing-settings',{'profitAccountId':profit['id'],'retainedEarningsAccountId':retained['id']})
    dtype=api('POST',root+'/dimension-types',{'code':'R13PROJECT','name':'R13项目','required':False},201)
    values=[api('POST',root+f"/dimension-types/{dtype['id']}/values",{'code':c,'name':c},201) for c in ['A','B']]
    for account in [revenue,profit,retained]:
        api('PATCH',root+'/accounts/'+account['id'],{'expectedVersion':account['version'],'dimensionRequirements':[{'dimensionTypeId':dtype['id'],'required':True}]})
    return ledger['id'],root,period,revenue,profit,retained,contra,dtype,values


def main():
    with db_connect() as db:
        lid,root,period,revenue,profit,retained,contra,dtype,values=fixture()
        def post(side,amount,value,currency='CNY',rate='1'):
            dimensions=[{'dimensionTypeId':dtype['id'],'dimensionValueId':value['id']}]
            return api('POST',root+'/vouchers',{'periodId':period['id'],'voucherDate':period['startDate'],'voucherType':'记','lines':[
                {'accountId':revenue['id'],'side':side,'currency':currency,'originalAmount':amount,'exchangeRate':rate,'dimensions':dimensions},
                {'accountId':contra['id'],'side':'DEBIT' if side=='CREDIT' else 'CREDIT','currency':currency,'originalAmount':amount,'exchangeRate':rate}]},201)
        def generate(step='REVENUE_TRANSFER'):
            return api('POST',root+f"/period-closings/{period['id']}/steps/{step}:generate")
        def nets(account):
            return db.execute("""select vl.dimension_combination_id,sum(case when vl.side='DEBIT' then vl.base_amount else -vl.base_amount end)
                from voucher_line vl join voucher v on v.ledger_id=vl.ledger_id and v.id=vl.voucher_id
                where v.ledger_id=%s and vl.account_id=%s and v.status='POSTED' and v.deleted_at is null
                group by vl.dimension_combination_id""",(lid,account['id'])).fetchall()
        business=[post('CREDIT','100',values[0]),post('DEBIT','100',values[1])]
        step=generate()
        check('opposite auxiliary balances are not mistaken for zero total',step['status']=='GENERATED' and step['voucherId'] is not None)
        check('every source combination clears separately',all(row[1]==0 for row in nets(revenue)))
        voucher=api('GET',root+'/vouchers/'+step['voucherId'])
        check('opposite target combinations preserved',len(voucher['lines'])==4 and all(len(l['dimensions'])==1 for l in voucher['lines']))
        check('retry creates no additional voucher',generate()['voucherId']==step['voucherId'])
        # Change one input while total remains nonzero: source-owned replacement, not another posting.
        post('CREDIT','30',values[1])
        status=api('GET',root+'/period-closings/'+period['id'])
        check('changed detailed input marks generated step stale',next(s for s in status['steps'] if s['step']=='REVENUE_TRANSFER')['status']=='STALE')
        updated=generate()
        check('regeneration replaces same owned voucher and clears all combinations',updated['voucherId']==step['voucherId'] and all(row[1]==0 for row in nets(revenue)))
        api('PATCH',root+'/period-closing-settings',{'profitAccountId':profit['id'],'retainedEarningsAccountId':profit['id']})
        check('same source and target account is blocked',generate('YEAR_END_PROFIT_TRANSFER')['status']=='BLOCKED')
        api('PATCH',root+'/period-closing-settings',{'profitAccountId':profit['id'],'retainedEarningsAccountId':retained['id']})
        year=generate('YEAR_END_PROFIT_TRANSFER')
        check('year-end clears every profit combination',year['status']=='GENERATED' and all(row[1]==0 for row in nets(profit)))
        yv=api('GET',root+'/vouchers/'+year['voucherId'])
        check('retained earnings receives configured dimensions',all(len(l['dimensions'])==1 for l in yv['lines'] if l['accountId']==retained['id']))
        check('year-end retries preserve voucher identity',generate('YEAR_END_PROFIT_TRANSFER')['voucherId']==year['voucherId'])
        # Reset year end, then remove all original operating facts and verify zero revocation.
        api('POST',root+f"/period-closings/{period['id']}/steps/YEAR_END_PROFIT_TRANSFER:reset",{'reason':'R13 fixture'})
        rows=api('GET',root+'/vouchers?limit=100&offset=0')
        for v in rows:
            if v['sourceType'] is None:
                api('DELETE',root+'/vouchers/'+v['id'],{'expectedVersion':v['version']},204)
        empty=generate()
        check('zeroing input revokes generated voucher and releases link',empty['status']=='NOT_REQUIRED' and empty['voucherId'] is None)

        # Missing required target dimension, then explicit aggregation without target dimensions.
        post('CREDIT','50',values[0])
        other=api('POST',root+'/dimension-types',{'code':'R13OTHER','name':'R13缺失维度','required':False},201)
        current=api('GET',root+'/accounts/'+profit['id'])
        api('PATCH',root+'/accounts/'+profit['id'],{'expectedVersion':current['version'],'dimensionRequirements':[
            {'dimensionTypeId':dtype['id'],'required':True},{'dimensionTypeId':other['id'],'required':True}]})
        blocked=generate()
        check('missing target required dimension blocks with identifiable detail',blocked['status']=='BLOCKED' and other['id'] in blocked['blockers'][0]['detail'])
        current=api('GET',root+'/accounts/'+profit['id'])
        api('PATCH',root+'/accounts/'+profit['id'],{'expectedVersion':current['version'],'dimensionRequirements':[]})
        summarized=generate();sv=api('GET',root+'/vouchers/'+summarized['voucherId'])
        check('unconfigured target explicitly summarizes while source keeps detail',all(not l['dimensions'] for l in sv['lines'] if l['accountId']==profit['id']) and all(l['dimensions'] for l in sv['lines'] if l['accountId']==revenue['id']))
        # Foreign net can never be silently converted to a base-currency closing voucher.
        post('CREDIT','10',values[1],currency='USD',rate='7')
        foreign=generate()
        check('foreign currency blocks without implicit exchange rate',foreign['status']=='BLOCKED' and 'USD' in foreign['blockers'][0]['detail'])
        check('blocked regeneration retains old source voucher link',foreign['voucherId']==summarized['voucherId'])
        status=api('GET',root+'/period-closings/'+period['id'])
        foreign_status=next(s for s in status['steps'] if s['step']=='REVENUE_TRANSFER')
        check('status retains actionable currency blocker after generation',foreign_status['status']=='BLOCKED' and 'USD' in foreign_status['blockers'][0]['detail'])
        for _ in range(100):
            dirty=db.execute("select count(*) from balance_projection_state where ledger_id=%s and (status<>'READY' or last_enqueued_event_id<>last_applied_event_id)",(lid,)).fetchone()[0]
            if not dirty: break
            time.sleep(.1)
        else: raise AssertionError('projection did not catch up')
        differences=db.execute("""with facts as (
            select vl.account_id,sum(case when vl.side='DEBIT' then vl.base_amount else -vl.base_amount end) net
            from voucher_line vl join voucher v on v.ledger_id=vl.ledger_id and v.id=vl.voucher_id
            where v.ledger_id=%s and v.period_id=%s and v.status='POSTED' and v.deleted_at is null group by vl.account_id
            ), details as (select account_id,sum(closing_debit_base-closing_credit_base) net from dimension_period_balance
            where ledger_id=%s and period_id=%s group by account_id)
            select count(*) from ledger_account a left join facts f on f.account_id=a.id
            left join details d on d.account_id=a.id left join account_period_balance b
            on b.ledger_id=a.ledger_id and b.account_id=a.id and b.period_id=%s
            where a.ledger_id=%s and not exists(select 1 from ledger_account c where c.ledger_id=a.ledger_id and c.parent_id=a.id)
            and (coalesce(f.net,0)<>coalesce(d.net,0) or coalesce(f.net,0)<>coalesce(b.closing_debit_base-b.closing_credit_base,0))
            """,(lid,period['id'],lid,period['id'],period['id'],lid)).fetchone()[0]
        check('ordinary and auxiliary projections independently reconcile to posted facts',differences==0)
        e={'time':datetime.now().isoformat(),'ledgerId':lid,'periodId':period['id'],'checks':checks,'count':len(checks)}
        (ROOT/'docs/plans/execution-records/evidence/r13-http.json').write_text(json.dumps(e,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
        print(json.dumps(e,ensure_ascii=False))


if __name__=='__main__':main()
