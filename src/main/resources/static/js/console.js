/**
 * LedgerGuard Ops Command Center UI Shell
 * Handles tab navigation and non-blocking toast notifications.
 */

let toastTimeoutId = null;

/**
 * Switches active workspace tab panel and updates header tab indicator state.
 * @param {string} tabId - Target section ID (`tab-ledger`, `tab-recon`, `tab-approvals`, `tab-audit`).
 */
function switchTab(tabId) {
  const panels = document.querySelectorAll('.tab-panel');
  panels.forEach((panel) => {
    if (panel.id === tabId) {
      panel.classList.remove('hidden');
    } else {
      panel.classList.add('hidden');
    }
  });

  const navButtons = document.querySelectorAll('.nav-tab');
  navButtons.forEach((button) => {
    if (button.dataset.tab === tabId) {
      button.classList.add('tab-active');
      button.setAttribute('aria-selected', 'true');
    } else {
      button.classList.remove('tab-active');
      button.setAttribute('aria-selected', 'false');
    }
  });
}

/**
 * Displays a styled toast notification banner in the top-right viewport corner.
 * @param {'success'|'error'|'warning'|'info'} type
 * @param {string} title
 * @param {string} detail
 */
function showToast(type, title, detail) {
  const banner = document.getElementById('toast-banner');
  const titleEl = document.getElementById('toast-title');
  const detailEl = document.getElementById('toast-detail');
  if (!banner || !titleEl || !detailEl) {
    return;
  }

  const palette = {
    success: 'bg-emerald-950/95 border-emerald-500/50 text-emerald-100',
    error: 'bg-rose-950/95 border-rose-500/50 text-rose-100',
    warning: 'bg-amber-950/95 border-amber-500/50 text-amber-100',
    info: 'bg-slate-900/95 border-sky-500/50 text-sky-100',
  };

  banner.className = `fixed top-4 right-4 z-50 max-w-md w-full shadow-2xl rounded-xl border px-4 py-3 text-sm backdrop-blur toast-enter ${palette[type] || palette.info}`;
  titleEl.textContent = title || 'Notification';
  detailEl.textContent = detail || '';

  if (toastTimeoutId !== null) {
    clearTimeout(toastTimeoutId);
  }
  toastTimeoutId = setTimeout(hideToast, 6000);
}

/**
 * Hides the active toast banner.
 */
function hideToast() {
  const banner = document.getElementById('toast-banner');
  if (banner) {
    banner.classList.add('hidden');
  }
  if (toastTimeoutId !== null) {
    clearTimeout(toastTimeoutId);
    toastTimeoutId = null;
  }
}

document.addEventListener('DOMContentLoaded', () => {
  switchTab('tab-ledger');
});
