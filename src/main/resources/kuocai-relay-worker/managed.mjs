// The parent launches this fixed, bundled entry point. No CLI options, external
// configuration file, inherited credentials, downloaded code or public listener.
import {randomBytes} from 'node:crypto'
import {existsSync,lstatSync,readFileSync,writeFileSync,realpathSync} from 'node:fs'
import {join} from 'node:path'

process.umask(0o077)
let stopping=false,service,db
const fail=code=>{process.stdout.write('ERROR '+code+'\n',()=>process.exit(1))}
async function stop(){
  if(stopping)return
  stopping=true
  const cutoff=setTimeout(()=>process.exit(1),5000)
  if(service){
    await new Promise(resolve=>{service.server.close(resolve);service.server.closeAllConnections()})
    await service.engine.idle()
  }
  if(db)db.close()
  clearTimeout(cutoff)
  process.exit(0)
}
function privatePath(path,dir=false){
  const st=lstatSync(path)
  if((dir?!st.isDirectory():!st.isFile()||st.nlink!==1)||st.mode&0o077||st.uid!==process.getuid())throw Error()
}
async function start(line){
  const [major,minor]=process.versions.node.split('.').map(Number)
  if(major<24||major===24&&minor<13||!process.getuid)return fail('NODE_VERSION')
  const {checkConfig}=await import('./app/settings.mjs')
  const {Store}=await import('./app/store.mjs')
  const {createService}=await import('./app/service.mjs')
  if(stopping)return
  const dir=process.cwd()
  if(process.argv.length!==2||realpathSync(dir)!==dir)throw Error()
  privatePath(dir,true)
  const file=join(dir,'usage.sqlite'),key=join(dir,'master.key')
  for(const suffix of ['','-wal','-shm','-journal'])if(existsSync(file+suffix))privatePath(file+suffix)
  if(!existsSync(key)){
    if(existsSync(file))return fail('KEY_MISSING')
    writeFileSync(key,randomBytes(32).toString('base64url'),{flag:'wx',mode:0o600,flush:true})
  }
  privatePath(key)
  const {site,edition,profile,build,bridge}=JSON.parse(line)
  const config=checkConfig({site,edition,profile,build,bridge,master:readFileSync(key,'utf8'),mode:'simulation',
    managed:true,targets:[],port:8096})
  db=new Store(file,config)
  service=createService(db)
  const {server}=service
  server.once('error',()=>fail('LISTENER'))
  server.listen({port:0,host:'127.0.0.1',exclusive:true},()=>{
    if(!stopping)process.stdout.write('READY '+server.address().port+'\n')
  })
}
let init='',started=false
process.stdin.setEncoding('utf8')
process.stdin.on('data',chunk=>{
  if(started||init.length+chunk.length>2048)return fail('PARENT')
  init+=chunk
  if(init.includes('\n')){
    if(init.indexOf('\n')!==init.length-1)return fail('PARENT')
    started=true
    start(init).catch(()=>fail('DATA'))
    init=''
  }
})
for(const signal of ['SIGINT','SIGTERM'])process.once(signal,stop)
process.stdin.once('end',stop)
process.stdin.once('error',stop)
process.stdout.once('error',stop)
setTimeout(()=>{if(!started)stop()},15000).unref()
