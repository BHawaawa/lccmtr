'use strict';

async function request(path, data) {
  const options = data === undefined ? {} : {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(data),
  };
  const response = await fetch(`/api/${path}`, options);
  if (response.status === 401 && path !== 'login') {
    location.replace('/login');
    throw new Error('请重新登录');
  }
  const result = await response.json();
  if (!response.ok) { const error = new Error(result.error || `HTTP ${response.status}`); error.details = result; error.status = response.status; throw error; }
  return result;
}

function withForm(form, action) {
  form.addEventListener('submit', event => {
    event.preventDefault();
    perform(form, () => action(Object.fromEntries(new FormData(form)), form));
  });
}

async function perform(form, action) {
  const buttons = Array.from(form.querySelectorAll('button:not(:disabled)'));
  if (!buttons.length) return;
  for (const button of buttons) button.disabled = true;
  report('');
  try { await action(); }
  catch (error) { report(error.message, true); }
  finally { for (const button of buttons) button.disabled = false; }
}

function report(message, error = false) {
  const output = document.getElementById('auth-status');
  output.textContent = message;
  output.dataset.error = String(error);
}

function makeElement(tag, text) {
  const node = document.createElement(tag);
  if (text) node.textContent = text;
  return node;
}
function field(text, input) {
  const label = makeElement('label', text);
  label.append(input);
  return label;
}

async function loadAccounts() {
  const [me, accounts] = await Promise.all([request('session'), request('accounts')]);
  const forms = accounts.map(account => {
    const form = makeElement('form');
    form.method = 'post';
    const role = makeElement('select');
    role.name = 'role';
    role.add(new Option('只读', 'viewer'));
    role.add(new Option('管理员', 'admin'));
    role.value = account.role;
    const enabled = makeElement('input');
    enabled.type = 'checkbox';
    enabled.checked = Boolean(account.enabled);
    const password = makeElement('input');
    password.name = 'password';
    password.type = 'password';
    password.autocomplete = 'new-password';
    password.minLength = 12;
    password.placeholder = '留空则保留原密码';
    const save = makeElement('button', '保存');
    save.type = 'submit';
    const remove = makeElement('button', '删除');
    remove.type = 'button';
    const actions = makeElement('div');
    actions.className = 'account-actions';
    actions.append(save, remove);
    form.append(makeElement('h3', account.username === me.username ? `${account.username}（当前账号）` : account.username),
      field('角色', role), field('启用', enabled), field('重置密码', password), actions);
    withForm(form, async data => {
      await request('accounts/update', { ...data, username: account.username, enabled: enabled.checked });
      await loadAccounts();
      report('已保存账号');
    });
    remove.addEventListener('click', () => {
      if (!confirm(`删除账号 ${account.username}？`)) return;
      perform(form, async () => {
        await request('accounts/delete', { username: account.username });
        await loadAccounts();
        report('已删除账号');
      });
    });
    return form;
  });
  document.getElementById('account-list').replaceChildren(...forms);
}

switch (document.body.dataset.page) {
  case 'login':
    withForm(document.getElementById('login'), async data => {
      await request('login', data);
      location.replace('/');
    });
    break;
  case 'password':
    withForm(document.getElementById('password'), async data => {
      await request('password', data);
      location.replace('/login');
    });
    break;
  case 'accounts':
    withForm(document.getElementById('create-account'), async (data, form) => {
      await request('accounts/create', data);
      form.reset();
      await loadAccounts();
      report('已创建账号');
    });
    loadAccounts().catch(error => report(error.message, true));
    break;
}
