// Screen 2: pre-payment health card. Renders POST /api/v1/topups/{id}/risk with textContent and <template>s only (no
// HTML strings), keeps Pay unusable whenever the server would refuse it, and treats "unknown" as risky, never as healthy.
// The server's payment gate enforces the same rules, so this script is guidance, not the control.
import { api, ApiError } from './api.js';
import { announce, busy } from './ui.js';

const STATES = {
  LOW:     { level: 'LOW',     tone: 'success', icon: 'bi-shield-check',        pill: 'Low risk',       headline: 'Conditions look favourable',          sub: 'You can pay now.' },
  MEDIUM:  { level: 'MEDIUM',  tone: 'warning', icon: 'bi-exclamation-triangle', pill: 'Medium risk',    headline: 'Some signals are degraded',           sub: 'You can pay; confirmation may take a little longer.' },
  HIGH:    { level: 'HIGH',    tone: 'danger',  icon: 'bi-exclamation-octagon',  pill: 'High risk',      headline: 'Payment confirmation may be delayed', sub: 'We recommend rechecking in a minute.' },
  UNKNOWN: { level: 'UNKNOWN', tone: 'unknown', icon: 'bi-question-circle',      pill: 'Health unknown', headline: 'Health unknown',                      sub: "We can't assess conditions right now. Treat this like a high-risk payment." },
  BLOCKED: { level: 'HIGH',    tone: 'danger',  icon: 'bi-slash-circle',         pill: 'Unavailable',    headline: 'Payments are temporarily unavailable', sub: 'Nothing has been charged. Recheck in a moment.' },
};
const TONE_ICON = { success: 'bi-check-circle', warning: 'bi-exclamation-triangle', danger: 'bi-x-circle', unknown: 'bi-question-circle' };
const MAX_AUTO_RECHECKS = 3; // an idle tab stops polling the risk API after this many expiries
const PING_TIMEOUT_MS = 5000;

const stateOf = (r) => (r.gate === 'BLOCKED' ? 'BLOCKED' : r.level);

/** Browser→app round trips (spec §11 client_rtt_p95_ms); a failed or timed-out ping counts as a failure. */
export async function measureClient(n = 3) {
  const samplesMs = [];
  let failures = 0;
  for (let i = 0; i < n; i++) {
    const t0 = performance.now();
    try {
      const res = await fetch('/api/v1/client-health/ping', { cache: 'no-store', credentials: 'same-origin', signal: AbortSignal.timeout(PING_TIMEOUT_MS) });
      if (!res.ok) throw new Error(`HTTP ${res.status}`);
      samplesMs.push(Math.round(performance.now() - t0));
    } catch { failures++; }
  }
  return { samplesMs, failures, attempts: n };
}

export function createRiskCard({ intentId }) {
  const card = document.getElementById('risk-card');
  if (!card) return null;
  const $ = (id) => document.getElementById(id);
  const el = {
    pill: $('risk-pill'), loading: $('risk-loading'), result: $('risk-result'), headline: $('risk-headline'), sub: $('risk-subtext'),
    gaugeBlock: $('risk-gauge-block'), gauge: $('risk-gauge'), index: $('risk-index'), noScore: $('risk-noscore'),
    signals: $('risk-signals'), reasonsBlock: $('risk-reasons-block'), reasons: $('risk-reasons'), banner: $('risk-banner'),
    ackRow: $('risk-ack-row'), ack: $('risk-ack'), pay: $('pay-button'), recheck: $('recheck-button'), countdown: $('risk-countdown'), model: $('risk-model'),
  };
  const payLabel = el.pay.querySelector('[data-label]');
  const amountLabel = payLabel.textContent;
  card.style.setProperty('--ps-band-medium', Number(card.dataset.mediumFrom) || 10); // CSSOM: allowed by the CSP
  card.style.setProperty('--ps-band-high', Number(card.dataset.highFrom) || 30);

  let current = null, expiresAt = 0, timer = 0, retryTimer = 0, inFlight = false, autoRechecks = 0, stopped = false;

  function setPill(tone, icon, label, spinning = false) {
    el.pill.className = `ps-pill ps-pill--${tone}`;
    el.pill.querySelector('.spinner-border').hidden = !spinning;
    const i = el.pill.querySelector('.bi');
    i.hidden = spinning;
    i.className = `bi ${icon}`;
    el.pill.querySelector('[data-label]').textContent = label;
  }

  // Pay is offered only for a live assessment the server would accept; HIGH/UNKNOWN also need the checkbox.
  function syncPay() {
    const live = current && Date.now() < expiresAt && !inFlight;
    const gate = current?.gate;
    el.pay.hidden = !current || gate === 'BLOCKED';
    const blocked = !live || (gate === 'ACKNOWLEDGE_TO_CONTINUE' && !el.ack.checked);
    el.pay.setAttribute('aria-disabled', String(blocked));
    el.pay.classList.toggle('disabled', blocked);
  }

  function render(r) {
    current = r;
    expiresAt = Date.now() + r.expiresInSeconds * 1000;
    const s = STATES[stateOf(r)];
    card.dataset.level = s.level;
    card.setAttribute('aria-busy', 'false');
    setPill(s.tone, s.icon, s.pill);
    el.headline.textContent = s.headline;
    el.sub.textContent = s.sub;

    const scored = r.riskIndex !== null && r.riskIndex !== undefined;
    el.gaugeBlock.hidden = !scored;
    el.noScore.hidden = scored;
    if (scored) {
      el.index.textContent = `${r.riskIndex} / 100`;
      el.gauge.setAttribute('aria-valuenow', r.riskIndex);
      el.gauge.setAttribute('aria-valuetext', `${r.riskIndex} out of 100, ${s.pill.toLowerCase()}`);
      el.gauge.style.setProperty('--ps-meter-value', r.riskIndex);
    } else {
      el.noScore.querySelector('span').textContent = r.gate === 'BLOCKED'
        ? 'No score: a service this payment needs is unavailable.'
        : "No score: we don't guess without fresh health data.";
    }

    el.signals.replaceChildren(...r.signals.map((sig) => {
      const row = $('signal-row').content.cloneNode(true);
      row.querySelector('.ps-signal-name').textContent = sig.name;
      row.querySelector('.ps-signal-value').textContent = sig.value;
      row.querySelector('.ps-pill').classList.add(`ps-pill--${sig.tone}`);
      row.querySelector('.bi').classList.add(TONE_ICON[sig.tone] ?? TONE_ICON.unknown);
      return row;
    }));
    el.reasonsBlock.hidden = r.reasons.length === 0;
    // Under a LOW verdict the model's top factors are minor; titled "Why" they would read as a contradiction of the verdict.
    $('risk-reasons-title').textContent = s.level === 'LOW' ? 'Minor signals, not enough to raise the risk' : 'Why';
    el.reasons.replaceChildren(...r.reasons.map((reason) => {
      const badge = $('reason-badge').content.cloneNode(true);
      badge.querySelector('span').textContent = reason.label;
      return badge;
    }));

    const banner = r.gate === 'BLOCKED' ? ['danger', 'bi-slash-circle', 'Payment initiation is paused while a service is unavailable.']
      : r.gate === 'PAY_WITH_CAUTION' ? ['warning', 'bi-exclamation-triangle', 'Some health signals are degraded. If you pay, keep this page open until it confirms.']
      : null;
    el.banner.hidden = !banner;
    if (banner) {
      el.banner.className = `ps-banner ps-banner--${banner[0]}`;
      el.banner.querySelector('.bi').className = `bi ${banner[1]}`;
      el.banner.querySelector('p').textContent = banner[2];
    }

    // D3: HIGH/UNKNOWN → Recheck is the primary action, Continue anyway needs the acknowledgement.
    const needsAck = r.gate === 'ACKNOWLEDGE_TO_CONTINUE';
    el.ackRow.hidden = !needsAck;
    el.ack.checked = false;
    payLabel.textContent = needsAck ? 'Continue anyway' : amountLabel;
    el.pay.classList.toggle('btn-primary', !needsAck);
    el.pay.classList.toggle('btn-outline-secondary', needsAck);
    const recheckFirst = needsAck || r.gate === 'BLOCKED';
    el.recheck.classList.toggle('btn-primary', recheckFirst);
    el.recheck.classList.toggle('btn-outline-secondary', !recheckFirst);
    el.recheck.parentElement.prepend(recheckFirst ? el.recheck : el.pay);
    // 'none' = not scored: either a hard-outage rule decided, or fresh health data was missing (the model is never guessed at)
    const modelled = r.modelVersion !== 'none';
    $('risk-basis').textContent = modelled ? 'Assessed by' : '';
    el.model.textContent = modelled ? r.modelVersion : r.gate === 'BLOCKED' ? 'Outage rules, not a model score' : 'Not scored: no fresh health data';
    el.model.classList.toggle('ps-ref', modelled);   // monospace only for real version ids

    el.loading.hidden = true;
    el.result.hidden = false;
    syncPay();
    startCountdown();
    announce(`Payment health: ${s.pill}. ${s.headline}.`);
  }

  function renderError(message) {
    current = null;
    card.dataset.level = 'UNKNOWN';
    card.setAttribute('aria-busy', 'false');
    setPill('unknown', 'bi-question-circle', 'Health unknown');
    el.headline.textContent = "Couldn't check payment health";
    el.sub.textContent = `${message} Nothing has been charged.`;
    el.gaugeBlock.hidden = true;
    el.noScore.hidden = false;
    el.noScore.querySelector('span').textContent = 'No score yet.';
    el.signals.replaceChildren();
    el.reasonsBlock.hidden = true;
    el.banner.hidden = true;
    el.ackRow.hidden = true;
    el.countdown.textContent = '';
    $('risk-basis').textContent = '';
    el.model.textContent = 'Not scored yet';
    el.model.classList.remove('ps-ref');
    el.recheck.classList.replace('btn-outline-secondary', 'btn-primary');
    el.loading.hidden = true;
    el.result.hidden = false;
    syncPay();
    announce("Couldn't check payment health.");
  }

  function startCountdown() {
    clearInterval(timer);
    const tick = () => {
      if (stopped) { clearInterval(timer); return; }
      const left = Math.ceil((expiresAt - Date.now()) / 1000);
      if (left > 0) { el.countdown.textContent = `Health check valid for ${left} s`; return; }
      clearInterval(timer);
      syncPay();
      if (!document.hidden && autoRechecks < MAX_AUTO_RECHECKS) { autoRechecks++; el.countdown.textContent = 'Health check expired. Rechecking…'; assess(); }
      else el.countdown.textContent = 'Health check expired. Recheck to continue.';
    };
    tick();
    timer = setInterval(tick, 1000);
  }

  async function assess({ byUser = false, note } = {}) {
    if (inFlight || stopped) return;
    if (byUser) autoRechecks = 0;
    clearTimeout(retryTimer);
    inFlight = true;
    card.setAttribute('aria-busy', 'true');
    if (current) setPill('neutral', '', 'Rechecking', true);
    busy(el.recheck, true);
    syncPay();
    if (note) el.countdown.textContent = note;
    try {
      const clientProbe = await measureClient();
      render(await api(`/api/v1/topups/${encodeURIComponent(intentId)}/risk`, { method: 'POST', body: { clientProbe } }));
    } catch (err) {
      if (err instanceof ApiError && err.code === 'RECHECK_TOO_SOON') {
        const wait = err.retryAfter ?? 5;
        el.countdown.textContent = `Rechecking in ${wait} s…`;
        retryTimer = setTimeout(() => assess(), wait * 1000);
      } else if (err instanceof ApiError && err.code === 'INTENT_NOT_PAYABLE') {
        if (!stopped) location.reload();                     // the top-up moved on (paid elsewhere, expired)
      } else {
        renderError(err.message);
      }
    } finally {
      inFlight = false;
      busy(el.recheck, false);
      if (current) card.setAttribute('aria-busy', 'false');
      syncPay();
    }
  }

  el.ack.addEventListener('change', syncPay);
  el.recheck.addEventListener('click', () => assess({ byUser: true }));
  document.addEventListener('visibilitychange', () => {
    if (!stopped && !document.hidden && current && Date.now() >= expiresAt) { autoRechecks = 0; assess(); }
  });

  return {
    assess,
    /** After a successful Pay: no more countdowns or re-checks (a re-check would reload the page under an open checkout). */
    stop() { stopped = true; clearInterval(timer); clearTimeout(retryTimer); },
    /** True only when the button is usable: a live assessment and, for HIGH/UNKNOWN, the ticked acknowledgement. */
    canPay: () => el.pay.getAttribute('aria-disabled') !== 'true' && !el.pay.hidden,
    acknowledged: () => el.ack.checked,
    /** While a payment request is in flight: both buttons busy; afterwards the gating is re-applied, never just "enabled". */
    setBusy: (on) => {
      busy(el.pay, on);
      el.recheck.setAttribute('aria-disabled', String(on));
      el.recheck.classList.toggle('disabled', on);
      if (!on) syncPay();
    },
  };
}
