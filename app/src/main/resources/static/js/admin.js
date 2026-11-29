// Screen 4: case drawer (facts, audit timeline, provider events, ledger) + recheck / escalate / evidence report.
// Everything the server sends is rendered with textContent, so no response can inject markup. Deep link: #case-<uuid>.
import { api } from './api.js';
import { announce, busy, isBusy, showError, hideError } from './ui.js';

const root = document.getElementById('console');
if (root) init();

function init() {
  const $ = (id) => document.getElementById(id);
  const drawerEl = $('case-drawer'), modalEl = $('escalate-modal');
  const drawer = bootstrap.Offcanvas.getOrCreateInstance(drawerEl);
  const modal = bootstrap.Modal.getOrCreateInstance(modalEl);
  const toast = bootstrap.Toast.getOrCreateInstance($('ps-toast'));
  const BASE = '/api/v1/admin/reconciliation';
  const CASE_HASH = /^#case-([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$/;
  const ist = new Intl.DateTimeFormat('en-IN', { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit',
    second: '2-digit', hourCycle: 'h23', timeZone: 'Asia/Kolkata' });
  const when = (iso) => (iso ? `${ist.format(new Date(iso))} IST` : '—');
  const PILL = { OPEN: ['pending', 'bi-arrow-repeat', 'Open'], ESCALATED: ['warning', 'bi-life-preserver', 'Escalated'],
    RESOLVED: ['success', 'bi-check-circle', 'Resolved'] };

  let current = null;     // case id shown in the drawer
  let changed = false;    // an action changed a case: refresh the list when the drawer closes
  let inflight = null;    // AbortController of the drawer load

  document.addEventListener('click', (e) => {
    const opener = e.target.closest('[data-open-case]');
    if (opener) open(opener.dataset.caseId);
  });
  drawerEl.addEventListener('hidden.bs.offcanvas', () => {
    inflight?.abort();
    history.replaceState(null, '', location.pathname + location.search);
    if (changed) location.reload();
  });
  const linked = location.hash.match(CASE_HASH);
  if (linked) open(linked[1]);

  function state(which) {
    $('drawer-loading').hidden = which !== 'loading';
    $('drawer-content').hidden = which !== 'content';
    if (which !== 'error') hideError($('drawer-error'));
  }

  async function open(id) {
    current = id;
    history.replaceState(null, '', `#case-${id}`);
    $('drawer-title').textContent = 'Loading case…';
    delete $('drawer-title').dataset.loaded;
    $('drawer-case-ref').textContent = '';
    state('loading');
    drawer.show();
    await load(id);
  }

  async function load(id) {
    inflight?.abort();
    inflight = new AbortController();
    try {
      render(await api(`${BASE}/${encodeURIComponent(id)}`, { signal: inflight.signal }));
      state('content');
    } catch (err) {
      if (err.name === 'AbortError') return;
      state('error');
      // never leave "Loading case…" above an error; a failed refresh keeps the case's own title
      const title = $('drawer-title');
      if (err.status === 404) title.textContent = 'Case not found';
      else if (!title.dataset.loaded) title.textContent = 'Couldn’t load case';
      showError($('drawer-error'), err.status === 404 ? 'This case no longer exists.' : err.message);
    }
  }

  function render(d) {
    const f = d.facts;
    $('drawer-title').textContent = f.amountFormatted;
    $('drawer-title').dataset.loaded = '1';
    $('drawer-case-ref').textContent = f.supportRef;
    const [tone, icon, label] = PILL[f.status] ?? PILL.OPEN;
    const pill = $('drawer-pill');
    pill.className = `ps-pill ps-pill--${tone}`;
    pill.querySelector('.bi').className = `bi ${icon}`;
    pill.querySelector('span').textContent = label;
    $('drawer-customer-view').textContent = f.customerView;

    const resolved = f.status === 'RESOLVED';
    $('recheck-btn').hidden = resolved;
    $('escalate-btn').hidden = resolved || f.recoveryStatus === 'ESCALATED';
    $('drawer-resolved-note').hidden = !resolved;
    $('report-link').href = `${BASE}/${encodeURIComponent(f.caseId)}/report`;

    facts($('drawer-facts'), [
      ['Reason', f.reasonLabel], ['Opened', when(f.openedAt)], ['Age · SLA', `${f.ageLabel} · ${f.slaLabel}`],
      ['Checks so far', String(f.retryCount)], ['Next check', nextCheck(f, resolved)],
      ['Last error', f.lastError ?? '—'], ['Provider', f.providerStatus], ['Wallet', f.walletStatus], ['Recovery', f.recoveryStatus],
      ['Provider ref', f.providerReference ?? '—', true], ['Case id', f.caseId, true], ['Attempt id', f.attemptId, true],
      ['Customer id', f.customerId, true], ['Verified at', when(f.providerVerifiedAt)], ['Resolved', when(f.resolvedAt)],
    ]);

    const tl = $('drawer-timeline');
    tl.replaceChildren(...[...d.timeline].reverse().map((t) => {
      const li = $('tpl-audit').content.firstElementChild.cloneNode(true);
      li.querySelector('.ps-audit-action').textContent = t.action;
      const actor = li.querySelector('.ps-audit-actor');
      actor.textContent = t.actor;
      actor.dataset.kind = t.actor.split(':')[0];
      const time = li.querySelector('.ps-audit-time');
      time.textContent = `${when(t.at)} · ${t.entity.replace('_', ' ')}${t.correlationId ? ` · cid ${t.correlationId}` : ''}`;
      time.dateTime = t.at;
      const details = Object.entries(t.details ?? {}).map(([k, v]) => `${k}=${typeof v === 'object' ? JSON.stringify(v) : v}`).join('  ');
      const p = li.querySelector('.ps-audit-details');
      p.textContent = details;
      p.hidden = !details;
      return li;
    }));

    rows($('drawer-events'), $('drawer-events-empty'), d.providerEvents, (e) => [
      [`${e.type}`, e.eventId], [when(e.receivedAt)], [e.status, e.note ?? ''], [String(e.deliveries), null, 'text-end'],
    ]);
    rows($('drawer-ledger'), $('drawer-ledger-empty'), d.walletEntries, (w) => [
      [w.type], [w.amountFormatted, null, 'text-end ps-amount'], [formatPaise(w.balanceAfterPaise), null, 'text-end ps-amount'], [when(w.createdAt)],
    ]);
  }

  // A frozen (contradicted) attempt is never looked up on its own: say so instead of showing a tick that changes nothing.
  function nextCheck(f, resolved) {
    if (resolved) return '—';
    if (f.recheckRequestedBy) return 'Recheck queued';
    if (f.recoveryStatus === 'ESCALATED') return 'None automatic: needs review (use Recheck now)';
    return when(f.nextCheckAt);
  }

  function facts(dl, items) {
    dl.replaceChildren(...items.map(([k, v, mono]) => {
      const row = $('tpl-fact').content.firstElementChild.cloneNode(true);
      row.querySelector('dt').textContent = k;
      const dd = row.querySelector('dd');
      dd.textContent = v;
      if (mono) dd.className = 'ps-ref';
      return row;
    }));
  }

  // cells: [main text, secondary text?, class?]
  function rows(tbody, empty, items, cellsOf) {
    empty.hidden = items.length > 0;
    tbody.closest('.table-responsive').hidden = items.length === 0;
    tbody.replaceChildren(...items.map((item) => {
      const tr = document.createElement('tr');
      for (const [main, sub, cls] of cellsOf(item)) {
        const td = document.createElement('td');
        if (cls) td.className = cls;
        td.append(main);
        if (sub) { const s = document.createElement('small'); s.className = 'ps-ref d-block'; s.textContent = sub; td.append(s); }
        tr.append(td);
      }
      return tr;
    }));
  }

  const inr = new Intl.NumberFormat('en-IN', { style: 'currency', currency: 'INR', minimumFractionDigits: 2 });
  const formatPaise = (p) => inr.format(p / 100);

  function done(message) {
    changed = true;
    $('ps-toast').querySelector('span').textContent = message;
    toast.show();
    announce(message);
  }

  $('recheck-btn').addEventListener('click', async (e) => {
    const btn = e.currentTarget;
    if (isBusy(btn) || !current) return;
    busy(btn, true);
    try {
      render(await api(`${BASE}/${encodeURIComponent(current)}/recheck`, { method: 'POST' }));
      done('Recheck queued. The next reconciliation run checks it within seconds.');
    } catch (err) {
      showError($('drawer-error'), err.message);   // the facts stay visible above the reason it failed
    } finally { busy(btn, false); }
  });

  const note = $('escalate-note'), count = $('note-count');
  note.addEventListener('input', () => { count.textContent = `${note.value.length}/200`; });
  modalEl.addEventListener('show.bs.modal', () => { note.value = ''; count.textContent = '0/200'; hideError($('escalate-error')); });
  modalEl.addEventListener('shown.bs.modal', () => note.focus());

  $('escalate-form').addEventListener('submit', async (e) => {
    e.preventDefault();
    const btn = $('escalate-confirm');
    if (isBusy(btn) || !current) return;
    busy(btn, true);
    try {
      render(await api(`${BASE}/${encodeURIComponent(current)}/escalate`, { method: 'POST', body: { note: note.value.trim() } }));
      modal.hide();
      done('Case escalated. Automatic crediting is frozen for this payment.');
    } catch (err) {
      showError($('escalate-error'), err.message);
    } finally { busy(btn, false); }
  });
}
