// Shared UI helpers. The layout renders the #ps-live polite status region on every page.
export function announce(text) {
  const live = document.getElementById('ps-live');
  if (!live) return;
  live.textContent = '';
  setTimeout(() => { live.textContent = text; }, 50); // clear-then-set so a repeated message is re-announced
}

// Busy buttons stay focusable (aria-disabled, not disabled), so keyboard focus is not dropped mid-request.
export const isBusy = (button) => button.getAttribute('aria-disabled') === 'true';

export function busy(button, on) {
  button.setAttribute('aria-busy', String(on));
  button.setAttribute('aria-disabled', String(on));
  button.classList.toggle('disabled', on);
  button.querySelector('.spinner-border')?.toggleAttribute('hidden', !on);
}

/** `container` is a banner with one <p>; textContent only, so server text can never inject markup. */
export function showError(container, message) {
  container.querySelector('p').textContent = message;
  container.hidden = false;
}

export function hideError(container) { container.hidden = true; }
