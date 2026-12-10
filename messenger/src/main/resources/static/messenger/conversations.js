import './realtime.js';

const conversationsUrl = '/api/messenger/conversations';
const byId = id => document.getElementById(id);
const pane = byId('messenger-pane');
const recents = byId('conversation-recents');
const recentStatus = byId('conversation-list-status');
const timeFormat = new Intl.DateTimeFormat('zh-CN', { month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit' });
const initialCatchUpDelay = 1000;
const maxCatchUpDelay = 15_000;

let account;
let current;

function element(tag, text) {
  const node = document.createElement(tag);
  if (text != null) node.textContent = text;
  return node;
}

function timestamp(message) {
  const time = element('time', timeFormat.format(new Date(message.created_at)));
  time.dateTime = message.created_at;
  return time;
}

async function request(scope, path, method = 'GET', body) {
  const headers = { 'X-Messenger-User-Id': scope.userId };
  if (body) headers['Content-Type'] = 'application/json';
  const response = await fetch(path, {
    method, headers, body: body && JSON.stringify(body), signal: scope.controller.signal, cache: 'no-store'
  });
  if (!response.ok) throw response;
  return response.json();
}

function setAccount(userId) {
  const sameAccount = (account?.userId ?? null) === userId;
  if (!sameAccount) {
    account?.controller.abort();
    account?.drafts.clear();
    account = userId ? { userId, controller: new AbortController(), drafts: new Map() } : undefined;
    closeView();
    pane.replaceChildren();
    recents.replaceChildren();
    recentStatus.textContent = '';
  }
  if (!account || document.hidden) return;
  // Reuse the profile's visible-page session check for missed socket hints.
  if (sameAccount && current?.list && !current.loading && !current.sending && current.catchUpTimer === undefined) {
    loadHistory(current, undefined, true);
  }
  if (!byId('messenger-messages').hidden) refreshRecents(account, sameAccount);
}

function closeView() {
  clearTimeout(current?.catchUpTimer);
  current?.latestObserver?.disconnect();
  current = undefined;
}

function sessionChanged(scope, error) {
  if (error.status !== 401 && error.status !== 409) return false;
  if (account === scope) {
    setAccount(null);
    window.dispatchEvent(new Event('messenger:session-check'));
  }
  return true;
}

async function refreshRecents(scope, background = false) {
  if (scope !== account) return;
  if (scope.loadingRecents) {
    if (!background) scope.recentsPending = true;
    return;
  }
  scope.loadingRecents = true;
  try {
    const list = await request(scope, conversationsUrl);
    if (scope !== account) return;
    const focusedId = recents.contains(document.activeElement) ? document.activeElement.dataset.conversation : null;
    const rows = list.map(conversation => {
      const button = element('button');
      button.type = 'button';
      button.dataset.conversation = conversation.id;
      button.setAttribute('aria-current', String(current?.conversation?.id === conversation.id));
      button.append(element('strong', conversation.peer_nickname));
      if (conversation.last_message) button.append(timestamp(conversation.last_message));
      if (conversation.unread_count) {
        const unread = element('span', conversation.unread_count + ' 条未读');
        unread.className = 'unread-count';
        button.append(unread);
      }
      if (conversation.last_message) {
        const preview = element('span', conversation.last_message.text);
        preview.className = 'conversation-preview';
        button.append(preview);
      }
      button.addEventListener('click', () => open(scope, conversation));
      const row = element('li');
      row.append(button);
      return row;
    });
    recents.replaceChildren(...rows);
    if (focusedId) {
      const replacement = rows.find(row => row.firstElementChild.dataset.conversation === focusedId);
      replacement?.firstElementChild.focus();
    }
    recentStatus.textContent = list.length ? '' : '暂无会话';
    const updated = list.find(conversation => conversation.id === current?.conversation?.id);
    if (updated && current.conversation.can_send !== updated.can_send) {
      current.conversation = updated;
      updateComposer(current);
    }
  } catch (error) {
    if (scope === account && !sessionChanged(scope, error) && !scope.recentsPending) {
      recentStatus.textContent = '暂时无法读取会话，请重试。';
    }
  } finally {
    scope.loadingRecents = false;
    if (scope === account && scope.recentsPending) {
      scope.recentsPending = false;
      refreshRecents(scope);
    }
  }
}

async function open(scope, conversation, contact) {
  if (scope !== account) return;
  closeView();
  const view = { scope, conversation, catchUpDelay: initialCatchUpDelay };
  current = view;
  const status = element('p', '正在打开会话…');
  status.className = 'conversation-opening';
  status.setAttribute('role', 'status');
  pane.replaceChildren(status);
  try {
    if (contact) view.conversation = await request(scope, conversationsUrl, 'POST', { user_id: contact.user_id });
    if (view !== current) return;
    for (const button of recents.querySelectorAll('button')) {
      button.setAttribute('aria-current', String(button.dataset.conversation === view.conversation.id));
    }
    renderConversation(view);
    await loadHistory(view);
  } catch (error) {
    if (view !== current || sessionChanged(scope, error)) return;
    status.textContent = error.status === 403 ? '只有好友可以打开新的私聊。' : '暂时无法打开会话，请重试。';
  }
}

function renderConversation(view) {
  const conversation = view.conversation;
  const panel = byId('conversation-template').content.firstElementChild.cloneNode(true);
  panel.querySelector('h2').textContent = conversation.peer_nickname;
  panel.querySelector('.conversation-peer').textContent = '@' + conversation.peer_username;
  view.panel = panel;
  view.list = panel.querySelector('.conversation-history');
  view.older = panel.querySelector('.older-messages');
  view.reload = panel.querySelector('.reload-messages');
  view.status = panel.querySelector('.conversation-status');
  view.form = panel.querySelector('form');
  view.input = panel.querySelector('textarea');
  view.sendButton = panel.querySelector('[type=submit]');
  view.draft = view.scope.drafts.get(conversation.id);
  if (view.draft) view.input.value = view.draft.text;
  view.latestObserver = new IntersectionObserver(entries => {
    if (view !== current) return;
    for (const entry of entries) {
      if (entry.target !== view.list.lastElementChild) continue;
      view.latestVisible = entry.intersectionRatio > 0;
    }
    markLatestRead(view);
  }, { threshold: 0.001 });
  pane.replaceChildren(panel);
  updateComposer(view);
  view.older.addEventListener('click', () => loadHistory(view, view.oldestCursor));
  view.reload.addEventListener('click', () => loadHistory(view));
  view.form.addEventListener('submit', event => {
    event.preventDefault();
    sendMessage(view);
  });
  panel.querySelector('h2').focus();
}

function updateComposer(view) {
  view.form.hidden = !view.conversation.can_send;
  view.panel.querySelector('.conversation-readonly').hidden = view.conversation.can_send;
  const busy = Boolean(view.sending || view.loading);
  view.sendButton.disabled = Boolean(view.sending || view.loading === 'foreground');
  view.reload.disabled = busy;
  view.older.disabled = busy;
}

function renderMessage(view, message) {
  const row = element('li');
  const mine = message.sender_id === view.scope.userId;
  row.className = mine ? 'message message-mine' : 'message';
  const meta = element('div', mine ? '我' : view.conversation.peer_nickname);
  meta.className = 'message-meta';
  meta.append(timestamp(message));
  row.append(meta, element('p', message.text));
  return row;
}

async function loadHistory(view, before, background = false) {
  if (view !== current) return;
  if (view.loading) {
    if (!before) view.refreshPending = true;
    return;
  }
  if (!before) {
    clearTimeout(view.catchUpTimer);
    view.catchUpTimer = undefined;
  }
  const previousHeight = view.list.scrollHeight;
  const previousTop = view.list.scrollTop;
  view.loading = background ? 'background' : 'foreground';
  if (!background) view.status.textContent = '正在读取消息…';
  updateComposer(view);
  const path = conversationsUrl + '/' + view.conversation.id;
  try {
    if (before) {
      const page = await request(view.scope, path + '/messages?before=' + before);
      if (view !== current) return;
      view.list.prepend(...page.messages.map(message => renderMessage(view, message)));
      view.list.scrollTop = previousTop + view.list.scrollHeight - previousHeight;
      view.oldestCursor = page.messages[0]?.cursor ?? view.oldestCursor;
      view.older.hidden = !page.has_more;
    } else {
      await catchUp(view, path);
      if (view === current) {
        view.catchUpDelay = initialCatchUpDelay;
        markLatestRead(view);
        if (!background) refreshRecents(view.scope);
      }
    }
    if (view === current && (!background || view.status.textContent === '暂无消息')) {
      view.status.textContent = view.list.children.length ? '' : '暂无消息';
    }
  } catch (error) {
    if (view !== current || sessionChanged(view.scope, error)) return;
    if (!background) view.status.textContent = '暂时无法读取消息，请刷新。';
    if (!before && !background && (error instanceof TypeError || error.status === 408 || error.status === 429 || error.status >= 500)) {
      view.catchUpTimer = setTimeout(() => {
        view.catchUpTimer = undefined;
        loadHistory(view);
      }, view.catchUpDelay);
      view.catchUpDelay = Math.min(view.catchUpDelay * 2, maxCatchUpDelay);
    }
  } finally {
    if (view === current) {
      view.loading = false;
      updateComposer(view);
      if (view.refreshPending) {
        view.refreshPending = false;
        loadHistory(view);
      }
    }
  }
}

async function catchUp(view, path) {
  let more;
  do {
    const initial = view.latestCursor === undefined;
    const query = initial ? '' : '?after=' + view.latestCursor;
    const page = await request(view.scope, path + '/messages' + query);
    if (view !== current) return;
    const followLatest = initial || view.list.scrollHeight - view.list.scrollTop - view.list.clientHeight <= 24;
    const previousLatest = view.list.lastElementChild;
    view.list.append(...page.messages.map(message => renderMessage(view, message)));
    view.oldestCursor ??= page.messages[0]?.cursor;
    if (initial) view.older.hidden = !page.has_more;
    view.latestCursor = page.messages.at(-1)?.cursor ?? view.latestCursor ?? 0;
    if (followLatest) view.list.scrollTop = view.list.scrollHeight;
    if (page.messages.length) {
      if (previousLatest) view.latestObserver.unobserve(previousLatest);
      view.latestVisible = false;
      view.latestObserver.observe(view.list.lastElementChild);
    }
    more = !initial && page.has_more;
  } while (more);
}

async function markLatestRead(view) {
  const cursor = view.latestCursor;
  if (view !== current || document.hidden || !view.latestVisible || view.reading || !(cursor > (view.readCursor ?? 0))) return;
  view.reading = true;
  try {
    const path = conversationsUrl + '/' + view.conversation.id + '/read';
    const position = await request(view.scope, path, 'PUT', { cursor });
    view.readCursor = position.read_cursor;
    if (view === current) refreshRecents(view.scope);
  } catch (error) {
    sessionChanged(view.scope, error);
  } finally {
    view.reading = false;
  }
  if (view.latestCursor !== cursor) markLatestRead(view);
}

async function sendMessage(view) {
  if (view !== current || view.sending || view.loading === 'foreground' || !view.conversation.can_send) return;
  const text = view.input.value;
  if (!text.trim()) {
    view.status.textContent = '请输入消息。';
    view.input.focus();
    return;
  }
  const { scope, conversation: { id } } = view;
  const previous = scope.drafts.get(id);
  const draft = previous?.text === text ? previous : { text, client_message_id: crypto.randomUUID() };
  view.draft = draft;
  scope.drafts.set(id, draft);
  view.sending = true;
  view.input.readOnly = true;
  view.status.textContent = '正在发送…';
  updateComposer(view);
  const path = conversationsUrl + '/' + id + '/messages';
  try {
    await request(scope, path, 'POST', draft);
    if (scope !== account || scope.drafts.get(id) !== draft) return;
    scope.drafts.delete(id);
    if (current?.draft === draft && current.input.value === draft.text) current.input.value = '';
    if (current === view || (current?.conversation?.id === id && !current.sending)) await loadHistory(current);
  } catch (error) {
    if (sessionChanged(scope, error) || view !== current) return;
    if (error.status === 403) {
      view.conversation.can_send = false;
      refreshRecents(view.scope);
    } else {
      view.status.textContent = '暂时无法发送，请重试。';
    }
  } finally {
    if (view === current) {
      view.sending = false;
      view.input.readOnly = false;
      updateComposer(view);
      if (view.conversation.can_send) view.input.focus();
    }
  }
}

window.addEventListener('messenger:account', event => setAccount(event.detail));
window.addEventListener('messenger:messages-changed', event => {
  if (account?.userId !== event.detail) return;
  if (current?.list) loadHistory(current);
  else refreshRecents(account);
});
window.addEventListener('messenger:relationships-changed', () => {
  if (account) refreshRecents(account);
});
window.addEventListener('messenger:open-contact', event => {
  if (account?.userId === event.detail.userId) open(account, undefined, event.detail.contact);
});
for (const id of ['show-messages', 'refresh-conversations']) {
  byId(id).addEventListener('click', () => { if (account) refreshRecents(account); });
}
