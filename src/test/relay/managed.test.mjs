import {test} from 'node:test'
import assert from 'node:assert/strict'
import {join} from 'node:path'
import {mkdtempSync,rmSync,readFileSync,writeFileSync,unlinkSync,chmodSync,statSync,realpathSync} from 'node:fs'
import {once} from 'node:events'
import {fileURLToPath} from 'node:url'
import {createInterface} from 'node:readline'
import {tmpdir} from 'node:os'
import {spawn} from 'node:child_process'
import {Store} from '../../main/resources/kuocai-relay-worker/app/store.mjs'
import {change,view} from '../../main/resources/kuocai-relay-worker/app/management.mjs'
import {randomKey} from '../../main/resources/kuocai-relay-worker/app/core.mjs'
import {actors,makeModel,makeChannel,makeConfig} from './fixtures/relay.mjs'
const site='cdn.example.org'
const target={action:'target.add',id:'one',protocol:'openai',scope:'relay',base:'https://api.example.org/v1'}
function prepare(managed=true,edition='open-source'){
  const cfg={...makeConfig(),site,build:'K3.0.1',edition,managed,targets:[]}
  return new Store(':memory:',cfg)
}
function check(db,actor=actors.admin){return p=>change(db,actor,p)}
test('only the managed runtime permits administrators to record endpoints',()=>{
 const db=prepare(false)
 try{assert.throws(()=>check(db)(target),{code:'target_locked'})}finally{db.close()}
 const managed=prepare()
 try{
  assert.throws(()=>check(managed,actors.user)(target),{code:'admin_required'})
  assert.equal(view(managed,actors.user).manageTargets,undefined)
  assert.equal(view(managed,actors.user).targets,undefined)
  check(managed)(target)
  assert.equal(view(managed,actors.admin).targets[0].base,target.base)
  assert.equal(view(managed,actors.admin).audit[0].event,'target.add')
 }finally{managed.close()}
})
test('malformed endpoints, copied identities and credential fields never enter the registry',()=>{
 const db=prepare(),write=check(db)
 try{
  for(const value of ['http://api.example.org','https://localhost','https://127.0.0.1','https://models.local','https://'+site,
    'not a URL','https://api.example.org/',target.base+'?key=fake','https://user:fake@example.org','https://api.example.org#x'])
    assert.throws(()=>write({...target,base:value}),{status:400})
  for(const data of [{protocol:['openai']},{secret:'fake'},{scope:'other'},{id:'123'},{actor:'7'},{owner:'6'},{balance:0}]){
    assert.throws(()=>write({...target,...data}),{status:400})
  }
  assert.equal(db.config.targets.length,0);assert.equal(db.all('select * from managed_targets').length,0)
 }finally{db.close()}
})
test('a channel cannot change its key destination or lose a bound endpoint',()=>{
 const db=prepare(),write=check(db)
 try{
  write(target)
  const alt={...target,id:'two',base:'https://api2.example.org/v1'}
  assert.throws(()=>write({...alt,base:target.base}),{code:'target_conflict'})
  assert.throws(()=>write({...target,base:alt.base}),{code:'target_conflict'})
  write(alt);write(makeModel())
  const row=makeChannel('one',{'kc-chat':'demo'})
  const {id}=write(row)
  const item=view(db,actors.admin).channels[0]
  assert.throws(()=>write({...row,id,target:'two',updated:item.updated,secret:''}),{status:400})
  const drop={action:'target.remove',protocol:target.protocol,id:target.id,base:target.base}
  assert.throws(()=>write(drop),{code:'target_in_use'})
  assert.throws(()=>write({...drop,id:alt.id}),{code:'target_changed'})
  write({...drop,id:alt.id,base:alt.base})
  assert.equal(db.config.targets.length,1)
  assert.equal(view(db,actors.admin).channels[0].ready,true)
  assert(!JSON.stringify(view(db,actors.admin)).includes(row.secret))
 }finally{db.close()}
})
test('channel distribution only accepts compatible upstream relays',()=>{
 const db=prepare(true,'channel'),write=check(db)
 try{
  assert.throws(()=>write({...target,scope:'direct'}),{status:400})
  assert.throws(()=>write({...target,base:'https://api.openai.com/v1'}),{status:400})
  assert.equal(write(target).id,target.id)
 }finally{db.close()}
})
const startup=fileURLToPath(new URL('../../main/resources/kuocai-relay-worker/managed.mjs',import.meta.url))
const start=async dir=>{
 const child=spawn(process.execPath,['--no-warnings',startup],{cwd:dir,env:{},stdio:['pipe','pipe','pipe']})
 const exit=once(child,'exit')
 const bridge=randomKey(),props={site,edition:'open-source',profile:'open-source',build:'K3.0.1',bridge}
 const line=once(createInterface({input:child.stdout}),'line')
 child.stdin.write(JSON.stringify(props)+'\n')
 const [msg]=await line
 const host='http://127.0.0.1:'+msg.split(' ')[1]
 const headers={'X-KC-Bridge':bridge,'X-KC-Site':site,'X-KC-Edition':props.edition,'X-KC-Build':props.build}
 return {host,msg,headers,stop:async()=>{child.stdin.end();return (await exit)[0]}}
}
test('managed worker requires the live parent and a fresh bridge at each start',async()=>{
 const dir=mkdtempSync(join(realpathSync(tmpdir()),'relay-private-'))
 try{
  const a=await start(dir)
  try{
   assert.match(a.msg,/^READY [0-9]+$/)
   assert.equal((await fetch(a.host+'/internal/ready')).status,403)
   assert.equal(await (await fetch(a.host+'/internal/ready',{headers:a.headers})).text(),'ready')
  }finally{assert.equal(await a.stop(),0)}
  const key=readFileSync(join(dir,'master.key'),'utf8')
  const b=await start(dir)
  try{
   assert.notEqual(b.headers['X-KC-Bridge'],a.headers['X-KC-Bridge'])
   assert.equal((await fetch(b.host+'/internal/ready',{headers:a.headers})).status,403)
   assert.equal((await fetch(b.host+'/internal/ready',{headers:b.headers})).status,200)
   assert.equal(statSync(join(dir,'master.key')).mode&0o777,0o600)
   assert.equal(readFileSync(join(dir,'master.key'),'utf8'),key)
  }finally{assert.equal(await b.stop(),0)}
 }finally{rmSync(dir,{force:true,recursive:true})}
})
test('missing master key, foreign master and world-readable data fail closed',async()=>{
 const dir=mkdtempSync(join(realpathSync(tmpdir()),'relay-key-'))
 try{
  const a=await start(dir);assert.equal(await a.stop(),0)
  const key=join(dir,'master.key')
  unlinkSync(key)
  const absent=await start(dir)
  assert.equal(absent.msg,'ERROR KEY_MISSING');assert.equal(await absent.stop(),1)
  writeFileSync(key,randomKey(),{mode:0o600})
  const b=await start(dir)
  assert.equal(b.msg,'ERROR DATA');assert.equal(await b.stop(),1)
  chmodSync(key,0o644)
  const c=await start(dir)
  assert.equal(c.msg,'ERROR DATA');assert.equal(await c.stop(),1)
 }finally{rmSync(dir,{force:true,recursive:true})}
})
