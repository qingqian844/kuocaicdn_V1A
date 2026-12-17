import {valid,requireOk,object,text,int,flag,name,amount,yuan,id,randomKey,sign,protect,
  allowedKinds,kinds,dayKey,maxMicro} from './core.mjs'

import {checkConfig} from './settings.mjs'
import {writeProfile,editProfile,profileRows} from './profiles.mjs'

export const adminOnly = ctx => requireOk(ctx.admin===true,403,'admin_required','仅站点管理员可管理模型和渠道')
export function binding(endpoint) {return [endpoint.protocol,endpoint.scope,endpoint.base].join('|')}
export const eligible = (db,row) => {
  const e=db.config.targets.find(x=>x.id===row.target)
  return e && binding(e)===row.binding && (db.config.edition!=='channel' || e.scope==='relay')
}
export const mapHas=(c,model)=>Object.hasOwn(JSON.parse(c.mapping),model)
export function listRoutes(db,model) {
  return db.all('SELECT * FROM channels WHERE active=1 ORDER BY priority DESC,id').filter(c=>eligible(db,c)&&mapHas(c,model))
}
const priceRow = m => ({...m,inputRate:yuan(m.inputRate),outputRate:yuan(m.outputRate),unitRate:yuan(m.unitRate),active:!!m.active})
export function listModels(db,token) {
  const granted=token?JSON.parse(token.models):null
  const routed=new Set()
  for(const c of db.all('SELECT target,binding,mapping FROM channels WHERE active=1')) {
    if(eligible(db,c))for(const k of Object.keys(JSON.parse(c.mapping)))routed.add(k)
  }
  return db.all('SELECT * FROM models WHERE active=1 ORDER BY name')
    .filter(m=>(!granted||granted.includes(m.name))&&routed.has(m.name)).map(priceRow)
}
const dateLimit=(v,now)=>{
  if (v===null)return null
  return int(v,now+30000,now+366*86400000,'有效期需在 30 秒至 366 天之间')
}
const capValue=v=>v===null?null:amount(v,maxMicro)
function updateModel(db,p,now) {
  const model=name(p.name)
  const type=p.type
  valid(kinds.includes(type),'不支持该模型类型')
  const old=db.get('SELECT type,updated FROM models WHERE name=?',model)
  if(old) {
    requireOk(old.updated===p.updated,409,'stale_model','模型已变更，请刷新')
    valid(old.type===type,'已有模型不能修改接口类型')
  } else {
    valid(!p.updated,'模型不存在')
    valid(db.get('SELECT count(*) AS n FROM models').n<256,'模型数量已达上限')
  }
  const byUnit=['image','drawing'].includes(type)
  const input=byUnit?0:amount(p.inputRate)
  const output=byUnit||type==='vector'?0:amount(p.outputRate)
  const unit=byUnit?amount(p.unitRate):0
  const limit=byUnit||type==='vector'?0:int(p.maxOutput,1,131072,'最大输出需为 1 至 131072')
  db.run(`INSERT INTO models VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(name) DO UPDATE SET
    inputRate=excluded.inputRate,outputRate=excluded.outputRate,unitRate=excluded.unitRate,
    maxOutput=excluded.maxOutput,active=excluded.active,updated=excluded.updated`,
    model,type,input,output,unit,limit,flag(p.active),Math.max(now,(old?.updated||0)+1))
  const meta={name:model,type,maxOutput:limit}
  if(Object.hasOwn(p,'profile'))writeProfile(db,meta,p.profile)
  else if(old){
    const current=db.get('SELECT details FROM model_profiles WHERE name=?',model)
    if(current)writeProfile(db,meta,JSON.parse(current.details))
  }
  return {id:model}
}
function updateChannel(db,p,now) {
  const old=p.id?db.get('SELECT * FROM channels WHERE id=?',text(p.id,40)):null
  requireOk(!p.id || old && old.updated===p.updated,409,'stale_channel','渠道已更改，请刷新')
  if (!old) valid(db.get('SELECT count(*) AS n FROM channels').n<100,'渠道数量已达上限')
  const endpoint=db.config.targets.find(x=>x.id===p.target)
  valid(endpoint && (db.config.edition!=='channel'||endpoint.scope==='relay'),'请先在本站登记兼容的上游地址')
  const dest=binding(endpoint)
  valid(!old||old.binding===dest,'已有渠道不可改用其他地址，请新建渠道')
  const cid=old?.id||id('c')
  const mapping=Object.create(null)
  valid(object(p.mapping) && Object.keys(p.mapping).length>0 && Object.keys(p.mapping).length<=100,'请配置 1 至 100 个模型映射')
  for (const [label,upstream] of Object.entries(p.mapping)) {
    const m=db.get('SELECT type FROM models WHERE name=?',name(label))
    valid(m && allowedKinds[endpoint.protocol]?.includes(m.type),'模型未登记或与上游协议不匹配')
    mapping[label]=name(upstream)
  }
  let encrypted=old?.sealed
  if (p.secret!=='' && p.secret!==undefined) {
    valid(typeof p.secret==='string' && /^[\x21-\x7e]{6,2048}$/.test(p.secret),'上游凭据须为不含空格的有效字符串')
    encrypted=protect(db.config.master,cid+':'+dest,p.secret)
  }
  valid(encrypted,'新渠道需要上游凭据')
  const values=[text(p.label),endpoint.id,dest,encrypted,int(p.priority,0,100),int(p.weight,1,100),int(p.concurrency,1,32),
    JSON.stringify(mapping),flag(p.active),Math.max(now,(old?.updated||0)+1)]
  if(old) db.run(`UPDATE channels SET label=?,target=?,binding=?,sealed=?,priority=?,weight=?,concurrency=?,
    mapping=?,active=?,updated=?,cooldown=0,failures=0 WHERE id=?`,...values,cid)
  else db.run(`INSERT INTO channels(id,label,target,binding,sealed,priority,weight,concurrency,mapping,active,updated)
      VALUES(?,?,?,?,?,?,?,?,?,?,?)`,cid,...values)
  return {id:cid}
}
function ownKey(db,actor,key) {
  const row=db.get('SELECT * FROM tokens WHERE owner=? AND id=? AND revoked IS NULL',actor,text(key,40))
  requireOk(row,404,'token_not_found','令牌不存在或已撤销')
  return row
}
function updateToken(db,actor,p,now) {
  const old=p.id?ownKey(db,actor,p.id):null
  if (!old) valid(db.get('SELECT count(*) AS n FROM tokens WHERE owner=? AND revoked IS NULL',actor).n<50,'有效令牌最多 50 个')
  valid(Array.isArray(p.models) && p.models.length>0 && p.models.length<=100,'请选择 1 到 100 个模型')
  const allowed=new Set(listModels(db).map(m=>m.name))
  valid(p.models.every(k=>allowed.has(k)),'请选择当前提供的模型')
  const models=JSON.stringify([...new Set(p.models)])
  const cap=capValue(p.cap), rpm=int(p.rpm,1,120,'每分钟请求上限为 1 至 120')
  const label=text(p.label,40)
  const expires=old&&old.expires===p.expires?p.expires:dateLimit(p.expires,now)
  if (old) {
    db.run('UPDATE tokens SET label=?,models=?,cap=?,rpm=?,expires=?,active=? WHERE id=? AND owner=?',
      label,models,cap,rpm,expires,flag(p.active),old.id,actor)
    return {id:old.id}
  }
  const value='sk-kc-'+randomKey()
  const key=id('k')
  db.run(`INSERT INTO tokens(id,owner,label,tag,hint,models,cap,rpm,expires,active,created) VALUES(?,?,?,?,?,?,?,?,?,1,?)`,
    key,actor,label,sign(db.config.master,value),'sk-kc-••••'+value.slice(-5),models,cap,rpm,expires,now)
  return {id:key,token:value}
}
// An endpoint is immutable once referenced by a channel. An address change
// must never silently redirect an existing channel's encrypted API key.
function manageTarget(db,ctx,p,now) {
  adminOnly(ctx)
  requireOk(db.config.managed===true,403,'target_locked','此站点的上游由运维人员管理')
  const remove=p.action==='target.remove'
  const fields=remove?['action','id','base','protocol']:['action','id','base','protocol','scope']
  valid(Object.keys(p).every(k=>fields.includes(k)),'地址登记不接受密钥或身份字段')
  valid(typeof p.id==='string' && /^[a-zA-Z][a-zA-Z0-9_-]{0,39}$/.test(p.id),'标识需以字母开头，最多 40 个字符')
  const targets=db.tx(()=>{
    const current=db.all('SELECT id,base,protocol,scope FROM managed_targets ORDER BY id')
    const existing=current.find(t=>t.id===p.id)
    if(remove){
      requireOk(existing && existing.base===p.base && existing.protocol===p.protocol,409,'target_changed','上游记录已变化，请刷新')
      requireOk(!db.get('SELECT 1 FROM channels WHERE target=? LIMIT 1',p.id),409,'target_in_use','已有渠道关联此地址，不能移除')
      db.run('DELETE FROM managed_targets WHERE id=?',p.id)
    }else{
      requireOk(!existing && !current.some(t=>t.base===p.base && t.protocol===p.protocol),409,'target_conflict','标识或上游地址已登记')
      checkConfig({...db.config,targets:[...current,{id:p.id,protocol:p.protocol,base:p.base,scope:p.scope}]})
      db.run('INSERT INTO managed_targets(id,protocol,scope,base) VALUES(?,?,?,?)',p.id,p.protocol,p.scope,p.base)
    }
    db.log(ctx.actor,p.action,p.id,now)
    return db.all('SELECT id,base,protocol,scope FROM managed_targets ORDER BY id')
  })
  db.config.targets=targets
  return {id:p.id}
}

export function change(db,ctx,p,now=Date.now()) {
  valid(object(p) && typeof p.action==='string')
  for (const key of ['actor','owner','admin','balance','userId','cost','credit','spent','mode']) valid(!Object.hasOwn(p,key),'不接受身份或结算字段')
  if(p.action==='target.add'||p.action==='target.remove')return manageTarget(db,ctx,p,now)
  if (p.action==='job.cancel') {
    const j=db.job(text(p.id),ctx.actor)
    requireOk(db.settleJob(j.id,'CANCELLED',null,'stopped_locally',now),409,'already_finished','任务已有最终结果')
    db.log(ctx.actor,p.action,j.id,now)
    return {id:j.id}
  }
  return db.tx(()=>{
    let result
    if(p.action==='channel.save') {adminOnly(ctx);result=updateChannel(db,p,now)}
    else if(p.action==='model.save') {adminOnly(ctx);result=updateModel(db,p,now)}
    else if(p.action==='model.profile'){adminOnly(ctx);result=editProfile(db,p,now)}
    else if(p.action==='token.save') result=updateToken(db,ctx.actor,p,now)
    else if(p.action==='token.revoke'||p.action==='token.toggle') {
      const key=ownKey(db,ctx.actor,p.id)
      if(p.action==='token.revoke') db.run('UPDATE tokens SET revoked=?,active=0 WHERE id=? AND owner=?',now,key.id,ctx.actor)
      else db.run('UPDATE tokens SET active=? WHERE id=? AND owner=?',flag(p.active),key.id,ctx.actor)
      result={id:key.id}
    } else if(p.action==='budget.set') {
      const daily=capValue(p.daily)
      db.run('INSERT INTO budgets VALUES(?,?,?) ON CONFLICT(owner) DO UPDATE SET daily=excluded.daily,updated=excluded.updated',ctx.actor,daily,now)
      result={id:ctx.actor}
    } else valid(false,'不支持该操作')
    db.log(ctx.actor,p.action,result.id,now)
    return result
  })
}
// Read only the current session's record. The browser never calculates a
// settled amount from text length, the advertised price or client-side fields.
export function receipt(db,ctx,p){
  valid(typeof p.id==='string'&&/^r_[A-Za-z0-9_-]{20}$/.test(p.id),'请求编号格式不正确')
  const r=db.get(`SELECT id,model,status,input,output,units,mode,cost,held,firstMs
    FROM runs WHERE owner=? AND id=?`,ctx.actor,p.id)
  requireOk(r,404,'request_not_found','未找到本账号的请求记录')
  return {...r,cost:yuan(r.cost),held:yuan(r.held)}
}
export function logs(db,ctx,p={},scope=null) {
  const page=int(p.page??1,1,100000)
  const list=db.all(`SELECT r.id,r.model,r.route,r.started,r.finished,r.firstMs,r.input,r.output,r.units,r.mode,r.cost,r.held,
    r.status,r.code,r.attempts,t.label FROM runs r JOIN tokens t ON r.token=t.id WHERE r.owner=?
    ${scope?'AND r.day BETWEEN ? AND ?'+(scope.model?' AND r.model=?':''):''}
    ORDER BY r.started DESC,r.rowid DESC LIMIT 21 OFFSET ?`,ctx.actor,
    ...(scope?[scope.start,scope.end,...(scope.model?[scope.model]:[])]:[]),(page-1)*20)
  return {page,more:list.length>20,items:list.slice(0,20).map(x=>({...x,held:yuan(x.held),cost:yuan(x.cost)}))}
}
export function jobs(db,ctx,p={}) {
  const page=int(p.page??1,1,100000)
  const list=db.all(`SELECT j.id FROM jobs j JOIN runs r ON r.id=j.id WHERE r.owner=?
    AND r.route IN ('/mj/submit/imagine','/mj/submit/change') ORDER BY r.started DESC,r.rowid DESC LIMIT 21 OFFSET ?`,ctx.actor,(page-1)*20)
  return {page,more:list.length>20,items:list.slice(0,20).map(x=>db.showJob(db.job(x.id,ctx.actor)))}
}
export function view(db,ctx,now=Date.now()) {
  const tokens=db.all(`SELECT id,label,hint,models,cap,rpm,expires,active,created,lastUsed FROM tokens
    WHERE owner=? AND revoked IS NULL ORDER BY created DESC`,ctx.actor).map(t=>{
    const stat=db.tokenTotal(t.id)
    return {...t,models:JSON.parse(t.models),cap:t.cap===null?null:yuan(t.cap),active:!!t.active,
      spent:yuan(stat.spent),held:yuan(stat.reserved),calls:stat.calls}
  })
  const trends=[]
  for(let i=6;i>=0;i--){
    const day=dayKey(now-i*86400000)
    const d=db.total(ctx.actor,day)
    trends.push({day,calls:d.calls,tokens:d.tokens,spent:yuan(d.spent)})
  }
  const data={actor:ctx.actor,admin:ctx.admin,edition:db.config.edition,profile:db.config.profile==='channel-professional'?'channel-professional':db.config.edition,build:db.config.build,
    models:profileRows(db,listModels(db)),wallet:db.wallet(ctx,now),tokens,trends,logs:logs(db,ctx),jobs:jobs(db,ctx),now}
  if (ctx.admin) {
    data.manageTargets=db.config.managed===true
    data.targets=db.config.targets.map(({id,base,protocol,scope})=>({id,base,protocol,scope}))
    data.catalog=profileRows(db,db.all('SELECT * FROM models ORDER BY name').map(priceRow))
    data.channels=db.all('SELECT id,label,target,binding,priority,weight,concurrency,mapping,active,updated,failures,cooldown FROM channels ORDER BY priority DESC,label')
      .map(c=>{
        const ready=!!eligible(db,c)
        const {binding:ignored,...safe}=c
        const stats=db.get(`SELECT count(*) AS calls,coalesce(sum(CASE WHEN status='failed' THEN 1 ELSE 0 END),0) AS failed,
          coalesce(sum(input+output),0) AS tokens FROM runs WHERE channel=? AND day=?`,c.id,dayKey(now))
        return {...safe,ready,active:!!c.active,mapping:JSON.parse(c.mapping),stats}
      })
    data.audit=db.all("SELECT actor,event,subject,time FROM audit WHERE event LIKE 'channel.%' OR event LIKE 'model.%' OR event LIKE 'target.%' ORDER BY no DESC LIMIT 30")
  }
  return data
}

// Aggregate only the signed-in account's settled and pending requests. A single
// Beijing month bounds the export, including models which are now unpublished.
export function statement(db,ctx,p,now=Date.now()) {
  const month=p.month ?? dayKey(now).slice(0,7)
  valid(typeof month==='string' && /^\d{4}-(0[1-9]|1[0-2])$/.test(month),'请选择有效的月份')
  return {month,mode:'simulation',...summarize(db,ctx,month+'-01',month+'-31')}
}
function summarize(db,ctx,start,end) {
  const cols=`count(*) AS calls,sum(CASE WHEN status='done' THEN 1 ELSE 0 END) AS completed,
      sum(CASE WHEN status='held' THEN 1 ELSE 0 END) AS pending,
      sum(input) AS input,sum(output) AS output,sum(units) AS units,
      sum(cost) AS spent,sum(held) AS held`
  const rows=db.all(`SELECT model,${cols} FROM runs WHERE owner=? AND day BETWEEN ? AND ? GROUP BY model ORDER BY model`,ctx.actor,start,end)
  const total={calls:0,completed:0,pending:0,input:0,output:0,units:0,spent:0,held:0}
  for(const row of rows)for(const k of Object.keys(total))total[k]+=row[k]
  const wire=row=>({...row,spent:yuan(row.spent),held:yuan(row.held)})
  return {total:wire(total),items:rows.map(wire)}
}

// Both end dates are inclusive, using the same Beijing submission date as
// monthly settlement. Ownership comes from the site session, never from a filter.
export function usageRange(db,ctx,p,now=Date.now()) {
  const start=p.start??dayKey(now-6*86400000),end=p.end??dayKey(now)
  const timestamp=s=>{
    valid(typeof s==='string' && /^\d{4}-\d{2}-\d{2}$/.test(s),'请选择有效的日期')
    const t=Date.parse(s+'T00:00:00Z')
    valid(Number.isFinite(t)&&new Date(t).toISOString().slice(0,10)===s,'日期不存在')
    return t
  }
  const span=timestamp(end)-timestamp(start)
  valid(span>=0 && span<=30*86400000 && end<=dayKey(now),'请选择不超过 31 天的历史日期范围')
  const model=p.model==null||p.model===''?'':name(p.model)
  const report=summarize(db,ctx,start,end)
  const selected=model?report.items.find(x=>x.model===model):report.total
  const total=selected||{calls:0,completed:0,pending:0,input:0,output:0,units:0,spent:yuan(0),held:yuan(0)}
  const page=logs(db,ctx,p,{start,end,model})
  return {...page,start,end,model,total,models:report.items,mode:'simulation'}
}
