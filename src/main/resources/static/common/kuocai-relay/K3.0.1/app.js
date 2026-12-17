import {createMarket,createPlay,selectedId,targetHash} from './market.js'
import {createUsage} from './usage.js'
// The site owns the header, navigation, identity, theme, dropdowns and shell.
// Only populate the relay content, its modal and the active native menu item.
;(() => {
'use strict'
const root=document.getElementById('kc-relay')
const dialogs=document.getElementById('kc-relay-dialog')
const notice=document.getElementById('kc-relay-notice')
const nativeMenu=document.getElementById('navbarVerticalMenuAiRelay')
const $=s=>dialogs.querySelector(s)||root.querySelector(s)
const siteName=document.body.dataset.siteName||'控制台'
// Bootstrap retains the dialog element. Replace its contents, never the element.
const dialogBox=dialogs.querySelector('.modal-dialog')
const modal=new bootstrap.Modal(dialogs)
const dialogOpen=()=>dialogs.classList.contains('show')
const glyphs={
  compare:'arrow-left-right',home:'speedometer',key:'key-fill',wallet:'wallet2',log:'journal-text',task:'images',
  box:'box-seam',channels:'diagram-3',price:'tags',plus:'plus',copy:'clipboard',
  reload:'arrow-clockwise',info:'info-circle',trend:'graph-up',code:'code-slash',
  right:'arrow-right',play:'play-circle',search:'search',detail:'file-earmark-text'
}
const icon=key=>`<i class="bi-${glyphs[key]||'circle'}" aria-hidden="true"></i>`
const identityOk=s=>String(s.actor)===root.dataset.actor && s.admin===(root.dataset.role==='admin')
function startShell(){
  new HSSideNav('.js-navbar-vertical-aside').init()
  new HSFormSearch('.js-form-search')
  HSBsDropdown.init()
  const aside=document.getElementById('aside')
  document.querySelectorAll('#header .navbar-brand, #aside .navbar-brand').forEach(a=>a.setAttribute('aria-label',siteName+' 服务概览'))
  document.getElementById('accountNavbarDropdown')?.setAttribute('aria-label','账户菜单')
  document.getElementById('navbarNotificationsDropdown')?.setAttribute('aria-label','消息通知')
  document.querySelector('#header .bi-x-diamond')?.closest('button')?.setAttribute('aria-label','操作记录')
  const headerToggle=document.querySelector('#header .js-navbar-vertical-aside-toggle-invoker')
  const toggles=document.querySelectorAll('button.js-navbar-vertical-aside-toggle-invoker')
  const overlay=document.querySelector('.navbar-vertical-aside-mobile-overlay')
  const closed=()=>document.body.classList.contains('navbar-vertical-aside-closed-mode')
  const mini=()=>document.body.classList.contains('navbar-vertical-aside-mini-mode')
  let wasExpanded=null
  const sync=()=>{
    const hidden=closed(), expanded=!hidden&&!mini()
    // HSSideNav also uses mini mode when the entire drawer is off screen.
    // Exclude off-screen links from keyboard and hover input, while leaving
    // the host's desktop mini-sidebar and its hover flyouts operational.
    if(hidden&&aside.contains(document.activeElement))headerToggle?.focus({preventScroll:true})
    aside.inert=hidden
    toggles.forEach(b=>{
      if(wasExpanded!==expanded)b.querySelectorAll('[data-bs-toggle="tooltip"]').forEach(i=>bootstrap.Tooltip.getInstance(i)?.hide())
      b.setAttribute('aria-label',expanded?'收起导航':'展开导航')
      b.setAttribute('aria-controls','aside')
      b.setAttribute('aria-expanded',String(expanded))
    })
    if(expanded&&wasExpanded===false&&nativeMenu){
      bootstrap.Collapse.getOrCreateInstance(nativeMenu,{toggle:false}).show()
      nativeMenu.previousElementSibling.setAttribute('aria-expanded','true')
      nativeMenu.previousElementSibling.classList.remove('collapsed')
    }
    wasExpanded=expanded
  }
  new MutationObserver(sync).observe(document.body,{attributes:true,attributeFilter:['class']})
  sync()
  const closeDrawer=()=>{
    if(innerWidth<=1200&&!closed()&&overlay?.getClientRects().length)overlay.click()
  }
  nativeMenu?.addEventListener('click',e=>{
    if(!e.target.closest('[data-relay-page]')||e.ctrlKey||e.metaKey||e.shiftKey||e.altKey)return
    closeDrawer()
  })
  window.addEventListener('keydown',e=>{if(e.key==='Escape'&&!dialogOpen()&&!e.defaultPrevented)closeDrawer()})
}
window.addEventListener('load',startShell,{once:true})

function h(v){return String(v??'').replace(/[&<>"']/g,a=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[a]))}
function money(n){
  if(n==null)return '不可用'
  const [w,f='00']=String(n).split('.')
  return '¥'+w.replace(/\B(?=(\d{3})+(?!\d))/g,',')+'.'+f.slice(0,2).padEnd(2,'0')+f.slice(2,6).replace(/0+$/,'')
}
const num=n=>Number(n||0).toLocaleString('zh-CN')
const stamp=(n,full=false)=>n?new Intl.DateTimeFormat('zh-CN',{timeZone:'Asia/Shanghai',year:full?'numeric':undefined,month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',second:full?'2-digit':undefined,hour12:false}).format(n):'—'
const types={chat:'对话与 Responses',claude:'Claude 消息',vector:'向量嵌入',image:'图片生成',drawing:'异步绘图'}
const editions={'open-source':'开源版',professional:'独立专业版',channel:'渠道版','channel-professional':'渠道派生专业版'}
const states={done:['已完成','good'],held:['处理中','blue'],failed:['失败','bad'],expired:['已过期','warning'],cancelled:['已取消',''],
 SUCCESS:['绘图完成','good'],IN_PROGRESS:['绘制中','blue'],NOT_START:['待处理',''],SUBMITTED:['已提交','blue'],FAILURE:['绘图失败','bad'],CANCELLED:['已停止跟踪',''],EXPIRED:['任务过期','warning']}
const modes={estimate:'估算',reported:'上游用量',unit:'按张计费',capped:'预留封顶'}
const errors={csrf_required:'登录状态变更，请刷新页面重试',relay_unavailable:'本机中转服务暂不可用，请联系管理员',license_required:'当前站点产品许可未生效',user_unavailable:'原站账号已停用或不可用',login_required:'请先登录本站',relay_busy:'中转服务繁忙，请稍后刷新',site_mismatch:'请从本站配置的后台域名访问',host_required:'本站版本和中转服务配置不一致，请联系管理员'}
const pages={
  overview:['用量概览','home'],tokens:['访问令牌','key'],budget:['模拟额度','wallet'],
  jobs:['绘图任务','task'],logs:['调用记录','log'],usage:['调用统计','trend'],models:['模型广场','box'],
  guide:['接入指南','code'],play:['在线体验','play'],
  channels:['渠道配置','channels'],catalog:['模型定价','price']
}
const integration=['models','play','guide']
let state=null,csrf='',metric='calls',toaster,view='overview',currentPage=1,generation=0,running=false,loopTimer
let graph=null
const tones={good:'success',bad:'danger',blue:'primary',warning:'warning'}
const badge=(s,c='')=>`<span class="badge bg-soft-${tones[c]||'secondary'} text-${tones[c]||'secondary'}">${h(s)}</span>`
const status=k=>badge(...(states[k]||[k]))
const button=(label,a,id='',style='',glyph='')=>{
  const tone=style.includes('danger')?'danger':style.includes('primary')?'primary':'white'
  const cls=style.includes('flat')?'btn-sm btn-ghost-'+(tone==='danger'?'danger':'primary'):'btn-'+tone+(style.includes('small')?' btn-sm':'')
  return `<button type="button" data-do="${a}" data-id="${h(id)}" class="btn ${cls}">${glyph?icon(glyph)+' ':''}${h(label)}</button>`
}
const action=(label,a,id='')=>button(label,a,id,'primary','plus')
const info=(s,type='')=>`<div class="alert alert-soft-${type==='warn'?'warning':'primary'} d-flex align-items-start gap-2 mb-0" role="note">${icon('info')}<span>${h(s)}</span></div>`
const empty=(glyph,label,desc,actions='')=>`<div class="card-body text-center py-6"><span class="icon icon-soft-secondary icon-circle mb-3">${icon(glyph)}</span><h4>${h(label)}</h4><p class="text-muted mb-3">${h(desc)}</p>${actions}</div>`
const row=s=>`<div class="d-flex align-items-center flex-wrap gap-2">${s}</div>`
const between=s=>`<div class="d-flex align-items-center justify-content-between gap-2 flex-wrap">${s}</div>`
const link=(key,label,kind='')=>`<a class="${kind.includes('primary')?'btn btn-primary':kind==='btn'?'btn btn-white':'link-primary'}" href="#${key}">${h(label)}</a>`
function title(label,desc,actions=''){
  const isDev=integration.includes(view)
  const tabs=isDev&&view!=='models'?`<nav class="nav nav-segment nav-pills mb-3" aria-label="模型接入">
    ${integration.map(k=>`<a class="nav-link${k===view?' active':''}" href="${h(targetHash(k,k==='models'?'':selectedId()))}" data-model-tab="${k}"${k===view?' aria-current="page"':''}>${pages[k][0]}</a>`).join('')}</nav>`:''
  return `<div class="page-header"><div class="row align-items-center gy-2">
    <div class="col-sm"><div class="d-flex align-items-center flex-wrap gap-2 mb-2">
      <h1 class="page-header-title mb-0">${h(label)} <i class="bi-${glyphs[isDev?'box':pages[view][1]]} nav-icon" aria-hidden="true"></i></h1>
      <span class="badge bg-soft-primary text-primary">模拟结算</span>
      ${state.demo?'<small class="text-muted">本机体验</small>':''}</div></div>
    <div class="col-sm-auto mb-2">${row(`<button type="button" class="btn btn-white btn-icon" data-do="retry" aria-label="刷新数据" title="刷新数据">${icon('reload')}</button>`+actions)}</div>
    </div></div>${tabs}${desc?`<p class="text-muted mb-3">${h(desc)}</p>`:''}`
}
const head=(label,actions='',desc='')=>`<div class="card-header card-header-content-sm-between gap-2 flex-wrap"><div><h4 class="card-header-title">${h(label)}</h4>${desc?`<small>${h(desc)}</small>`:''}</div>${actions}</div>`
const kv=(label,value)=>`<div class="kc-kv"><span>${h(label)}</span><span class="fw-semibold text-body">${h(value)}</span></div>`
const grid=content=>`<div class="kc-grid">${content}</div>`
const card=content=>`<section class="card">${content}</section>`
const pad=content=>`<section class="card card-body">${content}</section>`
const stack=content=>`<div class="d-flex flex-column gap-3">${content}</div>`
const stat=(glyph,label,note,value)=>`<div class="col-lg-4"><div class="d-flex">
    <div class="flex-grow-1 text-break"><h6 class="card-subtitle mb-3">${h(label)}</h6>
      <h3 class="card-title mb-1">${h(value)}</h3><small class="text-muted">${h(note)}</small></div>
    <span class="icon icon-soft-secondary icon-sm icon-circle ms-3">${icon(glyph)}</span></div></div>`
const metrics=s=>pad(`<div class="row col-lg-divider gx-lg-6 gy-3">${s}</div>`)
const table=(labels,rows)=>`<div class="table-responsive datatable-custom" tabindex="0">
  <table class="table table-borderless table-thead-bordered table-nowrap table-align-middle card-table table-hover mb-0 kc-table">
    <thead class="thead-light"><tr>${labels.map(s=>`<th scope="col">${h(s||'操作')}</th>`).join('')}</tr></thead>
    <tbody>${rows.map(r=>`<tr>${r.map((x,i)=>`<td data-label="${h(labels[i]||'操作')}"><div>${x}</div></td>`).join('')}</tr>`).join('')}</tbody>
  </table></div>`
const strip=value=>`<div class="input-group kc-copy"><code class="form-control bg-light">${h(value)}</code>${button('复制','copy','','','copy')}</div>`
const end=location.origin+'/api/ai-relay'
const selectOptions=(items,selected='')=>items.map(([id,label])=>`<option value="${h(id)}"${id===selected?' selected':''}>${h(label)}</option>`).join('')
function toast(s) {
  const node=dialogOpen()?$('#modal-msg'):notice
  if(!node)return
  node.hidden=false
  node.textContent=s
  if(node===notice){clearTimeout(toaster);toaster=setTimeout(()=>{node.hidden=true},3200)}
}
async function request(action=null) {
  const opts={credentials:'same-origin',cache:'no-store',redirect:'error',signal:AbortSignal.timeout(24000),headers:{'Accept':'application/json','X-Requested-With':'XMLHttpRequest'}}
  if(action){Object.assign(opts,{method:'POST',body:JSON.stringify(action)});opts.headers['Content-Type']='application/json';opts.headers['X-CSRF-Token']=csrf}
  const r=await fetch('/ai-relay/'+(action?'manage':'state'),opts)
  if(!action)csrf=r.headers.get('X-CSRF-Token')||''
  let val
  try{val=await r.json()}catch{throw Error('本站没有返回可读取的响应，请刷新或重新登录')}
  if(!r.ok)throw Error(errors[val.error?.code]||val.error?.message||'请求未完成，请稍后重试')
  if(!action&&(!csrf||val.wallet?.mode!=='simulation'))throw Error('站点身份或模拟结算状态异常')
  return val
}
function getSelected(){return state?.models.find(m=>m.name===selectedId())}
function menu(){
  const accent=getComputedStyle(root).getPropertyValue('--bs-body-bg').trim()
  root.dataset.skin=dialogs.dataset.skin=accent.toLowerCase()==='#1e2022'?'dark':'light'
  const current=integration.includes(view)?'models':view==='usage'?'logs':view
  nativeMenu?.querySelectorAll('[data-relay-page]').forEach(a=>{
    const selected=current===a.dataset.relayPage
    a.classList.toggle('active',selected)
    if(selected)a.setAttribute('aria-current','page')
    else a.removeAttribute('aria-current')
  })
  const selected=view==='models'&&selectedId()&&getSelected()
  document.title=siteName+' '+(selected?(selected.profile?.title||selected.name)+' · 模型详情':pages[view][0])+' · AI 中转站'
}
const series=[['calls','请求数'],['tokens','Token'],['spent','模拟费用']]
const metricLabel=n=>metric==='spent'?money(Number(n).toFixed(6)):num(n)
function chart(){
  const data=state.trends,values=data.map(d=>Number(d[metric]))
  const peak=Math.max(...values)
  const sum=values.reduce((a,v)=>a+v,0)
  const segments=`<ul class="nav nav-segment nav-pills" aria-label="用量指标">${series.map(([k,t])=>
    `<li class="nav-item"><button class="nav-link${metric===k?' active':''}" data-do="metric" data-id="${k}" aria-pressed="${metric===k}">${t}</button></li>`).join('')}</ul>`
  const text=data.map((d,i)=>d.day+' '+metricLabel(values[i])).join('，')
  return card(head('近 7 天用量',segments)+`<div class="card-body">
    <div class="chartjs-custom kc-trend"><canvas id="kc-usage-chart" role="img" aria-label="${h(text)}"></canvas></div>
    <div class="d-flex justify-content-between mt-3 text-muted small"><span>${peak===0?'暂无用量':'峰值 '+metricLabel(peak)}</span><span>合计 ${metricLabel(sum)}</span></div>
    </div>`)
}
function plot(){
  const canvas=$('#kc-usage-chart')
  if(!canvas)return
  const dates=state.trends.map(d=>d.day.slice(5).replace('-','/'))
  const values=state.trends.map(d=>Number(d[metric]))
  const label=series.find(([k])=>k===metric)[1]
  const fallback=()=>{
    const slot=canvas.parentElement
    slot.className=''
    slot.innerHTML=table(['日期',label],dates.map((d,i)=>[h(d),h(metricLabel(values[i]))]))
  }
  if(!window.Chart)return fallback()
  const style=getComputedStyle(root)
  const color=style.getPropertyValue('--kc-plugin-accent').trim()||style.getPropertyValue('--bs-primary').trim()||'#377dff'
  const text=style.getPropertyValue('--bs-body-color').trim()||'#677788'
  const border=style.getPropertyValue('--bs-border-color').trim()||'rgba(140,152,164,.2)'
  try{
    const fade=canvas.getContext('2d').createLinearGradient(0,0,0,235)
    fade.addColorStop(0,window.Chart.helpers.color(color).alpha(.18).rgbString())
    fade.addColorStop(1,window.Chart.helpers.color(color).alpha(0).rgbString())
    graph=new Chart(canvas,{type:'line',data:{labels:dates,datasets:[{
      label,data:values,fill:true,tension:.32,cubicInterpolationMode:'monotone',borderColor:color,
      backgroundColor:fade,borderWidth:2.5,pointRadius:3,pointHoverRadius:5,
      pointBorderColor:color,pointBackgroundColor:style.getPropertyValue('--bs-body-bg').trim()||'#fff'
    }]},options:{
      responsive:true,maintainAspectRatio:false,animation:false,locale:'zh-CN',
      interaction:{mode:'index',intersect:false},
      layout:{padding:{right:4,top:3}},
      plugins:{legend:{display:false},tooltip:{displayColors:false,callbacks:{label:ctx=>label+'  '+metricLabel(ctx.parsed.y)}}},
      scales:{
        x:{grid:{drawBorder:false,display:false},ticks:{color:text,maxRotation:0,autoSkip:true}},
        y:{beginAtZero:true,grid:{drawBorder:false,borderDash:[3,4],color:border},ticks:{color:text,
          precision:metric==='spent'?6:0,maxTicksLimit:6,callback:v=>metric==='spent'?metricLabel(v):num(v)}}
      }
    }})
  }catch{fallback()}
}
const setupAction=()=>state.models.length?action('创建令牌','newToken'):state.admin?link(state.catalog.length?'channels':'catalog',state.catalog.length?'配置渠道':'添加模型','btn primary'):link('models','查看模型广场','btn')
function overview(){
  const w=state.wallet
  const valid=state.tokens.filter(t=>t.active&&(!t.expires||t.expires>state.now)).length
  const onboarding=!state.models.length?info(state.admin?'先在「模型定价」添加模型，再到「渠道配置」设置上游映射。启用后，用户就能在模型广场中找到它。':'本站暂无可用模型，请联系站点管理员。'):''
  const access=card(head('接入信息',link('tokens','管理令牌'))+`<div class="card-body d-flex flex-column justify-content-between">
    <div>${kv('可用模型',state.models.length+' 个')+kv('有效令牌',valid+' 个')+kv('每日预算',w.daily===null?'跟随余额':money(w.daily))+kv('站点版本',editions[state.profile]+' '+state.build)}</div>
    <div class="mt-3"><label class="form-label">OpenAI 兼容地址</label>${strip(end+'/v1')}</div></div>`)
  return title('用量概览','',link('models','模型广场','btn')+setupAction())+
    stack(onboarding+metrics(
      stat('wallet','可用模拟额度','原账户余额 '+money(w.balance),money(w.usable))+
      stat('trend','今日请求','共 '+num(w.tokenCount)+' Token · '+num(w.pieces)+' 张图',num(w.calls))+
      stat('price','今日模拟费用','处理中预留 '+money(w.held),money(w.today)))+
      `<div class="kc-overview">${chart()}${access}</div>`+
      card(head('最近调用',link('logs','查看全部'))+logRows(state.logs.items.slice(0,5))))
}
function listCard(label,columns,rows,emptyState,searchHint='',footer=''){
  if(!rows.length)return card(head(label)+emptyState)
  const filter=searchHint?`<div class="input-group input-group-merge kc-search">
    <div class="input-group-prepend input-group-text">${icon('search')}</div>
    <input class="form-control" type="search" maxlength="90" placeholder="${h(searchHint)}" aria-label="${h(searchHint)}" data-local-search></div>`:''
  const title=`<h4 class="card-header-title">${h(label)} ${searchHint?`<span class="badge bg-soft-secondary text-secondary rounded-pill ms-1" data-filter-count>${num(rows.length)}</span>`:''}</h4>`
  return card(`<div class="card-header">${between(title+filter)}</div>`+table(columns,rows)+
    `<div class="card-body text-center text-muted" data-no-results hidden>没有符合条件的记录</div>`+footer)
}
function tokens(){
  const list=state.tokens
  const controls=state.models.length?action('创建令牌','newToken'):link('models','查看模型广场','btn')
  const rows=list.map(k=>[
    `<strong class="kc-short" title="${h(k.label)}">${h(k.label)}</strong><small class="font-monospace">${h(k.hint)}</small>`,
    (k.expires&&k.expires<=state.now?badge('已过期','warning'):k.active?badge('使用中','good'):badge('已暂停'))+`<small title="${stamp(k.expires,true)}">${k.expires?stamp(k.expires,true).split(' ')[0]+' 到期':'长期有效'}</small>`,
    `<span class="kc-short" title="${h(k.models.join('、'))}">${k.models.length>1?k.models.length+' 个模型':h(k.models[0])}</span>`,
    money(k.spent)+' / '+(k.cap===null?'跟随预算':money(k.cap))+`<small>预留 ${money(k.held)}</small>`,num(k.rpm)+' 次',stamp(k.lastUsed),
    `<div class="btn-group">${button('编辑','editToken',k.id,'flat')+button(k.active?'暂停':'启用','toggleKey',k.id,'flat')+button('撤销','revoke',k.id,'flat danger')}</div>`
  ])
  return title('访问令牌','',controls)+stack(
    info('完整令牌仅在创建时显示一次，请妥善保存。可为每个令牌单独设置模型范围、累计上限、有效期和每分钟请求数。')+
    listCard('我的令牌',['名称 / 标识','状态','模型范围','模拟已用 / 上限','每分钟','最近调用','操作'],rows,
      empty('key','还没有访问令牌','为客户端创建令牌后，即可使用本站已启用的模型。',controls),'搜索令牌或模型'))
}
function budget(){
  const w=state.wallet
  return title('模拟额度','',button('按月对账','statement','','','detail')+button('调整每日预算','setBudget','','primary','wallet'))+
    stack(metrics(stat('wallet','可用模拟额度','原账户余额 '+money(w.balance),money(w.usable))+
      stat('price','累计模拟费用','待结算 '+money(w.held),money(w.spent))+
      stat('trend','今日预算','今日已用 '+money(w.today),w.daily===null?'跟随余额':money(w.daily)))+
    grid(card(head('账户明细',link('logs','查看调用记录'))+`<div class="card-body">${kv('本站账户余额',money(w.balance))+kv('累计模拟结算',money(w.spent))+kv('处理中预留',money(w.held))+kv('模拟剩余额度',money(w.available))+kv('每日预算上限',w.daily===null?'跟随余额':money(w.daily))+kv('今日已用及预留',money(w.today)+' + '+money(w.todayHeld))}</div>`)+
      card(head('额度说明')+`<div class="card-body">
      <h5>可用额度</h5><p>账户余额减去累计模拟费用和待结算预留，再与当天剩余预算取较小值。每个令牌另受各自累计上限约束。</p>
      <h5>每日预算</h5><p>每天北京时间零点重置。跨日任务归入提交日。设为 0 可暂停有费用的新调用，留空取消每日上限。</p>
      <h5>结算依据</h5><p class="mb-0">优先使用上游报告的用量。缺少用量时标注估算，超过预留时按预留封顶。</p></div>`))+
    info('模拟结算不会扣减本站账户余额或生成订单。连接真实上游后，供应商仍可能收取 API 费用。','warn'))
}
function logRows(rows) {
  if(!rows.length)return empty('log','还没有调用记录','使用令牌发起请求后，这里会显示结果和模拟费用。',link('guide','了解接入方式'))
  return table(['请求时间','模型','令牌','结果','输入 / 输出','耗时','模拟费用','操作'],rows.map(r=>[
    stamp(r.started,true),`<strong class="kc-short" title="${h(r.model)}">${h(r.model)}</strong>`,`<span class="kc-short" title="${h(r.label)}">${h(r.label)}</span>`,status(r.status),
    r.units?r.units+' 张':num(r.input)+' / '+num(r.output),r.finished!==null?num(r.finished-r.started)+' ms':'—',
    r.status==='held'?'预留 '+money(r.held):money(r.cost),button('详情','detail',r.id,'flat')
  ]))
}
const pager=page=>page.page>1||page.more?`<div class="card-footer">${between(`<span class="small text-muted">第 ${page.page} 页，每页最多 20 条</span>`+row((page.page>1?button('上一页','page',String(page.page-1),'small'):'')+(page.more?button('下一页','page',String(page.page+1),'small'):'')))}</div>`:''
function logs(){
  return title('调用记录','仅展示当前账号的请求，时间为北京时间。账单不保存提示词和回答。',link('usage','调用统计','btn')+button('按月对账','statement','','primary','detail'))+
    card(logRows(state.logs.items)+pager(state.logs))
}
function jobs(){
  const list=state.jobs
  const create=state.models.some(m=>m.type==='drawing')?button('发起绘图','startDrawing','','primary','plus'):link('models','查看模型广场','btn')
  return title('绘图任务','',create)+stack(
    info('离开页面后仍会同步进度。任务成功后按张模拟结算，未完成的任务最多预留一小时。结果链接保留七天，上游可能更早失效。')+
    card(!list.items.length?empty('task','还没有绘图任务','异步绘图会出现在这里。同步生成的图片直接返回给调用方。',link('guide','查看绘图接口')):
      table(['提交时间','任务 / 模型','类型','进度','费用或预留','操作'],list.items.map(t=>{
        const active=['SUBMITTED','IN_PROGRESS','NOT_START'].includes(t.status)
        return [stamp(t.submitTime,true),`<span class="font-monospace">${h(t.id)}</span><small>${h(t.model)}</small>`,
          ({IMAGINE:'生成',UPSCALE:'放大',VARIATION:'变体',REROLL:'重新生成'})[t.action]||h(t.action),
          status(t.status)+`<small>${h(t.progress)}</small>`,
          active?'预留 '+money(t.held):money(t.cost),
          active?row(button('刷新','poll',t.id,'flat')+button('停止跟踪','cancelTask',t.id,'flat danger')):
            t.imageUrl&&/^https:\/\//.test(t.imageUrl)?row((state.demo?button('查看样图','demoResult',t.action==='UPSCALE'?'P'+t.imageUrl.slice(-1):t.action,'small'):`<a href="${h(t.imageUrl)}" target="_blank" rel="noopener noreferrer" class="btn btn-sm btn-white">查看结果 ↗</a>`)+(state.models.some(m=>m.name===t.model)?button('继续创作','adjust',t.id,'small'):'')):
            h(t.status==='SUCCESS'?'链接未保留':'已释放预留')]
      }))+pager(list)))
}
function catalog(){
  const rows=state.catalog.map(m=>[
    `<strong class="kc-short" title="${h(m.name)}">${h(m.name)}</strong><small>${h(m.profile?.title||'待补充资料')}</small>`,types[m.type],['image','drawing'].includes(m.type)?'—':money(m.inputRate),
    ['chat','claude'].includes(m.type)?money(m.outputRate):'—',['image','drawing'].includes(m.type)?money(m.unitRate):'—',
    state.channels.filter(c=>c.active&&c.ready&&Object.hasOwn(c.mapping,m.name)).length,m.active?badge('已上架','good'):badge('已下架'),
    row(button('资料','profileEditor',m.name,'flat')+button('编辑','editModel',m.name,'flat'))
  ])
  return title('模型定价','',action('添加模型','newModel'))+
    stack(info('通过「资料」维护模型广场的介绍、版本、能力与场景推荐。调价或下架仅影响新请求，已提交的任务沿用原预留。')+
      listCard('模型列表',['模型名称','类型','输入 / 百万','输出 / 百万','每张','已启用渠道','状态','操作'],rows,
        empty('box','添加第一个模型','设置名称、接口类型和单价，再将模型映射到上游渠道。',action('添加模型','newModel')),'搜索模型或接口类型'))
}
function targetEditor(){
  const scopes=state.edition==='channel'?[['relay','已授权上级中转']]:[['direct','厂商直连'],['relay','已授权上级中转']]
  dialog('登记受信任上游',
    field('上游标识','id','','pattern="[a-zA-Z][a-zA-Z0-9_\\-]{0,39}" required maxlength="40" placeholder="例如 main"','以英文字母开头，可以使用数字、下划线和短横线。')+
    grid(`<label class="form-label mb-0">接口协议<select class="form-select mt-2" name="protocol">${selectOptions([['openai','OpenAI 兼容'],['anthropic','Anthropic'],['mj','Midjourney Proxy']],'openai')}</select></label>`+
      `<label class="form-label mb-0">接入方式<select class="form-select mt-2" name="scope">${selectOptions(scopes,scopes[0][0])}</select></label>`)+
    field('HTTPS 基础地址','base','','type="url" required maxlength="379" placeholder="https://api.example.com/v1"','按服务商要求保留 /v1 或 /mj 等路径前缀。末尾不加斜线，请勿附加密钥或查询参数。')+
    info('请确认这是你信任和获准接入的服务。登记不会发送请求，密钥在添加渠道时单独填写。'),
    '确认登记',v=>({action:'target.add',id:v.get('id').trim(),protocol:v.get('protocol'),scope:v.get('scope'),base:v.get('base').trim()}))
}
function targetTable(){
  if(!state.manageTargets||!state.targets.length)return ''
  const rows=state.targets.map(t=>{
    const used=state.channels.filter(c=>c.target===t.id).length
    return [`<strong>${h(t.id)}</strong>`,h(t.protocol)+' · '+(t.scope==='direct'?'厂商直连':'上级中转'),
      `<span class="text-break">${h(t.base)}</span>`,used?badge(used+' 个渠道使用中','good'):button('移除','removeTarget',t.id,'flat danger')]
  })
  return card(head('受信任上游')+table(['标识','接口 / 接入方式','基础地址','关联渠道'],rows))
}
function channels(){
  const rows=state.channels.map(c=>{
    const target=state.targets.find(t=>t.id===c.target)
    const names=Object.keys(c.mapping).join('、')
    return [`<strong class="kc-short" title="${h(c.label)}">${h(c.label)}</strong><small>${h(c.target)} · ${h(target?.protocol)}</small>`,
      !c.ready?badge('配置待核对','bad'):!c.active?badge('已停用'):c.cooldown>state.now?badge('冷却中','warning'):badge('已启用','good'),
      `<span class="kc-short" title="${h(names)}">${h(names)}</span>`,num(c.priority)+' / '+num(c.weight),String(c.concurrency),
      num(c.stats.calls)+' / '+num(c.stats.failed),
      `<div class="btn-group">${button('编辑','editChannel',c.id,'flat')}${target?.protocol!=='mj'&&c.ready&&c.active?button('检查','probe',c.id,'flat'):''}</div>`]
  })
  return title('渠道配置','',row((state.manageTargets?button('登记上游','newTarget','',state.targets.length?'':'primary','plus'):'')+(state.targets.length?action('添加渠道','newChannel'):'')))+
    stack(!state.targets.length?info(state.manageTargets?'先登记受信任的上游地址，添加本站模型后即可配置渠道。':'请联系站点运维人员登记受信任上游。','warn'):
      info('优先选择高优先级渠道，同级按权重分配。连通检查仅请求模型列表。接入真实上游后，供应商可能收费。'))+
    '<div class="mt-3">'+stack(listCard('渠道列表',['渠道 / 上游','状态','映射模型','优先级 / 权重','并发上限','今日请求 / 失败','操作'],rows,
        empty('channels','尚未配置转发渠道','先添加模型，再选择已登记的上游和对应模型。',!state.targets.length&&state.manageTargets?link('catalog','管理本站模型','btn'):state.catalog.length?action('添加渠道','newChannel'):link('catalog','添加模型','btn')),
        '搜索渠道、上游或模型')+
      targetTable()+card(head('最近配置变更')+(state.audit.length?table(['时间','管理员编号','操作','对象'],state.audit.slice(0,10).map(r=>[stamp(r.time,true),h(r.actor),
        ({'target.add':'登记上游','target.remove':'移除上游','channel.save':'保存渠道','channel.check':'检查渠道','model.save':'更新模型','model.profile':'编辑模型资料'})[r.event]||h(r.event),`<span class="font-monospace">${h(r.subject)}</span>`])):empty('log','暂无变更记录','添加或调整模型和渠道后，记录会显示在这里。'))))+'</div>'
}
// Preview-only artwork. The demonstration never opens an external image service.
function demoResult(action) {
  if(!state.demo)return
  const hues=[['#c0e4ff','#fff3d9','#7794c6','#386392','#224064'],['#ffe0c6','#fff5da','#c2755e','#934f50','#4d374e'],
    ['#def7e7','#fff5cc','#65bdaa','#337e76','#1e4854'],['#b8c7f6','#ffe7ea','#8c86ba','#595289','#322e51']]
  const landscape=(i)=>{
    const [sky,mist,far,near,earth]=hues[i%hues.length]
    return `<svg role="img" aria-label="本机测试山景 ${i+1}" viewBox="0 0 240 165"><defs><linearGradient id="sky${i}" x2="0%" y2="100%"><stop stop-color="${sky}"/><stop offset="1" stop-color="${mist}"/></linearGradient></defs>
      <rect width="240" height="165" fill="url(#sky${i})"/><circle cx="${160-20*i}" cy="${36+i*6}" r="17" fill="#fff8e4"/>
      <path fill="${far}" d="M0 82L54 45L94 82L133 64L156 76L201 45L240 67V136H0Z"/>
      <path fill="${mist}" d="M44 52L54 45L70 60L54 53L51 57Z M185 56L201 45L220 56L201 51L197 58L192 55Z"/>
      <path fill="${near}" d="M0 55Q40 103 110 108Q172 76 240 79V165H0Z"/>
      <path fill="${mist}" d="M110 108C22 133 214 112 74 165H143C203 119 72 133 110 108Z"/>
      <path fill="${earth}" d="M0 105Q25 105 102 165H0Z M240 90Q211 96 161 165H240Z"/></svg>`
  }
  const count=/^IMAGE:[1-8]$/.test(action)?Number(action.at(-1)):4
  const items=/^P[1-4]$/.test(action)?[Number(action.at(-1))-1]:Array.from({length:count},(_,i)=>i)
  dialog('本机绘图样例',info('测试数据使用内置山景示意图，不会根据文字生成真实图片。')+
    `<div class="kc-landscape${items.length===1?' single':''}">${items.map(landscape).join('')}</div>`)
}
function imageResults(output,rows,demo) {
  if(!Array.isArray(rows)||!rows.length||rows.length>8)throw Error('图片返回数量异常，请核对调用记录')
  const result=document.createElement('div')
  result.id='result-link'
  result.className='d-flex flex-column gap-2'
  output.textContent='已返回 '+rows.length+(demo?' 张本机绘图样例，未连接外网。':' 张图片。')
  if(demo){
    const b=document.createElement('button')
    b.className='btn btn-white';b.type='button';b.dataset.do='demoResult';b.dataset.id='IMAGE:'+rows.length
    b.textContent='查看样图（'+rows.length+' 张）';result.append(b)
  }else rows.forEach((row,i)=>{
    const label='图片 '+(i+1),data=row?.b64_json
    // Never prefetch external results. Render links without a referrer and
    // accept only known raster types for data URLs.
    if(typeof row?.url==='string'&&row.url.startsWith('https://')){
      try{
        const uri=new URL(row.url)
        if(uri.protocol==='https:'&&uri.hostname&&!uri.username&&!uri.password){
          const a=document.createElement('a')
          a.href=uri.href;a.rel='noopener noreferrer';a.target='_blank';a.textContent='打开'+label+' ↗'
          result.append(a);return
        }
      }catch{}
    }
    if(typeof data==='string'&&/^[A-Za-z0-9+/]+={0,2}$/.test(data)){
      const format=data.startsWith('iVBORw0KGgo')?'png':data.startsWith('/9j/')?'jpeg':data.startsWith('UklGR')?'webp':null
      if(format){
        const img=document.createElement('img')
        img.alt=label;img.loading='lazy';img.src='data:image/'+format+';base64,'+data
        result.append(img);return
      }
    }
    const note=document.createElement('span')
    note.textContent=label+' 的格式暂不支持预览，可通过 API 取得原始数据。'
    result.append(note)
  })
  output.after(result)
}
async function showReceipt(node,id,model){
  if(!node||!/^r_[A-Za-z0-9_-]{20}$/.test(id||''))return
  // Each submission gets its own node. A late response from an earlier call
  // cannot replace a newer receipt or change the model currently displayed.
  const block=document.createElement('div')
  node.replaceChildren(block)
  block.textContent='正在核对本次用量…'
  try{
    const r=await request({action:'usage.receipt',id})
    if(!block.isConnected)return
    if(r.id!==id||r.model!==model.name)throw Error()
    const pending=r.status==='held',byImage=['drawing','image'].includes(model.type)
    const usage=pending?'等待完成':byImage?num(r.units)+' 张':model.type==='vector'?
      '输入 '+num(r.input)+' Token':'输入 '+num(r.input)+' · 输出 '+num(r.output)+' Token'
    block.innerHTML=between('<h5 class="mb-0">本次用量</h5>'+status(r.status))+
      kv('模型',r.model)+kv(byImage?'返回结果':'用量',usage)+
      (r.firstMs==null?'':kv('首个事件',num(r.firstMs)+' ms'))+
      kv(pending?'提交时预留':'模拟费用',money(pending?r.held:r.cost))+
      (pending?'<small>任务结束后结算，最新状态见绘图任务。</small>':r.mode?kv('用量依据',modes[r.mode]||'—'):'')
  }catch{block.textContent='本次用量暂时无法读取，请在调用记录中核对。'}
}
let testAbort
async function runTest(form) {
  if(testAbort)return
  const {v:values,m,route,body}=playground.requestData(form)
  if(!values.get('prompt').trim())return toast('请先填写输入内容')
  const output=$('#play-output'),start=performance.now()
  const receipt=$('#play-receipt')
  receipt?.replaceChildren()
  const abort=new AbortController()
  testAbort=abort
  const stop=$('#stop-test')
  const lock=Array.from(form.querySelectorAll('input,textarea,select,button:not(#stop-test)'))
  lock.forEach(x=>x.disabled=true);stop.disabled=false
  stop.onclick=()=>abort.abort()
  output.textContent='请求中…'
  try{
    $('#result-link')?.remove()
    const r=await fetch(end+route,{method:'POST',credentials:'omit',redirect:'error',cache:'no-store',
      headers:{'Content-Type':'application/json','Authorization':'Bearer '+values.get('key').trim(),'Idempotency-Key':crypto.randomUUID()},
      body:JSON.stringify(body),signal:AbortSignal.any([abort.signal,AbortSignal.timeout(120000)])})
    if(!form.isConnected)return
    const time=$('#elapsed')
    if(time)time.textContent=r.status+' · '+Math.round(performance.now()-start)+' ms'
    if(!r.ok||!body.stream){
      const answer=await r.json()
      if(!r.ok)throw Error(answer.error?.message||'请求未完成')
      if(m.type==='drawing'){
        output.textContent='绘图已提交。请在「绘图任务」查看进度。\n'+answer.result
        const a=document.createElement('a');a.id='result-link';a.href='#jobs';a.textContent='查看绘图任务';output.after(a)
      }else if(m.type==='image'){
        imageResults(output,answer.data,state?.demo)
      }else{
        const responseText=Array.isArray(answer.output)?answer.output.flatMap(item=>item?.content||[]).map(c=>c?.text||'').join('\n'):null
        const s=answer.choices?.[0]?.message?.content??answer.content?.[0]?.text??(responseText||JSON.stringify(answer,null,2))
        output.textContent=String(s).slice(0,24000)
      }
    }else{
      const reader=r.body.pipeThrough(new TextDecoderStream()).getReader()
      let leftover='',answer='',doneEvent=false
      for(;;){
        const part=await reader.read()
        if(part.done)break
        const lines=(leftover+part.value).split('\n')
        leftover=lines.pop()
        for(const line of lines) {
          if(!line.startsWith('data: '))continue
          if(line==='data: [DONE]'){doneEvent=true;continue}
          const item=JSON.parse(line.slice(6))
          if(item.error)throw Error(item.error.message)
          if(['message_stop','response.completed','response.incomplete'].includes(item.type))doneEvent=true
          const piece=item.type==='response.output_text.delta'?item.delta:item.choices?.[0]?.delta?.content??item.delta?.text
          if(typeof piece==='string'&&answer.length<24000)answer+=piece
          if(answer)output.textContent=answer.slice(0,24000)
        }
      }
      if(!doneEvent)throw Error('流式回答中断')
      output.textContent=answer.slice(0,24000)||'已完成，没有返回文本。'
    }
    if(form.isConnected&&!abort.signal.aborted)void showReceipt(receipt,r.headers.get('X-Request-Id'),m)
  }catch(e){output.textContent=abort.signal.aborted?'已停止接收。请在调用记录核对状态。':e.message||'请求失败'}
  finally{if(testAbort===abort)testAbort=null;lock.forEach(x=>x.disabled=false);stop.disabled=true}
}
const field=(label,field,value='',attrs='',help='')=>`<label class="form-label mb-0">${h(label)}<input class="form-control mt-2" name="${field}" value="${h(value)}" ${attrs}>${help?`<small>${h(help)}</small>`:''}</label>`
const amountField=(label,key,value='',help='',optional=false)=>field(label,key,value,'type="number" step="0.000001" min="0" '+(optional?'':'required'),help)
const check=(label,key,value=true)=>`<label class="form-check mb-0"><input class="form-check-input" type="checkbox" name="${key}" ${value?'checked':''}>${h(label)}</label>`
let confirming=false
function closeDialog(){
  confirming=true
  try{modal.hide()}finally{confirming=false}
}
dialogs.addEventListener('hide.bs.modal',e=>{if(running&&!confirming)e.preventDefault()})
dialogs.addEventListener('hidden.bs.modal',()=>{dialogBox.replaceChildren()})
function dialog(label,body,confirm='',submit=null,danger=false,sendOperation=request){
  notice.hidden=true
  clearTimeout(toaster)
  const prior=document.activeElement
  const visible=dialogOpen()
  dialogBox.classList.toggle('modal-lg',label==='按月对账'||label.includes('上游渠道')||label.startsWith('模型资料 ·')||label.startsWith('API 调用 ·'))
  dialogBox.classList.toggle('modal-xl',label==='模型对比')
  dialogBox.innerHTML=`
    <form class="modal-content" autocomplete="off">
      <div class="modal-header"><h4 class="modal-title" id="kc-relay-title">${h(label)}</h4>
        <button class="btn-close" type="button" data-do="close" aria-label="关闭"></button></div>
      <div class="modal-body d-flex flex-column gap-3">${body}</div>
      <div class="modal-footer"><div role="status" id="modal-msg" class="me-auto small text-break" hidden></div>
        ${button(confirm?'取消':'完成','close')}${confirm?`<button type="submit" class="btn ${danger?'btn-danger':'btn-primary'}">${h(confirm)}</button>`:''}</div>
    </form>`
  if(!visible){
    dialogs.addEventListener('hidden.bs.modal',()=>{if(prior?.isConnected)prior.focus({preventScroll:true})},{once:true})
    modal.show()
  }else modal.handleUpdate()
  const form=dialogs.querySelector('form')
  const first=form.querySelector('input:not([disabled]):not([readonly]):not([type=checkbox]),select:not([disabled]),textarea')
  if(first&&innerWidth>=768)first.focus({preventScroll:true})
  else dialogs.focus({preventScroll:true})
  form.onsubmit=async event=>{
    event.preventDefault()
    if(!submit||running)return
    const buttons=[...dialogs.querySelectorAll('button')]
    buttons.forEach(b=>b.disabled=true)
    running=true
    try{
      const values=new FormData(form)
      if(form.querySelector('input[name=models]')&&!values.has('models')){
        form.querySelector('input[name=models]').focus()
        throw Error('请至少选择一个允许使用的模型')
      }
      const result=await sendOperation(submit(values))
      if(result.token){
        dialog('保存新令牌',info('只显示这一次。请立即复制并妥善保存，关闭后无法再查看完整令牌。','warn')+strip(result.token))
      }else {closeDialog();toast('操作已完成')}
      await refresh()
    }catch(e){toast(e.message)}
    finally{running=false;buttons.forEach(b=>b.disabled=false)}
  }
}
function tokenEditor(k=null,sel=''){
  if(!state.models.length)return toast('暂无可用模型，请先配置渠道')
  const scopes=state.models.map(m=>`<label class="form-check mb-0"><input class="form-check-input" type="checkbox" name="models" value="${h(m.name)}" ${(k?k.models.includes(m.name):m.name===sel)?'checked':''}>${h(m.name)}</label>`).join('')
  const expiry=k?[['keep',k.expires?'保留至 '+stamp(k.expires):'保留长期有效']]:[]
  expiry.push(['7','7 天'],['30','30 天'],['90','90 天'],['365','365 天'],['','长期有效'])
  dialog(k?'编辑访问令牌':'创建访问令牌',field('令牌名称','label',k?.label||'','maxlength="40" required placeholder="例如 我的开发环境"')+
    `<fieldset><legend class="form-label">允许模型，至少选择一项</legend><div class="kc-checks">${scopes}</div></fieldset>`+
    grid(amountField('累计上限（元）','cap',k?.cap??'','留空跟随账户预算',true)+field('每分钟请求数','rpm',k?.rpm||30,'type="number" required min="1" max="120"'))+
    `<label class="form-label mb-0">有效期<select class="form-select mt-2" name="expiry">${selectOptions(expiry,k?'keep':'30')}</select></label>`+
    (k?check('启用该令牌','active',k.active):''),k?'保存修改':'创建令牌',v=>({
      action:'token.save',id:k?.id,label:v.get('label'),models:v.getAll('models'),cap:v.get('cap')||null,rpm:Number(v.get('rpm')),
      expires:v.get('expiry')==='keep'?k.expires:v.get('expiry')?Date.now()+Number(v.get('expiry'))*86400000:null,active:!!v.get('active')
    }))
}
function modelEditor(m){
  const kind=m?.type||'chat'
  dialog(m?'编辑模型':'添加模型',field('对外模型名','name',m?.name||'','required maxlength="120" placeholder="例如 kc-chat" '+(m?'readonly':''))+
    `<label class="form-label mb-0">接口类型<select class="form-select mt-2" name="type" id="kind" ${m?'disabled':''}>${selectOptions(Object.entries(types),kind)}</select></label>`+
    `<div id="prices"></div>`+check('在本站上架','active',m?.active??true)+'<small>所有金额均为模拟人民币单价。修改不会影响已受理的请求。</small>',
    '保存模型',v=>({action:'model.save',name:v.get('name'),type:m?.type||v.get('type'),inputRate:v.get('input')||'0',outputRate:v.get('output')||'0',unitRate:v.get('unit')||'0',maxOutput:Number(v.get('max')),active:!!v.get('active'),updated:m?.updated}))
  const update=()=>{
    const val=$('#kind').value,per=['image','drawing'].includes(val)
    $('#prices').innerHTML=per?amountField('每张单价（元）','unit',m?.unitRate??''):
      val==='vector'?amountField('输入单价（元 / 百万 Token）','input',m?.inputRate??''):
      stack(grid(amountField('输入单价（元 / 百万 Token）','input',m?.inputRate??'')+amountField('输出单价（元 / 百万 Token）','output',m?.outputRate??''))+
      field('最大输出 Token','max',m?.maxOutput||4096,'required min="1" max="131072" type="number"'))
  }
  $('#kind').onchange=update;update()
}
function channelEditor(c){
  if(!state.targets.length)return toast('请先登记受信任的上游地址')
  if(!state.catalog.length){location.hash='catalog';toast('请先登记本站模型');return}
  if(c&&!c.ready)return toast('渠道与上游地址已经不匹配，请核对本站配置')
  const init=c?Object.entries(c.mapping).map(([key,v])=>key+'='+v).join('\n'):''
  dialog(c?'编辑上游渠道':'添加上游渠道',
    field('渠道名称','label',c?.label||'','maxlength="56" required placeholder="例如 主线路"')+
    `<label class="form-label mb-0">受信任上游<select class="form-select mt-2" name="target" id="dest" ${c?'disabled':''}>${selectOptions(state.targets.map(t=>[t.id,t.id+' · '+t.protocol+' · '+t.base]),c?.target)}</select></label>`+
    field('上游 API 密钥','secret','','type="password" maxlength="2048" autocomplete="new-password" '+(c?'':'required'),c?'留空保留原有凭据。':'仅使用你有权调用的上游 API 凭据。')+
    `<label class="form-label mb-0">模型映射<textarea class="form-control mt-2" name="mapping" rows="3" spellcheck="false" required placeholder="kc-chat=上游模型名">${h(init)}</textarea>
    <small>每行一条，对外模型名=上游模型名。异步绘图的上游名称只用于标记。</small></label><div id="supported" class="d-flex align-items-center gap-2 flex-wrap"></div>`+
    grid(field('优先级','priority',c?.priority??10,'type="number" min="0" max="100" required','0 至 100，数值大优先')+
    field('权重','weight',c?.weight??10,'type="number" min="1" max="100" required','同级渠道按权重分配'))+
    grid(field('并发上限','concurrency',c?.concurrency??4,'type="number" min="1" max="32" required')+check('启用渠道','active',c?.active??true)),
    '保存渠道',v=>{
      const mapping=Object.create(null)
      for(const line of v.get('mapping').split(/\r?\n/).filter(x=>x.trim())){
        const pair=line.split('=').map(t=>t.trim())
        if(pair.length!==2||!pair[0]||!pair[1]||Object.hasOwn(mapping,pair[0]))throw Error('请填写不重复的“对外模型名=上游模型名”')
        mapping[pair[0]]=pair[1]
      }
      return {action:'channel.save',id:c?.id,updated:c?.updated,label:v.get('label'),target:c?.target||v.get('target'),secret:v.get('secret'),mapping,
        priority:Number(v.get('priority')),weight:Number(v.get('weight')),concurrency:Number(v.get('concurrency')),active:!!v.get('active')}
    })
  const mappingHint=()=>{
    const dest=state.targets.find(t=>t.id===$('#dest').value)
    const possible=state.catalog.filter(x=>({openai:['chat','image','vector'],mj:['drawing'],anthropic:['claude']}[dest?.protocol]||[]).includes(x.type))
    $('#supported').innerHTML=possible.length?'<small>点击填入</small>'+possible.map(x=>button(x.name,'mapping',x.name,'small')).join(''):'<span class="text-muted">暂无兼容模型，请先登记相应类型。</span>'
  }
  $('#dest').onchange=mappingHint;mappingHint()
}
function continueDrawing(id) {
  const job=state.jobs.items.find(t=>t.id===id)
  const model=state.models.find(m=>m.name===job?.model)
  if(!job||!model)return toast('该绘图模型当前不可用')
  const idem=crypto.randomUUID()
  dialog('继续创作',info('使用原任务的模型和渠道，新任务按当前单价 '+money(model.unitRate)+' 模拟结算。上游仍可能收费。','warn')+
    kv('原任务',job.id)+
    '<label class="form-label mb-0">操作<select class="form-select mt-2" name="action" id="change-action"><option value="UPSCALE">放大选中图片</option><option value="VARIATION">生成变体</option><option value="REROLL">重新生成</option></select></label>'+
    '<label class="form-label mb-0" id="change-position">原图位置<select class="form-select mt-2" name="position"><option value="1">1 · 左上</option><option value="2">2 · 右上</option><option value="3">3 · 左下</option><option value="4">4 · 右下</option></select></label>'+
    field('原任务使用的访问令牌','key','','type="password" placeholder="sk-kc-…" required autocomplete="off"')+
    check('确认向原上游提交新绘图任务','confirm',false),'提交新任务',v=>{
      if(!v.get('confirm'))throw Error('请先确认本次提交')
      return v
    },false,async v=>{
      const body={taskId:id,action:v.get('action')}
      if(body.action!=='REROLL')body.index=Number(v.get('position'))
      const res=await fetch(end+'/mj/submit/change',{method:'POST',credentials:'omit',redirect:'error',
       headers:{'Content-Type':'application/json','Authorization':'Bearer '+v.get('key').trim(),'Idempotency-Key':idem},
       body:JSON.stringify(body),signal:AbortSignal.timeout(115000)})
      const result=await res.json()
      if(!res.ok||result.code!==1)throw Error(result.error?.message||'任务未受理，请检查上游状态')
      currentPage=1
      return result
    })
  $('#change-action').onchange=e=>{$('#change-position').hidden=e.target.value==='REROLL'}
}
async function showStatement(month=null) {
  const owner=state.actor,turn=generation
  const report=await request({action:'statement.list',month})
  if(!state||owner!==state.actor||generation!==turn||(month!==null&&!dialogOpen()))return
  const totals=report.total
  const summary=kv('请求数',num(totals.calls))+
    kv('已完成 / 待结算 / 未成功',[totals.completed,totals.pending,totals.calls-totals.completed-totals.pending].map(num).join(' / '))+
    kv('输入 / 输出 Token',num(totals.input)+' / '+num(totals.output))+
    kv('图片',num(totals.units)+' 张')+kv('模拟费用 / 预留',money(totals.spent)+' / '+money(totals.held))
  const rows=report.items.map(r=>[`<strong class="kc-short" title="${h(r.model)}">${h(r.model)}</strong>`,num(r.calls),money(r.spent),money(r.held)])
  dialog('按月对账',info('按北京时间的提交月份汇总当前账户。模拟账仅供核对用量，不产生真实扣款。')+
    `<div class="d-flex flex-wrap align-items-end justify-content-between gap-2"><label class="form-label mb-0">月份<input class="form-control mt-2" type="month" name="month" required pattern="[0-9]{4}-[0-9]{2}" value="${h(report.month)}"></label>
    <div class="d-flex flex-wrap align-items-center gap-2"><button type="button" class="btn btn-primary" id="month-search">查询</button>${rows.length?'<button type="button" class="btn btn-white" id="export-usage">导出 CSV</button>':''}</div></div>`+
    '<div>'+summary+'</div>'+(rows.length?table(['模型','请求','模拟费用','预留'],rows):info('这个月没有调用记录。')))
  const input=dialogs.querySelector('[name=month]')
  $('#month-search').onclick=async event=>{
    if(!input.reportValidity())return
    const button=event.currentTarget
    button.disabled=true
    try{await showStatement(input.value)}catch(e){toast(e.message)}finally{button.disabled=false}
  }
  if(!rows.length)return
  const exportButton=$('#export-usage')
  input.oninput=()=>{exportButton.disabled=input.value!==report.month}
  exportButton.onclick=()=>{
    const items=[['提交月份','模型','请求','已完成','待结算','未成功','输入 Token','输出 Token','张数','模拟费用（元）','预留（元）']]
    for(const r of [...report.items,{...totals,model:'合计'}])items.push([report.month,r.model,r.calls,r.completed,r.pending,r.calls-r.completed-r.pending,r.input,r.output,r.units,r.spent,r.held])
    const quote=v=>'"'+String(v).replace(/"/g,'""')+'"'
    const data=items.map(r=>r.map(quote).join(',')).join('\r\n')+'\r\n'
    const url=URL.createObjectURL(new Blob(['\ufeff',data],{type:'text/csv;charset=utf-8'}))
    const a=document.createElement('a')
    a.href=url;a.download='kuocai-simulation-'+report.month+'.csv'
    dialogs.querySelector('form').append(a);a.click();a.remove()
    setTimeout(()=>URL.revokeObjectURL(url),6000)
  }
}
function showDetail(id) {
  const r=state.logs.items.find(t=>t.id===id)
  dialog('请求详情',strip(r.id)+'<div>'+kv('模型',r.model)+kv('请求路径',r.route)+kv('访问令牌',r.label)+kv('状态',states[r.status]?.[0])+
   kv('开始时间',stamp(r.started,true))+kv('渠道尝试',String(r.attempts))+kv('首个事件',r.firstMs==null?'—':r.firstMs+' ms')+
   (r.units?kv('返回图片',num(r.units)+' 张'):kv('输入 / 输出',r.input+' / '+r.output))+kv('模拟费用',money(r.cost))+kv('预留中',money(r.held))+kv('用量依据',modes[r.mode]||'—')+
   (r.code?kv('状态码',r.code):'')+'</div>')
}
const common={root,dialogs,getState:()=>state,h,num,money,button,badge,icon,types,info,title,head,empty,row,between,link,
  card,pad,stack,grid,kv,field,check,selectOptions,strip,dialog,toast,end,closeDialog}
const market=createMarket(common)
const playground=createPlay(common,market)
const usageStats=createUsage({...common,selectedId,targetHash,table,logRows,pager,metrics,stat,reloadFirst:()=>{currentPage=1;refresh()}})
function draw(){
  menu()
  graph?.destroy()
  graph=null
  root.innerHTML=({overview,tokens,budget,jobs,logs,usage:usageStats.render,models:market.models,
    guide:market.guide,play:playground.render,channels,catalog})[view]()
  plot()
  if(view==='models')market.updateQuote()
  if(view==='play')playground.bind(runTest)
  schedule()
}
root.addEventListener('input',event=>{
  const input=event.target.closest('[data-local-search]')
  if(!input)return
  const value=input.value.trim().toLowerCase()
  const card=input.closest('.card')
  let hits=0
  card.querySelectorAll('tbody tr').forEach(tr=>{
    const match=Array.from(tr.cells).slice(0,-1).some(cell=>(cell.textContent+' '+(cell.querySelector('[title]')?.title||'')).toLowerCase().includes(value))
    tr.hidden=!match
    if(match)hits++
  })
  card.querySelector('[data-filter-count]').textContent=num(hits)
  card.querySelector('[data-no-results]').hidden=hits!==0
})
function schedule(){
  clearTimeout(loopTimer)
  if(view!=='jobs'||!state)return
  const pending=state.jobs.items.filter(x=>['IN_PROGRESS','SUBMITTED','NOT_START'].includes(x.status))
  if(!pending.length)return
  loopTimer=setTimeout(async()=>{
    if(document.hidden||running||dialogOpen()){schedule();return}
    const gen=generation
    for(const job of pending.slice(0,6)){
      if(view!=='jobs'||gen!==generation)return
      try{await request({action:'job.refresh',id:job.id})}catch{}
    }
    if(view==='jobs' && gen===generation)await refresh()
  },6000)
}
function chooseView() {
  const k=location.hash.slice(1).split('?')[0]
  return Object.hasOwn(pages,k)&&(!['channels','catalog'].includes(k)||state?.admin)?k:'overview'
}
async function refresh(){
  let rendering=false
  const turn=++generation
  const reload=root.querySelector('[data-do=retry]')
  if(reload)reload.disabled=true
  root.setAttribute('aria-busy','true')
  try{
    const next=await request()
    if(turn!==generation)return
    if(!identityOk(next)){
      closeDialog()
      location.reload()
      return
    }
    state=next
    view=chooseView()
    if(view==='usage'){
      const range=await request(usageStats.payload(next.now,currentPage))
      if(turn!==generation)return
      next.logs=range
    }
    if((view==='jobs'||view==='logs')&&currentPage>1){
      const page=await request({action:view+'.list',page:currentPage})
      if(turn!==generation)return
      next[view]=page
    }
    rendering=true
    draw()
  }catch(e){
    if(turn!==generation)return
    clearTimeout(loopTimer)
    graph?.destroy()
    graph=null
    state=null
    csrf=''
    if(!dialogs.querySelector('.kc-copy'))closeDialog()
    if(rendering)console.error('中转页面渲染失败',view,e.name)
    root.innerHTML=card(empty('info',rendering?'页面显示异常':'暂时无法读取中转数据',
      rendering?'请重新加载。如仍无法显示，请联系管理员核对中转组件和静态资源版本。':(e instanceof TypeError?'请检查网络或重新登录本站。':e.message),
      button('重新加载','retry','','primary','reload')))
  }finally{
    if(turn===generation){
      root.removeAttribute('aria-busy')
      if(reload)reload.disabled=false
    }
  }
}
window.addEventListener('hashchange',()=>{
  notice.hidden=true
  testAbort?.abort()
  if(!running)closeDialog()
  currentPage=1
  window.scrollTo(0,0)
  refresh()
})
window.addEventListener('pagehide',()=>{
  testAbort?.abort()
  closeDialog()
  clearTimeout(loopTimer)
  generation++
  const el=$('#playground input[type=password]')
  if(el)el.value=''
})
window.addEventListener('pageshow',e=>{if(e.persisted)refresh()})
const repaint=()=>{
  if(!state||view!=='overview'||!$('#kc-usage-chart'))return
  graph?.destroy()
  graph=null
  plot()
}
window.addEventListener('load',()=>{if(state){menu();repaint()}},{once:true})
window.addEventListener('on-hs-appearance-change',()=>{if(state){menu();repaint()}})
new MutationObserver(repaint).observe(document.documentElement,{attributes:true,attributeFilter:['data-kuocai-plugin-theme']})
root.addEventListener('click',dispatch)
dialogs.addEventListener('click',dispatch)
async function dispatch(ev){
  const target=ev.target.closest('[data-do]')
  if(!target||target.disabled)return
  const a=target.dataset.do,k=target.dataset.id
  if (a==='close'){closeDialog();return}
  if (a==='retry'){testAbort?.abort();return refresh()}
  if(!state)return
  try{
    if(market.handle(a,k,target)||playground.handle(a,k)||usageStats.handle(a,k))return
    if(a==='copy'||a==='copySample'||a==='copyName') {
      const value=a==='copySample'?target.closest('[data-sample]').querySelector('pre'):target.parentElement.querySelector('code')
      try{await navigator.clipboard.writeText(value.textContent);toast('已复制')}
      catch{const range=document.createRange();range.selectNodeContents(value);getSelection().removeAllRanges();getSelection().addRange(range);toast('已选中，请使用系统复制快捷键')}
    }
    if(a==='mapping'){
      const area=dialogs.querySelector('[name=mapping]')
      const rows=area.value.split('\n').filter(line=>line.trim())
      if(!rows.some(s=>s.split('=')[0].trim()===k))area.value=rows.concat(k+'='+k).join('\n')
    }
    if(a==='metric'){metric=k;draw();root.querySelector('[data-do=metric][aria-pressed=true]')?.focus({preventScroll:true})}
    if(a==='page'){currentPage=Number(k);await refresh()}
    if(a==='statement'){target.disabled=true;await showStatement()}
    if(a==='detail')showDetail(k)
    if(a==='newToken')tokenEditor()
    if(a==='tokenFor')tokenEditor(null,k)
    if(a==='editToken')tokenEditor(state.tokens.find(t=>t.id===k))
    if(a==='toggleKey'){
      const t=state.tokens.find(t=>t.id===k)
      target.disabled=true
      await request({action:'token.toggle',id:k,active:!t.active});await refresh();toast(t.active?'已暂停令牌':'已启用令牌')
    }
    if(a==='revoke'){
      const t=state.tokens.find(t=>t.id===k)
      dialog('撤销令牌',info('撤销「'+t.label+'」后该令牌将永久失效。已有用量记录和绘图任务仍可在本站查看。','warn'),'确认撤销',()=>({action:'token.revoke',id:k}),true)
    }
    if(a==='setBudget')dialog('调整每日预算',amountField('每天最多模拟使用（元）','daily',state.wallet.daily??'','留空即跟随原余额，0 表示不接受新费用。',true)+
      info('只限制本账号后续请求，不增加余额，不修改订单。'),'保存预算',v=>({action:'budget.set',daily:v.get('daily')||null}))
    if(a==='newModel'||a==='editModel')modelEditor(state.catalog.find(t=>t.name===k))
    if(a==='newTarget'&&state.manageTargets)targetEditor()
    if(a==='removeTarget'&&state.manageTargets){
      const t=state.targets.find(t=>t.id===k)
      if(t)dialog('移除上游',info('移除「'+t.id+'」后，新渠道将无法再选择这个地址。已关联的上游无法移除。','warn'),'确认移除',()=>({action:'target.remove',id:t.id,protocol:t.protocol,base:t.base}),true)
    }
    if(a==='newChannel'||a==='editChannel')channelEditor(state.channels.find(t=>t.id===k))
    if(a==='probe') {
      target.disabled=true
      const answer=await request({action:'channel.check',id:k})
      await refresh()
      toast('模型列表响应 '+answer.elapsed+' ms，匹配 '+answer.available.length+' / '+answer.total+' 个映射')
    }
    if(a==='poll'){target.disabled=true;await request({action:'job.refresh',id:k});await refresh()}
    if(a==='demoResult')demoResult(k)
    if(a==='startDrawing')location.hash=targetHash('play',state.models.find(m=>m.type==='drawing')?.name)
    if(a==='adjust')continueDrawing(k)
    if(a==='cancelTask')dialog('停止跟踪任务',info('仅在本站释放模拟预留并停止跟踪。该操作不会取消上游已接受的任务，也无法撤销上游可能产生的费用。','warn'),'确认停止',()=>({action:'job.cancel',id:k}),true)
  }catch(e){toast(e.message)}finally{target.disabled=false}
}
refresh()
})()
