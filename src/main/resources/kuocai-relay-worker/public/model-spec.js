// Common vocabulary for the site's metadata editor, validation and model browser.
// Declared capabilities describe upstream support. They never enable a route.
export const validModelName=v=>typeof v==='string' && /^[A-Za-z0-9][A-Za-z0-9_./:@+-]{0,119}$/.test(v) && !v.includes('..') && !['constructor','__proto__','prototype'].includes(v)
export const scenes={
  support:['智能客服','整理咨询和工单信息，起草答复并交由客服核对。'],
  develop:['编程辅助','阅读报错、梳理逻辑或补充单元测试。'],
  document:['文档分析','归纳长文并提取关键事项，注意模型的上下文长度。'],
  reasoning:['分析推理','拆解问题，比较方案及各自的适用条件。'],
  writing:['内容创作','根据简要提纲生成文案、邮件或产品介绍。'],
  vision:['图文理解','通过 API 提交图文内容，识别图表并整理说明。'],
  art:['创意绘图','从文字生成图片，或提交异步绘图任务。'],
  retrieval:['语义检索','把文本转换成向量，用于相似度匹配和知识库检索。']
}
export const caps={
  vision:'图片输入',thinking:'推理',tools:'函数调用',parallel:'并行工具',
  json:'结构化输出',system:'系统消息',dimensions:'指定向量维度',batch:'多张生成',size:'指定尺寸'
}
export const capabilityKeys={
  chat:['vision','thinking','tools','parallel','json','system'],
  claude:['vision','thinking','tools','system'],
  vector:['dimensions'],image:['batch','size'],drawing:[]
}
export function sceneKeys(type) {
  if(type==='vector')return ['retrieval']
  if(['image','drawing'].includes(type))return ['art']
  return ['support','develop','document','reasoning','writing','vision']
}
export const routes={chat:'/v1/chat/completions',claude:'/v1/messages',vector:'/v1/embeddings',image:'/v1/images/generations',drawing:'/mj/submit/imagine'}
export const interfaces={chat:'Chat Completions',claude:'Messages',vector:'Embeddings',image:'Images',drawing:'Imagine'}
export const groups={text:'文本生成',vision:'图文理解',art:'图像生成',vector:'向量嵌入'}
export const textModel=m=>m.type==='chat'||m.type==='claude'
export const byPiece=m=>m.type==='image'||m.type==='drawing'
export const profileOf=m=>m.profile||{}
export const hasCap=(m,key)=>profileOf(m).capabilities?.includes(key)===true
export const titleOf=m=>profileOf(m).title||m.name
export const labelOf=m=>titleOf(m)===m.name?m.name:titleOf(m)+' · '+m.name
export const groupOf=m=>textModel(m)?'text':byPiece(m)?'art':'vector'
export const vendorOf=m=>profileOf(m).vendor||'本站模型'
export const compatible=(m,n)=>m.name!==n.name&&groupOf(m)===groupOf(n)
export function versions(m,models){
  const p=profileOf(m)
  if(!p.family||!p.version)return []
  return models.filter(n=>n.type===m.type&&profileOf(n).family===p.family&&profileOf(n).vendor===p.vendor&&profileOf(n).version)
    .sort((x,y)=>profileOf(y).version.localeCompare(profileOf(x).version,'zh-CN',{numeric:true}))
}
export const description=m=>profileOf(m).summary||({
  chat:'使用 Chat Completions 或 Responses 构建对话和文本生成应用。具体接口以已配置上游为准。',
  claude:'通过 Messages 协议发送对话内容，可按需开启流式响应。',
  vector:'生成文本向量，用于检索、匹配和聚类。仅按输入量模拟计费。',
  image:'发送绘图描述，等待接口同步返回图片地址或图片数据。',
  drawing:'提交绘图任务后用原令牌查询进度，成功后可继续创作。'
})[m.type]
export function features(m){
  const p=profileOf(m)
  return [textModel(m)?'流式输出':({image:'同步返回',drawing:'异步任务',vector:'文本向量'})[m.type],
    ...((p.capabilities||[]).map(c=>caps[c])),...(p.context?[lengthLabel(p.context)+' 上下文']:[])]
}
export const lengthLabel=n=>!n?'未标注':n%1048576===0?n/1048576+'M':n%1024===0?n/1024+'K':Number(n).toLocaleString('zh-CN')
export const io=m=>[hasCap(m,'vision')?'文本、图片':'文本',textModel(m)?'文本':byPiece(m)?'图片':'向量']
export const countBy=(models,kind)=>models.filter(m=>!kind||groupOf(m)===kind||(kind==='vision'&&hasCap(m,'vision')))
export function filterModels(models,{kind='',vendor='',q='',order='',access=false}={},tokens=[],now=Date.now()){
  const term=q.trim().toLowerCase()
  const list=countBy(models,kind).filter(m=>{
    if(vendor&&vendorOf(m)!==vendor)return false
    if(access&&!tokenScopes(m,tokens,now).length)return false
    const p=profileOf(m)
    return !term||[m.name,titleOf(m),vendorOf(m),p.family,p.version,description(m),groups[groupOf(m)],interfaces[m.type],
      m.type==='chat'?'Responses 对话':m.type==='claude'?'Claude 消息':'',routes[m.type],
      ...features(m),...Object.keys(p.recommendations||{}).map(k=>scenes[k][0])].join(' ').toLowerCase().includes(term)
  })
  if(order==='name')list.sort((a,b)=>titleOf(a).localeCompare(titleOf(b),'zh-CN',{numeric:true}))
  if(order==='recent')list.sort((a,b)=>b.updated-a.updated)
  if(order==='context')list.sort((a,b)=>(profileOf(b).context||0)-(profileOf(a).context||0))
  if(order==='price')list.sort((a,b)=>Number(byPiece(a))-Number(byPiece(b))||
    (byPiece(a)?a.unitRate-b.unitRate:a.inputRate-b.inputRate))
  return list
}
export function tokenScopes(m,tokens,now){
  return tokens.filter(t=>t.active&&(!t.expires||t.expires>now)&&t.models.includes(m.name))
}
export const scenesIn=models=>Object.keys(scenes).filter(k=>models.some(m=>profileOf(m).recommendations?.[k]))
export const picks=(models,k)=>models.filter(m=>profileOf(m).recommendations?.[k])
export function related(m,models){
  const keys=new Set(Object.keys(profileOf(m).recommendations||{}))
  const rank=n=>(m.type===n.type?2:0)+(vendorOf(m)===vendorOf(n)?1:0)+Object.keys(profileOf(n).recommendations||{}).filter(k=>keys.has(k)).length*3
  return models.filter(n=>compatible(m,n)).sort((a,b)=>rank(b)-rank(a)).slice(0,3)
}
// Work with integer millionths throughout. Unit switch may need nine fractional
// digits, so never format a per-thousand price through a six-place formatter.
const micro=s=>{const [w,f='']=s.split('.');return BigInt(w+f.padEnd(6,'0'))}
const decimal=(v,scale)=>{
  const n=v.toString().padStart(scale+1,'0'), frac=n.slice(-scale).replace(/0+$/,'')
  return n.slice(0,-scale)+'.'+frac.padEnd(2,'0')
}
export const rateLabel=(rate,small=false)=>'¥'+decimal(micro(rate),small?9:6)
export function estimate(m,{input=0,output=0,count=1}={}){
  if([input,output,count].some(x=>!Number.isSafeInteger(x)||x<0||x>1_000_000_000))return null
  if(byPiece(m)&&(count<1||count>(m.type==='drawing'?1:8)))return null
  if(textModel(m)&&output>m.maxOutput)return null
  const {context,maxInput}=profileOf(m)
  if(!byPiece(m)&&(maxInput&&input>maxInput||context&&input+(textModel(m)?output:0)>context))return null
  const sum=byPiece(m)?micro(m.unitRate)*BigInt(count):
    (micro(m.inputRate)*BigInt(input)+(textModel(m)?micro(m.outputRate)*BigInt(output):0n)+999999n)/1000000n
  if(sum>9_000_000_000_000_000n)return null
  return '¥'+decimal(sum,6)
}
export function requestBody(m,prompt,route=routes[m.type],opts={}){
  const model=m.name
  if(m.type==='vector')return {model,input:prompt}
  if(byPiece(m)){
    const body={model,prompt}
    if(m.type==='image'){
      if(opts.size)body.size=opts.size
      if(opts.count>1)body.n=opts.count
    }
    return body
  }
  const max=opts.max||Math.min(256,m.maxOutput)
  const body=route==='/v1/responses'?{model,input:prompt,max_output_tokens:max}:
    {model,messages:[{role:'user',content:prompt}],max_tokens:max}
  if(opts.stream)body.stream=true
  if(opts.temperature!==''&&opts.temperature!=null)body.temperature=Number(opts.temperature)
  return body
}
export const defaultPrompt=m=>byPiece(m)?'一片安静的竹林，水彩画':m.type==='vector'?'如何查看今天的用量？':'请用一句话说明 CDN 如何加速网页。'
export const languages=['cURL','Python','Node.js']
// Examples only use site-owned IDs, fixed routes and a local environment
// variable. Never interpolate a user credential or an upstream address.
export function apiExample(url,body,lang='cURL'){
  const json=JSON.stringify(body,null,2)
  if(lang==='Python')return [
    'import json, os','from urllib.request import Request, urlopen','',
    // Convert JSON literals only outside quoted strings, retaining readable indentation.
    'payload = '+json.replace(/"(?:\\.|[^"\\])*"|\b(?:true|false|null)\b/g,
      t=>({true:'True',false:'False',null:'None'})[t]||t),
    'request = Request('+JSON.stringify(url)+',',
    '    data=json.dumps(payload).encode("utf-8"),',
    '    headers={"Content-Type": "application/json"})',
    'request.add_unredirected_header("Authorization", "Bearer " + os.environ["KUOCAI_KEY"])',
    'with urlopen(request, timeout=120) as response:',
    ...(body.stream?['    for line in response:','        print(line.decode("utf-8"), end="", flush=True)']:['    print(json.load(response))'])
  ].join('\n')
  if(lang==='Node.js')return [
    '// 保存为 relay.mjs，使用 Node.js 18 或更高版本运行',
    'const key = process.env.KUOCAI_KEY','if (!key) throw new Error("请设置 KUOCAI_KEY")',
    'const payload = '+json,'const response = await fetch('+JSON.stringify(url)+', {',
    '  method: "POST", redirect: "error",','  headers: { "Content-Type": "application/json", Authorization: "Bearer " + key },',
    '  body: JSON.stringify(payload)','})',
    'if (!response.ok) throw new Error(await response.text())',
    ...(body.stream?['for await (const part of response.body.pipeThrough(new TextDecoderStream())) {','  process.stdout.write(part)','}']:['console.log(await response.json())'])
  ].join('\n')
  const shell=s=>"'"+s.replaceAll("'","'\\''")+"'"
  return ['curl -sS'+(body.stream?' -N':'')+' '+shell(url),'  -H "Authorization: Bearer ${KUOCAI_KEY:?请设置 KUOCAI_KEY}"',
    "  -H 'Content-Type: application/json'",'  --data-binary '+shell(json)].join(' \\\n')
}
