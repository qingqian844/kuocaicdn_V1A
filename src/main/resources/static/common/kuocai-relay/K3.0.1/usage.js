import {validModelName} from './model-spec.js'
// Calendar filters are resolved against the server timestamp in Beijing time.
const day=ms=>new Date(ms+8*3600000).toISOString().slice(0,10)
const windows=[['1','今天'],['yesterday','昨天'],['3','近 3 天'],['7','近 7 天'],['14','近 14 天'],['custom','自定义']]
export function dates(now,preset,custom){
  if(preset==='custom')return {start:custom.start,end:custom.end}
  const end=now-(preset==='yesterday'?86400000:0)
  const n=preset==='yesterday'?1:Number(preset)
  return {start:day(end-(n-1)*86400000),end:day(end)}
}
export function createUsage(ui){
  const {root,title,link,getState,selectedId,targetHash,button,between,num,card,head,selectOptions,metrics,stat,money,
    row,stack,logRows,pager,h,table,pad,empty,toast,reloadFirst}=ui
  let preset='7',custom=null
  const payload=(ts,page)=>{
    const selected=selectedId()
    return {action:'usage.range',page,model:validModelName(selected)?selected:'',...dates(ts,preset,custom)}
  }
  const render=()=>{
    const state=getState(),page=state.logs,total=page.total,model=page.model
    const choices=[...new Set([...page.models.map(m=>m.model),...state.models.map(m=>m.name),...(model?[model]:[])])].sort()
    const filter=`<div class="nav nav-segment nav-pills" role="group" aria-label="统计日期">${windows.map(([k,label])=>`<button class="nav-link${preset===k?' active':''}" type="button" aria-pressed="${preset===k}" data-do="statRange" data-id="${k}">${label}</button>`).join('')}</div>`
    const pick=`<select id="usage-model" aria-label="筛选模型" class="form-select form-select-sm">${
      selectOptions([['','全部模型'],...choices.map(n=>[n,n])],page.model)}</select>`
    const dateInput=(id,label,value)=>`<label class="form-label mb-0">${label}<input type="date" class="form-control form-control-sm mt-1" name="${id}" required value="${value}" max="${day(state.now)}"></label>`
    const customDates=preset==='custom'?`<form id="usage-form" class="d-flex flex-wrap gap-2 align-items-end">${dateInput('start','开始日期',page.start)+dateInput('end','结束日期',page.end)}<button type="submit" class="btn btn-primary btn-sm">查询</button></form>`:''
    const rows=page.models.filter(m=>!model||model===m.model)
    const reports=rows.length?table(['模型','调用','完成 / 处理中','输入 / 输出','张数','模拟费用','操作'],rows.map(r=>[
      `<strong title="${h(r.model)}" class="kc-short">${h(r.model)}</strong>`,num(r.calls),num(r.completed)+' / '+num(r.pending),
      num(r.input)+' / '+num(r.output),num(r.units),money(r.spent),
      button(model?'全部模型':'筛选','statModel',model?'':r.model,'flat')])):empty('trend','所选范围暂无调用','请更换日期或模型，或先使用在线体验。',link('play','在线体验','btn'))
    return title('调用统计','',link('logs','全部记录','btn')+button('按月对账','statement','','primary','detail'))+
      stack(pad(stack(between(filter+pick)+customDates+
        `<small>${h(page.start)} 至 ${h(page.end)} · 按北京时间提交日期统计当前账号，单次最多 31 天</small>`))+
        metrics(stat('trend','调用次数','完成 '+num(total.completed)+' · 处理中 '+num(total.pending),num(total.calls))+
          stat('box','Token 用量','输入 '+num(total.input)+' · 输出 '+num(total.output),num(total.input+total.output))+
          stat('wallet','模拟费用','处理中预留 '+money(total.held),money(total.spent)))+
        card(head('按模型统计')+reports)+(rows.length?card(head('调用明细')+logRows(page.items)+pager(page)):''))
  }
  const handle=(a,id)=>{
    if(a==='statRange'){
      if(id==='custom'&&!custom)custom=dates(getState().now,'7')
      preset=id
    }else if(a==='statModel')history.replaceState(null,'',targetHash('usage',id))
    else return false
    reloadFirst()
    return true
  }
  root.addEventListener('change',e=>{if(e.target.id==='usage-model')handle('statModel',e.target.value)})
  root.addEventListener('submit',e=>{
    if(e.target.id!=='usage-form')return
    e.preventDefault()
    const {start,end}=Object.fromEntries(new FormData(e.target))
    const span=Date.parse(end)-Date.parse(start)
    if(!Number.isFinite(span)||span<0||span>30*86400000||end>day(getState().now))return toast('请选择不超过 31 天的历史日期范围')
    custom={start,end}
    reloadFirst()
  })
  return {render,handle,payload}
}

