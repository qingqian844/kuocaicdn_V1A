import {test} from 'node:test'
import assert from 'node:assert/strict'
import {mkdtempSync,rmSync} from 'node:fs'
import {tmpdir} from 'node:os'
import {join} from 'node:path'
import {setTimeout as delay} from 'node:timers/promises'
import {Engine} from '../../main/resources/kuocai-relay-worker/app/engine.mjs'
import {Store} from '../../main/resources/kuocai-relay-worker/app/store.mjs'
import {actors,fixture,simulator,makeToken,asJson} from './fixtures/relay.mjs'
import {change,view} from '../../main/resources/kuocai-relay-worker/app/management.mjs'

const user=actors.user
const begin=async(t,opts={})=>{
  const f=await fixture(opts)
  t.after(f.close)
  const create=(headers,body={prompt:'本地绘图'})=>f.call('/mj/submit/imagine',{body,headers})
  const poll=(r,options)=>f.call('/mj/task/'+r+'/fetch',options)
  return {...f,create,poll,wallet:()=>f.db.wallet(user)}
}
test('job receipts are opaque and scoped to original account and original token',async t=>{
  const {db,create,wallet,poll,call}=await begin(t)
  const result=await create()
  const rid=result.json.result
  assert.match(rid,/^r_[a-zA-Z0-9_-]{20}$/)
  assert.equal(wallet().held,'0.240000')
  assert(!result.text.includes('1000000000001'))
  assert.equal((await poll(rid,{user:'second'})).status,404)
  const another=change(db,user,makeToken(['kc-draw']))
  assert.equal((await poll(rid,{key:another.token})).status,404)
  assert.equal((await call('/ai-relay/manage',{user:'second',body:{action:'job.cancel',id:rid}})).status,404)
  const completed=await poll(rid)
  assert.equal(completed.json.status,'SUCCESS')
  assert.equal(completed.json.imageUrl,'https://images.example.org/test.png')
  assert.equal(wallet().spent,'0.240000');assert.equal(wallet().held,'0.000000')
  assert.equal((await poll(rid)).json.status,'SUCCESS');assert.equal(wallet().spent,'0.240000')
  const stored=db.get('SELECT url FROM jobs WHERE id=?',rid).url
  assert(!stored.includes('images.example.org'))
  assert(!JSON.stringify(view(db,actors.admin)).includes('本地绘图'))
  db.expire(Date.now()+8*86400000)
  assert.equal((await poll(rid)).json.imageUrl,null)
})
test('idempotent submit resumes the same task without new holds',async t=>{
  let count=0
  const {create,wallet}=await begin(t,{transport:simulator({capture:()=>count++})})
  const head={'Idempotency-Key':'repeat-drawing'}
  const x=await create(head),y=await create(head),z=await create(head,{prompt:'其他内容'})
  assert.equal(x.json.result,y.json.result);assert.equal(y.json.properties.replayed,true)
  assert.equal(z.status,409);assert.equal(count,1);assert.equal(wallet().held,'0.240000')
})
test('background processing only checks existing IDs, duplicate ticks cannot double settle',async t=>{
  const requests=[]
  const {create,wallet,engine,db}=await begin(t,{transport:simulator({capture:r=>requests.push(r.path),delay:25})})
  const id=(await create()).json.result
  assert.deepEqual(engine.due(),['6'])
  assert.equal(engine.follow(['7']),0)
  assert.equal(engine.follow(['6']),1)
  assert.equal(engine.follow(['6']),0)
  await engine.idle()
  assert.equal(db.job(id,'6').state,'SUCCESS')
  assert.equal(wallet().spent,'0.240000');assert.equal(requests.length,2)
  assert.equal(requests.filter(x=>x.includes('submit')).length,1)
  assert.deepEqual(engine.due(),[])
})
test('server restart recovers existing queued job, no automatic second submission',async t=>{
  const dir=mkdtempSync(join(tmpdir(),'kuocai-jobs-'))
  t.after(()=>rmSync(dir,{recursive:true,force:true}))
  const file=join(dir,'ledger.sqlite')
  const ops=[]
  const local=simulator({capture:r=>ops.push(r.path)})
  const f=await fixture({file,transport:local})
  let id
  try {
    id=(await f.call('/mj/submit/imagine',{body:{prompt:'resume this'}})).json.result
  }finally{await f.close()}
  const db=new Store(file,f.cfg)
  const engine=new Engine(db,local)
  try {
    db.expire()
    assert.deepEqual(engine.due(),['6'])
    engine.follow(['6']);await engine.idle()
    assert.equal(db.job(id,'6').state,'SUCCESS')
    assert.equal(db.wallet(user).spent,'0.240000')
    assert.deepEqual(ops,['/submit/imagine','/task/1000000000001/fetch'])
  }finally{db.close()}
})
test('paid variations and zooms stay on the parent channel, never accept an arbitrary remote id',async t=>{
  const calls=[]
  const {db,create,call,poll,wallet}=await begin(t,{transport:simulator({capture:q=>calls.push(q)})})
  const id=(await create()).json.result
  const adjust=(id,index=2)=>call('/mj/submit/change',{body:{taskId:id,action:'UPSCALE',index}})
  assert.equal((await adjust(id)).status,400)
  await poll(id)
  assert.equal((await adjust('1000000000001')).status,404)
  assert.equal((await adjust(id,0)).status,400)
  const child=await adjust(id)
  assert.equal(child.status,200)
  assert.equal(db.job(child.json.result,'6').channel,db.job(id,'6').channel)
  assert.equal(calls[2].body.taskId,'1000000000001')
  await poll(child.json.result)
  assert.equal(wallet().spent,'0.480000')
})
test('upstream rejection/queue full releases reservation immediately',async t=>{
  const {create,wallet}=await begin(t,{transport:async()=>asJson({code:23,result:'queue'})})
  assert.equal((await create()).status,429)
  assert.equal(wallet().held,'0.000000');assert.equal(wallet().spent,'0.000000')
})
test('upstream task failure releases whole reservation',async t=>{
  const {create,poll,wallet}=await begin(t,{transport:simulator({fail:true})})
  const rid=(await create()).json.result
  assert.equal((await poll(rid)).json.status,'FAILURE')
  assert.equal(wallet().held,'0.000000');assert.equal(wallet().spent,'0.000000')
})
test('in-flight polling cannot undo a user cancellation or an administrator price edit',async t=>{
  const {db,create,engine,wallet}=await begin(t,{transport:simulator({delay:45})})
  const id=(await create()).json.result
  engine.follow(['6'])
  const old=view(db,actors.admin).catalog.find(x=>x.type==='drawing')
  change(db,actors.admin,{...old,action:'model.save',unitRate:'4'})
  change(db,user,{action:'job.cancel',id})
  await engine.idle()
  assert.equal(db.job(id,'6').state,'CANCELLED')
  assert.equal(wallet().spent,'0.000000');assert.equal(wallet().held,'0.000000')
})
test('progress is monotone and pricing frozen at time of original request',async t=>{
  const {db,create,poll,wallet}=await begin(t,{transport:simulator({progress:true})})
  const id=(await create()).json.result
  const first=await poll(id)
  assert.equal(first.json.progress,'45%')
  const m=view(db,actors.admin).catalog.find(x=>x.type==='drawing')
  change(db,actors.admin,{...m,action:'model.save',unitRate:'9.50'})
  db.run('UPDATE jobs SET next=0 WHERE id=?',id)
  assert.equal((await poll(id)).json.status,'SUCCESS')
  assert.equal(wallet().spent,'0.240000')
})
test('poll outage does not duplicate drawing, reservations expire after one hour',async t=>{
  const {db,create,poll,wallet,engine}=await begin(t,{transport:async r=>r.path.startsWith('/submit/')?asJson({code:1,result:'job1'}):asJson({},503)})
  const id=(await create()).json.result
  assert.equal((await poll(id)).status,502)
  assert.equal(wallet().held,'0.240000')
  db.expire(Date.now()+3600100)
  assert.equal(wallet().held,'0.000000');assert.equal(wallet().spent,'0.000000')
  assert.equal(db.job(id,'6').state,'EXPIRED')
  assert.deepEqual(engine.due(),[])
})
test('foreign callback destinations are not accepted, task status is pulled only from the registered service',async t=>{
  let sent=0
  const {create,wallet}=await begin(t,{transport:simulator({capture:()=>sent++})})
  const r=await create(undefined,{prompt:'demo',notifyHook:'https://unexpected.example.org'})
  assert.equal(r.status,400);assert.equal(sent,0);assert.equal(wallet().calls,0)
})
