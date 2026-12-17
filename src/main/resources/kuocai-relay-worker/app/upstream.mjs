import {request} from 'node:https'
import {lookup} from 'node:dns/promises'
import {BlockList,isIP} from 'node:net'
import {randomInt} from 'node:crypto'
import {Failure,requireOk,valid,reveal,object,allowedKinds} from './core.mjs'
import {eligible,listRoutes} from './management.mjs'

const blocked=new BlockList()
for(const pair of ['0.0.0.0/8','10.0.0.0/8','100.64.0.0/10','127.0.0.0/8','169.254.0.0/16','172.16.0.0/12','192.0.0.0/24',
 '192.0.2.0/24','192.88.99.0/24','192.168.0.0/16','198.18.0.0/15','198.51.100.0/24','203.0.113.0/24','224.0.0.0/3']) {
  const [start,prefix]=pair.split('/')
  blocked.addSubnet(start,Number(prefix),'ipv4')
}
const globalV6=new BlockList()
globalV6.addSubnet('2000::',3,'ipv6')
blocked.addSubnet('2001::',23,'ipv6')
blocked.addSubnet('2001:db8::',32,'ipv6')
blocked.addSubnet('2002::',16,'ipv6')
blocked.addSubnet('3fff::',20,'ipv6')
export function publicAddress(value) {
  if(isIP(value)===4) return !blocked.check(value,'ipv4')
  return isIP(value)===6 && globalV6.check(value,'ipv6') && !blocked.check(value,'ipv6')
}
export {checkConfig} from './settings.mjs'
function pinnedLookup(host,opts,cb) {
  lookup(host,{all:true}).then(records=>{
    if (!records.length||!records.every(r=>publicAddress(r.address))) return cb(Error('上游地址不可用'))
    const preferred=records.find(x=>x.family===4)||records[0]
    if(opts.all)cb(null,[preferred])
    else cb(null,preferred.address,preferred.family)
  },()=>cb(Error('上游解析未完成')))
}
export function network({target,path,secret,body,signal,stream=false}) {
  const bytes=body===undefined?undefined:Buffer.from(JSON.stringify(body))
  const headers={'accept':stream?'text/event-stream':'application/json','accept-encoding':'identity'}
  if(bytes){headers['content-type']='application/json';headers['content-length']=String(bytes.length)}
  if(target.protocol==='anthropic'){
    headers['x-api-key']=secret
    headers['anthropic-version']='2023-06-01'
  } else if (target.protocol==='mj') headers['mj-api-secret']=secret
  else headers.authorization='Bearer '+secret
  valid(/^\/(?:models|chat\/completions|responses|embeddings|images\/generations|messages|submit\/(?:imagine|change)|task\/[A-Za-z0-9_-]{1,128}\/fetch)$/.test(path))
  const url=new URL(target.base+path)
  valid(url.origin===new URL(target.base).origin)
  return new Promise((resolve,reject)=>{
    const op=request(url,{method:bytes?'POST':'GET',headers,agent:false,signal,lookup:pinnedLookup,
      rejectUnauthorized:true,minVersion:'TLSv1.2',maxHeaderSize:16384},res=>{
      res.on('error',()=>{})
      resolve({status:res.statusCode,type:res.headers['content-type']||'',body:res})
    })
    op.setTimeout(45000,()=>op.destroy(Error('上游读取超时')))
    op.on('error',reject)
    op.end(bytes)
  })
}
export async function jsonResponse(res,max=10*1024*1024) {
  const chunks=[]
  let size=0
  for await (const data of res.body) {
    size+=data.length
    requireOk(size<=max,502,'response_too_large','上游响应超出大小限制')
    chunks.push(data)
  }
  let value
  try {value=JSON.parse(Buffer.concat(chunks).toString('utf8'))}catch {}
  requireOk(object(value)&&!value.error,502,'invalid_upstream','上游未返回有效结果')
  return value
}
const upstreamError = status => status===429 ? new Failure(429,'upstream_limited','上游繁忙，请稍后重试',30)
  :status===400||status===422 ? new Failure(400,'upstream_rejected','上游不接受本次输入，请检查参数')
  :new Failure(502,'upstream_unavailable','上游暂不可用，请联系站点管理员')
export class Router {
  constructor(db,send=network,choose=randomInt){this.db=db;this.send=send;this.choose=choose;this.inflight=new Map()}
  take(name,seen,fixed,now=Date.now()){
    const routes=listRoutes(this.db,name).filter(c=>!seen.has(c.id) && (!fixed||c.id===fixed) &&
      c.cooldown<=now && (this.inflight.get(c.id)||0)<c.concurrency)
    if(!routes.length) return null
    const level=routes.filter(c=>c.priority===routes[0].priority)
    let w=this.choose(level.reduce((a,c)=>a+c.weight,0))
    for (const c of level) {w-=c.weight;if(w<0)return c}
    return null
  }
  async sendTo(channel,params) {
    requireOk(channel?.active && eligible(this.db,channel),503,'no_channel','渠道不可用，请稍后重试')
    const target=this.db.config.targets.find(t=>t.id===channel.target)
    const secret=reveal(this.db.config.master,channel.id+':'+channel.binding,channel.sealed)
    return this.send({...params,target,secret})
  }
  async request({rid,model,path,payload,fixed,signal,stream,complete,canRetry}) {
    const seen=new Set()
    let last=null
    for(let turn=0;turn<(canRetry?3:1);turn++){
      const channel=this.take(model.name,seen,fixed)
      if(!channel) break
      seen.add(channel.id)
      this.db.assign(rid,channel.id)
      this.inflight.set(channel.id,(this.inflight.get(channel.id)||0)+1)
      let response
      try {
        const remote=JSON.parse(channel.mapping)[model.name]
        const body=payload(remote)
        response=await this.sendTo(channel,{path,body,signal,stream})
        if (response.status<200 || response.status>=300) {
          last=upstreamError(response.status)
          if([401,403,408,429,500,502,503,504].includes(response.status)) this.penalty(channel.id,response.status)
          // Only explicit capacity refusals are candidates for another text/embedding channel.
          if(canRetry && [429,503].includes(response.status) && !signal.aborted) continue
          throw last
        }
        const result=await complete(response,channel,remote)
        this.db.run('UPDATE channels SET failures=0,cooldown=0 WHERE id=? AND updated=?',channel.id,channel.updated)
        return result
      } catch(e) {
        if(e instanceof Failure) throw e
        if(!signal.aborted)this.penalty(channel.id,0)
        throw new Failure(signal.aborted?504:502,signal.aborted?'request_interrupted':'upstream_transport','上游通信中断，没有自动重新提交')
      } finally {
        response?.body?.destroy?.()
        this.inflight.set(channel.id,(this.inflight.get(channel.id)||1)-1)
      }
    }
    if(last)throw last
    throw new Failure(503,'no_channel','可用渠道繁忙或正在冷却',10)
  }
  penalty(id,status){
    const now=Date.now()
    const delay=[401,403].includes(status)?120000:status===429?30000:10000
    this.db.run('UPDATE channels SET failures=failures+1,cooldown=max(cooldown,?) WHERE id=?',now+delay,id)
  }
  async check(id) {
    const c=this.db.get('SELECT * FROM channels WHERE id=?',id)
    requireOk(c&&c.active&&eligible(this.db,c),404,'no_channel','请先启用有效渠道')
    const endpoint=this.db.config.targets.find(t=>t.id===c.target)
    valid(endpoint.protocol!=='mj','绘图渠道不发送付费探测，请通过授权测试任务验证')
    let result
    const start=Date.now()
    try {
      result=await this.sendTo(c,{path:'/models',signal:AbortSignal.timeout(12000)})
      if(result.status!==200)throw upstreamError(result.status)
      const rows=(await jsonResponse(result,2*1024*1024)).data
      requireOk(Array.isArray(rows),502,'invalid_upstream','上游不支持模型列表')
      const names=new Set(rows.map(x=>x?.id))
      const configured=Object.entries(JSON.parse(c.mapping))
      this.db.run('UPDATE channels SET cooldown=0,failures=0 WHERE id=? AND updated=?',id,c.updated)
      return {elapsed:Date.now()-start,available:configured.filter(([,v])=>names.has(v)).map(([k])=>k),total:configured.length}
    } catch(e) {
      if(e instanceof Failure)throw e
      throw new Failure(502,'upstream_unavailable','未能读取该渠道的模型列表')
    } finally {result?.body?.destroy?.()}
  }
}
