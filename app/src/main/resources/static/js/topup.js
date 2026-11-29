// Top-up page v1: pay, manual status check, light polling. The server decides what is shown: whenever its view or
// provider reference differs from the rendered page, the page reloads, so this script never claims a status of its own.
import { api, newIdempotencyKey } from './api.js';
import { announce, busy, hideError, isBusy, showError } from './ui.js';
import { createRiskCard } from './risk.js';

const page = document.getElementById('topup-page');
if (page) init(page);

function init(page) {
  const { intentId, view, poll: pollMode } = page.dataset;
  // th:attr omits an empty attribute, so "no reference yet" (e.g. initiation timed out) arrives as undefined.
  const reference = page.dataset.reference ?? '';
  const url = `/api/v1/topups/${encodeURIComponent(intentId)}`;
  const pageError = document.getElementById('page-error');
  const RELOADED = 'ps-topup-reloaded', AUTO_RELOAD = 'ps-topup-auto-reload';
  // One key per page load: a retried Pay click (e.g. after a network error) replays server-side and never pays twice.
  // A gate refusal does not use the key up; every successful Pay reloads the page, which brings a fresh key.
  const payKey = newIdempotencyKey();
  const istTime = new Intl.DateTimeFormat('en-IN', { hour: '2-digit', minute: '2-digit', hourCycle: 'h23', timeZone: 'Asia/Kolkata' });

  // A back/forward-cache restore would show a stale status (and possibly a stuck busy button).
  window.addEventListener('pageshow', (e) => { if (e.persisted) location.reload(); });

  // After our own reload: announce the new status; if the customer caused it, put focus back at the top of the story.
  // Storage can be unavailable (private mode, blocked site data); this is a nicety, never required.
  try {
    const raw = sessionStorage.getItem(RELOADED);
    sessionStorage.removeItem(RELOADED);
    const flag = raw && JSON.parse(raw);
    if (flag?.id === intentId) {
      if (flag.byUser) document.getElementById('topup-title').focus();
      announce(document.getElementById('status-message').textContent);
    }
  } catch { /* ignore */ }

  const reload = (byUser) => {
    try { sessionStorage.setItem(RELOADED, JSON.stringify({ id: intentId, byUser })); } catch { /* ignore */ }
    location.reload();
  };
  // Meaningful changes only: a new view, or a reference the server now has that this page does not show.
  const changed = (topup) => {
    const serverRef = topup.attempt?.providerReference ?? '';
    return topup.view !== view || (serverRef !== '' && serverRef !== reference);
  };
  // Loop guard: never auto-reload twice within 10 s; keep polling instead (a later poll reloads once the window passes).
  const autoReloadedRecently = () => {
    try {
      const last = JSON.parse(sessionStorage.getItem(AUTO_RELOAD) ?? 'null');
      return last?.id === intentId && Date.now() - last.at < 10000;
    } catch { return false; }
  };
  const autoReload = () => {
    try { sessionStorage.setItem(AUTO_RELOAD, JSON.stringify({ id: intentId, at: Date.now() })); } catch { /* ignore */ }
    reload(false);
  };

  // Screen 2: Pay lives inside the health card, which decides when it is usable; the server's gate has the last word.
  const risk = createRiskCard({ intentId });
  risk?.assess();
  const GATE_CODES = new Set(['RISK_ASSESSMENT_REQUIRED', 'RISK_ASSESSMENT_EXPIRED', 'ACKNOWLEDGEMENT_REQUIRED', 'HARD_OUTAGE']);
  const pay = document.getElementById('pay-button');
  pay?.addEventListener('click', async () => {
    if (isBusy(pay) || (risk && !risk.canPay())) return;
    hideError(pageError);
    risk ? risk.setBusy(true) : busy(pay, true);
    announce('Sending your payment request.');
    try {
      await api(`${url}/pay`, { method: 'POST', body: { acknowledgeRisk: risk?.acknowledged() ?? false }, idempotencyKey: payKey });
      risk?.stop();                                          // the payment exists now: the pre-payment check is over
      // A gateway payment (Razorpay) now waits for the customer in the gateway's own window; the simulator needs nothing more.
      const checkout = await checkoutDetails();
      if (checkout) { openCheckout(checkout).catch(() => reload(true)); return; }
      reload(true);
    } catch (err) {
      // State moved on: expired/already paying, or an earlier (unanswered) request with this key already reached the server.
      if (err.code === 'INTENT_NOT_PAYABLE' || err.code === 'IDEMPOTENCY_KEY_REUSED') { reload(true); return; }
      risk ? risk.setBusy(false) : busy(pay, false);
      // The gate refused (expired check, outage, missing acknowledgement): nothing was sent; show why and re-assess.
      if (GATE_CODES.has(err.code) && risk) { risk.assess({ note: err.message }); return; }
      // One live attempt per intent (DB-enforced), so a retry continues this top-up instead of paying twice.
      showError(pageError, err.code === 'NETWORK' ? `${err.message} Trying again is safe: it continues this same top-up.` : err.message);
    }
  });

  // ---------------------------------------------------------------------------------------------- Razorpay Checkout
  // The server says whether a gateway payment waits for the customer (404 = nothing to complete). Money is never credited
  // from the browser: the confirm call only hands Checkout's signed result to the server, which asks Razorpay itself.
  async function checkoutDetails() {
    try { return await api(`${url}/checkout`); } catch { return null; }
  }
  function loadCheckoutScript() {
    if (window.Razorpay) return Promise.resolve();
    return new Promise((resolve, reject) => {
      const s = document.createElement('script');
      s.src = 'https://checkout.razorpay.com/v1/checkout.js';
      s.onload = () => resolve();
      s.onerror = () => reject(new Error('Razorpay could not be reached.'));
      document.head.append(s);
    });
  }
  async function openCheckout(co) {
    try {
      await loadCheckoutScript();
    } catch (err) {
      showError(pageError, `${err.message} Your payment has not been charged; try "Complete payment" again in a moment.`);
      throw err;
    }
    const accent = getComputedStyle(document.documentElement).getPropertyValue('--ps-primary').trim();
    const rzp = new window.Razorpay({
      key: co.keyId, order_id: co.orderId, amount: co.amountPaise, currency: co.currency, name: co.name,
      description: co.testMode ? 'Wallet top-up (test mode: no real money)' : 'Wallet top-up',
      theme: accent ? { color: accent } : undefined,
      handler: async (resp) => {
        announce('Payment received by Razorpay. Confirming it.');
        try {
          await api(`${url}/checkout/confirm`, { method: 'POST', body: {
            razorpayPaymentId: resp.razorpay_payment_id, razorpayOrderId: resp.razorpay_order_id, razorpaySignature: resp.razorpay_signature } });
        } catch { /* the webhook and reconciliation still settle it; the page shows the verified state */ }
        reload(true);
      },
      modal: { ondismiss: () => reload(true) },
    });
    rzp.open();
  }
  const complete = document.getElementById('complete-payment');
  if (complete) {
    checkoutDetails().then((co) => {
      if (!co) return;
      complete.hidden = false;
      document.getElementById('complete-hint').hidden = false;
      complete.addEventListener('click', () => {
        if (isBusy(complete)) return;
        busy(complete, true);
        openCheckout(co).catch(() => busy(complete, false));
      });
    });
  }

  const check = document.getElementById('check-status');
  const hint = document.getElementById('check-hint');
  let coolingUntil = 0;
  check?.addEventListener('click', async () => {
    if (isBusy(check) || Date.now() < coolingUntil) return;
    hideError(pageError);
    hint.textContent = '';
    busy(check, true);
    try {
      const topup = await api(`${url}/status-check`, { method: 'POST' });
      if (changed(topup)) { reload(true); return; }
      busy(check, false);
      // Neutral on purpose: the provider may have been unreachable, so "no update" is all we know.
      const text = `No update yet (checked ${istTime.format(new Date())} IST). You can check again in a few seconds.`;
      hint.textContent = text;
      announce(text);
    } catch (err) {
      busy(check, false);
      if (err.code === 'STATUS_CHECK_TOO_SOON') coolDown(err.retryAfter ?? 5);
      else showError(pageError, err.message);
    }
  });

  function coolDown(seconds) {
    coolingUntil = Date.now() + seconds * 1000;
    check.setAttribute('aria-disabled', 'true');
    check.classList.add('disabled');
    announce(`Please wait ${seconds} seconds before checking again.`);
    const tick = () => {
      const left = Math.ceil((coolingUntil - Date.now()) / 1000);
      if (left <= 0) {
        hint.textContent = '';
        check.setAttribute('aria-disabled', 'false');
        check.classList.remove('disabled');
        return;
      }
      hint.textContent = `Please wait ${left} s before checking again.`;
      setTimeout(tick, 250);
    };
    tick();
  }

  if (pollMode !== 'FAST' && pollMode !== 'SLOW') return;
  // Poll the cheap GET (DB only, never re-initiates) with backoff from 3 s to 10 s (30 s for views a person or the
  // provider's refund flow resolves); paused while the tab is hidden, stopped for good once the top-up is gone (404).
  const maxDelay = pollMode === 'SLOW' ? 30000 : 10000;
  let delay = 3000, timer = 0, inFlight = false, failing = false, stopped = false;
  const schedule = () => { clearTimeout(timer); if (!stopped && !document.hidden) timer = setTimeout(pollOnce, delay); };
  async function pollOnce() {
    if (stopped || inFlight || document.hidden) return;
    inFlight = true;
    try {
      const topup = await api(url);
      if (changed(topup) && !autoReloadedRecently()) { stopped = true; autoReload(); return; }
      if (failing) { failing = false; hideError(pageError); }
    } catch (err) {
      if (err.status === 404) { stopped = true; return; }
      if (!failing) { failing = true; showError(pageError, `${err.message} Live updates will resume automatically.`); }
    } finally {
      inFlight = false;
    }
    delay = Math.min(Math.round(delay * 1.5), maxDelay);
    schedule();
  }
  document.addEventListener('visibilitychange', () => {
    if (document.hidden) { clearTimeout(timer); return; }
    delay = 3000;
    pollOnce();
  });
  schedule();
}
