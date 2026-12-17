// Reproducible local load sample. Timings describe this run only, not an SLA.
import assert from 'node:assert/strict'
import {seed,makeConfig,actors} from './fixtures/relay.mjs'
import {Store} from '../../main/resources/kuocai-relay-worker/app/store.mjs'
import {view,statement,usageRange} from '../../main/resources/kuocai-relay-worker/app/management.mjs'
import {dayKey} from '../../main/resources/kuocai-relay-worker/app/core.mjs'
const db=new Store(':memory:',makeConfig())
const keys=seed(db),now=Date.now(),N=50000
const stmt=db.db.prepare("INSERT INTO runs(id,owner,token,model,route,day,started,status,held) VALUES(?,?,?,?,?,?,?,'held',?)")
db.tx(()=>{
  for(let i=0;i<N;i++){
    const stamp=now-100000-12000*i
    stmt.run('test-'+i,'6',keys.issued.user.id,'kc-chat','/v1/chat/completions',dayKey(stamp),stamp,100)
  }
  db.run("UPDATE runs SET held=0,cost=8,input=31,output=2,status='done'")
})
const auth='Bearer '+keys.issued.user.token,model=db.get("SELECT * FROM models WHERE name='kc-chat'")
const sample=fn=>{
  const list=[]
  for(let i=0;i<20;i++) {
    const t=performance.now()
    fn()
    list.push(performance.now()-t)
  }
  list.sort((a,b)=>a-b)
  return {medianMs:+list[9].toFixed(3),p95Ms:+list[18].toFixed(3)}
}
const holdFinish=sample(()=>{
  const x=db.hold(actors.user,auth,model,'/v1/chat/completions',500,null,null)
  db.finish(x.id,'done',{cost:12})
})
const dashboard=sample(()=>{
  const state=view(db,actors.user)
  assert.equal(state.wallet.spent,'0.400240')
  assert.equal(state.wallet.held,'0.000000')
  assert.equal(state.tokens[0].calls,N+20)
})
const usage=sample(()=>{
  const r=usageRange(db,actors.user,{model:'kc-chat',start:dayKey(now-30*86400000),end:dayKey(now)},now)
  assert.equal(r.total.calls,N+20)
  assert.equal(r.total.spent,'0.400240')
  assert.equal(r.items.length,20)
  assert.equal(r.more,true)
})
assert.equal(db.get('SELECT sum(cost) s FROM runs').s,db.total('6').spent)
assert.equal(db.total('6').tokens,N*33)
assert.equal(db.tokenTotal(keys.issued.user.id).spent,400240)
assert.deepEqual(statement(db,actors.second,{}).items,[])
assert.equal(db.get('PRAGMA integrity_check').integrity_check,'ok')
db.close()
console.log(JSON.stringify({history:N,iterations:20,node:process.versions.node,engine:'SQLite :memory:',holdFinish,dashboard,usage,correct:true},null,2))
