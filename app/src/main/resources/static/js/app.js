// Global behaviours shared by every page.
document.addEventListener('click', async (e) => {
  const btn = e.target.closest('[data-copy]');
  if (!btn) return;
  try {
    await navigator.clipboard.writeText(btn.dataset.copy);
    btn.dataset.label ??= btn.getAttribute('aria-label'); // survives a second click within the 1.5s window
    btn.setAttribute('aria-label', 'Copied');
    btn.querySelector('.bi')?.classList.replace('bi-copy', 'bi-check2');
    setTimeout(() => {
      btn.setAttribute('aria-label', btn.dataset.label);
      btn.querySelector('.bi')?.classList.replace('bi-check2', 'bi-copy');
    }, 1500);
  } catch { /* clipboard unavailable: leave the reference visible for manual copy */ }
});
