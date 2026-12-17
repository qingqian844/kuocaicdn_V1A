import {requireOk,valid,name,text,sign,cleanUrl,yuan,Failure} from './core.mjs'
import {adminOnly,change,logs,jobs,statement,usageRange,receipt,listModels,eligible} from './management.mjs'
import {Router,jsonResponse} from './upstream.mjs'
import {prepare,standardResult,relayStream} from './protocol.mjs'

function jobAccepted(rid,replay) {
  return {code:1,description:replay?'已受理此任务':'提交成功',result:rid,properties:{replayed:replay}}
}
export class Engine {
  constructor(store,dispatch,random) {
    this.db=store
    this.router=new Router(store,dispatch,random)
    this.limits=new Map()
    this.following=new Map()
    this.cursor=0
  }
  throttle(key,count,period=60000) {
    const now=Date.now()
    if (this.limits.size>=10000) {
      for (const [k,v]of this.limits) if(v.to<=now)this.limits.delete(k)
      requireOk(this.limits.size<10000,429,'too_many_requests','请稍后再试',30)
    }
    let item=this.limits.get(key)
    if(!item||item.to<=now) {item={to:now+period,n:0};this.limits.set(key,item)}
    requireOk(++item.n<=count,429,'rate_limited','请求过快，请稍后再试',Math.ceil((item.to-now)/1000))
  }
  async manage(ctx,p) {
    this.throttle('manage:'+ctx.actor,180)
    const db=this.db
    if(p.action==='channel.check'){
      adminOnly(ctx)
      this.throttle('check:'+ctx.actor,6)
      const key=text(p.id)
      db.log(ctx.actor,p.action,key)
      return this.router.check(key)
    }
    if(p.action==='statement.list')return statement(db,ctx,p)
    if(p.action==='usage.receipt')return receipt(db,ctx,p)
    if(p.action==='usage.range')return usageRange(db,ctx,p)
    if(p.action==='logs.list')return logs(db,ctx,p)
    if(p.action==='jobs.list')return jobs(db,ctx,p)
    if(p.action==='job.refresh')return this.poll(ctx,text(p.id))
    return change(db,ctx,p)
  }
  due(now=Date.now()) {
    // Rotate the account window so a suspended account cannot starve other owners.
    const list=this.db.all(`SELECT r.owner FROM jobs j JOIN runs r ON r.id=j.id WHERE r.status='held'
      AND j.next<=? AND j.expiry>? GROUP BY r.owner ORDER BY r.owner LIMIT 12 OFFSET ?`,now,now,this.cursor)
    this.cursor=list.length===12 ? this.cursor+12 : 0
    return list.map(row=>row.owner)
  }
  follow(owners,now=Date.now()) {
    const taskIds=[]
    for(const actor of owners) {
      if(this.following.size>=6)break
      const pending=this.db.get(`SELECT j.id FROM jobs j JOIN runs r ON r.id=j.id
        JOIN channels c ON c.id=j.channel WHERE r.status='held' AND r.owner=? AND j.next<=? AND j.expiry>?
        AND c.active=1 ORDER BY j.next ASC LIMIT 1`,actor,now,now)
      if(!pending||this.following.has(pending.id))continue
      taskIds.push(pending.id)
      const task=this.poll({actor},pending.id).catch(()=>{
        this.db.run('UPDATE jobs SET next=? WHERE id=?',Date.now()+20000,pending.id)
      }).finally(()=>this.following.delete(pending.id))
      this.following.set(pending.id,task)
    }
    return taskIds.length
  }
  idle() {return Promise.allSettled(this.following.values())}
  async poll(ctx,rid,token=null) {
    const db=this.db
    const now=Date.now()
    const job=db.job(rid,ctx.actor,token)
    const current=()=>db.showJob(db.job(rid,ctx.actor,token))
    if(job.status!=='held')return current()
    if(job.expiry<=now) {db.settleJob(rid,'EXPIRED',null,'job_timeout',now);return current()}
    if(job.next>now)return current()
    const channel=db.get('SELECT * FROM channels WHERE id=?',job.channel)
    requireOk(channel?.active && eligible(db,channel),503,'channel_disabled','原任务渠道已暂停，请稍后刷新')
    if (!db.run('UPDATE jobs SET next=? WHERE id=? AND next<=?',now+16000,rid,now).changes)return current()
    let response
    try {
      response=await this.router.sendTo(channel,{path:'/task/'+job.upstream+'/fetch',signal:AbortSignal.timeout(14000)})
      requireOk(response.status===200,502,'poll_failed','未获取到任务进度，可以稍后刷新')
      const info=await jsonResponse(response,512*1024)
      requireOk(String(info.id)===job.upstream,502,'task_mismatch','上游任务返回与请求不匹配')
      const status=info.status
      if (status==='SUCCESS') {
        const url=cleanUrl(info.imageUrl)
        requireOk(url,502,'invalid_result','上游图片链接尚不可用')
        db.settleJob(rid,status,url)
      } else if(status==='FAILURE') db.settleJob(rid,status,null,'provider_failed')
      else {
        requireOk(['NOT_START','SUBMITTED','IN_PROGRESS'].includes(status),502,'invalid_task_state','无法识别任务状态')
        const progress=/^\d{1,3}%$/.test(info.progress)?Math.min(99,parseInt(info.progress,10)):0
        db.run(`UPDATE jobs SET state=?,progress=max(progress,?),updated=?,next=? WHERE id=? AND
          EXISTS(SELECT 1 FROM runs WHERE id=? AND status='held')`,status,progress,Date.now(),Date.now()+4000,rid,rid)
      }
      return current()
    } catch(e) {
      if(e instanceof Failure) throw e
      throw new Failure(502,'poll_failed','任务查询暂时不可用，请稍后刷新')
    } finally {response?.body?.destroy?.()}
  }
  read(ctx,route,auth) {
    const db=this.db
    const token=db.actorToken(ctx,auth)
    this.throttle('read:'+token.id,180)
    if(route==='/v1/models')return {object:'list',data:listModels(db,token).map(m=>({
      id:m.name,object:'model',created:Math.floor(m.updated/1000),owned_by:'kuocai',type:m.type}))}
    if(route==='/v1/usage') {
      const t=db.tokenTotal(token.id)
      return {mode:'simulation',scope:'token',spent:yuan(t.spent),reserved:yuan(t.reserved),limit:token.cap===null?null:yuan(token.cap),
        calls:t.calls,tokens:t.tokens,units:t.pieces}
    }
    const match=/^\/mj\/task\/(r_[\w-]{20})\/fetch$/.exec(route)
    requireOk(match,404,'not_found','无此接口')
    return this.poll(ctx,match[1],token.id)
  }
  async invoke(ctx,route,auth,body,idem,writer,signal) {
    const db=this.db
    const now=Date.now()
    const key=db.actorToken(ctx,auth,now)
    let parent
    if(route==='/mj/submit/change')parent=db.job(text(body.taskId),ctx.actor,key.id)
    let alias=body.model??parent?.model
    if(!alias&&route==='/mj/submit/imagine'){
      const available=listModels(db,key).filter(m=>m.type==='drawing')
      valid(available.length===1,'请指定需要使用的绘图模型')
      alias=available[0].name
    }
    name(alias)
    const model=db.get('SELECT * FROM models WHERE name=? AND active=1',alias)
    requireOk(model && JSON.parse(key.models).includes(alias),403,'model_denied','模型不可用或当前令牌无权使用')
    const plan=prepare(route,body,model,parent)
    const signature=idem!==null?sign(db.config.master,JSON.stringify([route,body])):null
    const run=db.hold(ctx,auth,model,route,plan.hold,idem,signature,now)
    writer.setHeader('X-Request-Id',run.id)
    if(run.replay)return jobAccepted(run.id,true)
    try {
      const result=await this.router.request({
        rid:run.id,model,path:plan.path,payload:plan.payload,stream:plan.streaming,signal,
        fixed:parent?.channel,canRetry:['chat','claude','vector'].includes(model.type),
        complete:async (response,c)=>{
          if(plan.streaming) {
            const details=await relayStream(response,writer,route,model,plan,now,signal)
            return {details,streamed:true}
          }
          const value=await jsonResponse(response,model.type==='image'?32*1024*1024:12*1024*1024)
          if(model.type==='drawing'){
            requireOk([1,22].includes(value.code)&&typeof value.result==='string'&&/^[A-Za-z0-9_-]{1,128}$/.test(value.result),
              value.code===23?429:502,'task_rejected','任务没有被接受，已释放模拟额度')
            db.addJob(run.id,c.id,value.result,plan.data.action||'IMAGINE')
            return {queued:true,value:jobAccepted(run.id,false)}
          }
          return standardResult(value,route,model,plan)
        }
      })
      if(!result.queued) {
        requireOk(db.finish(run.id,'done',result.details),409,'already_settled','预留记录已完成')
      }
      if (result.streamed) {writer.end();return}
      return result.value
    } catch(e) {
      db.finish(run.id,'failed',{code:e instanceof Failure?e.code:'request_interrupted'})
      throw e
    }
  }
}
