const status = document.querySelector('#profile-status');
const name = document.querySelector('#profile-name');

async function refreshProfile() {
  name.textContent = '';
  try {
    const response = await fetch('/api/messenger/profile', { cache: 'no-store' });
    if (response.status === 401) {
      status.textContent = '请返回网站登录。';
      return;
    }
    if (!response.ok) throw new Error();
    name.textContent = (await response.json()).nickname;
    status.textContent = '';
  } catch {
    status.textContent = '暂时无法读取资料，请刷新重试。';
  }
}

window.addEventListener('pageshow', refreshProfile);
window.addEventListener('pagehide', () => { name.textContent = ''; });
