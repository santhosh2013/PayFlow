import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { after, afterEach, before, beforeEach, test } from 'node:test';
import { setTimeout as delay } from 'node:timers/promises';
import { fixture, payment, poll, request, success, transferState, uuid } from './acceptance-api.mjs';
import { consumedThrough, endOffsets, healthy, initialize, kafka, produce, resetRates,
  restore, sql, start, stop, topic, withStopped } from './compose-harness.mjs';

// Run this file ALONE, after payflow.test.mjs and before Playwright. No parallel fault injection.
before(async () => {
  await initialize();
  for (const service of ['redis', 'kafka', 'notification-service', 'transfer-service', 'ledger-service']) {
    await healthy(service);
  }
});
beforeEach(async () => { await resetRates(); });
afterEach(async () => {
  try { await restore(); }
  finally { await resetRates(); }
});
after(async () => { await restore(); });

const rows = async (database, query) =>
  JSON.parse(await sql(database, `SELECT COALESCE(json_agg(r), '[]'::json) FROM (${query}) r;`));
const count = async (database, table, id) => {
  assert.ok(['notifications', 'outbox_events', 'ledger_postings', 'ledger_entries'].includes(table));
  return Number(await sql(database, `SELECT count(*) FROM ${table} WHERE transfer_id='${uuid(id)}';`));
};

async function outbox(id) {
  const result = await rows('payflow_transfer', `
    SELECT id, event_key, payload, payload::text AS wire_payload, attempts,
      published_at IS NOT NULL AS published
    FROM outbox_events WHERE transfer_id='${uuid(id)}'`);
  assert.equal(result.length, 1, 'Completed transfer must have exactly one durable outbox event');
  assert.equal(result[0].payload.eventId, result[0].id);
  assert.equal(result[0].payload.transferId, id);
  assert.equal(result[0].payload.status, 'COMPLETED');
  return result[0];
}

async function published(id) {
  return poll('acknowledged outbox publication', async () => {
    const event = await outbox(id);
    return event.published && event;
  }, { timeout: 180000 });
}

async function notificationRows(id) {
  return rows('payflow_notification', `
    SELECT id,event_id,transfer_id,customer_id,status,attempts,delivered_at::text
    FROM notifications WHERE transfer_id='${uuid(id)}'`);
}

async function delivered(f, id) {
  await poll('actual persisted notification through gateway', async () => {
    const notifications = success(await request('/api/notifications?size=100', { token: f.token }));
    const matches = notifications.content.filter(item => item.transferId === id);
    assert.ok(matches.length <= 1, 'Duplicate notification exposed by public API');
    return matches.length === 1 && matches[0].status === 'DELIVERED';
  }, { timeout: 180000 });
  const saved = await notificationRows(id);
  assert.equal(saved.length, 1);
  assert.equal(saved[0].event_id, (await outbox(id)).id);
  assert.equal(saved[0].customer_id, f.customerId);
  assert.equal(saved[0].status, 'DELIVERED');
  assert.equal(saved[0].attempts, 1);
  assert.ok(saved[0].delivered_at);
  return saved;
}

async function financialEvidence(f, id) {
  const source = success(await request(`/api/accounts/${f.source}/balance`, { token: f.token }));
  const destination = success(await request(`/api/accounts/${f.destination}/balance`, { token: f.token }));
  assert.equal(source.availableBalance, '92.75');
  assert.equal(source.ledgerBalance, '92.75');
  assert.equal(destination.availableBalance, '7.25');
  assert.equal(destination.ledgerBalance, '7.25');
  assert.deepEqual(await rows('payflow_account', `
    SELECT account_id,kind,amount::text FROM account_operations
    WHERE transfer_id='${uuid(id)}' ORDER BY kind`), [
    { account_id: f.destination, kind: 'CREDIT', amount: '7.25' },
    { account_id: f.source, kind: 'DEBIT', amount: '7.25' },
  ], 'Must have exactly one debit and credit, no refund or repeated mutation');
}

async function balanced(f, id) {
  await financialEvidence(f, id);
  assert.equal(await count('payflow_ledger', 'ledger_postings', id), 1);
  assert.deepEqual(await rows('payflow_ledger', `
    SELECT account_id,direction,amount::text FROM ledger_entries
    WHERE transfer_id='${uuid(id)}' ORDER BY direction`), [
    { account_id: f.destination, direction: 'CREDIT', amount: '7.25' },
    { account_id: f.source, direction: 'DEBIT', amount: '7.25' },
  ], 'Ledger must contain exactly two equal and correctly attributed entries');
  assert.equal(await sql('payflow_ledger', `
    SELECT sum(CASE direction WHEN 'DEBIT' THEN -amount ELSE amount END)::text
    FROM ledger_entries WHERE transfer_id='${uuid(id)}';`), '0.00');
}

test('completed payment has balanced immutable ledger evidence and a real notification', async () => {
  const f = await fixture();
  const { id } = await payment(f);
  await transferState(f, id, 'COMPLETED');
  await balanced(f, id);
  await published(id);
  await delivered(f, id);
});

test('consumer stopped during payment catches up from the real broker on restart', async () => {
  const f = await fixture();
  let id;
  await withStopped('notification-service', async () => {
    ({ id } = await payment(f));
    await transferState(f, id, 'COMPLETED');
    await published(id);
    await balanced(f, id);
    assert.equal(await count('payflow_notification', 'notifications', id), 0,
      'Stopped consumer must not have delivered the newly created event');
  });
  await delivered(f, id);
});

test('replaying the exact persisted Kafka completion event is consumed without another notification', async () => {
  const f = await fixture();
  const { id } = await payment(f);
  await transferState(f, id, 'COMPLETED');
  const event = await published(id);
  const original = await delivered(f, id);
  const beforeOffsets = await endOffsets();
  // JSONB is the actual payload serialized by TransferWorkers; preserve it, including eventId.
  await produce(uuid(event.event_key), event.wire_payload);
  const target = await endOffsets();
  assert.ok([...target].some(([partition, offset]) => offset > beforeOffsets.get(partition)),
    'Replay must actually append a Kafka record');
  // Merely waiting or checking count==1 could pass before consumption. Prove the committed offset.
  await consumedThrough(target);
  assert.deepEqual(await notificationRows(id), original, 'Replay changed durable notification identity or delivery');
  await delivered(f, id);
  await balanced(f, id);
});

test('broker outage preserves completed payment and unpublished outbox, then publishes after recovery', async () => {
  const f = await fixture();
  let id;
  await withStopped('kafka', async () => {
    ({ id } = await payment(f));
    await transferState(f, id, 'COMPLETED');
    await balanced(f, id);
    await poll('persisted failed broker publication attempt', async () => {
      const event = await outbox(id);
      assert.equal(event.published, false, 'Unacknowledged event must not be marked published');
      return event.attempts > 0;
    });
    await delay(6000);
    assert.equal((await outbox(id)).published, false);
    assert.equal(await count('payflow_notification', 'notifications', id), 0);
  });
  await published(id);
  await delivered(f, id);
  await balanced(f, id);
});

test('ledger outage and transfer process restart recover CREDITED forward without another debit/credit/refund', async () => {
  const f = await fixture();
  let id;
  try {
    await stop('ledger-service');
    ({ id } = await payment(f));
    await transferState(f, id, 'CREDITED');
    const attempts = async () => Number(await sql('payflow_transfer', `
      SELECT attempts FROM saga_states WHERE transfer_id='${uuid(id)}' AND state='CREDITED';`));
    await poll('durable ledger retry', async () => (await attempts()) > 0);
    await financialEvidence(f, id);
    assert.equal(await count('payflow_ledger', 'ledger_postings', id), 0);
    assert.equal(await count('payflow_ledger', 'ledger_entries', id), 0);
    assert.equal(await count('payflow_transfer', 'outbox_events', id), 0,
      'CREDITED is not completion and must not emit a completed event');
    await stop('transfer-service');
    const priorAttempts = await attempts();
    await start('transfer-service'); // Ledger remains DOWN: recovery must resume the persisted state.
    await transferState(f, id, 'CREDITED');
    await poll('retry resumed after process restart', async () => (await attempts()) > priorAttempts,
      { timeout: 180000 });
    await financialEvidence(f, id);
    assert.equal(await count('payflow_transfer', 'outbox_events', id), 0);
    assert.equal(await count('payflow_notification', 'notifications', id), 0);
    await start('ledger-service');
    await transferState(f, id, 'COMPLETED');
    await balanced(f, id);
    assert.deepEqual(await rows('payflow_transfer', `
      SELECT state,count(*)::int AS count FROM transfer_history
      WHERE transfer_id='${uuid(id)}' GROUP BY state ORDER BY state`), [
      { state: 'COMPLETED', count: 1 }, { state: 'CREDITED', count: 1 },
      { state: 'DEBITED', count: 1 }, { state: 'PENDING', count: 1 },
    ], 'Recovery must not revisit a financial phase or enter compensation');
    await published(id);
    await delivered(f, id);
  } finally { await restore(); }
});

test('real Redis enforces auth/API thresholds and expiry, fails closed while unavailable, and recovers', async () => {
  const f = await fixture();
  await resetRates();
  const started = Date.now();
  for (let index = 1; index <= 301; index++) {
    const response = await request('/api/accounts', { token: f.token });
    assert.equal(response.status, index <= 300 ? 200 : 429,
      `Authenticated request ${index} must honor the 300-per-minute bucket`);
    if (index === 301) assert.equal(response.retryAfter, '60');
  }
  assert.ok(Date.now() - started < 60000, 'Threshold probe crossed the fixed Redis TTL; cannot prove threshold');
  await poll('actual Redis API bucket expiry (without reset)', async () => {
    const response = await request('/api/accounts', { token: f.token });
    assert.ok([200, 429].includes(response.status), 'Unexpected response waiting for rate TTL');
    return response.status === 200;
  }, { timeout: 70000, interval: 2000 });
  await resetRates();
  for (let index = 1; index <= 31; index++) {
    // Invalid empty form exercises validation, not password hashing or brute-force credentials.
    const response = await request('/api/auth/login', { method: 'POST', body: {} });
    assert.equal(response.status, index <= 30 ? 400 : 429,
      `Auth request ${index} must honor its separate 30-per-minute bucket`);
    if (index === 31) assert.equal(response.retryAfter, '60');
  }
  assert.equal((await request('/api/accounts', { token: f.token })).status, 200,
    'Auth bucket must not contaminate an authenticated API identity');
  await withStopped('redis', async () => {
    assert.equal((await request('/api/accounts', { token: f.token })).status, 503,
      'Unavailable rate limiting must fail closed, not silently bypass enforcement');
  });
  await poll('gateway reconnects to restored Redis', async () => {
    const response = await request('/api/accounts', { token: f.token });
    assert.ok([200, 503].includes(response.status), 'Unexpected Redis recovery response');
    return response.status === 200;
  });
});

test('invalid completed event traverses real retry topics and is persisted in the DLT review queue', async () => {
  // Drain existing completion events so end-offset deltas identify only this synthetic poison record.
  await poll('previous outbox drained', async () => Number(await sql('payflow_transfer',
    'SELECT count(*) FROM outbox_events WHERE published_at IS NULL;')) === 0, { timeout: 180000 });
  await consumedThrough(await endOffsets());
  const listed = (await kafka('kafka-topics.sh', ['--list'])).split(/\r?\n/);
  const retryTopics = listed.filter(name => name.startsWith(`${topic}-retry`));
  const dlt = `${topic}-dlt`;
  assert.ok(retryTopics.length > 0 && listed.includes(dlt), 'Real retry/DLT topics must exist');
  const offsetsFor = async name => {
    const output = await kafka('kafka-get-offsets.sh', ['--topic', name, '--time', '-1']);
    const values = new Map();
    for (const line of output.split('\n')) {
      const [actual, partition, offset] = line.trim().split(':');
      if (actual === name && /^\d+$/.test(partition) && /^\d+$/.test(offset)) {
        values.set(Number(partition), Number(offset));
      }
    }
    assert.equal(values.size, 3, 'Expected all retry/DLT partitions');
    return values;
  };
  const baseline = new Map();
  for (const name of [...retryTopics, dlt]) baseline.set(name, await offsetsFor(name));
  const eventId = randomUUID();
  const transferId = randomUUID();
  await produce(randomUUID(), JSON.stringify({
    eventId, transferId, customerId: randomUUID(), sourceAccountId: randomUUID(),
    destinationAccountId: randomUUID(), amount: '1.00', status: 'INVALID',
    occurredAt: new Date().toISOString(),
  }));
  let deadPartition;
  let deadOffset;
  await poll('retry chain and DLT publication', async () => {
    let allRetried = true;
    for (const name of [...retryTopics, dlt]) {
      const current = await offsetsFor(name);
      const advanced = [...current].filter(([partition, offset]) => offset > baseline.get(name).get(partition));
      if (advanced.length === 0) allRetried = false;
      if (name === dlt && advanced.length) {
        assert.equal(advanced.length, 1, 'Unexpected concurrent DLT production');
        [deadPartition] = advanced[0];
        deadOffset = baseline.get(name).get(deadPartition);
        assert.equal(advanced[0][1], deadOffset + 1, 'Expected exactly one poison event in DLT');
      }
    }
    return allRetried;
  }, { timeout: 180000, interval: 2000 });
  assert.ok(Number.isSafeInteger(deadPartition) && Number.isSafeInteger(deadOffset));
  await poll('persisted DLT review row', async () => Number(await sql('payflow_notification', `
    SELECT count(*) FROM notification_dead_letters WHERE topic='${dlt}'
    AND partition_id=${deadPartition} AND offset_id=${deadOffset} AND status='REQUIRES_REVIEW';`)) === 1);
  assert.equal(await count('payflow_notification', 'notifications', transferId), 0,
    'Poison event must never be delivered as a successful notification');
});
