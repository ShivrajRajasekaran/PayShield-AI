// Global behaviours shared by every page.
import { announce } from './ui.js';

const copyState = new WeakMap(); // button -> { label, timer }; captured once so rapid re-clicks keep the original label

document.addEventListener('click', async (e) => {
  const btn = e.target.closest('[data-copy]');
  if (!btn) return;
  try {
    await navigator.clipboard.writeText(btn.dataset.copy); // navigator.clipboard is undefined outside secure contexts
  } catch {
    announce('Copy failed — select the reference manually');
    return;
  }
  const state = copyState.get(btn) ?? { label: btn.getAttribute('aria-label') };
  clearTimeout(state.timer);
  copyState.set(btn, state);
  const icon = btn.querySelector('.bi');
  btn.setAttribute('aria-label', 'Copied');
  icon?.classList.replace('bi-copy', 'bi-check2');
  announce('Reference copied');
  state.timer = setTimeout(() => {
    if (state.label === null) btn.removeAttribute('aria-label'); else btn.setAttribute('aria-label', state.label);
    icon?.classList.replace('bi-check2', 'bi-copy');
    copyState.delete(btn);
  }, 1500);
});
