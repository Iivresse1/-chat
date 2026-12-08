const profileUrl = '/api/messenger/profile';
const byId = id => document.getElementById(id);
const card = byId('profile-card');
const status = byId('profile-status');
const retry = byId('retry-profile');
const avatar = byId('profile-avatar');
const initial = byId('profile-initial');
const edit = byId('edit-profile');
const dialog = byId('profile-dialog');
const profileForm = byId('profile-form');
const avatarForm = byId('avatar-form');
const editError = byId('edit-error');

let profile;
let avatarObjectUrl;
let pageState = new AbortController();
let refreshInProgress = false;
let saving = false;

function clearAvatar() {
  avatar.hidden = true;
  avatar.removeAttribute('src');
  initial.hidden = false;
  if (avatarObjectUrl) URL.revokeObjectURL(avatarObjectUrl);
  avatarObjectUrl = undefined;
}

function clearProfile() {
  const hadProfile = Boolean(profile);
  profile = undefined;
  if (hadProfile) notifyAccount(null);
  if (dialog.open) dialog.close();
  card.hidden = true;
  clearAvatar();
  for (const id of ['profile-name', 'profile-username', 'profile-signature', 'edit-account', 'profile-initial']) {
    byId(id).textContent = '';
  }
  profileForm.reset();
  avatarForm.reset();
  editError.textContent = '';
  return hadProfile;
}

function notifyAccount(userId) {
  window.dispatchEvent(new CustomEvent('messenger:account', { detail: userId }));
}

function renderProfile(next) {
  profile = next;
  byId('profile-name').textContent = next.nickname;
  byId('profile-username').textContent = '@' + next.username;
  const signature = byId('profile-signature');
  signature.textContent = next.signature;
  signature.hidden = !next.signature;
  initial.textContent = Array.from(next.nickname)[0] ?? '';
  card.hidden = false;
  retry.hidden = true;
  notifyAccount(next.user_id);
}

async function refreshAvatar(next, signal) {
  clearAvatar();
  if (!next.avatar_url) return;
  const response = await fetch(next.avatar_url, {
    signal,
    cache: 'no-store',
    headers: { 'X-Messenger-User-Id': next.user_id }
  });
  if (response.status === 401 || response.status === 409) {
    throw response;
  }
  if (!response.ok) return;
  const image = await response.blob();
  if (signal.aborted || profile?.user_id !== next.user_id) return;
  avatarObjectUrl = URL.createObjectURL(image);
  avatar.src = avatarObjectUrl;
  avatar.hidden = false;
  initial.hidden = true;
}

async function refreshProfile() {
  if (document.hidden || refreshInProgress || saving) return;
  refreshInProgress = true;
  const signal = pageState.signal;
  try {
    const response = await fetch(profileUrl, { cache: 'no-store', signal });
    if (!response.ok) throw response;
    const next = await response.json();
    if (signal.aborted || saving) return;
    const changedAccount = next.user_id !== profile?.user_id;
    if (changedAccount) {
      clearProfile();
      status.textContent = '';
    }
    renderProfile(next);
    if (changedAccount || (next.avatar_url && !avatarObjectUrl)) await refreshAvatar(next, signal);
  } catch (error) {
    if (signal.aborted) return;
    const hadProfile = clearProfile();
    if (error.status === 401) {
      status.textContent = '登录已失效，请返回网站登录。';
      retry.hidden = true;
    } else {
      status.textContent = error.status === 409 ? '登录账号已切换，请重试。' : '暂时无法读取资料。';
      retry.hidden = false;
    }
    if (hadProfile) {
      const recovery = retry.hidden ? document.querySelector('.sidebar-header a') : retry;
      recovery.focus();
    }
  } finally {
    if (!signal.aborted) refreshInProgress = false;
  }
}

function setSaving(value) {
  saving = value;
  for (const control of dialog.querySelectorAll('button, input')) control.disabled = value;
}

async function save(path, contentType, body, message) {
  if (!profile || saving) return;
  if (refreshInProgress) {
    editError.textContent = '正在确认登录状态，请稍后重试。';
    return;
  }
  const expected = profile.user_id;
  const signal = pageState.signal;
  editError.textContent = '';
  setSaving(true);
  let reload = false;
  try {
    const response = await fetch(path, {
      method: 'PUT',
      cache: 'no-store',
      signal,
      headers: { 'Content-Type': contentType, 'X-Messenger-User-Id': expected },
      body
    });
    if (!response.ok) throw response;
    const next = await response.json();
    if (signal.aborted) return;
    renderProfile(next);
    if (path !== profileUrl) await refreshAvatar(next, signal);
    if (signal.aborted) return;
    dialog.close();
    edit.focus();
    status.textContent = message;
  } catch (error) {
    if (signal.aborted) return;
    if (error.status === 401 || error.status === 409) {
      clearProfile();
      status.textContent = '登录状态已变化，正在读取资料…';
      reload = true;
    } else if (error.status === 413) {
      editError.textContent = '图片超出文件大小或尺寸限制。';
    } else if (error.status === 415) {
      editError.textContent = '请选择 PNG 或 JPEG 图片。';
    } else if (error.status === 400) {
      editError.textContent = '资料或图片格式有误，请检查后重试。';
    } else {
      editError.textContent = '暂时无法保存，请重试。';
    }
  } finally {
    if (!signal.aborted) setSaving(false);
  }
  if (reload) await refreshProfile();
}

edit.addEventListener('click', () => {
  if (!profile) return;
  byId('nickname').value = profile.nickname;
  byId('signature').value = profile.signature;
  byId('edit-account').textContent = '@' + profile.username;
  avatarForm.reset();
  editError.textContent = '';
  dialog.showModal();
});

byId('close-profile').addEventListener('click', () => dialog.close());
dialog.addEventListener('cancel', event => {
  if (saving) event.preventDefault();
});
retry.addEventListener('click', refreshProfile);

profileForm.addEventListener('submit', event => {
  event.preventDefault();
  const nickname = byId('nickname').value.trim();
  if (!nickname) {
    editError.textContent = '请输入昵称。';
    byId('nickname').focus();
    return;
  }
  save(profileUrl, 'application/json', JSON.stringify({
    nickname,
    signature: byId('signature').value
  }), '资料已保存。');
});

avatarForm.addEventListener('submit', event => {
  event.preventDefault();
  const file = byId('avatar-file').files[0];
  if (file.size > 2 * 1024 * 1024) {
    editError.textContent = '图片大小不能超过 2 MB。';
    return;
  }
  save(profileUrl + '/avatar', file.type, file, '头像已更新。');
});

function hideProfile() {
  pageState.abort();
  pageState = new AbortController();
  refreshInProgress = false;
  clearProfile();
  setSaving(false);
  status.textContent = '正在读取资料…';
}

window.addEventListener('messenger:session-check', refreshProfile);
const sessionChanges = new BroadcastChannel('website:session-changed');
sessionChanges.addEventListener('message', () => {
  hideProfile();
  refreshProfile();
});
window.addEventListener('pageshow', refreshProfile);
window.addEventListener('pagehide', hideProfile);
window.addEventListener('focus', refreshProfile);
document.addEventListener('visibilitychange', () => {
  if (document.hidden) hideProfile();
  else refreshProfile();
});
setInterval(refreshProfile, 30_000);
