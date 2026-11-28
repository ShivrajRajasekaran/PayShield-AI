// fetch wrapper: CSRF, Idempotency-Key, ProblemDetail errors.
const csrfToken = document.querySelector('meta[name="_csrf"]')?.content;
const csrfHeader = document.querySelector('meta[name="_csrf_header"]')?.content;
const SAFE_METHODS = new Set(['GET', 'HEAD', 'OPTIONS']);

export class ApiError extends Error {
  constructor(status, problem, retryAfter = null) {
    super(problem?.detail ?? `Request failed (${status})`);
    this.name = 'ApiError';
    this.status = status;
    this.code = problem?.code ?? `HTTP_${status}`;
    this.problem = problem;
    const seconds = Number(retryAfter); // the server sends delta-seconds (rounded up); anything else is ignored
    this.retryAfter = Number.isFinite(seconds) && seconds > 0 ? seconds : null;
  }
}

// crypto.randomUUID only exists in secure contexts; getRandomValues also works over plain-HTTP LAN.
const uuidV4 = () => {
  const b = crypto.getRandomValues(new Uint8Array(16));
  b[6] = (b[6] & 0x0f) | 0x40;
  b[8] = (b[8] & 0x3f) | 0x80;
  const h = Array.from(b, (x) => x.toString(16).padStart(2, '0')).join('');
  return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}`;
};
export const newIdempotencyKey = () => crypto.randomUUID?.() ?? uuidV4();

const sameOrigin = (path) => new URL(path, location.href).origin === location.origin;

/** null for an empty body, undefined for a body that is not JSON. */
const parseJson = (text) => {
  if (!text) return null;
  try { return JSON.parse(text); } catch { return undefined; }
};

// Navigation is under way: never settle, so callers don't flash an error before the login page loads.
const redirectToLogin = () => {
  location.assign('/login?expired');
  return new Promise(() => {});
};

export async function api(path, { method = 'GET', body, idempotencyKey, signal } = {}) {
  const verb = method.toUpperCase();
  const headers = { Accept: 'application/json' };
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  if (!SAFE_METHODS.has(verb) && csrfToken && csrfHeader && sameOrigin(path)) headers[csrfHeader] = csrfToken;
  if (idempotencyKey) headers['Idempotency-Key'] = idempotencyKey;
  let res, text;
  try {
    res = await fetch(path, {
      method: verb, headers, signal, credentials: 'same-origin',
      body: body === undefined ? undefined : JSON.stringify(body),
    });
    text = await res.text();
  } catch (e) {
    if (!(e instanceof TypeError)) throw e; // AbortError/TimeoutError (DOMException) propagate unchanged
    throw new ApiError(0, { detail: 'Network error — check your connection.', code: 'NETWORK' });
  }
  const data = parseJson(text);
  // An expired session surfaces as 401, or as a CSRF rejection on mutating calls.
  if (res.status === 401 || (res.status === 403 && data?.code === 'CSRF_INVALID')) return redirectToLogin();
  if (!res.ok) throw new ApiError(res.status, data, res.headers.get('Retry-After'));
  if (data === undefined) throw new ApiError(res.status, { detail: 'Unexpected response from the server.', code: 'BAD_RESPONSE' });
  return data;
}
