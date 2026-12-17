import {Readable} from 'node:stream'
import {once} from 'node:events'
import {setTimeout as delay} from 'node:timers/promises'
import {randomKey,dayKey} from '../../../main/resources/kuocai-relay-worker/app/core.mjs'
import {Store} from '../../../main/resources/kuocai-relay-worker/app/store.mjs'
import {change} from '../../../main/resources/kuocai-relay-worker/app/management.mjs'
import {createService} from '../../../main/resources/kuocai-relay-worker/app/service.mjs'
import {checkConfig} from '../../../main/resources/kuocai-relay-worker/app/upstream.mjs'

export const makeConfig=()=>checkConfig({
  mode:'simulation',site:'cdn.example.org',edition:'open-source',build:'K3.0.0',port:8096,bridge:randomKey(),master:randomKey(),
  targets:[['main','openai'],['backup','openai'],['paint','mj'],['claude','anthropic']].map(([id,protocol])=>({
    id,protocol,scope:'relay',base:'https://'+id+'.example.org/'+(protocol==='mj'?'mj':'v1')
  }))
})
export const actors={admin:{actor:'5',balance:'120.360000',admin:true},user:{actor:'6',balance:'36.870000',admin:false},
 second:{actor:'7',balance:'2.000000',admin:false},empty:{actor:'8',balance:null,admin:false}}
export const makeModel=(n='kc-chat',type='chat',props={})=>({action:'model.save',name:n,type,active:true,
  inputRate:'2.40',outputRate:'9.60',unitRate:'0.24',maxOutput:4096,...props})
export const makeChannel=(target,mapping,props={})=>({action:'channel.save',label:'测试线路 '+target,
  target,mapping,active:true,priority:10,concurrency:4,weight:50,secret:randomKey(),...props})
export const makeToken=(models=['kc-chat'],props={})=>({action:'token.save',models,cap:null,rpm:30,label:'开发环境',expires:null,...props})
export const modelNames=['kc-chat','kc-vector','kc-image','kc-draw','kc-claude']
export function seed(db){
  const write=p=>change(db,actors.admin,p)
  for(const [i,t]of ['chat','vector','image','drawing','claude'].entries())write(makeModel(modelNames[i],t))
  const channels=[
    write(makeChannel('main',{'kc-chat':'main-chat','kc-vector':'main-vector','kc-image':'main-image'},{priority:20,label:'默认线路'})),
    write(makeChannel('backup',{'kc-chat':'other-chat','kc-vector':'backup-vector'},{label:'备用线路'})),
    write(makeChannel('paint',{'kc-draw':'illustration'},{label:'绘图队列'})),
    write(makeChannel('claude',{'kc-claude':'claude-messages'},{label:'消息接口'}))
  ]
  const issued={}
  for(const [k,actor] of Object.entries(actors))issued[k]=change(db,actor,makeToken(modelNames,{label:'本机联调 · '+actor.actor,cap:'12',expires:Date.now()+604800000}))
  return {channels,issued}
}
export function populateTrends(db,issued){
  for(const a of ['admin','user']) {
    const ctx=actors[a],key=issued[a]
    for(const [i,count]of [6,9,4,16,12,22,14].entries()) {
      const date=(Date.now()+8*3600000)
      const at=date-date%86400000-8*3600000-(6-i)*86400000
      const steps=Math.min((Date.now()-at)/(count+1),3021000)
      for(let j=1;j<=count;j++){
        const stamp=Math.round(at+steps*j)
        const m=db.get('SELECT * FROM models WHERE name=?',j%4?'kc-chat':'kc-vector')
        const rid=db.hold(ctx,'Bearer '+key.token,m,m.type==='vector'?'/v1/embeddings':'/v1/chat/completions',30000,null,null,stamp).id
        db.assign(rid,db.get('SELECT id FROM channels WHERE target=?','main').id)
        db.finish(rid,j%17===0?'failed':'done',j%17===0?{code:'upstream_transport'}:{input:372*j,output:m.type==='chat'?280:0,cost:Math.ceil((372*j*m.inputRate+(m.type==='chat'?280:0)*m.outputRate)/1000000),mode:'reported'},stamp+125+31*j)
      }
    }
  }
}
export const asJson=(value,status=200)=>({status,type:'application/json; charset=utf-8',body:Readable.from([Buffer.from(JSON.stringify(value))])})
export const stream=(events,ms=0)=>({status:200,type:'text/event-stream; charset=utf-8',body:Readable.from((async function*(){
  for(const item of events){
    const part=Buffer.from('data: '+(typeof item==='string'?item:JSON.stringify(item))+'\r\n\r\n')
    const cuts=[0,1,Math.max(2,part.indexOf(Buffer.from('你'))+2),part.length-3,part.length]
    for(let i=0;i<cuts.length-1;i++)yield part.subarray(cuts[i],cuts[i+1])
    if(ms)await delay(ms)
  }
})())})
export function simulator(options={}) {
  let serial=0
  const submitted=new Map(),positions=new Map()
  return async function endpoint(req) {
    const {path,body}=req
    if(options.capture)options.capture(req)
    if(options.delay)await delay(options.delay)
    if(path==='/models')return asJson({data:['main-chat','main-vector','main-image','other-chat','backup-vector','claude-messages'].map(id=>({id}))})
    if(path==='/submit/imagine'||path==='/submit/change'){
      const n=String(1000000000000+(++serial))
      submitted.set(n,0)
      if(body.action==='UPSCALE')positions.set(n,body.index)
      return asJson({code:22,result:n})
    }
    if(path.startsWith('/task/')) {
      const id=path.split('/')[2]
      if(!submitted.has(id))return asJson({code:404},404)
      const step=submitted.get(id)
      submitted.set(id,step+1)
      if(options.progress && !step)return asJson({id,status:'IN_PROGRESS',progress:'45%'})
      return asJson({id,status:options.fail?'FAILURE':'SUCCESS',progress:'100%',imageUrl:'https://images.example.org/test.png'+(options.progress&&positions.has(id)?'#p'+positions.get(id):'')})
    }
    if(path==='/images/generations')return asJson({created:1,data:Array.from({length:options.fullBatch?(body.n||1):1},()=>({url:'https://images.example.org/fixture.png'}))})
    if(path==='/embeddings')return asJson({model:body.model,usage:{prompt_tokens:31,total_tokens:31},data:[{object:'embedding',embedding:[0.1,0.9],index:0}]})
    const usage={input_tokens:81,output_tokens:22}
    const answer='你好，这是括彩中转站的本地联调结果。'
    if(path==='/responses')return req.stream?stream([{type:'response.output_text.delta',delta:answer},
      {type:'response.completed',response:{usage,model:body.model}}]):asJson({status:'completed',model:body.model,output:[{content:[{text:answer}]}],usage})
    if(path==='/messages')return req.stream?stream([{type:'message_start',message:{model:body.model,usage:{input_tokens:81}}},
      {type:'content_block_delta',delta:{type:'text_delta',text:answer}},{type:'message_delta',usage:{output_tokens:22}},{type:'message_stop'}]):
      asJson({model:body.model,type:'message',content:[{type:'text',text:answer}],usage})
    const chat={prompt_tokens:81,completion_tokens:22,total_tokens:103}
    if(req.stream)return stream([{model:body.model,choices:[{delta:{content:'你好，'}}]},
      {model:body.model,choices:[{delta:{content:answer.slice(3)}}]},{model:body.model,choices:[],usage:chat},'[DONE]'],options.eventDelay)
    return asJson({model:body.model,object:'chat.completion',choices:[{message:{role:'assistant',content:answer},finish_reason:'stop'}],usage:chat})
  }
}
export async function fixture(settings={}) {
  const cfg=settings.cfg||makeConfig()
  const db=new Store(settings.file||':memory:',cfg)
  const seedInfo=settings.empty?{}:seed(db)
  if(settings.trends)populateTrends(db,seedInfo.issued)
  const {server,engine}=createService(db,{transport:settings.transport||simulator(),random:settings.random})
  server.listen(settings.port||0,'127.0.0.1');await once(server,'listening')
  const base='http://127.0.0.1:'+server.address().port
  const call=async(path,opts={})=>{
    const actor=actors[opts.user||'user']
    const headers={'X-KC-Bridge':cfg.bridge,'X-KC-Site':cfg.site,'X-KC-Edition':cfg.edition,'X-KC-Build':cfg.build,
      'X-KC-Actor':actor.actor,'X-KC-Admin':actor.admin?'1':'0','X-KC-Balance':actor.balance??'unavailable','content-type':'application/json'}
    if(!settings.empty||opts.key)headers.authorization='Bearer '+(opts.key||seedInfo.issued[opts.user||'user'].token)
    const response=await fetch(base+path,{headers:{...headers,...opts.headers},method:opts.body?'POST':'GET',body:opts.body?JSON.stringify(opts.body):undefined})
    const text=await response.text()
    return {status:response.status,text,json:response.headers.get('content-type')?.includes('application/json')?JSON.parse(text):null,headers:response.headers}
  }
  const close=()=>new Promise(resolve=>{server.close(()=>{db.close();resolve()});server.closeAllConnections()})
  return {db,cfg,call,server,close,engine,base,...seedInfo}
}
