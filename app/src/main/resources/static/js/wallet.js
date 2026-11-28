// Screen 1: validate the amount against the server's limits, create the intent, open its top-up page.
import { api, newIdempotencyKey } from './api.js';
import { rupeesToPaise } from './money.js';
import { announce, busy, hideError, isBusy, showError } from './ui.js';

const form = document.getElementById('topup-form');
if (form) {
  const input = form.querySelector('#amount');
  const fieldError = form.querySelector('#amount-error');
  const formError = form.querySelector('#form-error');
  const submit = form.querySelector('[type="submit"]');
  const min = Number(form.dataset.minPaise), max = Number(form.dataset.maxPaise);
  const range = `between ${form.dataset.minLabel} and ${form.dataset.maxLabel}`;
  const keys = new Map(); // amount → Idempotency-Key, so a retried submit never creates a second intent

  const setFieldError = (message) => {
    fieldError.textContent = message;
    input.classList.toggle('is-invalid', Boolean(message));
    if (message) input.setAttribute('aria-invalid', 'true'); else input.removeAttribute('aria-invalid');
  };

  form.querySelector('.ps-chips').addEventListener('click', (e) => {
    const chip = e.target.closest('[data-amount]');
    if (!chip) return;
    input.value = chip.dataset.amount;
    setFieldError('');
    input.focus();
  });
  input.addEventListener('input', () => { if (input.classList.contains('is-invalid')) setFieldError(''); });

  form.addEventListener('submit', async (e) => {
    e.preventDefault();
    if (isBusy(submit)) return;
    hideError(formError);
    const paise = rupeesToPaise(input.value);
    if (paise === null || paise < min || paise > max) {
      setFieldError(paise === null && input.value.trim() !== ''
        ? `Enter a number like 500 or 499.50, ${range}.` : `Enter an amount ${range}.`);
      input.focus();
      return;
    }
    setFieldError('');
    if (!keys.has(paise)) keys.set(paise, newIdempotencyKey());
    busy(submit, true);
    try {
      const topup = await api('/api/v1/topups', { method: 'POST', body: { amountPaise: paise, currency: 'INR' }, idempotencyKey: keys.get(paise) });
      announce('Top-up created. Opening the payment page.');
      location.assign(`/topups/${encodeURIComponent(topup.id)}`);
    } catch (err) {
      busy(submit, false);
      if (err.code === 'AMOUNT_OUT_OF_RANGE') { setFieldError(err.message); input.focus(); }
      else showError(formError, err.message);
    }
  });
}
