import {checkConfig} from './settings.mjs'
import {DatabaseSync} from 'node:sqlite'
import {requireOk,valid,id,sign,safeMatch,protect,reveal,dayKey,available,yuan,maxMicro,getBearer} from './core.mjs'

const SCHEMA=`
CREATE TABLE IF NOT EXISTS identity (
  slot INTEGER PRIMARY KEY CHECK(slot=1), site TEXT, masterTag TEXT, schemaVer INTEGER
) STRICT;
CREATE TABLE IF NOT EXISTS managed_targets (
  id TEXT PRIMARY KEY, protocol TEXT NOT NULL, scope TEXT NOT NULL, base TEXT NOT NULL, UNIQUE(protocol,base)
) STRICT;
CREATE TABLE IF NOT EXISTS models (
  name TEXT PRIMARY KEY, type TEXT NOT NULL, inputRate INTEGER NOT NULL, outputRate INTEGER NOT NULL,
  unitRate INTEGER NOT NULL, maxOutput INTEGER NOT NULL, active INTEGER NOT NULL, updated INTEGER NOT NULL
) STRICT;
CREATE TABLE IF NOT EXISTS model_profiles (
  name TEXT PRIMARY KEY REFERENCES models(name) ON DELETE CASCADE, details TEXT NOT NULL
) STRICT;
CREATE TABLE IF NOT EXISTS channels (
  id TEXT PRIMARY KEY, label TEXT NOT NULL, target TEXT NOT NULL, binding TEXT NOT NULL,
  sealed TEXT NOT NULL, priority INTEGER NOT NULL, weight INTEGER NOT NULL, concurrency INTEGER NOT NULL,
  mapping TEXT NOT NULL, active INTEGER NOT NULL, updated INTEGER NOT NULL,
  failures INTEGER NOT NULL DEFAULT 0, cooldown INTEGER NOT NULL DEFAULT 0
) STRICT;
CREATE TABLE IF NOT EXISTS tokens (
  id TEXT PRIMARY KEY, owner TEXT NOT NULL, label TEXT NOT NULL, tag TEXT UNIQUE NOT NULL, hint TEXT NOT NULL,
  models TEXT NOT NULL, cap INTEGER, rpm INTEGER NOT NULL, expires INTEGER, active INTEGER NOT NULL, revoked INTEGER,
  created INTEGER NOT NULL, lastUsed INTEGER
) STRICT;
CREATE INDEX IF NOT EXISTS token_owner ON tokens(owner,created DESC);
CREATE TABLE IF NOT EXISTS budgets (owner TEXT PRIMARY KEY, daily INTEGER, updated INTEGER NOT NULL) STRICT;
CREATE TABLE IF NOT EXISTS runs (
  id TEXT PRIMARY KEY, owner TEXT NOT NULL, token TEXT NOT NULL REFERENCES tokens(id), model TEXT NOT NULL,
  route TEXT NOT NULL, day TEXT NOT NULL, started INTEGER NOT NULL, finished INTEGER, channel TEXT, attempts INTEGER NOT NULL DEFAULT 0,
  status TEXT NOT NULL CHECK(status IN ('held','done','failed','cancelled','expired')),
  held INTEGER NOT NULL CHECK(held>=0), cost INTEGER NOT NULL DEFAULT 0 CHECK(cost>=0),
  input INTEGER NOT NULL DEFAULT 0, output INTEGER NOT NULL DEFAULT 0, units INTEGER NOT NULL DEFAULT 0,
  mode TEXT, firstMs INTEGER, code TEXT, idem TEXT, fingerprint TEXT, UNIQUE(token,idem)
) STRICT;
CREATE INDEX IF NOT EXISTS run_owner ON runs(owner,started DESC);
CREATE INDEX IF NOT EXISTS run_token ON runs(token,started DESC);
CREATE INDEX IF NOT EXISTS run_open ON runs(status,started);
CREATE INDEX IF NOT EXISTS run_day ON runs(owner,day);
CREATE INDEX IF NOT EXISTS run_channel_day ON runs(channel,day);
CREATE INDEX IF NOT EXISTS run_drawing ON runs(owner,started DESC)
  WHERE route IN ('/mj/submit/imagine','/mj/submit/change');
CREATE TABLE IF NOT EXISTS jobs (
  id TEXT PRIMARY KEY REFERENCES runs(id), channel TEXT NOT NULL REFERENCES channels(id), upstream TEXT NOT NULL,
  action TEXT NOT NULL, state TEXT NOT NULL, progress INTEGER NOT NULL DEFAULT 0, next INTEGER NOT NULL,
  expiry INTEGER NOT NULL, url TEXT, updated INTEGER NOT NULL, UNIQUE(channel,upstream)
) STRICT;
CREATE INDEX IF NOT EXISTS job_due ON jobs(next,expiry);
CREATE TABLE IF NOT EXISTS audit (
  no INTEGER PRIMARY KEY, actor TEXT NOT NULL, event TEXT NOT NULL, subject TEXT NOT NULL, time INTEGER NOT NULL
) STRICT;
`
const sumSql=`coalesce(sum(cost),0) AS spent,coalesce(sum(held),0) AS reserved,
  count(*) AS calls,coalesce(sum(input+output),0) AS tokens,coalesce(sum(units),0) AS pieces`
// The immutable owner/token/day of each request defines exactly three buckets.
// SQLite updates the counters inside the same statement as the authoritative
// entry. Failed statements and transactions roll back both sets of changes.
const COUNTERS=`
CREATE TABLE IF NOT EXISTS totals (
  scope TEXT NOT NULL, subject TEXT NOT NULL, period TEXT NOT NULL,
  spent INTEGER NOT NULL CHECK(spent>=0), reserved INTEGER NOT NULL CHECK(reserved>=0),
  calls INTEGER NOT NULL CHECK(calls>=0), tokens INTEGER NOT NULL CHECK(tokens>=0),
  pieces INTEGER NOT NULL CHECK(pieces>=0), PRIMARY KEY(scope,subject,period)
) STRICT, WITHOUT ROWID;
CREATE TRIGGER IF NOT EXISTS record_hold AFTER INSERT ON runs BEGIN
  INSERT INTO totals VALUES
    ('user',new.owner,'',new.cost,new.held,1,new.input+new.output,new.units),
    ('user',new.owner,new.day,new.cost,new.held,1,new.input+new.output,new.units),
    ('token',new.token,'',new.cost,new.held,1,new.input+new.output,new.units)
  ON CONFLICT(scope,subject,period) DO UPDATE SET
    spent=spent+excluded.spent, reserved=reserved+excluded.reserved, calls=calls+1,
    tokens=tokens+excluded.tokens, pieces=pieces+excluded.pieces;
END;
CREATE TRIGGER IF NOT EXISTS record_finish AFTER UPDATE OF cost,held,input,output,units ON runs BEGIN
  UPDATE totals SET spent=spent+(new.cost-old.cost),reserved=reserved+(new.held-old.held),
    tokens=tokens+(new.input-old.input)+(new.output-old.output),pieces=pieces+(new.units-old.units)
    WHERE (scope='user' AND subject=new.owner AND period IN ('',new.day))
      OR (scope='token' AND subject=new.token AND period='');
  SELECT CASE WHEN changes()<>3 THEN RAISE(ABORT,'inconsistent usage totals') END;
END;`
export class Store {
  constructor(file,config) {
    this.config=config
    this.db=new DatabaseSync(file,{enableForeignKeyConstraints:true,enableDoubleQuotedStringLiterals:false})
    this.db.exec('PRAGMA journal_mode=WAL; PRAGMA synchronous=FULL; PRAGMA busy_timeout=3000; PRAGMA trusted_schema=OFF;')
    this.db.exec(SCHEMA)
    const tag=sign(config.master,'site:'+config.site)
    this.run('INSERT OR IGNORE INTO identity VALUES(1,?,?,1)',config.site,tag)
    const expected=this.get('SELECT * FROM identity WHERE slot=1')
    if (expected.site!==config.site || !safeMatch(tag,expected.masterTag)||expected.schemaVer!==1) {
      this.db.close();throw Error('站点、加密配置或数据版本不匹配')
    }
    try {
      if(config.managed===true) {
        const targets=this.all('SELECT id,protocol,scope,base FROM managed_targets ORDER BY id')
        checkConfig({...config,targets})
        this.config={...config,targets}
      }
      this.tx(()=>{
        const current=this.get("SELECT 1 FROM sqlite_master WHERE type='table' AND name='totals'")
        this.db.exec(COUNTERS)
        if(!current)this.db.exec(`
          INSERT INTO totals SELECT 'user',owner,'',${sumSql} FROM runs GROUP BY owner;
          INSERT INTO totals SELECT 'user',owner,day,${sumSql} FROM runs GROUP BY owner,day;
          INSERT INTO totals SELECT 'token',token,'',${sumSql} FROM runs GROUP BY token;`)
      })
    } catch(e) {this.db.close();throw e}
  }
  get(sql,...p){return this.db.prepare(sql).get(...p)}
  all(sql,...p){return this.db.prepare(sql).all(...p)}
  run(sql,...p){return this.db.prepare(sql).run(...p)}
  close(){this.db.close()}
  tx(fn) {
    this.db.exec('BEGIN IMMEDIATE')
    try {
      const value=fn()
      if (value instanceof Promise) throw Error('事务中不允许等待异步调用')
      this.db.exec('COMMIT')
      return value
    } catch (e) {this.db.exec('ROLLBACK');throw e}
  }
  log(user,action,subject,now=Date.now()) {
    this.run('INSERT INTO audit(actor,event,subject,time) VALUES(?,?,?,?)',user,action,subject,now)
  }
  token(auth,now=Date.now()) {
    const token=this.get('SELECT * FROM tokens WHERE tag=?',sign(this.config.master,getBearer(auth)))
    requireOk(token && token.active && !token.revoked && (!token.expires || token.expires>now),401,'invalid_api_key','令牌无效或已过期')
    return token
  }
  actorToken(ctx,auth,now) {
    const t=this.token(auth,now)
    requireOk(ctx.actor===t.owner,403,'account_mismatch','令牌与账号不匹配')
    return t
  }
  counters(scope,subject,period) {
    return this.get('SELECT spent,reserved,calls,tokens,pieces FROM totals WHERE scope=? AND subject=? AND period=?',scope,subject,period)
      ??{spent:0,reserved:0,calls:0,tokens:0,pieces:0}
  }
  total(actor,day='') {return this.counters('user',actor,day)}
  tokenTotal(token) {return this.counters('token',token,'')}
  budget(actor) {return this.get('SELECT daily FROM budgets WHERE owner=?',actor)?.daily??null}
  wallet(ctx,now=Date.now()) {
    const all=this.total(ctx.actor),today=this.total(ctx.actor,dayKey(now)),budget=this.budget(ctx.actor)
    const left=available(ctx.balance,all.spent,all.reserved)
    const room=budget===null?left:BigInt(Math.max(0,budget-today.spent-today.reserved))
    return {mode:'simulation',balance:ctx.balance,available:yuan(left),usable:yuan(room<left?room:left),spent:yuan(all.spent),
      held:yuan(all.reserved),daily:budget===null?null:yuan(budget),today:yuan(today.spent),todayHeld:yuan(today.reserved),
      calls:today.calls,tokenCount:today.tokens,pieces:today.pieces}
  }
  hold(ctx,auth,model,route,charge,idem,fingerprint,now=Date.now()) {
    return this.tx(()=>{
      const t=this.actorToken(ctx,auth,now)
      requireOk(JSON.parse(t.models).includes(model.name),403,'model_denied','当前令牌未开放该模型')
      if (idem!==null) {
        valid(typeof idem==='string' && /^[\w.:-]{1,96}$/.test(idem),'请求标识无效')
        idem=sign(this.config.master,'request:'+t.id+':'+idem)
        const duplicate=this.get('SELECT id,fingerprint,status FROM runs WHERE token=? AND idem=?',t.id,idem)
        if(duplicate) {
          requireOk(duplicate.fingerprint===fingerprint,409,'idempotency_conflict','同一请求标识已用于不同内容')
          const job=this.get('SELECT id FROM jobs WHERE id=?',duplicate.id)
          requireOk(job,409,'request_already_seen','已受理此请求，请在用量记录中查看状态')
          return {id:duplicate.id,replay:true}
        }
      }
      requireOk(ctx.balance!==null,403,'account_unavailable','原站账户不可用')
      const day=dayKey(now)
      const all=this.total(t.owner)
      const daily=this.total(t.owner,day)
      const key=this.tokenTotal(t.id)
      const budget=this.budget(t.owner)
      requireOk(available(ctx.balance,all.spent,all.reserved)>=BigInt(charge) && charge<=maxMicro-all.spent-all.reserved,402,'balance_limit','模拟可用余额不足')
      requireOk(budget===null || charge<=budget-daily.spent-daily.reserved,402,'daily_limit','超出今日模拟预算')
      requireOk(t.cap===null || charge<=t.cap-key.spent-key.reserved,402,'token_limit','令牌模拟额度不足')
      const burst=this.get('SELECT count(*) AS n FROM runs WHERE token=? AND started>?',t.id,now-60000)
      const actor=this.get('SELECT count(*) AS n FROM runs WHERE owner=? AND started>?',t.owner,now-60000)
      requireOk(burst.n<t.rpm && actor.n<120,429,'rate_limited','请求过快，请稍后重试',60)
      const pending=this.get("SELECT count(*) AS n FROM runs WHERE owner=? AND status='held'",t.owner)
      requireOk(pending.n<12,429,'too_many_pending','存在过多处理中的任务',5)
      const rid=id('r')
      this.run(`INSERT INTO runs(id,owner,token,model,route,day,started,status,held,idem,fingerprint)
        VALUES(?,?,?,?,?,?,?,'held',?,?,?)`,rid,t.owner,t.id,model.name,route,day,now,charge,idem,fingerprint)
      this.run('UPDATE tokens SET lastUsed=? WHERE id=?',now,t.id)
      return {id:rid,replay:false,held:charge,token:t.id}
    })
  }
  assign(rid,channel) {
    this.run("UPDATE runs SET channel=?,attempts=attempts+1 WHERE id=? AND status='held'",channel,rid)
  }
  // A conditional transition consumes a reservation once, including on cancel/poll races.
  finish(rid,status,details={},now=Date.now()) {
    const cost=details.cost??0
    valid(Number.isSafeInteger(cost) && cost>=0 && (status==='done'||!cost))
    const done=this.run(`UPDATE runs SET status=?,finished=?,held=0,cost=min(held,?),input=?,output=?,units=?,
      mode=CASE WHEN held<? THEN 'capped' ELSE ? END,firstMs=?,code=? WHERE id=? AND status='held'`,
      status,now,cost,details.input??0,details.output??0,details.units??0,cost,details.mode??null,details.firstMs??null,details.code??null,rid)
    return done.changes===1
  }
  addJob(rid,channel,upstream,action,now=Date.now()) {
    return this.tx(()=>{
      const prev=this.get('SELECT id FROM jobs WHERE channel=? AND upstream=?',channel,upstream)
      requireOk(!prev,409,'duplicate_task','上游返回重复任务，已释放本次额度')
      this.run(`INSERT INTO jobs(id,channel,upstream,action,state,next,expiry,updated)
        VALUES(?,?,?,?,'SUBMITTED',?,?,?)`,rid,channel,upstream,action,now,now+3600000,now)
      return rid
    })
  }
  settleJob(rid,state,url=null,code=null,now=Date.now()) {
    return this.tx(()=>{
      const row=this.get('SELECT held FROM runs r INNER JOIN jobs j ON r.id=j.id WHERE r.id=? AND r.status=?',rid,'held')
      if (!row) return false
      const success=state==='SUCCESS'
      const status=success?'done':state==='CANCELLED'?'cancelled':state==='EXPIRED'?'expired':'failed'
      if (!this.finish(rid,status,success?{units:1,mode:'unit',cost:row.held}:{code},now)) return false
      this.run('UPDATE jobs SET state=?,progress=CASE WHEN ? THEN 100 ELSE progress END,url=?,updated=? WHERE id=?',
        state,Number(success),url?protect(this.config.master,'result:'+rid,url):null,now,rid)
      return true
    })
  }
  job(rid,actor,token=null) {
    const data=this.get(`SELECT j.*,r.owner,r.model,r.token,r.started,r.status,r.cost,r.held,r.code FROM jobs j
      JOIN runs r ON j.id=r.id WHERE j.id=? AND r.owner=?`,rid,actor)
    requireOk(data && (!token||data.token===token),404,'unknown_task','找不到该任务')
    return data
  }
  showJob(j) {
    return {id:j.id,model:j.model,action:j.action,status:j.state,progress:j.progress+'%',submitTime:j.started,updated:j.updated,
      imageUrl:j.url?reveal(this.config.master,'result:'+j.id,j.url):null,cost:yuan(j.cost),held:yuan(j.held),reason:j.code}
  }
  expire(now=Date.now()) {
    // Recovery survives restarts. Never replay requests of uncertain outcome.
    for (const row of this.all(`SELECT j.id FROM jobs j INNER JOIN runs r ON r.id=j.id WHERE r.status='held' AND j.expiry<=?`,now))
      this.settleJob(row.id,'EXPIRED',null,'job_timeout',now)
    this.run(`UPDATE runs SET held=0,status='expired',code='request_interrupted',finished=?
      WHERE status='held' AND started<? AND NOT EXISTS(SELECT 1 FROM jobs j WHERE j.id=runs.id)`,now,now-300000)
    this.run('UPDATE jobs SET url=NULL WHERE url IS NOT NULL AND updated<?',now-7*86400000)
  }
}
