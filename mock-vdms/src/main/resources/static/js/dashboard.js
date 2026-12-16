// Mock VDMS dashboard: polls the mock's API every 2 s and shows the current configuration's assets
// and points. Names and values come from the OPC UA server, so they reach the page as text
// (textContent), never as HTML; only the fixed icons below are markup.

const POLL_MS = 2000;
const STALE_MS = 10000;

// ---------------------------------------------------------------- icons (trusted markup)
const ICONS = {
  overview: '<svg class="kind" viewBox="0 0 24 24" aria-hidden="true"><rect x="3" y="3" width="7" height="7" rx="1.5"/><rect x="14" y="3" width="7" height="7" rx="1.5"/><rect x="3" y="14" width="7" height="7" rx="1.5"/><rect x="14" y="14" width="7" height="7" rx="1.5"/></svg>',
  device: '<svg class="kind" viewBox="0 0 24 24" aria-hidden="true"><rect x="5" y="5" width="14" height="14" rx="3"/><rect x="9.5" y="9.5" width="5" height="5" rx="1"/><path d="M9 2v3M15 2v3M9 19v3M15 19v3M2 9h3M2 15h3M19 9h3M19 15h3"/></svg>',
  folder: '<svg class="kind" viewBox="0 0 24 24" aria-hidden="true"><path d="M3 7.5A2.5 2.5 0 0 1 5.5 5H9l2 2h7.5A2.5 2.5 0 0 1 21 9.5v7a2.5 2.5 0 0 1-2.5 2.5h-13A2.5 2.5 0 0 1 3 16.5z"/></svg>',
  good: '<svg class="status-icon s-good" viewBox="0 0 16 16" aria-hidden="true"><circle cx="8" cy="8" r="7" fill="currentColor"/><path d="M4.8 8.2 7 10.3l4.2-4.6" fill="none" stroke="#fff" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"/></svg>',
  warning: '<svg class="status-icon s-warning" viewBox="0 0 16 16" aria-hidden="true"><path d="M8 1.2 15.2 14.3H.8z" fill="currentColor" stroke="currentColor" stroke-linejoin="round"/><path d="M8 5.8v3.6" stroke="#0b0b0b" stroke-width="1.6" stroke-linecap="round"/><circle cx="8" cy="11.8" r=".95" fill="#0b0b0b"/></svg>',
  critical: '<svg class="status-icon s-critical" viewBox="0 0 16 16" aria-hidden="true"><circle cx="8" cy="8" r="7" fill="currentColor"/><path d="m5.6 5.6 4.8 4.8m0-4.8-4.8 4.8" stroke="#fff" stroke-width="1.8" stroke-linecap="round"/></svg>',
  none: '<svg class="status-icon s-none" viewBox="0 0 16 16" aria-hidden="true"><circle cx="8" cy="8" r="6.2" fill="none" stroke="currentColor" stroke-width="1.6"/><path d="M5.5 8h5" stroke="currentColor" stroke-width="1.6" stroke-linecap="round"/></svg>',
  paused: '<svg class="status-icon s-none" viewBox="0 0 16 16" aria-hidden="true"><circle cx="8" cy="8" r="6.2" fill="none" stroke="currentColor" stroke-width="1.6"/><path d="M6.4 5.6v4.8M9.6 5.6v4.8" stroke="currentColor" stroke-width="1.6" stroke-linecap="round"/></svg>',
  sun: '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="12" r="4"/><path d="M12 2v2M12 20v2M4.9 4.9l1.4 1.4M17.7 17.7l1.4 1.4M2 12h2M20 12h2M4.9 19.1l1.4-1.4M17.7 6.3l1.4-1.4"/></svg>',
  moon: '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M20 14.5A8 8 0 0 1 9.5 4a8 8 0 1 0 10.5 10.5z"/></svg>',
  close: '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M6 6l12 12M18 6 6 18"/></svg>',
};

function icon(name) {
  const t = document.createElement('template');
  t.innerHTML = ICONS[name].trim();
  return t.content.firstChild;
}

/** Builds an element. `text` sets textContent; `on…` adds a listener; children may be nodes or strings. */
function h(tag, props = {}, ...kids) {
  const el = document.createElement(tag);
  for (const [k, v] of Object.entries(props)) {
    if (v == null || v === false) continue;
    if (k === 'class') el.className = v;
    else if (k === 'text') el.textContent = v;
    else if (k === 'style') el.style.cssText = v;
    else if (k.startsWith('on')) el.addEventListener(k.slice(2), v);
    else el.setAttribute(k, v === true ? '' : String(v));
  }
  for (const kid of kids.flat(Infinity)) if (kid != null && kid !== false) el.append(kid);
  return el;
}

const SVG_NS = 'http://www.w3.org/2000/svg';
function s(tag, attrs = {}, text) {
  const el = document.createElementNS(SVG_NS, tag);
  for (const [k, v] of Object.entries(attrs)) if (v != null) el.setAttribute(k, String(v));
  if (text != null) el.textContent = text;
  return el;
}

// ---------------------------------------------------------------- formatting
const INT_TYPES = new Set(['SByte', 'Byte', 'Int16', 'UInt16', 'Int32', 'UInt32', 'Int64', 'UInt64', 'Integer', 'UInteger']);
const NUM_RE = /^-?(\d+\.?\d*|\.\d+)([eE][+-]?\d+)?$/;
const nf = (digits) => new Intl.NumberFormat(undefined, { maximumFractionDigits: digits });

function formatNumber(n, type) {
  if (INT_TYPES.has(type) && Number.isInteger(n)) return nf(0).format(n);
  const a = Math.abs(n);
  return nf(a >= 100 ? 1 : a >= 1 ? 2 : a === 0 ? 0 : 3).format(n);
}

function formatCount(n) { return nf(0).format(n); }

/** What a value is and how to show it. */
function describe(p) {
  const v = p.value;
  const type = p.data_type || '';
  const cut = p.value_length != null && v != null && p.value_length > v.length;
  if (v == null) return { kind: 'empty', text: '—' };
  if (type === 'Boolean' && (v === 'true' || v === 'false')) return { kind: 'bool', on: v === 'true', text: v === 'true' ? 'True' : 'False' };
  if (NUM_RE.test(v)) {
    if (INT_TYPES.has(type) && /^-?\d+$/.test(v)) return { kind: 'number', num: Number(v), text: BigInt(v).toLocaleString() };
    const n = Number(v);
    return { kind: 'number', num: n, text: formatNumber(n, type) };
  }
  if (v.startsWith('[')) {
    if (!cut) {
      try { return { kind: 'text', text: arrayLabel(JSON.parse(v), type) }; } catch (e) { /* not JSON: show as text */ }
    } else {
      return { kind: 'text', text: `Array · ${formatCount(p.value_length)} characters` };
    }
  }
  if (v.startsWith('{') && !cut) {
    try {
      const fields = Object.entries(JSON.parse(v));
      if (fields.length <= 4 && fields.every(([, x]) => x === null || typeof x !== 'object')) {
        return { kind: 'text', text: fields.map(([k, x]) => `${k} ${typeof x === 'number' ? formatNumber(x) : x}`).join(' · ') };
      }
      return { kind: 'text', text: `Structure · ${fields.length} fields` };
    } catch (e) { /* not JSON */ }
  }
  if (/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}/.test(v)) {
    const d = new Date(v);
    if (!Number.isNaN(d.getTime())) return { kind: 'text', text: d.toLocaleString() };
  }
  if (v === '') return { kind: 'text', text: '(empty)' };
  return { kind: 'text', text: cut ? `${v.slice(0, 120)}…` : v };
}

function arrayLabel(arr, type) {
  if (!arr.length) return 'Empty array';
  const dims = [];
  for (let x = arr; Array.isArray(x); x = x[0]) dims.push(x.length);
  if (dims.length > 1) return `Array ${dims.join(' × ')}`;
  const shown = arr.slice(0, 3).map((x) => (typeof x === 'number' ? formatNumber(x, type) : x === '' ? '""' : String(x)));
  return `${shown.join(', ')}${arr.length > 3 ? ', …' : ''}  (${arr.length} items)`;
}

function ago(ms) {
  if (ms == null) return '—';
  const sec = Math.max(0, Math.round((Date.now() - Number(ms)) / 1000));
  if (sec < 5) return 'just now';
  if (sec < 60) return `${sec} s ago`;
  const min = Math.round(sec / 60);
  if (min < 60) return `${min} min ago`;
  const hr = Math.round(min / 60);
  if (hr < 48) return `${hr} h ago`;
  return new Date(Number(ms)).toLocaleDateString();
}

const timeText = (ms) => (ms == null ? '—' : new Date(Number(ms)).toLocaleString());

/** "Changed <time> (<how long ago>)"; an old change shows its date once. */
function changedText(ms) {
  if (ms == null) return 'No source time';
  const recent = Date.now() - Number(ms) < 48 * 3600 * 1000;
  return recent ? `Changed ${timeText(ms)} (${ago(ms)})` : `Changed ${timeText(ms)}`;
}

/** OPC UA quality as a level, a word and the full status name. */
function quality(p) {
  const code = p.status_code;
  if (!code) return { level: 'none', label: 'No data', title: 'No reading received yet' };
  if (code.startsWith('Good')) return { level: 'good', label: 'Good', title: code };
  if (code.startsWith('Uncertain')) return { level: 'warning', label: 'Uncertain', title: code };
  return { level: 'critical', label: 'Bad', title: code };
}
const RANK = { good: 0, none: 1, warning: 2, critical: 3 };

function statusChip(p, full = false) {
  if (!p._active) return h('span', { class: 'chip', title: 'Monitoring is switched off for this point' }, icon('paused'), h('span', { text: 'Paused' }));
  const q = quality(p);
  return h('span', { class: 'chip', title: q.title }, icon(q.level), h('span', { text: full ? q.title : q.label }));
}

const pointName = (p) => p.display_name || p.name || '(unnamed)';
const assetName = (a) => a.user_data_name || a.node_info?.displayName || a.name || '(unnamed)';

// ---------------------------------------------------------------- state
const state = {
  configs: [],
  current: null,
  client: null,
  configId: null,
  assets: [],
  assetById: new Map(),
  pointById: new Map(),
  selected: 'overview',
  search: '',
  scope: null, // added | devices | all; chosen on the first load: added when an asset is active
  quality: 'all',
  showInactive: false,
  pointView: 'tiles',
  assetHistory: {},
  drawer: { id: null, detail: null, history: [], view: 'chart', hoverIndex: null },
  lastOk: 0,
  error: null,
  busy: false,
};

async function api(url) {
  const r = await fetch(url, { headers: { Accept: 'application/json' } });
  if (!r.ok) {
    let message = `${r.status} ${r.statusText}`;
    try { message = (await r.json()).error || message; } catch (e) { /* no JSON body */ }
    throw new Error(message);
  }
  return r.json();
}

function setAssets(list) {
  state.assets = list;
  state.assetById = new Map(list.map((a) => [a.id, a]));
  state.pointById = new Map();
  for (const a of list) {
    for (const p of a.points) {
      p._asset = a;
      p._active = p.is_active && a.is_active;
      state.pointById.set(p.id, p);
    }
  }
}

async function poll() {
  if (state.busy) return;
  state.busy = true;
  try {
    const cfg = await api('/api/opcua/configurations');
    state.configs = cfg.configurations || [];
    state.current = cfg.current;
    state.client = cfg.client || null;
    if (!state.configs.some((c) => c.id === state.configId)) {
      state.configId = cfg.current || state.configs[0]?.id || null;
    }
    if (state.configId) {
      setAssets(await api(`/api/opcua/configurations/${encodeURIComponent(state.configId)}/assets`));
      if (!state.scope) setScope(added().length ? 'added' : 'devices');
      if (state.selected !== 'overview' && state.assetById.has(state.selected)) {
        state.assetHistory = await api(`/api/opcua/assets/${encodeURIComponent(state.selected)}/history?limit=60`);
      }
      if (state.drawer.id && state.pointById.has(state.drawer.id)) {
        state.drawer.history = await api(`/api/opcua/attributes/${encodeURIComponent(state.drawer.id)}/history?limit=300`);
      }
    } else {
      setAssets([]);
    }
    state.lastOk = Date.now();
    state.error = null;
  } catch (e) {
    state.error = e.message || String(e);
  } finally {
    state.busy = false;
    render();
  }
}

// ---------------------------------------------------------------- filters
function searchHit(...texts) {
  const q = state.search.trim().toLowerCase();
  return !q || texts.some((t) => t && String(t).toLowerCase().includes(q));
}

function qualityHit(p) {
  if (state.quality === 'all') return true;
  const good = quality(p).level === 'good';
  return state.quality === 'good' ? good : !good;
}

/** The points of an asset that pass the filters. A search that names the asset shows all its points. */
function visiblePoints(a) {
  const assetHit = searchHit(assetName(a), a.name, a.browse_path);
  return a.points.filter((p) => (state.showInactive || p._active) && qualityHit(p)
    && (assetHit || searchHit(pointName(p), p.name, p.description)));
}

function assetVisible(a) {
  return visiblePoints(a).length > 0 || (searchHit(assetName(a), a.name) && state.quality === 'all');
}

const devices = () => state.assets.filter((a) => a.category === 'device').sort((x, y) => assetName(x).localeCompare(assetName(y)));
const others = () => state.assets.filter((a) => a.category !== 'device');
/** The folders of the configurations (active assets), whose onboarded variables the client monitors. */
const added = () => state.assets.filter((a) => a.is_active).sort((x, y) => assetName(x).localeCompare(assetName(y)));

function setScope(scope) {
  state.scope = scope;
  document.querySelectorAll('[data-scope]').forEach((x) => x.setAttribute('aria-pressed', String(x.dataset.scope === scope)));
}

function worst(points) {
  let level = 'good';
  for (const p of points) {
    if (!p._active) continue;
    const l = quality(p).level;
    if (RANK[l] > RANK[level]) level = l;
  }
  return level;
}

function qualitySummary(points) {
  const active = points.filter((p) => p._active);
  const notGood = active.filter((p) => quality(p).level !== 'good').length;
  if (!active.length) return { level: 'none', text: 'All points paused' };
  if (!notGood) return { level: 'good', text: active.length === 1 ? '1 point, good' : `All ${active.length} points good` };
  return { level: worst(active), text: `${notGood} of ${active.length} not good` };
}

// ---------------------------------------------------------------- render
function render() {
  const focused = document.activeElement?.closest?.('[data-key]')?.dataset.key;
  const drawer = document.getElementById('drawer');
  const drawerScroll = drawer.scrollTop;

  renderTopbar();
  renderKpis();
  renderSidebar();
  renderContent();
  renderDrawer();

  drawer.scrollTop = drawerScroll;
  if (focused) document.querySelector(`[data-key="${CSS.escape(focused)}"]`)?.focus({ preventScroll: true });
}

function currentConfig() {
  return state.configs.find((c) => c.id === state.configId) || null;
}

// The client is on another server than this configuration's (moved in its own page).
function onOtherServer(cfg) {
  const client = state.client;
  return Boolean(cfg && client && cfg.other_server);
}

// Icon and label of a configuration's connection, for the pill and the KPI tile.
function connection(cfg) {
  if (onOtherServer(cfg)) return [icon('warning'), h('span', { text: 'Other server' })];
  if (cfg.is_connected) return [icon('good'), h('span', { text: 'Connected' })];
  return [icon('critical'), h('span', { text: 'Disconnected' })];
}

function renderTopbar() {
  const cfg = currentConfig();
  const select = document.getElementById('configSelect');
  const name = document.getElementById('configName');
  if (state.configs.length > 1) {
    select.hidden = false;
    name.textContent = '';
    if (document.activeElement !== select) {
      select.replaceChildren(...state.configs.map((c) => h('option', { value: c.id, text: c.name })));
      select.value = state.configId;
    }
  } else {
    select.hidden = true;
    name.textContent = cfg ? cfg.name : 'No OPC UA server';
  }
  const pill = document.getElementById('connPill');
  if (!cfg) pill.replaceChildren();
  else pill.replaceChildren(...connection(cfg));
  pill.hidden = !cfg;
  document.getElementById('endpoint').textContent = cfg ? cfg.endpoint_url : '';

  const updated = document.getElementById('updated');
  const stale = state.error || !state.lastOk || Date.now() - state.lastOk > STALE_MS;
  updated.className = `updated${stale ? ' stale' : ''}`;
  updated.replaceChildren(h('i', { class: 'live', 'aria-hidden': 'true' }),
    state.lastOk ? `Updated ${ago(state.lastOk)}` : 'Loading…');

  const banner = document.getElementById('banner');
  const elsewhere = !state.error && onOtherServer(cfg);
  banner.hidden = !state.error && !elsewhere;
  banner.classList.toggle('warn', elsewhere);
  if (state.error) {
    banner.replaceChildren(icon('critical'), h('span', {
      text: `The mock VDMS does not answer (${state.error}). ${state.lastOk ? 'Showing the last data received; ' : ''}retrying every 2 s.`,
    }));
  } else if (elsewhere) {
    banner.replaceChildren(icon('warning'), h('span', {},
      'The OPC UA client is connected to ', h('code', { text: state.client.endpoint_url }),
      ' instead of ', h('code', { text: cfg.endpoint_url }),
      '. No readings arrive for this configuration until the client is back on its server. ',
      h('a', { href: '/', text: 'Configurations' }), '.'));
  }
  document.getElementById('content').classList.toggle('refreshing', Boolean(state.error && state.lastOk));
}

function kpi(label, value, sub, extra) {
  return h('div', { class: 'kpi' },
    h('div', { class: 'kpi-label', text: label }),
    h('div', { class: 'kpi-value' }, value),
    h('div', { class: 'kpi-sub', text: sub, title: sub }),
    extra);
}

function renderKpis() {
  const cfg = currentConfig();
  const points = [...state.pointById.values()];
  const active = points.filter((p) => p._active);
  const good = active.filter((p) => quality(p).level === 'good').length;
  const noData = active.filter((p) => quality(p).level === 'none').length;
  const pct = active.length ? Math.round((good / active.length) * 1000) / 10 : 0;
  const last = points.reduce((m, p) => Math.max(m, Number(p.timestamp) || 0), 0) || null;
  const meterClass = pct >= 95 ? '' : pct >= 80 ? ' warn' : ' bad';

  document.getElementById('kpis').replaceChildren(
    kpi('OPC UA server',
      cfg ? connection(cfg) : 'None',
      cfg ? cfg.name : 'Add one in Configurations'),
    kpi('Assets added', formatCount(added().length),
      `${formatCount(devices().length)} devices · ${formatCount(state.assets.length)} assets onboarded`),
    kpi('Points monitored', formatCount(active.length),
      `${formatCount(points.length)} onboarded · ${formatCount(points.length - active.length)} paused`),
    kpi('Good quality', active.length ? `${nf(1).format(pct)}%` : '—',
      `${formatCount(active.length - good - noData)} not good · ${formatCount(noData)} without data`,
      h('div', { class: `meter-thin${meterClass}`, role: 'img', 'aria-label': `${pct}% of active points have good quality` },
        h('i', { style: `width:${pct}%` }))),
    kpi('Last reading', last ? ago(last) : '—', last ? timeText(last) : 'No reading stored yet'),
  );
}

function navItem(key, kind, label, meta, current, onclick) {
  return h('button', { class: 'nav-item', type: 'button', 'data-key': key, 'aria-current': current ? 'true' : 'false', onclick, title: label },
    icon(kind), h('span', { class: 'nav-name', text: label }), h('span', { class: 'nav-meta' }, meta));
}

function assetNav(a) {
  const pts = visiblePoints(a);
  const level = worst(a.points);
  return navItem(`nav:${a.id}`, a.category === 'device' ? 'device' : 'folder', assetName(a),
    [level !== 'good' ? icon(level) : null, formatCount(pts.length)], state.selected === a.id, () => select(a.id));
}

function renderSidebar() {
  const nav = document.getElementById('sidebar');
  const devs = devices().filter(assetVisible);
  const rest = others().filter(assetVisible).sort((x, y) => (x.browse_path || '').localeCompare(y.browse_path || ''));
  const showRest = state.scope === 'all' || state.search.trim();
  const items = [navItem('nav:overview', 'overview', 'Overview', null, state.selected === 'overview', () => select('overview'))];
  if (state.scope === 'added') {
    const chosen = added().filter(assetVisible);
    items.push(h('div', { class: 'nav-group' }, h('span', { text: 'Configured folders' }), h('span', { text: formatCount(chosen.length) })));
    items.push(chosen.length ? chosen.map(assetNav) : h('div', { class: 'nav-empty', text: added().length ? 'No asset matches.' : 'Nothing added yet.' }));
    const a = state.assetById.get(state.selected);
    if (a && !a.is_active) items.push(h('div', { class: 'nav-group' }, h('span', { text: 'Selected' })), assetNav(a));
    nav.replaceChildren(...items.flat());
    return;
  }
  items.push(h('div', { class: 'nav-group' }, h('span', { text: 'Devices' }), h('span', { text: formatCount(devs.length) })));
  items.push(devs.length ? devs.map(assetNav) : h('div', { class: 'nav-empty', text: state.assets.length ? 'No device matches.' : 'Nothing onboarded yet.' }));
  if (showRest) {
    items.push(h('div', { class: 'nav-group' }, h('span', { text: 'Other assets' }), h('span', { text: formatCount(rest.length) })));
    items.push(rest.length ? rest.map(assetNav) : h('div', { class: 'nav-empty', text: 'No asset matches.' }));
  } else if (state.selected !== 'overview' && state.assetById.get(state.selected)?.category !== 'device') {
    const a = state.assetById.get(state.selected);
    if (a) items.push(h('div', { class: 'nav-group' }, h('span', { text: 'Selected' })), assetNav(a));
  }
  nav.replaceChildren(...items.flat());
}

function renderContent() {
  const main = document.getElementById('content');
  if (!state.lastOk) {
    main.replaceChildren(h('div', { class: 'card empty', text: state.error ? 'The mock VDMS does not answer yet. Retrying every 2 s.' : 'Loading…' }));
    return;
  }
  if (!state.configId) {
    main.replaceChildren(h('div', { class: 'card empty' }, 'No OPC UA server is configured yet. ', h('a', { href: '/', text: 'Add one in Configurations' }), '.'));
    return;
  }
  if (!state.assets.length) {
    main.replaceChildren(h('div', { class: 'card empty' }, 'No variable of this configuration is onboarded yet. ', h('a', { href: '/', text: 'Onboard variables in Configurations' }), '.'));
    return;
  }
  const a = state.assetById.get(state.selected);
  main.replaceChildren(...(a ? assetView(a) : overview()));
}

// ---------------------------------------------------------------- overview
function overview() {
  if (state.scope === 'added') {
    const chosen = added().filter(assetVisible);
    return [
      h('div', { class: 'section-title' }, h('h2', { text: 'Added assets' }),
        h('span', { class: 'muted', text: `${chosen.length} of ${added().length} · the folders of the configurations; only their onboarded variables are monitored` })),
      chosen.length ? h('div', { class: 'device-grid' }, chosen.map(deviceCard))
        : h('div', { class: 'card empty' }, added().length ? 'No added asset matches the filters.'
          : ['No folder configured yet. ', h('a', { href: '/', text: 'Add a configuration' }),
            ' and onboard its variables: only those are monitored.']),
    ];
  }
  const devs = devices().filter(assetVisible);
  const out = [h('div', { class: 'section-title' }, h('h2', { text: 'Devices' }),
    h('span', { class: 'muted', text: `${devs.length} of ${devices().length}` }))];
  out.push(devs.length ? h('div', { class: 'device-grid' }, devs.map(deviceCard)) : h('div', { class: 'card empty', text: 'No device matches the filters.' }));

  if (state.scope === 'all' || state.search.trim()) {
    const rest = others().filter(assetVisible).sort((x, y) => (x.browse_path || '').localeCompare(y.browse_path || ''));
    out.push(h('div', { class: 'section-title', style: 'margin-top:8px' }, h('h2', { text: 'Other assets' }),
      h('span', { class: 'muted', text: 'Folders that hold points but are not devices' })));
    out.push(rest.length ? h('div', { class: 'card table-wrap' }, h('table', { class: 'data' },
      h('thead', {}, h('tr', {}, h('th', { text: 'Asset' }), h('th', { text: 'Path' }), h('th', { class: 'num', text: 'Points' }), h('th', { text: 'Quality' }), h('th', { text: 'Last change' }))),
      h('tbody', {}, rest.map((a) => {
        const pts = visiblePoints(a);
        const q = qualitySummary(a.points);
        const changed = a.points.reduce((m, p) => Math.max(m, Number(p.source_timestamp) || 0), 0) || null;
        return h('tr', { class: 'clickable', tabindex: '0', 'data-key': `row:${a.id}`, onclick: () => select(a.id), onkeydown: (e) => { if (e.key === 'Enter') select(a.id); } },
          h('td', {}, h('b', { text: assetName(a) })),
          h('td', { class: 'muted mono', text: (a.browse_path || '').replace(/\/[^/]*$/, '') }),
          h('td', { class: 'num', text: formatCount(pts.length) }),
          h('td', {}, h('span', { class: 'chip' }, icon(q.level), h('span', { text: q.text }))),
          h('td', { class: 'muted', text: ago(changed) }));
      })))) : h('div', { class: 'card empty', text: 'No asset matches the filters.' }));
  }
  return out;
}

function deviceCard(a) {
  const info = a.node_info?.deviceInfo || {};
  const sub = [info.manufacturer, info.model].filter(Boolean).join(' · ') || a.browse_path;
  const numeric = a.points.filter((p) => p._active && describe(p).kind === 'number');
  const readings = [...numeric.filter((p) => p.unit), ...numeric.filter((p) => !p.unit)].slice(0, 4);
  const q = qualitySummary(a.points);
  const changed = a.points.reduce((m, p) => Math.max(m, Number(p.source_timestamp) || 0), 0) || null;
  return h('button', { class: 'card device-card', type: 'button', 'data-key': `card:${a.id}`, onclick: () => select(a.id) },
    h('div', { class: 'dc-head' },
      h('span', { class: 'dc-icon' }, icon('device')),
      h('span', { class: 'dc-title' }, h('b', { text: assetName(a) }), h('small', { text: sub }))),
    h('div', { class: 'dc-desc', text: a.node_info?.description || `${a.points.length === 1 ? '1 point' : `${a.points.length} points`} under ${a.browse_path}` }),
    readings.length ? h('div', { class: 'dc-readings' }, readings.map((p) => h('div', { class: 'dc-reading' },
      h('small', { text: pointName(p) }), h('b', { text: describe(p).text }), p.unit ? h('em', { text: p.unit }) : null))) : null,
    h('div', { class: 'dc-foot' },
      h('span', { class: 'chip' }, icon(q.level), h('span', { text: q.text })),
      h('span', { text: changed ? `Changed ${ago(changed)}` : '' })));
}

// ---------------------------------------------------------------- asset view
const NAMEPLATE = [
  ['manufacturer', 'Manufacturer'], ['model', 'Model'], ['serialNumber', 'Serial number'],
  ['hardwareRevision', 'Hardware revision'], ['softwareRevision', 'Software revision'],
];

function assetView(a) {
  const isDevice = a.category === 'device';
  const pts = visiblePoints(a);
  const q = qualitySummary(a.points);
  const segments = (a.browse_path || '').split('/');
  const info = a.node_info?.deviceInfo;

  const out = [
    h('nav', { class: 'crumbs', 'aria-label': 'Location' },
      h('button', { type: 'button', text: 'Overview', onclick: () => select('overview') }),
      segments.slice(0, -1).map((seg) => [h('span', { text: '/' }), h('span', { text: seg })])),
    h('div', { class: 'card asset-head' },
      h('span', { class: 'dc-icon' }, icon(isDevice ? 'device' : 'folder')),
      h('div', { style: 'min-width:0' },
        h('h1', { text: assetName(a) }),
        a.node_info?.description ? h('p', { text: a.node_info.description }) : null,
        h('div', { class: 'chips' },
          h('span', { class: 'chip' }, h('span', { text: isDevice ? 'Device' : 'Folder' })),
          h('span', { class: 'chip' }, h('span', { text: a.points.length === 1 ? '1 point' : `${formatCount(a.points.length)} points` })),
          h('span', { class: 'chip' }, icon(q.level), h('span', { text: q.text })),
          a.is_active ? null : h('span', { class: 'chip' }, icon('paused'), h('span', { text: 'Asset paused' }))))),
  ];
  if (info && Object.keys(info).length) {
    const known = NAMEPLATE.filter(([k]) => info[k]);
    const extra = Object.keys(info).filter((k) => !NAMEPLATE.some(([n]) => n === k));
    out.push(h('div', { class: 'nameplate', role: 'list', 'aria-label': 'Nameplate' },
      known.map(([k, label]) => h('div', { role: 'listitem' }, h('small', { text: label }), h('b', { text: String(info[k]) }))),
      extra.map((k) => h('div', { role: 'listitem' }, h('small', { text: k }), h('b', { text: String(info[k]) })))));
  }
  out.push(h('div', { class: 'section-title' },
    h('h2', { text: 'Points' }),
    h('span', { class: 'muted', text: pts.length === a.points.length ? `${pts.length}` : `${pts.length} of ${a.points.length}` }),
    h('span', { class: 'spacer' }),
    segmented('Point view', [['tiles', 'Tiles'], ['table', 'Table']], state.pointView, (v) => { state.pointView = v; render(); })));

  if (!pts.length) {
    out.push(h('div', { class: 'card empty', text: 'No point matches the filters.' }));
  } else if (state.pointView === 'table') {
    out.push(pointTable(pts));
  } else {
    out.push(h('div', { class: 'tiles' }, pts.map((p) => tile(p, state.assetHistory[p.id]))));
  }
  return out;
}

function segmented(label, options, value, onchange) {
  return h('div', { class: 'segmented', role: 'group', 'aria-label': label },
    options.map(([v, text]) => h('button', {
      type: 'button', 'aria-pressed': String(v === value), 'data-key': `seg:${label}:${v}`, text, onclick: () => onchange(v),
    })));
}

function tile(p, hist) {
  const d = describe(p);
  const q = quality(p);
  const lo = p.eu_low;
  const hi = p.eu_high;
  const ranged = d.kind === 'number' && lo != null && hi != null && hi > lo;
  const out = ranged && (d.num < lo || d.num > hi);
  let valueEl;
  if (d.kind === 'bool') valueEl = h('span', { class: `bool${d.on ? ' on' : ''}` }, h('i', { 'aria-hidden': 'true' }), d.text);
  else valueEl = [h('b', { class: d.kind === 'text' ? 'text' : null, text: d.text, title: d.kind === 'text' ? d.text : null }), p.unit ? h('em', { text: p.unit }) : null];

  let trend = null;
  if (d.kind === 'number') {
    trend = hist && hist.length >= 2 ? sparkline(hist) : h('div', { class: 'spark-empty', text: hist && hist.length === 1 ? 'No change received yet' : 'Trend appears as readings arrive' });
  }
  return h('button', {
    class: `card tile${p._active ? '' : ' paused'}`, type: 'button', 'data-key': `point:${p.id}`,
    title: p.browse_path, onclick: () => openPoint(p.id),
    'aria-label': `${pointName(p)}: ${d.text}${p.unit ? ` ${p.unit}` : ''}, ${p._active ? q.label : 'paused'}`,
  },
  h('div', { class: 'tile-head' }, h('span', { class: 'tile-name', text: pointName(p) }), statusChip(p)),
  h('div', { class: 'tile-value' }, valueEl),
  trend,
  ranged ? h('div', { class: 'range', title: `Engineering range ${formatNumber(lo)} to ${formatNumber(hi)}${p.unit ? ` ${p.unit}` : ''}` },
    h('span', { text: formatNumber(lo) }),
    h('span', { class: `track${out ? ' out' : ''}` }, h('i', { style: `width:${Math.max(0, Math.min(100, ((d.num - lo) / (hi - lo)) * 100))}%` })),
    h('span', { text: formatNumber(hi) })) : null,
  h('div', { class: 'tile-foot' },
    h('span', { text: p.data_type || '' }),
    out ? h('span', { class: 'chip' }, icon('warning'), h('span', { text: d.num > hi ? 'Above range' : 'Below range' }))
      : h('span', { text: p.source_timestamp ? `Changed ${ago(p.source_timestamp)}` : '' })));
}

function sparkline(samples) {
  const vals = samples.map((x) => x[1]);
  let min = Math.min(...vals);
  let max = Math.max(...vals);
  if (min === max) { min -= 1; max += 1; }
  const t0 = samples[0][0];
  const span = samples[samples.length - 1][0] - t0;
  const X = (sample, i) => (span > 0 ? ((sample[0] - t0) / span) * 100 : (i / (samples.length - 1)) * 100);
  const Y = (v) => 3 + (1 - (v - min) / (max - min)) * 30;
  const pts = samples.map((sample, i) => `${X(sample, i).toFixed(2)},${Y(sample[1]).toFixed(2)}`);
  const svg = s('svg', { viewBox: '0 0 100 36', preserveAspectRatio: 'none' });
  svg.append(s('path', { class: 'area', d: `M${pts.join('L')}L100,36L0,36Z` }), s('path', { class: 'line', d: `M${pts.join('L')}` }));
  const lastIndex = samples.length - 1;
  return h('div', { class: 'spark', 'aria-hidden': 'true' }, svg,
    h('span', { class: 'dot', style: `left:${X(samples[lastIndex], lastIndex)}%;top:${Y(vals[lastIndex])}px` }));
}

function pointTable(pts) {
  return h('div', { class: 'card table-wrap' }, h('table', { class: 'data' },
    h('thead', {}, h('tr', {},
      h('th', { text: 'Point' }), h('th', { class: 'num', text: 'Value' }), h('th', { text: 'Unit' }),
      h('th', { text: 'Quality' }), h('th', { text: 'Changed' }), h('th', { text: 'Type' }))),
    h('tbody', {}, pts.map((p) => {
      const d = describe(p);
      return h('tr', {
        class: `clickable${p._active ? '' : ' paused'}`, tabindex: '0', 'data-key': `prow:${p.id}`,
        onclick: () => openPoint(p.id), onkeydown: (e) => { if (e.key === 'Enter') openPoint(p.id); },
      },
      h('td', { title: p.browse_path }, h('b', { text: pointName(p) })),
      h('td', { class: d.kind === 'number' ? 'num' : null, text: d.text }),
      h('td', { class: 'muted', text: p.unit || '' }),
      h('td', {}, statusChip(p)),
      h('td', { class: 'muted', text: ago(p.source_timestamp) }),
      h('td', { class: 'muted', text: p.data_type || '' }));
    }))));
}

// ---------------------------------------------------------------- point drawer
const ACCESS_BITS = [[1, 'Read'], [2, 'Write'], [4, 'History read'], [8, 'History write'], [16, 'Semantic change'], [32, 'Status write'], [64, 'Timestamp write']];

function accessText(n) {
  if (n == null) return '—';
  const names = ACCESS_BITS.filter(([bit]) => (n & bit) !== 0).map(([, name]) => name);
  return `${names.join(', ') || 'None'} (${n})`;
}

function valueRankText(rank, dims) {
  const names = { '-3': 'Scalar or one dimension', '-2': 'Any', '-1': 'Scalar', 0: 'One or more dimensions', 1: 'One dimension' };
  const base = names[rank] ?? (rank > 1 ? `${rank} dimensions` : String(rank ?? '—'));
  // A dimension of 0 means its length is not fixed, so only fixed lengths are shown.
  return dims && dims.some((n) => n > 0) ? `${base} [${dims.join(' × ')}]` : base;
}

function rangeText(r, unit) {
  if (!r || r.low == null) return null;
  return `${formatNumber(r.low)} to ${formatNumber(r.high)}${unit ? ` ${unit}` : ''}`;
}

async function openPoint(id) {
  state.drawer = { id, detail: null, history: [], view: 'chart', hoverIndex: null };
  updateHash();
  render();
  document.querySelector('[data-key="drawer-close"]')?.focus({ preventScroll: true });
  try {
    const [detail, readings] = await Promise.all([
      api(`/api/opcua/attributes/${encodeURIComponent(id)}`),
      api(`/api/opcua/attributes/${encodeURIComponent(id)}/history?limit=300`),
    ]);
    if (state.drawer.id !== id) return;
    state.drawer.detail = detail;
    state.drawer.history = readings;
  } catch (e) {
    if (state.drawer.id === id) state.drawer.detail = { error: e.message };
  }
  render();
}

function closeDrawer() {
  const id = state.drawer.id;
  if (!id) return;
  state.drawer = { id: null, detail: null, history: [], view: 'chart', hoverIndex: null };
  updateHash();
  render();
  document.querySelector(`[data-key="point:${CSS.escape(id)}"], [data-key="prow:${CSS.escape(id)}"]`)?.focus({ preventScroll: true });
}

function renderDrawer() {
  const drawer = document.getElementById('drawer');
  const scrim = document.getElementById('scrim');
  const p = state.drawer.id ? state.pointById.get(state.drawer.id) : null;
  if (!p) {
    drawer.hidden = true;
    scrim.hidden = true;
    drawer.replaceChildren();
    return;
  }
  drawer.hidden = false;
  scrim.hidden = false;
  const d = describe(p);
  const detail = state.drawer.detail;
  let pendingChart = null; // drawn once the drawer is in the page, so it can measure its width
  const info = detail?.node_info || {};
  const charted = d.kind === 'number' || d.kind === 'bool';

  const body = [
    h('div', {},
      h('div', { class: 'big-value' },
        d.kind === 'bool' ? h('span', { class: `bool${d.on ? ' on' : ''}`, style: 'font-size:28px' }, h('i', { 'aria-hidden': 'true' }), d.text)
          : h('b', { class: d.kind === 'text' ? 'text' : null, text: d.text }),
        p.unit ? h('em', { text: p.unit }) : null),
      h('div', { class: 'big-meta' }, statusChip(p, true),
        h('span', { text: changedText(p.source_timestamp) }))),
  ];

  if (charted) {
    const hist = state.drawer.history || [];
    const view = state.drawer.view;
    const chartBox = h('div', { class: view === 'chart' ? 'chart' : 'history-table' });
    body.push(h('section', { class: 'chart-card', 'aria-label': 'Recent readings' },
      h('div', { class: 'chart-head' },
        h('div', {}, h('h3', { text: 'Recent readings' }),
          h('p', { text: hist.length ? `The last ${formatCount(hist.length)} readings the mock VDMS received since it started. Kept in memory only: MySQL stores the latest value.` : 'Readings are kept from the moment the mock VDMS started; none has arrived for this point yet.' })),
        segmented('Readings view', [['chart', 'Chart'], ['table', 'Table']], view, (v) => { state.drawer.view = v; render(); })),
      chartBox));
    if (view === 'chart') {
      pendingChart = () => drawChart(chartBox, hist, { bool: d.kind === 'bool', unit: p.unit, type: p.data_type, lo: p.eu_low, hi: p.eu_high });
    } else {
      chartBox.append(historyTable(hist, d.kind === 'bool', p));
    }
  }

  if (!charted && detail && !detail.error && detail.value != null) {
    const full = String(detail.value);
    body.push(h('section', {}, h('h3', { class: 'h3', text: full.length > 4000 ? `Value (first 4,000 of ${formatCount(full.length)} characters)` : 'Value' }),
      h('pre', { class: 'value-pre mono', text: full.slice(0, 4000) })));
  }

  const rows = [
    ['Node ID', h('code', { text: detail?.node_id || '…' })],
    ['Browse path', p.browse_path],
    ['Description', p.description || info.description],
    ['Data type', [p.data_type, info.dataTypeNodeId ? ` (${info.dataTypeNodeId})` : ''].join('')],
    ['Value rank', detail ? valueRankText(info.valueRank, info.arrayDimensions) : '…'],
    ['Access', detail ? accessText(info.accessLevel) : '…'],
    ['User access', detail ? accessText(info.userAccessLevel) : '…'],
    ['Historizing', info.historizing == null ? null : info.historizing ? 'Yes, the server keeps history' : 'No'],
    ['Minimum sampling', info.minimumSamplingInterval == null ? null
      : info.minimumSamplingInterval < 0 ? 'Not specified by the server'
        : info.minimumSamplingInterval === 0 ? 'Continuous' : `${formatNumber(info.minimumSamplingInterval)} ms`],
    ['Engineering units', info.engineeringUnits ? `${info.engineeringUnits.displayName} (unit ID ${info.engineeringUnits.unitId})` : null],
    ['EU range', rangeText(info.euRange, p.unit)],
    ['Instrument range', rangeText(info.instrumentRange, p.unit)],
    ['Source time', timeText(p.source_timestamp)],
    ['Stored by VDMS', timeText(p.timestamp)],
    ['Monitoring', p._active ? 'Active: readings are sent to VDMS' : 'Not onboarded: no readings are sent'],
    ['node_key', detail ? h('code', { text: detail.node_key }) : '…'],
  ].filter(([, v]) => v != null && v !== '');
  body.push(h('section', {}, h('h3', { class: 'h3', text: 'Node details' }),
    detail?.error ? h('p', { class: 'muted', text: `Could not load the details: ${detail.error}` }) : null,
    h('dl', { class: 'details' }, rows.map(([k, v]) => [h('dt', { text: k }), h('dd', {}, v)]))));

  drawer.replaceChildren(
    h('div', { class: 'drawer-head' },
      h('div', { style: 'min-width:0' },
        h('h2', { text: pointName(p) }),
        h('p', { text: `${assetName(p._asset)} · ${p.browse_path}` })),
      h('button', { class: 'icon-btn', type: 'button', 'data-key': 'drawer-close', 'aria-label': 'Close details', title: 'Close (Esc)', onclick: closeDrawer }, icon('close'))),
    h('div', { class: 'drawer-body' }, body));
  if (pendingChart) pendingChart();
}

function historyTable(hist, bool, p) {
  if (!hist.length) return h('p', { class: 'muted', text: 'No readings yet.' });
  return h('table', { class: 'data' },
    h('thead', {}, h('tr', {}, h('th', { text: 'Source time' }), h('th', { class: 'num', text: p.unit ? `Value (${p.unit})` : 'Value' }))),
    h('tbody', {}, [...hist].reverse().map(([t, v]) => h('tr', {},
      h('td', { class: 'muted', text: timeText(t) }),
      h('td', { class: 'num', text: bool ? (v ? 'True' : 'False') : formatNumber(v, p.data_type) })))));
}

// ---------------------------------------------------------------- chart (detail drawer)
function niceTicks(min, max, count) {
  const step0 = (max - min) / count;
  const mag = 10 ** Math.floor(Math.log10(step0));
  const err = step0 / mag;
  const step = (err >= 7.5 ? 10 : err >= 3.5 ? 5 : err >= 1.5 ? 2 : 1) * mag;
  const ticks = [];
  for (let v = Math.floor(min / step) * step; v <= Math.ceil(max / step) * step + step / 2; v += step) ticks.push(Number(v.toFixed(12)));
  return { ticks, step };
}

const TIME_STEPS = [1e3, 2e3, 5e3, 1e4, 15e3, 3e4, 6e4, 12e4, 3e5, 6e5, 9e5, 18e5, 36e5, 72e5, 216e5, 432e5, 864e5];

function drawChart(box, samples, opt) {
  if (!box.isConnected) return;
  box.replaceChildren();
  if (!samples.length) {
    box.className = 'chart-empty';
    box.textContent = 'The line appears as readings arrive.';
    return;
  }
  const W = Math.max(280, box.clientWidth);
  const H = 240;
  const m = { l: 56, r: 18, t: 14, b: 30 };
  const iw = W - m.l - m.r;
  const ih = H - m.t - m.b;
  const ts = samples.map((x) => x[0]);
  const vs = samples.map((x) => x[1]);
  let t0 = ts[0];
  let t1 = ts[ts.length - 1];
  if (t1 - t0 < 10000) { t0 = t1 - 10000; }

  let y0; let y1; let yTicks; let yStep = 1;
  if (opt.bool) { y0 = 0; y1 = 1; yTicks = [0, 1]; } else {
    let mn = Math.min(...vs);
    let mx = Math.max(...vs);
    if (mn === mx) { const pad = Math.abs(mn) * 0.1 || 1; mn -= pad; mx += pad; }
    const nt = niceTicks(mn, mx, 4);
    yTicks = nt.ticks; yStep = nt.step; y0 = yTicks[0]; y1 = yTicks[yTicks.length - 1];
  }
  const X = (t) => m.l + ((t - t0) / (t1 - t0)) * iw;
  const Y = (v) => m.t + (1 - (v - y0) / (y1 - y0)) * ih;
  const decimals = Math.max(0, -Math.floor(Math.log10(yStep)));
  const yLabel = (v) => (opt.bool ? (v ? 'True' : 'False') : new Intl.NumberFormat(undefined, { minimumFractionDigits: decimals, maximumFractionDigits: decimals }).format(v));

  const svg = s('svg', { viewBox: `0 0 ${W} ${H}`, role: 'img', tabindex: '0', 'data-key': 'chart',
    'aria-label': `Line chart of the last ${samples.length} readings. Use the arrow keys to step through them.` });
  const grid = s('g', { class: 'grid' });
  for (const v of yTicks) {
    if (v !== y0) grid.append(s('line', { x1: m.l, x2: W - m.r, y1: Y(v), y2: Y(v) }));
    svg.append(s('text', { class: 'tick', x: m.l - 8, y: Y(v) + 4, 'text-anchor': 'end' }, yLabel(v)));
  }
  svg.append(grid);

  const span = t1 - t0;
  const tStep = TIME_STEPS.find((st) => span / st <= 5) || TIME_STEPS[TIME_STEPS.length - 1];
  const fmt = { hour: '2-digit', minute: '2-digit' };
  if (tStep < 6e4) fmt.second = '2-digit';
  for (let t = Math.ceil(t0 / tStep) * tStep; t <= t1; t += tStep) {
    const x = X(t);
    svg.append(s('text', { class: 'tick', x, y: H - 8, 'text-anchor': x > W - 40 ? 'end' : 'middle' }, new Date(t).toLocaleTimeString([], fmt)));
  }
  svg.append(s('line', { class: 'baseline', x1: m.l, x2: W - m.r, y1: m.t + ih, y2: m.t + ih }));

  // Engineering range limits, where they fall inside the plotted values: reference lines with their name and number.
  if (!opt.bool) {
    for (const [v, name] of [[opt.hi, 'EU high'], [opt.lo, 'EU low']]) {
      if (v != null && v > y0 && v < y1) {
        svg.append(s('line', { class: 'ref', x1: m.l, x2: W - m.r, y1: Y(v), y2: Y(v) }));
        svg.append(s('text', { class: 'ref-label', x: W - m.r, y: Y(v) - 5, 'text-anchor': 'end' }, `${name} ${formatNumber(v)}`));
      }
    }
  }

  let d = '';
  samples.forEach(([t, v], i) => {
    const x = X(t).toFixed(1);
    const y = Y(v).toFixed(1);
    if (i === 0) d = `M${x},${y}`;
    else d += opt.bool ? `H${x}V${y}` : `L${x},${y}`;
  });
  const lastX = X(ts[ts.length - 1]);
  if (!opt.bool) svg.append(s('path', { class: 'wash', d: `${d}L${lastX.toFixed(1)},${m.t + ih}L${X(ts[0]).toFixed(1)},${m.t + ih}Z` }));
  svg.append(s('path', { class: 'series', d }));
  svg.append(s('circle', { class: 'end-dot', cx: lastX, cy: Y(vs[vs.length - 1]), r: 4 }));

  // Hover and keyboard: a crosshair that snaps to the nearest reading, and one tooltip.
  const cross = s('line', { class: 'cross', y1: m.t, y2: m.t + ih, visibility: 'hidden' });
  const dot = s('circle', { class: 'focus-dot', r: 5, visibility: 'hidden' });
  const hit = s('rect', { x: m.l, y: m.t, width: iw, height: ih, fill: 'transparent' });
  svg.append(cross, dot, hit);
  const tip = h('div', { class: 'tooltip', hidden: true });
  box.append(svg, tip);

  const show = (i) => {
    if (i == null) {
      cross.setAttribute('visibility', 'hidden'); dot.setAttribute('visibility', 'hidden'); tip.hidden = true; return;
    }
    state.drawer.hoverIndex = i;
    const [t, v] = samples[i];
    const x = X(t);
    const y = Y(v);
    cross.setAttribute('x1', x); cross.setAttribute('x2', x); cross.setAttribute('visibility', 'visible');
    dot.setAttribute('cx', x); dot.setAttribute('cy', y); dot.setAttribute('visibility', 'visible');
    tip.replaceChildren(
      h('div', { class: 'tt-value' }, h('i', { 'aria-hidden': 'true' }), opt.bool ? (v ? 'True' : 'False') : `${formatNumber(v, opt.type)}${opt.unit ? ` ${opt.unit}` : ''}`),
      h('div', { class: 'tt-time', text: new Date(t).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', second: '2-digit' }) }));
    tip.hidden = false;
    const scale = box.clientWidth / W;
    const left = x * scale;
    tip.style.left = `${left + 12 + 140 > box.clientWidth ? left - 12 - tip.offsetWidth : left + 12}px`;
    tip.style.top = `${Math.max(0, y * scale - 20)}px`;
  };
  const nearest = (clientX) => {
    const r = svg.getBoundingClientRect();
    const t = t0 + (((clientX - r.left) * (W / r.width) - m.l) / iw) * (t1 - t0);
    let lo = 0; let hi = ts.length - 1;
    while (hi - lo > 1) { const mid = (lo + hi) >> 1; if (ts[mid] < t) lo = mid; else hi = mid; }
    return Math.abs(ts[lo] - t) <= Math.abs(ts[hi] - t) ? lo : hi;
  };
  svg.addEventListener('pointermove', (e) => { state.drawer.pointerInside = true; show(nearest(e.clientX)); });
  svg.addEventListener('pointerleave', () => { state.drawer.pointerInside = false; state.drawer.hoverIndex = null; show(null); });
  svg.addEventListener('focus', () => show(state.drawer.hoverIndex ?? samples.length - 1));
  svg.addEventListener('blur', () => show(null));
  svg.addEventListener('keydown', (e) => {
    const i = state.drawer.hoverIndex ?? samples.length - 1;
    const next = { ArrowLeft: i - 1, ArrowRight: i + 1, Home: 0, End: samples.length - 1 }[e.key];
    if (next == null) return;
    e.preventDefault();
    show(Math.max(0, Math.min(samples.length - 1, next)));
  });
  // A redraw (every poll) keeps the reading the pointer was on; keyboard focus comes back through
  // render(), and the focus listener above shows the tooltip again.
  if (state.drawer.pointerInside && state.drawer.hoverIndex != null) {
    show(Math.min(state.drawer.hoverIndex, samples.length - 1));
  }
}

// ---------------------------------------------------------------- navigation, theme, events
function select(id) {
  state.selected = id;
  state.assetHistory = {};
  updateHash();
  render();
  window.scrollTo({ top: 0 });
  if (id !== 'overview') poll();
}

function updateHash() {
  const params = new URLSearchParams();
  if (state.selected !== 'overview') params.set('asset', state.selected);
  if (state.drawer.id) params.set('point', state.drawer.id);
  const hash = params.toString();
  history.replaceState(null, '', hash ? `#${hash}` : location.pathname);
}

function readHash() {
  const params = new URLSearchParams(location.hash.slice(1));
  state.selected = params.get('asset') || 'overview';
  const point = params.get('point');
  if (point && point !== state.drawer.id) openPoint(point);
}

function effectiveTheme() {
  return document.documentElement.dataset.theme || (matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light');
}

function renderThemeButton() {
  const btn = document.getElementById('themeBtn');
  btn.replaceChildren(icon(effectiveTheme() === 'dark' ? 'sun' : 'moon'));
}

function wire() {
  document.getElementById('themeBtn').addEventListener('click', () => {
    const next = effectiveTheme() === 'dark' ? 'light' : 'dark';
    document.documentElement.dataset.theme = next;
    try { localStorage.setItem('vdms-theme', next); } catch (e) { /* private mode */ }
    renderThemeButton();
    render();
  });
  document.getElementById('search').addEventListener('input', (e) => { state.search = e.target.value; render(); });
  document.getElementById('quality').addEventListener('change', (e) => { state.quality = e.target.value; render(); });
  document.getElementById('showInactive').addEventListener('change', (e) => { state.showInactive = e.target.checked; render(); });
  document.querySelectorAll('[data-scope]').forEach((b) => b.addEventListener('click', () => {
    setScope(b.dataset.scope);
    render();
  }));
  document.getElementById('configSelect').addEventListener('change', (e) => {
    state.configId = e.target.value;
    state.selected = 'overview';
    closeDrawer();
    poll();
  });
  document.getElementById('scrim').addEventListener('click', closeDrawer);
  document.addEventListener('keydown', (e) => { if (e.key === 'Escape' && state.drawer.id) closeDrawer(); });
  window.addEventListener('hashchange', () => { readHash(); render(); });
  let resizeTimer;
  window.addEventListener('resize', () => { clearTimeout(resizeTimer); resizeTimer = setTimeout(render, 150); });
}

wire();
renderThemeButton();
readHash();
render();
poll();
setInterval(poll, POLL_MS);
