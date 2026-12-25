import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { setTimeout as delay } from 'node:timers/promises';

// No direct-service mode: acceptance must cross the real public gateway.
export function localOrigin(value, port) {
  const url = new URL(value);
  assert.equal(url.origin, `http://localhost:${port}`, 'Only the disposable localhost origin is allowed');
  assert.equal(url.href, `${url.origin}/`, 'Base URL cannot include credentials, path, query or fragment');
  return url.origin;
}

export const gateway = localOrigin(process.env.PAYFLOW_BASE_URL ?? 'http://localhost:8080', 8080);

export async function request(path, { token, method = 'GET', body, key, origin = gateway } = {}) {
  assert.ok(path.startsWith('/api/') && !path.includes('..'), 'Expected a public API path');
  assert.ok([gateway, 'http://localhost:3000'].includes(origin), 'Unexpected HTTP origin');
  const headers = { Accept: 'application/json' };
  if (token) headers.Authorization = `Bearer ${token}`;
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  if (key) headers['Idempotency-Key'] = key;
  let response;
  try {
    response = await fetch(`${origin}${path}`, {
      method, headers, body: body === undefined ? undefined : JSON.stringify(body),
      signal: AbortSignal.timeout(25000), redirect: 'error',
    });
    const text = await response.text();
    return { status: response.status, data: text ? JSON.parse(text) : null,
      retryAfter: response.headers.get('retry-after') };
  } catch {
    // Never propagate request objects, response bodies, JWTs or credentials into reports.
    throw new Error(`Public API request failed (${method} ${path.split('?')[0]})`);
  }
}

export function success(response) {
  assert.ok(response.status >= 200 && response.status < 300,
    `Expected public API success; received HTTP ${response.status}`);
  return response.data;
}

export async function poll(label, check, { timeout = 120000, interval = 1500 } = {}) {
  const deadline = Date.now() + timeout;
  while (Date.now() < deadline) {
    const result = await check();
    if (result) return result;
    await delay(interval);
  }
  throw new Error(`Timed out waiting for ${label} (${timeout}ms)`);
}

export function uuid(value) {
  assert.match(value, /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i,
    'Expected a UUID before using an identifier');
  return value;
}

export async function login(email, password, origin = gateway) {
  assert.ok(email && password, 'Ephemeral CI login credentials are required');
  const session = success(await request('/api/auth/login', {
    method: 'POST', body: { email, password }, origin,
  }));
  assert.ok(typeof session.accessToken === 'string' && session.accessToken.length > 0,
    'Login must issue a bearer token');
  return session;
}

export async function fixture(origin = gateway) {
  assert.equal(process.env.CI, 'true', 'Acceptance fixtures are restricted to CI');
  assert.equal(process.env.PAYFLOW_E2E_SERVICE_URLS, undefined, 'Direct-service bypass is forbidden');
  const admin = await login(process.env.ADMIN_EMAIL, process.env.ADMIN_PASSWORD, origin);
  const email = `acceptance-${randomUUID()}@example.test`;
  const password = `${randomUUID()}!A1`;
  success(await request('/api/auth/register', { method: 'POST', body: { email, password }, origin }));
  const customer = await login(email, password, origin);
  const create = async name => success(await request('/api/accounts', {
    method: 'POST', token: customer.accessToken, body: { name }, origin,
  }));
  const source = await create('Acceptance source');
  const destination = await create('Acceptance destination');
  uuid(source.id); uuid(destination.id);
  success(await request(`/api/admin/accounts/${source.id}/fund`, {
    method: 'POST', token: admin.accessToken, key: randomUUID(), body: { amount: '100.00' }, origin,
  }));
  return { email, password, token: customer.accessToken, customerId: uuid(customer.user.id),
    admin: admin.accessToken, source: source.id, destination: destination.id };
}

export async function payment(f, amount = '7.25') {
  const transfer = success(await request('/api/transfers', {
    method: 'POST', token: f.token, key: randomUUID(),
    body: { sourceAccountId: f.source, destinationAccountId: f.destination, amount },
  }));
  uuid(transfer.id);
  return transfer;
}

export async function transferState(f, id, expected,
  { retryUnavailable = false, timeout = 180000, interval = 1500 } = {}) {
  let awaitingRoute = false;
  return poll(`transfer ${expected}`, async () => {
    const response = await request(`/api/transfers/${uuid(id)}`, { token: f.token });
    // Container health can recover before the gateway's route to the restarted process.
    if (retryUnavailable && response.status === 503) {
      if (!awaitingRoute) console.warn('[recovery] Transfer route returned HTTP 503; waiting within the recovery deadline.');
      awaitingRoute = true;
      return false;
    }
    const transfer = success(response);
    if (awaitingRoute) console.info('[recovery] Transfer route is available again; verifying persisted state.');
    awaitingRoute = false;
    assert.notEqual(transfer.status, 'FAILED', 'Transfer must not fail during recoverable infrastructure outages');
    if (expected === 'CREDITED') assert.notEqual(transfer.status, 'COMPLETED',
      'Transfer completed while ledger was unavailable');
    return transfer.status === expected && transfer;
  }, { timeout, interval });
}
