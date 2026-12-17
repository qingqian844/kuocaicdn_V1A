import {isIP} from 'node:net'
import {valid,object,allowedKinds} from './core.mjs'

export function checkConfig(config) {
  valid(config.mode==='simulation','此版本只提供模拟结算')
  valid(['open-source','professional','channel'].includes(config.edition))
  valid(typeof config.site==='string' && /^[a-z0-9.-]{1,253}$/.test(config.site))
  valid(typeof config.build==='string' && /^[K0-9.]{3,24}$/.test(config.build))
  valid(Number.isInteger(config.port) && config.port>=1024 && config.port<=65535)
  valid(typeof config.master==='string' && typeof config.bridge==='string' && config.master!==config.bridge &&
    [config.master,config.bridge].every(v=>/^[A-Za-z0-9_-]{43}$/.test(v) && Buffer.from(v,'base64url').length===32))
  valid(Array.isArray(config.targets) && config.targets.length<=64)
  const names=new Set()
  for(const item of config.targets) {
    valid(object(item) && typeof item.id==='string' && /^[a-zA-Z][\w-]{0,39}$/.test(item.id) && !names.has(item.id))
    names.add(item.id)
    valid(typeof item.protocol==='string' && Object.hasOwn(allowedKinds,item.protocol) && ['direct','relay'].includes(item.scope))
    valid(config.edition!=='channel'||item.scope==='relay','渠道版仅允许配置已授权的上级中转')
    valid(typeof item.base==='string' && item.base.length<380)
    valid(URL.canParse(item.base),'请填写合法的 HTTPS 基础地址')
    const u=new URL(item.base)
    valid(u.protocol==='https:' && !u.username && !u.password && !u.search && !u.hash && u.hostname!==config.site &&
      !isIP(u.hostname) && /^[a-z0-9][a-z0-9.-]*\.[a-z]{2,63}$/.test(u.hostname) && !/[.](?:internal|local|localhost|lan)$/.test(u.hostname) &&
      !u.hostname.includes('..') && /^(?:\/[\w.~-]+)*$/.test(u.pathname==='/'?'':u.pathname) &&
      item.base===u.origin+(u.pathname==='/'?'':u.pathname),'请提供标准 HTTPS 上游路径，结尾不要带斜线')
    if(config.edition==='channel') valid(!/(?:^|\.)(?:openai\.com|anthropic\.com|googleapis\.com|deepseek\.com)$/i.test(u.hostname),'渠道版不能配置厂商直连')
  }
  return config
}
