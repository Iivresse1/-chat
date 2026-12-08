let account;
let socket;
let retry;
let delay = 1000;

function connect() {
  if (!account || socket || document.hidden) return;
  const url = new URL('/ws/messenger', location.href);
  url.protocol = url.protocol === 'https:' ? 'wss:' : 'ws:';
  url.searchParams.set('user_id', account);
  const connection = new WebSocket(url);
  socket = connection;
  connection.addEventListener('message', event => {
    if (socket !== connection || document.hidden || JSON.parse(event.data).type !== 'messages_changed') return;
    delay = 1000;
    window.dispatchEvent(new CustomEvent('messenger:messages-changed', { detail: account }));
  });
  connection.addEventListener('close', () => {
    if (socket !== connection) return;
    socket = undefined;
    window.dispatchEvent(new Event('messenger:session-check'));
    retry = setTimeout(connect, delay);
    delay = Math.min(delay * 2, 15_000);
  });
}

function disconnect() {
  clearTimeout(retry);
  const previous = socket;
  socket = undefined;
  previous?.close();
  delay = 1000;
}

window.addEventListener('messenger:account', event => {
  if (account === event.detail) return;
  disconnect();
  account = event.detail;
  connect();
});
window.addEventListener('pagehide', disconnect);
