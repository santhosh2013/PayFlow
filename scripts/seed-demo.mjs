/** Seeds synthetic demo identities and funds accounts through public APIs only. */
import { readFile, writeFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';

const root = new URL('../', import.meta.url);
const envText = await readFile(new URL('.env', root), 'utf8');
const local = Object.fromEntries(envText.split(/\r?\n/).filter(line => /^[A-Z_]+=/.test(line))
  .map(line => { const i = line.indexOf('='); return [line.slice(0, i), line.slice(i + 1)]; }));
const base = process.env.PAYFLOW_BASE_URL || 'http://localhost:8080';
const url = new URL(base);
if (!['localhost', '127.0.0.1'].includes(url.hostname)) throw new Error('Demo seeding is restricted to localhost.');
if (!local.ADMIN_EMAIL || !local.ADMIN_PASSWORD || !local.DEMO_CUSTOMER_PASSWORD) {
  throw new Error('Initialize the local .env before seeding.');
}
async function api(path, { token, body, key, method = 'GET', allowConflict = false } = {}) {
  const response = await fetch(`${base}${path}`, {
    method, signal: AbortSignal.timeout(30000),
    headers: { 'Content-Type': 'application/json', ...(token ? { Authorization: `Bearer ${token}` } : {}),
      ...(key ? { 'Idempotency-Key': key } : {}) },
    ...(body ? { body: JSON.stringify(body) } : {}),
  });
  if (allowConflict && response.status === 409) return;
  if (!response.ok) throw new Error(`${method} ${path} returned HTTP ${response.status}`);
  return response.json();
}
const admin = await api('/api/auth/login', { method: 'POST',
  body: { email: local.ADMIN_EMAIL, password: local.ADMIN_PASSWORD } });
const accounts = [];
for (const [name, email] of [['Demo Sender', 'sender@payflow.example'], ['Demo Recipient', 'recipient@payflow.example']]) {
  const credentials = { email, password: local.DEMO_CUSTOMER_PASSWORD };
  await api('/api/auth/register', { method: 'POST', body: credentials, allowConflict: true });
  const { accessToken } = await api('/api/auth/login', { method: 'POST', body: credentials });
  const listing = await api('/api/accounts?page=0&size=100', { token: accessToken });
  let account = listing.content.find(item => item.name === name);
  if (!account) account = await api('/api/accounts', { method: 'POST', token: accessToken, body: { name } });
  await api(`/api/admin/accounts/${account.id}/fund`, { method: 'POST', token: admin.accessToken,
    key: `demo-funding-v1-${account.id}`, body: { amount: '1000.00' } });
  accounts.push({ name, email, accountId: account.id });
}
const state = new URL('scripts/.demo-state.json', root);
await writeFile(state, JSON.stringify({ accounts }, null, 2) + '\n', { mode: 0o600 });
console.log(`Seeded two synthetic accounts via public APIs. IDs: ${fileURLToPath(state)}`);
console.log('Sign in as sender@payflow.example or recipient@payflow.example using DEMO_CUSTOMER_PASSWORD from your private .env.');
