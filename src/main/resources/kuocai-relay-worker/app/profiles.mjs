import {object,valid,int,text,requireOk,name} from './core.mjs'
import {capabilityKeys,sceneKeys,byPiece} from '../public/model-spec.js'

// Keep merchandising separate from routing, private credentials and prices.
// Only this explicit set of optional, plain-text fields may reach site users.
const limits={title:64,vendor:48,family:48,version:36,summary:180,description:900,language:80,
  license:140,filing:140,notice:260}
const allowed=new Set([...Object.keys(limits),'context','maxInput','capabilities','recommendations'])
function plain(s,n){
  const value=text(s,n)
  valid(!/[<>\u202a-\u202e\u2066-\u2069]/u.test(value)&&!/sk-kc-|-----BEGIN .*KEY-----/i.test(value),'展示资料仅接受普通文本，请勿填写凭据或标签')
  return value
}
export function normalizeProfile(data,m){
  valid(object(data)&&Object.keys(data).every(k=>allowed.has(k)),'模型资料含未知字段')
  const out={}
  for(const [key,n] of Object.entries(limits)){
    const s=data[key]
    if(s==null||s==='')continue
    if(key==='description'){
      valid(typeof s==='string'&&s.length<=n,'详细说明最多 900 个字符')
      const lines=s.trim().split(/\r?\n/)
      valid(lines.length<=12,'详细说明最多 12 行')
      out[key]=lines.map(line=>line.trim()?plain(line,n):'').join('\n')
    }else out[key]=plain(s,n)
  }
  valid(!out.family||out.vendor&&out.version,'请同时填写模型系列、厂商和版本')
  for(const key of ['context','maxInput']){
    const v=data[key]
    if(v==null)continue
    valid(!byPiece(m),'绘图模型不使用文本长度参数')
    out[key]=int(v,1,100000000,'长度需为 1 至 100000000 的整数')
  }
  if(out.context){
    valid(!out.maxInput||out.maxInput<=out.context,'最大输入不能超过上下文长度')
    valid(m.maxOutput<=out.context,'本站最大输出不能超过上下文长度')
  }
  const keys=data.capabilities??[]
  valid(Array.isArray(keys)&&keys.length<=8&&keys.every(k=>typeof k==='string'&&capabilityKeys[m.type].includes(k)),
    '能力与模型接口不匹配')
  valid(!keys.includes('parallel')||keys.includes('tools'),'并行工具需要同时勾选函数调用')
  if(keys.length)out.capabilities=[...new Set(keys)]
  const rows=data.recommendations??{}
  valid(object(rows),'场景推荐格式错误')
  const rec={}
  for(const [id,reason] of Object.entries(rows)){
    valid(sceneKeys(m.type).includes(id),'该场景与模型类型不兼容')
    valid(id!=='vision'||keys.includes('vision'),'图文理解需要图片输入能力')
    rec[id]=plain(reason,112)
  }
  if(Object.keys(rec).length)out.recommendations=rec
  valid(Buffer.byteLength(JSON.stringify(out))<=6000,'公开资料总长度过长，请精简说明')
  return out
}
export function profileRows(db,models){
  if(!models.length)return []
  const profiles=new Map(db.all('SELECT name,details FROM model_profiles').map(x=>[x.name,x.details]))
  return models.map(m=>profiles.has(m.name)?{...m,profile:JSON.parse(profiles.get(m.name))}:m)
}
export function writeProfile(db,m,data){
  const details=normalizeProfile(data,m)
  if(details.family){
    // A version selector must never point to two indistinguishable entries.
    const duplicate=db.get(`SELECT 1 FROM model_profiles p JOIN models m ON p.name=m.name
      WHERE m.name<>? AND m.type=? AND json_extract(p.details,'$.vendor')=?
      AND json_extract(p.details,'$.family')=? AND json_extract(p.details,'$.version')=? LIMIT 1`,
      m.name,m.type,details.vendor,details.family,details.version)
    requireOk(!duplicate,409,'duplicate_version','同厂商和系列下已有相同版本，请核对版本名称')
  }
  if(!Object.keys(details).length)db.run('DELETE FROM model_profiles WHERE name=?',m.name)
  else db.run(`INSERT INTO model_profiles(name,details) VALUES(?,?)
    ON CONFLICT(name) DO UPDATE SET details=excluded.details`,m.name,JSON.stringify(details))
}
export function editProfile(db,p,now){
  const m=db.get('SELECT * FROM models WHERE name=?',name(p.name))
  requireOk(m&&m.updated===p.updated,409,'stale_model','模型已变更，请刷新后重新编辑')
  writeProfile(db,m,p.profile)
  db.run('UPDATE models SET updated=? WHERE name=?',Math.max(now,m.updated+1),m.name)
  return {id:m.name}
}
