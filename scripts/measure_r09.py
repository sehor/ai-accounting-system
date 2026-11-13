"""Observe actual projection writes for a tiny historical update on a new fixture ledger.

Reuses 8080. Temporary audit triggers filter strictly to this new ledger and are removed in finally.
This is a scope baseline, not a production CPU or latency SLA measurement.
"""
import sys
sys.dont_write_bytecode=True
import json
import time
import uuid
import argparse
import requests
from datetime import datetime
import psycopg
from psycopg import sql
from verify_r04 import api,db_connect,ROOT


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument('--output',default='r09-local-scope.json')
    parser.add_argument('--samples',type=int,default=5)
    parser.add_argument('--period',type=int,default=1,choices=range(1,13))
    args=parser.parse_args()
    ledger=api('POST','/ledgers',{'name':'R09-scope-'+str(uuid.uuid4()),'accountingStandardCode':'SME',
        'accountingStandardVersion':'v1','baseCurrency':'CNY','startDate':'2026-01-01','approvalEnabled':False},201)
    lid=ledger['id'];root='/ledgers/'+lid
    periods=api('GET',root+'/periods')
    period=periods[args.period-1]
    accounts=api('GET',root+'/accounts')
    eligible=[a for a in accounts if a['isLeaf'] and not a['cashFlowRequired'] and not a['quantityEnabled'] and not a['dimensionRequirements']]
    selected=eligible[:4];assert len(selected)==4
    def lines(pair,amount):
        return [{'accountId':a['id'],'side':s,'currency':'CNY','originalAmount':str(amount),'exchangeRate':'1'} for a,s in zip(pair,['DEBIT','CREDIT'])]
    def post(pair,amount):
        return api('POST',root+'/vouchers',{'periodId':period['id'],'voucherDate':period['startDate'],'voucherType':'记','lines':lines(pair,amount)},201)
    affected=post(selected[:2],10);post(selected[2:],20)
    with db_connect() as db:
        def caught_up():
            for _ in range(300):
                if db.execute("select count(*) from balance_projection_state where ledger_id=%s and (status<>'READY' or last_enqueued_event_id<>last_applied_event_id)",(lid,)).fetchone()[0]==0:return
                time.sleep(.1)
            raise AssertionError('projection failed to catch up')
        caught_up()
        schema='r09_measure_'+uuid.uuid4().hex
        assert schema.startswith('r09_measure_') and len(schema)==44
        print(json.dumps({'fixtureLedgerId':lid,'temporarySchema':schema}),flush=True)
        db.execute(sql.SQL('create schema {}').format(sql.Identifier(schema)))
        db.execute(sql.SQL('create table {}.writes (table_name text,operation text,account_id uuid,period_id uuid)').format(sql.Identifier(schema)))
        function=sql.SQL("""create function {}.observe() returns trigger language plpgsql as $$
            begin
            if coalesce(NEW.ledger_id,OLD.ledger_id)='{}'::uuid then
                insert into {}.writes values(TG_TABLE_NAME,TG_OP,coalesce(NEW.account_id,OLD.account_id),coalesce(NEW.period_id,OLD.period_id));
            end if;
            return null;
            end $$""").format(sql.Identifier(schema),sql.SQL(lid),sql.Identifier(schema))
        db.execute(function)
        tables=['account_period_balance','dimension_period_balance']
        installed=[]
        try:
            for table in tables:
                db.execute(sql.SQL('create trigger {} after insert or update or delete on {} for each row execute function {}.observe()').format(sql.Identifier(schema),sql.Identifier(table),sql.Identifier(schema)))
                installed.append(table)
            samples=[]; breakdown=[]
            def worker_metrics():
                result=requests.get('http://127.0.0.1:8080/actuator/metrics/accounting.balance.propagation.duration',timeout=10).json()
                return {m['statistic']:m['value'] for m in result.get('measurements',[])}
            for i in range(args.samples):
                current=api('GET',root+'/vouchers/'+affected['id'])
                metrics_before=worker_metrics()
                start=time.perf_counter()
                api('PUT',root+'/vouchers/'+affected['id'],{'expectedVersion':current['version'],'periodId':period['id'],
                    'voucherDate':period['startDate'],'voucherType':'记','voucherNumber':current['voucherNumber'],'lines':lines(selected[:2],11+i)})
                saved=time.perf_counter()
                caught_up();end=time.perf_counter();samples.append(round((end-start)*1000,2))
                metrics_after=worker_metrics()
                breakdown.append({'saveMs':round((saved-start)*1000,2),'catchUpWaitMs':round((end-saved)*1000,2),
                    'workerBatches':metrics_after.get('COUNT',0)-metrics_before.get('COUNT',0),
                    'workerTransactionMs':round(1000*(metrics_after.get('TOTAL_TIME',0)-metrics_before.get('TOTAL_TIME',0)),2)})
            counts=db.execute(sql.SQL('select table_name,operation,count(*) from {}.writes group by table_name,operation order by 1,2').format(sql.Identifier(schema))).fetchall()
            unrelated=db.execute(sql.SQL('select count(*) from {}.writes where account_id=any(%s::uuid[])').format(sql.Identifier(schema)),([a['id'] for a in selected[2:]],)).fetchone()[0]
            total=db.execute(sql.SQL('select count(*) from {}.writes').format(sql.Identifier(schema))).fetchone()[0]
            earlier=db.execute(sql.SQL('''select count(*) from {}.writes w join accounting_period p on p.id=w.period_id
                where p.ledger_id=%s and p.period_code<%s''').format(sql.Identifier(schema)),(lid,period['periodCode'])).fetchone()[0]
            e={'time':datetime.now().isoformat(),'ledgerId':lid,'periodId':period['id'],'voucherId':affected['id'],
                'affectedLeafIds':[a['id'] for a in selected[:2]],'unrelatedLeafIds':[a['id'] for a in selected[2:]],
                'samplesMs':samples,'sampleCount':len(samples),'observedWrites':total,'unrelatedLeafWrites':unrelated,
                'sourcePeriod':period['periodCode'],'earlierPeriodWrites':earlier,'timingBreakdown':breakdown,
                'writeCounts':[{'table':t,'operation':o,'rows':n} for t,o,n in counts],
                'notes':'Instrumentation/poll overhead included; worker metrics are service-wide deltas on an otherwise idle fixture run. Small samples only; no CPU/SLA claim.'}
            (ROOT/'docs/plans/execution-records/evidence'/args.output).write_text(json.dumps(e,indent=2)+'\n')
            print(json.dumps(e),flush=True)
        finally:
            for table in installed:
                db.execute(sql.SQL('drop trigger if exists {} on {}').format(sql.Identifier(schema),sql.Identifier(table)))
            db.execute(sql.SQL('drop schema {} cascade').format(sql.Identifier(schema)))
            print('Temporary observer schema/triggers removed',flush=True)


if __name__=='__main__':main()
