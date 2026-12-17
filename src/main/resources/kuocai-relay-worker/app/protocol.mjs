import {valid,requireOk,object,int,price,Failure} from './core.mjs'
import {once} from 'node:events'

export const types={
  '/v1/chat/completions':'chat','/v1/responses':'chat','/v1/embeddings':'vector',
  '/v1/messages':'claude','/v1/images/generations':'image','/mj/submit/imagine':'drawing','/mj/submit/change':'drawing'
}
const allowed={
  '/v1/chat/completions':'messages temperature top_p max_tokens max_completion_tokens stop stream stream_options presence_penalty frequency_penalty seed response_format reasoning_effort tools tool_choice parallel_tool_calls logprobs top_logprobs n verbosity thinking',
  '/v1/responses':'input instructions temperature top_p max_output_tokens stream tools tool_choice parallel_tool_calls reasoning text truncation include store',
  '/v1/embeddings':'input dimensions encoding_format',
  '/v1/messages':'messages system max_tokens temperature top_p top_k stop_sequences stream tools tool_choice thinking',
  '/v1/images/generations':'prompt size n quality style background moderation response_format output_format output_compression',
  '/mj/submit/imagine':'prompt',
  '/mj/submit/change':'taskId action index'
}
const upstreamFields=(route,p)=>{
  const fields=allowed[route].split(' ')
  const filtered={...p}
  delete filtered.model
  for(const k of Object.keys(filtered))valid(fields.includes(k),'请求包含当前接口不支持的参数')
  if(p.stream!==undefined)valid(typeof p.stream==='boolean')
  return filtered
}
function independentContent(value,depth=0) {
  valid(depth<24,'内容层级过深')
  if(typeof value!=='object'||!value)return
  if(Array.isArray(value)){for(const x of value)independentContent(x,depth+1);return}
  valid(!['file_id','container_id','vector_store_ids','server_url','notifyHook','previous_response_id','assistant_id'].some(k=>Object.hasOwn(value,k)),
    '不支持跨会话上传资源、外部回调或托管会话')
  valid(!['item_reference','input_file','file','mcp','computer_use_preview','web_search_preview','web_search','code_interpreter','image_generation','file_search'].includes(value.type),'暂不支持托管工具和外部文件')
  for (const x of Object.values(value)) independentContent(x,depth+1)
}
export function prepare(route,input,model,parent) {
  valid(object(input) && Object.hasOwn(types,route))
  valid(model.type===types[route],'模型与所选接口不匹配')
  const data=upstreamFields(route,input)
  independentContent(data)
  const streaming=data.stream===true
  let out=0,units=0
  if(route==='/v1/chat/completions'||route==='/v1/messages'){
    valid(Array.isArray(data.messages)&&data.messages.length>0 && data.messages.length<=1024 &&
     data.messages.every(m=>object(m)&&typeof m.role==='string'&&(typeof m.content==='string'||Array.isArray(m.content)||Array.isArray(m.tool_calls))),'请提供有效的 messages')
    valid(data.n===undefined || data.n===1,'文本生成只支持单个回答')
    valid(data.max_tokens===undefined || data.max_completion_tokens===undefined,'请只指定一种输出限制')
    const field=data.max_completion_tokens!==undefined?'max_completion_tokens':'max_tokens'
    out=int(data[field]??Math.min(model.maxOutput,1024),1,model.maxOutput,'超过模型的最大输出设置')
    data[field]=out
    if(streaming && route==='/v1/chat/completions') data.stream_options={include_usage:true}
    else delete data.stream_options
  }else if (route==='/v1/responses'){
    valid((typeof data.input==='string' && data.input.length)||(Array.isArray(data.input)&&data.input.length),'请提供 input')
    out=int(data.max_output_tokens??Math.min(1024,model.maxOutput),1,model.maxOutput,'超过模型的最大输出设置')
    data.max_output_tokens=out
    data.store=false
  }else if(route==='/v1/embeddings'){
    valid(typeof data.input==='string'&&data.input.length>0||Array.isArray(data.input)&&data.input.length>0,'请提供待向量化的内容')
    if(data.dimensions!==undefined)int(data.dimensions,1,65536)
  }else if(route==='/v1/images/generations'||route==='/mj/submit/imagine'){
    valid(typeof data.prompt==='string'&&data.prompt.trim()&&data.prompt.length<=32000,'请输入绘图提示词')
    units=int(data.n??1,1,8,'单次图片数量为 1 至 8 张')
  }else {
    valid(parent && parent.state==='SUCCESS' && parent.model===model.name,'请选择已完成的原图任务')
    valid(['UPSCALE','VARIATION','REROLL'].includes(data.action),'不支持该绘图操作')
    if(data.action!=='REROLL')int(data.index,1,4,'图片序号为 1 至 4')
    else delete data.index
    data.taskId=parent.upstream
    units=1
  }
  if(data.tools!==undefined) valid(Array.isArray(data.tools) && data.tools.length<=128 &&
    data.tools.every(t=>object(t) && (t.type==='function'||model.type==='claude'&&typeof t.name==='string'&&t.type===undefined)),
    '仅支持自定义函数工具')
  const size=units?0:Buffer.byteLength(JSON.stringify(data))
  const maximum=size===0?0:size+32+(data.messages?.length??0)*8
  const hold=price(model,maximum,out,units)
  return {data,streaming,units,hold,out,inputGuess:Math.ceil(size/3),path:route.slice(3),
    payload:remote=>model.type==='drawing'?data:{...data,model:remote}}
}
const usageNumber=v=>Number.isSafeInteger(v) && v>=0 && v<=1_000_000_000 ? v : null
function mergeUsage(acc,u) {
  if(!object(u))return
  const input=usageNumber(u.prompt_tokens??u.input_tokens)
  const output=usageNumber(u.completion_tokens??u.output_tokens)
  if (input!==null)acc.input=input+(usageNumber(u.cache_read_input_tokens)??0)+(usageNumber(u.cache_creation_input_tokens)??0)
  if (output!==null)acc.output=output
}
function estimate(plan,model,acc) {
  const input=acc.input??plan.inputGuess
  const output=model.type==='vector'?0:acc.output??Math.min(plan.out,Math.ceil((acc.bytes||0)/3))
  return {input,output,cost:price(model,input,output),mode:acc.input!==undefined&&(acc.output!==undefined||model.type==='vector')?'reported':'estimate'}
}
function outputContent(item) {
  return item?.choices?.map?.(r=>r.message??r.delta??r.text)??item?.output??item?.content??item?.delta??item?.text??''
}
function maskModel(data,label) {
  for (const row of [data,data.response,data.message]) {
    if(object(row) && typeof row.model==='string') row.model=label
    if(object(row)){delete row.service_tier;delete row.organization;delete row.billing;delete row.provider}
  }
}
export function standardResult(result,route,model,plan) {
  if(route==='/v1/images/generations') {
    requireOk(Array.isArray(result.data)&&result.data.length>0&&result.data.length<=plan.units && result.data.every(row=>
      object(row)&&(typeof row.b64_json==='string'&&row.b64_json.length>0 || typeof row.url==='string'&&row.url.startsWith('https://'))),502,'invalid_result','上游未返回图片')
    maskModel(result,model.name)
    return {value:result,details:{cost:price(model,0,0,result.data.length),units:result.data.length,mode:'unit'}}
  }
  if (route==='/v1/embeddings') requireOk(Array.isArray(result.data)&&result.data.length>0&&result.data.every(e=>Array.isArray(e?.embedding)||typeof e?.embedding==='string'),502,'invalid_result','上游未返回向量')
  if (route==='/v1/messages') requireOk(Array.isArray(result.content),502,'invalid_result','上游未返回消息')
  if (route==='/v1/chat/completions') requireOk(Array.isArray(result.choices)&&result.choices.length>0,502,'invalid_result','上游未返回回答')
  if (route==='/v1/responses') requireOk(Array.isArray(result.output)&&!['failed','cancelled','queued','in_progress'].includes(result.status),502,'invalid_result','回答未完成')
  const acc={bytes:model.type==='vector'?0:Buffer.byteLength(JSON.stringify(outputContent(result)))}
  mergeUsage(acc,result.usage)
  maskModel(result,model.name)
  return {value:result,details:estimate(plan,model,acc)}
}
const mustStream=x=>requireOk(x,502,'invalid_stream','上游流式响应缺失或不完整')
export async function relayStream(res,writer,route,model,plan,start,signal) {
  mustStream(/^text\/event-stream(?:;|$)/i.test(res.type))
  const decode=new TextDecoder('utf-8',{fatal:true})
  const acc={bytes:0}
  let carry='',size=0,final=false,firstMs=null,events=0
  const emit=async block=>{
    if (final || !block.trim()) return
    let event='',parts=[]
    for(const line of block.split(/\r?\n/)) {
      if(line.startsWith('event:'))event=line.slice(6).trim()
      if(line.startsWith('data:'))parts.push(line.slice(5).replace(/^ /,''))
    }
    if(!parts.length)return
    const data=parts.join('\n')
    let serial=data
    if(data==='[DONE]'){
      mustStream(events>0&&route==='/v1/chat/completions')
      final=true
    }else{
      let obj
      try{obj=JSON.parse(data)}catch{mustStream(false)}
      mustStream(object(obj) && !obj.error && !['error','response.failed','response.cancelled'].includes(obj.type) && event!=='error')
      maskModel(obj,model.name)
      mergeUsage(acc,obj.usage);mergeUsage(acc,obj.response?.usage);mergeUsage(acc,obj.message?.usage)
      const delta=obj.choices?.[0]?.delta??obj.delta??''
      if(delta)acc.bytes+=Buffer.byteLength(typeof delta==='string'?delta:JSON.stringify(delta))
      if ((route==='/v1/messages'&&obj.type==='message_stop') || (route==='/v1/responses'&&['response.completed','response.incomplete'].includes(obj.type))) final=true
      serial=JSON.stringify(obj);events++
    }
    mustStream(!event||/^[a-zA-Z0-9._:-]{1,80}$/.test(event))
    if(firstMs===null) {
      firstMs=Date.now()-start
      writer.writeHead(200,{'Content-Type':'text/event-stream; charset=utf-8','X-Accel-Buffering':'no'})
    }
    const frame=(event?'event: '+event+'\n':'')+'data: '+serial+'\n\n'
    if(!writer.write(frame))await once(writer,'drain',{signal})
  }
  for await (const chunk of res.body) {
    size+=chunk.length
    mustStream(size<=24*1024*1024)
    carry+=decode.decode(chunk,{stream:true})
    let sep
    while((sep=/\r?\n\r?\n/.exec(carry))!==null){
      await emit(carry.slice(0,sep.index))
      carry=carry.slice(sep.index+sep[0].length)
    }
    mustStream(carry.length<=2*1024*1024)
    if(final)break
  }
  if(!final)await emit(carry+decode.decode())
  mustStream(final && events>0)
  return {...estimate(plan,model,acc),firstMs}
}
