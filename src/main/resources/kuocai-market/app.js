const prefix='/plugin-platform/v1/admin',q=id=>document.getElementById(id),channels=new Map();
const stateNames={ENABLED:'已启用',DISABLED:'已停用',QUARANTINED:'已隔离',ENABLING:'正在启用',UPGRADING:'正在升级',FAILED:'操作失败',RECOVERY_REQUIRED:'需要恢复',ENTITLEMENT_EXPIRED:'权益已到期'};
const capabilityNames={'cdn.domain.read':'读取授权域名','cdn.usage.read':'读取用量统计','plugin.data.read':'读取扩展自有数据','plugin.data.write':'写入扩展自有数据','cdn.domain.create':'创建域名','cdn.config.write':'修改域名配置','cdn.cache.purge':'刷新缓存','provider.adapter.serve':'提供厂商适配服务','provider.connector.call':'调用受控厂商连接','provider.direct.invoke':'调用直连厂商','provider.upstream.invoke':'调用渠道上游','provider.self-hosted.invoke':'调用自建节点','ui.slot.register':'注册界面插槽','events.subscribe':'订阅事件','jobs.schedule':'调度任务','public.content.publish':'发布匿名公开内容','public.content.read':'读取已发布内容','ui.presentation.manage':'选择公开页面布局'};
let state,planInput,manualPlanId,marketIdentity;
const updates=typeof BroadcastChannel==='function'?new BroadcastChannel('kuocai-plugin-state'):null;
function status(value,error=false){q('status').textContent=value;q('status').className='status '+(error?'error':'success');}
function line(tag,text,className){const node=document.createElement(tag);node.textContent=text;if(className)node.className=className;return node;}
async function api(path,body){
 const response=await fetch(prefix+path,{credentials:'same-origin',cache:'no-store',method:body?'POST':'GET',headers:body?{'Content-Type':'application/json','X-CSRF-Token':state?.csrfToken||'','Idempotency-Key':crypto.randomUUID()}:{},body:body?JSON.stringify(body):undefined});
 const value=await response.json();if(!response.ok){const error=Error(value.message||value.error||'操作失败');error.code=value.code;throw error;}return value;
}
function button(label,action,className){const node=line('button',label,className);node.type='button';node.addEventListener('click',async()=>{node.disabled=true;try{await action();}catch(error){status(error.message,true);}finally{node.disabled=false;}});return node;}
function announce(){updates?.postMessage({changed:true});}
async function loadPrivateLayouts(){
 const target=q('private-layouts-content');if(!target)return;target.replaceChildren();const current=await api('/layouts'),selects={};
 for(const surface of ['admin.reports','user.reports']){const label=document.createElement('label'),select=document.createElement('select');label.textContent=surface==='admin.reports'?'管理员报表':'用户报表';select.setAttribute('aria-label',label.textContent);select.append(new Option('使用内置报表',''));for(const layout of current.available.filter(item=>item.surface===surface))select.append(new Option(layout.title,layout.pluginId+':'+layout.layoutKey));const selected=current.layouts[surface];select.value=selected?selected.pluginId+':'+selected.layoutKey:'';label.append(select);target.append(label);selects[surface]=select;}
 target.append(button('保存报表布局',async()=>{if(!window.confirm('将所选审核布局用于允许的报表页面？内置报表与恢复入口仍可使用。'))return;const layouts=Object.fromEntries(Object.entries(selects).map(([surface,select])=>{const [pluginId,layoutKey]=select.value.split(':');return [surface,pluginId?{pluginId,layoutKey}:null];}));await api('/layouts',{expectedRevision:current.revision,layouts,confirmLayout:true});await loadPrivateLayouts();announce();status('报表布局选择已保存。');}));
}
async function loadProviderAccounts(){
 const target=q('provider-accounts-content');if(!target)return;target.replaceChildren();const {providers}=await api('/providers'),available=providers;
 if(!available.length){target.append(line('p','启用一个已审核的完整厂商适配器后，可配置账号与用户绑定。','muted'));return;}
 const route=document.createElement('select');route.setAttribute('aria-label','厂商线路');for(const item of available)route.append(new Option(item.routeId+' · '+item.status,item.routeId));target.append(route);
 const field=(labelText)=>{const label=document.createElement('label'),input=document.createElement('input');label.textContent=labelText;input.type='text';input.maxLength=160;label.append(input);target.append(label);return input;};
 const credentialRef=field('宿主凭据引用（由站点运维配置）'),userId=field('绑定用户 ID'),accountId=field('原生厂商账号 ID'),fallbackRoute=field('解绑后的默认线路（当前线路为默认时必填）'),defaults=document.createElement('label'),checkbox=document.createElement('input');checkbox.type='checkbox';defaults.className='provider-default-route';defaults.append(checkbox,document.createTextNode('同时设为该用户新建域名的默认线路'));target.append(defaults);
 const rows=document.createElement('pre');rows.className='plugin-description';target.append(rows);
 const reload=async()=>{const result=await api('/provider-accounts/list',{});const list=result.accounts||result.items||[];rows.textContent=JSON.stringify(list.map(item=>({accountId:item.accountId??item.id,routeId:item.routeId??item.route_id,enabled:item.enabled})),null,2);};
 const actions=document.createElement('div');actions.className='provider-account-actions';target.append(actions);
 actions.append(button('配置厂商账号',async()=>{await api('/provider-accounts/configure',{routeId:route.value,credentialRef:credentialRef.value.trim()});await reload();status('已保存原生账号引用。');}),button('绑定用户与账号',async()=>{if(!window.confirm('确认绑定所选用户与厂商账号'+(checkbox.checked?'，并修改该用户的新域名默认线路':'')+'？'))return;await api('/provider-accounts/bind',{userId:userId.value.trim(),routeId:route.value,accountId:accountId.value.trim(),setDefaultRoute:checkbox.checked});await reload();status('用户账号绑定已保存。');}));
 actions.append(button('解绑该用户',async()=>{if(!window.confirm('确认取消该用户的新业务账号绑定？已有域名继续保留原账号归属。'))return;await api('/provider-accounts/unbind',{userId:userId.value.trim(),routeId:route.value,fallbackRoute:fallbackRoute.value.trim()||null});await reload();status('用户账号已解绑。');}));
 try{await reload();}catch(error){rows.textContent=error.message;}
}
function applyTheme(){for(const key of ['accent','background','foreground','radius']){document.documentElement.style.removeProperty('--'+key);if(state.theme?.[key])document.documentElement.style.setProperty('--'+key,state.theme[key]);}}
const profiles={'open-source':'开源版',professional:'独立专业版',channel:'渠道版','channel-professional':'渠道派生专业版'};
const relayMessages={
 LINK_REQUIRED:'请先在在线市场关联当前站点。',LINK_INVALID:'关联已失效，请重新核对站点状态。',LINK_MISMATCH:'站点的域名、产品或机器身份与授权中心不一致。',GATEWAY:'无法向授权中心核验关联状态，请检查网关后重试。',
 LOGIN:'登录已失效，请重新登录。',ADMIN:'仅站点管理员可以管理中转站。',SITE:'请从本站绑定的后台域名进入。',LICENSE:'当前站点的产品许可未通过校验。',
 CSRF:'页面已过期，请刷新后重试。',ORIGIN:'请从本站后台发起操作。',REVISION:'其他管理员已修改安装状态，已重新读取。',STATE:'当前状态已改变，请重新选择操作。',
 NODE_VERSION:'运行环境不可用。请确认 Linux x86_64 容器允许执行内置程序，或指定 Node.js 24.13 以上的可执行文件。',
 WORKER_START:'中转服务未通过启动检查，请检查运行环境、文件权限和本机回环网络。',DATA:'专用数据目录无法打开。请核对目录权限、原站点和版本，请勿覆盖原数据。',
 BUNDLE:'内置文件校验未通过，请重新校验主程序安装包。',BUSY:'当前数据目录正由其他站点进程使用。',KEY_MISSING:'原加密文件缺失，请从本站备份恢复，切勿创建新的密钥。',
 DIRECTORY:'请确保站点进程独占数据目录，权限为 0700。',LISTENER:'本机回环服务启动失败，请检查运行环境。',UNAVAILABLE:'无法连接本站后台，请稍后刷新。'
};
let linked=false,official,connected=false,changing=false,refreshId=0;
async function relayCall(action){
 const response=await fetch(prefix+'/official-relay',{method:action?'POST':'GET',credentials:'same-origin',cache:'no-store',
   headers:action?{'Accept':'application/json','Content-Type':'application/json','X-CSRF-Token':official.csrfToken}:{'Accept':'application/json'},
   body:action?JSON.stringify({action,revision:official.revision}):undefined});
 if(response.redirected||!response.headers.get('content-type')?.includes('application/json'))throw Error(relayMessages.LOGIN);
 const value=await response.json();
 if(!response.ok)throw Error(relayMessages[value.code]||'中转站操作未完成，请刷新后重试。');
 return value;
}
function relayLink(label,section,cls){
 const el=line('a',label,cls);el.href='/ai-relay#'+section;return el;
}
async function changeRelay(action){
 if(changing)return;
 if(action==='uninstall'&&!window.confirm('卸载后将关闭中转 API 和后台入口。本站的上游、令牌、额度和记录会保留，重新安装后恢复。确认卸载？'))return;
 changing=true;
 const labels={install:'正在安装并检查中转服务…',enable:'正在启动中转服务…',disable:'正在停用中转站…',uninstall:'正在卸载中转站…'};
 const done={install:'中转站已安装并启用。请登记受信任上游、添加模型并配置渠道。',enable:'已启用中转站。',disable:'已停用中转站，数据已保留。',uninstall:'中转站已卸载。重新安装后可恢复原有数据。'};
 const disabled=Array.from(document.querySelectorAll('[data-relay-action], #rescue, #reload'));disabled.forEach(node=>{node.disabled=true;});
 status(labels[action]);q('official').setAttribute('aria-busy','true');
 try{
  official=await relayCall(action);
  announce();await refresh();status(done[action]);
 }catch(error){
  try{await refresh();}catch{}
  status(error.message,true);
 }finally{changing=false;disabled.forEach(node=>{node.disabled=false;});q('official').removeAttribute('aria-busy');}
}
function relayButton(label,action,cls){
 const node=button(label,()=>changeRelay(action),cls);node.dataset.relayAction=action;return node;
}
function relaySymbol(){
 const el=line('span','','relay-symbol');el.setAttribute('aria-hidden','true');
 const ns='http://www.w3.org/2000/svg',svg=document.createElementNS(ns,'svg'),path=document.createElementNS(ns,'path');
 svg.setAttribute('viewBox','0 0 32 32');path.setAttribute('d','M12 4h8v7h-8z M4 21h8v7H4z M20 21h8v7h-8z M16 11v5M8 21v-5h16v5');
 svg.append(path);el.append(svg);return el;
}
function renderOfficial(){
 q('plugins').querySelector('.relay-installed')?.remove();
 const item=official,slot=q('official'),body=line('div','','relay-body'),heading=line('div','','relay-title'),actions=line('div','','relay-controls');
 const title=line('h3','AI 中转站');
 const label=item.enabled?'已启用':item.state==='FAILED'?'需要恢复':item.installed?'已停用':'免费';
 heading.append(title,line('span',label,'badge '+(item.enabled||!item.installed?'enabled':'neutral')));
 body.append(heading,line('p','统一接入多家模型服务，用户可在本站管理令牌、额度和绘图任务。'),
   line('small','官方内置  ·  '+item.version+'  ·  模拟结算，原账户余额不变'));
 if(item.error)body.append(line('p',relayMessages[item.error]||relayMessages.UNAVAILABLE,'error'));
 if(!item.enabled&&!linked){
  const link=line('a',connected?'核验站点关联':'查看关联指南','relay-link');
  if(connected){link.href='#online';link.textContent=marketIdentity?.siteId?'核验站点关联':'先关联站点';}
  else{link.target='_blank';link.rel='noopener noreferrer';link.href='https://license.kuocai.net/plugin-guide';}
  actions.append(link);
 }else if(!item.installed)actions.append(relayButton('一键安装','install'));
 else if(item.enabled)actions.append(relayLink('进入中转站','models','relay-link'),relayLink('配置渠道','channels','relay-settings'));
 else actions.append(relayButton(item.state==='FAILED'?'重新启动':'启用中转站','enable'));
 slot.replaceChildren(relaySymbol(),body,actions);
 if(!item.installed)return;
 const card=line('article','','relay-installed'),head=line('div','','plugin-head'),content=line('div','','plugin-title'),manage=line('div','','actions');
 content.append(line('h3','AI 中转站'),line('p','官方内置 · '+item.version));
 head.append(relaySymbol(),content,line('span',label,'badge '+(item.enabled?'enabled':'neutral')));
 card.append(head,line('p',item.enabled?'用户可从后台侧栏进入，管理员可以配置渠道和定价。':'入口和 API 已关闭，重新启用后沿用本站数据。','plugin-description'));
 if(item.enabled)manage.append(relayLink('用量概览','overview','relay-link'));
 if(item.enabled||item.state==='FAILED')manage.append(relayButton('停用中转站','disable','secondary'));
 else if(linked)manage.append(relayButton('启用中转站','enable'));
 manage.append(relayButton('卸载','uninstall','text-button'));card.append(manage);q('plugins').prepend(card);
}
// Display the actual host build. Keep the signed gateway profile for KCP compatibility only.
function publicMarketLink(origin){
 const href=new URL('/plugin-market',origin);
 href.searchParams.set('edition',official.profile);
 href.searchParams.set('productBuild',official.version);
 if(connected&&official.profile==='open-source'&&state.productBuild==='K2.2.1.0'){
  href.searchParams.set('gatewayBuild',state.productBuild);
 }
 return href.href;
}
function offlineMarket(){
 q('market-state').textContent=official.gatewayConfigured?'网关暂不可用':'可浏览';
 const link=line('a','浏览更多插件与主题 ↗','more-market');
 link.href=publicMarketLink('https://license.kuocai.net');link.target='_blank';link.rel='noopener noreferrer';
 q('market-content').replaceChildren(line('p',official.gatewayConfigured?'本站网关暂未响应，其他扩展的状态未能载入。':'连接站点插件网关并完成站点关联后，即可安装官方扩展。','muted'),link);
}
function switchGateway(on){
 connected=on;
 for(const id of ['offline','preview','private-layouts','presentation','provider-accounts'])q(id).hidden=!on;
 for(const link of document.querySelectorAll('nav a[href="#offline"],nav a[href="#preview"]'))link.hidden=!on;
 q('rescue').disabled=!on&&!official?.installed;
}
async function rescue(){
 if(changing||!official)return;
 q('rescue').disabled=true;
 const problems=[];
 try{
  if(official.enabled||official.installed&&official.state==='FAILED'){
   try{await relayCall('disable');}catch(e){problems.push(e.message);}
  }
  if(connected){try{await api('/rescue',{});}catch(e){problems.push(e.message);}}
  else if(official.gatewayConfigured)problems.push('网关未连接，其他扩展的状态尚未确认。');
  await refresh();announce();
  status(problems.length?problems.join(' '):'已停用扩展并恢复内置界面，原数据已保留。',!!problems.length);
 }catch(error){status(error.message,true);}finally{q('rescue').disabled=!connected&&!official?.installed;}
}
if(updates)updates.onmessage=()=>{if(!changing&&!manualRunning)refresh().catch(e=>status(e.message,true));};
function selectSection(){
 const section=!location.hash||location.hash==='#online'?'#market':location.hash;
 for(const link of document.querySelectorAll('nav a'))link.classList.toggle('active',link.hash===section);
}
window.addEventListener('hashchange',selectSection);selectSection();

async function refresh({market=true}={}){
 const sequence=++refreshId,previous=q('preview-slot').value;
 const next=await relayCall();
 if(sequence!==refreshId)return;
 official=next;if(market)linked=false;
 const fallback={installations:[],slots:[],edition:official.profile,productBuild:official.version,host:official.host};
 let gateway=null;
 if(official.gatewayConfigured){
  try{gateway=await api('/state');}catch{gateway=null;}
 }
 if(sequence!==refreshId)return;
 state=gateway||fallback;switchGateway(!!gateway);applyTheme();
 q('site').textContent=official.host+' · '+(profiles[official.profile]||official.profile)+' · '+official.version;
 q('connection').textContent='站点内核已连接';q('connection').parentElement.dataset.connected='true';
 q('installed-count').textContent=String(state.installations.length+Number(official.installed));
 q('enabled-count').textContent=(state.installations.filter(item=>item.state==='ENABLED'&&!item.effectiveState).length+Number(official.enabled))+' 项启用';
 q('plugins').replaceChildren();renderOfficial();
 for(const item of state.installations){
  const card=document.createElement('article'),head=document.createElement('div'),theme=item.manifest?.types?.includes('theme'),icon=line('span',theme?'◈':'▦','plugin-icon'+(theme?' theme':'')),title=document.createElement('div'),effective=item.effectiveState||item.state;
  head.className='plugin-head';title.className='plugin-title';title.append(line('h3',item.manifest?.title||item.pluginId),line('p','版本 '+(item.manifest?.version||item.releaseId)));head.append(icon,title,line('span',stateNames[effective]||'暂不可用','badge '+(effective==='ENABLED'?'enabled':effective==='DISABLED'?'neutral':'blocked')));card.append(head);
  const caps=item.manifest?.permissions||[];card.append(line('p',theme?'为站点投影受限的配色与圆角。':caps.length?caps.map(permission=>capabilityNames[permission.capability]||permission.capability).join(' · '):'独立界面扩展。','plugin-description'));
  card.append(line('div',item.pluginId+(item.manifest?.ui?.slots?.length?' · '+item.manifest.ui.slots.length+' 个界面落点':''),'plugin-meta'));
  if(item.entitlementMode==='offline'&&item.offlineValidUntil){
   const until=new Date(item.offlineValidUntil).toLocaleString('zh-CN',{hour12:false});
   card.append(line('p','离线授权至 '+until+'。到期前可更新离线授权，或在市场安装中转为在线管理。','plugin-description'));
  }else if(item.entitlementMode==='site')card.append(line('p','已关联本站，网关会自动复核当前版本的授权。','plugin-description'));
  if(item.error)card.append(line('p',item.error.message||'权益或运行状态需要核对','error plugin-description'));
  const actions=document.createElement('div');actions.className='actions';
  const enabled=item.state==='ENABLED';
  if(!enabled&&theme&&state.installations.some(it=>it.state==='ENABLED'&&it.manifest?.types.includes('theme')))card.append(line('p','启用此主题会替换当前主题。原主题保留在已安装列表。','plugin-description'));
  actions.append(button(enabled?'停用扩展':'启用扩展',async()=>{await api('/installations/'+encodeURIComponent(item.pluginId)+'/'+(enabled?'disable':'enable'),{expectedRevision:item.revision});await refresh();announce();status(enabled?'已停用扩展':'已启用扩展');},enabled?'secondary':''));
  if(item.manifest?.providerAdapter&&enabled)actions.append(button('排空厂商',async()=>{await api('/installations/'+encodeURIComponent(item.pluginId)+'/drain',{expectedRevision:item.revision});await refresh();announce();status('厂商已禁止新建/启用；请完成资源迁移后停用。');},'secondary'));
  if(item.backups?.length)actions.append(button('恢复最近版本',()=>restoreVersion(item),'secondary'));
  actions.append(button('导入版本升级',async()=>{
   q('offline').open=true;q('offline').scrollIntoView({block:'start'});q('bundle').focus();
   status('选择配套的安装包和校验文件，检查更新计划后确认。');
  },'secondary'));
  actions.append(button('卸载',async()=>{let revision=item.revision;if(item.state==='ENABLED'){const result=await api('/installations/'+encodeURIComponent(item.pluginId)+'/disable',{expectedRevision:revision});revision=result.installation.revision;}await api('/installations/'+encodeURIComponent(item.pluginId)+'/uninstall',{expectedRevision:revision});await refresh();announce();status('已卸载扩展，自有数据仍保留。');},'text-button'));card.append(actions);q('plugins').append(card);
 }
 if(!state.installations.length&&!official.installed){const empty=line('div','这里还没有扩展','empty');empty.append(line('small','安装后可在这里管理扩展的启用状态。'));q('plugins').append(empty);}
 q('preview-slot').replaceChildren();for(const slot of state.slots||[]){if(!slot.entry)continue;const option=line('option',slot.title+' · '+slot.slot);option.value=slot.pluginId+':'+slot.key;q('preview-slot').append(option);}
 if([...q('preview-slot').options].some(option=>option.value===previous))q('preview-slot').value=previous;q('preview-slot').disabled=!q('preview-slot').options.length;renderPreview();
 if(!connected){linked=false;marketIdentity=null;renderOfficial();offlineMarket();return;}
 try{
  if(market){await loadMarket();if(sequence!==refreshId)return;renderOfficial();}
  await loadPresentation();await loadPrivateLayouts();await loadProviderAccounts();
 }catch(e){status('其他市场服务暂不可用。'+e.message,true);}
}
async function restoreVersion(item){
 try{
  let revision=item.revision;
  if(item.state==='ENABLED'){const result=await api('/installations/'+encodeURIComponent(item.pluginId)+'/disable',{expectedRevision:revision});revision=result.installation.revision;}
  await api('/installations/'+encodeURIComponent(item.pluginId)+'/rollback',{expectedRevision:revision,backupOperationId:item.backups[0].operationId});
  await refresh();announce();status('已恢复备份，扩展保持停用。');
 }catch(error){await refresh({market:false});announce();throw error;}
}
function renderPreview(){
 channels.clear();q('slots').replaceChildren();const slot=(state.slots||[]).find(item=>item.pluginId+':'+item.key===q('preview-slot').value);
 if(!slot){q('slots').append(line('div','启用包含界面插槽的扩展后，预览会显示在这里。','empty'));return;}
 const frame=document.createElement('iframe'),nonce=crypto.randomUUID();frame.title=slot.title;frame.setAttribute('sandbox','allow-scripts');frame.referrerPolicy='no-referrer';frame.src=prefix+'/extensions/'+encodeURIComponent(slot.pluginId)+'/'+slot.entry+'?channel='+encodeURIComponent(nonce)+'&view=dashboard';q('slots').append(frame);channels.set(frame.contentWindow,{frame,nonce,pluginId:slot.pluginId,pending:new Set()});
}
window.addEventListener('message',async event=>{
 const channel=channels.get(event.source),data=event.data;if(!channel||!data||typeof data!=='object'||data.channel!==channel.nonce)return;
 if(data.type==='ui.resize'&&Number.isFinite(data.height)){channel.frame.style.height=Math.min(1100,Math.max(280,data.height))+'px';return;}
 const legacy=data.type==='report.request';if(!legacy&&data.type!=='capability.request')return;
 if(!legacy&&(typeof data.requestId!=='string'||!/^[-a-zA-Z0-9_]{1,100}$/.test(data.requestId)||!data.request||typeof data.request!=='object'))return;
 const requestId=legacy?'legacy':data.requestId;if(channel.pending.has(requestId)||channel.pending.size>=8)return;channel.pending.add(requestId);
 try{const request=legacy?{capability:'cdn.domain.read',action:'report.read',resource:'assigned-routes'}:data.request;if(typeof request.capability!=='string'||typeof request.action!=='string')throw Error('扩展请求格式无效');const external=['cdn.domain.create','cdn.config.write','cdn.cache.purge'].includes(request.capability)&&request.action!=='domain.prepare',publication=request.capability==='public.content.publish'||request.capability==='ui.presentation.manage'&&request.action==='presentation.set',background=['events.subscribe','jobs.schedule'].includes(request.capability)&&['event.subscribe','job.upsert','job.run-now'].includes(request.action);if(external||publication||background){if(request.input?.[background?'confirmBackground':publication?'confirmPublication':'confirmMutation']!==true)throw Error('此操作需要显式确认。');if(!window.confirm('宿主操作确认\n扩展：'+channel.pluginId+'\n操作：'+request.action+'\n'+JSON.stringify(request.input,(key,value)=>['verifyCode','confirmMutation','confirmPublication','confirmBackground'].includes(key)?undefined:value,2).slice(0,3000)+'\n\n'+(background?'后台授权时长（秒）：'+(Number.isSafeInteger(request.input?.grantSeconds)?request.input.grantSeconds:'沿用当前租约，仅运行已有任务'):publication?'内容或布局将向匿名访客公开。':'此操作将修改宿主业务资源。')))throw Error('已取消宿主操作。');}const result=await api('/installations/'+encodeURIComponent(channel.pluginId)+'/invoke',{capability:request.capability,action:request.action,resource:request.resource||'self',input:request.input||{}});if(channels.get(event.source)===channel)channel.frame.contentWindow.postMessage({type:legacy?'report.result':'capability.result',channel:channel.nonce,requestId:data.requestId,result},'*');}
 catch(error){if(channels.get(event.source)===channel)channel.frame.contentWindow.postMessage({type:legacy?'report.error':'capability.error',channel:channel.nonce,requestId:data.requestId,message:error.message},'*');}finally{channel.pending.delete(requestId);}
});
function showPlan(target,plan,onGrant){
 const container=document.createElement('div');container.className='plan-summary';container.append(line('h3',plan.pluginId+' · '+plan.version),line('p','版本 '+plan.releaseId+' · '+(plan.backupRequired?'升级前保留恢复备份':'新安装默认停用')));
 if(!plan.backendAvailable)container.append(line('p','当前未配置可用执行器，可以安装保留停用；启用后端需要先配置执行环境。','error'));
 if(plan.dependencies?.length)container.append(line('p','依赖：'+plan.dependencies.map(item=>item.pluginId+' '+item.version).join('、')));
 container.append(line('p',plan.requestedPermissions?.length?'允许扩展使用以下能力：':'此扩展不请求业务数据能力。','permission-title'));
 const grants=new Set();onGrant([...grants]);
 for(const permission of plan.requestedPermissions||[]){const label=document.createElement('label'),input=document.createElement('input'),text=document.createElement('span');label.className='permission';input.type='checkbox';input.checked=false;input.onchange=()=>{if(input.checked)grants.add(permission.capability);else grants.delete(permission.capability);onGrant([...grants]);};text.textContent=capabilityNames[permission.capability]||permission.capability;text.append(line('small',permission.capability+' · 范围 '+permission.resources.join('、')));label.append(input,text);container.append(label);}
 const details=document.createElement('details'),summary=line('summary','查看版本摘要与数据迁移');details.append(summary,line('pre',JSON.stringify({artifactSha256:plan.artifactSha256,dataSchemaVersion:plan.dataSchemaVersion,migrations:plan.migrations||[],stateVersion:plan.stateVersion},null,2)));container.append(details);target.replaceChildren(container);return container;
}
function inputField(labelText,{id,textarea=false,value='',placeholder='',readOnly=false}={}){const label=line('label',labelText),input=document.createElement(textarea?'textarea':'input');input.id=id;input.value=value;input.placeholder=placeholder;input.readOnly=readOnly;if(textarea)input.rows=3;label.append(input);return {label,input};}
async function loadPresentation(){
 const target=q('presentation-content');if(!target)return;target.replaceChildren();
 try{const current=await api('/presentation'),selects={};for(const [surface,title] of [['home','首页'],['pricing','价格页'],['contact','联系页']]){const label=line('label',title),select=document.createElement('select'),builtin=line('option','使用内置页面');builtin.value='';select.append(builtin);for(const installation of state.installations.filter(item=>item.state==='ENABLED'&&!item.effectiveState))for(const slot of installation.manifest?.ui?.slots||[]){if(slot.slot!=='public.layout')continue;const option=line('option',(installation.manifest.title||installation.pluginId)+' · '+slot.title);option.value=installation.pluginId+':'+slot.key;select.append(option);}const active=current.layouts?.[surface];if(active){const activeValue=active.pluginId+':'+active.slotKey;if([...select.options].some(option=>option.value===activeValue))select.value=activeValue;else label.append(line('small','已选布局当前不可用，前台使用内置页面。','muted'));}selects[surface]=select;label.append(select);target.append(label);}target.append(button('发布当前布局选择',async()=>{if(!window.confirm('宿主公开布局确认\n所选页面的布局将向匿名访客公开。登录、权限和资金页面保持原生。'))throw Error('已取消公开布局修改。');const layouts=Object.fromEntries(Object.entries(selects).map(([surface,select])=>{const [pluginId,slotKey]=select.value.split(':');return [surface,pluginId?{pluginId,slotKey}:null];}));await api('/presentation',{expectedRevision:current.revision,layouts,confirmPublication:true});await loadPresentation();announce();status('公开布局选择已发布。');}));}
 catch(error){target.append(line('p','公开布局暂不可用：'+error.message,'muted'));}
}
function safeMarketUrl(value){try{const url=new URL(value);if(url.protocol==='https:'||url.protocol==='http:'&&['127.0.0.1','localhost','[::1]'].includes(url.hostname))return url;return null;}catch{return null;}}
async function loadMarket(){
 const target=q('market-content');target.replaceChildren();q('market-state').className='badge neutral';
 try{
  marketIdentity=await api('/market/identity');
  const marketUrl=marketIdentity.configured?safeMarketUrl(marketIdentity.marketUrl):new URL('https://license.kuocai.net');
  if(marketUrl){
    const link=line('a','浏览插件与主题市场 ↗','market-browse');
    link.href=publicMarketLink(marketUrl);link.target='_blank';link.rel='noopener noreferrer';target.append(link);
  }
  if(!marketIdentity.configured){
    q('market-state').textContent='待配置';
    target.append(line('p','可以先浏览目录。在线安装前，请在站点插件网关配置中央地址、受信公钥和机器身份，再刷新本页。','muted'));
    return;
  }
  q('market-state').textContent=marketIdentity.siteId?'正在核验':'待关联站点';
  const connection=line('details','','agent-identity');
  connection.append(line('summary','查看网关关联信息'),
    line('p','当前站点 '+marketIdentity.canonicalHost+' · 网关兼容版本 '+state.productBuild,'muted'),
    line('p',marketIdentity.siteId||'尚未关联中央账号','muted'));
  target.append(connection);
  if(!marketIdentity.siteId){renderBinding(target);return;}
  const result=await api('/market/purchases'),list=document.createElement('div');list.className='market-list';
  linked=Array.isArray(result.purchases)&&marketIdentity.marketUrl==='https://license.kuocai.net'&&
    marketIdentity.canonicalHost===official.host&&marketIdentity.edition===state.edition&&marketIdentity.productBuild===state.productBuild;
  q('market-state').textContent=linked?'已关联站点':'关联不匹配';q('market-state').className='badge '+(linked?'enabled':'neutral');
  if(!linked)target.append(line('p',relayMessages.LINK_MISMATCH,'error'));
  for(const purchase of result.purchases||[]){
    const card=document.createElement('article'),select=document.createElement('select');
    const title=purchase.title||purchase.pluginId;
    const local=state.installations.find(it=>it.pluginId===purchase.pluginId);
    card.append(line('h3',title),line('p','授权根域 '+purchase.rootDomain));
    for(const release of purchase.availableReleases||[]){
      const option=line('option','版本 '+(release.version||release.id||release.releaseId));
      option.value=release.id||release.releaseId;select.append(option);
    }
    select.setAttribute('aria-label','选择'+title+'版本');card.append(select);
    const planTarget=document.createElement('div'),hint=line('p','','muted');
    const installButton=button('查看安装权限',async()=>{
      const version=select.value;planTarget.replaceChildren();
      const result=await api('/market/installation-plans',{purchaseId:purchase.id,releaseId:version});
      if(select.value!==version)return;
      let grants=[];
      const container=showPlan(planTarget,result.plan,value=>grants=value);
      const actions=document.createElement('div');actions.className='actions';
      if(['com.kuocai.sage','com.kuocai.soft-blue'].includes(result.plan.pluginId)&&state.installations.some(it=>it.state==='ENABLED'&&it.manifest?.types.includes('theme')))container.append(line('p','启用后将切换当前主题，原主题保留。'));
      const convert=local?.releaseId===version&&local?.entitlementMode==='offline';
      if(convert)container.append(line('p','确认后由本站网关自动续期。保留当前启用或停用状态，并应用本次勾选的权限。'));
      const operations=convert?[['确认转为在线管理',false]]:local?.state==='ENABLED'?[['确认更新并保持启用',false]]:local?[['更新并保持停用',false],['更新并启用',true]]:[['仅安装',false],['安装并启用',true]];
      for(const [label,activate] of operations)actions.append(button(label,async()=>{
        if(select.value!==version)throw Error('已选择其他版本，请重新查看权限。');
        if(result.plan.pluginId==='com.kuocai.domain-summary'&&!grants.includes('cdn.domain.read'))throw Error('域名概览需要域名读取权限，请勾选后再安装。');
        for(const control of container.querySelectorAll('button, input'))control.disabled=true;
        try{await installMarket(result.planId,result.plan,grants,activate);}
        finally{for(const control of container.querySelectorAll('button, input'))control.disabled=false;}
      },activate?'':'secondary'));
      container.append(actions);
    });
    function choose(){
      planTarget.replaceChildren();
      const current=local&&local.releaseId===select.value;
      const convert=current&&local.entitlementMode==='offline',restore=current&&!!local.effectiveState;
      const blocked=current&&!convert&&!restore;
      installButton.disabled=!select.options.length||!!blocked;
      installButton.textContent=convert?'转为在线管理':restore?'重新核对授权':current?'已安装此版本':local?'查看升级权限':'查看安装权限';
      hint.textContent=!select.options.length?'当前没有可安装的已审版本。':convert?'当前是离线授权，转换后会自动续期。':restore?'请先确认版本和授权状态。':current?'在“已安装扩展”中启用、停用或卸载。':'';
      hint.hidden=!hint.textContent;
    }
    select.onchange=choose;choose();card.append(installButton,hint,planTarget);list.append(card);
  }
  if(!list.children.length)target.append(line('div','暂无其他在线扩展。领取插件或主题后，点击“刷新状态”。','empty'));
  else target.append(line('p','以下扩展适用于当前站点。请先核对权限，再选择仅安装或同时启用。','muted'),list);
 }catch(error){linked=false;q('market-state').textContent='暂不可用';target.append(line('p','市场连接尚未就绪：'+error.message,'muted'));}
}
function renderBinding(target){
 const marketUrl=safeMarketUrl(marketIdentity.marketUrl);if(marketUrl){const link=line('a','1. 打开中央站点关联页 ↗');link.href=new URL('/plugin-sites',marketUrl).href;link.target='_blank';link.rel='noopener noreferrer';target.append(link);}
 target.append(line('p','在中央账号中发起挑战并完成根域 TXT 证明，再把挑战粘贴到这里。以下机器资料不包含私钥。','muted'));
 const identity=inputField('机器公开资料',{id:'market-identity',textarea:true,value:JSON.stringify(marketIdentity,null,2),readOnly:true});target.append(identity.label,button('复制机器公开资料',async()=>{await navigator.clipboard.writeText(identity.input.value);status('已复制机器公开资料。');},'secondary'));
 const challenge=inputField('2. 中央返回的挑战 JSON',{id:'market-challenge',textarea:true,placeholder:'粘贴中央站点关联页生成的完整挑战'}),proofTarget=document.createElement('div');target.append(challenge.label,button('生成机器持钥证明',async()=>{let value;try{value=JSON.parse(challenge.input.value);}catch{throw Error('中央挑战须为完整 JSON。');}const result=await api('/market/challenge-proof',{challenge:value}),proof=inputField('机器签名证明（复制回中央关联页）',{id:'market-proof',textarea:true,value:JSON.stringify(result.proof,null,2),readOnly:true});proofTarget.replaceChildren(proof.label,button('复制签名证明',async()=>{await navigator.clipboard.writeText(proof.input.value);status('已复制签名证明，请回中央完成验证。');},'secondary'));}),proofTarget);
 const binding=document.createElement('div');binding.className='market-controls';const site=inputField('3. 中央验证返回的站点 ID',{id:'market-site-id',placeholder:'site_…'});binding.append(site.label,button('验证并关联当前实例',async()=>{if(!site.input.value.trim())throw Error('请填写中央验证后的站点 ID。');await api('/market/bind',{siteId:site.input.value.trim()});await refresh();status('已关联当前实例，可以一键安装中转站。');}));target.append(binding);
}
async function installMarket(planId,plan,grants,activate){
 try{const result=await api('/market/installations',{planId,grants,expectedRevision:plan.stateVersion,activate});await refresh();announce();const current=state.installations.find(item=>item.pluginId===plan.pluginId);if(current?.state==='ENABLED'&&!current.effectiveState)status('已安装并启用 '+(current.manifest?.title||plan.pluginId));else status('安装已完成，扩展保持停用。'+(result.activation?.message||''),activate);}
 catch(error){await refresh();announce();const current=state.installations.find(item=>item.pluginId===plan.pluginId);status((current?'当前已安装版本 '+current.manifest?.version+'，状态 '+(stateNames[current.effectiveState||current.state]||'需核对')+'。':'')+error.message,true);}
}
q('preview-slot').onchange=renderPreview;q('reload').onclick=async()=>{q('reload').disabled=true;try{await refresh();status('站点状态已刷新。');}catch(error){status(error.message,true);}finally{q('reload').disabled=false;}};
q('rescue').onclick=rescue;
// Approval and entitlement remain on this site. A verification file only fills
// the form. The kernel validates both signatures before it shows a plan.
let manualEpoch=0,manualRevision=0,manualRunning=false;
const packetInput=q('verification-file');
function resetPlan(){
 manualEpoch++;planInput=null;manualPlanId=null;manualRevision=0;
 q('install').hidden=true;q('plan-result').replaceChildren();
}
for(const id of ['bundle','approval','entitlement'])q(id).addEventListener('input',()=>{
 resetPlan();
 if(id!=='bundle'&&packetInput)packetInput.value='';
});
if(packetInput)packetInput.onchange=async()=>{
 resetPlan();
 const file=packetInput.files[0],generation=manualEpoch;
 q('approval').value='';q('entitlement').value='';
 if(!file)return;
 try{
  if(file.size>256*1024)throw Error();
  const data=JSON.parse(await file.text());
  if(generation!==manualEpoch)return;
  const signed=value=>typeof value==='string'&&value.length<=65536&&/^[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+$/.test(value);
  if(!signed(data.approval)||!signed(data.entitlement))throw Error();
  q('approval').value=data.approval;q('entitlement').value=data.entitlement;
  status('已读取校验文件。选择配套的安装包后，请检查安装计划。');
 }catch{
  if(generation!==manualEpoch)return;
  packetInput.value='';
  status('请选择从“我的扩展”保存的发布证明与授权 JSON 文件。',true);
 }
};
q('plan').onclick=async()=>{
 if(manualRunning)return;
 q('plan').disabled=true;resetPlan();
 const generation=manualEpoch;
 try{
  const file=q('bundle').files[0];
  if(!file)throw Error('请选择安装包。');
  if(file.size>12*1024*1024)throw Error('安装包不能超过 12 MiB。');
  const approval=q('approval').value.trim(),entitlement=q('entitlement').value.trim();
  if(!approval||!entitlement)throw Error('请导入校验文件，或填写发布证明和根域权益。');
  const bytes=new Uint8Array(await file.arrayBuffer());
  if(generation!==manualEpoch)return;
  let binary='';
  for(let i=0;i<bytes.length;i+=8192)binary+=String.fromCharCode(...bytes.subarray(i,i+8192));
  const input={bundleBase64:btoa(binary),approval,entitlement,grants:[]};
  const plan=await api('/installation-plans',input);
  if(generation!==manualEpoch)return;
  const current=state.installations.find(item=>item.pluginId===plan.pluginId);
  if(plan.stateVersion!==(current?.revision||0))throw Error('安装状态已变化，请刷新状态并重新检查。');
  planInput=input;manualPlanId=plan.pluginId;manualRevision=plan.stateVersion;
  const preview=showPlan(q('plan-result'),plan,grants=>input.grants=grants);
  const label=!current?'按所选权限安装':current.releaseId===plan.releaseId?'更新离线授权和权限':'导入新版本并保留备份';
  if(current?.entitlementMode==='site')preview.append(line('p','该扩展由站点网关自动续期。改为离线授权后需手动更新，建议继续使用市场安装。','error'));
  if(current?.state==='ENABLED')preview.append(line('p','更新已启用的扩展会立即使用新配置。'));
  q('install').textContent=label;q('install').hidden=false;
  status('签名、权益与兼容性检查已通过，请核对权限后确认。');
 }catch(error){if(generation===manualEpoch){resetPlan();status(error.message,true);}}
 finally{q('plan').disabled=false;}
};
q('install').onclick=async()=>{
 if(manualRunning)return;
 const input=planInput,id=manualPlanId,revision=manualRevision,generation=manualEpoch;
 if(!input||!id){status('请先检查安装计划。',true);return;}
 if(id==='com.kuocai.domain-summary'&&!input.grants.includes('cdn.domain.read')){
  status('域名概览需要域名读取权限，请勾选后再确认。',true);return;
 }
 const current=state.installations.find(it=>it.pluginId===id);
 if(revision!==(current?.revision||0)){resetPlan();status('安装状态已变化，请刷新并重新检查。',true);return;}
 if(current?.entitlementMode==='site'&&!window.confirm('确认改为离线管理？该扩展将停止自动续期，需在离线授权到期前重新导入。'))return;
 const path=current?'/installations/'+encodeURIComponent(id)+'/upgrade':'/installations';
 manualRunning=true;q('install').disabled=true;q('plan').disabled=true;
 try{
  await api(path,{...input,expectedRevision:revision});
  if(generation===manualEpoch){
   resetPlan();q('bundle').value='';q('approval').value='';q('entitlement').value='';
   if(packetInput)packetInput.value='';
  }
  announce();
  try{await refresh();}catch{status('操作已完成，请刷新状态确认结果。',true);return;}
  status(current?'已更新离线授权并保留恢复备份。':'已安装扩展，默认停用。请在已安装扩展中启用。');
 }catch(error){status(error.message,true);}
 finally{q('plan').disabled=false;q('install').disabled=false;manualRunning=false;}
};
refresh().catch(error=>{q('connection').textContent='连接未就绪';status(error.message,true);});
