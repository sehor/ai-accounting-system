"""R09 local projection acceptance against 8080, isolated fixture ledgers only.

Gold is calculated independently in Python from posted lines/opening facts, never from snapshots.
"""
import sys
sys.dont_write_bytecode = True
import json
import time
import uuid
from collections import defaultdict
from contextlib import contextmanager
from datetime import datetime
from decimal import Decimal
from psycopg import sql
from verify_r04 import api, check, checks, db_connect, ROOT

BASE_COLS = ['opening_debit_base','opening_credit_base','period_debit_base','period_credit_base',
             'operating_debit_base','operating_credit_base','closing_debit_base','closing_credit_base']
DIM_COLS = ['opening_debit_original','opening_credit_original','period_debit_original','period_credit_original',
            'closing_debit_original','closing_credit_original'] + BASE_COLS


def wait_ready(db, lid):
    for _ in range(400):
        rows = db.execute("""select status,last_error_code from balance_projection_state where ledger_id=%s
            and (status<>'READY' or last_enqueued_event_id<>last_applied_event_id)""", (lid,)).fetchall()
        if not rows:
            return
        time.sleep(.05)
    raise AssertionError(('projection timeout', rows))


def snapshot(db, lid, table, cols, dimension=False):
    keys = 'period_id,account_id' + (',dimension_combination_id,currency' if dimension else '')
    count = 4 if dimension else 2
    return {tuple(r[:count]): tuple(r[count:]) for r in db.execute(
        f'select {keys},{",".join(cols)} from {table} where ledger_id=%s', (lid,))}


def gold(db, lid):
    periods = [r[0] for r in db.execute('select id from accounting_period where ledger_id=%s order by period_code', (lid,))]
    parents = dict(db.execute('select id,parent_id from ledger_account where ledger_id=%s', (lid,)))
    opening = defaultdict(lambda: [Decimal(0)]*4)
    for a,c,curr,do,co,dbase,cbase in db.execute('''select account_id,dimension_combination_id,currency,
        debit_original,credit_original,debit_base,credit_base from opening_balance where ledger_id=%s and confirmed''', (lid,)):
        for i,v in enumerate((do,co,dbase,cbase)):
            opening[(a,c,curr)][i] += v
    movement = defaultdict(lambda: [Decimal(0)]*6)
    for p,a,c,curr,side,orig,base,role in db.execute('''select v.period_id,vl.account_id,vl.dimension_combination_id,
        vl.currency,vl.side,vl.original_amount,vl.base_amount,v.accounting_role
        from voucher v join voucher_line vl on vl.ledger_id=v.ledger_id and vl.voucher_id=v.id
        where v.ledger_id=%s and v.status='POSTED' and v.deleted_at is null''', (lid,)):
        r = movement[(p,a,c,curr)]; i = 0 if side == 'DEBIT' else 1
        r[i] += orig; r[i+2] += base
        if role == 'OPERATING': r[i+4] += base
    keys = set(opening) | {k[1:] for k in movement}
    carry = dict(opening); dims = {}; accounts = {}
    for period in periods:
        ordinary = defaultdict(lambda: [Decimal(0)]*8)
        for key in keys:
            od,oc,bd,bc = carry.get(key, [Decimal(0)]*4)
            pd,pc,pbd,pbc,opd,opc = movement.get((period,*key), [Decimal(0)]*6)
            values = (od,oc,pd,pc,od+pd,oc+pc,bd,bc,pbd,pbc,opd,opc,bd+pbd,bc+pbc)
            carry[key] = [od+pd,oc+pc,bd+pbd,bc+pbc]
            if any(values): dims[(period,*key)] = values
            account = key[0]
            while account:
                for i,value in enumerate(values[6:]): ordinary[account][i] += value
                account = parents[account]
        for account,values in ordinary.items():
            if any(values): accounts[(period,account)] = tuple(values)
    return accounts, dims


def reconcile(db, lid, label):
    wait_ready(db,lid)
    expected_a, expected_d = gold(db,lid)
    actual_a = snapshot(db,lid,'account_period_balance',BASE_COLS)
    actual_d = snapshot(db,lid,'dimension_period_balance',DIM_COLS,True)
    for name,expected,actual in [('ordinary',expected_a,actual_a),('dimension',expected_d,actual_d)]:
        diff = [(str(k),expected.get(k),actual.get(k)) for k in expected.keys() | actual.keys() if expected.get(k)!=actual.get(k)]
        assert not diff, (label,name,diff[:6])
    check(label+' matches every fact field/period including ancestors',True)


@contextmanager
def observer(db,lid,fail=False):
    schema='r09_verify_'+uuid.uuid4().hex
    installed=[]
    db.execute(sql.SQL('create schema {}').format(sql.Identifier(schema)))
    try:
        db.execute(sql.SQL('create table {}.writes (table_name text,operation text,account_id uuid,combination_id uuid,currency text,period_id uuid)').format(sql.Identifier(schema)))
        db.execute(sql.SQL('''create function {}.observe() returns trigger language plpgsql as $$
            begin
            if coalesce(NEW.ledger_id,OLD.ledger_id)={}::uuid then
                insert into {}.writes values (TG_TABLE_NAME,TG_OP,coalesce(NEW.account_id,OLD.account_id),
                    coalesce(to_jsonb(NEW)->>'dimension_combination_id',to_jsonb(OLD)->>'dimension_combination_id')::uuid,
                    coalesce(to_jsonb(NEW)->>'currency',to_jsonb(OLD)->>'currency'),coalesce(NEW.period_id,OLD.period_id));
            end if;
            return coalesce(NEW,OLD); end $$''').format(sql.Identifier(schema),sql.Literal(lid),sql.Identifier(schema)))
        for table in ['account_period_balance','dimension_period_balance']:
            db.execute(sql.SQL('create trigger {} after insert or update or delete on {} for each row execute function {}.observe()').format(
                sql.Identifier(schema),sql.Identifier(table),sql.Identifier(schema)))
            installed.append(table)
        yield schema
    finally:
        for table in installed:
            db.execute(sql.SQL('drop trigger {} on {}').format(sql.Identifier(schema),sql.Identifier(table)))
        db.execute(sql.SQL('drop schema {} cascade').format(sql.Identifier(schema)))


@contextmanager
def fail_dimensions(db,lid,period):
    schema='r09_fail_'+uuid.uuid4().hex
    installed=False
    db.execute(sql.SQL('create schema {}').format(sql.Identifier(schema)))
    try:
        db.execute(sql.SQL('''create function {}.fail() returns trigger language plpgsql as $$
            begin if NEW.ledger_id={}::uuid and NEW.period_id={}::uuid then
                raise exception 'R09 fixture dimension failure'; end if; return NEW; end $$''').format(
                    sql.Identifier(schema),sql.Literal(lid),sql.Literal(period)))
        db.execute(sql.SQL('create trigger {} before insert on dimension_period_balance for each row execute function {}.fail()').format(
            sql.Identifier(schema),sql.Identifier(schema)))
        installed=True
        yield
    finally:
        if installed: db.execute(sql.SQL('drop trigger {} on dimension_period_balance').format(sql.Identifier(schema)))
        db.execute(sql.SQL('drop schema {} cascade').format(sql.Identifier(schema)))


def wait_failed(db,lid):
    for _ in range(300):
        if db.execute("select exists(select 1 from balance_projection_state where ledger_id=%s and status='FAILED')",(lid,)).fetchone()[0]: return
        time.sleep(.02)
    raise AssertionError('expected fixture failure did not happen')


def main():
    ledger=api('POST','/ledgers',{'name':'R09-acceptance-'+str(uuid.uuid4()),'accountingStandardCode':'SME',
        'accountingStandardVersion':'v1','baseCurrency':'CNY','startDate':'2026-01-01','approvalEnabled':False},201)
    lid=ledger['id']; root='/ledgers/'+lid
    periods=api('GET',root+'/periods'); accounts=api('GET',root+'/accounts')
    eligible=[a for a in accounts if a['isLeaf'] and not a['cashFlowRequired'] and not a['quantityEnabled'] and not a['dimensionRequirements']]
    parent=eligible[2]
    def account(code,parent_id):
        return api('POST',root+'/accounts',{'code':code,'name':code,'category':parent['category'],
            'normalBalance':parent['normalBalance'],'parentId':parent_id,'cashFlowRequired':False,'quantityEnabled':False},201)
    middle=account(parent['code']+'01',parent['id'])
    leaf=account(middle['code']+'01',middle['id']); sibling_leaf=account(parent['code']+'02',parent['id'])
    selected=[leaf,eligible[0],sibling_leaf,eligible[1]]
    dtype=api('POST',root+'/dimension-types',{'code':'R09','name':'R09项目','required':False},201)
    values=[api('POST',root+f"/dimension-types/{dtype['id']}/values",{'code':c,'name':c},201) for c in ['A','B']]
    for account in selected:
        api('PATCH',root+'/accounts/'+account['id'],{'expectedVersion':account['version'],
            'dimensionRequirements':[{'dimensionTypeId':dtype['id'],'required':False}]})
    def lines(pair,amount,value=0,currency='CNY',rate='1'):
        return [{'accountId':a['id'],'side':s,'currency':currency,'originalAmount':str(amount),'exchangeRate':rate,
            'dimensions':[{'dimensionTypeId':dtype['id'],'dimensionValueId':values[value]['id']}]} for a,s in zip(pair,['DEBIT','CREDIT'])]
    def post(pair,amount,value=0,p=0):
        return api('POST',root+'/vouchers',{'periodId':periods[p]['id'],'voucherDate':periods[p]['startDate'],
            'voucherType':'记','lines':lines(pair,amount,value)},201)
    def update(voucher,pair,amount,value=0,currency='CNY',rate='1',p=0,extra=None):
        current=api('GET',root+'/vouchers/'+voucher['id'])
        content={'expectedVersion':current['version'],'periodId':periods[p]['id'],'voucherDate':periods[p]['startDate'],
            'voucherType':'记','voucherNumber':current['voucherNumber'],'lines':lines(pair,amount,value,currency,rate)}
        if extra: content['lines'] += extra
        return api('PUT',root+'/vouchers/'+voucher['id'],content)
    with db_connect() as db:
        assert db.execute('select name from ledger where id=%s',(lid,)).fetchone()[0].startswith('R09-acceptance-')
        opening_lines=[{'accountId':a['id'],'periodId':periods[0]['id'],'currency':'CNY',
            'debitOriginal':'50' if side=='DEBIT' else '0','creditOriginal':'50' if side=='CREDIT' else '0',
            'exchangeRate':'1','dimensions':[{'dimensionTypeId':dtype['id'],'dimensionValueId':values[0]['id']}]}
            for a,side in zip(selected[:2],['DEBIT','CREDIT'])]
        api('PUT',root+'/opening-balances',{'lines':opening_lines})
        api('POST',root+'/opening-balances:confirm')
        reconcile(db,lid,'confirmed opening initialization')
        affected=post(selected[:2],10); post(selected[2:],20)
        reconcile(db,lid,'posted sparse keys')
        sibling=post(selected[:2],5,1)
        reconcile(db,lid,'same accounts unrelated combination')
        with observer(db,lid) as obs:
            affected=update(affected,selected[:2],11)
            reconcile(db,lid,'amount update')
            sibling_combo=db.execute('select dimension_combination_id from voucher_line where voucher_id=%s limit 1',(sibling['id'],)).fetchone()[0]
            unrelated=db.execute(sql.SQL('select count(*) from {}.writes where account_id=any(%s::uuid[]) or combination_id=%s').format(sql.Identifier(obs)),
                ([a['id'] for a in selected[2:]],sibling_combo)).fetchone()[0]
            check('unrelated accounts and sibling combination have zero writes',unrelated==0)
        affected=update(affected,selected[:2],11,1)
        reconcile(db,lid,'zero base delta combination replacement')
        affected=update(affected,selected[:2],2,1,'USD','7.1')
        reconcile(db,lid,'currency replacement and original fields')
        affected=update(affected,selected[2:],-4,1)
        reconcile(db,lid,'account replacement and negative amounts')
        extra=lines(selected[2:],3,0)
        affected=update(affected,selected[2:],8,1,extra=extra)
        reconcile(db,lid,'same account multiple lines')
        current=api('GET',root+'/vouchers/'+affected['id'])
        api('PUT',root+'/vouchers/'+affected['id'],{'expectedVersion':current['version'],
            'periodId':periods[6]['id'],'voucherDate':periods[6]['startDate'],'voucherType':'记',
            'voucherNumber':current['voucherNumber'],'lines':lines(selected[:2],9)},422)
        check('immutable voucher period contract retained',True)
        post(selected[:2],9,0,p=6)
        reconcile(db,lid,'later sparse occurrence and carry')
        for i in range(4): affected=update(affected,selected[:2],20+i,i%2)
        reconcile(db,lid,'consecutive edits during propagation')
        api('DELETE',root+'/vouchers/'+affected['id'],expected=204)
        reconcile(db,lid,'delete removes old keys')
        before_a=snapshot(db,lid,'account_period_balance',BASE_COLS)
        before_d=snapshot(db,lid,'dimension_period_balance',DIM_COLS,True)
        before_watermarks=db.execute('select period_id,last_applied_event_id from balance_projection_state where ledger_id=%s order by period_id',(lid,)).fetchall()
        with fail_dimensions(db,lid,periods[0]['id']):
            sibling=update(sibling,selected[:2],17,1)
            wait_failed(db,lid)
            check('dimension failure rolls back ordinary projection',before_a==snapshot(db,lid,'account_period_balance',BASE_COLS))
            check('dimension failure rolls back auxiliary projection',before_d==snapshot(db,lid,'dimension_period_balance',DIM_COLS,True))
            check('dimension failure cannot advance any watermark',before_watermarks==db.execute(
                'select period_id,last_applied_event_id from balance_projection_state where ledger_id=%s order by period_id',(lid,)).fetchall())
        reconcile(db,lid,'failed batch retry')
        before_a=snapshot(db,lid,'account_period_balance',BASE_COLS)
        before_d=snapshot(db,lid,'dimension_period_balance',DIM_COLS,True)
        with fail_dimensions(db,lid,periods[2]['id']):
            sibling=update(sibling,selected[:2],18,1)
            wait_failed(db,lid)
            p2=uuid.UUID(periods[2]['id'])
            check('second batch failure leaves its account rows unchanged',
                {k:v for k,v in before_a.items() if k[0]==p2}=={k:v for k,v in snapshot(db,lid,'account_period_balance',BASE_COLS).items() if k[0]==p2})
            check('second batch failure leaves its dimension rows unchanged',
                {k:v for k,v in before_d.items() if k[0]==p2}=={k:v for k,v in snapshot(db,lid,'dimension_period_balance',DIM_COLS,True).items() if k[0]==p2})
            event=db.execute('select max(id) from balance_projection_event where ledger_id=%s',(lid,)).fetchone()[0]
            pending=db.execute('''select count(*) from balance_projection_state where ledger_id=%s
                and last_applied_event_id<%s''',(lid,event)).fetchone()[0]
            check('committed first batch retains event needed by later periods',pending>0 and db.execute(
                'select last_applied_event_id>=%s from balance_projection_state where ledger_id=%s and period_id=%s',
                (event,lid,periods[0]['id'])).fetchone()[0])
            # Execute the actual cleanup SQL restricted to this fixture event only.
            source=(ROOT/'src/main/java/com/example/accounting/reporting/internal/persistence/JdbcBalanceProjectionRepository.java').read_text()
            cleanup=source.split('public int cleanupAppliedEvents')[1].split('jdbc.update("""')[1].split('"""')[0]
            cleanup=cleanup.replace('where e.created_at < ?',f'where e.id = {int(event)} and e.created_at < ?').replace('?', '%s')
            removed=db.execute(cleanup,('2100-01-01',1000)).rowcount
            check('cleanup cannot remove event after only source period consumption',removed==0)
            post(selected[2:],33,0)
        reconcile(db,lid,'new earlier event between committed batches')
        check('cleanup removes scope only after every later period consumes it',db.execute(cleanup,('2100-01-01',1000)).rowcount==1)
        # A role-only reclassification must change operating columns even with zero signed base delta.
        revenue=next(a for a in accounts if a['category']=='OPERATING_REVENUE' and a['isLeaf'] and not a['dimensionRequirements'])
        profit=next(a for a in accounts if a['code'] in ('3103','4103') and a['isLeaf'])
        for account_to_bind in [revenue,profit]:
            api('PATCH',root+'/accounts/'+account_to_bind['id'],{'expectedVersion':account_to_bind['version'],
                'dimensionRequirements':[{'dimensionTypeId':dtype['id'],'required':False}]})
        business=post([selected[1],revenue],100)
        transfer=post([revenue,profit],100)
        reconcile(db,lid,'profit transfer role')
        role_before=db.execute('select accounting_role from voucher where id=%s',(transfer['id'],)).fetchone()[0]
        business=update(business,[selected[1],revenue],101)
        transfer=update(transfer,[revenue,profit],100)
        role_after=db.execute('select accounting_role from voucher where id=%s',(transfer['id'],)).fetchone()[0]
        check('same amounts can change voucher operating role',role_before=='PROFIT_LOSS_TRANSFER' and role_after=='OPERATING')
        reconcile(db,lid,'zero signed delta role reclassification')
        db.execute('''update balance_projection_state set last_applied_event_id=last_enqueued_event_id-1
            where ledger_id=%s''',(lid,))
        reconcile(db,lid,'duplicate consumption is idempotent')
        # Mark an upgrade-era dirty state unsafe; even newer LOCAL events cannot hide its lost old scope.
        db.execute('update balance_projection_state set local_scope_ready=false where ledger_id=%s',(lid,))
        sibling=update(sibling,selected[:2],19,1)
        wait_failed(db,lid)
        check('unsafe legacy state explicitly requires recovery',db.execute('''select bool_and(last_error_code='BALANCE_PROJECTION_RECOVERY_REQUIRED')
            from balance_projection_state where ledger_id=%s and last_applied_event_id<last_enqueued_event_id''',(lid,)).fetchone()[0])
        job=api('POST',root+'/balance-rebuilds',{'reason':'R09 independent full-rebuild comparison'},202)
        for _ in range(400):
            status=api('GET',root+'/balance-rebuilds/'+job['id'])
            if status['status']=='SUCCEEDED': break
            assert status['status']!='FAILED',status
            time.sleep(.05)
        else: raise AssertionError('full rebuild timeout')
        reconcile(db,lid,'explicit full rebuild remains equivalent')
        archive=api('GET',root+'/backup')
        restored=api('POST','/ledger-restores',expected=201,files={'file':('r09.aibackup',archive,'application/zip')},
            data={'name':'R09-restored-'+str(uuid.uuid4())})
        restored_lid=restored['id']; restored_root='/ledgers/'+restored_lid
        reconcile(db,restored_lid,'restore initializes both projections from facts')
        restored_voucher=str(db.execute("select id from voucher where ledger_id=%s and status='POSTED' order by voucher_date,created_at limit 1",(restored_lid,)).fetchone()[0])
        current=api('GET',restored_root+'/vouchers/'+restored_voucher)
        restored_lines=[{'accountId':l['accountId'],'side':l['side'],'currency':l['currency'],'originalAmount':'71',
            'exchangeRate':str(l['exchangeRate']),'dimensions':[{'dimensionTypeId':d['dimensionTypeId'],
                'dimensionValueId':d['dimensionValueId']} for d in l['dimensions']]} for l in current['lines']]
        api('PUT',restored_root+'/vouchers/'+restored_voucher,{'expectedVersion':current['version'],
            'periodId':current['periodId'],'voucherDate':current['voucherDate'],'voucherType':'记',
            'voucherNumber':current['voucherNumber'],'lines':restored_lines})
        reconcile(db,restored_lid,'restored ledger resumes local updates')
        evidence={'time':datetime.now().isoformat(),'ledgerId':lid,'restoredLedgerId':restored_lid,'checks':checks,'count':len(checks)}
        (ROOT/'docs/plans/execution-records/evidence/r09-correctness.json').write_text(json.dumps(evidence,indent=2)+'\n')
        print(json.dumps(evidence),flush=True)


if __name__=='__main__': main()
