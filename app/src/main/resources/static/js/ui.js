// Shared UI helpers. The layout renders the #ps-live polite status region on every page.
export function announce(text) {
  const live = document.getElementById('ps-live');
  if (!live) return;
  live.textContent = '';
  setTimeout(() => { live.textContent = text; }, 50); // clear-then-set so a repeated message is re-announced
}
