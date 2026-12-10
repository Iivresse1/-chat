import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { once } from 'node:events';
import { spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { performance } from 'node:perf_hooks';
import { setTimeout as sleep } from 'node:timers/promises';
import { WebSocket } from 'ws';

const env = process.env;
const pairs = Number(env.BENCH_PAIRS ?? 8);
const rounds = Number(env.BENCH_ROUNDS ?? 15);
const hotConcurrency = Number(env.BENCH_HOT_CONCURRENCY ?? 8);
const replicas = Number(env.BENCH_REPLICAS ?? 2);
const java = env.BENCH_JAVA || 'java';
const jar = env.BENCH_JAR;
const dbUrl = env.MESSENGER_DB_URL ?? '';
const redisUrl = env.SPRING_DATA_REDIS_URL ?? '';
const redisEnabled = env.MESSENGER_REDIS_ENABLED === 'true';
const timeoutMs = 12_000;

assert(/^jdbc:postgresql:\/\/127\.0\.0\.1:\d{1,5}\/messenger_benchmark(?:_[a-z0-9_]+)?$/.test(dbUrl),
  'MESSENGER_DB_URL must target a disposable messenger_benchmark database on 127.0.0.1 (no JDBC parameters)');
assert(jar, 'Set BENCH_JAR to the runnable Messenger JAR');
assert(env.MESSENGER_DB_USER, 'Set MESSENGER_DB_USER to the disposable database owner');
assert([1, 2].includes(replicas), 'BENCH_REPLICAS must be 1 or 2');
assert([pairs, rounds, hotConcurrency].every(n => Number.isSafeInteger(n) && n > 0),
  'Pair count, round count and hot concurrency must be positive integers');
assert(replicas === 1 || redisEnabled, 'Two replicas require MESSENGER_REDIS_ENABLED=true');
assert(!redisEnabled || /^redis:\/\/127\.0\.0\.1:\d{1,5}$/.test(redisUrl),
  'SPRING_DATA_REDIS_URL must point to a disposable Redis at redis://127.0.0.1:<port>');

const users = new Set();
const children = [];
const sockets = new Set();
const origin = port => 'http://127.0.0.1:' + port;
const sessions = createServer((req, res) => {
  const user = req.headers.cookie?.match(/(?:^|;\s*)introduceai_session=([^;]+)/)?.[1];
  const target = req.url.split('/').at(-1);
  const session = req.url === '/api/auth/session';
  const authenticated = users.has(user);
  const found = authenticated && (session || (req.url.startsWith('/api/auth/users/') && users.has(target)));
  res.writeHead(found ? 200 : 404, { 'Content-Type': 'application/json' });
  res.end(JSON.stringify(session
    ? { authenticated, user_id: user, username: user, expires_at: Date.now() / 1000 + 3600 }
    : { user_id: target, username: target }));
});

async function api(port, user, method, path, payload) {
  const headers = { Cookie: 'introduceai_session=' + user, 'X-Messenger-User-Id': user };
  if (payload) headers['Content-Type'] = 'application/json';
  const response = await fetch(origin(port) + '/api/messenger' + path, {
    method,
    headers,
    body: payload && JSON.stringify(payload),
    signal: AbortSignal.timeout(timeoutMs),
  });
  if (!response.ok) throw new Error(method + ' ' + path + ': ' + response.status + ' ' + await response.text());
  return response.json();
}

async function start(identity) {
  // Inherit OS runtime settings while excluding external Spring and JVM configuration.
  const runtimeEnv = Object.fromEntries(Object.entries(env).filter(([key]) =>
    /^(PATH|SYSTEMROOT|WINDIR|TEMP|TMP|TMPDIR|HOME|USERPROFILE|LANG|LC_.*)$/i.test(key)));
  const child = spawn(java, [
    '-jar', jar, '--server.address=127.0.0.1', '--server.port=0',
    '--spring.config.location=classpath:/application.properties',
  ], {
    stdio: ['ignore', 'pipe', 'pipe'],
    env: {
      ...runtimeEnv,
      MESSENGER_WEBSITE_URL: identity,
      MESSENGER_DB_URL: dbUrl,
      MESSENGER_DB_USER: env.MESSENGER_DB_USER,
      MESSENGER_DB_PASSWORD: env.MESSENGER_DB_PASSWORD ?? '',
      MESSENGER_REDIS_ENABLED: String(redisEnabled),
      ...(redisEnabled && { SPRING_DATA_REDIS_URL: redisUrl }),
    },
  });
  children.push(child);

  let logs = '';
  let port;
  let startError;
  child.on('error', error => { startError = error; });
  for (const stream of [child.stderr, child.stdout]) {
    stream.on('data', chunk => {
      logs = (logs + chunk).slice(-8000);
      port ??= Number(logs.match(/Tomcat started on port (\d+) /)?.[1]) || undefined;
    });
  }
  const deadline = Date.now() + 40_000;
  while (Date.now() < deadline && !startError && child.exitCode === null) {
    if (port) {
      try {
        const response = await fetch(origin(port) + '/messenger/', { signal: AbortSignal.timeout(1000) });
        await response.body?.cancel();
        if (response.ok) return port;
      } catch {
        // The listener can appear in the startup log before it starts accepting requests.
      }
    }
    await sleep(200);
  }
  throw new Error('Messenger failed to start: ' + (startError ?? child.exitCode ?? 'timeout') + '\n' + logs);
}

async function connect(port, user, changed) {
  const ws = new WebSocket('ws://127.0.0.1:' + port + '/ws/messenger?user_id=' + user, {
    headers: { Cookie: 'introduceai_session=' + user, Origin: origin(port) },
    handshakeTimeout: 5000,
  });
  sockets.add(ws);
  ws.on('error', () => {}); // Termination can also emit an error after the handshake.
  ws.once('close', () => sockets.delete(ws));
  try {
    await new Promise((resolve, reject) => {
      let ready = false;
      const timer = setTimeout(() => reject(new Error('Missing initial WebSocket notification')), 8000);
      ws.once('error', reject);
      ws.once('close', () => {
        clearTimeout(timer);
        if (!ready) reject(new Error('WebSocket closed before initial notification'));
      });
      ws.on('message', data => {
        if (data.toString() !== '{"type":"messages_changed"}') return;
        clearTimeout(timer);
        if (ready) changed();
        else {
          ready = true;
          resolve();
        }
      });
    });
  } catch (error) {
    ws.terminate();
    throw error;
  }
}

async function setup(sendPort, receivePort) {
  const sender = randomUUID();
  const recipient = randomUUID();
  users.add(sender);
  users.add(recipient);
  const request = await api(sendPort, sender, 'POST', '/friend-requests', { user_id: recipient });
  await api(receivePort, recipient, 'POST', '/friend-requests/' + request.id + '/accept');
  const conversation = await api(sendPort, sender, 'POST', '/conversations', { user_id: recipient });
  const path = '/conversations/' + conversation.id + '/messages';
  const waiting = new Map();
  let cursor = 0;
  let pending = false;
  let pulling = false;
  let pullError;

  async function changed() {
    pending = true;
    if (pulling) return;
    pulling = true;
    try {
      while (pending) {
        pending = false;
        const page = await api(receivePort, recipient, 'GET', path + '?after=' + cursor + '&limit=100');
        const observed = performance.now();
        for (const message of page.messages) {
          cursor = message.cursor;
          waiting.get(message.text)?.(observed);
        }
        pending ||= page.has_more;
      }
    } catch (error) {
      pullError = error;
    } finally {
      pulling = false;
    }
  }

  await Promise.all([connect(sendPort, sender, () => {}), connect(receivePort, recipient, changed)]);
  return async function send() {
    const id = randomUUID();
    const started = performance.now();
    let timer;
    const delivered = new Promise(resolve => {
      waiting.set(id, resolve);
      timer = setTimeout(() => resolve(null), timeoutMs);
    });

    try {
      await api(sendPort, sender, 'POST', path, { client_message_id: id, text: id });
      const acknowledged = performance.now();
      const observed = await delivered;
      if (observed === null) throw pullError ?? new Error('Missing recipient delivery');
      return { sendMs: acknowledged - started, visibleMs: observed - started };
    } finally {
      clearTimeout(timer);
      waiting.delete(id);
    }
  };
}

function p95(samples) {
  if (!samples.length) return null;
  samples.sort((a, b) => a - b);
  return Number(samples[Math.ceil(samples.length * 0.95) - 1].toFixed(1));
}

async function scenario(name, count, send) {
  const connections = sockets.size;
  assert.equal(connections, 2 * pairs, 'Expected both WebSockets for every pair');
  const results = [];
  const started = performance.now();
  for (let round = 0; round < rounds; round++) {
    const batch = await Promise.allSettled(Array.from({ length: count }, (_, index) => send(index)));
    results.push(...batch);
  }
  const duration = (performance.now() - started) / 1000;
  const success = results.filter(result => result.status === 'fulfilled').map(result => result.value);
  const errors = results.filter(result => result.status === 'rejected').map(result => result.reason);
  console.log(JSON.stringify({
    scenario: name, replicas, connections, concurrentSends: count, messages: success.length, failures: errors.length,
    messagesPerSecond: Number((success.length / duration).toFixed(2)),
    sendP95ms: p95(success.map(result => result.sendMs)),
    visibleP95ms: p95(success.map(result => result.visibleMs)),
  }));
  return errors;
}

function cleanup() {
  for (const ws of sockets) ws.terminate();
  for (const child of children) child.kill();
  sessions.closeAllConnections();
  sessions.close();
}

process.once('SIGINT', () => { cleanup(); process.exit(130); });
process.once('SIGTERM', () => { cleanup(); process.exit(143); });

try {
  sessions.listen(0, '127.0.0.1');
  await once(sessions, 'listening');
  const identity = origin(sessions.address().port);
  const sendPort = await start(identity);
  const receivePort = replicas === 2 ? await start(identity) : sendPort;
  const senders = await Promise.all(Array.from({ length: pairs }, () => setup(sendPort, receivePort)));
  await Promise.all(senders.map(send => send()));
  const independentErrors = await scenario('independent pairs', pairs, index => senders[index]());
  const hotErrors = await scenario('hot conversation', hotConcurrency, () => senders[0]());
  const errors = [...independentErrors, ...hotErrors];
  if (errors.length) throw new AggregateError(errors.slice(0, 3), 'Benchmark failed');
} finally {
  cleanup();
}
