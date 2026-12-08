import { addBlockAction, addDeleteFriendAction, readBlocks, renderBlocks } from './blocks.js';

const requestsUrl = '/api/messenger/friend-requests';
const byId = id => document.getElementById(id);
const lists = byId('messenger-lists');
const messages = byId('messenger-messages');
const contacts = byId('messenger-contacts');
const showMessages = byId('show-messages');
const showContacts = byId('show-contacts');
const refreshButton = byId('refresh-friends');
const searchForm = byId('friend-search');
const searchInput = byId('friend-query');
const searchStatus = byId('friend-search-status');
const actionStatus = byId('friend-action-status');
const results = byId('friend-results');
const previous = byId('friend-previous');
const next = byId('friend-next');
const pagination = previous.parentElement;
const incoming = byId('friend-incoming');
const outgoing = byId('friend-outgoing');
const friends = byId('friend-contacts');
const blockedContacts = byId('blocked-contacts');
const blocksPanel = byId('messenger-blocks');
const pageSize = 10;

let account;

function setAccount(userId) {
  if ((account?.userId ?? null) === userId) return;
  account?.controller.abort();
  account = userId ? {
    userId,
    controller: new AbortController(),
    refreshVersion: 0,
    searchVersion: 0,
    contacts: [],
    blocked: [],
    applications: { incoming: [], outgoing: [] }
  } : undefined;
  lists.hidden = !account;
  searchForm.reset();
  searchStatus.textContent = '';
  actionStatus.textContent = '';
  refreshButton.disabled = false;
  pagination.hidden = true;
  blocksPanel.open = false;
  for (const list of [results, incoming, outgoing, friends, blockedContacts]) list.replaceChildren();
  if (account && !contacts.hidden) refresh(account);
}

async function read(scope, path, options = {}) {
  const headers = new Headers(options.headers);
  if (path.startsWith('/api/messenger/')) headers.set('X-Messenger-User-Id', scope.userId);
  const response = await fetch(path, {
    ...options, headers, signal: scope.controller.signal, cache: 'no-store'
  });
  if (!response.ok) throw response;
  return response.status === 204 ? null : response.json();
}

function sessionChanged(scope) {
  if (scope !== account) return;
  setAccount(null);
  window.dispatchEvent(new Event('messenger:session-check'));
}

function row(text) {
  const item = document.createElement('li');
  const label = document.createElement('span');
  label.textContent = text;
  item.append(label);
  return item;
}

function addAction(item, label, name, action) {
  const button = document.createElement('button');
  button.type = 'button';
  button.textContent = label;
  button.setAttribute('aria-label', label + ' ' + name);
  button.addEventListener('click', () => action(button));
  item.append(button);
}

function fill(list, entries, empty) {
  list.replaceChildren(...(entries.length ? entries : [row(empty)]));
}

function relationshipMutation(scope) {
  return (button, path, message, method) => mutate(scope, button, path, message, { method });
}

function renderContacts(scope) {
  const change = relationshipMutation(scope);
  fill(incoming, scope.applications.incoming.map(application => {
    const name = application.sender_username;
    const item = row(name);
    const path = requestsUrl + '/' + application.id;
    addAction(item, '接受', name, button => mutate(scope, button, path + '/accept', '已接受好友申请。'));
    addAction(item, '拒绝', name, button => mutate(scope, button, path + '/reject', '已拒绝好友申请。'));
    addBlockAction(item, application.sender_id, name, addAction, change);
    return item;
  }), '暂无收到的申请');
  fill(outgoing, scope.applications.outgoing.map(application => {
    const name = application.recipient_username;
    const item = row(name);
    addBlockAction(item, application.recipient_id, name, addAction, change);
    return item;
  }), '暂无发出的申请');
  fill(friends, scope.contacts.map(contact => {
    const label = contact.nickname === contact.username ? contact.username : contact.nickname + ' · @' + contact.username;
    const item = row(label);
    addAction(item, '聊天', contact.nickname, () => {
      window.dispatchEvent(new CustomEvent('messenger:open-contact', {
        detail: { userId: scope.userId, contact }
      }));
    });
    addDeleteFriendAction(item, contact.user_id, label, addAction, change);
    addBlockAction(item, contact.user_id, label, addAction, change);
    return item;
  }), '暂无好友');
  renderBlocks(blockedContacts, scope.blocked, row, fill, addAction, change);
}

async function refresh(scope, message = '') {
  const version = ++scope.refreshVersion;
  refreshButton.disabled = true;
  actionStatus.textContent = message || '正在读取联系人…';
  try {
    const [contactList, applications, blocked] = await Promise.all([
      read(scope, '/api/messenger/friends'),
      read(scope, requestsUrl),
      readBlocks(scope, read)
    ]);
    if (scope !== account || version !== scope.refreshVersion) return;
    const focused = document.activeElement;
    scope.contacts = contactList;
    scope.applications = applications;
    scope.blocked = blocked;
    renderContacts(scope);
    renderResults(scope);
    actionStatus.textContent = message;
    refreshButton.disabled = false;
    if (focused && !focused.isConnected && !contacts.hidden) refreshButton.focus();
    return;
  } catch (error) {
    if (scope !== account || version !== scope.refreshVersion) return;
    if (error.status === 401 || error.status === 409) {
      sessionChanged(scope);
      return;
    }
    actionStatus.textContent = '暂时无法刷新联系人，请重试。';
  } finally {
    if (scope === account && version === scope.refreshVersion) refreshButton.disabled = false;
  }
}

function renderResults(scope) {
  if (!scope.page) return;
  const sent = new Set(scope.applications.outgoing.map(application => application.recipient_id));
  const received = new Set(scope.applications.incoming.map(application => application.sender_id));
  const existing = new Set(scope.contacts.map(contact => contact.user_id));
  const blocked = new Set(scope.blocked.map(user => user.user_id));
  const change = relationshipMutation(scope);
  const users = scope.page.users.filter(user => user.user_id !== scope.userId);
  fill(results, users.map(user => {
    let state = '';
    if (blocked.has(user.user_id)) state = '已拉黑';
    else if (existing.has(user.user_id)) state = '已是好友';
    else if (sent.has(user.user_id)) state = '已申请';
    else if (received.has(user.user_id)) state = '已收到申请';
    const item = row(state ? user.username + ' · ' + state : user.username);
    if (!state) {
      addAction(item, '申请', user.username, button => mutate(scope, button, requestsUrl, '已发送好友申请。', { targetId: user.user_id }));
    }
    if (!blocked.has(user.user_id) && !existing.has(user.user_id)) {
      addBlockAction(item, user.user_id, user.username, addAction, change);
    }
    return item;
  }), '此页没有可申请的账号');
}

async function search(scope, query, offset) {
  const version = ++scope.searchVersion;
  scope.page = undefined;
  results.replaceChildren();
  previous.disabled = true;
  next.disabled = true;
  searchStatus.textContent = '正在查找…';
  const params = new URLSearchParams({ q: query, offset, limit: pageSize });
  try {
    const page = await read(scope, '/api/auth/users/search?' + params);
    if (scope !== account || version !== scope.searchVersion) return;
    scope.page = { ...page, query };
    previous.disabled = offset === 0;
    next.disabled = !page.has_more;
    pagination.hidden = offset === 0 && !page.has_more;
    searchStatus.textContent = '';
    renderResults(scope);
  } catch (error) {
    if (scope !== account || version !== scope.searchVersion) return;
    if (error.status === 401) sessionChanged(scope);
    else searchStatus.textContent = '暂时无法查找，请重试。';
  }
}

async function mutate(scope, button, path, message, { targetId, method = 'POST' } = {}) {
  if (scope !== account || scope.saving) return;
  scope.saving = true;
  const controls = button.parentElement.querySelectorAll('button');
  for (const control of controls) control.disabled = true;
  actionStatus.textContent = '正在提交…';
  try {
    const options = { method };
    if (targetId) {
      options.headers = { 'Content-Type': 'application/json' };
      options.body = JSON.stringify({ user_id: targetId });
    }
    const application = await read(scope, path, options);
    if (scope !== account) return;
    const feedback = targetId && application.recipient_id === scope.userId ? '已收到对方申请，请在下方处理。' : message;
    if (method !== 'POST' || path.endsWith('/accept')) {
      window.dispatchEvent(new Event('messenger:relationships-changed'));
    }
    await refresh(scope, feedback);
  } catch (error) {
    if (scope !== account) return;
    if (error.status === 401) sessionChanged(scope);
    else if (error.status === 409) await refresh(scope, '当前无法完成操作，联系人状态已刷新。');
    else actionStatus.textContent = error.status === 404 ? '账号或申请已不存在。' : '暂时无法提交，请重试。';
  } finally {
    scope.saving = false;
    for (const control of controls) control.disabled = false;
    if (scope === account && !button.isConnected && document.activeElement === document.body && !contacts.hidden) {
      refreshButton.focus();
    }
  }
}

function showList(contactsSelected) {
  contacts.hidden = !contactsSelected;
  messages.hidden = contactsSelected;
  showContacts.setAttribute('aria-pressed', String(contactsSelected));
  showMessages.setAttribute('aria-pressed', String(!contactsSelected));
  if (contactsSelected && account) refresh(account);
}

showMessages.addEventListener('click', () => showList(false));
showContacts.addEventListener('click', () => showList(true));
refreshButton.addEventListener('click', () => { if (account) refresh(account); });
searchForm.addEventListener('submit', event => {
  event.preventDefault();
  const query = searchInput.value.trim();
  if (account && query) search(account, query, 0);
});
searchInput.addEventListener('input', () => {
  if (!account) return;
  account.searchVersion++;
  account.page = undefined;
  results.replaceChildren();
  searchStatus.textContent = '';
  pagination.hidden = true;
});
previous.addEventListener('click', () => {
  if (account?.page) search(account, account.page.query, account.page.offset - pageSize);
});
next.addEventListener('click', () => {
  if (account?.page) search(account, account.page.query, account.page.offset + pageSize);
});
window.addEventListener('messenger:account', event => setAccount(event.detail));
