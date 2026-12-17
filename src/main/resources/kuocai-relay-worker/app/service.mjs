import http from 'node:http'
import {Failure,parseJSON,requireOk,safeMatch,valid,micros,id} from './core.mjs'
import {Engine} from './engine.mjs'
import {view} from './management.mjs'
import {types} from './protocol.mjs'

export const csp="default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; connect-src 'self'; frame-ancestors 'self'; base-uri 'none'; form-action 'self'"
function send(res,status,body,mime='application/json') {
  res.writeHead(status,{'content-type':mime+'; charset=utf-8'})
  res.end(mime==='application/json'?JSON.stringify(body):body)
}
async function read(req,max) {
  let total=0
  const list=[]
  requireOk(!req.headers['content-encoding']&&req.headers['content-type']?.split(';')[0].trim()==='application/json',415,'json_required','请发送 JSON')
  for await (const chunk of req) {
    total+=chunk.length
    requireOk(total<=max,413,'request_too_large','请求内容过大')
    list.push(chunk)
  }
  return parseJSON(Buffer.concat(list).toString('utf8'))
}
export function createService(db,{transport,random}={}) {
  const engine=new Engine(db,transport,random)
  const cfg=db.config
  const server=http.createServer({maxHeaderSize:16384,requestTimeout:30000,headersTimeout:10000},async(req,res)=>{
    res.setHeader('Cache-Control','no-store')
    res.setHeader('X-Content-Type-Options','nosniff')
    res.setHeader('Referrer-Policy','no-referrer')
    res.setHeader('Content-Security-Policy',csp)
    res.setHeader('X-Kuocai-Settlement','simulation')
    res.setHeader('X-Request-Id',id('q'))
    const signal=new AbortController()
    const timer=setTimeout(()=>signal.abort(),110000)
    res.once('close',()=>{if(!res.writableFinished)signal.abort()})
    try {
      const h=req.headers
      requireOk(req.socket.remoteAddress==='127.0.0.1' && safeMatch(h['x-kc-bridge'],cfg.bridge)
       && h['x-kc-site']===cfg.site && h['x-kc-edition']===cfg.edition && h['x-kc-build']===cfg.build,403,'host_required','请通过本站后台访问')
      const path=req.url,auth=h.authorization
      const get=req.method==='GET',post=req.method==='POST'
      if(get && path==='/internal/ready')return send(res,200,'ready','text/plain')
      if(get && path==='/internal/owner') return send(res,200,db.token(auth).owner,'text/plain')
      if(get && path==='/internal/due')return send(res,200,engine.due().join(','),'text/plain')
      if(post && path==='/internal/follow'){
        const owners=h['x-kc-owners']
        valid(typeof owners==='string' && /^[1-9]\d{0,18}(?:,[1-9]\d{0,18}){0,11}$/.test(owners))
        const scheduled=engine.follow([...new Set(owners.split(','))])
        return send(res,202,{scheduled})
      }
      const actor=h['x-kc-actor']
      valid(typeof actor==='string'&&/^[1-9]\d{0,18}$/.test(actor))
      valid(h['x-kc-admin']==='0'||h['x-kc-admin']==='1')
      const balance=h['x-kc-balance']==='unavailable'?null:h['x-kc-balance']
      if(balance!==null)micros(balance,true)
      const ctx={actor,admin:h['x-kc-admin']==='1',balance}
      if(get && path.startsWith('/ai-relay') && path!=='/ai-relay/state')throw new Failure(404,'not_found','页面由本站后台提供')
      if(get && path==='/ai-relay/state') {
        engine.throttle('view:'+actor,120)
        return send(res,200,{...view(db,ctx),demo:typeof transport==='function'})
      }
      if(post && path==='/ai-relay/manage')return send(res,200,await engine.manage(ctx,await read(req,65536)))
      if(get) return send(res,200,await engine.read(ctx,path,auth))
      requireOk(post&&Object.hasOwn(types,path),404,'not_found','无此接口')
      const value=await engine.invoke(ctx,path,auth,await read(req,4*1024*1024),h['idempotency-key']??null,res,signal.signal)
      if(!res.writableEnded && !res.headersSent)send(res,200,value)
    }catch(e){
      const fault=e instanceof Failure?e:new Failure(500,'internal_error','中转服务暂不可用')
      const body={error:{code:fault.code,type:'relay_error',message:fault.message}}
      if(res.destroyed||res.writableEnded)return
      if(res.headersSent)res.end('event: error\ndata: '+JSON.stringify(body)+'\n\n')
      else {
        if(fault.retry)res.setHeader('Retry-After',String(fault.retry))
        send(res,fault.status,body)
      }
    }finally{clearTimeout(timer)}
  })
  server.maxConnections=80
  server.keepAliveTimeout=5000
  server.on('clientError',(_err,socket)=>{if(socket.writable)socket.end('HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n')})
  server.once('listening',()=>{
    db.expire()
    const timer=setInterval(()=>{try{db.expire()}catch{console.error('模拟账到期处理失败，请检查数据目录')}} ,30000)
    timer.unref()
    server.once('close',()=>clearInterval(timer))
  })
  return {server,engine}
}
