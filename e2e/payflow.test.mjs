import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { before, test } from 'node:test';
import { setTimeout as delay } from 'node:timers/promises';

// Real HTTP tests: no repositories, clocks, brokers, or service clients are mocked.
const baseUrl = process.env.PAYFLOW_BASE_URL ?? 'http://localhost:8080';
const directUrls = process.env.PAYFLOW_E2E_SERVICE_URLS
  ? JSON.parse(process.env.PAYFLOW_E2E_SERVICE_URLS) : null;
const adminEmail = process.env.ADMIN_EMAIL;
const adminPassword = process.env.ADMIN_PASSWORD;
const timeoutMs = Number(process.env.PAYFLOW_E2E_TIMEOUT_MS ?? '90000');
let admin;
let alice;
let bob;

async function request(path, { token, body, key, method = 'GET' } = {}) {
  const headers = { Accept: 'application/json' };
  if (token) headers.Authorization = `Bearer ${token}`;
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  if (key) headers['Idempotency-Key'] = key;
  let target = baseUrl;
  if (directUrls) {
    const service = path.startsWith('/api/auth/') ? 'auth'
      : path.startsWith('/api/accounts') || path.startsWith('/api/admin/accounts') ? 'account'
      : path.startsWith('/api/admin/reconciliation') ? 'reconciliation' : 'transfer';
    assert.ok(directUrls[service], `Direct-service URL missing for ${service}`);
    target = directUrls[service];
  }
  const response = await fetch(`${target}${path}`, {
    method,
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
    signal: AbortSignal.timeout(15000),
    redirect: 'error',
  });
  const text = await response.text();
  return { status: response.status, data: text ? JSON.parse(text) : null };
}

function successful(response) {
  assert.ok(response.status >= 200 && response.status < 300,
    `Expected a successful response, received HTTP ${response.status}`);
  return response.data;
}

async function customer() {
  const email = `e2e-${randomUUID()}@example.test`;
  const password = `${randomUUID()}!A1`;
  successful(await request('/api/auth/register', {
    method: 'POST', body: { email, password },
  }));
  const login = successful(await request('/api/auth/login', {
    method: 'POST', body: { email, password },
  }));
  assert.ok(login.accessToken, 'Login must return accessToken');
  return { token: login.accessToken };
}

async function account(owner, initialAmount = '0.00') {
  const result = successful(await request('/api/accounts', {
    method: 'POST', token: owner.token, body: { name: 'E2E account' },
  }));
  assert.ok(result.id, 'Account creation must return an id');
  if (initialAmount !== '0.00') {
    successful(await request(`/api/admin/accounts/${result.id}/fund`, {
      method: 'POST', token: admin, key: randomUUID(), body: { amount: initialAmount },
    }));
  }
  return result.id;
}

async function balance(owner, id) {
  const result = successful(await request(`/api/accounts/${id}/balance`, { token: owner.token }));
  assert.notEqual(result.availableBalance, undefined, 'Balance must expose availableBalance');
  return Number(result.availableBalance);
}

async function transfer(owner, source, destination, amount, key = randomUUID()) {
  return request('/api/transfers', {
    method: 'POST', token: owner.token, key,
    body: { sourceAccountId: source, destinationAccountId: destination, amount },
  });
}

async function settled(owner, id) {
  assert.ok(id, 'Transfer response must include its persistent id');
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const result = successful(await request(`/api/transfers/${id}`, { token: owner.token }));
    if (['COMPLETED', 'FAILED', 'COMPENSATED', 'REJECTED'].includes(result.status)) return result;
    await delay(500);
  }
  assert.fail(`Transfer ${id} did not reach a terminal state in ${timeoutMs} ms`);
}

before(async () => {
  assert.ok(adminEmail && adminPassword,
    'ADMIN_EMAIL and ADMIN_PASSWORD must match the explicitly bootstrapped administrator');
  admin = successful(await request('/api/auth/login', {
    method: 'POST', body: { email: adminEmail, password: adminPassword },
  })).accessToken;
  alice = await customer();
  bob = await customer();
});

test('invalid authentication, cross-customer reads, and customer administration are rejected', async () => {
  const id = await account(alice);
  assert.equal((await request(`/api/accounts/${id}`)).status, 401);
  assert.equal((await request(`/api/accounts/${id}`, { token: 'invalid.jwt.token' })).status, 401);
  assert.ok([403, 404].includes((await request(`/api/accounts/${id}`, { token: bob.token })).status));
  assert.equal((await request('/api/admin/transfers', { token: alice.token })).status, 403);
  assert.equal((await request(`/api/admin/accounts/${id}/fund`, {
    method: 'POST', token: alice.token, key: randomUUID(), body: { amount: '10.00' },
  })).status, 403);
  assert.equal(await balance(alice, id), 0);
});

test('successful transfer, duplicate request, conflicting replay, and intentional second payment', async () => {
  const source = await account(alice, '100.00');
  const destination = await account(bob);
  const key = randomUUID();
  const first = successful(await transfer(alice, source, destination, '10.25', key));
  assert.equal((await settled(alice, first.id)).status, 'COMPLETED');
  const replay = successful(await transfer(alice, source, destination, '10.25', key));
  assert.equal(replay.id, first.id);
  assert.equal((await transfer(alice, source, destination, '11.25', key)).status, 409);
  assert.equal(await balance(alice, source), 89.75);
  assert.equal(await balance(bob, destination), 10.25);
  const second = successful(await transfer(alice, source, destination, '10.25'));
  assert.notEqual(second.id, first.id);
  assert.equal((await settled(alice, second.id)).status, 'COMPLETED');
  assert.equal(await balance(alice, source), 79.5);
  assert.equal(await balance(bob, destination), 20.5);
  assert.ok([403, 404].includes(
    (await request(`/api/transfers/${first.id}`, { token: bob.token })).status,
  ));
  successful(await request(`/api/accounts/${source}/transactions?page=0&size=10`, { token: alice.token }));
});

test('concurrent withdrawals cannot overdraw an account', async () => {
  const source = await account(alice, '100.00');
  const destination = await account(bob);
  const responses = await Promise.all(
    Array.from({ length: 3 }, () => transfer(alice, source, destination, '60.00')),
  );
  const results = [];
  for (const response of responses) {
    if (response.status >= 200 && response.status < 300) {
      results.push(await settled(alice, response.data.id));
    } else {
      assert.ok([409, 422].includes(response.status), `Unexpected withdrawal HTTP ${response.status}`);
    }
  }
  assert.equal(results.filter(result => result.status === 'COMPLETED').length, 1);
  assert.equal(await balance(alice, source), 40);
  assert.equal(await balance(bob, destination), 60);
});

test('concurrent idempotency requests identify one transfer and move money once', async () => {
  const source = await account(alice, '100.00');
  const destination = await account(bob);
  const key = randomUUID();
  const responses = await Promise.all(
    Array.from({ length: 4 }, () => transfer(alice, source, destination, '5.00', key)),
  );
  const ids = responses.map(response => successful(response).id);
  assert.equal(new Set(ids).size, 1);
  assert.equal((await settled(alice, ids[0])).status, 'COMPLETED');
  assert.equal(await balance(alice, source), 95);
  assert.equal(await balance(bob, destination), 5);
});

test('amount and ownership validation cannot mutate balances', async () => {
  const source = await account(alice, '10.00');
  const destination = await account(bob);
  for (const amount of ['0.00', '-1.00', '0.001', '100000000000000000000000.00']) {
    assert.equal((await transfer(alice, source, destination, amount)).status, 400);
  }
  assert.ok([403, 404].includes((await transfer(bob, source, destination, '1.00')).status));
  assert.equal(await balance(alice, source), 10);
  assert.equal(await balance(bob, destination), 0);
});

test('administrator can inspect persisted transfer and reconciliation reports', async () => {
  successful(await request('/api/admin/transfers?page=0&size=10', { token: admin }));
  successful(await request('/api/admin/reconciliation', { method: 'POST', token: admin }));
  successful(await request('/api/admin/reconciliation?page=0&size=10', { token: admin }));
});
