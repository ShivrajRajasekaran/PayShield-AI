// SimUPI chaos control panel. CSP-safe vanilla JS: no inline handlers, DOM built with textContent only (never HTML
// strings), and the admin token lives only in this closure (never in storage, the URL or the DOM after submit).
(() => {
  'use strict';
  const $ = (id) => document.getElementById(id);
  const METRICS = [
    ['merchantLatencyFactor', 'Merchant latency', 'x', 1], ['merchantErrorRate', 'Merchant errors', '%', 0.002],
    ['providerLatencyFactor', 'Provider latency', 'x', 1], ['providerTimeoutRate', 'Provider timeouts', '%', 0.002],
    ['callbackLossRate', 'Callback loss', '%', 0.002], ['clientRttFactor', 'Client RTT', 'x', 1], ['clientErrorRate', 'Client errors', '%', 0.01],
  ];
  let token = null, timer = null;

  const status = (text, kind) => { const s = $('status'); s.textContent = text; s.className = 'status' + (kind ? ' ' + kind : ''); };
  const el = (tag, text, cls) => { const e = document.createElement(tag); if (text !== undefined) e.textContent = text; if (cls) e.className = cls; return e; };
  const fmtTime = (iso) => new Date(iso).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', second: '2-digit' });
  const fmt = (v, unit) => unit === '%' ? (v * 100).toFixed(1) + ' %' : v.toFixed(1) + '×';

  async function api(method, path, body) {
    const res = await fetch('/sim/admin' + path, {
      method, cache: 'no-store', credentials: 'omit',
      headers: Object.assign({ 'X-Sim-Admin-Token': token }, body ? { 'Content-Type': 'application/json' } : {}),
      body: body ? JSON.stringify(body) : undefined,
    });
    if (res.status === 401) { disconnect('The admin token was refused.', 'error'); throw new Error('unauthorized'); }
    if (!res.ok) throw new Error((await res.json().catch(() => ({}))).error || 'HTTP ' + res.status);
    return res.status === 204 ? null : res.json();
  }

  function renderConditions(view) {
    const dl = $('conditions'); dl.replaceChildren();
    for (const [key, label, unit, healthy] of METRICS) {
      const v = view.conditions[key], box = el('div', undefined, 'metric' + (v > healthy + 1e-9 ? ' bad' : ''));
      box.append(el('dt', label), el('dd', fmt(v, unit)));
      dl.append(box);
    }
    const pill = $('overall');
    pill.textContent = view.degraded ? 'Degraded' : 'Healthy';
    pill.className = 'pill ' + (view.degraded ? 'pill-bad' : 'pill-ok');
    $('conditions-at').textContent = 'As of ' + fmtTime(view.at) + ' · refreshes every 2 s';
  }

  function renderEpisodes(list) {
    const body = $('episodes'); body.replaceChildren();
    if (!list.length) { const td = el('td', 'No active or upcoming episodes.', 'muted'); td.colSpan = 6; body.append(el('tr')); body.lastChild.append(td); return; }
    const now = Date.now();
    for (const e of list.slice(0, 25)) {
      const start = new Date(e.start).getTime(), end = new Date(e.end || start).getTime();
      const tr = el('tr');
      tr.append(el('td', String(e.id)), el('td', e.type), el('td', fmtTime(e.start)), el('td', e.end ? fmtTime(e.end) : '—'),
        el('td', Number(e.severity).toFixed(2)), el('td', start <= now ? 'Active' : 'Upcoming'));
      body.append(tr);
    }
  }

  async function refresh() {
    try {
      const [view, episodes] = await Promise.all([api('GET', '/conditions'), api('GET', '/episodes')]);
      renderConditions(view); renderEpisodes(episodes);
    } catch (err) { if (token) status('Refresh failed: ' + err.message, 'error'); }
  }

  function setConnected(on) {
    $('disconnect').hidden = !on;
    $('token').disabled = on;
    $('connect').querySelector('button[type=submit]').disabled = on;
    for (const b of document.querySelectorAll('#inject button')) b.disabled = !on;
  }

  function disconnect(message, kind) {
    token = null; clearInterval(timer); timer = null; setConnected(false);
    status(message || 'Not connected.', kind);
  }

  document.addEventListener('DOMContentLoaded', () => {
    $('severity').addEventListener('input', (ev) => { $('severity-out').textContent = Number(ev.target.value).toFixed(2); });

    $('connect').addEventListener('submit', async (ev) => {
      ev.preventDefault();
      const input = $('token');
      if (!input.value) { status('Enter the admin token.', 'error'); input.focus(); return; }
      token = input.value; input.value = '';
      status('Connecting…');
      try {
        await api('GET', '/conditions');
        setConnected(true); status('Connected.', 'ok');
        await refresh(); timer = setInterval(refresh, 2000);
      } catch (err) { if (token) disconnect('Could not connect: ' + err.message, 'error'); }
    });

    $('disconnect').addEventListener('click', () => disconnect());

    $('inject').addEventListener('submit', async (ev) => {
      ev.preventDefault();
      const minutes = Number($('minutes').value);
      if (!Number.isInteger(minutes) || minutes < 1 || minutes > 360) { status('Duration must be 1–360 whole minutes.', 'error'); return; }
      try {
        const e = await api('POST', '/episodes', { type: $('type').value, duration: 'PT' + minutes + 'M', severity: Number($('severity').value) });
        status('Started episode ' + e.id + ' (' + e.type + ').', 'ok'); await refresh();
      } catch (err) { if (token) status('Could not start the episode: ' + err.message, 'error'); }
    });

    $('clear').addEventListener('click', async () => {
      try { await api('DELETE', '/episodes'); status('Injected episodes cleared. Seeded episodes keep running.', 'ok'); await refresh(); }
      catch (err) { if (token) status('Could not clear: ' + err.message, 'error'); }
    });
  });
})();
