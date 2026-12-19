import { createServer } from 'node:http';
import { createServer as createHttpsServer } from 'node:https';
import { randomBytes, scrypt, timingSafeEqual } from 'node:crypto';
import { mkdirSync, readFileSync, unlinkSync } from 'node:fs';
import { resolve } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { Readable } from 'node:stream';
import { pipeline } from 'node:stream/promises';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';

const env = process.env;
const bootstrap = process.argv[2] === 'bootstrap';
const managed = process.argv[2] === 'managed';
const dataDir = resolve(env.DISPATCH_DATA_DIR || fileURLToPath(new URL('./data/', import.meta.url)));
const direct = env.DISPATCH_DIRECT === 'true';
const bind = env.DISPATCH_BIND || '0.0.0.0';
const port = Number(env.DISPATCH_PORT || 14100);
const site = new URL(env.DISPATCH_ORIGIN || `http://${bind === '0.0.0.0' ? '127.0.0.1' : bind}:${port}`);
const bridge = new URL(env.DISPATCH_BRIDGE_URL || 'http://127.0.0.1:18766/lccmtr/');
const token = env.LCCMTR_BRIDGE_TOKEN || env.LCCUC_MTR_BRIDGE_TOKEN || '';
const local = ['127.0.0.1', 'localhost', '[::1]'];
const secure = site.protocol === 'https:';
const cert = env.DISPATCH_TLS_CERT;
const key = env.DISPATCH_TLS_KEY;
const cookie = secure ? '__Host-mtr_dispatch' : 'mtr_dispatch';
const sessionSeconds = 8 * 3600;
const defaultManagedUser = 'user';
const scryptAsync = promisify(scrypt);
const scryptOptions = { N: 32768, r: 8, p: 3, maxmem: 64 * 1024 * 1024 };
const dummy = { salt: randomBytes(16).toString('hex'), hash: '00'.repeat(64) };
const sessions = new Map();
const attempts = new Map();
let hashing = 0;

if (!bootstrap) {
  if (Boolean(cert) !== Boolean(key) || (cert && !secure)) throw new Error('TLS 证书、私钥和 HTTPS 源地址必须同时配置');
  if (!/^[A-Za-z0-9_-]{43,128}$/.test(token)) throw new Error('请设置 LCCMTR_BRIDGE_TOKEN');
  if (!['https:', 'http:'].includes(bridge.protocol) || (bridge.protocol === 'http:' && !local.includes(bridge.hostname))
      || !bridge.pathname.endsWith('/') || bridge.search || bridge.hash || bridge.username || bridge.password) {
    throw new Error('桥接地址须以 / 结尾，并通过本地连接或 HTTPS 访问');
  }
  if (!['http:', 'https:'].includes(site.protocol) || site.href !== `${site.origin}/`) {
    throw new Error('DISPATCH_ORIGIN 必须是完整的 HTTP 或 HTTPS 源地址');
  }
}

mkdirSync(dataDir, { recursive: true, mode: 0o700 });
const db = new DatabaseSync(resolve(dataDir, 'accounts.sqlite'));
db.exec(`PRAGMA busy_timeout = 5000;
  CREATE TABLE IF NOT EXISTS accounts (
    username TEXT PRIMARY KEY, hash TEXT NOT NULL, salt TEXT NOT NULL,
    role TEXT NOT NULL CHECK (role IN ('admin', 'viewer')),
    enabled INTEGER NOT NULL CHECK (enabled IN (0, 1)), epoch TEXT NOT NULL
  ) STRICT;`);
const find = db.prepare('SELECT * FROM accounts WHERE username = ?');
const list = db.prepare('SELECT username, role, enabled FROM accounts ORDER BY username');
const insert = db.prepare('INSERT INTO accounts VALUES (?, ?, ?, ?, 1, ?)');
const update = db.prepare('UPDATE accounts SET hash = ?, salt = ?, role = ?, enabled = ?, epoch = ? WHERE username = ?');
const admins = db.prepare("SELECT count(*) AS count FROM accounts WHERE role = 'admin' AND enabled = 1");
const remove = db.prepare('DELETE FROM accounts WHERE username = ?');

const fail = (status, message) => { throw Object.assign(new Error(message), { status }); };
const epoch = () => randomBytes(16).toString('hex');
function username(value) {
  if (typeof value !== 'string' || !/^[a-z0-9][a-z0-9_.-]{2,31}$/i.test(value)) fail(400, '账号须为 3–32 个字母、数字或 . _ -，并以字母或数字开头');
  return value.toLowerCase();
}
async function derive(password, salt) {
  if (hashing >= 4) fail(429, '请求繁忙，请稍后重试');
  hashing++;
  try { return await scryptAsync(password, salt, 64, scryptOptions); }
  finally { hashing--; }
}
async function newPassword(password) {
  if (typeof password !== 'string' || [...password].length < 10 || Buffer.byteLength(password) > 256) fail(400, '密码至少 10 个字符，最多 256 字节');
  const salt = randomBytes(16).toString('hex');
  return { salt, hash: (await derive(password, salt)).toString('hex') };
}
async function verify(password, account) {
  if (typeof password !== 'string' || Buffer.byteLength(password) > 256) fail(400, '密码格式无效');
  return timingSafeEqual(await derive(password, account.salt), Buffer.from(account.hash, 'hex'));
}
function transaction(work) {
  db.exec('BEGIN IMMEDIATE');
  try { work(); db.exec('COMMIT'); }
  catch (error) { db.exec('ROLLBACK'); throw error; }
}
function json(res, status, value) {
  res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8' }).end(JSON.stringify(value));
}
async function body(req, max = 4096) {
  if (req.headers['content-type']?.split(';')[0] !== 'application/json') fail(415, '请发送 JSON 请求');
  if (Number(req.headers['content-length']) > max) fail(413, '请求过大');
  let size = 0;
  const chunks = [];
  for await (const chunk of req.iterator({ destroyOnReturn: false })) {
    size += chunk.length;
    if (size > max) fail(413, '请求过大');
    chunks.push(chunk);
  }
  try {
    const data = JSON.parse(Buffer.concat(chunks).toString('utf8'));
    if (data && typeof data === 'object' && !Array.isArray(data)) return data;
  } catch { /* Handled as an invalid body below. */ }
  fail(400, '请求参数无效');
}
function sessionId(req) {
  return req.headers.cookie?.split(';').map(part => part.trim()).find(part => part.startsWith(`${cookie}=`))?.slice(cookie.length + 1);
}
function accountFor(req) {
  if (direct) return { username: 'tcp', role: 'admin', enabled: 1, epoch: 'direct' };
  const id = sessionId(req);
  const session = sessions.get(id);
  if (!session) return null;
  const account = find.get(session.username);
  if (session.expires > Date.now() && account?.enabled && account.epoch === session.epoch) return account;
  sessions.delete(id);
  return null;
}
function requireAccount(req, adminOnly = false) {
  const account = accountFor(req);
  if (!account) fail(401, '请先登录');
  if (adminOnly && account.role !== 'admin') fail(403, '需要管理员权限');
  return account;
}
function setCookie(res, value, seconds) {
  res.setHeader('Set-Cookie', `${cookie}=${value}; Path=/; HttpOnly; SameSite=Strict; Max-Age=${seconds}${secure ? '; Secure' : ''}`);
}
function signOut(req, res) {
  sessions.delete(sessionId(req));
  setCookie(res, '', 0);
  json(res, 200, { ok: true });
}
function limitLogin(key) {
  const now = Date.now();
  let attempt = attempts.get(key);
  if (!attempt && attempts.size >= 4096) fail(429, '登录繁忙，请稍后重试');
  if (!attempt || attempt.until <= now) {
    attempt = { count: 0, until: now + 60_000 };
    attempts.set(key, attempt);
  }
  if (++attempt.count > 8) fail(429, '登录尝试过多，请一分钟后重试');
}
async function login(req, res) {
  const data = await body(req);
  const name = username(data.username);
  limitLogin(name);
  const account = find.get(name);
  const valid = await verify(data.password, account || dummy);
  if (!valid || !account?.enabled || find.get(name)?.epoch !== account.epoch) fail(401, '账号或密码错误');
  attempts.delete(name);
  sessions.delete(sessionId(req));
  if (sessions.size >= 4096) sessions.delete(sessions.keys().next().value);
  const id = randomBytes(32).toString('base64url');
  sessions.set(id, { username: name, epoch: account.epoch, expires: Date.now() + sessionSeconds * 1000 });
  setCookie(res, id, sessionSeconds);
  json(res, 200, { username: name, role: account.role });
}
async function changePassword(req, res) {
  const data = await body(req);
  const account = requireAccount(req);
  if (!await verify(data.current, account)) fail(400, '当前密码错误');
  const password = await newPassword(data.password);
  transaction(() => {
    requireAccount(req);
    update.run(password.hash, password.salt, account.role, account.enabled, epoch(), account.username);
  });
  signOut(req, res);
}
async function manageAccount(req, res, action) {
  requireAccount(req, true);
  const data = await body(req);
  const name = username(data.username);
  if (action !== 'delete' && !['viewer', 'admin'].includes(data.role)) fail(400, '请选择有效角色');
  if (action === 'update' && typeof data.enabled !== 'boolean') fail(400, '请选择账号状态');
  const password = action === 'create' || (action === 'update' && data.password !== '' && data.password !== undefined)
    ? await newPassword(data.password) : null;
  transaction(() => {
    requireAccount(req, true);
    const current = find.get(name);
    if (action === 'create') {
      if (current) fail(409, '该账号已存在');
      insert.run(name, password.hash, password.salt, data.role, epoch());
      return;
    }
    if (!current) fail(404, '账号不存在');
    if (current.enabled && current.role === 'admin' && (action === 'delete' || data.role !== 'admin' || !data.enabled) && admins.get().count <= 1) {
      fail(409, '至少保留一个启用的管理员');
    }
    if (action === 'delete') remove.run(name);
    else if (password || current.role !== data.role || current.enabled !== Number(data.enabled)) {
      const credentials = password || current;
      update.run(credentials.hash, credentials.salt, data.role, Number(data.enabled), epoch(), name);
    }
  });
  json(res, 200, { ok: true });
}
const simulator = new Map([
  ['GET /api/tuning', ['tuning', true]], ['POST /api/tuning', ['tuning', true]],
  ['GET /api/dimensions', ['dimensions', false]], ['GET /api/lift', ['lift', true]],
  ['POST /api/map', ['map', false]], ['POST /api/trains', ['trains', false]],
  ['POST /api/stop-rule', ['stop-rule', true]], ['POST /api/lifts', ['lifts', true]],
  ['POST /api/dispatch', ['dispatch', true]], ['POST /api/shunt', ['shunt', true]],
  ['GET /api/timetable', ['timetable', false]], ['POST /api/timetable', ['timetable', true]], ['POST /api/route', ['route', true]], ['POST /api/lift', ['lift', true]],
]);
async function forward(req, res, endpoint, adminOnly) {
  requireAccount(req, adminOnly);
  const payload = req.method === 'POST' ? await body(req, endpoint === 'timetable' ? 524288 : endpoint === 'route' ? 262144 : 4096) : undefined;
  const account = requireAccount(req, adminOnly);
  if (endpoint === 'dispatch') payload.operator = account.username;
  const target = new URL(endpoint, bridge);
  if (endpoint === 'timetable' && req.method === 'GET') {
    const query = new URL(req.url, site).searchParams;
    for (const key of ['dimension', 'depot']) if (query.has(key)) target.searchParams.set(key, query.get(key));
  }
  let upstream;
  try {
    upstream = await fetch(target, {
      method: req.method, redirect: 'error', signal: AbortSignal.timeout(10000),
      headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
      body: payload && JSON.stringify(payload),
    });
  } catch { fail(502, 'Minecraft 调度桥接暂不可用，请刷新确认状态'); }
  if ([401, 403].includes(upstream.status) || !upstream.body || !upstream.headers.get('content-type')?.startsWith('application/json')) {
    await upstream.body?.cancel();
    fail(502, 'Minecraft 调度桥接响应无效，请检查配置');
  }
  res.writeHead(upstream.status, { 'Content-Type': 'application/json; charset=utf-8' });
  await pipeline(Readable.fromWeb(upstream.body), res);
}
const streams = new Map();
function streamTrains(req, res) {
  const dimension = new URL(req.url, site).searchParams.get('dimension');
  if (!dimension || !/^[a-z0-9_.-]+[/:][a-z0-9_./-]{1,120}$/.test(dimension)) fail(400, '请选择维度');
  const total = [...streams.values()].reduce((sum, channel) => sum + channel.size, 0);
  if (total >= 128 || (!streams.has(dimension) && streams.size >= 16)) fail(429, '实时连接已满');
  res.writeHead(200, { 'Content-Type': 'text/event-stream; charset=utf-8', 'X-Accel-Buffering': 'no' });
  res.write(': connected\n\n');
  const channel = streams.get(dimension) || new Set();
  const subscriber = { req, res };
  channel.add(subscriber);
  res.on('close', () => channel.delete(subscriber));
  if (streams.has(dimension)) return;
  streams.set(dimension, channel);
  async function update() {
    for (const client of channel) {
      if (accountFor(client.req)) continue;
      client.res.end('event: expired\ndata: {}\n\n');
      channel.delete(client);
    }
    if (!channel.size) { streams.delete(dimension); return; }
    let event;
    try {
      const result = await fetch(new URL('trains', bridge), {
        method: 'POST', redirect: 'error', signal: AbortSignal.timeout(5000),
        headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
        body: JSON.stringify({ dimension }),
      });
      if (!result.ok) { await result.body?.cancel(); throw new Error('bridge'); }
      const snapshot = await result.json();
      snapshot.sampledAt = Date.now();
      event = `data: ${JSON.stringify(snapshot)}\n\n`;
    } catch { event = 'event: offline\ndata: {}\n\n'; }
    for (const client of channel) {
      if (!accountFor(client.req)) {
        client.res.end('event: expired\ndata: {}\n\n');
        channel.delete(client);
      } else if (!client.res.writableNeedDrain) client.res.write(event);
    }
    setTimeout(runUpdate, 500).unref();
  }
  function runUpdate() {
    update().catch(error => {
      console.error(new Date().toISOString(), 'Train stream interrupted', error.message);
      streams.delete(dimension);
      // End the stream so EventSource reconnects and rechecks each account.
      for (const client of channel) client.res.end('event: offline\ndata: {}\n\n');
      channel.clear();
    });
  }
  runUpdate();
}

function localRequest(req) {
  if (!['127.0.0.1', '::1', '::ffff:127.0.0.1'].includes(req.socket.remoteAddress)) return false;
  if (secure !== Boolean(req.socket.encrypted)) return false;
  return local.some(host => {
    const url = new URL(`${site.protocol}//${host}:${req.socket.localPort}`);
    return req.headers.host === url.host && req.headers.origin === url.origin;
  });
}

async function handle(req, res, assets) {
  const path = req.url.split('?')[0];
  const key = `${req.method} ${path}`;
  // Direct TCP mode accepts requests from any browser origin and port mapping.
  if (req.method === 'GET' && assets.has(path)) {
    const account = accountFor(req);
    if (!direct && path === '/login' && account) return res.writeHead(303, { Location: '/' }).end();
    if (!direct && ['/', '/accounts', '/password'].includes(path) && !account) return res.writeHead(303, { Location: '/login' }).end();
    if (!direct && path === '/accounts' && account.role !== 'admin') return res.writeHead(303, { Location: '/' }).end();
    const [asset, type] = assets.get(path);
    return res.writeHead(200, { 'Content-Type': `${type}; charset=utf-8` }).end(asset);
  }
  if (key === 'POST /api/login') return direct ? json(res, 200, { ok: true }) : login(req, res);
  if (!path.startsWith('/api/')) fail(404, '页面不存在');
  const account = requireAccount(req);
  if (key === 'GET /api/trains/stream') return streamTrains(req, res);
  if (key === 'GET /api/session') return json(res, 200, { username: account.username, role: account.role });
  if (key === 'POST /api/logout') return signOut(req, res);
  if (key === 'POST /api/password') return changePassword(req, res);
  if (key === 'GET /api/accounts') {
    requireAccount(req, true);
    return json(res, 200, list.all());
  }
  const action = /^POST \/api\/accounts\/(create|update|delete)$/.exec(key)?.[1];
  if (action) return manageAccount(req, res, action);
  const endpoint = simulator.get(key);
  if (!endpoint) fail(404, '无此操作');
  return forward(req, res, ...endpoint);
}

async function createFirstAdmin(name, password) {
  const credentials = await newPassword(password);
  transaction(() => {
    if (db.prepare('SELECT 1 FROM accounts LIMIT 1').get()) throw new Error('已有账号，请使用网站账号管理');
    insert.run(name, credentials.hash, credentials.salt, 'admin', epoch());
  });
  console.log(`已创建首个管理员 ${name}`);
}

if (bootstrap) {
  try { await createFirstAdmin(username(process.argv[3]), env.DISPATCH_BOOTSTRAP_PASSWORD); }
  catch (error) { console.error(error.message); process.exitCode = 1; }
} else {
  if (managed && !db.prepare('SELECT 1 FROM accounts LIMIT 1').get()) {
    const passwordFile = env.DISPATCH_BOOTSTRAP_FILE;
    try {
      const password = env.DISPATCH_BOOTSTRAP_PASSWORD || (passwordFile && readFileSync(passwordFile, 'utf8').replace(/^\uFEFF/, '').replace(/\r?\n$/, ''));
      if (password) {
        await createFirstAdmin(username(env.DISPATCH_BOOTSTRAP_USER || defaultManagedUser), password);
        if (passwordFile && !env.DISPATCH_BOOTSTRAP_PASSWORD) {
          try { unlinkSync(passwordFile); }
          catch { console.error('首个管理员已创建，请手动删除一次性密码文件'); }
        }
      }
    } catch (error) { if (error.code !== 'ENOENT') console.error(`管理员初始化失败：${error.message}`); }
  }
  delete env.DISPATCH_BOOTSTRAP_PASSWORD;
  if (!admins.get().count) {
    if (!managed) throw new Error('请先执行 bootstrap 创建管理员');
    console.warn('尚无管理员。请在网站配置目录创建 bootstrap-password.txt 并重启服务。');
  }
  const assets = new Map([
    ['/', 'index.html', 'text/html'], ['/login', 'login.html', 'text/html'],
    ['/accounts', 'accounts.html', 'text/html'], ['/password', 'password.html', 'text/html'],
    ['/map.css', 'map.css', 'text/css'], ['/map.js', 'map.js', 'text/javascript'], ['/auth.js', 'auth.js', 'text/javascript'],
  ].map(([path, file, type]) => [path, [readFileSync(new URL(`./public/${file}`, import.meta.url)), type]]));
  const httpOptions = { requestTimeout: 15000, headersTimeout: 10000 };
  const handleRequest = (req, res) => {
    res.setHeader('Cache-Control', 'no-store');
    res.setHeader('X-Content-Type-Options', 'nosniff');
    res.setHeader('Referrer-Policy', 'no-referrer');
    res.setHeader('Content-Security-Policy', "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'");
    if (secure) res.setHeader('Strict-Transport-Security', 'max-age=31536000');
    handle(req, res, assets).catch(error => {
      if (res.destroyed) return;
      if (res.headersSent) { res.destroy(); return; }
      if (!error.status) console.error('Request failed', error.message);
      json(res, error.status || 500, { error: error.status ? error.message : '网站请求失败' });
    });
  };
  const server = cert ? createHttpsServer({ ...httpOptions, cert: readFileSync(cert), key: readFileSync(key) }, handleRequest)
    : createServer(httpOptions, handleRequest);
  if (managed) {
    process.stdin.once('end', () => { server.close(); process.exit(0); });
    process.stdin.resume();
  }
  server.listen(port, bind, () => {
    console.log(`MTR 调度网站 TCP 模式 ${bind}:${port}${direct ? '（免登录）' : ''}`);
    if (!secure && (!local.includes(bind) || !local.includes(site.hostname))) {
      console.warn('调度网站已启用远程 HTTP，登录密码和会话通过明文传输。');
    }
  });
  setInterval(() => {
    const now = Date.now();
    for (const [id, session] of sessions) if (session.expires <= now) sessions.delete(id);
    for (const [key, attempt] of attempts) if (attempt.until <= now) attempts.delete(key);
  }, 60_000).unref();
}
