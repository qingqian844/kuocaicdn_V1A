import {validModelName} from '../public/model-spec.js'
import {randomBytes, createHash, createHmac, createCipheriv, createDecipheriv, timingSafeEqual} from 'node:crypto'

export class Failure extends Error {
  constructor(status, code, message, retry = 0) {
    super(message)
    Object.assign(this, {status, code, retry})
  }
}
export function requireOk(value, status, code, message, retry=0) {
  if (!value) throw new Failure(status, code, message, retry)
}
export const valid = (value, message='参数不完整或格式不正确') => requireOk(value,400,'invalid_request',message)
export const id = prefix => prefix+'_'+randomBytes(15).toString('base64url')
export const randomKey = () => randomBytes(32).toString('base64url')
export const digest = text => createHash('sha256').update(text).digest('hex')
export const safeMatch = (a,b) => typeof a === 'string' && typeof b === 'string' && a.length>0 &&
  timingSafeEqual(Buffer.from(digest(a),'hex'),Buffer.from(digest(b),'hex'))
export const sign = (key, value) => createHmac('sha256',key).update(value).digest('hex')
export function protect(master, context, text) {
  const iv=randomBytes(12)
  const cipher=createCipheriv('aes-256-gcm',Buffer.from(master,'base64url'),iv)
  cipher.setAAD(Buffer.from(context))
  const data=Buffer.concat([cipher.update(text,'utf8'),cipher.final()])
  return Buffer.concat([iv,cipher.getAuthTag(),data]).toString('base64url')
}
export function reveal(master, context, encrypted) {
  const raw=Buffer.from(encrypted,'base64url')
  const cipher=createDecipheriv('aes-256-gcm',Buffer.from(master,'base64url'),raw.subarray(0,12))
  cipher.setAAD(Buffer.from(context))
  cipher.setAuthTag(raw.subarray(12,28))
  return Buffer.concat([cipher.update(raw.subarray(28)),cipher.final()]).toString('utf8')
}
export const object = x => x!==null && typeof x==='object' && !Array.isArray(x)
export const int = (x,min,max,reason='整数范围不正确') => {
  valid(Number.isSafeInteger(x) && x>=min && x<=max,reason)
  return x
}
export const text = (v,limit=56) => {
  valid(typeof v==='string' && v.trim().length && v.length<=limit && !/[\u0000-\u001f\u007f]/u.test(v),'请输入长度合适的单行文本')
  return v.trim()
}
export const name = v => {
  valid(validModelName(v),'模型名称格式不正确')
  return v
}
export const flag = v => { valid(typeof v==='boolean','开关值无效');return Number(v) }
export function parseJSON(data) {
  let obj
  try {
    obj=JSON.parse(data,(k,v)=>{
      if (k==='__proto__'||k==='constructor'||k==='prototype') throw Error()
      return v
    })
  } catch { valid(false,'请求应为有效的 JSON') }
  valid(object(obj),'请求须为 JSON 对象')
  return obj
}
export const kinds=['chat','claude','vector','image','drawing']
export const allowedKinds={openai:['chat','vector','image'],anthropic:['claude'],mj:['drawing']}
export const dayKey = ms => new Date(ms+8*3600000).toISOString().slice(0,10)
export const maxMicro = 9_000_000_000_000_000
// All prices on the wire are decimal strings in yuan. SQLite stores integer millionths.
export function micros(s,allowSigned=false) {
  valid(typeof s==='string' && /^(?:0|[1-9]\d{0,13})(?:\.\d{1,6})?$/.test(allowSigned?s.replace(/^-/,''):s),'金额最多保留六位小数')
  const [whole,fraction='']=s.replace(/^-/,'').split('.')
  return (BigInt(whole)*1000000n+BigInt(fraction.padEnd(6,'0')))*(s.startsWith('-')?-1n:1n)
}
export function amount(v,max=1_000_000_000_000) {
  const value=micros(v)
  valid(value>=0n && value<=BigInt(max),'金额超出可用范围')
  return Number(value)
}
export function yuan(v) {
  let n=BigInt(v)
  const sign=n<0n?'-':''
  if(n<0n)n=-n
  return sign+(n/1000000n).toString()+'.'+(n%1000000n).toString().padStart(6,'0')
}
export function price(model, input=0,output=0,pieces=0) {
  const cost=(BigInt(input)*BigInt(model.inputRate)+BigInt(output)*BigInt(model.outputRate)+999999n)/1000000n+
     BigInt(pieces)*BigInt(model.unitRate)
  valid(cost>=0n && cost<=BigInt(maxMicro),'费用超过单次模拟上限')
  return Number(cost)
}
export function available(balance, spent, held) {
  if(balance===null) return 0n
  const v=micros(balance,true)-BigInt(spent)-BigInt(held)
  return v<0n ? 0n : v
}
export const getBearer = auth => {
  requireOk(typeof auth==='string' && /^Bearer sk-kc-[A-Za-z0-9_-]{43}$/.test(auth),401,'invalid_api_key','令牌无效或已过期')
  return auth.slice(7)
}
export const cleanUrl = value => {
  try {
    const u=new URL(value)
    if (typeof value==='string' && value.length<=4096 && u.protocol==='https:' && !u.username && !u.password && u.hostname.includes('.')) return u.href
  } catch {}
  return null
}
