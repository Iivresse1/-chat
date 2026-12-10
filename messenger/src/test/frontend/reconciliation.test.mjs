import assert from 'node:assert/strict';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { chromium } from 'playwright-core';

const origin = 'http://localhost';
const conversations = '/api/messenger/conversations';
const assets = new URL('../../main/resources/static/messenger/', import.meta.url);
const created_at = '2026-01-01T12:00:00Z';

function message(cursor, text) {
  return { cursor, text, created_at, sender_id: 'peer' };
}

function recent(last_message, id = 'room') {
  return {
    id, peer_nickname: 'Peer', peer_username: 'peer', can_send: true,
    unread_count: 1, last_message
  };
}

async function openMessenger(t, serve, onSocket = () => {}) {
  const browser = await chromium.launch();
  t.after(() => browser.close());
  const page = await browser.newPage({ serviceWorkers: 'block' });
  page.setDefaultTimeout(3000);
  const pageErrors = [];
  page.on('pageerror', error => pageErrors.push(error));
  t.after(() => assert.deepEqual(pageErrors, []));
  await page.clock.install();
  await page.routeWebSocket('**/*', async socket => {
    if (new URL(socket.url()).pathname !== '/ws/messenger') return socket.close();
    onSocket(socket);
  });
  await page.route('**/*', async route => {
    const request = route.request();
    const { origin: requestOrigin, pathname, searchParams } = new URL(request.url());
    if (requestOrigin !== origin) return route.abort();
    if (pathname.startsWith('/messenger/')) {
      const file = pathname.slice('/messenger/'.length) || 'index.html';
      return route.fulfill({ path: fileURLToPath(new URL(file, assets)) });
    }
    const result = await serve(pathname, searchParams, request);
    if (result === undefined) {
      if (pathname.endsWith('/read') && request.method() === 'PUT') {
        return route.fulfill({ json: { read_cursor: request.postDataJSON().cursor } });
      }
      return route.abort();
    }
    await route.fulfill({ json: result });
  });
  await page.goto(origin + '/messenger/');
  return page;
}

async function recheckSession(page, check) {
  await page.clock.fastForward(30_000);
  await page.getByText(check, { exact: true }).waitFor();
}

function profile(id) {
  return { user_id: id, username: id, nickname: id, signature: '' };
}

test('the visible page recovers missed notifications in history and recents', { timeout: 15_000 }, async t => {
  const first = message(1, 'Existing message');
  const missed = message(2, 'Missed notification');
  let delivered = first;
  const historyQueries = [];
  const page = await openMessenger(t, (path, query) => {
    if (path === '/api/messenger/profile') return profile('alice');
    if (path === conversations) return [recent(delivered)];
    if (path === conversations + '/room/messages') {
      const after = query.get('after');
      historyQueries.push(after);
      return { messages: after === null || delivered.cursor > Number(after) ? [delivered] : [], has_more: false };
    }
  });
  await page.getByRole('button', { name: /Peer.*Existing message/ }).click();
  const history = page.locator('.conversation-history');
  await history.getByText(first.text).waitFor();

  delivered = missed;
  await page.clock.fastForward(30_000);

  await history.getByText(missed.text).waitFor();
  await page.getByRole('button', { name: /Peer.*Missed notification/ }).waitFor();
  assert.deepEqual(historyQueries, [null, '1']);
  assert.deepEqual(await history.locator('li p').allTextContents(), [first.text, missed.text]);
});

test('the periodic check shares an active recents refresh and preserves a newer socket hint', { timeout: 15_000 }, async t => {
  const first = message(1, 'Original preview');
  const latest = message(2, 'Latest preview');
  const connection = Promise.withResolvers();
  const refreshStarted = Promise.withResolvers();
  const releaseRefresh = Promise.withResolvers();
  let check = 0;
  let refreshes = 0;
  const page = await openMessenger(t, async path => {
    if (path === '/api/messenger/profile') return { ...profile('alice'), signature: 'Session check ' + ++check };
    if (path === conversations) {
      refreshes++;
      if (refreshes === 2) {
        refreshStarted.resolve();
        await releaseRefresh.promise;
      }
      return [recent(refreshes >= 3 ? latest : first)];
    }
  }, connection.resolve);
  t.after(() => releaseRefresh.resolve());
  const socket = await connection.promise;
  await page.getByRole('button', { name: /Peer.*Original preview/ }).waitFor();

  socket.send(JSON.stringify({ type: 'messages_changed' }));
  await refreshStarted.promise;
  await recheckSession(page, 'Session check 2');
  assert.equal(refreshes, 2);

  socket.send(JSON.stringify({ type: 'messages_changed' }));
  await page.evaluate(() => new Promise(resolve => setTimeout(resolve, 0)));
  assert.equal(refreshes, 2);
  releaseRefresh.resolve();

  await page.getByRole('button', { name: /Peer.*Latest preview/ }).waitFor();
  assert.equal(refreshes, 3);
});

test('recents render each completed refresh while new hints queue another request', { timeout: 15_000 }, async t => {
  const connection = Promise.withResolvers();
  const requests = Array.from({ length: 3 }, () => ({
    started: Promise.withResolvers(), release: Promise.withResolvers()
  }));
  t.after(() => requests.forEach(request => request.release.resolve()));
  let refreshes = 0;
  const page = await openMessenger(t, async path => {
    if (path === '/api/messenger/profile') return profile('alice');
    if (path !== conversations) return;
    const cursor = refreshes++;
    const request = requests[cursor - 1];
    if (request) {
      request.started.resolve();
      await request.release.promise;
    }
    return [recent(message(cursor + 1, 'Preview ' + cursor))];
  }, connection.resolve);
  const socket = await connection.promise;
  const preview = page.locator('.conversation-preview');
  const hint = async () => {
    const delivered = page.evaluate(() => new Promise(resolve =>
      window.addEventListener('messenger:messages-changed', () => resolve(), { once: true })
    ));
    // Wait for the browser listener to be installed before sending the frame.
    await page.evaluate(() => {});
    socket.send(JSON.stringify({ type: 'messages_changed' }));
    await delivered;
  };
  await preview.getByText('Preview 0', { exact: true }).waitFor();
  await hint();
  for (const [index, request] of requests.entries()) {
    await request.started.promise;
    if (index < requests.length - 1) await hint();
    request.release.resolve();
    await preview.getByText('Preview ' + (index + 1), { exact: true }).waitFor();
  }
  assert.equal(refreshes, 4);
});

test('sending during periodic catch-up queues a history request after the in-flight response', { timeout: 15_000 }, async t => {
  const first = message(1, 'Before catch-up');
  const recovered = message(2, 'Recovered in background');
  const sent = { ...message(3, 'Sent during catch-up'), sender_id: 'alice' };
  const backgroundStarted = Promise.withResolvers();
  const releaseBackground = Promise.withResolvers();
  const historyQueries = [];
  let committed = false;
  const page = await openMessenger(t, async (path, query, request) => {
    if (path === '/api/messenger/profile') return profile('alice');
    if (path === conversations) return [recent(first)];
    if (path !== conversations + '/room/messages') return;
    if (request.method() === 'POST') {
      assert.equal(request.postDataJSON().text, sent.text);
      committed = true;
      return sent;
    }
    const after = query.get('after');
    historyQueries.push(after);
    if (after === '1') {
      backgroundStarted.resolve();
      await releaseBackground.promise;
      return { messages: [recovered], has_more: false };
    }
    return { messages: after === null ? [first] : committed ? [sent] : [], has_more: false };
  });
  t.after(() => releaseBackground.resolve());
  const history = page.locator('.conversation-history');
  await page.getByRole('button', { name: /Peer.*Before catch-up/ }).click();
  await history.getByText(first.text).waitFor();
  await page.clock.fastForward(30_000);
  await backgroundStarted.promise;

  const composer = page.locator('.conversation-panel form');
  const input = composer.locator('textarea');
  const send = composer.locator('[type=submit]');
  assert.equal(await send.isEnabled(), true);
  await input.fill(sent.text);
  await send.click();
  await page.waitForFunction(() => document.querySelector('.conversation-panel textarea')?.value === '');
  assert.equal(committed, true);
  assert.deepEqual(historyQueries, [null, '1']);
  releaseBackground.resolve();

  await history.getByText(sent.text).waitFor();
  assert.deepEqual(historyQueries, [null, '1', '2']);
  assert.deepEqual(await history.locator('li p').allTextContents(), [first.text, recovered.text, sent.text]);
});

test('an account switch discards pending history and recents from the previous account', { timeout: 15_000 }, async t => {
  const first = message(1, 'Alice original');
  const stale = message(2, 'Alice late response');
  const fresh = message(3, 'Bob current message');
  const historyStarted = Promise.withResolvers();
  const recentsStarted = Promise.withResolvers();
  const release = Promise.withResolvers();
  let signedIn = 'alice';
  let check = 0;
  let holdAlice = false;
  let historyRequests = 0;
  const page = await openMessenger(t, async (path, query, request) => {
    if (path === '/api/messenger/profile') return { ...profile(signedIn), signature: 'Session check ' + ++check };
    const user = request.headers()['x-messenger-user-id'];
    if (path === conversations) {
      if (user === 'bob') return [recent(fresh, 'bob-room')];
      if (holdAlice) {
        recentsStarted.resolve();
        await release.promise;
        return [recent(stale)];
      }
      return [recent(first)];
    }
    if (path === conversations + '/bob-room/messages' && user === 'bob') {
      return { messages: query.has('after') ? [] : [fresh], has_more: false };
    }
    if (path === conversations + '/room/messages' && user === 'alice') {
      historyRequests++;
      if (!query.has('after')) return { messages: [first], has_more: false };
      historyStarted.resolve();
      await release.promise;
      return { messages: [stale], has_more: false };
    }
  });
  t.after(() => release.resolve());
  const history = page.locator('.conversation-history');
  await page.getByRole('button', { name: /Peer.*Alice original/ }).click();
  await history.getByText(first.text).waitFor();

  holdAlice = true;
  await recheckSession(page, 'Session check 2');
  await Promise.all([recentsStarted.promise, historyStarted.promise]);
  await recheckSession(page, 'Session check 3');
  assert.equal(historyRequests, 2);

  const canceled = [conversations, conversations + '/room/messages'].map(path =>
    page.waitForEvent('requestfailed', {
      predicate: request => new URL(request.url()).pathname === path &&
        request.headers()['x-messenger-user-id'] === 'alice'
    })
  );
  signedIn = 'bob';
  await page.evaluate(() => {
    const changes = new BroadcastChannel('website:session-changed');
    changes.postMessage(null);
    changes.close();
  });
  await Promise.all(canceled);
  const bobRecent = page.getByRole('button', { name: /Peer.*Bob current message/ });
  await bobRecent.click();
  await history.getByText(fresh.text).waitFor();

  release.resolve();
  await recheckSession(page, 'Session check 5');
  assert.deepEqual(await history.locator('li p').allTextContents(), [fresh.text]);
  assert.deepEqual(await page.locator('#conversation-recents .conversation-preview').allTextContents(), [fresh.text]);
  assert.equal(await page.getByText(stale.text).count(), 0);
});
