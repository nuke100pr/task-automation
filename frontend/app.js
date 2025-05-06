/* Task Automation Platform — dashboard.
 * Plain JavaScript, no build step. All text is inserted with textContent (never innerHTML),
 * and the gateway's Content-Security-Policy forbids inline scripts. */
'use strict';

const API = '/api';
const state = {
  token: localStorage.getItem('tap.token'),
  workspaceId: localStorage.getItem('tap.workspace'),
  user: null,
  workspaces: [],
};

// ---------------------------------------------------------------- utilities

function h(tag, attrs = {}, ...children) {
  const el = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs || {})) {
    if (v === undefined || v === null || v === false) continue;
    if (k.startsWith('on')) el.addEventListener(k.slice(2), v);
    else if (k === 'class') el.className = v;
    else if (k === 'value') el.value = v;
    else if (v === true) el.setAttribute(k, '');
    else el.setAttribute(k, v);
  }
  for (const c of children.flat()) {
    if (c === null || c === undefined || c === false) continue;
    el.append(c instanceof Node ? c : document.createTextNode(String(c)));
  }
  return el;
}

function toast(message, isError = false) {
  const t = document.getElementById('toast');
  t.textContent = message;
  t.className = 'toast' + (isError ? ' error' : '');
  t.hidden = false;
  clearTimeout(toast.timer);
  toast.timer = setTimeout(() => { t.hidden = true; }, isError ? 6000 : 3000);
}

async function api(method, path, body, extraHeaders = {}) {
  const headers = { 'Content-Type': 'application/json', ...extraHeaders };
  if (state.token) headers.Authorization = 'Bearer ' + state.token;
  if (state.workspaceId) headers['X-Workspace-Id'] = state.workspaceId;
  const res = await fetch(API + path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
  if (res.status === 401 && state.token) {
    logout();
    throw new Error('Your session expired. Please log in again.');
  }
  const text = await res.text();
  const data = text ? JSON.parse(text) : null;
  if (!res.ok) {
    const msg = data && data.error ? (data.error.message || data.error) : res.statusText;
    throw new Error(typeof msg === 'string' ? msg : JSON.stringify(msg));
  }
  return data;
}

function fmtTime(v) { return v ? new Date(v).toLocaleString() : '—'; }
function fmtMs(v) { if (v === null || v === undefined) return '—'; return v < 1000 ? v + ' ms' : (v / 1000).toFixed(1) + ' s'; }
function badge(text) { return h('span', { class: 'badge ' + (text || '') }, text || '—'); }
function json(v) { return JSON.stringify(v, null, 2); }
function guard(fn) {
  return async (...args) => {
    try { await fn(...args); } catch (e) { toast(e.message, true); }
  };
}
function mount(...nodes) {
  const app = document.getElementById('app');
  app.replaceChildren(...nodes);
}
function field(labelText, input, cls = 'field') { return h('div', { class: cls }, h('label', {}, labelText), input); }

// ---------------------------------------------------------------- session

function logout() {
  if (state.token) fetch(API + '/auth/logout', { method: 'POST', headers: { Authorization: 'Bearer ' + state.token } }).catch(() => {});
  state.token = null;
  state.user = null;
  localStorage.removeItem('tap.token');
  location.hash = '#/login';
}

async function loadSession() {
  state.user = await api('GET', '/auth/me');
  state.workspaces = await api('GET', '/workspaces');
  if (!state.workspaces.some(w => w.id === state.workspaceId)) {
    state.workspaceId = state.workspaces.length ? state.workspaces[0].id : null;
    if (state.workspaceId) localStorage.setItem('tap.workspace', state.workspaceId);
  }
  const sel = document.getElementById('workspace-select');
  sel.replaceChildren(...state.workspaces.map(w => h('option', { value: w.id, selected: w.id === state.workspaceId }, w.name + ' (' + w.role.toLowerCase() + ')')));
}

function authView(mode) {
  document.getElementById('topbar').hidden = true;
  const email = h('input', { type: 'email', autocomplete: 'email', required: true });
  const password = h('input', { type: 'password', autocomplete: mode === 'login' ? 'current-password' : 'new-password', required: true, minlength: '8' });
  const name = h('input', { type: 'text', autocomplete: 'name', required: true });
  const submit = guard(async (e) => {
    e.preventDefault();
    const body = mode === 'login'
      ? { email: email.value, password: password.value }
      : { email: email.value, password: password.value, displayName: name.value };
    const session = await api('POST', mode === 'login' ? '/auth/login' : '/auth/register', body);
    state.token = session.token;
    localStorage.setItem('tap.token', session.token);
    location.hash = '#/workflows';
  });
  mount(h('div', { class: 'auth panel' },
    h('h1', {}, mode === 'login' ? 'Log in' : 'Create your account'),
    h('form', { class: 'stack', onsubmit: submit },
      mode === 'register' ? field('Name', name) : null,
      field('Email', email),
      field('Password' + (mode === 'register' ? ' (8+ characters)' : ''), password),
      h('button', { type: 'submit' }, mode === 'login' ? 'Log in' : 'Sign up')),
    h('p', { class: 'muted small' }, mode === 'login'
      ? h('a', { href: '#/register' }, 'No account yet? Sign up')
      : h('a', { href: '#/login' }, 'Already registered? Log in'))));
}

// ---------------------------------------------------------------- dashboard

async function dashboardView() {
  const o = await api('GET', '/analytics/overview?days=30');
  const usage = o.usageThisMonth || {};
  mount(
    h('h1', {}, 'Dashboard'),
    h('div', { class: 'grid' },
      card('Runs (30 days)', o.totalRuns),
      card('Succeeded', o.succeeded),
      card('Failed', o.failed),
      card('Average duration', fmtMs(o.averageDurationMs)),
      card('Running now', o.activeRuns),
      card('Executions this month', usage.executions + ' / ' + usage.monthlyExecutionLimit)),
    h('div', { class: 'grid' },
      h('div', { class: 'panel' }, h('h3', {}, 'Most-used workflows'),
        o.mostUsed.length ? h('table', {}, h('tbody', {}, o.mostUsed.map(m => h('tr', {},
          h('td', {}, h('a', { href: '#/workflows/' + m.workflowId }, m.name)), h('td', {}, m.runs + ' runs')))))
          : h('p', { class: 'muted' }, 'No completed runs yet.')),
      h('div', { class: 'panel' }, h('h3', {}, 'Recently triggered'),
        o.recentlyTriggered.length ? h('table', {}, h('tbody', {}, o.recentlyTriggered.map(r => h('tr', { class: 'clickable', onclick: () => { location.hash = '#/executions/' + r.executionId; } },
          h('td', {}, r.workflowName), h('td', {}, badge(r.status)), h('td', { class: 'muted small' }, fmtTime(r.createdAt))))))
          : h('p', { class: 'muted' }, 'Nothing has run yet.'))),
    h('p', { class: 'muted small' }, 'Counts come from workflow lifecycle events (processed through the event stream), so they can lag a few seconds behind the run list.'));
}

function card(label, value) {
  return h('div', { class: 'card' }, h('div', { class: 'muted small' }, label), h('div', { class: 'num' }, value === undefined ? '—' : value));
}

// ---------------------------------------------------------------- workflows

async function workflowsView() {
  const [list, templates] = await Promise.all([api('GET', '/workflows?size=100'), api('GET', '/templates')]);
  const useTemplate = guard(async (slug) => {
    const wf = await api('POST', '/workflows/from-template', { templateSlug: slug });
    toast('Workflow created from template. Review it, then enable it.');
    location.hash = '#/workflows/' + wf.id;
  });
  mount(
    h('div', { class: 'spread' }, h('h1', {}, 'Workflows'), h('button', { onclick: () => { location.hash = '#/workflows/new'; } }, '+ New workflow')),
    h('div', { class: 'panel' }, list.items.length === 0
      ? h('div', { class: 'empty' }, 'No workflows yet. Start from a template below or create one from scratch.')
      : h('table', {},
        h('thead', {}, h('tr', {}, ['Name', 'Trigger', 'Status', 'Version', 'Last run'].map(t => h('th', {}, t)))),
        h('tbody', {}, list.items.map(w => h('tr', { class: 'clickable', onclick: () => { location.hash = '#/workflows/' + w.id; } },
          h('td', {}, h('strong', {}, w.name), h('div', { class: 'muted small' }, w.description || '')),
          h('td', {}, w.triggerType),
          h('td', {}, badge(w.status)),
          h('td', {}, 'v' + w.version),
          h('td', {}, w.lastStatus ? badge(w.lastStatus) : '—', ' ', h('span', { class: 'muted small' }, fmtTime(w.lastRunAt)))))))),
    h('h2', {}, 'Templates'),
    h('div', { class: 'grid' }, templates.map(t => h('div', { class: 'card stack' },
      h('div', { class: 'muted small' }, t.category),
      h('h3', {}, t.name),
      h('p', { class: 'small' }, t.description),
      h('button', { class: 'ghost small', onclick: () => useTemplate(t.slug) }, 'Use template')))));
}

const ACTION_TYPES = {
  EMAIL: { label: 'Send email', fields: [['to', 'To (address or {{trigger.email}})'], ['subject', 'Subject'], ['body', 'Body', 'textarea']] },
  HTTP_REQUEST: { label: 'HTTP request', fields: [['method', 'Method', 'select', ['GET', 'POST', 'PUT', 'PATCH', 'DELETE']], ['url', 'URL'], ['connection', 'Integration connection (optional)'], ['timeoutSeconds', 'Timeout (s)'], ['headers', 'Headers (JSON object)', 'json'], ['body', 'Body (JSON or text)', 'jsonOrText'], ['responseMapping', 'Response mapping (JSON, e.g. {"id":"body.id"})', 'json']] },
  SAVE_DATA: { label: 'Save data', fields: [['collection', 'Collection (lower_snake_case)'], ['data', 'Data (JSON, or {{trigger}})', 'jsonOrText']] },
  CREATE_TASK: { label: 'Create task', fields: [['title', 'Title'], ['details', 'Details', 'textarea'], ['dueInDays', 'Due in (days)']] },
  NOTIFY: { label: 'Platform notification', fields: [['title', 'Title'], ['body', 'Body', 'textarea'], ['level', 'Level', 'select', ['INFO', 'WARN', 'ERROR']]] },
  DELAY: { label: 'Delay', fields: [['seconds', 'Wait (seconds)']] },
};
const OPS = ['EQ', 'NEQ', 'GT', 'GTE', 'LT', 'LTE', 'CONTAINS', 'IS_EMPTY', 'IS_NOT_EMPTY'];

/** Condition editor: flat AND/OR list of rows, or raw JSON for anything more complex. */
function conditionEditor(initial) {
  const rowsBox = h('div', { class: 'stack' });
  const combinator = h('select', {}, h('option', { value: 'AND' }, 'all rules match (AND)'), h('option', { value: 'OR' }, 'any rule matches (OR)'));
  const raw = h('textarea', { placeholder: '{"op":"AND","conditions":[...]}' });
  let mode = 'rows';

  function addRow(leaf = { field: 'trigger.', op: 'IS_NOT_EMPTY' }) {
    const f = h('input', { value: leaf.field || '', placeholder: 'trigger.email' });
    const op = h('select', {}, OPS.map(o => h('option', { value: o, selected: o === (leaf.op || '').toUpperCase() }, o)));
    const val = h('input', { value: leaf.value === undefined ? '' : String(leaf.value), placeholder: 'value' });
    const row = h('div', { class: 'row' }, h('div', { class: 'field' }, f), h('div', { class: 'field narrow' }, op), h('div', { class: 'field' }, val),
      h('button', { type: 'button', class: 'ghost small', onclick: () => row.remove() }, '✕'));
    row.read = () => {
      const o = { field: f.value.trim(), op: op.value };
      if (!['IS_EMPTY', 'IS_NOT_EMPTY'].includes(op.value)) {
        const n = Number(val.value);
        o.value = val.value.trim() !== '' && !Number.isNaN(n) ? n : val.value;
      }
      return o;
    };
    rowsBox.append(row);
  }

  const isLeaf = c => c && c.field && !c.conditions;
  if (initial) {
    if (isLeaf(initial)) addRow(initial);
    else if (['AND', 'OR'].includes((initial.op || '').toUpperCase()) && initial.conditions.every(isLeaf)) {
      combinator.value = initial.op.toUpperCase();
      initial.conditions.forEach(addRow);
    } else { mode = 'json'; raw.value = json(initial); }
  }
  const rowsUi = h('div', { class: 'stack', hidden: mode === 'json' }, h('div', { class: 'row' }, h('span', { class: 'muted small' }, 'Run when'), combinator), rowsBox,
    h('button', { type: 'button', class: 'ghost small', onclick: () => addRow() }, '+ Add rule'));
  const jsonUi = h('div', { hidden: mode === 'rows' }, raw);
  const toggle = h('button', { type: 'button', class: 'ghost small', onclick: () => {
    mode = mode === 'rows' ? 'json' : 'rows';
    if (mode === 'json') raw.value = json(el.read() || {});
    rowsUi.hidden = mode === 'json'; jsonUi.hidden = mode === 'rows';
  } }, 'Toggle JSON');
  const el = h('div', { class: 'stack' }, rowsUi, jsonUi, toggle);
  el.read = () => {
    if (mode === 'json') return raw.value.trim() ? JSON.parse(raw.value) : null;
    const rows = [...rowsBox.children].map(r => r.read()).filter(r => r.field && r.field !== 'trigger.');
    if (rows.length === 0) return null;
    return rows.length === 1 ? rows[0] : { op: combinator.value, conditions: rows };
  };
  return el;
}

function actionEditor(action, index, integrations, onRemove) {
  const type = h('select', {}, Object.entries(ACTION_TYPES).map(([k, v]) => h('option', { value: k, selected: k === action.type }, v.label)));
  const key = h('input', { value: action.key || '' });
  const maxAttempts = h('input', { type: 'number', min: '1', max: '10', value: (action.retry && action.retry.maxAttempts) || 3 });
  const fieldsBox = h('div', { class: 'stack' });
  let inputs = {};
  const cond = conditionEditor(action.condition);
  const condBox = h('details', { open: !!action.condition }, h('summary', {}, 'Only run this step when…'), cond);

  function renderFields(cfg) {
    inputs = {};
    fieldsBox.replaceChildren(...ACTION_TYPES[type.value].fields.map(([name, label, kind, options]) => {
      let input;
      const current = cfg[name];
      if (kind === 'select') input = h('select', {}, options.map(o => h('option', { value: o, selected: o === current }, o)));
      else if (kind === 'textarea') input = h('textarea', {}, current || '');
      else if (kind === 'json' || kind === 'jsonOrText') input = h('textarea', {}, current === undefined ? '' : (typeof current === 'string' ? current : json(current)));
      else if (name === 'connection' && integrations.length) {
        input = h('select', {}, h('option', { value: '' }, '— none —'), integrations.map(i => h('option', { value: i.name, selected: i.name === current }, i.name)));
      } else input = h('input', { value: current === undefined ? '' : current });
      inputs[name] = { input, kind };
      return field(label, input);
    }));
  }
  type.addEventListener('change', () => renderFields({}));
  renderFields(action.config || {});

  const el = h('div', { class: 'action-box stack' },
    h('div', { class: 'spread' }, h('strong', {}, 'Step ' + (index + 1)), h('button', { type: 'button', class: 'ghost small', onclick: onRemove }, 'Remove')),
    h('div', { class: 'row' }, field('Type', type), field('Key (used as steps.<key>)', key), field('Max attempts', maxAttempts, 'field narrow')),
    fieldsBox, condBox);
  el.read = () => {
    const config = {};
    for (const [name, { input, kind }] of Object.entries(inputs)) {
      const v = input.value;
      if (v === '' || v === undefined) continue;
      if (kind === 'json') config[name] = JSON.parse(v);
      else if (kind === 'jsonOrText') { try { config[name] = JSON.parse(v); } catch { config[name] = v; } }
      else if (['timeoutSeconds', 'dueInDays', 'seconds'].includes(name)) config[name] = Number(v);
      else config[name] = v;
    }
    const k = key.value.trim() || (type.value.toLowerCase() + '_' + (index + 1));
    const out = { key: k, type: type.value, config, retry: { maxAttempts: Number(maxAttempts.value) || 3 } };
    const c = cond.read();
    if (c) out.condition = c;
    return out;
  };
  return el;
}

async function workflowEditorView(id) {
  const isNew = id === 'new';
  const [wf, integrations] = await Promise.all([isNew ? null : api('GET', '/workflows/' + id), api('GET', '/integrations')]);
  const def = wf ? wf.definition : { trigger: { type: 'WEBHOOK' }, actions: [{ key: 'notify', type: 'NOTIFY', config: { title: 'New event' } }], failurePolicy: { onActionFailure: 'STOP' } };

  const name = h('input', { value: wf ? wf.name : '', required: true });
  const description = h('input', { value: wf ? wf.description || '' : '' });
  const triggerType = h('select', {}, ['WEBHOOK', 'SCHEDULE', 'MANUAL'].map(t => h('option', { value: t, selected: t === def.trigger.type }, t)));
  const authMode = h('select', {}, h('option', { value: 'HMAC', selected: def.trigger.webhookAuthMode !== 'TOKEN_ONLY' }, 'Signed (HMAC) — recommended'),
    h('option', { value: 'TOKEN_ONLY', selected: def.trigger.webhookAuthMode === 'TOKEN_ONLY' }, 'Secret URL only (for senders that cannot sign)'));
  const s = def.trigger.schedule || { kind: 'CRON', cron: '0 0 9 * * *', timeZone: Intl.DateTimeFormat().resolvedOptions().timeZone, misfirePolicy: 'FIRE_ONCE' };
  const kind = h('select', {}, ['CRON', 'INTERVAL', 'ONCE'].map(k => h('option', { value: k, selected: k === s.kind }, k)));
  const preset = h('select', {}, h('option', { value: '' }, 'Presets…'),
    [['0 0 * * * *', 'Every hour'], ['0 0 9 * * *', 'Every day at 09:00'], ['0 0 9 * * MON', 'Every Monday 09:00'], ['0 0 9 * * MON-FRI', 'Weekdays 09:00']].map(([v, l]) => h('option', { value: v }, l)));
  const cron = h('input', { value: s.cron || '', placeholder: 'sec min hour day month weekday' });
  preset.addEventListener('change', () => { if (preset.value) cron.value = preset.value; });
  const interval = h('input', { type: 'number', min: '60', value: s.intervalSeconds || 3600 });
  const runAt = h('input', { value: s.runAt || '', placeholder: '2027-01-01T09:00:00+05:30' });
  const tz = h('input', { value: s.timeZone || 'UTC' });
  const misfire = h('select', {}, h('option', { value: 'FIRE_ONCE', selected: s.misfirePolicy !== 'SKIP' }, 'Run once if missed'), h('option', { value: 'SKIP', selected: s.misfirePolicy === 'SKIP' }, 'Skip missed runs'));
  const webhookBox = h('div', { class: 'row' }, field('Webhook authentication', authMode));
  const scheduleBox = h('div', { class: 'stack' },
    h('div', { class: 'row' }, field('Schedule type', kind, 'field narrow'), field('Cron (6 fields)', cron), field('', preset, 'field narrow')),
    h('div', { class: 'row' }, field('Interval (seconds, for INTERVAL)', interval), field('Run at (for ONCE)', runAt), field('Time zone', tz), field('If a run was missed', misfire)));
  const syncTrigger = () => { webhookBox.hidden = triggerType.value !== 'WEBHOOK'; scheduleBox.hidden = triggerType.value !== 'SCHEDULE'; };
  triggerType.addEventListener('change', syncTrigger);
  syncTrigger();

  const condition = conditionEditor(def.condition);
  const policy = h('select', {}, h('option', { value: 'STOP', selected: (def.failurePolicy || {}).onActionFailure !== 'CONTINUE' }, 'Stop the run'),
    h('option', { value: 'CONTINUE', selected: (def.failurePolicy || {}).onActionFailure === 'CONTINUE' }, 'Continue with the next step'));

  const actionsBox = h('div', { class: 'stack' });
  let actions = def.actions.map(a => ({ ...a }));
  function renderActions() {
    actionsBox.replaceChildren(...actions.map((a, i) => {
      const ed = actionEditor(a, i, integrations, () => { actions = readActions(); actions.splice(i, 1); renderActions(); });
      return ed;
    }));
  }
  const readActions = () => [...actionsBox.children].map(e => e.read());
  renderActions();

  function definition() {
    const trigger = { type: triggerType.value };
    if (trigger.type === 'WEBHOOK') trigger.webhookAuthMode = authMode.value;
    if (trigger.type === 'SCHEDULE') {
      trigger.schedule = { kind: kind.value, timeZone: tz.value.trim() || 'UTC', misfirePolicy: misfire.value };
      if (kind.value === 'CRON') trigger.schedule.cron = cron.value.trim();
      if (kind.value === 'INTERVAL') trigger.schedule.intervalSeconds = Number(interval.value);
      if (kind.value === 'ONCE') trigger.schedule.runAt = runAt.value.trim();
    }
    const d = { trigger, actions: readActions(), failurePolicy: { onActionFailure: policy.value } };
    const c = condition.read();
    if (c) d.condition = c;
    return d;
  }

  const save = guard(async () => {
    const body = { name: name.value, description: description.value, definition: definition(), lockVersion: wf ? wf.lockVersion : undefined };
    const saved = isNew ? await api('POST', '/workflows', body) : await api('PUT', '/workflows/' + id, body);
    toast(isNew ? 'Workflow created' : 'Saved as version ' + saved.version);
    if (isNew) location.hash = '#/workflows/' + saved.id; else route();
  });
  const toggleEnabled = guard(async () => {
    await api('POST', '/workflows/' + id + (wf.status === 'ENABLED' ? '/disable' : '/enable'));
    toast(wf.status === 'ENABLED' ? 'Workflow disabled' : 'Workflow enabled');
    route();
  });
  const payload = h('textarea', {}, '{\n  "email": "customer@example.com",\n  "name": "Asha",\n  "order_amount": 7200\n}');
  const runNow = guard(async () => {
    const r = await api('POST', '/workflows/' + id + '/run', JSON.parse(payload.value || '{}'));
    toast('Run started');
    location.hash = '#/executions/' + r.executionId;
  });
  const remove = guard(async () => {
    if (!confirm('Delete this workflow? Its run history is kept.')) return;
    await api('DELETE', '/workflows/' + id);
    location.hash = '#/workflows';
  });
  const rotate = guard(async () => {
    if (!confirm('Generate a new signing secret? Senders using the old one will be rejected.')) return;
    await api('POST', '/workflows/' + id + '/webhook/rotate-secret');
    route();
  });

  mount(
    h('div', { class: 'spread' },
      h('h1', {}, isNew ? 'New workflow' : wf.name),
      wf ? h('div', { class: 'row' }, badge(wf.status), h('span', { class: 'muted small' }, 'v' + wf.version),
        h('button', { class: wf.status === 'ENABLED' ? 'ghost' : '', onclick: toggleEnabled }, wf.status === 'ENABLED' ? 'Disable' : 'Enable'),
        h('a', { href: '#/executions?workflowId=' + id }, 'Run history')) : null),
    wf && wf.webhook ? webhookPanel(wf, rotate) : null,
    wf && wf.schedule ? h('div', { class: 'panel small' }, 'Next run: ', h('strong', {}, fmtTime(wf.schedule.nextRunAt)), ' · last run: ', fmtTime(wf.schedule.lastRunAt),
      wf.schedule.active ? '' : h('span', { class: 'muted' }, ' (schedule inactive until the workflow is enabled)')) : null,
    h('div', { class: 'panel stack' }, h('h3', {}, '1. Basics'),
      h('div', { class: 'row' }, field('Name', name), field('Description', description))),
    h('div', { class: 'panel stack' }, h('h3', {}, '2. Trigger — when should this run?'), field('Trigger', triggerType, 'field narrow'), webhookBox, scheduleBox),
    h('div', { class: 'panel stack' }, h('h3', {}, '3. Conditions (optional)'),
      h('p', { class: 'muted small' }, 'Paths start with trigger. (the incoming data) or steps.<key>.output. (results of earlier steps).'), condition),
    h('div', { class: 'panel stack' }, h('h3', {}, '4. Actions — what should happen?'),
      h('p', { class: 'muted small' }, 'Use {{trigger.field}} or {{steps.key.output.field}} in any text to insert data.'),
      actionsBox,
      h('button', { type: 'button', class: 'ghost', onclick: () => { actions = readActions(); actions.push({ key: '', type: 'NOTIFY', config: {} }); renderActions(); } }, '+ Add step'),
      h('div', { class: 'row' }, field('When a step fails permanently', policy, 'field'))),
    h('div', { class: 'row end' }, wf ? h('button', { class: 'danger', onclick: remove }, 'Delete') : null, h('button', { onclick: save }, isNew ? 'Create workflow' : 'Save new version')),
    wf ? h('div', { class: 'panel stack' }, h('h3', {}, 'Test run'), h('p', { class: 'muted small' }, 'Runs the saved version now with this JSON as the trigger data (works while disabled).'), payload, h('div', { class: 'row end' }, h('button', { onclick: runNow }, 'Run now'))) : null,
  );
}

function webhookPanel(wf, rotate) {
  const w = wf.webhook;
  const example = w.authMode === 'HMAC'
    ? `body='{"email":"customer@example.com","name":"Asha"}'\nts=$(date +%s)\nsig=$(printf '%s.%s' "$ts" "$body" | openssl dgst -sha256 -hmac "$SECRET" | sed 's/^.* //')\ncurl -X POST '${w.url}' \\\n  -H 'Content-Type: application/json' -H "X-TAP-Timestamp: $ts" \\\n  -H "X-TAP-Signature: sha256=$sig" -H 'Idempotency-Key: delivery-001' -d "$body"`
    : `curl -X POST '${w.url}' -H 'Content-Type: application/json' -d '{"email":"customer@example.com"}'`;
  return h('div', { class: 'panel stack' }, h('h3', {}, 'Webhook endpoint'),
    h('div', { class: 'mono secret' }, w.url),
    w.signingSecret ? h('details', {}, h('summary', {}, 'Show signing secret'), h('div', { class: 'mono secret' }, w.signingSecret),
      h('button', { class: 'ghost small', onclick: rotate }, 'Rotate secret')) : null,
    h('p', { class: 'muted small' }, w.authMode === 'HMAC'
      ? 'Requests must carry X-TAP-Timestamp and X-TAP-Signature (HMAC-SHA256 of "timestamp.body"). GitHub webhooks signed with this secret (X-Hub-Signature-256) are accepted as well.'
      : 'Anyone with this URL can trigger the workflow. Keep it private.'),
    h('details', {}, h('summary', {}, 'Example request'), h('pre', {}, example)));
}

// ---------------------------------------------------------------- executions

async function executionsView(params) {
  const status = params.get('status') || '';
  const workflowId = params.get('workflowId') || '';
  const q = new URLSearchParams({ size: '50' });
  if (status) q.set('status', status);
  if (workflowId) q.set('workflowId', workflowId);
  const data = await api('GET', '/executions?' + q);
  const filter = h('select', { onchange: (e) => { const p = new URLSearchParams(params); if (e.target.value) p.set('status', e.target.value); else p.delete('status'); location.hash = '#/executions?' + p; } },
    h('option', { value: '' }, 'All statuses'), ['RUNNING', 'WAITING', 'COMPLETED', 'FAILED', 'CANCELLED'].map(s => h('option', { value: s, selected: s === status }, s)));
  mount(
    h('div', { class: 'spread' }, h('h1', {}, 'Runs'), h('div', { class: 'row' }, filter, h('button', { class: 'ghost', onclick: () => route() }, 'Refresh'))),
    h('div', { class: 'panel' }, data.items.length === 0 ? h('div', { class: 'empty' }, 'No runs match.') : h('table', {},
      h('thead', {}, h('tr', {}, ['Workflow', 'Trigger', 'Status', 'Steps', 'Started', 'Duration'].map(t => h('th', {}, t)))),
      h('tbody', {}, data.items.map(e => h('tr', { class: 'clickable', onclick: () => { location.hash = '#/executions/' + e.id; } },
        h('td', {}, e.workflowName, h('span', { class: 'muted small' }, ' v' + e.workflowVersion)),
        h('td', {}, e.triggerType),
        h('td', {}, badge(e.status), e.errorMessage ? h('div', { class: 'muted small' }, e.errorMessage) : null),
        h('td', {}, e.actionsCompleted + '/' + e.actionsTotal),
        h('td', { class: 'small' }, fmtTime(e.createdAt)),
        h('td', {}, fmtMs(e.durationMs))))))),
    h('p', { class: 'muted small' }, data.total + ' runs in total'));
}

async function executionDetailView(id) {
  const e = await api('GET', '/executions/' + id);
  const retry = guard(async () => { await api('POST', '/executions/' + id + '/retry'); toast('Retrying failed steps'); route(); });
  const cancel = guard(async () => { await api('POST', '/executions/' + id + '/cancel'); toast('Run cancelled'); route(); });
  const active = ['PENDING', 'RUNNING', 'WAITING'].includes(e.status);
  mount(
    h('div', { class: 'spread' },
      h('h1', {}, e.workflowName, ' ', h('span', { class: 'muted small' }, 'run ' + e.id.slice(0, 8))),
      h('div', { class: 'row' }, badge(e.status),
        e.status === 'FAILED' ? h('button', { onclick: retry }, 'Retry failed steps') : null,
        active ? h('button', { class: 'danger', onclick: cancel }, 'Cancel') : null,
        h('button', { class: 'ghost', onclick: () => route() }, 'Refresh'))),
    h('div', { class: 'grid' }, card('Trigger', e.triggerType), card('Started', fmtTime(e.startedAt)), card('Finished', fmtTime(e.finishedAt)), card('Duration', fmtMs(e.durationMs))),
    e.errorMessage ? h('div', { class: 'panel' }, h('strong', {}, 'Result: '), e.errorMessage) : null,
    h('div', { class: 'panel' }, h('h3', {}, 'Steps'), h('ul', { class: 'timeline' }, e.actions.map(a => h('li', { class: a.status },
      h('div', { class: 'spread' }, h('strong', {}, a.key, ' ', h('span', { class: 'muted small' }, a.type)), h('span', {}, badge(a.status), ' ', h('span', { class: 'muted small' }, fmtMs(a.durationMs)))),
      h('div', { class: 'muted small' }, 'attempt ' + a.attempt + ' of ' + a.maxAttempts, a.nextAttemptAt ? ' · next attempt ' + fmtTime(a.nextAttemptAt) : ''),
      a.errorMessage ? h('div', { class: 'small' }, badge(a.errorCategory), ' ', a.errorMessage) : null,
      a.attempts && a.attempts.length > 1 ? h('details', {}, h('summary', {}, 'Attempt history'), h('table', {}, h('tbody', {}, a.attempts.map(t => h('tr', {},
        h('td', {}, '#' + t.attempt), h('td', {}, badge(t.outcome)), h('td', { class: 'small' }, fmtTime(t.finishedAt)), h('td', { class: 'small' }, t.errorMessage || '')))))) : null,
      a.output ? h('details', {}, h('summary', {}, 'Output'), h('pre', {}, json(a.output))) : null)))),
    h('div', { class: 'panel' }, h('h3', {}, 'Trigger data'), h('pre', {}, json(e.triggerPayload)),
      h('p', { class: 'muted small' }, 'Event id: ', h('span', { class: 'mono' }, e.triggerEventId), ' · secrets are masked.')));
  if (active) { clearTimeout(executionDetailView.timer); executionDetailView.timer = setTimeout(() => { if (location.hash === '#/executions/' + id) route(); }, 2000); }
}

// ---------------------------------------------------------------- inbox, integrations, settings

async function inboxView() {
  const [notes, tasks, records] = await Promise.all([api('GET', '/notifications'), api('GET', '/tasks'), api('GET', '/records')]);
  const out = h('div', { class: 'stack' });
  const done = guard(async (id) => { await api('POST', '/tasks/' + id + '/done'); route(); });
  const read = guard(async (id) => { await api('POST', '/notifications/' + id + '/read'); route(); });
  mount(
    h('h1', {}, 'Inbox'),
    h('div', { class: 'panel' }, h('h3', {}, 'Notifications'), notes.length === 0 ? h('p', { class: 'muted' }, 'No notifications.') :
      h('table', {}, h('tbody', {}, notes.map(n => h('tr', {}, h('td', {}, badge(n.level)), h('td', {}, h('strong', {}, n.title), h('div', { class: 'small' }, n.body || '')),
        h('td', { class: 'small muted' }, fmtTime(n.createdAt)), h('td', {}, n.readAt ? '' : h('button', { class: 'ghost small', onclick: () => read(n.id) }, 'Mark read'))))))),
    h('div', { class: 'panel' }, h('h3', {}, 'Open tasks'), tasks.length === 0 ? h('p', { class: 'muted' }, 'No open tasks.') :
      h('table', {}, h('tbody', {}, tasks.map(t => h('tr', {}, h('td', {}, h('strong', {}, t.title), h('div', { class: 'small muted' }, t.details || '')),
        h('td', { class: 'small' }, t.dueDate ? 'due ' + t.dueDate : ''), h('td', {}, h('button', { class: 'ghost small', onclick: () => done(t.id) }, 'Done'))))))),
    h('div', { class: 'panel' }, h('h3', {}, 'Saved data'), records.collections.length === 0 ? h('p', { class: 'muted' }, 'No records yet.') :
      h('div', { class: 'row' }, records.collections.map(c => h('button', { class: 'ghost small', onclick: guard(async () => {
        const r = await api('GET', '/records?collection=' + encodeURIComponent(c.name));
        out.replaceChildren(...r.items.map(i => h('pre', {}, json(i.data))));
      }) }, c.name + ' (' + c.count + ')'))), out));
}

async function integrationsView() {
  const list = await api('GET', '/integrations');
  const name = h('input', { placeholder: 'e.g. crm-api' });
  const kind = h('select', {}, h('option', { value: 'HTTP_BEARER' }, 'Bearer token'), h('option', { value: 'HTTP_BASIC' }, 'Basic auth'), h('option', { value: 'HTTP_HEADER' }, 'Custom header'));
  const a = h('input', {}); const b = h('input', { type: 'password' });
  const la = h('label', {}); const lb = h('label', {});
  const sync = () => {
    const [x, y] = { HTTP_BEARER: ['Token', null], HTTP_BASIC: ['Username', 'Password'], HTTP_HEADER: ['Header name', 'Header value'] }[kind.value];
    la.textContent = x; lb.textContent = y || ''; b.hidden = !y; lb.hidden = !y;
    a.type = kind.value === 'HTTP_BEARER' ? 'password' : 'text';
  };
  kind.addEventListener('change', sync); sync();
  const create = guard(async () => {
    const secret = kind.value === 'HTTP_BEARER' ? { token: a.value } : kind.value === 'HTTP_BASIC' ? { username: a.value, password: b.value } : { header: a.value, value: b.value };
    await api('POST', '/integrations', { name: name.value, kind: kind.value, secret });
    toast('Connection saved (encrypted)'); route();
  });
  const del = guard(async (id) => { if (confirm('Delete this connection? Workflows using it will fail.')) { await api('DELETE', '/integrations/' + id); route(); } });
  mount(
    h('h1', {}, 'Integrations'),
    h('p', { class: 'muted' }, 'Credentials for external APIs. They are encrypted at rest, never shown again, and referenced from HTTP request steps by name.'),
    h('div', { class: 'panel' }, list.length === 0 ? h('p', { class: 'muted' }, 'No connections yet.') : h('table', {}, h('tbody', {}, list.map(i => h('tr', {},
      h('td', {}, h('strong', {}, i.name)), h('td', {}, i.kind), h('td', { class: 'mono' }, i.secret), h('td', { class: 'small muted' }, fmtTime(i.createdAt)),
      h('td', {}, h('button', { class: 'ghost small', onclick: () => del(i.id) }, 'Delete'))))))),
    h('div', { class: 'panel stack' }, h('h3', {}, 'Add connection'),
      h('div', { class: 'row' }, field('Name', name), field('Type', kind)),
      h('div', { class: 'row' }, h('div', { class: 'field' }, la, a), h('div', { class: 'field' }, lb, b)),
      h('div', { class: 'row end' }, h('button', { onclick: create }, 'Save connection'))));
}

async function settingsView() {
  const keys = await api('GET', '/auth/api-keys');
  const keyName = h('input', { placeholder: 'e.g. CI pipeline' });
  const created = h('div');
  const createKey = guard(async () => {
    const k = await api('POST', '/auth/api-keys', { name: keyName.value });
    created.replaceChildren(h('p', {}, 'Copy this key now — it will not be shown again:'), h('div', { class: 'mono secret' }, k.key));
  });
  const revoke = guard(async (id) => { await api('DELETE', '/auth/api-keys/' + id); route(); });
  const wsName = h('input', { placeholder: 'Team workspace name' });
  const createWs = guard(async () => { const w = await api('POST', '/workspaces', { name: wsName.value }); state.workspaceId = w.id; localStorage.setItem('tap.workspace', w.id); await loadSession(); route(); });
  const memberEmail = h('input', { type: 'email', placeholder: 'colleague@example.com' });
  const memberRole = h('select', {}, ['VIEWER', 'EDITOR', 'ADMIN'].map(r => h('option', { value: r }, r)));
  const addMember = guard(async () => { await api('POST', '/workspaces/' + state.workspaceId + '/members', { email: memberEmail.value, role: memberRole.value }); toast('Member added'); route(); });
  const ws = state.workspaceId ? await api('GET', '/workspaces/' + state.workspaceId) : null;
  mount(
    h('h1', {}, 'Settings'),
    h('div', { class: 'panel stack' }, h('h3', {}, 'Account'), h('p', {}, state.user.displayName, ' · ', state.user.email, ' · ', badge(state.user.platformRole))),
    ws ? h('div', { class: 'panel stack' }, h('h3', {}, 'Workspace: ' + ws.name),
      h('table', {}, h('tbody', {}, ws.members.map(m => h('tr', {}, h('td', {}, m.displayName), h('td', {}, m.email), h('td', {}, badge(m.role)))))),
      h('div', { class: 'row' }, field('Invite existing user by email', memberEmail), field('Role', memberRole, 'field narrow'), h('button', { onclick: addMember }, 'Add')),
      h('p', { class: 'muted small' }, 'Monthly execution allowance: ' + ws.monthlyExecutionLimit)) : null,
    h('div', { class: 'panel stack' }, h('h3', {}, 'New workspace'), h('div', { class: 'row' }, field('Name', wsName), h('button', { onclick: createWs }, 'Create'))),
    h('div', { class: 'panel stack' }, h('h3', {}, 'API keys'),
      h('p', { class: 'muted small' }, 'Send as header X-API-Key to call the REST API at /api. A key is limited to the workspace it was created in.'),
      keys.length ? h('table', {}, h('tbody', {}, keys.map(k => h('tr', {}, h('td', {}, k.name), h('td', { class: 'mono' }, k.prefix + '…'),
        h('td', { class: 'small muted' }, 'last used ' + fmtTime(k.lastUsedAt)), h('td', {}, k.revoked ? badge('REVOKED') : h('button', { class: 'ghost small', onclick: () => revoke(k.id) }, 'Revoke')))))) : null,
      h('div', { class: 'row' }, field('Key name', keyName), h('button', { onclick: createKey }, 'Create key')), created));
}

// ---------------------------------------------------------------- router

async function route() {
  const [path, query] = (location.hash.slice(1) || '/workflows').split('?');
  const params = new URLSearchParams(query || '');
  if (path === '/login' || path === '/register') return authView(path.slice(1));
  if (!state.token) { location.hash = '#/login'; return; }
  document.getElementById('topbar').hidden = false;
  document.querySelectorAll('.nav a').forEach(a => a.classList.toggle('active', path.startsWith(a.getAttribute('href').slice(1))));
  try {
    if (!state.user) await loadSession();
    const parts = path.split('/').filter(Boolean);
    if (parts[0] === 'dashboard') return await dashboardView();
    if (parts[0] === 'workflows' && parts[1]) return await workflowEditorView(parts[1]);
    if (parts[0] === 'executions' && parts[1]) return await executionDetailView(parts[1]);
    if (parts[0] === 'executions') return await executionsView(params);
    if (parts[0] === 'inbox') return await inboxView();
    if (parts[0] === 'integrations') return await integrationsView();
    if (parts[0] === 'settings') return await settingsView();
    return await workflowsView();
  } catch (e) {
    mount(h('div', { class: 'panel' }, h('h3', {}, 'Something went wrong'), h('p', {}, e.message)));
  }
}

document.addEventListener('DOMContentLoaded', () => {
  document.getElementById('logout').addEventListener('click', logout);
  document.getElementById('workspace-select').addEventListener('change', (e) => {
    state.workspaceId = e.target.value;
    localStorage.setItem('tap.workspace', state.workspaceId);
    route();
  });
  window.addEventListener('hashchange', route);
  route();
});
