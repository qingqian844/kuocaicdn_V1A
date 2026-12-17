import {scenes,sceneKeys,capabilityKeys,caps,groups,interfaces,routes,textModel,byPiece,
  titleOf,labelOf,vendorOf,description,features,lengthLabel,io,profileOf,versions,groupOf,related,tokenScopes,
  scenesIn,picks,filterModels,countBy,rateLabel,estimate,languages,requestBody,defaultPrompt,apiExample} from './model-spec.js'

export const selectedId=()=>new URLSearchParams(location.hash.split('?')[1]||'').get('m')||''
export const targetHash=(view,id='')=>'#'+view+(id?'?m='+encodeURIComponent(id):'')
export function createMarket(ui){
  const {root,dialogs,getState,h,num,button,badge,icon,types,info,title,head,empty,row,between,link,card,pad,stack,
    kv,field,check,selectOptions,strip,dialog,toast,end,closeDialog}=ui
  const all=()=>getState().models
  const lookup=k=>all().find(m=>m.name===k)
  const scopes=m=>tokenScopes(m,getState().tokens,getState().now)
  const text=(label,cls='text-muted')=>`<span class="${cls}">${h(label)}</span>`
  const nav=(view,id,label,cls='link-primary')=>`<a href="${h(targetHash(view,id))}" class="${cls}">${h(label)}</a>`
  const iconBtn=(label,a,id='',glyph='copy')=>`<button type="button" class="btn btn-icon btn-sm btn-ghost-secondary" data-do="${a}" data-id="${h(id)}" title="${h(label)}" aria-label="${h(label)}">${icon(glyph)}</button>`
  const choose=(label,id,items,value,cls='')=>`<select class="form-select form-select-sm ${cls}" aria-label="${h(label)}" id="${id}">${selectOptions(items,value)}</select>`
  const segments=(label,action,items,value)=>`<div class="nav nav-segment nav-pills kc-options" role="group" aria-label="${h(label)}">${items.map(([k,v])=>
    `<button class="nav-link${k===value?' active':''}" type="button" data-do="${action}" data-id="${h(k)}" aria-pressed="${k===value}">${h(v)}</button>`).join('')}</div>`
  const art=m=>`<span class="icon icon-soft-${({chat:'primary',claude:'success',image:'danger',drawing:'warning',vector:'info'})[m.type]} kc-model-icon" aria-hidden="true"><i class="bi-${({chat:'chat-dots',claude:'chat-left-text',image:'image',drawing:'palette',vector:'diagram-3'})[m.type]}"></i></span>`
  const idLine=m=>`<div class="kc-id"><code>${h(m.name)}</code>${iconBtn('复制模型名称 '+m.name,'copyName',m.name)}</div>`
  const scopeBadge=m=>scopes(m).length?badge('令牌已授权','good'):badge('暂无授权令牌')
  const modelHeading=(m,scope=true)=>`<div class="kc-model-head">${art(m)}<div class="flex-grow-1"><h3 class="kc-model-title">${nav('models',m.name,titleOf(m),'text-dark')}</h3><span class="small">${h(vendorOf(m))} · ${h(groups[groupOf(m)])}</span></div>${scope?scopeBadge(m):''}</div>`
  const featureRow=m=>`<div class="kc-features">${features(m).map(s=>badge(s)).join('')}</div>`
  const actions=(m,full=false)=>row(nav('play',m.name,'在线体验','btn btn-sm btn-primary')+
    button('API 调用','apiCode',m.name,'small')+(full?button('创建令牌','tokenFor',m.name,'small','key'):nav('models',m.name,'查看详情','btn btn-sm btn-ghost-primary')))
  const getHelp=()=>getState().admin?link('catalog','管理模型','btn'):''
  const noModels=()=>card(empty('box','暂无可用模型',getState().admin?'在「模型定价」添加模型，再到「渠道配置」启用映射。':'本站还没有已上架且配置了渠道的模型，请联系管理员。',getHelp()))
  const missing=()=>card(empty('box','该模型当前不可用','模型可能已下架、停用，或尚未配置有效渠道。请返回广场重新选择。',link('models','返回模型广场','btn')))
  let smallUnit=false
  const unit=()=>smallUnit?'千 Token':'百万 Token'
  const switchUnit=()=>segments('价格单位','marketUnit',[['million','百万 Token'],['thousand','千 Token']],smallUnit?'thousand':'million')
  const rateSummary=m=>byPiece(m)?rateLabel(m.unitRate)+' / '+(m.type==='image'?'张':'任务'):
    '输入 '+rateLabel(m.inputRate,smallUnit)+(textModel(m)?' · 输出 '+rateLabel(m.outputRate,smallUnit):'')+' / '+unit()
  const miniCard=(m,summary='',featured=false)=>`<article class="card kc-model-card">
    <div class="card-body">${modelHeading(m,!featured)}
    ${featured?'<div class="kc-reason">推荐理由</div>':idLine(m)+featureRow(m)}
    <p class="kc-model-summary">${h(summary||description(m))}</p>
    ${featured?'':`<div class="kc-price-line" data-price-id="${h(m.name)}">${h(rateSummary(m))}</div>`}
    ${actions(m)}</div></article>`
  const filterDefaults=()=>({kind:'',vendor:'',q:'',order:'',page:1,access:false})
  let filters=filterDefaults(),scene='',mode='',compareIds=[],guideModel='',guideLang='cURL',guideRoute='',guideStream=false
  const compareBtn=id=>all().length>1?button('模型对比','compare',id,'','compare'):''
  const resetFilters=()=>{filters=filterDefaults()}
  function marketPage(){
    const requested=selectedId()
    if(requested)return lookup(requested)?detail(lookup(requested)):title('模型广场','')+missing()
    const scenesHere=scenesIn(all())
    if(!mode||!scenesHere.length)mode=scenesHere.length?'featured':'all'
    if(!scenesHere.includes(scene))scene=scenesHere[0]||''
    const top=title('模型广场','',compareBtn('')+link('tokens','管理令牌','btn'))
    if(!all().length)return top+noModels()
    const tabs=segments('展示方式','marketMode',[...(scenesHere.length?[['featured','精选模型']]:[]),['all','全部模型 ('+num(all().length)+')']],mode)
    const body=mode==='featured'?featured(scenesHere):allModels()
    return top+`<div id="market-body">${between(tabs+`<nav class="kc-market-links" aria-label="模型接入">${nav('play','','在线体验')+nav('guide','','接入指南')}</nav>`)}
      <div class="mt-3">${body}</div></div>`
  }
  function featured(keys){
    const selected=picks(all(),scene)
    const label=scenes[scene]
    const tabs=`<nav class="kc-scenarios nav nav-tabs" aria-label="应用场景">${keys.map(k=>
      `<button type="button" class="nav-link${scene===k?' active':''}" aria-pressed="${scene===k}" data-do="scene" data-id="${k}">${h(scenes[k][0])}</button>`).join('')}</nav>`
    const picksArea=`<section class="kc-picked">${between(`<div><h3 class="mb-1">${h(label[0])}</h3><p class="mb-0">${h(label[1])}</p></div>`+
      (selected.length>3?button('查看全部 '+selected.length+' 个','morePicks',scene,'small'):''))}
      <div class="kc-market-grid mt-3">${selected.slice(0,3).map(m=>miniCard(m,m.profile.recommendations[scene],true)).join('')}</div>
    </section>`
    const sections=['text','art','vector'].map(k=>{
      const rows=countBy(all(),k)
      if(!rows.length)return ''
      return `<section>${between(`<h3 class="mb-0">${h(groups[k])} ${badge(num(rows.length))}</h3>`+button('查看全部','marketKind',k,'flat','right'))}
        <div class="kc-all-grid mt-2">${rows.slice(0,2).map(m=>miniCard(m)).join('')}</div></section>`
    }).join('')
    return stack(tabs+picksArea+sections)
  }
  function allModels(){
    const vendors=[...new Set(all().map(vendorOf))].sort((a,b)=>a.localeCompare(b,'zh-CN'))
    if(!vendors.includes(filters.vendor))filters.vendor=''
    const kinds=[['','全部'],...Object.entries(groups)].map(([k,v])=>[k,v+' ('+countBy(all(),k).length+')'])
    const category=`<div class="d-flex flex-wrap gap-2 kc-category" role="group" aria-label="模型分类">${kinds.map(([k,v])=>
      `<button type="button" class="btn btn-sm ${filters.kind===k?'btn-primary':'btn-white'}" aria-pressed="${k===filters.kind}" data-do="marketKind" data-id="${k}">${h(v)}</button>`).join('')}</div>`
    const search=`<div class="input-group input-group-merge kc-search"><span class="input-group-text">${icon('search')}</span>
      <input type="search" class="form-control" value="${h(filters.q)}" id="market-search" placeholder="模型、厂商或能力" aria-label="搜索模型、厂商或能力" maxlength="120"></div>`
    const controls=row(choose('模型厂商','market-vendor',[['','全部厂商'],...vendors.map(x=>[x,x])],filters.vendor)+
      choose('排列方式','market-order',[['','默认顺序'],['name','按名称'],['recent','最近更新'],['context','上下文从长到短'],['price','单价从低到高']],filters.order)+
      `<label class="form-check mb-0 ms-1"><input type="checkbox" class="form-check-input" id="market-access" ${filters.access?'checked':''}>令牌已授权</label>`+
      button('重置','marketClear','','flat'))
    return stack(pad(stack(between(category+search)+between(controls+switchUnit())))+
      `<div id="market-results" aria-live="polite">${results()}</div>`)
  }
  function results(){
    const {tokens,now}=getState()
    let items=filterModels(all(),filters,tokens,now)
    if(filters.scene)items=picks(items,filters.scene)
    const limit=12,pages=Math.ceil(items.length/limit)
    filters.page=Math.min(filters.page,pages||1)
    const offset=limit*(filters.page-1)
    const explanation=filters.order==='price'?'按输入单价排序，按张或任务计价的模型单独排在后面。':''
    if(!items.length)return card(empty('search','没有匹配的模型','请更换分类或关键词，或清除当前筛选条件。',button('清除筛选','marketClear')))
    return stack(between(`<span>${filters.scene?h(scenes[filters.scene][0])+' · ':''}共 ${items.length} 个模型</span>`+text(explanation,'small'))+
      `<div class="kc-all-grid">${items.slice(offset,offset+limit).map(m=>miniCard(m)).join('')}</div>`+
      (pages>1?between(`<span>第 ${filters.page} / ${pages} 页</span>`+row((offset?button('上一页','modelPage',String(filters.page-1)):'')+
      (filters.page<pages?button('下一页','modelPage',String(filters.page+1)):''))):''))
  }

  function rates(m){
    const item=(label,rate,scale)=>`<div><span class="small">${h(label)}</span><h3 class="my-1">${h(rateLabel(rate,scale))}</h3><small>/ ${byPiece(m)?(m.type==='image'?'张':'任务'):unit()}</small></div>`
    return `<div class="kc-rate-grid">${byPiece(m)?item('生成单价',m.unitRate,false):
      item('输入',m.inputRate,smallUnit)+(textModel(m)?item('输出',m.outputRate,smallUnit):'')}</div>`
  }
  function priceBlock(m){
    const quantity=(name,label,value,min,max)=>`<label class="form-label mb-0">${h(label)}<input class="form-control form-control-sm mt-2" type="number" inputmode="numeric" name="${name}" required step="1" min="${min}" max="${max}" value="${value}"></label>`
    const {maxInput,context}=profileOf(m)
    const maxTokens=maxInput||context||1e9
    const output=textModel(m)?Math.min(256,m.maxOutput):0
    const input=Math.min(1000,maxTokens,context?context-output:1e9)
    const amount=byPiece(m)?(m.type==='drawing'?'每次提交 1 个任务':quantity('count','返回张数',1,1,8)):
      quantity('input','输入 Token',input,0,maxTokens)+(textModel(m)?quantity('output','输出 Token',output,0,m.maxOutput):'')
    return card(head('模型价格',byPiece(m)?badge('按结果计价'):switchUnit())+`<div class="card-body">
      <div data-prices>${rates(m)}</div>
      <hr class="my-3"><h5>费用试算</h5><div id="kc-estimate" class="kc-amounts">${amount}</div>
      <div class="kc-kv mt-2"><span>单次模拟费用</span><output class="fw-semibold" id="kc-quote" aria-live="polite"></output></div>
      <p class="mb-0 small">按本站固定单价试算，费用向上取整至 0.000001 元。${m.type==='drawing'?'成功后结算。':'实际以调用记录为准。'}</p></div>`)
  }
  function updateQuote(){
    const out=root.querySelector('#kc-quote'),m=lookup(selectedId())
    if(!out||!m)return
    const fields=Array.from(root.querySelectorAll('#kc-estimate input'))
    const values=Object.fromEntries(fields.map(el=>[el.name,el.valueAsNumber]))
    const price=estimate(m,values)
    const {context}=profileOf(m)
    const tooLong=context&&(values.input||0)+(values.output||0)>context
    const invalid=fields.find(el=>!el.validity.valid)
    out.textContent=invalid?'请输入 '+invalid.min+' 至 '+num(invalid.max)+' 的整数':
      tooLong?'输入与输出之和不能超过 '+num(context)+' Token':price||'超出单次费用上限'
    out.classList.toggle('text-danger',!price||!!invalid||!!tooLong)
  }
  function detail(m){
    const meta=profileOf(m),options=versions(m,all()),other=related(m,all()),access=scopes(m)
    const picker=options.length>1?choose('选择模型版本','market-version',options.map(n=>[n.name,n.profile.version+' · '+titleOf(n)]),m.name):
      (meta.version?badge(meta.version,'blue'):'')
    const overview=pad(`<div class="kc-detail-head">${art(m)}<div class="flex-grow-1">
      ${row(`<h2 class="mb-0 text-break">${h(titleOf(m))}</h2>`+picker+scopeBadge(m))}
      <div class="d-flex gap-2 flex-wrap align-items-center">${idLine(m)}<span class="small">${h(vendorOf(m))} · ${h(types[m.type])}</span></div>
      </div>${actions(m,true)}</div>`)
    const intro=card(head('模型介绍')+`<div class="card-body">${stack(featureRow(m)+`<p class="mb-0 text-break">${h(description(m))}</p>`+
      (meta.description?`<p class="kc-paragraph mb-0">${h(meta.description)}</p>`:'')+
      (meta.recommendations?`<div class="kc-recommendations">${Object.entries(meta.recommendations).map(([k,v])=>
        `<div><h5 class="mb-1">${h(scenes[k][0])}</h5><div class="small">${h(v)}</div></div>`).join('')}</div>`:''))}</div>`)
    const [input,output]=io(m)
    const traits=card(head('模型能力与限制')+`<div class="card-body pt-2">${
      kv('输入 / 输出',input+' → '+output)+kv('接口协议',m.type==='chat'?'Chat Completions / Responses':interfaces[m.type])+
      (meta.language?kv('语言',meta.language):'')+
      (!byPiece(m)?kv('上下文长度',lengthLabel(meta.context))+kv('最大输入',meta.maxInput?num(meta.maxInput)+' Token':'未标注'):'')+
      (textModel(m)?kv('本站最大输出',num(m.maxOutput)+' Token'):byPiece(m)?kv('本站请求上限',m.type==='image'?'每次最多 8 张':'每次 1 个任务'):'')+
      (meta.capabilities?.length?kv('已标注能力',meta.capabilities.map(k=>caps[k]).join('、')):'')+
      kv('请求频率','按令牌设置，每分钟 1 至 120 次')+
      kv('已授权令牌',access.length?access.length+' 个，具体上限见令牌设置':'暂无')}
      <p class="small mb-2 mt-2">能力和上下文由站点管理员标注。请求还受上游协议、参数及额度限制。</p>
      ${nav('usage',m.name,'查看本模型调用统计')}</div>`)
    const quick=card(head('快速调用',button('更多语言','apiCode',m.name,'small','code'))+
      `<div class="card-body">${stack(strip(end+routes[m.type])+sampleBlock(m,'cURL',routes[m.type],false)+
      `<small>请先在本地环境设置 <code>KUOCAI_KEY</code>。仅使用本站签发的令牌。</small>`+
      nav('guide',m.name,'查看完整接入指南'))}</div>`)
    const policy=card(head('模型使用说明')+`<div class="card-body pt-2">${(meta.license?kv('许可说明',meta.license):'')+(meta.filing?kv('备案信息',meta.filing):'')}
      ${meta.notice?`<p class="mt-2 kc-paragraph">${h(meta.notice)}</p>`:''}<p class="mb-0 mt-2">${getState().demo?'本机演示使用虚构模型和测试数据，不连接外部服务。':'输入内容会转交给所选模型的上游处理。请勿提交敏感资料，使用输出前请核对内容及适用的模型许可。本站模拟结算，真实上游可能收费。'}</p></div>`)
    const more=other.length?`<section><h3 class="mb-3">相关模型</h3><div class="kc-market-grid">${other.map(n=>miniCard(n)).join('')}</div></section>`:''
    return title('模型详情','',nav('models','','返回模型广场','btn btn-white')+compareBtn(m.name))+
      stack(overview+`<div class="kc-detail-grid">${stack(intro+traits+policy)}${stack(priceBlock(m)+quick)}</div>`+more)
  }
  function compareRows(models){
    const hasTokens=models.some(m=>!byPiece(m)),hasImage=models.some(byPiece)
    const fields=[['厂商',vendorOf],['服务类型',m=>types[m.type]],['版本',m=>profileOf(m).version||'未标注'],
      ['模型名称',m=>m.name],['输入 → 输出',m=>io(m).join(' → ')],
      ...(hasTokens?[
        ['上下文长度',m=>byPiece(m)?'—':lengthLabel(profileOf(m).context)],
        ['最大输入',m=>byPiece(m)?'—':lengthLabel(profileOf(m).maxInput)],
        ['最大输出',m=>textModel(m)?num(m.maxOutput)+' Token':'—'],
        ['输入 / '+unit(),m=>byPiece(m)?'—':rateLabel(m.inputRate,smallUnit)],
        ['输出 / '+unit(),m=>!textModel(m)?'—':rateLabel(m.outputRate,smallUnit)]
      ]:[]),
      ...(hasImage?[['图片 / 任务',m=>byPiece(m)?rateSummary(m):'—']]:[]),
      ['模型能力',m=>features(m).join('、')],['推荐场景',m=>Object.keys(profileOf(m).recommendations||{}).map(k=>scenes[k][0]).join('、')||'未标注'],
      ['令牌授权',m=>scopes(m).length+' 个'],['请求限制',m=>scopes(m).length?[...new Set(scopes(m).map(t=>t.rpm))].sort((a,b)=>a-b).join('、')+' 次 / 分钟，按令牌':'创建令牌时设置']]
    const priority=['厂商','服务类型','上下文长度','最大输出','输入 / '+unit(),'输出 / '+unit(),'图片 / 任务']
    const rank=label=>priority.includes(label)?priority.indexOf(label):priority.length
    fields.sort(([a],[b])=>rank(a)-rank(b))
    return `<div class="table-responsive kc-compare-wrap"  tabindex="0"><table class="table table-borderless table-thead-bordered kc-compare mb-0"><thead class="thead-light"><tr><th scope="col">对比项</th>${
      models.map(m=>`<th scope="col">${nav('models',m.name,titleOf(m))}</th>`).join('')}</tr></thead><tbody>
      ${fields.map(([label,get])=>{
        const values=models.map(get)
        return `<tr${new Set(values).size===1?' data-equal':''}><th scope="row">${h(label)}</th>${values.map(v=>`<td>${h(v)}</td>`).join('')}</tr>`
      }).join('')}<tr><th scope="row">在线体验</th>${models.map(m=>`<td>${nav('play',m.name,'去体验')}</td>`).join('')}</tr></tbody></table></div>`
  }
  function renderCompare(){
    const holder=dialogs.querySelector('#market-compare')
    const models=compareIds.map(lookup).filter(Boolean)
    const selects=compareIds.map((id,i)=>`<label class="form-label mb-0">模型 ${i+1}${i===2?'（可选）':''}
      <select data-compare="${i}" aria-label="第 ${i+1} 个模型" class="form-select mt-2">${i===2?'<option value="">不添加第三个模型</option>':''}${all().map(m=>
        `<option value="${h(m.name)}" ${m.name===id?'selected':compareIds.includes(m.name)?'disabled':''}>${h(labelOf(m))}</option>`).join('')}</select></label>`)
    const different=holder.querySelector('#only-different')?.checked||false
    holder.innerHTML=stack(`<div class="kc-compare-pickers">${selects.slice(0,Math.min(all().length,3)).join('')}</div>`+
      between(check('只看差异','only-different',different).replace('name="only-different"','id="only-different"')+
        (models.some(m=>!byPiece(m))?switchUnit():''))+compareRows(models)+
      '<small>单价来自本站当前配置。不同计价单位请分别比较，图像处理按返回张数或成功任务数计价。</small>')
    holder.classList.toggle('kc-diff',different)
  }
  function compare(id){
    const rows=all()
    const m=lookup(id)||rows[0],second=related(m,rows)[0]||rows.find(n=>n.name!==m.name)
    if(!second)return toast('至少需要两个可用模型')
    compareIds=[m.name,second.name,'']
    dialog('模型对比','<div id="market-compare"></div>')
    renderCompare()
  }

  function sampleBlock(m,lang,route,stream,body=null){
    const code=apiExample(end+route,body||requestBody(m,defaultPrompt(m),route,{stream}),lang)
    return `<div data-sample>${between(`<strong class="small">${h(lang)}</strong>`+button('复制示例','copySample','','small','copy'))}
      <pre class="kc-example mt-2" tabindex="0">${h(code)}</pre></div>`
  }
  function apiView(m,modal){
    const route=m.type==='chat'&&guideRoute==='/v1/responses'?guideRoute:routes[m.type]
    const options=all().map(n=>[n.name,labelOf(n)])
    const routesList=[['/v1/chat/completions','Chat Completions'],['/v1/responses','Responses']]
    const pick=!modal?choose('示例模型','api-model',options,m.name):''
    const method=m.type==='chat'?choose('示例接口','api-route',routesList,route):''
    const streaming=textModel(m)&&guideStream
    const controls=row(pick+method+(textModel(m)?check('流式输出','api-stream',streaming):''))
    const buttonBar=row(segments('示例语言','sampleLang',languages.map(k=>[k,k]),guideLang))
    const address=stack(`<div><h5>对外模型名称</h5>${strip(m.name)}</div>
      <div><h5>POST 请求地址</h5>${strip(end+route)}</div>`)
    const notes=({
      chat:'Chat 和 Responses 的请求格式不同。请先向管理员确认当前上游支持所选接口。',
      vector:'按输入 Token 计算模拟费用。响应的 data 字段包含生成的向量。',
      image:'同步返回图片地址或图片数据，按实际返回张数计算模拟费用。',
      drawing:'提交后保留 result 中的本站任务号。用同一令牌查询进度，成功后可继续创作。',
      claude:'使用 Messages 协议。本站支持 Bearer 令牌，也接受单独的 x-api-key 请求头。'
    })[m.type]
    return stack(controls+address+`<p class="small mb-0">将本站令牌放在本地环境变量 <code>KUOCAI_KEY</code> 中。${h(notes)}</p>`+
      buttonBar+sampleBlock(m,guideLang,route,streaming)+(m.type==='drawing'?strip(end+'/mj/task/{id}/fetch'):'')+
      row(nav('play',m.name,'在线体验','btn btn-primary btn-sm')+button('创建令牌','tokenFor',m.name,'small')+
        (modal?nav('guide',m.name,'完整接入指南'):nav('models',m.name,'模型详情'))))
  }
  function showApi(m){
    if(!m)return
    guideModel=m.name;guideRoute='';guideStream=false
    dialog('API 调用 · '+titleOf(m),`<div id="market-api">${apiView(m,true)}</div>`)
  }
  function guide(){
    const requested=selectedId()
    const m=requested?lookup(requested):lookup(guideModel)||all()[0]
    const top=title('接入指南','',link('tokens','管理令牌','btn'))
    if(!m)return top+(requested?missing():noModels())
    if(guideModel!==m.name){guideRoute='';guideStream=false}
    guideModel=m.name
    const help=card(head('接入准备')+`<div class="card-body">${stack(`<ol class="kc-steps mb-0"><li>在${link('models','模型广场')}找到要使用的模型，复制对外名称。</li><li>在${link('tokens','访问令牌')}创建包含该模型的令牌，在本地配置 <code>KUOCAI_KEY</code>。</li><li>选择语言并发送示例请求，随后在${link('logs','调用记录')}核对状态和用量。</li></ol>`+
      '<div><h5>OpenAI 兼容 Base URL</h5>'+strip(end+'/v1')+'</div>'+
      '<div><h5>本令牌可见模型</h5>'+strip(end+'/v1/models')+'</div>'+
      '<div><h5>本令牌用量</h5>'+strip(end+'/v1/usage')+'</div>'+
      info('查询接口使用 GET，请携带 Authorization 请求头。请勿在浏览器地址栏拼接令牌。'))}</div>`)
    const reference=card(head('接口一览')+'<div class="card-body pt-2">'+
      [['GET','/v1/models','模型列表'],['GET','/v1/usage','令牌用量'],['POST','/v1/chat/completions','对话'],['POST','/v1/responses','Responses'],
      ['POST','/v1/messages','消息'],['POST','/v1/embeddings','向量'],['POST','/v1/images/generations','图片'],
      ['POST','/mj/submit/imagine','提交绘图'],['GET','/mj/task/{id}/fetch','查询任务'],['POST','/mj/submit/change','继续创作']].map(([method,path,label])=>kv(label,method+' '+path)).join('')+'</div>')
    const errors=card(head('常见问题')+'<div class="card-body pt-2">'+
      [['400','检查 JSON 结构、模型与接口是否匹配，以及最大输出设置。'],['401','检查本站令牌是否有效、暂停或已过期。'],['402','核对原余额、模拟额度、处理中的预留和令牌累计上限。'],['403','检查模型是否已上架、令牌授权范围与本站账号状态。'],['429','达到频率或并发限制，请等待后重试。'],['502 / 503','渠道或服务暂不可用，请保留请求编号并联系管理员。']].map(([code,desc])=>kv(code,desc)).join('')+'</div>')
    return top+stack(`<div class="kc-detail-grid">${stack(card(head('代码示例')+`<div class="card-body" id="market-guide">${apiView(m,false)}</div>`)+reference)}${stack(help+errors)}</div>`)
  }
  function redrawExample(selector){
    const modal=dialogs.querySelector('#market-api'),out=modal||root.querySelector('#market-guide')
    const m=lookup(guideModel)
    if(!out||!m)return
    // Replace the sample pane only. The page and Bootstrap focus trap stay mounted.
    out.innerHTML=apiView(m,!!modal)
    if(selector)out.querySelector(selector)?.focus({preventScroll:true})
  }
  function profileEditor(m){
    if(!getState().admin||!m)return
    const p=profileOf(m)
    const input=(key,label,max,placeholder='')=>field(label,key,p[key]||'',`maxlength="${max}" placeholder="${h(placeholder)}"`)
    const pair=(a,b)=>`<div class="kc-grid">${a+b}</div>`
    const number=(key,label)=>field(label,key,p[key]||'','type="number" min="1" step="1" max="100000000" placeholder="留空表示未标注"')
    const capabilityList=capabilityKeys[m.type]
    const flags=capabilityList.length?`<fieldset><legend class="form-label">上游已确认的能力</legend><div class="kc-checks">${capabilityList.map(k=>
      `<label class="form-check mb-0"><input type="checkbox" class="form-check-input" name="capabilities" value="${k}" ${hasFlag(k)?'checked':''}>${h(caps[k])}</label>`).join('')}</div></fieldset>`:''
    function hasFlag(k){return p.capabilities?.includes(k)}
    const reasons=sceneKeys(m.type).map(key=>field(scenes[key][0],'scene-'+key,p.recommendations?.[key]||'','maxlength="112" placeholder="填写推荐理由后出现在该场景中"')).join('')
    const section=(name,body,open=false)=>`<details class="kc-section"${open?' open':''}><summary>${h(name)}</summary><div class="mt-3">${stack(body)}</div></details>`
    dialog('模型资料 · '+m.name,info('以下资料对站点用户公开。说明中不要填写渠道、密钥或内部上游名称。实际接口、价格与最大输出沿用「模型定价」。')+
      section('基本资料',pair(input('title','展示名称',64,m.name),input('vendor','厂商',48,'留空显示本站模型'))+
      pair(input('family','模型系列',48,'同厂商和接口下使用同一系列'),input('version','版本标识',36,'例如 2.0'))+
      input('summary','模型简介',180,'一句话说明这个模型适合做什么')+
      `<label class="form-label mb-0">详细说明<textarea name="description" rows="3" maxlength="900" class="form-control mt-2" placeholder="模型用途、优势与限制">${h(p.description||'')}</textarea></label>`,true)+
      (byPiece(m)&&!flags?'':section('能力与限制',(!byPiece(m)?pair(number('context','上下文长度（Token）'),number('maxInput','最大输入（Token）'))+input('language','支持语言',80):'')+
        flags+text('仅用于模型展示，请按当前上游的真实规格填写。','small')))+
      section('场景推荐',reasons)+section('许可与使用说明',input('license','许可说明',140)+input('filing','备案信息',140)+input('notice','使用须知',260)),
      '保存资料',v=>({action:'model.profile',name:m.name,updated:m.updated,profile:{
        ...Object.fromEntries(['title','vendor','family','version','summary','description','language','license','filing','notice'].map(k=>[k,v.get(k)?.trim()||''])),
        context:v.get('context')?Number(v.get('context')):null,maxInput:v.get('maxInput')?Number(v.get('maxInput')):null,
        capabilities:v.getAll('capabilities'),recommendations:Object.fromEntries(sceneKeys(m.type).filter(k=>v.get('scene-'+k)?.trim()).map(k=>[k,v.get('scene-'+k).trim()]))
      }}))
    dialogs.querySelectorAll('details input').forEach(input=>input.addEventListener('invalid',()=>{input.closest('details').open=true}))
  }

  function rerender(focus){
    const container=root.querySelector('#market-body')
    if(!container)return
    const doc=document.createElement('template')
    doc.innerHTML=marketPage()
    container.replaceWith(doc.content.querySelector('#market-body'))
    if(focus)root.querySelector(focus)?.focus({preventScroll:true})
  }
  function refreshResults(){const out=root.querySelector('#market-results');if(out)out.innerHTML=results()}
  function unitRefresh(){
    const m=lookup(selectedId())
    if(m&&root.querySelector('[data-prices]')){root.querySelector('[data-prices]').innerHTML=rates(m);updateQuote()}
    root.querySelectorAll('[data-price-id]').forEach(node=>{node.textContent=rateSummary(lookup(node.dataset.priceId))})
    root.querySelectorAll('[data-do=marketUnit]').forEach(b=>{
      const active=b.dataset.id===(smallUnit?'thousand':'million')
      b.classList.toggle('active',active)
      b.setAttribute('aria-pressed',String(active))
    })
    if(dialogs.querySelector('#market-compare')){
      renderCompare()
      dialogs.querySelector('[data-do=marketUnit][aria-pressed=true]')?.focus({preventScroll:true})
    }
  }
  function handle(action,id){
    switch(action){
      case 'marketMode':mode=id;rerender('[data-do=marketMode][aria-pressed=true]');break
      case 'scene':scene=id;rerender('[data-do=scene][aria-pressed=true]');break
      case 'marketKind':
        if(mode!=='all'){resetFilters();window.scrollTo(0,0)}
        mode='all';filters.kind=id;filters.page=1;filters.scene=''
        rerender('[data-do=marketKind][aria-pressed=true]');break
      case 'morePicks':mode='all';resetFilters();filters.scene=id;rerender('#market-search');break
      case 'marketClear':resetFilters();rerender('#market-search');break
      case 'modelPage':
        filters.page=Number(id);refreshResults()
        root.querySelector('#market-results a')?.focus({preventScroll:true});root.querySelector('#market-search')?.scrollIntoView({block:'center'});break
      case 'marketUnit':smallUnit=id==='thousand';unitRefresh();break
      case 'compare':compare(id);break
      case 'apiCode':showApi(lookup(id));break
      case 'sampleLang':guideLang=id;redrawExample('[data-do=sampleLang][aria-pressed=true]');break
      case 'profileEditor':profileEditor(getState().catalog?.find(x=>x.name===id));break
      default:return false
    }
    return true
  }
  function changed(e){
    const node=e.target
    if(node.id==='market-version'){location.hash=targetHash('models',node.value);return}
    if(node.id==='api-model'){
      guideModel=node.value;guideStream=false;guideRoute=''
      history.replaceState(null,'',targetHash('guide',guideModel))
      redrawExample('#api-model')
      root.querySelectorAll('[data-model-tab]').forEach(a=>a.href=targetHash(a.dataset.modelTab,a.dataset.modelTab==='models'?'':guideModel))
    }
    if(node.id==='api-route'){guideRoute=node.value;redrawExample('#api-route')}
    if(node.name==='api-stream'){guideStream=node.checked;redrawExample('[name=api-stream]')}
    if(node.id==='only-different')node.closest('#market-compare').classList.toggle('kc-diff',node.checked)
    if(node.matches('[data-compare]')){
      const idx=Number(node.dataset.compare)
      if(!compareIds.includes(node.value)||!node.value)compareIds[idx]=node.value
      renderCompare()
      dialogs.querySelectorAll('[data-compare]')[idx].focus({preventScroll:true})
    }
    if(node.id==='market-order'||node.id==='market-access'||node.id==='market-vendor'){
      if(node.id==='market-access')filters.access=node.checked
      else filters[node.id.slice(7)]=node.value
      filters.page=1;refreshResults()
    }
  }
  root.addEventListener('change',changed)
  dialogs.addEventListener('change',changed)
  dialogs.addEventListener('click',e=>{if(e.target.closest('a[href^="#"]'))closeDialog()})
  root.addEventListener('input',e=>{
    if(e.target.id==='market-search'){filters.q=e.target.value;filters.page=1;refreshResults()}
    if(e.target.closest('#kc-estimate'))updateQuote()
  })
  const settingsFor=m=>guideModel===m.name?{route:guideRoute||routes[m.type],stream:guideStream}:{route:routes[m.type],stream:true}
  return {models:marketPage,guide,handle,updateQuote,missing,sampleBlock,settingsFor}
}


// The playground is a view of the same selected model. No credentials or
// prompts are placed in a link, settings, sample code or browser storage.
export function createPlay(ui,market){
  const {h,root,types,button,icon,row,title,card,pad,stack,grid,info,empty,link,selectOptions,getState,field}=ui
  const choose=m=>getState().models.find(x=>x.name===m)
  const prompts={
    text:[['工单摘要','请把以下工单整理为问题、影响范围和下一步。\n用户发现部分静态资源加载缓慢。'],['解释概念','请用通俗的语言解释 CDN 缓存命中的含义。'],['起草公告','请为一次不影响正常访问的节点升级起草简短公告。']],
    art:[['应用封面','深蓝色暮光下的云层与远山，简洁的杂志封面风格，不含文字。'],['场景插画','清晨的竹林与石径，柔和水彩，疏密有致。']],
    vector:[['常见问题','如何设置静态资源的缓存时间？'],['搜索词','查询域名用量']]
  }
  const pick=(label,name,items,selected)=>`<label class="form-label mb-0">${label}<select class="form-select mt-2" name="${name}">${selectOptions(items,selected)}</select></label>`
  function params(m){
    if(textModel(m))return stack((m.type==='chat'?pick('对话接口','endpoint',[['/v1/chat/completions','Chat Completions'],['/v1/responses','Responses']],market.settingsFor(m).route):'')+
      grid(pick('回答风格','temperature',[['','跟随模型'],['0.2','精确 · 0.2'],['0.6','平衡 · 0.6'],['1','创意 · 1.0']],'')+
        field('最大输出 Token','max',Math.min(m.maxOutput,256),`type="number" required step="1" min="1" max="${m.maxOutput}"`,'本站上限 '+ui.num(m.maxOutput)))+
      `<label class="form-check mb-0"><input class="form-check-input" type="checkbox" name="stream" ${market.settingsFor(m).stream?'checked':''}>使用流式输出</label>`)
    if(m.type==='image'){
      const flags=profileOf(m).capabilities||[]
      return grid((flags.includes('size')?pick('图片尺寸','size',[['','跟随上游'],['1024x1024','正方形 · 1024 × 1024'],['1536x1024','横向 · 1536 × 1024'],['1024x1536','纵向 · 1024 × 1536']],''):'')+
        (flags.includes('batch')?pick('生成张数','count',Array.from({length:8},(_,i)=>[String(i+1),String(i+1)]),'1'):''))+
        '<small>按实际返回的张数模拟计费。可用尺寸和一次生成的数量以上游支持为准。</small>'
    }
    return `<small>${m.type==='drawing'?'绘图提交后，进入「绘图任务」查看进度。':'返回文本向量，仅按输入 Token 模拟计费。'}</small>`
  }
  const tabName=m=>textModel(m)?'text':byPiece(m)?'art':'vector'
  const templateButtons=m=>row(prompts[tabName(m)].map(([text],i)=>button(text,'template',String(i),'small')).join(''))
  const requestData=(form,example=false)=>{
    const v=new FormData(form)
    const m=choose(v.get('model')),route=m.type==='chat'?v.get('endpoint'):routes[m.type]
    const body=requestBody(m,example?defaultPrompt(m):v.get('prompt'),route,{
      max:Number(v.get('max')),stream:!!v.get('stream'),temperature:v.get('temperature'),size:v.get('size'),count:Number(v.get('count'))})
    return {v,m,route,body}
  }
  const tools=m=>row(`<a href="${targetHash('models',m.name)}" class="link-primary">模型详情</a>`+button('创建令牌','tokenFor',m.name,'flat','key'))
  function render(){
    const s=getState(),selected=selectedId(),m=selected?choose(selected):s.models[0]
    const top=title('在线体验','',link('tokens','管理令牌','btn'))
    if(!m)return top+(selected?market.missing():card(empty('play','暂无可用模型','请先配置好模型和渠道。',link('models','模型广场'))))
    const help=s.demo?'本机体验使用合成数据，回答及样图仅用于验证流程。':'模拟结算不扣本站余额。真实上游可能收费，请确认后发送。'
    const form=`<form class="card-body d-flex flex-column gap-3" autocomplete="off" id="playground">
      <div class="d-flex align-items-center flex-wrap justify-content-between gap-2"><h4 class="mb-0">发起请求</h4>${tools(m)}</div>
      <label class="form-label mb-0">模型<select class="form-select mt-2" name="model" id="test-model">${selectOptions(s.models.map(n=>[n.name,labelOf(n)]),m.name)}</select></label>
      <small>${h(types[m.type])} · ${h(description(m))}</small>
      <label class="form-label mb-0">本站访问令牌<input class="form-control mt-2" type="password" autocomplete="off" name="key" placeholder="sk-kc-…" required></label>
      <label class="form-label mb-0">输入内容<textarea class="form-control mt-2" name="prompt" rows="4" required maxlength="6000" placeholder="${byPiece(m)?'描述画面内容、色彩和风格':'输入要发送的文本'}"></textarea></label>
      ${templateButtons(m)}${params(m)}
      <div class="d-flex align-items-center gap-2 flex-wrap"><button type="submit" class="btn btn-primary">${icon('play')} 发送请求</button><button type="button" id="stop-test" class="btn btn-white" disabled>停止接收</button>${button('恢复默认','restoreParams','','flat')}</div>
      <small>令牌和输入内容只保留在本页。切换模型或离开后需重新填写令牌。</small></form>`
    return top+stack(info(help,s.demo?'':'warn')+grid(card(form)+stack(
      pad(stack('<div class="d-flex align-items-center flex-wrap gap-2 justify-content-between"><h4 class="mb-0">响应</h4><span class="small" id="elapsed"></span></div><pre id="play-output" aria-live="polite">等待请求</pre><div id="play-receipt" role="status"></div>'+
        ui.between(link('logs','查看调用记录')+`<a href="${h(targetHash('usage',m.name))}" class="link-primary">本模型调用统计</a>`)))+
      pad(`<details id="test-example" class="kc-section"><summary>查看本次参数的调用示例</summary><p class="small my-2">仅带入模型和参数，使用通用提示词和环境变量。</p><div id="test-example-body"></div></details>`))))
  }
  function sync(){
    const form=root.querySelector('#playground')
    if(!form)return
    const {m,route,body}=requestData(form,true)
    const invalid=form.querySelector('[name=max]:invalid')
    root.querySelector('#test-example-body').innerHTML=invalid?'请先调整最大输出。':market.sampleBlock(m,'cURL',route,!!body.stream,body)
  }
  function bind(runTest){
    const form=root.querySelector('#playground')
    if(!form)return
    form.onsubmit=e=>{e.preventDefault();runTest(e.currentTarget)}
    form.elements.model.onchange=e=>{location.hash=targetHash('play',e.target.value)}
    form.oninput=e=>{if(!['prompt','key','model'].includes(e.target.name))sync()}
    sync()
  }
  function handle(a,id){
    if(!['template','restoreParams'].includes(a))return false
    const form=root.querySelector('#playground')
    if(!form)return true
    if(a==='template'){
      const input=form.elements.prompt
      input.value=prompts[tabName(choose(form.elements.model.value))][Number(id)][1]
      input.focus()
    }else{
      for(const node of form.querySelectorAll('[name=temperature],[name=max],[name=stream],[name=size],[name=count],[name=endpoint]')){
        if(node.type==='checkbox')node.checked=true
        else if(node.tagName==='SELECT')node.selectedIndex=0
        else node.value=node.defaultValue
      }
      sync()
    }
    return true
  }
  return {bind,render,handle,requestData}
}

