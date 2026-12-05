/**
 * LedgerGuard Ops Command Center UI Shell
 * Handles JWT AuthState persistence, 1-click persona switching, DemoState seeding, shared apiFetch, tabs, and toasts.
 */

const AUTH_STORAGE_KEY = 'ledgerguard.authState';
const DEMO_STORAGE_KEY = 'ledgerguard_demo_v1';
const CANONICAL_DEMO_ACCOUNT_ORDER = [
  'DEMO_SETTLEMENT_CLEARING',
  'DEMO_MERCHANT_PAYABLE',
  'DEMO_GATEWAY_FEE_EXPENSE',
  'DEMO_GST_INPUT_CREDIT',
];

const AuthState = {
  token: null,
  username: null,
  roles: [],
  expiresAt: null,
};

const DemoState = {
  alreadySeeded: false,
  accounts: {},
  seededPaymentRefs: [],
  sampleRazorpayCsv: '',
};

let toastTimeoutId = null;
let expiryTickerId = null;
let isSeedingDemo = false;

/**
 * Loads persisted AuthState from sessionStorage if non-expired.
 */
function loadAuthState() {
  try {
    const raw = sessionStorage.getItem(AUTH_STORAGE_KEY);
    if (!raw) {
      return false;
    }
    const parsed = JSON.parse(raw);
    if (!parsed || !parsed.token) {
      return false;
    }
    if (parsed.expiresAt && Date.parse(parsed.expiresAt) <= Date.now()) {
      clearAuthState();
      return false;
    }
    AuthState.token = parsed.token;
    AuthState.username = parsed.username || 'custom.operator';
    AuthState.roles = Array.isArray(parsed.roles) ? parsed.roles : [];
    AuthState.expiresAt = parsed.expiresAt || null;
    return true;
  } catch {
    clearAuthState();
    return false;
  }
}

/**
 * Persists the current AuthState into sessionStorage.
 */
function saveAuthState(token, username, roles, expiresAt) {
  AuthState.token = token || null;
  AuthState.username = username || null;
  AuthState.roles = Array.isArray(roles) ? roles : [];
  AuthState.expiresAt = expiresAt || null;

  if (AuthState.token) {
    sessionStorage.setItem(AUTH_STORAGE_KEY, JSON.stringify({
      token: AuthState.token,
      username: AuthState.username,
      roles: AuthState.roles,
      expiresAt: AuthState.expiresAt,
    }));
  } else {
    sessionStorage.removeItem(AUTH_STORAGE_KEY);
  }
  renderPersonaBar();
}

function clearAuthState() {
  saveAuthState(null, null, [], null);
}

/**
 * Switches active operator persona by calling POST /api/v1/dev/token.
 * @param {string} username
 * @param {string[]} roles
 * @param {{ silent?: boolean }} [options]
 */
async function switchPersona(username, roles, options = {}) {
  const silent = Boolean(options && options.silent);
  try {
    const response = await fetch('/api/v1/dev/token', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username, roles, ttlSeconds: 3600 }),
    });

    if (!response.ok) {
      if (response.status === 404 || response.status === 403) {
        revealManualJwtDrawer(true);
        if (!silent) {
          showToast('warn', 'Dev Token Disabled', 'Paste a Bearer JWT in the custom token box.');
        }
        return false;
      }
      const err = await buildApiError(response);
      throw err;
    }

    const data = await response.json();
    saveAuthState(data.token, data.username, data.roles, data.expiresAt);
    if (!silent) {
      showToast('success', 'Persona Switched', `${data.username} [${(data.roles || []).join(', ')}] active`);
    }
    return true;
  } catch (error) {
    if (!silent) {
      showToast('error', 'Persona Switch Failed', error.detail || error.message || 'Unable to mint dev JWT');
    }
    return false;
  }
}

/**
 * Toggles visibility of the custom Bearer JWT input drawer.
 */
function toggleManualJwt() {
  const drawer = document.getElementById('manual-jwt-drawer');
  if (drawer) {
    drawer.classList.toggle('hidden');
  }
}

function revealManualJwtDrawer(open) {
  const drawer = document.getElementById('manual-jwt-drawer');
  if (drawer) {
    drawer.classList.toggle('hidden', !open);
  }
}

/**
 * Applies a manually pasted Bearer JWT (for prod/staged environments without /api/v1/dev/token).
 */
function applyManualJwt() {
  const input = document.getElementById('manual-jwt-input');
  if (!input) {
    return;
  }
  const rawToken = (input.value || '').trim().replace(/^Bearer\s+/i, '').trim();
  if (!rawToken || rawToken.split('.').length !== 3) {
    showToast('error', 'Invalid JWT', 'Please paste a valid 3-part Bearer JWT token.');
    return;
  }

  const claims = decodeJwtClaims(rawToken);
  if (!claims || !claims.sub) {
    showToast('error', 'Malformed JWT Payload', 'Could not decode JWT subject claim.');
    return;
  }

  const expiresAt = typeof claims.exp === 'number'
    ? new Date(claims.exp * 1000).toISOString()
    : null;
  if (expiresAt && Date.parse(expiresAt) <= Date.now()) {
    showToast('error', 'Expired JWT', 'The provided JWT has already expired.');
    return;
  }

  const rawRoles = Array.isArray(claims.roles) ? claims.roles : [];
  const normalizedRoles = rawRoles.map((r) => String(r).replace(/^ROLE_/, ''));
  saveAuthState(rawToken, claims.sub, normalizedRoles, expiresAt);
  input.value = '';
  revealManualJwtDrawer(false);
  showToast('success', 'Custom JWT Applied', `${claims.sub} [${normalizedRoles.join(', ')}] active`);
}

function decodeJwtClaims(token) {
  try {
    const payloadSegment = token.split('.')[1];
    const base64 = payloadSegment.replace(/-/g, '+').replace(/_/g, '/');
    const padded = base64.padEnd(base64.length + ((4 - (base64.length % 4)) % 4), '=');
    return JSON.parse(atob(padded));
  } catch {
    return null;
  }
}

/**
 * Updates persona button active highlights and #active-persona-badge countdown text.
 */
function renderPersonaBar() {
  const buttons = document.querySelectorAll('.persona-btn');
  buttons.forEach((btn) => {
    const isActive = Boolean(AuthState.token && btn.dataset.persona === AuthState.username);
    btn.classList.toggle('border-sky-500/60', isActive);
    btn.classList.toggle('bg-sky-500/15', isActive);
    btn.classList.toggle('text-sky-200', isActive);
    btn.classList.toggle('font-semibold', isActive);
    btn.classList.toggle('border-slate-800', !isActive);
    btn.classList.toggle('text-slate-300', !isActive);
  });

  updatePersonaBadgeText();
  if (expiryTickerId !== null) {
    clearInterval(expiryTickerId);
    expiryTickerId = null;
  }
  if (AuthState.token && AuthState.expiresAt) {
    expiryTickerId = setInterval(updatePersonaBadgeText, 1000);
  }
}

function updatePersonaBadgeText() {
  const dotEl = document.getElementById('active-persona-dot');
  const textEl = document.getElementById('active-persona-text');
  if (!dotEl || !textEl) {
    return;
  }

  if (!AuthState.token) {
    dotEl.className = 'h-2 w-2 rounded-full bg-slate-600';
    textEl.textContent = 'Unauthenticated';
    return;
  }

  let expirySuffix = '';
  if (AuthState.expiresAt) {
    const remainingSec = Math.max(0, Math.floor((Date.parse(AuthState.expiresAt) - Date.now()) / 1000));
    const mins = Math.floor(remainingSec / 60);
    const secs = String(remainingSec % 60).padStart(2, '0');
    expirySuffix = remainingSec > 0 ? ` • ${mins}m ${secs}s` : ' • EXPIRED';
    if (remainingSec === 0) {
      dotEl.className = 'h-2 w-2 rounded-full bg-rose-500';
      textEl.textContent = `${AuthState.username} [${AuthState.roles.join(', ')}]${expirySuffix}`;
      return;
    }
  }

  dotEl.className = 'h-2 w-2 rounded-full bg-emerald-400';
  const roleLabel = AuthState.roles.length > 0 ? AuthState.roles.join(', ') : 'NO_ROLE';
  textEl.textContent = `${AuthState.username} [${roleLabel}]${expirySuffix}`;
}

/**
 * Shared authenticated fetch wrapper injecting Bearer JWT and parsing RFC 7807 ProblemDetail errors.
 * @param {string} url
 * @param {RequestInit} [options]
 * @returns {Promise<any>}
 */
async function apiFetch(url, options = {}) {
  const headers = new Headers(options.headers || {});
  if (AuthState.token && !headers.has('Authorization')) {
    headers.set('Authorization', `Bearer ${AuthState.token}`);
  }
  const isFormData = typeof FormData !== 'undefined' && options.body instanceof FormData;
  if (!isFormData && !headers.has('Content-Type')) {
    headers.set('Content-Type', 'application/json');
  }

  const response = await fetch(url, {
    ...options,
    headers,
  });

  if (!response.ok) {
    throw await buildApiError(response);
  }

  if (response.status === 204) {
    return null;
  }
  const contentType = response.headers.get('content-type') || '';
  if (contentType.includes('application/json') || contentType.includes('application/problem+json')) {
    return response.json();
  }
  return response.text();
}

async function buildApiError(response) {
  let problem = null;
  try {
    const contentType = response.headers.get('content-type') || '';
    if (contentType.includes('json')) {
      problem = await response.json();
    } else {
      const text = await response.text();
      if (text) {
        problem = { detail: text };
      }
    }
  } catch {
    problem = null;
  }

  const title = (problem && problem.title) || response.statusText || `HTTP ${response.status}`;
  const detail = (problem && problem.detail) || `Request failed with status ${response.status}`;
  const err = new Error(`${title}: ${detail}`);
  err.status = (problem && problem.status) || response.status;
  err.title = title;
  err.detail = detail;
  err.problem = problem;
  return err;
}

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
 * @param {'success'|'error'|'warning'|'warn'|'info'} type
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

  const normalizedType = type === 'warn' ? 'warning' : type;
  const palette = {
    success: 'bg-emerald-950/95 border-emerald-500/50 text-emerald-100',
    error: 'bg-rose-950/95 border-rose-500/50 text-rose-100',
    warning: 'bg-amber-950/95 border-amber-500/50 text-amber-100',
    info: 'bg-slate-900/95 border-sky-500/50 text-sky-100',
  };

  banner.className = `fixed top-4 right-4 z-50 max-w-md w-full shadow-2xl rounded-xl border px-4 py-3 text-sm backdrop-blur toast-enter ${palette[normalizedType] || palette.info}`;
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

/**
 * Restores persisted DemoState from sessionStorage (`ledgerguard_demo_v1`).
 */
function loadDemoState() {
  try {
    const raw = sessionStorage.getItem(DEMO_STORAGE_KEY);
    if (!raw) {
      return false;
    }
    const parsed = JSON.parse(raw);
    if (!parsed || typeof parsed !== 'object') {
      return false;
    }
    DemoState.alreadySeeded = Boolean(parsed.alreadySeeded);
    DemoState.accounts = parsed.accounts && typeof parsed.accounts === 'object' ? parsed.accounts : {};
    DemoState.seededPaymentRefs = Array.isArray(parsed.seededPaymentRefs) ? parsed.seededPaymentRefs : [];
    DemoState.sampleRazorpayCsv = typeof parsed.sampleRazorpayCsv === 'string' ? parsed.sampleRazorpayCsv : '';
    return Object.keys(DemoState.accounts).length > 0 || Boolean(DemoState.sampleRazorpayCsv);
  } catch {
    clearDemoState();
    return false;
  }
}

/**
 * Persists DemoState into sessionStorage (`ledgerguard_demo_v1`) and updates the header badge.
 * @param {object} seedResponse
 */
function saveDemoState(seedResponse) {
  DemoState.alreadySeeded = Boolean(seedResponse && seedResponse.alreadySeeded);
  DemoState.accounts = seedResponse && seedResponse.accounts && typeof seedResponse.accounts === 'object'
    ? seedResponse.accounts
    : {};
  DemoState.seededPaymentRefs = seedResponse && Array.isArray(seedResponse.seededPaymentRefs)
    ? seedResponse.seededPaymentRefs
    : [];
  DemoState.sampleRazorpayCsv = seedResponse && typeof seedResponse.sampleRazorpayCsv === 'string'
    ? seedResponse.sampleRazorpayCsv
    : '';

  sessionStorage.setItem(DEMO_STORAGE_KEY, JSON.stringify({
    alreadySeeded: DemoState.alreadySeeded,
    accounts: DemoState.accounts,
    seededPaymentRefs: DemoState.seededPaymentRefs,
    sampleRazorpayCsv: DemoState.sampleRazorpayCsv,
  }));
  renderSeedBar();
}

function clearDemoState() {
  DemoState.alreadySeeded = false;
  DemoState.accounts = {};
  DemoState.seededPaymentRefs = [];
  DemoState.sampleRazorpayCsv = '';
  sessionStorage.removeItem(DEMO_STORAGE_KEY);
  renderSeedBar();
}

/**
 * Calls POST /api/v1/dev/seed-demo idempotently, caches accounts + sample CSV, and broadcasts `ledgerguard:demo-seeded`.
 */
async function seedDemoData() {
  if (isSeedingDemo) {
    return null;
  }

  const button = document.getElementById('btn-seed-demo');
  const spinner = document.getElementById('seed-demo-spinner');
  isSeedingDemo = true;
  if (button) {
    button.disabled = true;
  }
  if (spinner) {
    spinner.classList.remove('hidden');
  }

  try {
    const data = await apiFetch('/api/v1/dev/seed-demo', { method: 'POST' });
    saveDemoState(data);

    const accountCount = Object.keys(DemoState.accounts).length;
    const paymentCount = DemoState.seededPaymentRefs.length;
    const csvReady = DemoState.sampleRazorpayCsv ? 'Sample Razorpay CSV cached.' : 'Ready.';

    if (DemoState.alreadySeeded) {
      showToast(
        'success',
        'Demo Data Reused (Idempotent)',
        `${accountCount} accounts & ${paymentCount} payments already present. ${csvReady}`,
      );
    } else {
      showToast(
        'success',
        'Demo Environment Seeded',
        `Created ${accountCount} double-entry accounts & ${paymentCount} payments. ${csvReady}`,
      );
    }

    window.dispatchEvent(new CustomEvent('ledgerguard:demo-seeded', { detail: DemoState }));
    return DemoState;
  } catch (error) {
    if (error && (error.status === 404 || error.status === 403)) {
      const statusBadge = document.getElementById('seed-status-badge');
      if (statusBadge) {
        statusBadge.textContent = 'Disabled in prod';
        statusBadge.className = 'mono-code px-2 py-0.5 rounded bg-amber-950/60 border border-amber-500/40 text-[11px] text-amber-300';
      }
      showToast(
        'warn',
        'Demo Seeder Disabled',
        'Dev seed endpoint (/api/v1/dev/seed-demo) is unavailable in prod profile.',
      );
      return null;
    }
    showToast('error', 'Demo Seed Failed', (error && (error.detail || error.message)) || 'Unable to seed demo data');
    return null;
  } finally {
    isSeedingDemo = false;
    if (button) {
      button.disabled = false;
    }
    if (spinner) {
      spinner.classList.add('hidden');
    }
  }
}

/**
 * Renders `#seed-status-badge` and `#seed-accounts-summary` from DemoState.
 */
function renderSeedBar() {
  const statusBadge = document.getElementById('seed-status-badge');
  const summaryEl = document.getElementById('seed-accounts-summary');
  if (!statusBadge || !summaryEl) {
    return;
  }

  const accountKeys = Object.keys(DemoState.accounts || {});
  const isPopulated = accountKeys.length > 0 || Boolean(DemoState.sampleRazorpayCsv);
  if (!isPopulated) {
    statusBadge.textContent = 'Not seeded yet';
    statusBadge.className = 'mono-code px-2 py-0.5 rounded bg-slate-900 border border-slate-800 text-[11px] text-slate-400';
    summaryEl.textContent = '';
    summaryEl.classList.add('hidden');
    return;
  }

  const paymentCount = (DemoState.seededPaymentRefs || []).length;
  const csvPart = DemoState.sampleRazorpayCsv ? 'Sample CSV Ready' : 'CSV Pending';
  statusBadge.textContent = `${accountKeys.length} Demo Accounts • ${paymentCount} Payments • ${csvPart}`;
  statusBadge.className = 'mono-code px-2 py-0.5 rounded bg-emerald-950/60 border border-emerald-500/40 text-[11px] text-emerald-300';

  const orderedCodes = [
    ...CANONICAL_DEMO_ACCOUNT_ORDER.filter((code) => Object.prototype.hasOwnProperty.call(DemoState.accounts, code)),
    ...accountKeys.filter((code) => !CANONICAL_DEMO_ACCOUNT_ORDER.includes(code)),
  ];
  summaryEl.textContent = orderedCodes.join(', ');
  summaryEl.title = orderedCodes.map((code) => `${code}: ${DemoState.accounts[code]}`).join('\n');
  summaryEl.classList.remove('hidden');
}

/**
 * Copies cached seeded account codes & UUIDs to the clipboard for quick inspection/API use.
 */
async function copyDemoAccountsSummary() {
  const entries = Object.entries(DemoState.accounts || {});
  if (entries.length === 0) {
    return;
  }
  const text = entries.map(([code, id]) => `${code}=${id}`).join('\n');
  try {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      await navigator.clipboard.writeText(text);
      showToast('info', 'Demo Account UUIDs Copied', `${entries.length} account identifiers copied to clipboard.`);
    }
  } catch {
    showToast('info', 'Seeded Accounts Ready', entries.map(([code]) => code).join(', '));
  }
}

document.addEventListener('DOMContentLoaded', async () => {
  switchTab('tab-ledger');
  loadDemoState();
  renderSeedBar();

  const restored = loadAuthState();
  if (restored) {
    renderPersonaBar();
  } else {
    renderPersonaBar();
    await switchPersona('ops.alice', ['OPS_MAKER'], { silent: true });
  }
});
