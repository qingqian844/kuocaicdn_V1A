import {test} from 'node:test'
import assert from 'node:assert/strict'
import {actors,fixture,makeConfig} from './fixtures/relay.mjs'
import {statement,view} from '../../main/resources/kuocai-relay-worker/app/management.mjs'
import {dayKey} from '../../main/resources/kuocai-relay-worker/app/core.mjs'

async function start(t,cfg){
  const f=await fixture({cfg})
  t.after(f.close)
  return f
}
test('month totals use submission time in Beijing, pending and final are never counted together',async t=>{
  const f=await start(t)
  const db=f.db,c=actors.user,auth='Bearer '+f.issued.user.token
  const chat=db.get("SELECT * FROM models WHERE type='chat'")
  const image=db.get("SELECT * FROM models WHERE type='drawing'")
  const now=Date.now(),month=dayKey(now).slice(0,7)
  const boundary=Date.parse(month+'-01T00:00:00+08:00')
  const old=db.hold(c,auth,image,'/mj/submit/imagine',240000,null,null,boundary-1)
  db.finish(old.id,'done',{cost:240000,units:1},boundary+20)
  const first=db.hold(c,auth,chat,'/v1/chat/completions',99000,null,null,boundary)
  const next=db.hold(c,auth,image,'/mj/submit/imagine',240000,null,null,boundary+10)
  db.finish(first.id,'done',{cost:1001,input:17,output:23},boundary+15)
  const previous=statement(db,c,{month:dayKey(boundary-1).slice(0,7)})
  assert.equal(previous.total.spent,'0.240000')
  const active=statement(db,c,{month})
  assert.deepEqual(active.total,{calls:2,completed:1,pending:1,input:17,output:23,units:0,spent:'0.001001',held:'0.240000'})
  assert.deepEqual(active.items.map(row=>row.model),['kc-chat','kc-draw'])
  db.finish(next.id,'failed')
  assert.equal(statement(db,c,{month}).total.held,'0.000000')
  assert.equal(statement(db,c,{month}).total.spent,'0.001001')
})
test('the signed-in account gets its own breakdown only, without token names, prompts, or balances',async t=>{
  const f=await start(t)
  const query=(user='user',month=null)=>f.call('/ai-relay/manage',{body:{action:'statement.list',month},user})
  const body={model:'kc-chat',messages:[{role:'user',content:'local message only'}]}
  assert.equal((await f.call('/v1/chat/completions',{body})).status,200)
  const report=await query()
  assert.equal(report.status,200)
  assert.equal(report.json.total.spent,'0.000406')
  assert.equal(report.json.total.completed,1)
  for(const target of [actors.user.balance,'local message only',f.issued.user.id,f.issued.user.token,'本机联调'])assert(!report.text.includes(target))
  assert.deepEqual((await query('second')).json.items,[])
  assert.deepEqual((await query('admin')).json.items,[])
  for (const value of ['2026-00','2026-13','26-03',2026,'','anything'])assert.equal((await query('user',value)).status,400)
})
test('idempotency identifiers are not stored in clear text, replay still matches',async t=>{
  const f=await start(t)
  const id='example-correlation-id'
  const submit=()=>f.call('/mj/submit/imagine',{headers:{'Idempotency-Key':id},body:{prompt:'local test'}})
  const first=await submit()
  assert.equal(first.status,200)
  const row=f.db.get('SELECT idem,fingerprint FROM runs WHERE id=?',first.json.result)
  assert(!JSON.stringify(row).includes(id))
  assert.notEqual(row.idem,row.fingerprint)
  assert.equal((await submit()).json.result,first.json.result)
  assert.equal(f.db.total(actors.user.actor).calls,1)
})
test('four labels preserve native product policies with a distinct derived professional label',async t=>{
  const f=await start(t,makeConfig())
  for(const [edition,profile,shown]of [['open-source','open-k3','open-source'],['professional','professional','professional'],
    ['channel','channel','channel'],['professional','channel-professional','channel-professional']]){
    Object.assign(f.db.config,{edition,profile})
    const data=view(f.db,actors.user)
    assert.equal(data.edition,edition);assert.equal(data.profile,shown)
  }
})
test('charged models cannot go past zero or negative native balances',async t=>{
  const f=await start(t)
  for(const balance of ['0.000000','-10.000000']){
    const result=await f.call('/mj/submit/imagine',{body:{prompt:'drawing'},headers:{'X-KC-Balance':balance}})
    assert.equal(result.status,402)
    assert.equal(result.json.error.code,'balance_limit')
  }
  assert.equal(f.db.total(actors.user.actor).calls,0)
})

test('a failed transaction restores both the ledger and all three quota counters',async t=>{
  const f=await start(t)
  const db=f.db,auth='Bearer '+f.issued.user.token
  const m=db.get("SELECT * FROM models WHERE name='kc-chat'")
  const run=db.hold(actors.user,auth,m,'/v1/chat/completions',3900,null,null)
  const saved=db.all('SELECT * FROM totals ORDER BY scope,subject,period')
  assert.equal(saved.length,3)
  assert.throws(()=>db.tx(()=>{
    assert(db.finish(run.id,'done',{cost:3700,input:80,output:12}))
    assert.equal(db.total('6').spent,3700)
    throw Error('abort local test')
  }),/abort local test/)
  assert.equal(db.get('SELECT status FROM runs WHERE id=?',run.id).status,'held')
  assert.deepEqual(db.all('SELECT * FROM totals ORDER BY scope,subject,period'),saved)
  assert(db.finish(run.id,'failed'))
  assert.equal(db.total('6').reserved,0)
  assert.equal(db.tokenTotal(f.issued.user.id).spent,0)
})
test('pre-summary ledgers are backfilled once, including day boundaries, pending work and revocations',async t=>{
  const {mkdtempSync,rmSync}=await import('node:fs')
  const {tmpdir}=await import('node:os')
  const {join}=await import('node:path')
  const {Store}=await import('../../main/resources/kuocai-relay-worker/app/store.mjs')
  const {seed}=await import('./fixtures/relay.mjs')
  const {change}=await import('../../main/resources/kuocai-relay-worker/app/management.mjs')
  const dir=mkdtempSync(join(tmpdir(),'usage-backfill-'))
  t.after(()=>rmSync(dir,{force:true,recursive:true}))
  const file=join(dir,'empty.db'),cfg=makeConfig()
  const db=new Store(file,cfg)
  const keys=seed(db).issued
  const m=db.get("SELECT * FROM models WHERE name='kc-chat'")
  const ms=Date.now()
  const hold=(who,amount,time)=>db.hold(actors[who],'Bearer '+keys[who].token,m,'/v1/chat/completions',amount,null,null,time)
  const older=hold('user',220,ms-86400000)
  db.finish(older.id,'done',{cost:152,input:3,output:5})
  const current=hold('user',321,ms)
  const other=hold('second',540,ms)
  db.finish(other.id,'done',{cost:317,units:1})
  change(db,actors.second,{action:'token.revoke',id:keys.second.id})
  // Build a disposable pre-counter schema without touching a site.
  db.db.exec('DROP TRIGGER record_hold; DROP TRIGGER record_finish; DROP TABLE totals;')
  db.close()
  for(let n=0;n<2;n++){
    const restored=new Store(file,cfg)
    try{
      assert.deepEqual({...restored.total('6')},{spent:152,reserved:321,calls:2,tokens:8,pieces:0})
      assert.equal(restored.total('6',dayKey(ms)).calls,1)
      assert.equal(restored.total('6',dayKey(ms-86400000)).tokens,8)
      assert.equal(restored.total('7').pieces,1)
      assert.equal(restored.tokenTotal(keys.second.id).spent,317)
      if(n===1) {
        restored.finish(current.id,'done',{cost:300,input:12,output:3})
        assert.deepEqual({...restored.total('6')},{spent:452,reserved:0,calls:2,tokens:23,pieces:0})
        assert.deepEqual({...restored.tokenTotal(keys.user.id)},{...restored.total('6')})
      }
    }finally{restored.close()}
  }
})
