(() => {
 'use strict';
 if(window.kuocaiPluginSlotsStarted)return;
 window.kuocaiPluginSlotsStarted=true;
 const channels=new Map(),themeTokens={accent:'--kc-plugin-accent',background:'--kc-plugin-background',foreground:'--kc-plugin-foreground',radius:'--kc-plugin-radius'};
 const role=window.kuocaiLoginRole,prefix='/plugin-platform/v1/view';
 let state,sequence=0,pending=false,fingerprint='';
 function context(){
  const target=document.querySelector('[data-kuocai-domain-id]');
  const view=target?'domain':document.querySelector('[data-kuocai-view="settings"]')?'settings':document.querySelector('[data-kuocai-view="domains"]')?'domains':'dashboard';
  const query=new URLSearchParams({view});
  if(target?.dataset.kuocaiDomainId)query.set('domainId',target.dataset.kuocaiDomainId);
  return query.toString();
 }
 async function request(path,body){
   const response=await fetch(prefix+path+(path.includes('?')?'&':'?')+context(),{credentials:'same-origin',cache:'no-store',method:body?'POST':'GET',headers:body?{'Content-Type':'application/json','X-CSRF-Token':state?.csrfToken||'','Idempotency-Key':crypto.randomUUID()}:{},body:body?JSON.stringify(body):undefined,signal:path==='/state'?AbortSignal.timeout(8000):undefined});
  const value=await response.json();if(!response.ok)throw Error(value.message||'扩展暂时不可用');return value;
 }
  function clear(){fingerprint='';for(const channel of channels.values())clearTimeout(channel.timer);channels.clear();for(const target of document.querySelectorAll('[data-kuocai-slot]'))target.replaceChildren();for(const host of document.querySelectorAll('[data-kuocai-layout-host]'))host.remove();for(const native of document.querySelectorAll('[data-kuocai-layout-surface]'))native.hidden=false;for(const value of Object.values(themeTokens))document.documentElement.style.removeProperty(value);document.documentElement.removeAttribute('data-kuocai-plugin-theme');}
  function renderPrivateLayouts(){
   for(const native of document.querySelectorAll('[data-kuocai-layout-surface="reports"]')){
    const layout=(state.layouts||[]).find(item=>item.surface===role+'.reports');if(!layout)continue;
    const host=document.createElement('section'),title=document.createElement('h2'),actions=document.createElement('div'),use=document.createElement('button'),restore=document.createElement('button'),status=document.createElement('p'),body=document.createElement('div'),frames=[];
    host.dataset.kuocaiLayoutHost='';host.className='kc-plugin-layout';title.textContent=layout.title;actions.className='kc-plugin-layout-actions';use.type=restore.type='button';use.textContent='使用插件报表';restore.textContent='返回内置报表';use.disabled=true;restore.hidden=true;status.setAttribute('role','status');status.textContent='正在准备已审核布局，内置报表仍可使用。';body.hidden=true;
    const fallback=()=>{native.hidden=false;restore.hidden=true;use.disabled=true;body.hidden=true;status.textContent='插件布局暂不可用，已保留内置报表。';for(const frame of frames){const channel=channels.get(frame.contentWindow);clearTimeout(channel?.timer);channels.delete(frame.contentWindow);frame.remove();}};
    actions.append(use,restore);host.append(title,actions,status,body);native.before(host);
    const navigation=document.createElement('nav');navigation.setAttribute('aria-label','插件报表导航');
    for(const item of layout.navigation||[]){const link=document.createElement('a');link.textContent=item.label;link.href='#kc-layout-'+item.slotKey;navigation.append(link);}
    body.append(navigation);
    for(const component of layout.components||[]){
     if(component.kind==='notice'){const note=document.createElement('p');note.textContent=component.text;note.className='kc-plugin-layout-notice';body.append(note);}
     if(component.kind==='domain-summary'){const summary=document.createElement('p');summary.textContent='当前可见域名：'+layout.summary.domainCount+' 个';summary.className='kc-plugin-layout-summary';body.append(summary);}
     if(component.kind==='extension'){
      const slot=layout.slots.find(item=>item.key===component.slotKey);if(!slot){fallback();break;}
      const section=document.createElement('section'),frame=document.createElement('iframe'),nonce=crypto.randomUUID();section.id='kc-layout-'+slot.key;frame.setAttribute('sandbox','allow-scripts');frame.setAttribute('referrerpolicy','no-referrer');frame.title=slot.title;frame.className='kc-plugin-frame';frame.src=prefix+'/extensions/'+encodeURIComponent(layout.pluginId)+'/'+slot.entry+'?channel='+encodeURIComponent(nonce)+'&slotKey='+encodeURIComponent(slot.key)+'&'+context();section.append(frame);body.append(section);frames.push(frame);
      const channel={frame,nonce,pluginId:layout.pluginId,pending:new Set(),ready:false,onReady:()=>{channel.ready=true;clearTimeout(channel.timer);if(frames.every(frame=>channels.get(frame.contentWindow)?.ready)){use.disabled=false;status.textContent='插件报表已就绪，可切换查看。';}}};channels.set(frame.contentWindow,channel);channel.timer=setTimeout(fallback,8000);
     }
    }
    use.addEventListener('click',()=>{if(use.disabled)return;native.hidden=true;body.hidden=false;restore.hidden=false;status.textContent='正在使用已审核插件报表。';});restore.addEventListener('click',()=>{native.hidden=false;body.hidden=true;restore.hidden=true;status.textContent='已恢复内置报表。';});
    if(!frames.length)use.disabled=false;
   }
  }
 async function start(){
  if(!['admin','user'].includes(role)||pending)return;
  pending=true;const current=++sequence;
  try{
   const next=await request('/state');if(current!==sequence)return;state=next;
    const nextFingerprint=JSON.stringify({slots:state.slots,layouts:state.layouts,theme:state.theme,context:context()});if(nextFingerprint===fingerprint)return;clear();fingerprint=nextFingerprint;
   for(const [key,value] of Object.entries(state.theme||{}))if(Object.hasOwn(themeTokens,key))document.documentElement.style.setProperty(themeTokens[key],value);
   if(Object.keys(state.theme||{}).length)document.documentElement.dataset.kuocaiPluginTheme='enabled';
   for(const slot of state.slots||[]){
    if(!slot.entry||typeof slot.pluginId!=='string')continue;
    for(const target of document.querySelectorAll('[data-kuocai-slot]')){
     if(target.dataset.kuocaiSlot!==slot.slot)continue;
     if(slot.slot.endsWith('.navigation')){
      const link=document.createElement('a');link.className='nav-link kc-plugin-navigation';link.textContent=slot.title;
      link.href=prefix+'/pages/'+encodeURIComponent(slot.pluginId)+'/'+encodeURIComponent(slot.key)+'?view=extension';target.append(link);continue;
     }
     const section=document.createElement('section'),heading=document.createElement('h2'),frame=document.createElement('iframe'),nonce=crypto.randomUUID();
     section.className='kc-plugin-slot';heading.className='kc-plugin-slot-heading';heading.textContent=slot.title;
     frame.setAttribute('sandbox','allow-scripts');frame.setAttribute('referrerpolicy','no-referrer');frame.title=slot.title;frame.className='kc-plugin-frame';
     frame.src=prefix+'/extensions/'+encodeURIComponent(slot.pluginId)+'/'+slot.entry+'?channel='+encodeURIComponent(nonce)+'&slotKey='+encodeURIComponent(slot.key||'')+'&'+context();
     section.append(heading,frame);target.append(section);channels.set(frame.contentWindow,{frame,nonce,pluginId:slot.pluginId,pending:new Set()});
    }
   }
    renderPrivateLayouts();
  }catch{clear();}finally{pending=false;}
 }
 window.addEventListener('message',async event=>{
  const channel=channels.get(event.source),data=event.data;if(!channel||!data||typeof data!=='object'||data.channel!==channel.nonce)return;
   if(data.type==='ui.ready'){channel.onReady?.();return;}
  if(data.type==='ui.resize'&&Number.isFinite(data.height)){channel.frame.style.height=Math.min(1000,Math.max(240,data.height))+'px';return;}
  if(data.type==='navigation.request'){try{const next=new URL(data.url,location.origin);if(typeof data.url==='string'&&data.url.startsWith('/')&&!data.url.startsWith('//')&&!data.url.includes('\\')&&next.origin===location.origin&&(['/domain-create','/domain-list','/dashboard'].includes(next.pathname)||next.pathname.startsWith('/plugin-platform/v1/public/pages/'+encodeURIComponent(channel.pluginId)+'/')))location.assign(next.href);}catch{}return;}
  const legacy=data.type==='report.request';if(!legacy&&data.type!=='capability.request')return;
  if(!legacy&&(typeof data.requestId!=='string'||!/^[-a-zA-Z0-9_]{1,100}$/.test(data.requestId)||!data.request||typeof data.request!=='object'))return;
  const requestId=legacy?'legacy':data.requestId;if(channel.pending.has(requestId)||channel.pending.size>=8)return;channel.pending.add(requestId);
  try{
   const request=legacy?{capability:'cdn.domain.read',action:'report.read',resource:'assigned-routes'}:data.request;
   const result=await requestCapability(channel,request);
   if(channels.get(event.source)===channel)channel.frame.contentWindow.postMessage({type:legacy?'report.result':'capability.result',channel:channel.nonce,requestId:data.requestId,result},'*');
  }catch(error){if(channels.get(event.source)===channel)channel.frame.contentWindow.postMessage({type:legacy?'report.error':'capability.error',channel:channel.nonce,requestId:data.requestId,message:error.message},'*');}
  finally{channel.pending.delete(requestId);}
 });
 function approveNativeInbox(request){
  const capabilities={'inbox.list':'message.inbox.read','inbox.get':'message.inbox.read','inbox.mark-read':'message.inbox.mark-read','inbox.mark-read-batch':'message.inbox.bulk-mark-read','inbox.delete':'message.inbox.delete','inbox.delete-batch':'message.inbox.bulk-delete','inbox.read-all.prepare':'message.inbox.mark-all-read','inbox.read-all.state':'message.inbox.mark-all-read','inbox.read-all.step':'message.inbox.mark-all-read','inbox.read-all.cancel':'message.inbox.mark-all-read'};
  if(!request.capability.startsWith('message.inbox.')&&!request.action.startsWith('inbox.'))return false;
  const input=request.input,object=value=>value!==null&&typeof value==='object'&&!Array.isArray(value),exact=(value,keys,optional=[])=>object(value)&&keys.every(key=>Object.hasOwn(value,key))&&Object.keys(value).every(key=>keys.includes(key)||optional.includes(key)),long=value=>typeof value==='string'&&/^[1-9][0-9]{0,18}$/.test(value)&&BigInt(value)<=9223372036854775807n,counter=value=>typeof value==='string'&&/^(0|[1-9][0-9]{0,18})$/.test(value)&&BigInt(value)<=9223372036854775807n,revision=value=>typeof value==='string'&&/^[a-f0-9]{64}$/.test(value),operation=value=>typeof value==='string'&&/^[A-Za-z0-9][A-Za-z0-9._:-]{0,159}$/.test(value),plan=value=>typeof value==='string'&&/^[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}$/.test(value),cursor=value=>typeof value==='string'&&value.length>=1&&value.length<=1024,target=value=>exact(value,['messageId','expectedRevision'])&&long(value.messageId)&&revision(value.expectedRevision);
  const action=request.action,old=['inbox.list','inbox.get','inbox.mark-read'].includes(action);let valid=false,ids=[],prompt='';
  if(!Object.hasOwn(capabilities,action)||capabilities[action]!==request.capability||request.resource!==undefined&&request.resource!=='self'||!object(input))throw Error('本人消息动作或范围无效。');
  if(action==='inbox.list')valid=exact(input,['status','limit'],['cursor'])&&['all','read','unread'].includes(input.status)&&Number.isInteger(input.limit)&&input.limit>=1&&input.limit<=50&&(!Object.hasOwn(input,'cursor')||cursor(input.cursor));
  if(action==='inbox.get')valid=exact(input,['messageId'],['cursor'])&&long(input.messageId)&&(!Object.hasOwn(input,'cursor')||cursor(input.cursor));
  if(action==='inbox.mark-read'||action==='inbox.delete'){const deleting=action==='inbox.delete',confirmation=deleting?'confirmDelete':'confirmRead';valid=exact(input,['messageId','expectedRevision',confirmation,'operationId'])&&long(input.messageId)&&revision(input.expectedRevision)&&input[confirmation]===true&&operation(input.operationId);ids=[input.messageId];}
  if(action==='inbox.mark-read-batch'||action==='inbox.delete-batch'){const confirmation=action==='inbox.delete-batch'?'confirmDelete':'confirmRead';valid=exact(input,['targets',confirmation,'operationId'])&&Array.isArray(input.targets)&&input.targets.length>=1&&input.targets.length<=50&&input.targets.every(target)&&new Set(input.targets.map(row=>row.messageId)).size===input.targets.length&&input[confirmation]===true&&operation(input.operationId);if(valid)ids=input.targets.map(row=>row.messageId);}
  if(action==='inbox.read-all.prepare')valid=exact(input,['operationId'])&&operation(input.operationId);
  if(action==='inbox.read-all.state')valid=exact(input,['planId'])&&plan(input.planId);
  if(action==='inbox.read-all.step')valid=exact(input,['planId','expectedPlanRevision','confirmRead','operationId'])&&plan(input.planId)&&counter(input.expectedPlanRevision)&&input.confirmRead===true&&operation(input.operationId);
  if(action==='inbox.read-all.cancel')valid=exact(input,['planId','expectedPlanRevision','operationId'])&&plan(input.planId)&&counter(input.expectedPlanRevision)&&operation(input.operationId);
  if(!valid||new TextEncoder().encode(JSON.stringify(input)).length>(old?4096:16384))throw Error('本人消息输入未通过有界格式或明确确认校验。');
  if(action==='inbox.mark-read'||action==='inbox.mark-read-batch')prompt='将以下 '+ids.length+' 条本人站内消息标记为已读？\n目标消息 ID：'+ids.join('、');
  if(action==='inbox.delete'||action==='inbox.delete-batch')prompt='永久删除以下 '+ids.length+' 条本人站内消息？\n目标消息 ID：'+ids.join('、')+'\n删除无法恢复；返回原页面也不会还原消息。';
  if(action==='inbox.read-all.step')prompt='提交本人消息计划的下一批已读（最多50条）？\n计划 ID：'+input.planId+'\n计划版本：'+input.expectedPlanRevision+'\n实际目标与数量由原消息服务当次核验。此前已提交的已读不会因停止计划而回滚。';
  if(prompt&&!window.confirm(prompt))throw Error(action.includes('delete')?'已取消删除本人消息。':action==='inbox.mark-read'?'已取消标记已读。':'已取消本批次已读。');
  return true;
 }
 async function requestCapability(channel,value){
  if(typeof value.capability!=='string'||typeof value.action!=='string'||value.resource!==undefined&&typeof value.resource!=='string')throw Error('扩展请求格式无效');
  approveNativeInbox(value);
  const external=['cdn.domain.create','cdn.config.write','cdn.cache.purge'].includes(value.capability)&&value.action!=='domain.prepare',publication=value.capability==='public.content.publish'||value.capability==='ui.presentation.manage'&&value.action==='presentation.set',background=['events.subscribe','jobs.schedule'].includes(value.capability)&&['event.subscribe','job.upsert','job.run-now'].includes(value.action);
  if(external||publication||background){if(value.input?.[background?'confirmBackground':publication?'confirmPublication':'confirmMutation']!==true)throw Error('此操作需要显式确认。');if(!window.confirm('宿主操作确认\n扩展：'+channel.pluginId+'\n操作：'+value.action+'\n'+JSON.stringify(value.input,(key,value)=>['verifyCode','confirmMutation','confirmPublication','confirmBackground'].includes(key)?undefined:value,2).slice(0,3000)+'\n\n'+(background?'后台授权时长（秒）：'+(Number.isSafeInteger(value.input?.grantSeconds)?value.input.grantSeconds:'沿用当前租约，仅运行已有任务'):publication?'内容或布局将向匿名访客公开。':'此操作将修改宿主业务资源。')))throw Error('已取消宿主操作。');}
  return request('/installations/'+encodeURIComponent(channel.pluginId)+'/invoke',{capability:value.capability,action:value.action,resource:value.resource||'self',input:value.input||{}});
 }
 window.addEventListener('focus',start);
 if(typeof BroadcastChannel==='function'){const updates=new BroadcastChannel('kuocai-plugin-state');updates.onmessage=start;}
 if(document.readyState==='loading')document.addEventListener('DOMContentLoaded',start,{once:true});else start();
})();
