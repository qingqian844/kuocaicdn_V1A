import {test} from 'node:test'
import assert from 'node:assert/strict'
import {createServer} from 'node:http'
import {once} from 'node:events'
import {execFile} from 'node:child_process'
import {promisify} from 'node:util'
import {actors,fixture,makeModel,makeChannel,makeToken,simulator} from './fixtures/relay.mjs'
import {seedProfiles} from './fixtures/models.mjs'
import {listModels,view,change,usageRange,statement} from '../../main/resources/kuocai-relay-worker/app/management.mjs'
import {normalizeProfile} from '../../main/resources/kuocai-relay-worker/app/profiles.mjs'
import {amount,price,dayKey} from '../../main/resources/kuocai-relay-worker/app/core.mjs'
import {prepare} from '../../main/resources/kuocai-relay-worker/app/protocol.mjs'
import {profileOf,description,filterModels,features,versions,picks,scenesIn,related,tokenScopes,io,
  rateLabel,estimate,routes,languages,defaultPrompt,requestBody,apiExample,byPiece} from '../../main/resources/static/common/kuocai-relay/K3.0.1/model-spec.js'
import {dates} from '../../main/resources/static/common/kuocai-relay/K3.0.1/usage.js'
import {targetHash} from '../../main/resources/static/common/kuocai-relay/K3.0.1/market.js'

const startTest=async(t,withProfiles=false,options={})=>{
  const f=await fixture(options)
  t.after(f.close)
  if(withProfiles)seedProfiles(f.db)
  return f
}
const lookup=(db,name='kc-chat')=>db.get('SELECT * FROM models WHERE name=?',name)
const edit=(db,profile,name='kc-chat')=>({action:'model.profile',profile,name,updated:lookup(db,name).updated})
const basic={vendor:'本机测试',title:'文档助手',version:'2',family:'问答',context:8192,maxInput:6144,
  recommendations:{document:'适合提炼文档要点。'}}
const reject=action=>assert.throws(action,{code:'invalid_request'})

test('unenriched models remain available without inventing specifications or recommendations',async t=>{
  const {db}=await startTest(t)
  const all=view(db,actors.user).models
  assert.deepEqual(all,listModels(db))
  assert.deepEqual(scenesIn(all),[])
  for(const m of all){
    assert.deepEqual(profileOf(m),{})
    assert.equal(versions(m,all).length,0)
    assert(description(m))
    assert.equal(features(m).length,1)
  }
  assert.equal(targetHash('models'),'#models')
  assert.equal(targetHash('play','A/B+C:1.0@cdn'),'#play?m=A%2FB%2BC%3A1.0%40cdn')
})

test('site administrators can publish and clear public details, readers cannot change the price, scope or catalog',async t=>{
  const {db,call}=await startTest(t)
  const original=lookup(db)
  const p=edit(db,basic)
  const write=(body,user)=>call('/ai-relay/manage',{body,user})
  assert.equal((await write(p)).status,403)
  assert.equal((await write({...p,admin:true})).status,400)
  assert.equal((await write(p,'admin')).status,200)
  const row=view(db,actors.user).models.find(m=>m.name===p.name)
  assert.deepEqual(row.profile,basic)
  const {updated,...other}=lookup(db)
  assert(updated>original.updated)
  assert.deepEqual({...other,updated:original.updated},{...original})
  assert.equal((await write(p,'admin')).status,409)
  const user=(await call('/ai-relay/state')).json
  const admin=(await call('/ai-relay/state',{user:'admin'})).json
  assert.equal(user.catalog,undefined)
  assert.equal(admin.audit[0].event,'model.profile')
  assert.equal(admin.catalog.find(m=>m.name===p.name).profile.title,basic.title)
  change(db,actors.admin,edit(db,{}))
  assert.deepEqual(view(db,actors.user).models,listModels(db))
  assert.equal(db.get('SELECT count(*) n FROM model_profiles').n,0)
})

test('saving prices preserves details, validates limits, rejects concurrent edits and rolls back the whole write',async t=>{
  const {db}=await startTest(t)
  const old=lookup(db)
  change(db,actors.admin,edit(db,basic),old.updated)
  assert.throws(()=>change(db,actors.admin,makeModel('kc-chat','chat',{updated:old.updated})),{code:'stale_model'})
  const updated=lookup(db).updated
  const priceChange=makeModel('kc-chat','chat',{updated,inputRate:'0.88',maxOutput:9000})
  reject(()=>change(db,actors.admin,priceChange))
  assert.equal(lookup(db).updated,updated)
  assert.equal(lookup(db).inputRate,old.inputRate)
  change(db,actors.admin,{...priceChange,maxOutput:8000})
  assert.deepEqual(view(db,actors.admin).catalog.find(m=>m.name==='kc-chat').profile,basic)
  const sameVersion=makeModel('new-chat','chat',{profile:basic})
  assert.throws(()=>change(db,actors.admin,sameVersion),{code:'duplicate_version'})
  assert.equal(lookup(db,'new-chat'),undefined)
  change(db,actors.admin,{...sameVersion,profile:{...basic,version:'10'}})
  assert.equal(lookup(db,'new-chat').active,1)
})

test('public text fields and capabilities are bounded, typed and specific to each interface',()=>{
  const m=makeModel()
  for(const invalid of [null,[],{privateKey:'no'},{title:'<b>标题</b>'},{vendor:'a\nb'},{language:'\u2066'},{license:3},
    {notice:'x'.repeat(261)},{summary:'sk-kc-test'},{description:'x\n'.repeat(14)},{family:'单独系列'},
    {context:1024},{context:5000,maxInput:5001},{maxInput:3.5},{context:Infinity},{maxInput:'4096'},
    {capabilities:'vision'},{capabilities:['size']},{capabilities:['parallel']},{recommendations:{art:'画图'}},
    {recommendations:{support:' '}},{recommendations:{vision:'没有勾选能力'}},{recommendations:[]}]){
    reject(()=>normalizeProfile(invalid,m))
  }
  for(const type of ['image','drawing'])reject(()=>normalizeProfile({context:1024},{type}))
  reject(()=>normalizeProfile({capabilities:['json']},{type:'claude'}))
  assert.deepEqual(normalizeProfile({capabilities:['tools','parallel','tools'],description:' 第一段 \r\n 第二段 '},m),
    {capabilities:['tools','parallel'],description:'第一段\n第二段'})
  assert.deepEqual(normalizeProfile({capabilities:['vision'],recommendations:{vision:'图表'}},m).recommendations,{vision:'图表'})
})

test('inactive, unrouted and disconnected models are invisible, upstream names never enter the public profile',async t=>{
  const {db,call,issued}=await startTest(t,true)
  const write=p=>change(db,actors.admin,p)
  write(makeModel('paused','chat',{active:false,profile:{title:'已下架'}}))
  write(makeModel('no-channel','chat',{profile:{title:'未配置'}}))
  write(makeChannel('main',{paused:'staging-model'}))
  const initial=(await call('/ai-relay/state')).json
  assert.equal(initial.models.length,7)
  assert.equal(view(db,actors.admin).catalog.length,9)
  for(const secret of ['未配置','已下架','staging-model','main-chat','demo-chat-v1','默认线路','main.example.org',issued.user.token]){
    assert(!JSON.stringify(initial).includes(secret))
  }
  const api=await call('/v1/models')
  assert.equal(api.json.data.length,5)
  assert(!api.text.includes('云帆')&&!api.text.includes('kc-chat-v1'))
  assert(api.json.data.every(m=>!Object.hasOwn(m,'profile')))
  const c=view(db,actors.admin).channels.find(c=>c.mapping['kc-reason'])
  write({...c,action:'channel.save',active:false})
  const next=view(db,actors.user)
  assert.equal(next.models.length,5)
  assert.equal(picks(next.models,'reasoning').length,0)
  assert.equal(versions(next.models.find(m=>m.name==='kc-chat'),next.models).length,1)
})

test('featured scenes, classifications, multilingual search, version choices and related models follow real metadata',async t=>{
  const {db}=await startTest(t,true)
  const {models:a}=view(db,actors.user)
  const find=name=>a.find(m=>m.name===name)
  assert.equal(scenesIn(a).length,8)
  assert.equal(picks(a,'support').length,3)
  assert.equal(filterModels(a,{q:'  FlAsH '})[0].name,'kc-chat')
  assert.equal(filterModels(a,{q:'检索',vendor:'括彩实验室',kind:'vector'}).length,1)
  assert.equal(filterModels(a,{kind:'text'}).length,4)
  assert.equal(filterModels(a,{kind:'vision'}).length,2)
  assert.equal(filterModels(a,{order:'context'})[0].name,'kc-reason')
  assert.equal(filterModels(a,{order:'price',kind:'text'})[0].name,'kc-chat-v1')
  assert.deepEqual(filterModels(a,{q:'图像生成',kind:'vector'}),[])
  assert.deepEqual(versions(find('kc-chat-v1'),a).map(m=>m.name),['kc-chat','kc-chat-v1'])
  assert.deepEqual(io(find('kc-reason')),['文本、图片','文本'])
  assert.deepEqual(related(find('kc-image'),a).map(m=>m.name),['kc-draw'])
  assert.deepEqual(related(find('kc-vector'),a),[])
})

test('authorized filter uses only current account scopes and ignores expired, paused and revoked tokens',async t=>{
  const {db,issued}=await startTest(t,true)
  const ctx=actors.user,id=issued.user.id
  const list=()=>{const {tokens,models,now}=view(db,ctx);return filterModels(models,{access:true},tokens,now).map(m=>m.name)}
  assert.equal(list().length,5)
  change(db,ctx,{action:'token.toggle',id,active:false})
  assert.deepEqual(list(),[])
  const added=change(db,ctx,makeToken(['kc-chat-v1'],{expires:Date.now()+60000}))
  assert.deepEqual(list(),['kc-chat-v1'])
  const {models,tokens}=view(db,ctx)
  assert.deepEqual(tokenScopes(models.find(m=>m.name==='kc-chat-v1'),tokens,Date.now()+60001),[])
  change(db,ctx,{action:'token.revoke',id:added.id})
  assert.deepEqual(list(),[])
})

test('per-thousand rates preserve tiny fractions, and fee quotes match integer settlement exactly',()=>{
  assert.equal(rateLabel('0.000001',true),'¥0.000000001')
  assert.equal(rateLabel('2.400000',true),'¥0.0024')
  assert.equal(rateLabel('0.000000'),'¥0.00')
  for(const rate of ['0','0.000001','0.003456','2.40','999999.999999']){
    const m=makeModel('m','chat',{maxOutput:131072,inputRate:rate,outputRate:rate})
    const stored={inputRate:amount(rate),outputRate:amount(rate),unitRate:0}
    for(const [input,output]of [[0,0],[1,0],[50,321],[1000,256],[1e9,131072]]){
      assert.equal(amount(estimate(m,{input,output}).slice(1),Number.MAX_SAFE_INTEGER),price(stored,input,output))
    }
  }
  const chat=makeModel('m','chat',{profile:basic})
  assert.equal(estimate(chat,{input:1000,output:256}),'¥0.004858')
  for(const item of [{input:6145},{input:6144,output:2049},{output:4097},{input:1.2},{output:-1},{input:NaN}])assert.equal(estimate(chat,item),null)
  assert.equal(estimate(makeModel('v','vector'),{input:1000,output:50}),'¥0.0024')
  assert.equal(estimate(makeModel('d','drawing'),{count:2}),null)
  assert.equal(estimate(makeModel('i','image'),{count:9}),null)
  assert.equal(estimate(makeModel('i','image'),{count:8}),'¥1.92')
})

test('every generated body is accepted by its matching relay adapter with no private fields',async t=>{
  const {db}=await startTest(t,true)
  const list=view(db,actors.user).models
  for(const m of list){
    for(const path of [routes[m.type],...(m.type==='chat'?['/v1/responses']:[])]){
      const body=requestBody(m,defaultPrompt(m),path,{max:42,stream:true,count:3,size:'1024x1024',temperature:'0.2'})
      assert.equal(body.model,m.name)
      assert(!('profile'in body))
      const plan=prepare(path,body,lookup(db,m.name))
      if(byPiece(m)){
        assert.equal(plan.units,m.type==='drawing'?1:3)
        assert.equal(plan.streaming,false)
      }else if(m.type==='vector')assert.deepEqual(Object.keys(body),['model','input'])
      else{
        assert.equal(plan.out,42)
        assert.equal(plan.streaming,true)
        assert.equal(plan.data.temperature,0.2)
        if(path==='/v1/responses')assert.equal(plan.data.store,false)
      }
    }
  }
})

test('all returned images count once, and switching an image model off retains history',async t=>{
  const {db,call}=await startTest(t,true,{transport:simulator({fullBatch:true})})
  const m=view(db,actors.user).models.find(x=>x.type==='image')
  const body=requestBody(m,'示意图',routes.image,{size:'1536x1024',count:2})
  const response=await call(routes.image,{body})
  assert.equal(response.status,200)
  assert.equal(response.json.data.length,2)
  change(db,actors.admin,makeModel(m.name,m.type,{updated:m.updated,active:false}))
  const report=usageRange(db,actors.user,{model:m.name})
  assert.equal(report.total.spent,'0.480000')
  assert.equal(report.total.units,2)
  assert.equal(report.total.held,'0.000000')
  assert(!view(db,actors.user).models.some(x=>x.name===m.name))
  assert.equal(view(db,actors.user).wallet.balance,actors.user.balance)
})

test('preset days roll over at midnight in Beijing, date range is inclusive, valid and at most 31 days',async t=>{
  const {db}=await startTest(t)
  const now=Date.parse('2024-02-29T16:00:00Z')
  assert.deepEqual(dates(now,'1'),{start:'2024-03-01',end:'2024-03-01'})
  assert.deepEqual(dates(now,'yesterday'),{start:'2024-02-29',end:'2024-02-29'})
  assert.deepEqual(dates(now,'3'),{start:'2024-02-28',end:'2024-03-01'})
  assert.deepEqual(dates(now,'14'),{start:'2024-02-17',end:'2024-03-01'})
  const check=p=>usageRange(db,actors.user,p,now)
  assert.equal(check({}).start,'2024-02-24')
  assert.equal(check(dates(now,'custom',{start:'2024-01-31',end:'2024-03-01'})).total.calls,0)
  for(const params of [{start:'2024-01-30'},{start:'2024-02-30'},{end:'2024-03-02'},{start:'03-01'},
    {start:'2024-03-01',end:'2024-02-28'},{start:1},{end:[]},{model:'../wrong'},{page:0}])reject(()=>check(params))
})

test('date filters count pending jobs on the submitting day and reconcile to monthly statements',async t=>{
  const {db,issued}=await startTest(t)
  const ctx=actors.user,now=Date.now(),today=dayKey(now),month=today.slice(0,7)
  const start=month+'-01',boundary=Date.parse(start+'T00:00:00+08:00')
  const record=(name,stamp)=>db.hold(ctx,'Bearer '+issued.user.token,lookup(db,name),'/test',1000,null,null,stamp).id
  db.finish(record('kc-chat',boundary-1),'done',{input:10,cost:999},boundary)
  const first=record('kc-chat',boundary),second=record('kc-draw',boundary+1)
  db.finish(first,'done',{input:100,output:16,cost:200},boundary+2)
  const pending=usageRange(db,ctx,{start,end:today})
  assert.deepEqual(pending.total,statement(db,ctx,{month}).total)
  assert.deepEqual(pending.total,{calls:2,completed:1,pending:1,input:100,output:16,units:0,spent:'0.000200',held:'0.001000'})
  assert.equal(usageRange(db,ctx,{start:dayKey(boundary-1),end:dayKey(boundary-1)}).total.spent,'0.000999')
  db.finish(second,'failed')
  assert.equal(usageRange(db,ctx,{start,end:today,model:'kc-draw'}).total.held,'0.000000')
})

test('model and date filters paginate without mixing accounts or including prompts',async t=>{
  const {db,issued,call}=await startTest(t)
  const day=dayKey(Date.now()),stamp=Date.parse(day+'T00:00:00+08:00')
  for(let i=0;i<23;i++){
    const id=db.hold(actors.user,'Bearer '+issued.user.token,lookup(db),routes.chat,1000,null,null,stamp+i).id
    db.finish(id,'done',{cost:100,input:10,output:11},stamp+100+i)
  }
  const query=async(user,page,model='kc-chat')=>(await call('/ai-relay/manage',{user,body:{action:'usage.range',start:day,end:day,page,model}})).json
  const a=await query('user',1),b=await query('user',2)
  assert.equal(a.items.length,20)
  assert.equal(a.more,true)
  assert.equal(b.items.length,3)
  assert.equal(b.more,false)
  assert.equal(a.total.spent,'0.002300')
  assert.equal(new Set([...a.items,...b.items].map(item=>item.id)).size,23)
  assert.deepEqual(a.total,b.total)
  assert.equal((await query('user',1,'kc-vector')).total.calls,0)
  for(const user of ['second','admin']){
    const report=await query(user,1)
    assert.deepEqual(report.items,[])
    assert.deepEqual(report.models,[])
    assert.equal(report.total.calls,0)
  }
  const json=JSON.stringify(a)
  assert(!json.includes('prompt')&&!json.includes('balance')&&!json.includes(issued.user.token))
})

// Exercise the exact user-visible code, including shell quoting and Python
// booleans, against an isolated loopback receiver with a synthetic key only.
for(const lang of languages)test('copyable '+lang+' examples execute in plain and streaming modes',async t=>{
  const received=[]
  const server=createServer(async(req,res)=>{
    let raw=''
    for await(const block of req)raw+=block
    const value=JSON.parse(raw)
    received.push({url:req.url,method:req.method,bearer:req.headers.authorization,type:req.headers['content-type'],value})
    if(value.stream){
      res.setHeader('Content-Type','text/event-stream')
      res.write('data: {"text":"本机结果"}\n\n')
      res.end('data: [DONE]\n\n')
    }else{
      res.setHeader('Content-Type','application/json')
      res.end('{"text":"本机结果"}')
    }
  })
  server.listen(0,'127.0.0.1')
  await once(server,'listening')
  t.after(()=>new Promise(resolve=>{server.close(resolve);server.closeAllConnections()}))
  const path='/api/ai-relay/v1/chat/completions',url='http://127.0.0.1:'+server.address().port+path
  const key='mock-only',env={PATH:'/usr/bin:/bin',HOME:process.env.HOME,TMPDIR:process.env.TMPDIR,
    LANG:'en_US.UTF-8',NO_PROXY:'127.0.0.1',KUOCAI_KEY:key,PYTHONIOENCODING:'utf-8'}
  for(const stream of [false,true]){
    const m=makeModel('test/model@1'),body=requestBody(m,"测试 'quoted' \"true\" false null\n第二行",routes.chat,{stream,temperature:'0.6'})
    const code=apiExample(url,body,lang)
    assert(!code.includes(key))
    const [bin,...args]=lang==='cURL'?['/bin/sh','-c',code]:lang==='Python'?['/usr/bin/python3','-B','-c',code]:
      [process.execPath,'--input-type=module','--eval',code]
    const {stdout}=await promisify(execFile)(bin,args,{env,timeout:4200})
    assert(stdout.includes('本机结果'))
    assert.equal(stdout.includes('[DONE]'),stream)
    assert.deepEqual(received.at(-1),{url:path,method:'POST',bearer:'Bearer '+key,type:'application/json',value:body})
  }
  assert.equal(received.length,2)
})

test('an online test receipt is the signed-in owner’s settled amount, including streaming and images',async t=>{
  const f=await startTest(t,true,{transport:simulator({fullBatch:true})})
  for(const [path,model,fee,units] of [[routes.chat,'kc-chat','0.000406',0],['/v1/responses','kc-chat','0.000406',0],
    [routes.claude,'kc-claude','0.000406',0],[routes.vector,'kc-vector','0.000075',0],[routes.image,'kc-image','0.480000',2]]){
    const m=view(f.db,actors.user).models.find(x=>x.name===model)
    const body=requestBody(m,'合成回执联调',path,{stream:true,count:2})
    const response=await f.call(path,{body})
    assert.equal(response.status,200)
    const id=response.headers.get('x-request-id')
    const r=await f.call('/ai-relay/manage',{body:{action:'usage.receipt',id}})
    assert.equal(r.status,200)
    assert.equal(r.json.id,id)
    assert.equal(r.json.model,model)
    assert.equal(r.json.cost,fee)
    assert.equal(r.json.held,'0.000000')
    assert.equal(r.json.units,units)
    assert.equal(r.json.status,'done')
    assert.equal(r.json.mode,units?'unit':'reported')
    assert.equal(r.json.cost,view(f.db,actors.user).logs.items.find(item=>item.id===id).cost)
    if(body.stream)assert(Number.isInteger(r.json.firstMs))
  }
  const wallet=view(f.db,actors.user).wallet
  assert.equal(wallet.calls,5)
  assert.equal(wallet.spent,'0.481293')
  assert.equal(wallet.balance,actors.user.balance)
})

test('a background illustration changes once from reserved to settled without double reporting',async t=>{
  const {call}=await startTest(t,true)
  const response=await call(routes.drawing,{body:{model:'kc-draw',prompt:'本机演示'}})
  const id=response.headers.get('x-request-id')
  assert.equal(response.json.result,id)
  const read=async()=>(await call('/ai-relay/manage',{body:{action:'usage.receipt',id}})).json
  const initial=await read()
  assert.equal(initial.status,'held')
  assert.equal(initial.held,'0.240000')
  assert.equal(initial.cost,'0.000000')
  const task=await call('/mj/task/'+id+'/fetch')
  assert.equal(task.json.status,'SUCCESS')
  const done=await read()
  assert.equal(done.status,'done')
  assert.equal(done.held,'0.000000')
  assert.equal(done.cost,'0.240000')
  assert.deepEqual(await read(),done)
})

test('receipts omit private content and only the owner can read them, even after revoking a token',async t=>{
  const {db,call,issued}=await startTest(t)
  const post=await call(routes.chat,{body:{model:'kc-chat',messages:[{role:'user',content:'PRIVATE_INPUT'}]}})
  const id=post.headers.get('x-request-id')
  const read=(user,fields={})=>call('/ai-relay/manage',{user,body:{action:'usage.receipt',id,...fields}})
  const ok=await read('user')
  assert.equal(ok.status,200)
  assert.deepEqual(Object.keys(ok.json).sort(),['cost','firstMs','held','id','input','mode','model','output','status','units'])
  assert(!ok.text.includes('PRIVATE_INPUT')&&!ok.text.includes(issued.user.token))
  for(const user of ['admin','second']){
    const reply=await read(user,{actor:actors.user.actor})
    assert.equal(reply.status,404)
    assert.equal(reply.json.error.code,'request_not_found')
  }
  assert.equal((await read('user',{id:'not-a-run'})).status,400)
  change(db,actors.user,{action:'token.revoke',id:issued.user.id})
  assert.deepEqual((await read('user')).json,ok.json)
})
