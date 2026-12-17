// A local TLS receiver for the outbound transport only. No accounts or external credentials.
import https from 'node:https'
import {readFileSync} from 'node:fs'
import assert from 'node:assert/strict'
import {once} from 'node:events'
import {setTimeout as delay} from 'node:timers/promises'
import {network,jsonResponse} from '../../main/resources/kuocai-relay-worker/app/upstream.mjs'
import {randomKey} from '../../main/resources/kuocai-relay-worker/app/core.mjs'
import {relayStream} from '../../main/resources/kuocai-relay-worker/app/protocol.mjs'
const [key,cert]=process.argv.slice(2)
const seen=[]
const dummy=randomKey()
let closeAt=0,firstAt=0,received=''
const server=https.createServer({key:readFileSync(key),cert:readFileSync(cert),minVersion:'TLSv1.2'},async(req,res)=>{
  let input=''
  for await(const part of req)input+=part
  const h=req.headers
  const correct=h.authorization==='Bearer '+dummy?'openai':h['x-api-key']===dummy&&h['anthropic-version']==='2023-06-01'?'anthropic':h['mj-api-secret']===dummy?'mj':'unknown'
  const authCount=Number(!!h.authorization)+Number(!!h['x-api-key'])+Number(!!h['mj-api-secret'])
  if (h['x-kc-bridge']||h.cookie||h['x-kc-actor']||authCount!==1)throw Error('unexpected header')
  seen.push({url:req.url,method:req.method,authentication:correct,tls:req.socket.getProtocol(),bytes:input.length})
  if(input&&JSON.parse(input).stream){
    res.writeHead(200,{'Content-Type':'text/event-stream'})
    res.write('data: {"choices":[{"delta":{"content":"测试中文分片"}}]}\n\n')
    await delay(125)
    res.write('data: {"choices":[],"usage":{"prompt_tokens":100,"completion_tokens":25}}\n\n')
    closeAt=performance.now()
    res.end('data: [DONE]\n\n')
    return
  }
  res.writeHead(200,{'Content-Type':'application/json'});res.end('{"ok":true}')
})
server.listen(0,'127.0.0.1');await once(server,'listening')
try{
  const prefix='https://127.0.0.1:'+server.address().port
  const routes=[['openai','/v1','/models'],['openai','/v1','/responses'],['openai','/v1','/embeddings'],
    ['openai','/v1','/images/generations'],['anthropic','/v1','/messages'],['mj','/mj','/submit/imagine'],
    ['mj','/mj','/submit/change'],['mj','/mj','/task/local-id/fetch'],['openai','/v1','/chat/completions']]
  for(const [protocol,section,path]of routes){
    const stream=path==='/chat/completions'
    const body=path==='/models'||path.endsWith('/fetch')?undefined:{model:'fixture',stream}
    const signal=AbortSignal.timeout(3000)
    const r=await network({target:{protocol,base:prefix+section},path,secret:dummy,body,stream,signal})
    assert.equal(r.status,200)
    const meta=seen.at(-1)
    assert.equal(meta.authentication,protocol)
    assert.equal(meta.url,section+path)
    assert.equal(meta.method,body?'POST':'GET')
    assert.match(meta.tls,/^TLSv1.[23]$/)
    if(stream) {
      const writer={writeHead(code){assert.equal(code,200)},write(piece){if(!firstAt)firstAt=performance.now();received+=piece;return true}}
      const out=await relayStream(r,writer,'/v1/chat/completions',{name:'kc',inputRate:1,outputRate:2,unitRate:0},{out:200,inputGuess:50},Date.now(),signal)
      assert.equal(out.input,100);assert.equal(out.output,25)
      assert(received.includes('测试中文分片')&&received.includes('[DONE]'))
      assert(firstAt>0 && firstAt<closeAt)
    }else assert.equal((await jsonResponse(r)).ok,true)
  }
  console.log(JSON.stringify({ok:true,localOnly:true,pinnedTestCA:true,streamingFirstEventBeforeEnd:firstAt<closeAt,seen}))
}finally{server.close()}
