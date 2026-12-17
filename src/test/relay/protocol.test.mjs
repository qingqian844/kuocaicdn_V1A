import {test} from 'node:test'
import assert from 'node:assert/strict'
import {Readable} from 'node:stream'
import {setTimeout as delay} from 'node:timers/promises'
import {fixture,simulator,asJson,stream,makeConfig,actors,makeToken} from './fixtures/relay.mjs'
import {checkConfig,publicAddress} from '../../main/resources/kuocai-relay-worker/app/upstream.mjs'
import {change,view} from '../../main/resources/kuocai-relay-worker/app/management.mjs'
import {randomKey} from '../../main/resources/kuocai-relay-worker/app/core.mjs'
const chat='/v1/chat/completions',body={model:'kc-chat',messages:[{role:'user',content:'中文消息'}]}
const api=async(t,params={})=>{
  const f=await fixture(params)
  t.after(f.close)
  return f
}
const status=(response,expected,code=null)=>{
  assert.equal(response.status,expected,JSON.stringify([response.status,response.json?.error?.code]))
  if(code)assert.equal(response.json?.error?.code,code)
}
const usage=f=>f.db.wallet(actors.user)

test('upstream config enforces HTTPS bases, approved protocols, host profile and simulation',()=>{
  const c=makeConfig(),e=c.targets[0]
  for(const base of ['http://models.example.com','https://127.0.0.1:8096','https://invalid.example.com/api?key=1',
    'https://api.example.org/#fragment','https://cdn.example.org/v1','https://models.example.org/v1/','https://models.local/v1']) {
    assert.throws(()=>checkConfig({...c,targets:[{...e,base}]}))
  }
  for (const changes of [{mode:'live'},{master:c.bridge},{port:42},{targets:[e,e]},{targets:[{...e,protocol:'other'}]},
    {edition:'channel',targets:[{...e,scope:'direct'}]},{edition:'channel',targets:[{...e,base:'https://api.openai.com/v1'}]}])assert.throws(()=>checkConfig({...c,...changes}))
  assert.equal(checkConfig({...c,edition:'channel'}).edition,'channel')
})
test('upstream delivery only uses public addresses',()=>{
  for (const ip of ['127.0.0.1','0.0.0.0','10.1.7.2','100.75.1.1','169.254.1.1','192.0.2.4','198.18.0.1','172.18.0.2','::1','::ffff:127.0.0.1','fc00::1','2001:db8::2','fe80::2','unresolvable'])
    assert(!publicAddress(ip))
  for (const ip of ['1.1.1.1','2606:4700:4700::1111'])assert(publicAddress(ip))
})
test('bridge checks the host, build, edition and private transport key',async t=>{
  const f=await api(t)
  for(const k of ['X-KC-Bridge','X-KC-Site','X-KC-Build','X-KC-Edition'])
    status(await f.call('/ai-relay/state',{headers:{[k]:'wrong'}}),403,'host_required')
  status(await f.call('/v1/models',{key:'sk-kc-'+randomKey()}),401)
  status(await f.call('/v1/models',{key:f.issued.second.token}),403)
  status(await f.call('/ai-relay/manage',{body:{action:'channel.check',id:f.channels[0].id}}),403)
  status(await f.call('/internal/owner',{headers:{'X-KC-Bridge':'wrong'}}),403)
  status(await f.call('/v1/unknown'),404)
})
test('token scopes, API model discovery, no site balance in usage data',async t=>{
  const f=await api(t),key=change(f.db,actors.user,makeToken(['kc-vector'])).token
  const models=await f.call('/v1/models',{key})
  assert.deepEqual(models.json.data.map(x=>x.id),['kc-vector'])
  status(await f.call(chat,{key,body}),403,'model_denied')
  const info=(await f.call('/v1/usage',{key})).json
  assert.equal(info.scope,'token');assert(!('balance'in info))
  status(await f.call(chat,{body,user:'empty'}),403,'account_unavailable')
})
test('approved model alias is mapped, request price is charged only once',async t=>{
  let selected
  const f=await api(t,{transport:simulator({capture:req=>{selected=req}})})
  const headers={'Idempotency-Key':'original-call-1'}
  const r=await f.call(chat,{body,headers})
  status(r,200)
  assert.equal(selected.target.id,'main')
  assert.equal(selected.body.model,'main-chat')
  assert.notEqual(selected.secret,f.issued.user.token)
  assert.equal(selected.body.max_tokens,1024)
  assert.equal(r.json.model,'kc-chat')
  assert.equal(r.headers.get('x-kuocai-settlement'),'simulation')
  assert(!r.text.includes(selected.secret))
  assert.equal(usage(f).spent,'0.000406')
  status(await f.call(chat,{body,headers}),409,'request_already_seen')
  status(await f.call(chat,{body:{...body,max_tokens:28},headers}),409,'idempotency_conflict')
  assert.equal(usage(f).calls,1)
  assert(!JSON.stringify(view(f.db,actors.user)).includes('中文消息'))
})
test('client and upstream settings may not override shared context or callbacks',async t=>{
  const f=await api(t)
  for(const extra of [{messages:[]},{model:'kc-image'},{max_tokens:5000},{max_tokens:1,max_completion_tokens:2},
    {messages:[{role:'user',content:[{type:'input_file',file_id:'example'}]}]},{admin:true},{notifyHook:'https://request.example'},{tools:[{type:'web_search'}]},{n:5}])
    status(await f.call(chat,{body:{...body,...extra}}),400)
  assert.equal(usage(f).calls,0)
})
test('four service protocols accept standard requests and keep their own fields',async t=>{
  const list=[]
  const f=await api(t,{transport:simulator({capture:d=>list.push(d)})})
  const requests=[['/v1/responses',{model:'kc-chat',input:'Hello',store:true}],['/v1/messages',{model:'kc-claude',messages:body.messages}],
    ['/v1/embeddings',{model:'kc-vector',input:['你好','测试']}],['/v1/images/generations',{model:'kc-image',prompt:'山谷',n:2}]]
  for(const [path,data]of requests)status(await f.call(path,{body:data}),200)
  assert.deepEqual(list.map(c=>c.path),['/responses','/messages','/embeddings','/images/generations'])
  assert.equal(list[0].body.store,false);assert.equal(list[1].target.protocol,'anthropic')
  assert.equal(usage(f).pieces,1);assert.equal(usage(f).tokenCount,237);assert.equal(usage(f).held,'0.000000')
})
for(const [path,payload,last]of [[chat,body,'[DONE]'],['/v1/responses',{model:'kc-chat',input:'test'},'response.completed'],['/v1/messages',{...body,model:'kc-claude'},'message_stop']]) {
  test('split UTF-8 and split CRLF SSE frames '+path,async t=>{
    const f=await api(t)
    const r=await f.call(path,{body:{...payload,stream:true}})
    status(r,200)
    assert.match(r.headers.get('content-type'),/^text\/event-stream/)
    assert(r.text.includes('你好')&&r.text.includes(last)&&!r.text.includes('main-chat'))
    assert.equal(usage(f).tokenCount,103);assert.equal(usage(f).spent,'0.000406')
    assert.equal(usage(f).held,'0.000000')
  })
}
test('malformed stream never reissues a request or settles partial usage',async t=>{
  let count=0
  const f=await api(t,{transport:async()=>{count++;return stream([{choices:[{delta:{content:'before'}}]},'broken'])}})
  const reply=await f.call(chat,{body:{...body,stream:true}})
  assert(reply.text.includes('event: error')&&reply.text.includes('invalid_stream'))
  assert.equal(count,1);assert.equal(usage(f).spent,'0.000000');assert.equal(usage(f).held,'0.000000')
  assert.equal(view(f.db,actors.user).logs.items[0].status,'failed')
})
test('response without usage is explicitly estimated and bounded',async t=>{
  const f=await api(t,{transport:async()=>asJson({choices:[{message:{content:'示例'}}]})})
  status(await f.call(chat,{body}),200)
  const log=view(f.db,actors.user).logs.items[0]
  assert.equal(log.mode,'estimate');assert(log.input>0&&log.output>0)
})
test('priority, capacity refusal, failover and cooling',async t=>{
  const used=[],ok=simulator()
  const f=await api(t,{transport:async r=>{
    used.push(r.target.id);return r.target.id==='main'?asJson({error:{message:'内部信息'}},429):ok(r)
  }})
  for(let i=0;i<2;i++)status(await f.call(chat,{body}),200)
  assert.deepEqual(used,['main','backup','backup'])
  assert.equal(usage(f).calls,2)
  assert.equal(usage(f).spent,'0.000812')
  const a=view(f.db,actors.admin)
  assert(a.channels.find(x=>x.target==='main').cooldown>Date.now())
  assert.equal(a.logs.items.length,0)
})
test('weighted selection at equal priority and bounded active requests',async t=>{
  const f=await api(t,{random:()=>0})
  f.db.run('UPDATE channels SET priority=10')
  const selected=f.engine.router.take('kc-chat',new Set())
  f.engine.router.choose=upper=>upper-1
  const other=f.engine.router.take('kc-chat',new Set())
  assert.notEqual(selected.id,other.id)
  f.engine.router.inflight.set(other.id,other.concurrency)
  assert.equal(f.engine.router.take('kc-chat',new Set()).id,selected.id)
})
test('no retry on uncertain transport failures; errors and request data not reflected',async t=>{
  let n=0
  const f=await api(t,{transport:async()=>{n++;throw Error('test-only-upstream-secret')}})
  const r=await f.call(chat,{body})
  status(r,502,'upstream_transport')
  assert(!r.text.includes('test-only-upstream-secret'))
  assert.equal(n,1);assert.equal(usage(f).held,'0.000000')
})
test('concurrent requests cannot spend the same budget twice',async t=>{
  let arrived=0
  const f=await api(t,{transport:simulator({delay:80,capture:()=>arrived++})})
  change(f.db,actors.user,{action:'budget.set',daily:'0.24'})
  const op=()=>f.call('/v1/images/generations',{body:{model:'kc-image',prompt:'模拟图片'}})
  const results=await Promise.all([op(),op(),op(),op()])
  assert.deepEqual(results.map(x=>x.status).sort(),[200,402,402,402])
  assert.equal(arrived,1);assert.equal(usage(f).spent,'0.240000');assert.equal(usage(f).held,'0.000000')
  assert.equal(usage(f).balance,actors.user.balance)
})
test('channel check lists mapped models only, no paid image test',async t=>{
  const requests=[]
  const f=await api(t,{transport:simulator({capture:r=>requests.push(r.path)})})
  const probe=id=>f.call('/ai-relay/manage',{user:'admin',body:{action:'channel.check',id}})
  const result=await probe(f.channels[0].id)
  status(result,200);assert.equal(result.json.available.length,3)
  status(await probe(f.channels[2].id),400)
  assert.deepEqual(requests,['/models'])
})
test('provider rejects without echoing response details or making a second paid image',async t=>{
  let n=0
  const f=await api(t,{transport:async()=>{n++;return asJson({error:'do-not-reflect'},503)}})
  const r=await f.call('/v1/images/generations',{body:{model:'kc-image',prompt:'sample'}})
  status(r,502)
  assert.equal(n,1);assert(!r.text.includes('do-not-reflect'))
  assert.equal(usage(f).held,'0.000000')
})
test('client disconnect during a stream releases the hold without a replay',async t=>{
  let seen=0
  const f=await api(t,{transport:async(q)=>{
    seen++
    const first={choices:[{delta:{content:'预览'}}],model:'main-chat'}
    const body=Readable.from((async function*(){
      yield Buffer.from('data: '+JSON.stringify(first)+'\n\n')
      await new Promise(resolve=>{if(q.signal.aborted)resolve();else q.signal.addEventListener('abort',resolve,{once:true})})
      throw Error('closed')
    })())
    return {body,type:'text/event-stream',status:200}
  }})
  const cancel=new AbortController()
  const headers={'content-type':'application/json','X-KC-Bridge':f.cfg.bridge,'X-KC-Site':f.cfg.site,'X-KC-Edition':f.cfg.edition,
    'X-KC-Build':f.cfg.build,'X-KC-Admin':'0','X-KC-Actor':'6','X-KC-Balance':'12.000000',authorization:'Bearer '+f.issued.user.token}
  const r=await fetch(f.base+chat,{method:'POST',headers,signal:cancel.signal,body:JSON.stringify({...body,stream:true})})
  assert(!(await r.body.getReader().read()).done)
  cancel.abort()
  for(let i=0;i<40&&usage(f).held!=='0.000000';i++)await delay(10)
  assert.equal(usage(f).held,'0.000000');assert.equal(usage(f).spent,'0.000000');assert.equal(seen,1)
})
