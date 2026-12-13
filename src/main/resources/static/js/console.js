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

let AccountsState = [];

const IngestionState = {
  capturedByKey: {},
  isSubmitting: false,
};

const JournalsState = {
  items: [],
  reversedIds: new Set(),
  targetJournalId: null,
  targetReferenceId: null,
  isReversing: false,
};

const ReconState = {
  selectedBatchId: null,
  batches: [],
  breaks: [],
  selectedBreakId: null,
  selectedFileName: 'razorpay-settlement.csv',
  isUploading: false,
};

const TriageState = {
  currentBreak: null,
  latestTriage: null,
  isTriaging: false,
  isSubmittingApproval: false,
};

const ApprovalsState = {
  items: [],
  isDecidingId: null,
};

const AuditState = {
  events: [],
  lastVerification: null,
  isLoading: false,
  isVerifying: false,
};

const OutboxState = {
  events: [],
  isLoading: false,
  replayingId: null,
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
    await loadAccounts();
    await loadJournals();
    await loadReversalRequests();
    await loadReconBatches();
    await loadReconBreaks();
    await loadApprovalsQueue();
    await loadAuditEvents();
    await loadOutboxDlq();
    await loadTelemetryMetrics();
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
  Promise.resolve(loadAccounts())
    .then(() => loadJournals())
    .then(() => loadReversalRequests())
    .then(() => loadReconBatches())
    .then(() => loadReconBreaks())
    .then(() => loadApprovalsQueue())
    .then(() => loadAuditEvents())
    .then(() => loadOutboxDlq())
    .then(() => loadTelemetryMetrics());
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

  const responseCorrelationId = response.headers.get('X-Correlation-Id');
  if (responseCorrelationId) {
    updateLastTraceBadge(responseCorrelationId);
  }

  if (!response.ok) {
    throw await buildApiError(response, responseCorrelationId);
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

async function buildApiError(response, responseCorrelationId) {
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
  const traceId = (problem && problem.correlationId) || responseCorrelationId || null;
  if (traceId) {
    updateLastTraceBadge(traceId);
  }
  const traceSuffix = traceId ? ` (Trace: ${traceId.slice(0, 8)})` : '';
  const err = new Error(`${title}: ${detail}${traceSuffix}`);
  err.status = (problem && problem.status) || response.status;
  err.title = title;
  err.detail = `${detail}${traceSuffix}`;
  err.correlationId = traceId;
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

  if (tabId === 'tab-approvals' && AuthState.token) {
    loadApprovalsQueue();
  } else if (tabId === 'tab-audit' && AuthState.token) {
    loadTelemetryMetrics();
    loadAuditEvents();
    loadOutboxDlq();
  }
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

/**
 * Formats integer paise into Indian Rupee display (`₹1,234.56`).
 * @param {number} paise
 * @returns {string}
 */
function formatPaise(paise) {
  const numeric = Number(paise || 0);
  if (!Number.isFinite(numeric)) {
    return '₹0.00';
  }
  const sign = numeric < 0 ? '-' : '';
  const rupees = Math.abs(numeric) / 100;
  return `${sign}₹${rupees.toLocaleString('en-IN', {
    minimumFractionDigits: 2,
    maximumFractionDigits: 2,
  })}`;
}

function escapeHtml(value) {
  return String(value ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

const ACCOUNT_CATEGORY_BADGES = {
  ASSET: 'bg-sky-500/15 text-sky-300 border-sky-500/40',
  LIABILITY: 'bg-amber-500/15 text-amber-300 border-amber-500/40',
  EXPENSE: 'bg-rose-500/15 text-rose-300 border-rose-500/40',
  REVENUE: 'bg-emerald-500/15 text-emerald-300 border-emerald-500/40',
  CLEARING: 'bg-indigo-500/15 text-indigo-300 border-indigo-500/40',
  EQUITY: 'bg-amber-500/15 text-amber-300 border-amber-500/40',
};

const DEBIT_NORMAL_CATEGORIES = new Set(['ASSET', 'EXPENSE']);

/**
 * Fetches paginated accounts from GET /api/v1/accounts and renders the Chart of Accounts + live Trial Balance pill.
 */
async function loadAccounts() {
  const emptyStateEl = document.getElementById('accounts-empty-state');
  const tableWrapperEl = document.getElementById('accounts-table-wrapper');
  const tbodyEl = document.getElementById('accounts-table-body');
  const trialPillEl = document.getElementById('trial-balance-pill');
  const refreshBtn = document.getElementById('btn-refresh-accounts');
  if (!emptyStateEl || !tableWrapperEl || !tbodyEl || !trialPillEl) {
    return null;
  }

  if (!AuthState.token) {
    AccountsState = [];
    populateAccountDropdowns([]);
    tbodyEl.innerHTML = '';
    tableWrapperEl.classList.add('hidden');
    emptyStateEl.classList.remove('hidden');
    trialPillEl.textContent = 'Auth Required';
    trialPillEl.className = 'mono-code px-2.5 py-1 rounded-full border border-slate-700 bg-slate-950 text-[11px] font-medium text-slate-400';
    return null;
  }

  if (refreshBtn) {
    refreshBtn.disabled = true;
  }

  try {
    const pageData = await apiFetch('/api/v1/accounts?page=0&size=50');
    const accounts = Array.isArray(pageData && pageData.content) ? pageData.content : [];
    AccountsState = accounts;
    populateAccountDropdowns(accounts);

    if (accounts.length === 0) {
      tbodyEl.innerHTML = '';
      tableWrapperEl.classList.add('hidden');
      emptyStateEl.classList.remove('hidden');
      trialPillEl.textContent = 'Debits ₹0.00 = Credits ₹0.00 • BALANCED';
      trialPillEl.className = 'mono-code px-2.5 py-1 rounded-full border border-emerald-500/40 bg-emerald-950/60 text-[11px] font-semibold text-emerald-300';
      return [];
    }

    let totalDebitsPaise = 0;
    let totalCreditsPaise = 0;

    tbodyEl.innerHTML = accounts.map((acc) => {
      const category = String(acc.accountType || acc.type || 'UNKNOWN').toUpperCase();
      const balancePaise = Number(acc.balancePaise || 0);
      if (DEBIT_NORMAL_CATEGORIES.has(category)) {
        totalDebitsPaise += balancePaise;
      } else {
        totalCreditsPaise += balancePaise;
      }

      const badgeClass = ACCOUNT_CATEGORY_BADGES[category] || 'bg-slate-800 text-slate-300 border-slate-700';
      const uuid = String(acc.id || '');
      const shortUuid = uuid.length > 14 ? `${uuid.slice(0, 8)}…${uuid.slice(-4)}` : uuid;
      const balanceColor = balancePaise < 0 ? 'text-rose-300' : 'text-slate-100';

      return `
        <tr class="hover:bg-slate-900/70 transition-colors">
          <td class="px-3 py-2.5 font-medium text-slate-100 mono-code whitespace-nowrap">${escapeHtml(acc.code)}</td>
          <td class="px-3 py-2.5 text-slate-300">${escapeHtml(acc.name)}</td>
          <td class="px-3 py-2.5 whitespace-nowrap">
            <span class="inline-flex items-center px-2 py-0.5 rounded-md border text-[10px] font-semibold tracking-wide ${badgeClass}">
              ${escapeHtml(category)}
            </span>
          </td>
          <td class="px-3 py-2.5 text-right mono-code ${balanceColor} whitespace-nowrap">${escapeHtml(balancePaise.toLocaleString('en-IN'))} p</td>
          <td class="px-3 py-2.5 text-right mono-code font-semibold ${balanceColor} whitespace-nowrap">${escapeHtml(formatPaise(balancePaise))}</td>
          <td class="px-3 py-2.5 whitespace-nowrap">
            <div class="inline-flex items-center gap-1.5">
              <span class="mono-code text-[11px] text-slate-400" title="${escapeHtml(uuid)}">${escapeHtml(shortUuid)}</span>
              <button type="button" data-action="copy-account-uuid" data-uuid="${escapeHtml(uuid)}" data-code="${escapeHtml(acc.code)}" class="px-1.5 py-0.5 rounded border border-slate-700 bg-slate-900 hover:bg-slate-800 text-[10px] text-slate-300 transition" title="Copy full account UUID">
                Copy
              </button>
            </div>
          </td>
        </tr>
      `;
    }).join('');

    tableWrapperEl.classList.remove('hidden');
    emptyStateEl.classList.add('hidden');

    if (totalDebitsPaise === totalCreditsPaise) {
      trialPillEl.textContent = `Debits ${formatPaise(totalDebitsPaise)} = Credits ${formatPaise(totalCreditsPaise)} • BALANCED`;
      trialPillEl.className = 'mono-code px-2.5 py-1 rounded-full border border-emerald-500/40 bg-emerald-950/60 text-[11px] font-semibold text-emerald-300';
    } else {
      const variancePaise = totalDebitsPaise - totalCreditsPaise;
      trialPillEl.textContent = `Debits ${formatPaise(totalDebitsPaise)} ≠ Credits ${formatPaise(totalCreditsPaise)} • DIFF ${formatPaise(variancePaise)}`;
      trialPillEl.className = 'mono-code px-2.5 py-1 rounded-full border border-rose-500/50 bg-rose-950/70 text-[11px] font-semibold text-rose-300';
    }

    return accounts;
  } catch (error) {
    trialPillEl.textContent = 'Accounts Load Error';
    trialPillEl.className = 'mono-code px-2.5 py-1 rounded-full border border-rose-500/40 bg-rose-950/60 text-[11px] font-semibold text-rose-300';
    showToast('error', 'Failed to Load Accounts', (error && (error.detail || error.message)) || 'Unable to query /api/v1/accounts');
    return null;
  } finally {
    if (refreshBtn) {
      refreshBtn.disabled = false;
    }
  }
}

/**
 * Copies a single ledger account UUID to clipboard.
 */
async function copyAccountUuid(uuid, code) {
  if (!uuid) {
    return;
  }
  try {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      await navigator.clipboard.writeText(uuid);
      showToast('info', 'Account UUID Copied', `${code}: ${uuid}`);
      return;
    }
  } catch {
    // Fallback below
  }
  showToast('info', `Account UUID (${code})`, uuid);
}

window.addEventListener('ledgerguard:demo-seeded', async () => {
  await loadAccounts();
  await loadJournals();
  await loadReconBatches();
  await loadReconBreaks();
});

window.addEventListener('ledgerguard:recon-batch-uploaded', async () => {
  await loadReconBreaks();
});

window.addEventListener('ledgerguard:recon-batch-selected', async () => {
  await loadReconBreaks();
});

/**
 * Populates `#ingest-debit-account` and `#ingest-credit-account` from cached AccountsState.
 * Defaults to DEMO_SETTLEMENT_CLEARING (debit) and DEMO_MERCHANT_PAYABLE (credit) when present.
 * @param {Array<object>} accounts
 */
function populateAccountDropdowns(accounts) {
  const debitSelect = document.getElementById('ingest-debit-account');
  const creditSelect = document.getElementById('ingest-credit-account');
  if (!debitSelect || !creditSelect) {
    return;
  }

  if (!Array.isArray(accounts) || accounts.length === 0) {
    const placeholder = '<option value="">No accounts loaded — seed or refresh</option>';
    debitSelect.innerHTML = placeholder;
    creditSelect.innerHTML = placeholder;
    return;
  }

  const optionsHtml = accounts.map((acc) => {
    const label = `${acc.code} (${acc.accountType || acc.type || 'ACCOUNT'}) — ${formatPaise(acc.balancePaise)}`;
    return `<option value="${escapeHtml(acc.id)}">${escapeHtml(label)}</option>`;
  }).join('');

  const prevDebit = debitSelect.value;
  const prevCredit = creditSelect.value;

  debitSelect.innerHTML = optionsHtml;
  creditSelect.innerHTML = optionsHtml;

  const hasId = (id) => Boolean(id && accounts.some((a) => String(a.id) === String(id)));
  const clearingAcc = accounts.find((a) => a.code === 'DEMO_SETTLEMENT_CLEARING');
  const payableAcc = accounts.find((a) => a.code === 'DEMO_MERCHANT_PAYABLE');

  if (hasId(prevDebit)) {
    debitSelect.value = prevDebit;
  } else if (clearingAcc) {
    debitSelect.value = clearingAcc.id;
  } else if (accounts[0]) {
    debitSelect.value = accounts[0].id;
  }

  if (hasId(prevCredit)) {
    creditSelect.value = prevCredit;
  } else if (payableAcc) {
    creditSelect.value = payableAcc.id;
  } else if (accounts[1]) {
    creditSelect.value = accounts[1].id;
  } else if (accounts[0]) {
    creditSelect.value = accounts[0].id;
  }
}

/**
 * Generates a fresh `pay-req-<timestamp>-<rand>` key in `#ingest-idempotency-key`.
 */
function regenerateIdempotencyKey() {
  const input = document.getElementById('ingest-idempotency-key');
  if (!input) {
    return '';
  }
  const rand = Math.random().toString(36).slice(2, 8);
  const key = `pay-req-${Date.now()}-${rand}`;
  input.value = key;
  return key;
}

/**
 * Updates `#ingest-amount-inr` live preview from `#ingest-amount-paise`.
 */
function updateIngestAmountPreview() {
  const input = document.getElementById('ingest-amount-paise');
  const preview = document.getElementById('ingest-amount-inr');
  if (!input || !preview) {
    return;
  }
  const value = Number(input.value);
  if (!Number.isFinite(value) || value <= 0) {
    preview.textContent = 'Invalid amount';
    preview.className = 'mono-code text-[11px] font-semibold text-rose-300';
    return;
  }
  preview.textContent = formatPaise(Math.trunc(value));
  preview.className = 'mono-code text-[11px] font-semibold text-emerald-300';
}

/**
 * Submits `POST /api/v1/payments` with explicit `Idempotency-Key` header.
 * @param {boolean} isReplay - Re-submits the existing key and payment reference to verify deduplication.
 */
async function submitPaymentCapture(isReplay = false) {
  if (IngestionState.isSubmitting) {
    return null;
  }

  const keyInput = document.getElementById('ingest-idempotency-key');
  const refInput = document.getElementById('ingest-payment-ref');
  const amountInput = document.getElementById('ingest-amount-paise');
  const debitSelect = document.getElementById('ingest-debit-account');
  const creditSelect = document.getElementById('ingest-credit-account');
  const descInput = document.getElementById('ingest-description');
  const captureBtn = document.getElementById('btn-capture-payment');
  const replayBtn = document.getElementById('btn-replay-payment');
  const resultBox = document.getElementById('ingest-result-box');

  if (!keyInput || !refInput || !amountInput || !debitSelect || !creditSelect || !descInput || !resultBox) {
    return null;
  }

  if (!AuthState.token) {
    showToast('warn', 'Authentication Required', 'Select an Ingestion or Admin persona before capturing payments.');
    return null;
  }

  let idempotencyKey = (keyInput.value || '').trim();
  if (!idempotencyKey && !isReplay) {
    idempotencyKey = regenerateIdempotencyKey();
  }
  const paymentRef = (refInput.value || '').trim();
  const amountPaise = Number(amountInput.value);
  const clearingAccountId = (debitSelect.value || '').trim();
  const sourceAccountId = (creditSelect.value || '').trim();
  const description = (descInput.value || '').trim();

  if (!idempotencyKey || !paymentRef || !clearingAccountId || !sourceAccountId || !description || !Number.isInteger(amountPaise) || amountPaise <= 0) {
    showToast('warn', 'Validation Error', 'Provide valid Idempotency-Key, Payment Ref, positive integer Paise, Debit/Credit accounts, and description.');
    return null;
  }

  IngestionState.isSubmitting = true;
  if (captureBtn) {
    captureBtn.disabled = true;
  }
  if (replayBtn) {
    replayBtn.disabled = true;
  }

  const payload = {
    referenceId: paymentRef,
    sourceAccountId,
    clearingAccountId,
    amountPaise,
    description,
  };

  try {
    const data = await apiFetch('/api/v1/payments', {
      method: 'POST',
      headers: {
        'Idempotency-Key': idempotencyKey,
      },
      body: JSON.stringify(payload),
    });

    const previouslySeenJournalId = IngestionState.capturedByKey[idempotencyKey];
    const isIdempotentReplay = Boolean(
      isReplay || (previouslySeenJournalId && previouslySeenJournalId === data.journalEntryId),
    );
    IngestionState.capturedByKey[idempotencyKey] = data.journalEntryId;

    const statusBadgeClass = isIdempotentReplay
      ? 'bg-amber-500/15 text-amber-300 border-amber-500/40'
      : 'bg-emerald-500/15 text-emerald-300 border-emerald-500/40';
    const statusLabel = isIdempotentReplay ? 'IDEMPOTENT REPLAY' : 'NEW POSTING';

    resultBox.className = 'mt-4 rounded-lg border border-slate-700 bg-slate-950/90 p-3 text-xs space-y-1.5';
    resultBox.innerHTML = `
      <div class="flex items-center justify-between gap-2">
        <span class="inline-flex items-center px-2 py-0.5 rounded border text-[10px] font-semibold ${statusBadgeClass}">
          ${statusLabel}
        </span>
        <span class="mono-code text-[11px] text-slate-400">${escapeHtml(data.entryType || 'PAYMENT')}</span>
      </div>
      <div class="grid grid-cols-1 gap-1 pt-1 text-[11px]">
        <div class="flex items-center justify-between gap-2">
          <span class="text-slate-400">Journal Entry ID:</span>
          <span class="mono-code text-slate-200 select-all">${escapeHtml(data.journalEntryId || '—')}</span>
        </div>
        <div class="flex items-center justify-between gap-2">
          <span class="text-slate-400">Payment Ref:</span>
          <span class="mono-code text-sky-300">${escapeHtml(data.referenceId || paymentRef)}</span>
        </div>
        <div class="flex items-center justify-between gap-2">
          <span class="text-slate-400">Idempotency-Key:</span>
          <span class="mono-code text-slate-300 truncate max-w-[220px]" title="${escapeHtml(idempotencyKey)}">${escapeHtml(idempotencyKey)}</span>
        </div>
      </div>
    `;
    resultBox.classList.remove('hidden');

    if (isIdempotentReplay) {
      showToast(
        'info',
        'Idempotent Replay Confirmed',
        `Returned existing journal ${data.journalEntryId} with zero duplicate posting.`,
      );
    } else {
      showToast(
        'success',
        'Payment Captured',
        `${paymentRef} (${formatPaise(amountPaise)}) posted as journal ${data.journalEntryId}.`,
      );
    }

    await loadAccounts();
    await loadJournals();
    return data;
  } catch (error) {
    const status = error && error.status;
    resultBox.classList.remove('hidden');

    if (status === 403) {
      resultBox.className = 'mt-4 rounded-lg border border-rose-500/40 bg-rose-950/40 p-3 text-xs space-y-1 text-rose-200';
      resultBox.innerHTML = `
        <div class="font-semibold text-rose-300">403 Forbidden — Active persona lacks payment ingestion permission</div>
        <p class="text-[11px] text-rose-200/90">
          <span class="mono-code">POST /api/v1/payments</span> requires <span class="mono-code font-semibold">INGESTION</span> or <span class="mono-code font-semibold">ADMIN</span> role. Switch persona to <span class="font-semibold text-white">Ingestion</span> or <span class="font-semibold text-white">Admin</span> above and retry.
        </p>
      `;
      showToast(
        'error',
        '403 Forbidden',
        'Current persona cannot ingest payments. Switch to Ingestion (svc.ingestion) or Admin (admin.dave).',
      );
    } else if (status === 409) {
      resultBox.className = 'mt-4 rounded-lg border border-amber-500/40 bg-amber-950/40 p-3 text-xs space-y-1 text-amber-200';
      resultBox.innerHTML = `
        <div class="font-semibold text-amber-300">409 Conflict — Canonical SHA-256 Payload Mismatch</div>
        <p class="text-[11px] text-amber-200/90">${escapeHtml(error.detail || 'Idempotency-Key was already used with a different request payload.')}</p>
      `;
      showToast('error', '409 Idempotency Conflict', error.detail || 'Idempotency-Key reused with mutated payload.');
    } else {
      resultBox.className = 'mt-4 rounded-lg border border-rose-500/40 bg-rose-950/40 p-3 text-xs space-y-1 text-rose-200';
      resultBox.innerHTML = `
        <div class="font-semibold text-rose-300">${escapeHtml((error && error.title) || 'Payment Capture Error')}</div>
        <p class="text-[11px] text-rose-200/90">${escapeHtml((error && (error.detail || error.message)) || 'Request failed')}</p>
      `;
      showToast('error', 'Payment Capture Failed', (error && (error.detail || error.message)) || 'Unable to capture payment');
    }
    return null;
  } finally {
    IngestionState.isSubmitting = false;
    if (captureBtn) {
      captureBtn.disabled = false;
    }
    if (replayBtn) {
      replayBtn.disabled = false;
    }
  }
}

const JOURNAL_TYPE_BADGES = {
  PAYMENT: 'bg-sky-500/15 text-sky-300 border-sky-500/40',
  ADJUSTMENT: 'bg-amber-500/15 text-amber-300 border-amber-500/40',
  REVERSAL: 'bg-rose-500/15 text-rose-300 border-rose-500/40',
};

function resolveAccountLabel(accountId) {
  const idStr = String(accountId || '');
  const matched = AccountsState.find((acc) => String(acc.id) === idStr);
  if (matched && matched.code) {
    return matched.code;
  }
  return idStr.length > 14 ? `${idStr.slice(0, 8)}…${idStr.slice(-4)}` : (idStr || 'UNKNOWN');
}

function formatJournalTimestamp(isoString) {
  if (!isoString) {
    return '—';
  }
  const date = new Date(isoString);
  if (Number.isNaN(date.getTime())) {
    return String(isoString);
  }
  return date.toLocaleString('en-IN', {
    month: 'short',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
    hour12: false,
  });
}

function hasReversalRequestPrivilege() {
  const roles = Array.isArray(AuthState.roles) ? AuthState.roles : [];
  return roles.includes('OPS_MAKER')
    || roles.includes('OPS_CHECKER')
    || roles.includes('SENIOR_CHECKER')
    || roles.includes('ADMIN');
}

function hasJournalReversalPrivilege() {
  const roles = Array.isArray(AuthState.roles) ? AuthState.roles : [];
  return roles.includes('OPS_CHECKER') || roles.includes('SENIOR_CHECKER') || roles.includes('ADMIN');
}

function renderJournalsRowAction(journal, entryType, isReversed) {
  const canRequest = hasReversalRequestPrivilege();
  if (!canRequest) {
    return '<span class="text-[11px] text-slate-500" title="Reversal request requires OPS_MAKER, OPS_CHECKER, SENIOR_CHECKER, or ADMIN role">Ops / Checker only</span>';
  }
  const disableReverse = isReversed || entryType === 'REVERSAL';
  const disabledTitle = entryType === 'REVERSAL'
    ? 'Reversal contra-entries cannot be reversed'
    : (isReversed ? 'Journal entry has already been reversed' : 'Request two-step contra-entry reversal');
  return `<button type="button" data-action="open-reversal-modal" data-journal-id="${escapeHtml(journal.id)}" data-reference-id="${escapeHtml(journal.referenceId)}" ${disableReverse ? 'disabled' : ''} title="${escapeHtml(disabledTitle)}" class="px-2.5 py-1 rounded-md border border-rose-500/40 bg-rose-950/40 hover:bg-rose-900/60 disabled:opacity-40 disabled:cursor-not-allowed disabled:hover:bg-rose-950/40 text-[11px] font-medium text-rose-200 transition">
              Request Reversal
            </button>`;
}

function extractReversedReferences(journals) {
  const refs = new Set();
  journals.forEach((j) => {
    if (String(j.entryType || '').toUpperCase() === 'REVERSAL' && typeof j.description === 'string') {
      const match = /^Reversal of (.+?):\s/.exec(j.description);
      if (match && match[1]) {
        refs.add(match[1].trim().toUpperCase());
      }
    }
  });
  return refs;
}

/**
 * Fetches recent paginated journal entries from GET /api/v1/journals and renders #journals-table-body.
 */
async function loadJournals() {
  const emptyStateEl = document.getElementById('journals-empty-state');
  const tableWrapperEl = document.getElementById('journals-table-wrapper');
  const tbodyEl = document.getElementById('journals-table-body');
  const countBadgeEl = document.getElementById('journals-count-badge');
  const refreshBtn = document.getElementById('btn-refresh-journals');
  if (!emptyStateEl || !tableWrapperEl || !tbodyEl || !countBadgeEl) {
    return null;
  }

  if (!AuthState.token) {
    JournalsState.items = [];
    tbodyEl.innerHTML = '';
    tableWrapperEl.classList.add('hidden');
    emptyStateEl.classList.remove('hidden');
    countBadgeEl.textContent = 'Auth Required';
    return null;
  }

  if (refreshBtn) {
    refreshBtn.disabled = true;
  }

  try {
    const pageData = await apiFetch('/api/v1/journals?page=0&size=25');
    const journals = Array.isArray(pageData && pageData.content) ? pageData.content : [];
    JournalsState.items = journals;

    const totalElements = typeof (pageData && pageData.totalElements) === 'number'
      ? pageData.totalElements
      : journals.length;
    countBadgeEl.textContent = `${totalElements} Journal${totalElements === 1 ? '' : 's'}`;

    if (journals.length === 0) {
      tbodyEl.innerHTML = '';
      tableWrapperEl.classList.add('hidden');
      emptyStateEl.classList.remove('hidden');
      return [];
    }

    const reversedRefs = extractReversedReferences(journals);

    tbodyEl.innerHTML = journals.map((journal) => {
      const entryType = String(journal.entryType || 'PAYMENT').toUpperCase();
      const typeBadgeClass = JOURNAL_TYPE_BADGES[entryType] || 'bg-slate-800 text-slate-300 border-slate-700';
      const refUpper = String(journal.referenceId || '').trim().toUpperCase();
      const isReversed = Boolean(
        journal.status === 'REVERSED'
        || JournalsState.reversedIds.has(String(journal.id))
        || (entryType !== 'REVERSAL' && refUpper && reversedRefs.has(refUpper)),
      );

      const postings = Array.isArray(journal.postings) ? journal.postings : [];
      const legsHtml = postings.map((p) => {
        const isDebit = String(p.direction || '').toUpperCase() === 'DEBIT';
        const dirClass = isDebit
          ? 'text-sky-300 bg-sky-500/10 border-sky-500/30'
          : 'text-emerald-300 bg-emerald-500/10 border-emerald-500/30';
        const dirShort = isDebit ? 'DR' : 'CR';
        const accountLabel = resolveAccountLabel(p.accountId);
        return `<span class="inline-flex items-center gap-1 px-1.5 py-0.5 rounded border text-[10px] mono-code ${dirClass}">${dirShort} ${escapeHtml(accountLabel)} ${escapeHtml(formatPaise(p.amountPaise))}</span>`;
      }).join(' <span class="text-slate-600">/</span> ');

      let statusHtml;
      if (entryType === 'REVERSAL') {
        statusHtml = '<span class="inline-flex items-center px-2 py-0.5 rounded-md border text-[10px] font-semibold bg-rose-500/15 text-rose-300 border-rose-500/40">CONTRA</span>';
      } else if (isReversed) {
        statusHtml = '<span class="inline-flex items-center px-2 py-0.5 rounded-md border text-[10px] font-semibold bg-amber-500/15 text-amber-300 border-amber-500/40">REVERSED</span>';
      } else {
        statusHtml = '<span class="inline-flex items-center px-2 py-0.5 rounded-md border text-[10px] font-semibold bg-emerald-500/15 text-emerald-300 border-emerald-500/40">ACTIVE</span>';
      }

      const actionHtml = renderJournalsRowAction(journal, entryType, isReversed);

      return `
        <tr class="hover:bg-slate-900/70 transition-colors">
          <td class="px-3 py-2.5 mono-code text-[11px] text-slate-400 whitespace-nowrap">${escapeHtml(formatJournalTimestamp(journal.createdAt))}</td>
          <td class="px-3 py-2.5 whitespace-nowrap">
            <span class="inline-flex items-center px-2 py-0.5 rounded-md border text-[10px] font-semibold tracking-wide ${typeBadgeClass}">
              ${escapeHtml(entryType)}
            </span>
          </td>
          <td class="px-3 py-2.5 max-w-[220px]">
            <div class="mono-code text-slate-100 font-medium truncate" title="${escapeHtml(journal.referenceId)}">${escapeHtml(journal.referenceId)}</div>
            <div class="text-[11px] text-slate-400 truncate" title="${escapeHtml(journal.description || '')}">${escapeHtml(journal.description || '')}</div>
          </td>
          <td class="px-3 py-2.5">
            <div class="flex flex-wrap items-center gap-1">${legsHtml || '<span class="text-slate-500">—</span>'}</div>
          </td>
          <td class="px-3 py-2.5 whitespace-nowrap">${statusHtml}</td>
          <td class="px-3 py-2.5 text-right whitespace-nowrap">${actionHtml}</td>
        </tr>
      `;
    }).join('');

    tableWrapperEl.classList.remove('hidden');
    emptyStateEl.classList.add('hidden');
    return journals;
  } catch (error) {
    countBadgeEl.textContent = 'Load Error';
    showToast('error', 'Failed to Load Journals', (error && (error.detail || error.message)) || 'Unable to query /api/v1/journals');
    return null;
  } finally {
    if (refreshBtn) {
      refreshBtn.disabled = false;
    }
  }
}

/**
 * Opens `#reversal-modal` populated with the target journal ID and reference.
 */
function openReversalModal(journalId, referenceId) {
  if (!hasReversalRequestPrivilege()) {
    showToast(
      'warn',
      'Ops Maker / Checker Role Required',
      'Requesting a reversal requires OPS_MAKER, OPS_CHECKER, SENIOR_CHECKER, or ADMIN. Switch persona above and retry.',
    );
    return;
  }
  const modal = document.getElementById('reversal-modal');
  const idEl = document.getElementById('reversal-modal-journal-id');
  const refEl = document.getElementById('reversal-modal-reference-id');
  const reasonInput = document.getElementById('reversal-reason-input');
  if (!modal || !idEl || !refEl || !reasonInput) {
    return;
  }

  JournalsState.targetJournalId = journalId;
  JournalsState.targetReferenceId = referenceId;
  idEl.textContent = journalId || '—';
  refEl.textContent = referenceId || '—';
  if (!reasonInput.value || !reasonInput.value.trim()) {
    reasonInput.value = 'Customer refund / operational contra-entry';
  }
  modal.classList.remove('hidden');
  reasonInput.focus();
}

/**
 * Closes `#reversal-modal` and clears active reversal target.
 */
function closeReversalModal() {
  const modal = document.getElementById('reversal-modal');
  if (modal) {
    modal.classList.add('hidden');
  }
  JournalsState.targetJournalId = null;
  JournalsState.targetReferenceId = null;
}

/**
 * Submits POST /api/v1/journals/{id}/reversal-requests to queue a two-step reversal request.
 */
async function submitJournalReversal() {
  if (JournalsState.isReversing || !JournalsState.targetJournalId) {
    return null;
  }

  const reasonInput = document.getElementById('reversal-reason-input');
  const confirmBtn = document.getElementById('btn-confirm-reversal');
  const reason = reasonInput ? reasonInput.value.trim() : '';
  if (!reason) {
    showToast('warn', 'Validation Error', 'Provide a non-blank reversal reason.');
    return null;
  }

  if (!AuthState.token) {
    showToast('warn', 'Authentication Required', 'Switch persona before requesting a journal reversal.');
    return null;
  }

  const journalId = JournalsState.targetJournalId;
  const referenceId = JournalsState.targetReferenceId || journalId;
  JournalsState.isReversing = true;
  if (confirmBtn) {
    confirmBtn.disabled = true;
  }

  try {
    const data = await apiFetch(`/api/v1/journals/${encodeURIComponent(journalId)}/reversal-requests`, {
      method: 'POST',
      body: JSON.stringify({ reason }),
    });

    closeReversalModal();
    showToast(
      'success',
      'Reversal Request Submitted',
      `Request ${String(data.id || '').slice(0, 12)}… for ${referenceId} queued by ${data.requestedBy || AuthState.username}. Have a distinct Checker/Admin approve below.`,
    );
    await loadReversalRequests();
    await loadJournals();
    return data;
  } catch (error) {
    const status = error && error.status;
    if (status === 403) {
      showToast(
        'error',
        '403 Forbidden — Role Required',
        'Requesting journal reversals requires OPS_MAKER, OPS_CHECKER, SENIOR_CHECKER, or ADMIN role.',
      );
    } else if (status === 409) {
      if (String((error && error.detail) || '').toLowerCase().includes('already reversed')) {
        JournalsState.reversedIds.add(String(journalId));
      }
      closeReversalModal();
      showToast('error', '409 Reversal Conflict', (error && error.detail) || 'Reversal request cannot be created.');
      await loadReversalRequests();
      await loadJournals();
    } else {
      showToast('error', 'Reversal Request Failed', (error && (error.detail || error.message)) || 'Unable to create reversal request');
    }
    return null;
  } finally {
    JournalsState.isReversing = false;
    if (confirmBtn) {
      confirmBtn.disabled = false;
    }
  }
}

/**
 * Fetches paginated reversal requests from GET /api/v1/reversal-requests and renders `#reversal-requests-table-body`.
 */
async function loadReversalRequests() {
  const emptyStateEl = document.getElementById('reversal-requests-empty-state');
  const tableWrapperEl = document.getElementById('reversal-requests-table-wrapper');
  const tbodyEl = document.getElementById('reversal-requests-table-body');
  const countBadgeEl = document.getElementById('reversal-requests-count-badge');
  const refreshBtn = document.getElementById('btn-refresh-reversal-requests');
  if (!emptyStateEl || !tableWrapperEl || !tbodyEl || !countBadgeEl) {
    return null;
  }

  if (!AuthState.token) {
    tbodyEl.innerHTML = '';
    tableWrapperEl.classList.add('hidden');
    emptyStateEl.classList.remove('hidden');
    countBadgeEl.textContent = 'Auth Required';
    return null;
  }

  if (refreshBtn) {
    refreshBtn.disabled = true;
  }

  try {
    const pageData = await apiFetch('/api/v1/reversal-requests?page=0&size=25');
    const items = Array.isArray(pageData && pageData.content) ? pageData.content : [];
    const pendingCount = items.filter((r) => String(r.status || '').toUpperCase() === 'PENDING').length;
    countBadgeEl.textContent = `${pendingCount} Pending`;

    if (items.length === 0) {
      tbodyEl.innerHTML = '';
      tableWrapperEl.classList.add('hidden');
      emptyStateEl.classList.remove('hidden');
      return [];
    }

    const canApproveRole = hasJournalReversalPrivilege();
    const activeUserLower = String(AuthState.username || '').trim().toLowerCase();

    tbodyEl.innerHTML = items.map((req) => {
      const reqId = String(req.id || '');
      const status = String(req.status || 'PENDING').toUpperCase();
      const requester = String(req.requestedBy || '—');
      const isSameAsRequester = Boolean(activeUserLower && requester.toLowerCase() === activeUserLower);
      const statusClass = status === 'APPROVED'
        ? 'bg-emerald-500/15 text-emerald-300 border-emerald-500/40'
        : (status === 'REJECTED'
          ? 'bg-rose-500/15 text-rose-300 border-rose-500/40'
          : 'bg-amber-500/15 text-amber-300 border-amber-500/40');

      const approvedMeta = req.approvedBy
        ? `<div class="text-[10px] text-slate-400 mono-code mt-0.5">by ${escapeHtml(req.approvedBy)}</div>`
        : '';

      let actionHtml;
      if (status !== 'PENDING') {
        actionHtml = `<span class="text-[11px] text-slate-500 mono-code">${escapeHtml(status)}</span>`;
      } else if (!canApproveRole) {
        actionHtml = '<span class="text-[11px] text-slate-500" title="Approval requires OPS_CHECKER, SENIOR_CHECKER, or ADMIN">Checker / Admin only</span>';
      } else {
        const selfHint = isSameAsRequester
          ? '<span class="mr-1.5 text-[10px] text-amber-300" title="Authenticated operator matches requester — backend enforces 422 on approval">Same actor</span>'
          : '';
        actionHtml = `<div class="inline-flex items-center justify-end gap-1.5">${selfHint}<button type="button" data-action="approve-reversal" data-request-id="${escapeHtml(reqId)}" data-journal-ref="${escapeHtml(req.journalReferenceId || '')}" class="px-2.5 py-1 rounded-md border border-emerald-500/40 bg-emerald-950/40 hover:bg-emerald-900/60 text-[11px] font-medium text-emerald-200 transition">
          Approve Reversal
        </button><button type="button" data-action="reject-reversal" data-request-id="${escapeHtml(reqId)}" data-journal-ref="${escapeHtml(req.journalReferenceId || '')}" class="px-2.5 py-1 rounded-md border border-rose-500/40 bg-rose-950/40 hover:bg-rose-900/60 text-[11px] font-medium text-rose-200 transition">
          Reject
        </button></div>`;
      }

      return `
        <tr class="hover:bg-slate-900/70 transition-colors">
          <td class="px-3 py-2.5 mono-code text-[11px] text-slate-400 whitespace-nowrap">${escapeHtml(formatJournalTimestamp(req.requestedAt))}</td>
          <td class="px-3 py-2.5">
            <div class="mono-code text-sky-300 font-medium">${escapeHtml(req.journalReferenceId || String(req.journalEntryId || '').slice(0, 12))}</div>
            <div class="text-[10px] text-slate-400 mono-code">${escapeHtml(req.journalEntryType || '')}</div>
          </td>
          <td class="px-3 py-2.5 max-w-[220px]">
            <div class="text-slate-200 truncate" title="${escapeHtml(req.reason || '')}">${escapeHtml(req.reason || '')}</div>
          </td>
          <td class="px-3 py-2.5 mono-code text-[11px] text-slate-300 whitespace-nowrap">${escapeHtml(requester)}</td>
          <td class="px-3 py-2.5 whitespace-nowrap">
            <span class="inline-flex items-center px-2 py-0.5 rounded-md border text-[10px] font-semibold ${statusClass}">${escapeHtml(status)}</span>
            ${approvedMeta}
          </td>
          <td class="px-3 py-2.5 text-right whitespace-nowrap">${actionHtml}</td>
        </tr>
      `;
    }).join('');

    tableWrapperEl.classList.remove('hidden');
    emptyStateEl.classList.add('hidden');
    return items;
  } catch (error) {
    countBadgeEl.textContent = 'Load Error';
    showToast('error', 'Failed to Load Reversal Requests', (error && (error.detail || error.message)) || 'Unable to query /api/v1/reversal-requests');
    return null;
  } finally {
    if (refreshBtn) {
      refreshBtn.disabled = false;
    }
  }
}

/**
 * Approves a pending reversal request via POST /api/v1/reversal-requests/{requestId}/approve.
 */
async function approveReversalRequest(requestId, journalRef) {
  if (!requestId) {
    return null;
  }
  if (!AuthState.token) {
    showToast('warn', 'Authentication Required', 'Switch persona to a Checker or Admin before approving reversals.');
    return null;
  }

  const idempotencyKey = `rev-app-${requestId}-${Date.now()}`;
  try {
    const data = await apiFetch(`/api/v1/reversal-requests/${encodeURIComponent(requestId)}/approve`, {
      method: 'POST',
      headers: {
        'Idempotency-Key': idempotencyKey,
      },
    });

    if (data && data.reversedJournalId) {
      JournalsState.reversedIds.add(String(data.reversedJournalId));
    }
    showToast(
      'success',
      'Contra-Entry Reversal Posted',
      `Approved reversal of ${journalRef || requestId} via ${data.referenceId || data.journalEntryId}.`,
    );
    await loadAccounts();
    await loadReversalRequests();
    await loadJournals();
    return data;
  } catch (error) {
    const status = error && error.status;
    if (status === 403) {
      showToast(
        'error',
        '403 Forbidden — Checker or Admin Role Required',
        'Approving journal reversals requires OPS_CHECKER, SENIOR_CHECKER, or ADMIN.',
      );
    } else if (status === 422) {
      showToast(
        'error',
        '422 Two-Person Separation Violation',
        (error && (error.detail || error.message)) || 'Approver must differ from both requester and original journal creator.',
      );
    } else {
      showToast('error', 'Reversal Approval Failed', (error && (error.detail || error.message)) || 'Unable to approve reversal request');
    }
    await loadReversalRequests();
    return null;
  }
}

/**
 * Rejects a pending reversal request via POST /api/v1/reversal-requests/{requestId}/reject.
 */
async function rejectReversalRequest(requestId, journalRef) {
  if (!requestId) {
    return null;
  }
  if (!AuthState.token) {
    showToast('warn', 'Authentication Required', 'Switch persona to a Checker or Admin before rejecting reversal requests.');
    return null;
  }

  try {
    const data = await apiFetch(`/api/v1/reversal-requests/${encodeURIComponent(requestId)}/reject`, {
      method: 'POST',
      body: JSON.stringify({
        reason: 'Rejected by checker in Ops Console',
      }),
    });
    showToast(
      'info',
      'Reversal Request Rejected',
      `Rejected reversal request for ${journalRef || requestId}. Journal remains active and eligible for future requests.`,
    );
    await loadReversalRequests();
    await loadJournals();
    return data;
  } catch (error) {
    const status = error && error.status;
    if (status === 403) {
      showToast(
        'error',
        '403 Forbidden — Checker or Admin Role Required',
        'Rejecting journal reversal requests requires OPS_CHECKER, SENIOR_CHECKER, or ADMIN.',
      );
    } else {
      showToast('error', 'Reversal Rejection Failed', (error && (error.detail || error.message)) || 'Unable to reject reversal request');
    }
    await loadReversalRequests();
    return null;
  }
}

document.addEventListener('keydown', (event) => {
  if (event.key === 'Escape') {
    const modal = document.getElementById('reversal-modal');
    if (modal && !modal.classList.contains('hidden')) {
      closeReversalModal();
    }
  }
});

/**
 * Generates a fresh `RZP-SETTLE-<timestamp>` batch reference into `#recon-batch-ref`.
 */
function regenerateReconBatchRef() {
  const input = document.getElementById('recon-batch-ref');
  if (!input) {
    return '';
  }
  const ref = `RZP-SETTLE-${Date.now()}`;
  input.value = ref;
  return ref;
}

/**
 * Loads DemoState.sampleRazorpayCsv into `#recon-csv-preview` (auto-seeding demo data if not yet seeded).
 */
async function loadSampleReconCsv() {
  const previewEl = document.getElementById('recon-csv-preview');
  const providerSelect = document.getElementById('recon-source-provider');
  const fileInput = document.getElementById('recon-csv-file');
  const sampleBtn = document.getElementById('btn-load-sample-csv');
  if (!previewEl) {
    return;
  }

  if (sampleBtn) {
    sampleBtn.disabled = true;
  }

  try {
    if (!DemoState.sampleRazorpayCsv) {
      await seedDemoData();
    }
    if (!DemoState.sampleRazorpayCsv) {
      showToast('warn', 'Sample CSV Unavailable', 'Seed Demo Data is required to generate sample Razorpay CSV.');
      return;
    }

    previewEl.value = DemoState.sampleRazorpayCsv;
    ReconState.selectedFileName = 'razorpay-sample-settlement.csv';
    if (fileInput) {
      fileInput.value = '';
    }
    if (providerSelect) {
      providerSelect.value = 'RAZORPAY';
    }
    regenerateReconBatchRef();
    showToast('info', 'Sample Razorpay CSV Loaded', 'Review rows or click Run 3-Pass Reconciliation.');
  } finally {
    if (sampleBtn) {
      sampleBtn.disabled = false;
    }
  }
}

/**
 * Reads a user-selected local `.csv` file into `#recon-csv-preview`.
 * @param {Event} event
 */
async function handleReconFileSelect(event) {
  const fileInput = event && event.target;
  const previewEl = document.getElementById('recon-csv-preview');
  if (!fileInput || !previewEl || !fileInput.files || fileInput.files.length === 0) {
    return;
  }
  const file = fileInput.files[0];
  try {
    const content = await file.text();
    previewEl.value = content;
    ReconState.selectedFileName = file.name || 'settlement-upload.csv';
    showToast('info', 'CSV File Loaded', `${ReconState.selectedFileName} (${file.size} bytes) ready for reconciliation.`);
  } catch {
    showToast('error', 'File Read Failed', 'Could not read the selected CSV file.');
  }
}

function renderReconLatestBatchBanner(batch) {
  const bannerEl = document.getElementById('recon-latest-batch-banner');
  if (!bannerEl || !batch) {
    return;
  }

  const breakCount = Number(batch.breakCount || 0);
  const exactCount = Number(batch.matchedExactCount || 0);
  const feeCount = Number(batch.matchedFeeAdjustedCount || 0);
  const fuzzyCount = Number(batch.matchedFuzzyCount || 0);
  const totalMatched = exactCount + feeCount + fuzzyCount;

  bannerEl.className = breakCount > 0
    ? 'rounded-lg border border-amber-500/40 bg-amber-950/30 p-3 text-xs space-y-1.5'
    : 'rounded-lg border border-emerald-500/40 bg-emerald-950/30 p-3 text-xs space-y-1.5';

  bannerEl.innerHTML = `
    <div class="flex flex-wrap items-center justify-between gap-2">
      <span class="font-semibold ${breakCount > 0 ? 'text-amber-300' : 'text-emerald-300'}">
        Batch Processed: ${escapeHtml(batch.batchReference || '')}
      </span>
      <span class="mono-code text-[11px] text-slate-300">${escapeHtml(batch.status || 'COMPLETED')}</span>
    </div>
    <div class="grid grid-cols-2 sm:grid-cols-4 gap-2 pt-1 text-[11px]">
      <div class="rounded bg-slate-950/80 border border-slate-800 px-2 py-1">
        <div class="text-slate-400">Batch UUID</div>
        <div class="mono-code text-slate-200 truncate" title="${escapeHtml(batch.id)}">${escapeHtml(String(batch.id || '').slice(0, 12))}…</div>
      </div>
      <div class="rounded bg-slate-950/80 border border-slate-800 px-2 py-1">
        <div class="text-slate-400">Total Rows</div>
        <div class="mono-code font-semibold text-slate-100">${escapeHtml(batch.totalRows ?? 0)}</div>
      </div>
      <div class="rounded bg-slate-950/80 border border-slate-800 px-2 py-1">
        <div class="text-slate-400">Matched (P1/P2/P3)</div>
        <div class="mono-code font-semibold text-emerald-300">${escapeHtml(totalMatched)} (${escapeHtml(exactCount)}/${escapeHtml(feeCount)}/${escapeHtml(fuzzyCount)})</div>
      </div>
      <div class="rounded bg-slate-950/80 border border-slate-800 px-2 py-1">
        <div class="text-slate-400">Open Breaks</div>
        <div class="mono-code font-semibold ${breakCount > 0 ? 'text-amber-300' : 'text-emerald-300'}">${escapeHtml(breakCount)}</div>
      </div>
    </div>
  `;
  bannerEl.classList.remove('hidden');
}

/**
 * Uploads the settlement CSV payload via multipart/form-data to POST /api/v1/reconciliation/batches/upload.
 */
async function submitReconCsvUpload() {
  if (ReconState.isUploading) {
    return null;
  }

  const batchRefInput = document.getElementById('recon-batch-ref');
  const providerSelect = document.getElementById('recon-source-provider');
  const previewEl = document.getElementById('recon-csv-preview');
  const fileInput = document.getElementById('recon-csv-file');
  const uploadBtn = document.getElementById('btn-upload-recon-csv');
  if (!batchRefInput || !providerSelect || !previewEl) {
    return null;
  }

  if (!AuthState.token) {
    showToast('warn', 'Authentication Required', 'Switch persona to Ops Maker (ops.alice) or Admin before uploading.');
    return null;
  }

  let batchReference = (batchRefInput.value || '').trim();
  if (!batchReference) {
    batchReference = regenerateReconBatchRef();
  }
  const sourceProvider = (providerSelect.value || 'RAZORPAY').trim();
  let csvText = (previewEl.value || '').trim();
  let fileName = ReconState.selectedFileName || 'razorpay-settlement.csv';

  if (!csvText && fileInput && fileInput.files && fileInput.files.length > 0) {
    const file = fileInput.files[0];
    csvText = (await file.text()).trim();
    fileName = file.name || fileName;
    previewEl.value = csvText;
  }

  if (!csvText) {
    showToast('warn', 'CSV Required', 'Load sample Razorpay CSV or paste/select a settlement CSV first.');
    return null;
  }

  const formData = new FormData();
  formData.append('file', new Blob([csvText], { type: 'text/csv' }), fileName);
  formData.append('batchReference', batchReference);
  formData.append('sourceProvider', sourceProvider);

  ReconState.isUploading = true;
  if (uploadBtn) {
    uploadBtn.disabled = true;
  }

  try {
    const batchSummary = await apiFetch('/api/v1/reconciliation/batches/upload', {
      method: 'POST',
      body: formData,
    });

    ReconState.selectedBatchId = batchSummary.id || null;
    renderReconLatestBatchBanner(batchSummary);

    showToast(
      'success',
      '3-Pass Reconciliation Complete',
      `Batch ${batchSummary.batchReference}: ${batchSummary.matchedExactCount} exact, ${batchSummary.matchedFeeAdjustedCount} fee-adj, ${batchSummary.matchedFuzzyCount} fuzzy, ${batchSummary.breakCount} break(s).`,
    );

    regenerateReconBatchRef();
    window.dispatchEvent(new CustomEvent('ledgerguard:recon-batch-uploaded', { detail: batchSummary }));
    await loadReconBatches();
    return batchSummary;
  } catch (error) {
    const status = error && error.status;
    if (status === 403) {
      showToast(
        'error',
        '403 Forbidden — Ops Maker Role Required',
        'CSV reconciliation upload requires OPS_MAKER (ops.alice) or ADMIN role. Switch persona above and retry.',
      );
    } else if (status === 409) {
      showToast(
        'error',
        '409 Duplicate Settlement Batch',
        (error && error.detail) || 'This exact CSV SHA-256 or batch reference was already ingested.',
      );
    } else {
      showToast(
        'error',
        'Reconciliation Upload Failed',
        (error && (error.detail || error.message)) || 'Unable to process CSV batch.',
      );
    }
    return null;
  } finally {
    ReconState.isUploading = false;
    if (uploadBtn) {
      uploadBtn.disabled = false;
    }
  }
}

/**
 * Fetches paginated reconciliation batches from GET /api/v1/reconciliation/batches and renders `#recon-batches-table-body`.
 */
async function loadReconBatches() {
  const emptyStateEl = document.getElementById('recon-batches-empty-state');
  const tableWrapperEl = document.getElementById('recon-batches-table-wrapper');
  const tbodyEl = document.getElementById('recon-batches-table-body');
  const countBadgeEl = document.getElementById('recon-batches-count-badge');
  const refreshBtn = document.getElementById('btn-refresh-recon-batches');
  if (!emptyStateEl || !tableWrapperEl || !tbodyEl || !countBadgeEl) {
    return null;
  }

  if (!AuthState.token) {
    ReconState.batches = [];
    tbodyEl.innerHTML = '';
    tableWrapperEl.classList.add('hidden');
    emptyStateEl.classList.remove('hidden');
    countBadgeEl.textContent = '0';
    return null;
  }

  if (refreshBtn) {
    refreshBtn.disabled = true;
  }

  try {
    const pageData = await apiFetch('/api/v1/reconciliation/batches?page=0&size=25');
    const batches = Array.isArray(pageData && pageData.content) ? pageData.content : [];
    ReconState.batches = batches;

    const totalElements = typeof (pageData && pageData.totalElements) === 'number'
      ? pageData.totalElements
      : batches.length;
    countBadgeEl.textContent = String(totalElements);

    renderReconBatchesTable();
    return batches;
  } catch (error) {
    showToast(
      'error',
      'Failed to Load Recon Batches',
      (error && (error.detail || error.message)) || 'Unable to query /api/v1/reconciliation/batches',
    );
    return null;
  } finally {
    if (refreshBtn) {
      refreshBtn.disabled = false;
    }
  }
}

function renderReconBatchesTable() {
  const emptyStateEl = document.getElementById('recon-batches-empty-state');
  const tableWrapperEl = document.getElementById('recon-batches-table-wrapper');
  const tbodyEl = document.getElementById('recon-batches-table-body');
  if (!emptyStateEl || !tableWrapperEl || !tbodyEl) {
    return;
  }

  const batches = ReconState.batches || [];
  if (batches.length === 0) {
    tbodyEl.innerHTML = '';
    tableWrapperEl.classList.add('hidden');
    emptyStateEl.classList.remove('hidden');
    return;
  }

  tbodyEl.innerHTML = batches.map((batch) => {
    const batchId = String(batch.id || '');
    const shortId = batchId.length > 12 ? `${batchId.slice(0, 8)}…` : batchId;
    const isSelected = Boolean(ReconState.selectedBatchId && ReconState.selectedBatchId === batchId);
    const breakCount = Number(batch.breakCount || 0);
    const rowHighlight = isSelected ? 'bg-sky-950/35' : 'hover:bg-slate-900/70';

    return `
      <tr class="${rowHighlight} transition-colors">
        <td class="px-2.5 py-2 mono-code text-slate-300 whitespace-nowrap" title="${escapeHtml(batchId)}">${escapeHtml(shortId)}</td>
        <td class="px-2.5 py-2 mono-code text-slate-400 whitespace-nowrap">${escapeHtml(formatJournalTimestamp(batch.createdAt))}</td>
        <td class="px-2.5 py-2 max-w-[170px]">
          <div class="font-medium text-slate-100 truncate" title="${escapeHtml(batch.batchReference)}">${escapeHtml(batch.batchReference)}</div>
          <div class="text-[10px] text-slate-400 mono-code">${escapeHtml(batch.sourceProvider)}</div>
        </td>
        <td class="px-2.5 py-2 text-right mono-code text-slate-200 whitespace-nowrap">${escapeHtml(batch.totalRows ?? 0)}</td>
        <td class="px-2.5 py-2 text-right mono-code text-emerald-300 whitespace-nowrap" title="Exact: ${escapeHtml(batch.matchedExactCount ?? 0)}, Fee-Adj: ${escapeHtml(batch.matchedFeeAdjustedCount ?? 0)}, Fuzzy: ${escapeHtml(batch.matchedFuzzyCount ?? 0)}">${escapeHtml(batch.matchedExactCount ?? 0)}</td>
        <td class="px-2.5 py-2 text-right whitespace-nowrap">
          <span class="mono-code inline-flex items-center px-1.5 py-0.5 rounded border text-[10px] font-semibold ${breakCount > 0 ? 'bg-amber-500/15 text-amber-300 border-amber-500/40' : 'bg-emerald-500/15 text-emerald-300 border-emerald-500/40'}">
            ${escapeHtml(breakCount)}
          </span>
        </td>
        <td class="px-2.5 py-2 text-right whitespace-nowrap">
          <button type="button" data-action="select-recon-batch" data-batch-id="${escapeHtml(batchId)}" class="px-2 py-1 rounded border text-[10px] font-medium transition ${isSelected ? 'border-sky-400 bg-sky-500/20 text-sky-200' : 'border-slate-700 bg-slate-950 hover:bg-slate-800 text-slate-300'}">
            ${isSelected ? 'Selected' : 'Select Batch'}
          </button>
        </td>
      </tr>
    `;
  }).join('');

  tableWrapperEl.classList.remove('hidden');
  emptyStateEl.classList.add('hidden');
}

/**
 * Selects a reconciliation batch for downstream Break Workbench inspection.
 * @param {string} batchId
 */
function selectReconBatch(batchId) {
  ReconState.selectedBatchId = batchId;
  renderReconBatchesTable();
  const matched = (ReconState.batches || []).find((b) => String(b.id) === String(batchId));
  showToast(
    'info',
    'Batch Selected',
    matched ? `${matched.batchReference} (${matched.breakCount} breaks)` : batchId,
  );
  window.dispatchEvent(new CustomEvent('ledgerguard:recon-batch-selected', { detail: { batchId, batch: matched || null } }));
}

const BREAK_REASON_BADGES = {
  MISSING_INTERNAL_ENTRY: 'bg-rose-500/15 text-rose-300 border-rose-500/40',
  AMOUNT_MISMATCH_BEYOND_TOLERANCE: 'bg-amber-500/15 text-amber-300 border-amber-500/40',
  DUPLICATE_SETTLEMENT: 'bg-orange-500/15 text-orange-300 border-orange-500/40',
  TIMESTAMP_OUT_OF_WINDOW: 'bg-indigo-500/15 text-indigo-300 border-indigo-500/40',
};

const BREAK_STATUS_BADGES = {
  OPEN: 'bg-amber-500/15 text-amber-300 border-amber-500/40',
  AI_TRIAGED: 'bg-sky-500/15 text-sky-300 border-sky-500/40',
  PENDING_APPROVAL: 'bg-indigo-500/15 text-indigo-300 border-indigo-500/40',
  RESOLVED: 'bg-emerald-500/15 text-emerald-300 border-emerald-500/40',
  DISMISSED: 'bg-slate-700/50 text-slate-300 border-slate-600',
};

function updateBreaksBatchFilterBadge() {
  const badgeEl = document.getElementById('breaks-batch-filter-badge');
  const clearBtn = document.getElementById('btn-clear-batch-filter');
  if (!badgeEl || !clearBtn) {
    return;
  }

  if (!ReconState.selectedBatchId) {
    badgeEl.textContent = 'All Batches';
    badgeEl.title = 'Showing breaks across all settlement batches';
    clearBtn.classList.add('hidden');
    return;
  }

  const matched = (ReconState.batches || []).find((b) => String(b.id) === String(ReconState.selectedBatchId));
  const label = matched && matched.batchReference
    ? `Batch: ${matched.batchReference}`
    : `Batch: ${String(ReconState.selectedBatchId).slice(0, 8)}…`;
  badgeEl.textContent = label;
  badgeEl.title = `Filtered to batch ${ReconState.selectedBatchId}`;
  clearBtn.classList.remove('hidden');
}

/**
 * Clears active batch selection and reloads breaks across all batches.
 */
async function clearReconBatchFilter() {
  ReconState.selectedBatchId = null;
  renderReconBatchesTable();
  await loadReconBreaks();
}

/**
 * Fetches paginated reconciliation breaks from GET /api/v1/reconciliation/breaks with status & batch filters.
 */
async function loadReconBreaks() {
  const emptyStateEl = document.getElementById('breaks-empty-state');
  const tableWrapperEl = document.getElementById('breaks-table-wrapper');
  const tbodyEl = document.getElementById('recon-breaks-table-body');
  const countBadgeEl = document.getElementById('breaks-count-badge');
  const statusSelect = document.getElementById('breaks-status-filter');
  const refreshBtn = document.getElementById('btn-refresh-breaks');
  if (!emptyStateEl || !tableWrapperEl || !tbodyEl || !countBadgeEl) {
    return null;
  }

  updateBreaksBatchFilterBadge();

  if (!AuthState.token) {
    ReconState.breaks = [];
    tbodyEl.innerHTML = '';
    tableWrapperEl.classList.add('hidden');
    emptyStateEl.classList.remove('hidden');
    countBadgeEl.textContent = 'Auth Required';
    return null;
  }

  if (refreshBtn) {
    refreshBtn.disabled = true;
  }

  try {
    const params = new URLSearchParams({ page: '0', size: '50' });
    const statusValue = statusSelect ? String(statusSelect.value || 'ALL').trim() : 'ALL';
    if (statusValue && statusValue !== 'ALL') {
      params.set('status', statusValue);
    }
    if (ReconState.selectedBatchId) {
      params.set('batchId', ReconState.selectedBatchId);
    }

    const pageData = await apiFetch(`/api/v1/reconciliation/breaks?${params.toString()}`);
    const breaks = Array.isArray(pageData && pageData.content) ? pageData.content : [];
    ReconState.breaks = breaks;

    const totalElements = typeof (pageData && pageData.totalElements) === 'number'
      ? pageData.totalElements
      : breaks.length;
    countBadgeEl.textContent = `${totalElements} Break${totalElements === 1 ? '' : 's'}`;

    renderReconBreaksTable();
    return breaks;
  } catch (error) {
    countBadgeEl.textContent = 'Load Error';
    showToast(
      'error',
      'Failed to Load Breaks',
      (error && (error.detail || error.message)) || 'Unable to query /api/v1/reconciliation/breaks',
    );
    return null;
  } finally {
    if (refreshBtn) {
      refreshBtn.disabled = false;
    }
  }
}

function renderReconBreaksTable() {
  const emptyStateEl = document.getElementById('breaks-empty-state');
  const tableWrapperEl = document.getElementById('breaks-table-wrapper');
  const tbodyEl = document.getElementById('recon-breaks-table-body');
  if (!emptyStateEl || !tableWrapperEl || !tbodyEl) {
    return;
  }

  const breaks = ReconState.breaks || [];
  if (breaks.length === 0) {
    tbodyEl.innerHTML = '';
    tableWrapperEl.classList.add('hidden');
    emptyStateEl.classList.remove('hidden');
    return;
  }

  tbodyEl.innerHTML = breaks.map((brk) => {
    const breakId = String(brk.id || '');
    const shortId = breakId.length > 12 ? `${breakId.slice(0, 8)}…` : breakId;
    const reason = String(brk.breakReason || 'UNKNOWN').toUpperCase();
    const status = String(brk.status || 'OPEN').toUpperCase();
    const reasonClass = BREAK_REASON_BADGES[reason] || 'bg-slate-800 text-slate-300 border-slate-700';
    const statusClass = BREAK_STATUS_BADGES[status] || 'bg-slate-800 text-slate-300 border-slate-700';

    const settledPaise = Number(brk.settledAmountPaise || 0);
    const variancePaise = Number(brk.variancePaise || 0);
    const hasCandidate = Boolean(brk.candidateJournalEntryId);
    const expectedPaise = hasCandidate ? (settledPaise - variancePaise) : null;
    const expectedHtml = expectedPaise !== null
      ? `<span class="text-slate-300">${escapeHtml(formatPaise(expectedPaise))}</span>`
      : '<span class="text-slate-500">No Ledger</span>';

    const varianceColor = variancePaise < 0 ? 'text-rose-300' : 'text-amber-300';
    const isSelected = Boolean(ReconState.selectedBreakId && ReconState.selectedBreakId === breakId);
    const rowHighlight = isSelected ? 'bg-sky-950/35' : 'hover:bg-slate-900/70';

    return `
      <tr class="${rowHighlight} transition-colors">
        <td class="px-2.5 py-2.5 whitespace-nowrap">
          <div class="inline-flex items-center gap-1">
            <span class="mono-code text-[11px] text-slate-300" title="${escapeHtml(breakId)}">${escapeHtml(shortId)}</span>
            <button type="button" data-action="copy-break-id" data-break-id="${escapeHtml(breakId)}" class="px-1.5 py-0.5 rounded border border-slate-700 bg-slate-900 hover:bg-slate-800 text-[10px] text-slate-300 transition" title="Copy Break UUID">
              Copy
            </button>
          </div>
        </td>
        <td class="px-2.5 py-2.5 max-w-[180px]">
          <div class="mono-code text-slate-100 font-medium truncate" title="${escapeHtml(brk.externalReference)}">${escapeHtml(brk.externalReference)}</div>
          <div class="text-[10px] text-slate-400 truncate" title="${escapeHtml(brk.rawNarration || '')}">${escapeHtml(brk.rawNarration || '')}</div>
        </td>
        <td class="px-2.5 py-2.5 whitespace-nowrap">
          <span class="inline-flex items-center px-2 py-0.5 rounded-md border text-[10px] font-semibold ${reasonClass}">
            ${escapeHtml(reason)}
          </span>
        </td>
        <td class="px-2.5 py-2.5 mono-code text-[11px] whitespace-nowrap">
          ${expectedHtml} <span class="text-slate-600">vs</span> <span class="text-sky-300">${escapeHtml(formatPaise(settledPaise))}</span>
        </td>
        <td class="px-2.5 py-2.5 text-right mono-code whitespace-nowrap">
          <div class="font-semibold ${varianceColor}">${escapeHtml(formatPaise(variancePaise))}</div>
          <div class="text-[10px] text-slate-400">${escapeHtml(variancePaise.toLocaleString('en-IN'))} p</div>
        </td>
        <td class="px-2.5 py-2.5 whitespace-nowrap">
          <span class="inline-flex items-center px-2 py-0.5 rounded-md border text-[10px] font-semibold ${statusClass}">
            ${escapeHtml(status)}
          </span>
        </td>
        <td class="px-2.5 py-2.5 text-right whitespace-nowrap">
          <div class="inline-flex items-center justify-end gap-1.5">
            ${(reason === 'DUPLICATE_SETTLEMENT' && status !== 'DISMISSED' && status !== 'RESOLVED')
              ? `<button type="button" data-action="dismiss-duplicate" data-break-id="${escapeHtml(breakId)}" class="px-2 py-1 rounded border border-amber-500/40 bg-amber-950/40 hover:bg-amber-900/60 text-[11px] font-medium text-amber-200 transition">Dismiss Duplicate</button>`
              : ''}
            <button type="button" data-action="select-break-triage" data-break-id="${escapeHtml(breakId)}" class="px-2.5 py-1 rounded border text-[11px] font-medium transition ${isSelected ? 'border-sky-400 bg-sky-500/20 text-sky-200' : 'border-sky-500/40 bg-sky-950/40 hover:bg-sky-900/60 text-sky-200'}">
              ${isSelected ? 'Selected' : 'AI Triage'}
            </button>
          </div>
        </td>
      </tr>
    `;
  }).join('');

  tableWrapperEl.classList.remove('hidden');
  emptyStateEl.classList.add('hidden');
}

/**
 * Dismisses a DUPLICATE_SETTLEMENT break via POST /api/v1/reconciliation/breaks/{breakId}/dismiss-duplicate.
 */
async function dismissDuplicateBreak(breakId) {
  if (!breakId || !AuthState.token) {
    showToast('warn', 'Authentication Required', 'Switch to Ops Maker, Checker, or Admin before dismissing breaks.');
    return null;
  }
  try {
    const updated = await apiFetch(`/api/v1/reconciliation/breaks/${encodeURIComponent(breakId)}/dismiss-duplicate`, {
      method: 'POST',
    });
    showToast(
      'success',
      'Duplicate Break Dismissed',
      `Break ${String(breakId).slice(0, 8)}… (${updated.externalReference || ''}) transitioned to DISMISSED.`,
    );
    await loadReconBreaks();
    return updated;
  } catch (error) {
    showToast(
      'error',
      'Dismiss Duplicate Failed',
      (error && (error.detail || error.message)) || 'Unable to dismiss duplicate break',
    );
    return null;
  }
}

/**
 * Copies a single Reconciliation Break UUID to clipboard.
 */
async function copyBreakId(breakId) {
  if (!breakId) {
    return;
  }
  try {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      await navigator.clipboard.writeText(breakId);
      showToast('info', 'Break UUID Copied', breakId);
      return;
    }
  } catch {
    // Fallback below
  }
  showToast('info', 'Break UUID', breakId);
}

/**
 * Selects a break row for inspection/triage, highlights it, scrolls to `#ai-triage-drawer`, and dispatches `ledgerguard:break-selected`.
 * @param {string} breakId
 */
function selectBreakForTriage(breakId) {
  ReconState.selectedBreakId = breakId;
  renderReconBreaksTable();

  const matched = (ReconState.breaks || []).find((b) => String(b.id) === String(breakId));
  const drawerEl = document.getElementById('ai-triage-drawer');
  if (drawerEl && typeof drawerEl.scrollIntoView === 'function') {
    drawerEl.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
  }

  showToast(
    'info',
    'Break Selected for AI Triage',
    matched ? `${matched.externalReference} (${matched.breakReason})` : breakId,
  );
  window.dispatchEvent(new CustomEvent('ledgerguard:break-selected', {
    detail: { breakId, breakItem: matched || null },
  }));
}

function renderTriageBreakHeader(breakItem, breakId) {
  const emptyEl = document.getElementById('triage-empty-state');
  const activePanelEl = document.getElementById('triage-active-panel');
  const breakIdEl = document.getElementById('triage-break-id');
  const refEl = document.getElementById('triage-external-ref');
  const reasonEl = document.getElementById('triage-break-reason');
  const varianceEl = document.getElementById('triage-variance-paise');
  if (!emptyEl || !activePanelEl || !breakIdEl || !refEl || !reasonEl || !varianceEl) {
    return;
  }

  emptyEl.classList.add('hidden');
  activePanelEl.classList.remove('hidden');

  const idStr = String((breakItem && breakItem.id) || breakId || '');
  breakIdEl.textContent = idStr.length > 14 ? `${idStr.slice(0, 8)}…${idStr.slice(-4)}` : idStr;
  breakIdEl.title = idStr;
  refEl.textContent = (breakItem && breakItem.externalReference) || '—';
  reasonEl.textContent = (breakItem && breakItem.breakReason) || '—';
  varianceEl.textContent = breakItem
    ? `${formatPaise(breakItem.variancePaise)} (${Number(breakItem.variancePaise || 0).toLocaleString('en-IN')} p)`
    : '—';
}

function renderTriageProposal(proposal) {
  const actionEl = document.getElementById('triage-proposed-action');
  const confidenceEl = document.getElementById('triage-confidence-badge');
  const guardrailEl = document.getElementById('triage-guardrail-badge');
  const postingEl = document.getElementById('triage-proposed-posting');
  const reasoningEl = document.getElementById('triage-reasoning');
  const violationsBox = document.getElementById('triage-violations-box');
  const violationsList = document.getElementById('triage-violations-list');
  const modelMetaEl = document.getElementById('triage-model-meta');
  const precedentsListEl = document.getElementById('triage-precedents-list');
  const safetyNoteEl = document.getElementById('triage-safety-note');
  const submitBtn = document.getElementById('btn-submit-triage-approval');

  if (!actionEl || !confidenceEl || !guardrailEl || !postingEl || !reasoningEl || !violationsBox || !violationsList || !modelMetaEl || !precedentsListEl || !safetyNoteEl || !submitBtn) {
    return;
  }

  const proposedAction = String(proposal.proposedAction || 'ESCALATE_MANUAL_INVESTIGATION').toUpperCase();
  const guardrailStatus = String(proposal.guardrailStatus || 'BLOCKED_BY_GUARDRAIL').toUpperCase();
  const confidencePct = Math.round(Number(proposal.confidenceScore || 0) * 100);

  actionEl.textContent = proposedAction;
  actionEl.className = proposedAction === 'ESCALATE_MANUAL_INVESTIGATION'
    ? 'mono-code inline-flex items-center px-2.5 py-1 rounded-md border border-amber-500/40 bg-amber-500/15 text-[11px] font-semibold text-amber-300'
    : 'mono-code inline-flex items-center px-2.5 py-1 rounded-md border border-sky-500/40 bg-sky-500/15 text-[11px] font-semibold text-sky-300';

  confidenceEl.textContent = `Confidence: ${confidencePct}%`;

  if (guardrailStatus === 'PASSED') {
    guardrailEl.textContent = 'PASSED';
    guardrailEl.className = 'badge badge-pass';
  } else if (guardrailStatus === 'REQUIRES_SENIOR_APPROVAL') {
    guardrailEl.textContent = 'REQUIRES_SENIOR_APPROVAL';
    guardrailEl.className = 'badge badge-warning';
  } else {
    guardrailEl.textContent = 'BLOCKED_BY_GUARDRAIL';
    guardrailEl.className = 'badge badge-blocked';
  }

  if (proposal.debitAccountId && proposal.creditAccountId) {
    const debitLabel = resolveAccountLabel(proposal.debitAccountId);
    const creditLabel = resolveAccountLabel(proposal.creditAccountId);
    postingEl.innerHTML = `Proposed Adjustment: <span class="text-sky-300">DR ${escapeHtml(debitLabel)}</span> &rarr; <span class="text-emerald-300">CR ${escapeHtml(creditLabel)}</span> &bull; <span class="text-slate-100 font-semibold">${escapeHtml(formatPaise(proposal.adjustmentAmountPaise))}</span>`;
  } else {
    postingEl.textContent = 'No automated journal leg proposed — manual investigation required.';
  }

  reasoningEl.textContent = proposal.rationale || 'No rationale provided.';

  const notesRaw = String(proposal.guardrailNotes || '').trim();
  const noteItems = notesRaw
    ? notesRaw.split(/[;\n]+/).map((s) => s.trim()).filter(Boolean)
    : [];
  const hasAlertDiagnostics = guardrailStatus !== 'PASSED' && noteItems.length > 0;
  if (hasAlertDiagnostics) {
    violationsBox.className = guardrailStatus === 'BLOCKED_BY_GUARDRAIL'
      ? 'rounded-lg border border-rose-500/40 bg-rose-950/40 p-3 space-y-1'
      : 'rounded-lg border border-amber-500/40 bg-amber-950/30 p-3 space-y-1';
    violationsList.className = guardrailStatus === 'BLOCKED_BY_GUARDRAIL'
      ? 'list-disc list-inside text-[11px] text-rose-200 space-y-0.5'
      : 'list-disc list-inside text-[11px] text-amber-200 space-y-0.5';
    violationsList.innerHTML = noteItems.map((note) => `<li>${escapeHtml(note)}</li>`).join('');
    violationsBox.classList.remove('hidden');
  } else {
    violationsList.innerHTML = '';
    violationsBox.classList.add('hidden');
  }

  modelMetaEl.innerHTML = `
    <span>Model: ${escapeHtml(proposal.modelId || 'deterministic')} (${escapeHtml(proposal.promptVersion || 'v1')}, ${escapeHtml(proposal.latencyMs ?? 0)}ms)</span>
    <span title="${escapeHtml(proposal.id)}">Proposal ID: ${escapeHtml(String(proposal.id || '').slice(0, 12))}…</span>
  `;

  const precedents = proposal.evidenceJson && Array.isArray(proposal.evidenceJson.historicalPrecedents)
    ? proposal.evidenceJson.historicalPrecedents
    : [];

  if (precedents.length === 0) {
    precedentsListEl.innerHTML = `
      <div class="rounded-md border border-dashed border-slate-800 bg-slate-900/50 p-3 text-[11px] text-slate-400">
        No historical precedents yet (cold-start RAG). Approved adjustments automatically index into <span class="mono-code text-slate-300">resolved_break_memories</span> via <span class="mono-code text-slate-300">pgvector</span>.
      </div>
    `;
  } else {
    precedentsListEl.innerHTML = precedents.map((p) => {
      const simPct = Math.round(Number(p.similarity || 0) * 100);
      const debitCode = p.debitAccountId ? resolveAccountLabel(p.debitAccountId) : '—';
      const creditCode = p.creditAccountId ? resolveAccountLabel(p.creditAccountId) : '—';
      return `
        <div class="rounded-md border border-slate-800 bg-slate-900/80 p-2.5 space-y-1">
          <div class="flex items-center justify-between gap-2">
            <span class="mono-code text-[10px] font-semibold text-sky-300">${escapeHtml(p.approvedAction || 'APPROVED_ADJUSTMENT')}</span>
            <span class="mono-code px-1.5 py-0.5 rounded bg-emerald-950/60 border border-emerald-500/30 text-[10px] text-emerald-300">${escapeHtml(simPct)}% cosine</span>
          </div>
          <div class="mono-code text-[10px] text-slate-400">DR ${escapeHtml(debitCode)} / CR ${escapeHtml(creditCode)}</div>
          <p class="text-[11px] text-slate-300 leading-snug">${escapeHtml(p.rationale || '')}</p>
        </div>
      `;
    }).join('');
  }

  const isBlocked = guardrailStatus === 'BLOCKED_BY_GUARDRAIL' || proposedAction === 'ESCALATE_MANUAL_INVESTIGATION';
  const currentStatus = TriageState.currentBreak && String(TriageState.currentBreak.status || '').toUpperCase();
  const isAlreadyTerminalOrQueued = currentStatus === 'PENDING_APPROVAL' || currentStatus === 'RESOLVED' || currentStatus === 'DISMISSED';

  if (isBlocked) {
    submitBtn.disabled = true;
    safetyNoteEl.textContent = 'Blocked by deterministic policy guardrail or escalation rule — blocked AI proposals cannot be submitted into the Four-Eyes ledger adjustment queue.';
    safetyNoteEl.classList.remove('hidden');
  } else if (isAlreadyTerminalOrQueued) {
    submitBtn.disabled = true;
    safetyNoteEl.textContent = `Break status is already ${currentStatus} and cannot be re-submitted for approval.`;
    safetyNoteEl.classList.remove('hidden');
  } else {
    submitBtn.disabled = false;
    safetyNoteEl.textContent = '';
    safetyNoteEl.classList.add('hidden');
  }
}

window.addEventListener('ledgerguard:break-selected', async (event) => {
  const detail = (event && event.detail) || {};
  const breakId = detail.breakId || ReconState.selectedBreakId;
  const breakItem = detail.breakItem || (ReconState.breaks || []).find((b) => String(b.id) === String(breakId)) || null;
  if (!breakId) {
    return;
  }
  TriageState.currentBreak = breakItem;
  TriageState.latestTriage = null;
  renderTriageBreakHeader(breakItem, breakId);
  await runAiTriageForSelectedBreak();
});

/**
 * Executes POST /api/v1/triage/breaks/{breakId} and renders AI proposal, guardrails, and pgvector RAG precedents.
 */
async function runAiTriageForSelectedBreak() {
  if (TriageState.isTriaging) {
    return null;
  }

  const breakId = (TriageState.currentBreak && TriageState.currentBreak.id) || ReconState.selectedBreakId;
  if (!breakId) {
    showToast('warn', 'No Break Selected', 'Click AI Triage on a break row first.');
    return null;
  }

  if (!AuthState.token) {
    showToast('warn', 'Authentication Required', 'Switch persona to Ops Maker (ops.alice) or Admin before running AI triage.');
    return null;
  }

  const runBtn = document.getElementById('btn-run-triage');
  const submitBtn = document.getElementById('btn-submit-triage-approval');
  const reasoningEl = document.getElementById('triage-reasoning');

  TriageState.isTriaging = true;
  if (runBtn) {
    runBtn.disabled = true;
  }
  if (submitBtn) {
    submitBtn.disabled = true;
  }
  if (reasoningEl) {
    reasoningEl.textContent = 'Running PII-redacted evidence lookup, pgvector RAG cosine retrieval, and deterministic policy guardrails…';
  }

  try {
    const proposal = await apiFetch(`/api/v1/triage/breaks/${encodeURIComponent(breakId)}`, {
      method: 'POST',
    });

    TriageState.latestTriage = proposal;
    await loadReconBreaks();
    const updatedBreak = (ReconState.breaks || []).find((b) => String(b.id) === String(breakId)) || TriageState.currentBreak;
    TriageState.currentBreak = updatedBreak;
    renderTriageBreakHeader(updatedBreak, breakId);
    renderTriageProposal(proposal);

    const status = String(proposal.guardrailStatus || '').toUpperCase();
    if (status === 'BLOCKED_BY_GUARDRAIL') {
      showToast('warn', 'AI Proposal Blocked by Guardrail', proposal.guardrailNotes || 'Safety guardrail blocked adjustment submission.');
    } else {
      showToast('success', 'AI Triage Complete', `${proposal.proposedAction} (${status})`);
    }
    return proposal;
  } catch (error) {
    const status = error && error.status;
    if (status === 403) {
      showToast(
        'error',
        '403 Forbidden — Ops Maker Role Required',
        'AI break triage requires OPS_MAKER (ops.alice) or ADMIN role. Switch persona above and retry.',
      );
    } else {
      showToast('error', 'AI Triage Failed', (error && (error.detail || error.message)) || 'Unable to run break triage');
    }
    if (reasoningEl) {
      reasoningEl.textContent = (error && (error.detail || error.message)) || 'AI triage failed.';
    }
    return null;
  } finally {
    TriageState.isTriaging = false;
    if (runBtn) {
      runBtn.disabled = false;
    }
  }
}

/**
 * Submits the current guardrailed AI proposal to POST /api/v1/approvals for Four-Eyes Checker review.
 */
async function submitTriageToApprovalQueue() {
  if (TriageState.isSubmittingApproval || !TriageState.latestTriage) {
    return null;
  }

  const proposal = TriageState.latestTriage;
  const notesInput = document.getElementById('triage-maker-notes');
  const submitBtn = document.getElementById('btn-submit-triage-approval');
  const makerComment = notesInput ? notesInput.value.trim() : '';

  if (!AuthState.token) {
    showToast('warn', 'Authentication Required', 'Switch persona to Ops Maker (ops.alice) or Admin before submitting.');
    return null;
  }

  TriageState.isSubmittingApproval = true;
  if (submitBtn) {
    submitBtn.disabled = true;
  }

  try {
    const approval = await apiFetch('/api/v1/approvals', {
      method: 'POST',
      body: JSON.stringify({
        proposalId: proposal.id,
        makerUserId: AuthState.username || '',
        makerComment,
      }),
    });

    showToast(
      'success',
      'Submitted to Four-Eyes Checker Queue',
      `Approval ${String(approval.id || '').slice(0, 12)}… queued by ${approval.makerUserId || AuthState.username}. Switch to Ops Checker (lead.bob) to decide.`,
    );

    await loadReconBreaks();
    const updatedBreak = (ReconState.breaks || []).find((b) => String(b.id) === String(proposal.breakId));
    if (updatedBreak) {
      TriageState.currentBreak = updatedBreak;
      renderTriageBreakHeader(updatedBreak, proposal.breakId);
      renderTriageProposal(proposal);
    }

    window.dispatchEvent(new CustomEvent('ledgerguard:approval-created', { detail: approval }));
    return approval;
  } catch (error) {
    const status = error && error.status;
    if (status === 403) {
      showToast(
        'error',
        '403 Forbidden — Ops Maker Role Required',
        'Submitting proposals for Checker review requires OPS_MAKER (ops.alice) or ADMIN role.',
      );
      if (submitBtn) {
        submitBtn.disabled = false;
      }
    } else if (status === 409 || status === 422) {
      showToast('error', `Submission Blocked (${status})`, (error && (error.detail || error.message)) || 'Proposal cannot be queued.');
    } else {
      showToast('error', 'Approval Submission Failed', (error && (error.detail || error.message)) || 'Unable to submit proposal');
      if (submitBtn) {
        submitBtn.disabled = false;
      }
    }
    return null;
  } finally {
    TriageState.isSubmittingApproval = false;
  }
}

const APPROVAL_STATUS_BADGES = {
  PENDING_CHECKER: 'badge-pending-checker',
  APPROVED_AND_POSTED: 'badge-approved-and-posted',
  REJECTED: 'badge-rejected',
  SUPERSEDED: 'badge-superseded',
};

function updateApprovalsSodBanner() {
  const bannerEl = document.getElementById('approvals-sod-banner');
  if (!bannerEl) {
    return;
  }

  if (!AuthState.token) {
    bannerEl.textContent = 'Auth Required';
    bannerEl.className = 'mono-code px-2.5 py-1 rounded-full border border-slate-700 bg-slate-950 text-[11px] font-medium text-slate-400';
    return;
  }

  const roles = Array.isArray(AuthState.roles) ? AuthState.roles : [];
  const hasCheckerPrivilege = roles.includes('OPS_CHECKER') || roles.includes('ADMIN');
  if (hasCheckerPrivilege) {
    bannerEl.textContent = `Checker Active (${AuthState.username}) • Distinct Maker only`;
    bannerEl.className = 'mono-code px-2.5 py-1 rounded-full border border-emerald-500/40 bg-emerald-950/60 text-[11px] font-semibold text-emerald-300';
  } else {
    bannerEl.textContent = `Read-Only (${AuthState.username || 'Operator'}) • Switch to Ops Checker (lead.bob) to decide`;
    bannerEl.className = 'mono-code px-2.5 py-1 rounded-full border border-amber-500/40 bg-amber-950/60 text-[11px] font-medium text-amber-300';
  }
}

window.addEventListener('ledgerguard:approval-created', async () => {
  await loadApprovalsQueue();
});

/**
 * Fetches paginated approval requests from GET /api/v1/approvals and renders `#approvals-table-body`.
 */
async function loadApprovalsQueue() {
  const emptyStateEl = document.getElementById('approvals-empty-state');
  const tableWrapperEl = document.getElementById('approvals-table-wrapper');
  const tbodyEl = document.getElementById('approvals-table-body');
  const countBadgeEl = document.getElementById('approvals-count-badge');
  const statusSelect = document.getElementById('approvals-status-filter');
  const refreshBtn = document.getElementById('btn-refresh-approvals');
  if (!emptyStateEl || !tableWrapperEl || !tbodyEl || !countBadgeEl) {
    return null;
  }

  updateApprovalsSodBanner();

  if (!AuthState.token) {
    ApprovalsState.items = [];
    tbodyEl.innerHTML = '';
    tableWrapperEl.classList.add('hidden');
    emptyStateEl.classList.remove('hidden');
    countBadgeEl.textContent = 'Auth Required';
    return null;
  }

  if (refreshBtn) {
    refreshBtn.disabled = true;
  }

  try {
    const params = new URLSearchParams({ page: '0', size: '25' });
    const statusValue = statusSelect ? String(statusSelect.value || 'ALL').trim() : 'ALL';
    if (statusValue && statusValue !== 'ALL') {
      params.set('status', statusValue);
    }

    const pageData = await apiFetch(`/api/v1/approvals?${params.toString()}`);
    const items = Array.isArray(pageData && pageData.content) ? pageData.content : [];
    ApprovalsState.items = items;

    const totalElements = typeof (pageData && pageData.totalElements) === 'number'
      ? pageData.totalElements
      : items.length;
    countBadgeEl.textContent = `${totalElements} Request${totalElements === 1 ? '' : 's'}`;

    renderApprovalsTable();
    return items;
  } catch (error) {
    if (error && error.status === 403) {
      ApprovalsState.items = [];
      tbodyEl.innerHTML = '';
      tableWrapperEl.classList.add('hidden');
      emptyStateEl.classList.remove('hidden');
      countBadgeEl.textContent = '403 Role Restricted';
      return null;
    }
    countBadgeEl.textContent = 'Load Error';
    showToast(
      'error',
      'Failed to Load Approvals',
      (error && (error.detail || error.message)) || 'Unable to query /api/v1/approvals',
    );
    return null;
  } finally {
    if (refreshBtn) {
      refreshBtn.disabled = false;
    }
  }
}

function renderApprovalsTable() {
  const emptyStateEl = document.getElementById('approvals-empty-state');
  const tableWrapperEl = document.getElementById('approvals-table-wrapper');
  const tbodyEl = document.getElementById('approvals-table-body');
  if (!emptyStateEl || !tableWrapperEl || !tbodyEl) {
    return;
  }

  const items = ApprovalsState.items || [];
  if (items.length === 0) {
    tbodyEl.innerHTML = '';
    tableWrapperEl.classList.add('hidden');
    emptyStateEl.classList.remove('hidden');
    return;
  }

  const currentActorLower = (AuthState.username || '').trim().toLowerCase();

  tbodyEl.innerHTML = items.map((item) => {
    const id = String(item.id || '');
    const shortId = id.length > 14 ? `${id.slice(0, 8)}…${id.slice(-4)}` : id;
    const status = String(item.status || 'PENDING_CHECKER').toUpperCase();
    const statusBadgeClass = APPROVAL_STATUS_BADGES[status] || 'badge-pending-checker';

    const makerUserId = String(item.makerUserId || 'unknown');
    const isSelfAuthored = Boolean(
      status === 'PENDING_CHECKER'
      && currentActorLower
      && makerUserId.trim().toLowerCase() === currentActorLower,
    );

    const selfApprovalBadge = isSelfAuthored
      ? '<span class="ml-1.5 inline-flex items-center px-1.5 py-0.5 rounded border border-amber-500/50 bg-amber-500/20 text-[9px] font-bold tracking-wide text-amber-300">SELF-APPROVAL BLOCKED</span>'
      : '';

    const matchedBreak = (ReconState.breaks || []).find((b) => String(b.id) === String(item.breakId));
    const matchedProposal = TriageState.latestTriage && String(TriageState.latestTriage.id) === String(item.proposalId)
      ? TriageState.latestTriage
      : null;

    const actionLabel = item.proposedAction
      || (matchedProposal && matchedProposal.proposedAction)
      || (matchedBreak && matchedBreak.breakReason)
      || 'ADJUSTMENT_PROPOSAL';
    const rawAmount = typeof item.adjustmentAmountPaise === 'number'
      ? item.adjustmentAmountPaise
      : (matchedProposal && typeof matchedProposal.adjustmentAmountPaise === 'number'
        ? matchedProposal.adjustmentAmountPaise
        : (matchedBreak ? Math.abs(Number(matchedBreak.variancePaise || 0)) : null));
    const amountHtml = rawAmount !== null
      ? `<span class="mono-code text-emerald-300 font-semibold">${escapeHtml(formatPaise(rawAmount))}</span> <span class="mono-code text-[10px] text-slate-400">(${escapeHtml(Number(rawAmount).toLocaleString('en-IN'))} p)</span>`
      : `<span class="mono-code text-[10px] text-slate-400">Break ${escapeHtml(String(item.breakId || '').slice(0, 8))}…</span>`;

    const refSubline = matchedBreak && matchedBreak.externalReference
      ? `Ref: ${matchedBreak.externalReference}`
      : `Proposal: ${String(item.proposalId || '').slice(0, 8)}…`;

    let actionCellHtml = '';
    if (status === 'PENDING_CHECKER') {
      const decidingThis = ApprovalsState.isDecidingId === id;
      actionCellHtml = `
        <div class="inline-flex items-center justify-end gap-1.5">
          <button type="button" data-action="decide-approval" data-approval-id="${escapeHtml(id)}" data-decision="approve" ${decidingThis ? 'disabled' : ''} class="px-2.5 py-1 rounded-md border border-emerald-500/50 bg-emerald-600/80 hover:bg-emerald-500 disabled:opacity-50 text-[11px] font-semibold text-white transition">
            Approve &amp; Post
          </button>
          <button type="button" data-action="decide-approval" data-approval-id="${escapeHtml(id)}" data-decision="reject" ${decidingThis ? 'disabled' : ''} class="px-2.5 py-1 rounded-md border border-rose-500/40 bg-rose-950/60 hover:bg-rose-900/70 disabled:opacity-50 text-[11px] font-medium text-rose-200 transition">
            Reject
          </button>
        </div>
      `;
    } else if (status === 'APPROVED_AND_POSTED' && item.postedJournalEntryId) {
      const jId = String(item.postedJournalEntryId);
      const shortJId = jId.length > 12 ? `${jId.slice(0, 8)}…` : jId;
      actionCellHtml = `
        <button type="button" data-action="copy-approval-uuid" data-uuid="${escapeHtml(jId)}" data-label="Posted Journal UUID" class="inline-flex items-center gap-1 px-2 py-1 rounded border border-emerald-500/30 bg-emerald-950/40 hover:bg-emerald-900/40 text-[10px] mono-code text-emerald-300 transition" title="Posted Journal ID: ${escapeHtml(jId)}">
          Journal: ${escapeHtml(shortJId)}
        </button>
      `;
    } else if (status === 'SUPERSEDED') {
      actionCellHtml = `<span class="mono-code text-[10px] text-orange-300">Superseded (Reversal Reopened Break)</span>`;
    } else {
      actionCellHtml = `<span class="mono-code text-[10px] text-slate-400">Decided by ${escapeHtml(item.checkerUserId || 'checker')}</span>`;
    }

    const rowBg = isSelfAuthored ? 'bg-amber-950/15 hover:bg-amber-950/25' : 'hover:bg-slate-900/70';

    return `
      <tr class="${rowBg} transition-colors">
        <td class="px-3 py-2.5 whitespace-nowrap">
          <div class="inline-flex items-center gap-1.5">
            <span class="mono-code text-[11px] text-slate-300" title="${escapeHtml(id)}">${escapeHtml(shortId)}</span>
            <button type="button" data-action="copy-approval-uuid" data-uuid="${escapeHtml(id)}" data-label="Approval Request UUID" class="px-1.5 py-0.5 rounded border border-slate-700 bg-slate-900 hover:bg-slate-800 text-[10px] text-slate-300 transition" title="Copy Approval UUID">
              Copy
            </button>
          </div>
          <div class="text-[10px] text-slate-500 mono-code mt-0.5">${escapeHtml(formatJournalTimestamp(item.createdAt))}</div>
        </td>
        <td class="px-3 py-2.5 max-w-[240px]">
          <div class="flex flex-wrap items-center">
            <span class="mono-code text-slate-100 font-medium">${escapeHtml(makerUserId)}</span>
            ${selfApprovalBadge}
          </div>
          <div class="text-[11px] text-slate-400 truncate mt-0.5" title="${escapeHtml(item.makerComment || '')}">${escapeHtml(item.makerComment || 'No maker comment')}</div>
        </td>
        <td class="px-3 py-2.5">
          <div class="mono-code text-[11px] text-sky-300 font-medium">${escapeHtml(actionLabel)}</div>
          <div class="mt-0.5">${amountHtml}</div>
          <div class="mono-code text-[10px] text-slate-500 mt-0.5">${escapeHtml(refSubline)}</div>
        </td>
        <td class="px-3 py-2.5 whitespace-nowrap">
          <span class="badge ${statusBadgeClass}">${escapeHtml(status)}</span>
          ${item.checkerUserId ? `<div class="text-[10px] text-slate-400 mono-code mt-1">${escapeHtml(item.checkerUserId)}</div>` : ''}
        </td>
        <td class="px-3 py-2.5 text-right whitespace-nowrap">
          ${actionCellHtml}
        </td>
      </tr>
    `;
  }).join('');

  tableWrapperEl.classList.remove('hidden');
  emptyStateEl.classList.add('hidden');
}

async function copyApprovalUuid(uuid, label) {
  if (!uuid) {
    return;
  }
  try {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      await navigator.clipboard.writeText(uuid);
      showToast('info', `${label} Copied`, uuid);
      return;
    }
  } catch {
    // Fallback below
  }
  showToast('info', label, uuid);
}

/**
 * Submits Checker APPROVE or REJECT decision via POST /api/v1/approvals/{id}/decision.
 * Enforces distinct Maker/Checker four-eyes segregation and refreshes ledger/journals/breaks on approval.
 * @param {string} approvalId
 * @param {'approve'|'reject'|'APPROVE'|'REJECT'} decision
 */
async function decideApproval(approvalId, decision) {
  if (ApprovalsState.isDecidingId || !approvalId) {
    return null;
  }

  if (!AuthState.token) {
    showToast('warn', 'Authentication Required', 'Switch persona to Ops Checker (lead.bob) before deciding.');
    return null;
  }

  const normalizedDecision = String(decision || '').trim().toUpperCase() === 'REJECT' ? 'REJECT' : 'APPROVE';
  const commentInput = document.getElementById('checker-decision-comment');
  const checkerComment = commentInput && commentInput.value.trim()
    ? commentInput.value.trim()
    : (normalizedDecision === 'APPROVE' ? 'Verified and approved via Ops Console' : 'Rejected via Ops Console');

  ApprovalsState.isDecidingId = String(approvalId);
  renderApprovalsTable();

  try {
    const result = await apiFetch(`/api/v1/approvals/${encodeURIComponent(approvalId)}/decision`, {
      method: 'POST',
      body: JSON.stringify({
        checkerUserId: AuthState.username || '',
        decision: normalizedDecision,
        checkerComment,
      }),
    });

    if (normalizedDecision === 'APPROVE') {
      showToast(
        'success',
        'Approved & Adjustment Journal Posted',
        `Posted journal ${String(result.postedJournalEntryId || '').slice(0, 12)}… and indexed resolved precedent into pgvector.`,
      );
      await loadApprovalsQueue();
      await loadAccounts();
      await loadJournals();
      await loadReconBreaks();
    } else {
      showToast(
        'info',
        'Proposal Rejected',
        `Approval ${String(result.id || '').slice(0, 12)}… marked REJECTED by ${result.checkerUserId || AuthState.username}.`,
      );
      await loadApprovalsQueue();
      await loadReconBreaks();
    }
    return result;
  } catch (error) {
    const status = error && error.status;
    if (status === 403 || status === 409 || status === 422) {
      showToast(
        'error',
        'Four-Eyes Segregation-of-Duties Blocked',
        `${(error && (error.detail || error.message)) || 'Checker decision rejected.'} Switch persona to Ops Checker (lead.bob) to approve another Maker's request.`,
      );
    } else {
      showToast(
        'error',
        'Approval Decision Failed',
        (error && (error.detail || error.message)) || 'Unable to submit Checker decision',
      );
    }
    return null;
  } finally {
    ApprovalsState.isDecidingId = null;
    renderApprovalsTable();
  }
}

/**
 * Fetches paginated hash-chained audit events from GET /api/v1/audit/events and renders `#audit-events-table-body`.
 */
async function loadAuditEvents() {
  const emptyStateEl = document.getElementById('audit-empty-state');
  const emptyTitleEl = document.getElementById('audit-empty-title');
  const emptyDetailEl = document.getElementById('audit-empty-detail');
  const tableWrapperEl = document.getElementById('audit-events-table-wrapper');
  const tbodyEl = document.getElementById('audit-events-table-body');
  const refreshBtn = document.getElementById('btn-refresh-audit-events');
  if (!emptyStateEl || !tableWrapperEl || !tbodyEl) {
    return null;
  }

  if (!AuthState.token) {
    AuditState.events = [];
    tbodyEl.innerHTML = '';
    tableWrapperEl.classList.add('hidden');
    emptyStateEl.classList.remove('hidden');
    if (emptyTitleEl) {
      emptyTitleEl.textContent = 'Authentication required to inspect Audit Chain';
    }
    if (emptyDetailEl) {
      emptyDetailEl.innerHTML = 'Switch persona to <span class="text-sky-300 font-medium">Auditor (audit.carol)</span> or <span class="text-emerald-300 font-medium">Admin (admin.dave)</span>.';
    }
    return null;
  }

  if (AuditState.isLoading) {
    return null;
  }
  AuditState.isLoading = true;
  if (refreshBtn) {
    refreshBtn.disabled = true;
  }

  try {
    const pageData = await apiFetch('/api/v1/audit/events?page=0&size=25&sort=sequenceNumber,desc');
    const events = Array.isArray(pageData && pageData.content) ? pageData.content : [];
    AuditState.events = events;

    if (events.length === 0) {
      tbodyEl.innerHTML = '';
      tableWrapperEl.classList.add('hidden');
      emptyStateEl.classList.remove('hidden');
      if (emptyTitleEl) {
        emptyTitleEl.textContent = 'No hash-chained audit events recorded yet';
      }
      if (emptyDetailEl) {
        emptyDetailEl.textContent = 'Seed demo data or post a ledger payment to append SHA-256 hash-chained events.';
      }
      return [];
    }

    tbodyEl.innerHTML = events.map((ev) => {
      const seq = ev.sequenceNumber ?? '—';
      const aggregateIdStr = String(ev.aggregateId || '');
      const shortAggId = aggregateIdStr.length > 10 ? `${aggregateIdStr.slice(0, 8)}…` : aggregateIdStr;
      const prevHash = String(ev.previousHash || '');
      const entryHash = String(ev.recordHash || '');
      const shortPrev = prevHash.length > 14 ? `${prevHash.slice(0, 10)}…${prevHash.slice(-4)}` : prevHash;
      const shortEntry = entryHash.length > 14 ? `${entryHash.slice(0, 10)}…${entryHash.slice(-4)}` : entryHash;

      return `
        <tr class="hover:bg-slate-900/70 transition-colors">
          <td class="px-2.5 py-2 mono-code font-semibold text-sky-300 whitespace-nowrap">#${escapeHtml(seq)}</td>
          <td class="px-2.5 py-2 mono-code text-[11px] text-slate-400 whitespace-nowrap">${escapeHtml(formatJournalTimestamp(ev.occurredAt))}</td>
          <td class="px-2.5 py-2 max-w-[200px]">
            <div class="mono-code text-[11px] font-semibold text-slate-100 truncate" title="${escapeHtml(ev.eventType)}">${escapeHtml(ev.eventType)}</div>
            <div class="mono-code text-[10px] text-slate-400 truncate" title="${escapeHtml(ev.aggregateType)} ${escapeHtml(aggregateIdStr)}">${escapeHtml(ev.aggregateType)} &bull; ${escapeHtml(shortAggId)}</div>
          </td>
          <td class="px-2.5 py-2 whitespace-nowrap">
            <div class="mono-code text-[11px] text-slate-200">${escapeHtml(ev.actorId || 'system')}</div>
            <div class="text-[10px] text-slate-500">${escapeHtml(ev.actorRole || '')}</div>
          </td>
          <td class="px-2.5 py-2 whitespace-nowrap">
            <div class="inline-flex items-center gap-1">
              <span class="mono-code text-[11px] text-slate-400" title="${escapeHtml(prevHash)}">${escapeHtml(shortPrev || 'GENESIS')}</span>
              ${prevHash ? `<button type="button" data-action="copy-audit-hash" data-hash="${escapeHtml(prevHash)}" data-label="Previous SHA-256 Hash" class="px-1.5 py-0.5 rounded border border-slate-700 bg-slate-900 hover:bg-slate-800 text-[10px] text-slate-300 transition" title="Copy full 64-char SHA-256 hash">Copy</button>` : ''}
            </div>
          </td>
          <td class="px-2.5 py-2 whitespace-nowrap">
            <div class="inline-flex items-center gap-1">
              <span class="mono-code text-[11px] text-emerald-300" title="${escapeHtml(entryHash)}">${escapeHtml(shortEntry || '—')}</span>
              ${entryHash ? `<button type="button" data-action="copy-audit-hash" data-hash="${escapeHtml(entryHash)}" data-label="Record SHA-256 Hash" class="px-1.5 py-0.5 rounded border border-slate-700 bg-slate-900 hover:bg-slate-800 text-[10px] text-slate-300 transition" title="Copy full 64-char SHA-256 hash">Copy</button>` : ''}
            </div>
          </td>
        </tr>
      `;
    }).join('');

    tableWrapperEl.classList.remove('hidden');
    emptyStateEl.classList.add('hidden');
    return events;
  } catch (error) {
    if (error && error.status === 403) {
      AuditState.events = [];
      tbodyEl.innerHTML = '';
      tableWrapperEl.classList.add('hidden');
      emptyStateEl.classList.remove('hidden');
      if (emptyTitleEl) {
        emptyTitleEl.textContent = '403 Forbidden — Audit Read Permission Required';
      }
      if (emptyDetailEl) {
        emptyDetailEl.innerHTML = 'Current persona lacks audit access. Switch to <span class="text-sky-300 font-medium">Auditor (audit.carol)</span> or <span class="text-emerald-300 font-medium">Admin (admin.dave)</span> above.';
      }
      showToast(
        'error',
        '403 Forbidden — Auditor Role Required',
        'Switch persona to Auditor (audit.carol) or Admin (admin.dave) to view audit chain events.',
      );
      return null;
    }
    showToast(
      'error',
      'Failed to Load Audit Chain',
      (error && (error.detail || error.message)) || 'Unable to query /api/v1/audit/events',
    );
    return null;
  } finally {
    AuditState.isLoading = false;
    if (refreshBtn) {
      refreshBtn.disabled = false;
    }
  }
}

/**
 * Calls GET /api/v1/audit/verify-integrity and updates `#audit-chain-status-badge` & `#audit-verify-banner`.
 */
async function verifyAuditChain() {
  if (AuditState.isVerifying) {
    return null;
  }

  const badgeEl = document.getElementById('audit-chain-status-badge');
  const bannerEl = document.getElementById('audit-verify-banner');
  const verifyBtn = document.getElementById('btn-verify-audit-chain');
  if (!badgeEl || !bannerEl) {
    return null;
  }

  if (!AuthState.token) {
    showToast('warn', 'Authentication Required', 'Switch persona to Auditor (audit.carol) or Admin before verifying chain.');
    return null;
  }

  AuditState.isVerifying = true;
  if (verifyBtn) {
    verifyBtn.disabled = true;
  }

  try {
    if ((AuditState.events || []).length === 0) {
      await loadAuditEvents();
    }

    const report = await apiFetch('/api/v1/audit/verify-integrity');
    AuditState.lastVerification = report;

    const headEvent = (AuditState.events || [])[0] || null;
    const headHash = headEvent && headEvent.recordHash ? headEvent.recordHash : 'GENESIS_EMPTY';
    const verifiedCount = Number(report.verifiedCount || 0);

    if (report.valid) {
      badgeEl.textContent = `CHAIN INTACT (${verifiedCount} entries verified)`;
      badgeEl.className = 'mono-code px-2.5 py-0.5 rounded-full border border-emerald-500/40 bg-emerald-950/60 text-[11px] font-semibold text-emerald-300';

      bannerEl.className = 'rounded-lg border border-emerald-500/40 bg-emerald-950/30 p-3 text-xs space-y-1.5';
      bannerEl.innerHTML = `
        <div class="flex flex-wrap items-center justify-between gap-2">
          <span class="font-semibold text-emerald-300">Cryptographic SHA-256 Hash Chain Verified (${escapeHtml(report.status || 'CHAIN_INTACT')})</span>
          <span class="mono-code text-[11px] text-emerald-200">${escapeHtml(verifiedCount)} Entries Walked</span>
        </div>
        <div class="flex flex-wrap items-center justify-between gap-2 text-[11px]">
          <span class="text-slate-400">Latest Head Hash:</span>
          <span class="mono-code text-slate-200 truncate max-w-md" title="${escapeHtml(headHash)}">${escapeHtml(headHash)}</span>
        </div>
      `;
      bannerEl.classList.remove('hidden');

      showToast(
        'success',
        'SHA-256 Hash Chain Verified',
        `${verifiedCount} append-only audit entries verified with zero tampering (${report.status || 'CHAIN_INTACT'}).`,
      );
    } else {
      badgeEl.textContent = 'CHAIN BROKEN';
      badgeEl.className = 'mono-code px-2.5 py-0.5 rounded-full border border-rose-500/50 bg-rose-950/70 text-[11px] font-semibold text-rose-300';

      bannerEl.className = 'rounded-lg border border-rose-500/50 bg-rose-950/40 p-3 text-xs space-y-1.5';
      bannerEl.innerHTML = `
        <div class="flex flex-wrap items-center justify-between gap-2">
          <span class="font-semibold text-rose-300">Audit Chain Integrity Compromised (${escapeHtml(report.status || 'CHAIN_COMPROMISED')})</span>
          <span class="mono-code text-[11px] text-rose-200">First Corrupted Seq: #${escapeHtml(report.firstCorruptedSequence ?? '?')}</span>
        </div>
        <div class="text-[11px] text-rose-200">
          Verified ${escapeHtml(verifiedCount)} prior entries before detecting hash mismatch.
        </div>
      `;
      bannerEl.classList.remove('hidden');

      showToast(
        'error',
        'Audit Chain Integrity Alert',
        `Chain mismatch detected at sequence #${report.firstCorruptedSequence ?? 'unknown'}!`,
      );
    }
    return report;
  } catch (error) {
    if (error && error.status === 403) {
      showToast(
        'error',
        '403 Forbidden — Auditor Role Required',
        'Switch persona to Auditor (audit.carol) or Admin (admin.dave) to verify the SHA-256 chain.',
      );
    } else {
      showToast(
        'error',
        'Audit Verification Failed',
        (error && (error.detail || error.message)) || 'Unable to call /api/v1/audit/verify-integrity',
      );
    }
    return null;
  } finally {
    AuditState.isVerifying = false;
    if (verifyBtn) {
      verifyBtn.disabled = false;
    }
  }
}

/**
 * Copies a full 64-character SHA-256 audit hash to clipboard.
 */
async function copyAuditHash(hash, label) {
  if (!hash) {
    return;
  }
  try {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      await navigator.clipboard.writeText(hash);
      showToast('info', `${label || 'SHA-256 Hash'} Copied`, hash);
      return;
    }
  } catch {
    // Fallback below
  }
  showToast('info', label || 'SHA-256 Hash', hash);
}

const OUTBOX_STATUS_BADGES = {
  DEAD_LETTER: 'badge-blocked',
  FAILED: 'badge-blocked',
  PENDING: 'badge-pending-checker',
  PUBLISHED: 'badge-pass',
};

/**
 * Fetches dead-lettered outbox events from GET /api/v1/outbox/dead-letters and renders `#outbox-dlq-table-body`.
 */
async function loadOutboxDlq() {
  const emptyStateEl = document.getElementById('outbox-dlq-empty-state');
  const emptyTitleEl = document.getElementById('outbox-dlq-empty-title');
  const emptyDetailEl = document.getElementById('outbox-dlq-empty-detail');
  const tableWrapperEl = document.getElementById('outbox-dlq-table-wrapper');
  const tbodyEl = document.getElementById('outbox-dlq-table-body');
  const countBadgeEl = document.getElementById('outbox-dlq-count-badge');
  const refreshBtn = document.getElementById('btn-refresh-outbox-dlq');
  if (!emptyStateEl || !tableWrapperEl || !tbodyEl || !countBadgeEl) {
    return null;
  }

  if (!AuthState.token) {
    OutboxState.events = [];
    tbodyEl.innerHTML = '';
    tableWrapperEl.classList.add('hidden');
    emptyStateEl.classList.remove('hidden');
    countBadgeEl.textContent = 'Auth Required';
    countBadgeEl.className = 'mono-code px-2 py-0.5 rounded-full border border-slate-700 bg-slate-950 text-[10px] text-slate-400';
    return null;
  }

  if (OutboxState.isLoading) {
    return null;
  }
  OutboxState.isLoading = true;
  if (refreshBtn) {
    refreshBtn.disabled = true;
  }

  try {
    const payload = await apiFetch('/api/v1/outbox/dead-letters');
    const events = Array.isArray(payload)
      ? payload
      : (Array.isArray(payload && payload.content) ? payload.content : []);
    OutboxState.events = events;

    countBadgeEl.textContent = `${events.length} Dead-Lettered`;
    countBadgeEl.className = events.length > 0
      ? 'mono-code px-2 py-0.5 rounded-full border border-rose-500/40 bg-rose-950/60 text-[10px] font-semibold text-rose-300'
      : 'mono-code px-2 py-0.5 rounded-full border border-emerald-500/40 bg-emerald-950/60 text-[10px] font-semibold text-emerald-300';

    renderOutboxDlqTable();
    return events;
  } catch (error) {
    if (error && error.status === 403) {
      OutboxState.events = [];
      tbodyEl.innerHTML = '';
      tableWrapperEl.classList.add('hidden');
      emptyStateEl.classList.remove('hidden');
      countBadgeEl.textContent = 'ADMIN Only';
      countBadgeEl.className = 'mono-code px-2 py-0.5 rounded-full border border-amber-500/40 bg-amber-950/60 text-[10px] font-medium text-amber-300';
      if (emptyTitleEl) {
        emptyTitleEl.className = 'text-sm font-medium text-amber-300';
        emptyTitleEl.textContent = '403 Forbidden — Outbox DLQ Requires ADMIN Role';
      }
      if (emptyDetailEl) {
        emptyDetailEl.innerHTML = 'Switch persona to <span class="text-emerald-300 font-medium">Admin (admin.dave)</span> above to inspect dead-lettered events and replay Kafka messages.';
      }
      return null;
    }
    countBadgeEl.textContent = 'Load Error';
    showToast(
      'error',
      'Failed to Load Outbox DLQ',
      (error && (error.detail || error.message)) || 'Unable to query /api/v1/outbox/dead-letters',
    );
    return null;
  } finally {
    OutboxState.isLoading = false;
    if (refreshBtn) {
      refreshBtn.disabled = false;
    }
  }
}

function renderOutboxDlqTable() {
  const emptyStateEl = document.getElementById('outbox-dlq-empty-state');
  const emptyTitleEl = document.getElementById('outbox-dlq-empty-title');
  const emptyDetailEl = document.getElementById('outbox-dlq-empty-detail');
  const tableWrapperEl = document.getElementById('outbox-dlq-table-wrapper');
  const tbodyEl = document.getElementById('outbox-dlq-table-body');
  if (!emptyStateEl || !tableWrapperEl || !tbodyEl) {
    return;
  }

  const events = OutboxState.events || [];
  if (events.length === 0) {
    tbodyEl.innerHTML = '';
    tableWrapperEl.classList.add('hidden');
    emptyStateEl.classList.remove('hidden');
    if (emptyTitleEl) {
      emptyTitleEl.className = 'text-sm font-medium text-emerald-300';
      emptyTitleEl.textContent = 'Zero Dead-Lettered Outbox Events — All Kafka Relays Healthy';
    }
    if (emptyDetailEl) {
      emptyDetailEl.textContent = 'All transactional outbox events published cleanly without exhausting max retries.';
    }
    return;
  }

  tbodyEl.innerHTML = events.map((ev) => {
    const id = String(ev.id || '');
    const shortId = id.length > 12 ? `${id.slice(0, 8)}…` : id;
    const aggId = String(ev.aggregateId || '');
    const shortAggId = aggId.length > 10 ? `${aggId.slice(0, 8)}…` : aggId;
    const status = String(ev.status || 'DEAD_LETTER').toUpperCase();
    const statusBadgeClass = OUTBOX_STATUS_BADGES[status] || 'badge-blocked';
    const topic = ev.topic || 'ledgerguard.domain.events';
    const lastError = String(ev.lastError || 'Max relay retries exhausted');
    const isReplayable = status === 'DEAD_LETTER' || status === 'FAILED';
    const isReplayingThis = OutboxState.replayingId === id;

    return `
      <tr class="hover:bg-slate-900/70 transition-colors">
        <td class="px-2.5 py-2 whitespace-nowrap">
          <div class="inline-flex items-center gap-1">
            <span class="mono-code text-[11px] text-slate-300" title="${escapeHtml(id)}">${escapeHtml(shortId)}</span>
            <button type="button" data-action="copy-outbox-id" data-outbox-id="${escapeHtml(id)}" class="px-1.5 py-0.5 rounded border border-slate-700 bg-slate-900 hover:bg-slate-800 text-[10px] text-slate-300 transition" title="Copy Event UUID">
              Copy
            </button>
          </div>
          <div class="mono-code text-[10px] text-slate-500 mt-0.5">${escapeHtml(formatJournalTimestamp(ev.createdAt))}</div>
        </td>
        <td class="px-2.5 py-2 max-w-[160px]">
          <div class="mono-code text-[11px] font-semibold text-slate-100 truncate" title="${escapeHtml(ev.eventType)}">${escapeHtml(ev.eventType)}</div>
          <div class="mono-code text-[10px] text-slate-400 truncate" title="${escapeHtml(ev.aggregateType)} ${escapeHtml(aggId)}">${escapeHtml(ev.aggregateType)} &bull; ${escapeHtml(shortAggId)}</div>
        </td>
        <td class="px-2.5 py-2">
          <div class="mono-code text-[10px] text-slate-400 mb-1">${escapeHtml(topic)}</div>
          <span class="badge ${statusBadgeClass}">${escapeHtml(status)}</span>
        </td>
        <td class="px-2.5 py-2 max-w-[180px]">
          <div class="mono-code text-[11px] text-rose-300 font-semibold">Retries: ${escapeHtml(ev.retryCount ?? 0)}</div>
          <div class="text-[10px] text-slate-400 truncate mt-0.5" title="${escapeHtml(lastError)}">${escapeHtml(lastError)}</div>
        </td>
        <td class="px-2.5 py-2 text-right whitespace-nowrap">
          <button type="button" data-action="replay-outbox" data-outbox-id="${escapeHtml(id)}" ${(!isReplayable || isReplayingThis) ? 'disabled' : ''} class="px-2.5 py-1 rounded-md border border-sky-500/40 bg-sky-600/80 hover:bg-sky-500 disabled:opacity-40 disabled:cursor-not-allowed text-[11px] font-semibold text-white transition">
            Replay Event
          </button>
        </td>
      </tr>
    `;
  }).join('');

  tableWrapperEl.classList.remove('hidden');
  emptyStateEl.classList.add('hidden');
}

/**
 * Replays a dead-lettered outbox event via POST /api/v1/outbox/dead-letters/{eventId}/replay (ADMIN only).
 * @param {string} eventId
 */
async function replayOutboxEvent(eventId) {
  if (OutboxState.replayingId || !eventId) {
    return null;
  }

  if (!AuthState.token) {
    showToast('warn', 'Authentication Required', 'Switch persona to Admin (admin.dave) before replaying DLQ events.');
    return null;
  }

  OutboxState.replayingId = String(eventId);
  renderOutboxDlqTable();

  try {
    const result = await apiFetch(`/api/v1/outbox/dead-letters/${encodeURIComponent(eventId)}/replay`, {
      method: 'POST',
    });

    showToast(
      'success',
      'Outbox Event Requeued for Relay',
      `${result.eventType || 'Outbox event'} reset to ${result.status || 'PENDING'} (retryCount=${result.retryCount ?? 0}).`,
    );

    await loadOutboxDlq();
    await loadAuditEvents();
    return result;
  } catch (error) {
    const status = error && error.status;
    if (status === 403) {
      showToast(
        'error',
        '403 Forbidden — Admin Role Required',
        'DLQ replay requires ADMIN (admin.dave) role. Switch persona to Admin above and retry.',
      );
    } else if (status === 409) {
      showToast('warn', '409 Replay Conflict', (error && error.detail) || 'Event is not in DEAD_LETTER status.');
      await loadOutboxDlq();
    } else {
      showToast('error', 'DLQ Replay Failed', (error && (error.detail || error.message)) || 'Unable to replay outbox event');
    }
    return null;
  } finally {
    OutboxState.replayingId = null;
    renderOutboxDlqTable();
  }
}

/**
 * Copies a single outbox event UUID to clipboard.
 */
async function copyOutboxId(eventId) {
  if (!eventId) {
    return;
  }
  try {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      await navigator.clipboard.writeText(eventId);
      showToast('info', 'Outbox Event UUID Copied', eventId);
      return;
    }
  } catch {
    // Fallback below
  }
  showToast('info', 'Outbox Event UUID', eventId);
}

const TELEMETRY_METRICS_MAP = [
  { metric: 'ledgerguard.ledger.journals.posted', elementId: 'metric-journals-posted' },
  { metric: 'ledgerguard.ingestion.payments', elementId: 'metric-payments-processed' },
  { metric: 'ledgerguard.reconciliation.breaks', elementId: 'metric-breaks-detected' },
  { metric: 'ledgerguard.triage.decisions', elementId: 'metric-triage-decisions' },
  { metric: 'ledgerguard.approvals.decisions', elementId: 'metric-approval-decisions' },
  { metric: 'ledgerguard.outbox.dlq.replays', elementId: 'metric-dlq-replays' },
];

window.__lastCorrelationId = null;

/**
 * Updates the header trace pill with the latest X-Correlation-Id returned by the backend.
 * @param {string|null|undefined} correlationId
 */
function updateLastTraceBadge(correlationId) {
  if (!correlationId || typeof correlationId !== 'string') {
    return;
  }
  const trimmed = correlationId.trim();
  if (!trimmed) {
    return;
  }
  window.__lastCorrelationId = trimmed;
  const badgeEl = document.getElementById('last-trace-badge');
  if (badgeEl) {
    const shortId = trimmed.length > 8 ? `${trimmed.slice(0, 8)}…` : trimmed;
    badgeEl.textContent = `Trace: ${shortId}`;
    badgeEl.title = `Latest X-Correlation-Id: ${trimmed} (click to copy)`;
  }
}

/**
 * Copies the latest X-Correlation-Id to the clipboard and surfaces a confirmation toast.
 */
async function copyLastTraceId() {
  if (!window.__lastCorrelationId) {
    showToast('info', 'No Trace ID Captured', 'Execute an API action first to capture an X-Correlation-Id.');
    return;
  }
  const traceId = window.__lastCorrelationId;
  try {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      await navigator.clipboard.writeText(traceId);
      showToast('info', 'Trace ID Copied', `Copied X-Correlation-Id: ${traceId}`);
    } else {
      showToast('info', 'Latest Trace ID', `X-Correlation-Id: ${traceId}`);
    }
  } catch {
    showToast('info', 'Latest Trace ID', `X-Correlation-Id: ${traceId}`);
  }
}

/**
 * Queries unauthenticated GET /actuator/health and updates `#actuator-health-badge`.
 */
async function refreshSystemHealth() {
  const badgeEl = document.getElementById('actuator-health-badge');
  if (!badgeEl) {
    return null;
  }

  badgeEl.textContent = 'API: CHECKING';
  badgeEl.className = 'badge badge-pending-checker mono-code cursor-pointer hover:opacity-90 transition';

  try {
    const response = await fetch('/actuator/health');
    const healthCorrelationId = response.headers.get('X-Correlation-Id');
    if (healthCorrelationId) {
      updateLastTraceBadge(healthCorrelationId);
    }
    if (!response.ok) {
      badgeEl.textContent = `API: HTTP ${response.status}`;
      badgeEl.className = 'badge badge-blocked mono-code cursor-pointer hover:opacity-90 transition';
      return null;
    }
    const health = await response.json();
    const status = String((health && health.status) || 'UNKNOWN').toUpperCase();
    if (status === 'UP') {
      badgeEl.textContent = 'API: UP';
      badgeEl.className = 'badge badge-pass mono-code cursor-pointer hover:opacity-90 transition';
    } else {
      badgeEl.textContent = `API: ${status}`;
      badgeEl.className = 'badge badge-blocked mono-code cursor-pointer hover:opacity-90 transition';
    }
    return health;
  } catch {
    badgeEl.textContent = 'API: OFFLINE';
    badgeEl.className = 'badge badge-blocked mono-code cursor-pointer hover:opacity-90 transition';
    return null;
  }
}

function setTelemetryTilesPlaceholder(text) {
  TELEMETRY_METRICS_MAP.forEach(({ elementId }) => {
    const el = document.getElementById(elementId);
    if (el) {
      el.textContent = text;
    }
  });
}

function extractActuatorMetricCount(metricResponse) {
  const measurements = Array.isArray(metricResponse && metricResponse.measurements)
    ? metricResponse.measurements
    : [];
  if (measurements.length === 0) {
    return 0;
  }
  const countMeasures = measurements.filter((m) => String(m.statistic || '').toUpperCase() === 'COUNT');
  const source = countMeasures.length > 0 ? countMeasures : measurements;
  return source.reduce((acc, m) => acc + Number(m.value || 0), 0);
}

/**
 * Fetches custom Micrometer counters from `/actuator/metrics/ledgerguard.*`.
 * Handles 404 (not incremented yet) as `0`, and 403 cleanly for non-AUDITOR/ADMIN personas.
 */
async function loadTelemetryMetrics() {
  const rbacNoteEl = document.getElementById('telemetry-rbac-note');
  const refreshBtn = document.getElementById('btn-refresh-telemetry');
  if (!rbacNoteEl) {
    return null;
  }

  if (!AuthState.token) {
    setTelemetryTilesPlaceholder('—');
    rbacNoteEl.classList.remove('hidden');
    return null;
  }

  if (refreshBtn) {
    refreshBtn.disabled = true;
  }

  try {
    let forbidden = false;
    const results = await Promise.all(
      TELEMETRY_METRICS_MAP.map(async ({ metric, elementId }) => {
        try {
          const data = await apiFetch(`/actuator/metrics/${encodeURIComponent(metric)}`);
          return { elementId, value: extractActuatorMetricCount(data), status: 200 };
        } catch (err) {
          const status = err && err.status;
          if (status === 404) {
            return { elementId, value: 0, status: 404 };
          }
          if (status === 401 || status === 403) {
            forbidden = true;
            return { elementId, value: null, status };
          }
          throw err;
        }
      }),
    );

    if (forbidden) {
      setTelemetryTilesPlaceholder('—');
      rbacNoteEl.classList.remove('hidden');
      return null;
    }

    rbacNoteEl.classList.add('hidden');
    results.forEach(({ elementId, value }) => {
      const el = document.getElementById(elementId);
      if (el) {
        el.textContent = Number(value || 0).toLocaleString('en-IN');
      }
    });
    return results;
  } catch (error) {
    setTelemetryTilesPlaceholder('—');
    showToast(
      'error',
      'Telemetry Load Failed',
      (error && (error.detail || error.message)) || 'Unable to query /actuator/metrics',
    );
    return null;
  } finally {
    if (refreshBtn) {
      refreshBtn.disabled = false;
    }
  }
}

function bindConsoleEventHandlers() {
  document.addEventListener('click', (event) => {
    const backdrop = event.target.closest('[data-backdrop-close]');
    if (backdrop && event.target === backdrop) {
      if (backdrop.dataset.backdropClose === 'reversal-modal') {
        closeReversalModal();
      }
      return;
    }

    const actionEl = event.target.closest('[data-action]');
    if (!actionEl) {
      return;
    }

    const { action } = actionEl.dataset;
    switch (action) {
      case 'hide-toast':
        hideToast();
        break;
      case 'refresh-health':
        refreshSystemHealth();
        break;
      case 'copy-last-trace':
        copyLastTraceId();
        break;
      case 'switch-persona': {
        const persona = actionEl.dataset.persona;
        const roles = (actionEl.dataset.roles || '').split(',').map((r) => r.trim()).filter(Boolean);
        if (persona && roles.length > 0) {
          switchPersona(persona, roles);
        }
        break;
      }
      case 'toggle-manual-jwt':
        toggleManualJwt();
        break;
      case 'seed-demo':
        seedDemoData();
        break;
      case 'copy-demo-accounts':
        copyDemoAccountsSummary();
        break;
      case 'apply-manual-jwt':
        applyManualJwt();
        break;
      case 'switch-tab':
        if (actionEl.dataset.tab) {
          switchTab(actionEl.dataset.tab);
        }
        break;
      case 'load-accounts':
        loadAccounts();
        break;
      case 'regen-idempotency-key':
        regenerateIdempotencyKey();
        break;
      case 'capture-payment':
        submitPaymentCapture(actionEl.dataset.replay === 'true');
        break;
      case 'load-journals':
        loadJournals();
        loadReversalRequests();
        break;
      case 'load-reversal-requests':
        loadReversalRequests();
        break;
      case 'approve-reversal':
        approveReversalRequest(actionEl.dataset.requestId || '', actionEl.dataset.journalRef || '');
        break;
      case 'reject-reversal':
        rejectReversalRequest(actionEl.dataset.requestId || '', actionEl.dataset.journalRef || '');
        break;
      case 'dismiss-duplicate':
        dismissDuplicateBreak(actionEl.dataset.breakId || '');
        break;
      case 'close-reversal-modal':
        closeReversalModal();
        break;
      case 'regen-recon-batch-ref':
        regenerateReconBatchRef();
        break;
      case 'load-sample-csv':
        loadSampleReconCsv();
        break;
      case 'upload-recon-csv':
        submitReconCsvUpload();
        break;
      case 'load-recon-batches':
        loadReconBatches();
        break;
      case 'clear-recon-batch-filter':
        clearReconBatchFilter();
        break;
      case 'load-recon-breaks':
        loadReconBreaks();
        break;
      case 'run-ai-triage':
        runAiTriageForSelectedBreak();
        break;
      case 'submit-triage-approval':
        submitTriageToApprovalQueue();
        break;
      case 'load-approvals-queue':
        loadApprovalsQueue();
        break;
      case 'load-telemetry-metrics':
        loadTelemetryMetrics();
        break;
      case 'verify-audit-chain':
        verifyAuditChain();
        break;
      case 'load-audit-events':
        loadAuditEvents();
        break;
      case 'load-outbox-dlq':
        loadOutboxDlq();
        break;
      case 'copy-account-uuid':
        copyAccountUuid(actionEl.dataset.uuid || '', actionEl.dataset.code || '');
        break;
      case 'open-reversal-modal':
        openReversalModal(actionEl.dataset.journalId || '', actionEl.dataset.referenceId || '');
        break;
      case 'select-recon-batch':
        selectReconBatch(actionEl.dataset.batchId || '');
        break;
      case 'copy-break-id':
        copyBreakId(actionEl.dataset.breakId || '');
        break;
      case 'select-break-triage':
        selectBreakForTriage(actionEl.dataset.breakId || '');
        break;
      case 'decide-approval':
        decideApproval(actionEl.dataset.approvalId || '', actionEl.dataset.decision || '');
        break;
      case 'copy-approval-uuid':
        copyApprovalUuid(actionEl.dataset.uuid || '', actionEl.dataset.label || 'UUID');
        break;
      case 'copy-audit-hash':
        copyAuditHash(actionEl.dataset.hash || '', actionEl.dataset.label || 'SHA-256 Hash');
        break;
      case 'copy-outbox-id':
        copyOutboxId(actionEl.dataset.outboxId || '');
        break;
      case 'replay-outbox':
        replayOutboxEvent(actionEl.dataset.outboxId || '');
        break;
      default:
        break;
    }
  });

  document.addEventListener('change', (event) => {
    const changeEl = event.target.closest('[data-change-action]');
    if (!changeEl) {
      return;
    }
    switch (changeEl.dataset.changeAction) {
      case 'recon-file-select':
        handleReconFileSelect(event);
        break;
      case 'load-recon-breaks':
        loadReconBreaks();
        break;
      case 'load-approvals-queue':
        loadApprovalsQueue();
        break;
      default:
        break;
    }
  });

  document.addEventListener('submit', (event) => {
    const formEl = event.target.closest('[data-submit-action]');
    if (!formEl) {
      return;
    }
    event.preventDefault();
    if (formEl.dataset.submitAction === 'capture-payment') {
      submitPaymentCapture(false);
    } else if (formEl.dataset.submitAction === 'reverse-journal') {
      submitJournalReversal();
    }
  });
}

document.addEventListener('DOMContentLoaded', async () => {
  bindConsoleEventHandlers();
  switchTab('tab-ledger');
  regenerateIdempotencyKey();
  regenerateReconBatchRef();
  refreshSystemHealth();

  const amountInput = document.getElementById('ingest-amount-paise');
  if (amountInput) {
    amountInput.addEventListener('input', updateIngestAmountPreview);
  }
  updateIngestAmountPreview();

  loadDemoState();
  renderSeedBar();

  const restored = loadAuthState();
  if (restored) {
    renderPersonaBar();
    await loadAccounts();
    await loadJournals();
    await loadReversalRequests();
    await loadReconBatches();
    await loadReconBreaks();
    await loadApprovalsQueue();
    await loadAuditEvents();
    await loadOutboxDlq();
    await loadTelemetryMetrics();
  } else {
    renderPersonaBar();
    await switchPersona('ops.alice', ['OPS_MAKER'], { silent: true });
  }
});
