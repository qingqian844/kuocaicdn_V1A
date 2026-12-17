import {test} from 'node:test'
import assert from 'node:assert/strict'
import {mkdtempSync,rmSync,readFileSync} from 'node:fs'
import {tmpdir} from 'node:os'
import {join} from 'node:path'
import {amount,yuan,micros,price,available,dayKey,randomKey,sign,reveal,parseJSON} from '../../main/resources/kuocai-relay-worker/app/core.mjs'
import {Store} from '../../main/resources/kuocai-relay-worker/app/store.mjs'
import {view,change,logs,listModels} from '../../main/resources/kuocai-relay-worker/app/management.mjs'
import {seed,actors,makeConfig,makeChannel,makeModel,makeToken} from './fixtures/relay.mjs'

const {admin,user,second}=actors
const setup=(t)=>{
  const cfg=makeConfig(),db=new Store(':memory:',cfg)
  t.after(()=>db.close())
  const rows=seed(db)
  const auth='Bearer '+rows.issued.user.token
  let m=db.get('SELECT * FROM models WHERE name=?','kc-chat')
  const hold=(charge,id=null,now=Date.now(),ctx=user)=>db.hold(ctx,auth,m,'/v1/chat/completions',charge,id,id&&'fingerprint',now)
  return {db,cfg,...rows,auth,m,hold}
}
const throwsCode=(code,fn)=>assert.throws(fn,e=>e.code===code)

test('native DECIMAL(20,6) and small charges are exact',()=>{
  assert.equal(yuan(micros('99999999999999.999999')),'99999999999999.999999')
  assert.equal(price({inputRate:1,outputRate:1,unitRate:0},1,2),1)
  assert.equal(price({inputRate:1000001,outputRate:999999,unitRate:0},500000,500000),1000000)
  assert.equal(yuan(amount('0.000001')),'0.000001')
  assert.equal(yuan(available('0.000007',4,2)),'0.000001')
  assert.equal(available('-1.500000',0,0),0n)
})
test('invalid monetary formats are not rounded into a different budget',()=>{
  for(const x of ['0.0000001','1e4','01','1,500',-1,NaN,2,null,'-0','1.2.3',''])throwsCode('invalid_request',()=>amount(x))
})
test('Beijing day boundary, no dependence on machine timezone',()=>{
  assert.equal(dayKey(Date.parse('2026-12-15T15:59:59Z')),'2026-12-15')
  assert.equal(dayKey(Date.parse('2026-12-15T16:00:00Z')),'2026-12-16')
})
test('namespace and startup configuration bound to an isolated persistence file',t=>{
  const dir=mkdtempSync(join(tmpdir(),'relay-check-'))
  t.after(()=>rmSync(dir,{recursive:true,force:true}))
  const file=join(dir,'private.sqlite'),cfg=makeConfig()
  const db=new Store(file,cfg)
  const {issued}=seed(db),auth='Bearer '+issued.user.token
  const secret=randomKey()
  change(db,admin,makeChannel('main',{'kc-chat':'local-chat'},{secret}))
  const row=db.get('SELECT * FROM models WHERE name=?','kc-chat')
  const pending=db.hold(user,auth,row,'/v1/chat/completions',1000,null,null,Date.now()-305000)
  db.close()
  const bin=readFileSync(file)
  for(const raw of [issued.user.token,secret,cfg.master,cfg.bridge]) assert(!bin.includes(raw))
  assert.throws(()=>new Store(file,{...cfg,site:'else.example.org'}))
  assert.throws(()=>new Store(file,{...cfg,master:randomKey()}))
  const db2=new Store(file,cfg)
  try{
    assert.equal(db2.token(auth).owner,user.actor)
    db2.expire()
    assert.equal(db2.get('SELECT status FROM runs WHERE id=?',pending.id).status,'expired')
    assert.equal(db2.wallet(user).available,user.balance)
  }finally{db2.close()}
})
test('regular accounts cannot manage channels, prices or inject identity or charges',t=>{
  const {db}=setup(t)
  for(const body of [makeModel('other'),makeChannel('main',{'kc-chat':'alias'})])
    throwsCode('admin_required',()=>change(db,user,body))
  for(const k of ['actor','owner','userId','balance','admin','cost','spent','credit','mode'])
    throwsCode('invalid_request',()=>change(db,user,{action:'budget.set',daily:'1',[k]:'anything'}))
  const data=view(db,user)
  assert(!data.channels&&!data.targets&&!data.audit)
  assert.equal(data.models.length,5)
})
test('channel secrets bound to the destination, no reflection in admin, audit or user data',t=>{
  const {db,cfg}=setup(t)
  const secret=randomKey()
  const result=change(db,admin,makeChannel('main',{'kc-chat':'new-model'},{secret}))
  const c=db.get('SELECT * FROM channels WHERE id=?',result.id)
  const data=JSON.stringify([view(db,admin),view(db,user)])
  for(const raw of [secret,c.sealed,cfg.bridge,cfg.master])assert(!data.includes(raw))
  const item=view(db,admin).channels.find(r=>r.id===result.id)
  change(db,admin,{...item,action:'channel.save',label:'改名',secret:''})
  const updated=db.get('SELECT * FROM channels WHERE id=?',result.id)
  assert.equal(reveal(cfg.master,updated.id+':'+updated.binding,updated.sealed),secret)
  throwsCode('stale_channel',()=>change(db,admin,{...item,action:'channel.save'}))
  throwsCode('invalid_request',()=>change(db,admin,{...item,updated:updated.updated,target:'backup',action:'channel.save'}))
})
test('model mapping is explicitly registered and protocol compatible',t=>{
  const {db}=setup(t)
  for(const [target,map]of [['unknown',{'kc-chat':'other'}],['main',{'not-registered':'abc'}],['paint',{'kc-chat':'chat'}],['main',{'kc-draw':'paint'}],['main',{}]])
    throwsCode('invalid_request',()=>change(db,admin,makeChannel(target,map)))
  throwsCode('invalid_request',()=>change(db,admin,makeModel('unsupported','voice')))
  const m=view(db,admin).catalog[0]
  change(db,admin,{...m,action:'model.save',active:false})
  assert.equal(listModels(db).length,4)
  throwsCode('stale_model',()=>change(db,admin,{...m,action:'model.save'}))
})
test('new tokens are one-time values, own accounts only, expiry enforced',t=>{
  const {db}=setup(t)
  const now=Date.now(),p=makeToken(['kc-chat'],{expires:now+60000,cap:'10'})
  const k=change(db,user,p,now)
  assert.match(k.token,/^sk-kc-[\w-]{43}$/)
  assert(!JSON.stringify(view(db,user)).includes(k.token))
  assert(!JSON.stringify(view(db,second)).includes(k.id))
  const bearer='Bearer '+k.token
  throwsCode('token_not_found',()=>change(db,second,{...p,id:k.id,active:true}))
  throwsCode('token_not_found',()=>change(db,admin,{action:'token.revoke',id:k.id}))
  throwsCode('invalid_api_key',()=>db.token(bearer,now+60000))
  change(db,user,{action:'token.toggle',id:k.id,active:false})
  throwsCode('invalid_api_key',()=>db.token(bearer))
  change(db,user,{action:'token.toggle',id:k.id,active:true})
  assert.equal(db.token(bearer).owner,user.actor)
  change(db,user,{action:'token.revoke',id:k.id})
  throwsCode('invalid_api_key',()=>db.token(bearer))
  throwsCode('token_not_found',()=>change(db,user,{action:'token.toggle',id:k.id,active:true}))
})
test('a budget is only a limit, never a balance grant',t=>{
  const {db,hold}=setup(t)
  change(db,user,{action:'budget.set',daily:'1000'})
  assert.equal(db.wallet(user).usable,user.balance)
  const attempt=hold(700)
  assert.equal(db.wallet(user).held,'0.000700')
  assert.equal(db.wallet({...user,balance:'0.000600'}).available,'0.000000')
  throwsCode('balance_limit',()=>hold(1,null,Date.now(),{...user,balance:'0.000300'}))
  throwsCode('account_unavailable',()=>hold(0,null,Date.now(),{...user,balance:null}))
  db.finish(attempt.id,'failed')
  assert.equal(db.wallet(user).held,'0.000000')
  assert.equal(db.wallet(user).balance,user.balance)
})
test('daily budget includes pending usage, release on failure, no double settle',t=>{
  const {db,hold}=setup(t)
  change(db,user,{action:'budget.set',daily:'0.001'})
  const a=hold(700)
  throwsCode('daily_limit',()=>hold(301))
  const b=hold(300)
  assert.equal(db.wallet(user).usable,'0.000000')
  assert.equal(db.finish(a.id,'done',{cost:520,mode:'reported'}),true)
  assert.equal(db.finish(a.id,'failed'),false)
  assert.equal(db.finish(b.id,'failed'),true)
  assert.equal(db.wallet(user).usable,'0.000480')
  assert.equal(db.wallet(second).spent,'0.000000')
  assert.equal(db.wallet(user).balance,user.balance)
  change(db,user,{action:'budget.set',daily:'0'})
  throwsCode('daily_limit',()=>hold(1))
})
test('token lifetime cap and server daily limit remain separate',t=>{
  const {db,hold}=setup(t)
  const prev=Date.now()-86400000,a=hold(11999999,null,prev)
  db.finish(a.id,'done',{cost:11999999},prev)
  assert.equal(db.wallet(user).today,'0.000000')
  throwsCode('token_limit',()=>hold(2))
  const b=hold(1)
  db.finish(b.id,'done',{cost:200})
  const entry=logs(db,user).items.find(l=>l.id===b.id)
  assert.equal(entry.mode,'capped')
  assert.equal(entry.cost,'0.000001')
  assert.equal(db.wallet(user).spent,'12.000000')
})
test('independent requests counted once per idempotency key and user scope',t=>{
  const {db,hold}=setup(t)
  const r=hold(11,'run-1')
  throwsCode('request_already_seen',()=>hold(11,'run-1'))
  db.finish(r.id,'failed')
  throwsCode('request_already_seen',()=>hold(11,'run-1'))
  assert.equal(db.wallet(user).calls,1)
})
test('limit request window, then restore capacity',t=>{
  const {db,m}=setup(t)
  const key=change(db,user,makeToken(['kc-chat'],{rpm:1})),now=Date.now()
  const one=ms=>db.hold(user,'Bearer '+key.token,m,'/v1/chat/completions',10,null,null,ms)
  const r=one(now)
  db.finish(r.id,'failed')
  throwsCode('rate_limited',()=>one(now+59999))
  assert(one(now+60000).id)
})
test('JSON API objects reject reserved fields and malformed payloads',()=>{
  for(const x of ['[]','null','{"__proto__":{}}','{"constructor":{}}','{'])throwsCode('invalid_request',()=>parseJSON(x))
})
