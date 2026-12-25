import assert from 'node:assert/strict';
import { test } from 'node:test';
import { localOrigin, poll, request, uuid } from './acceptance-api.mjs';
import { containerStartArgs, initialize, offsetsConsumed, parseCommittedOffsets, replayOffsets,
  sql } from './compose-harness.mjs';
import SafeReporter from './safe-reporter.mjs';

test('acceptance origins reject remote hosts, credentials and path overrides', () => {
  assert.equal(localOrigin('http://localhost:8080', 8080), 'http://localhost:8080');
  for (const value of ['https://example.test', 'http://localhost:3000',
    'http://user:password@localhost:8080', 'http://localhost:8080/path',
    'http://localhost:8080/?query=1', 'http://localhost:8080/#fragment']) {
    assert.throws(() => localOrigin(value, 8080));
  }
});

test('UUIDs reject SQL fragments before a database command can be formed', () => {
  const id = '12345678-1234-1234-1234-123456789abc';
  assert.equal(uuid(id), id);
  assert.throws(() => uuid(`${id}'; SELECT 1; --`));
  assert.throws(() => uuid(''));
});

test('public API guard rejects private and remote destinations before network access', async () => {
  await assert.rejects(request('/internal/accounts'), /public API path/);
  await assert.rejects(request('/api/../internal/accounts'), /public API path/);
  await assert.rejects(request('/api/accounts', { origin: 'https://example.test' }), /HTTP origin/);
});

test('Compose refuses absent opt-in, non-CI execution and ordinary project names', async () => {
  const keys = ['PAYFLOW_COMPOSE_ACCEPTANCE', 'CI', 'COMPOSE_PROJECT_NAME'];
  const previous = Object.fromEntries(keys.map(key => [key, process.env[key]]));
  try {
    delete process.env.PAYFLOW_COMPOSE_ACCEPTANCE;
    await assert.rejects(initialize(), /opt-in/);
    process.env.PAYFLOW_COMPOSE_ACCEPTANCE = 'true';
    process.env.CI = 'false';
    await assert.rejects(initialize(), /CI-only/);
    process.env.CI = 'true';
    process.env.COMPOSE_PROJECT_NAME = 'payflow';
    await assert.rejects(initialize(), /disposable CI/);
  } finally {
    for (const key of keys) {
      if (previous[key] === undefined) delete process.env[key];
      else process.env[key] = previous[key];
    }
  }
});

test('database guard rejects non-allowlisted databases and writes without Docker access', async () => {
  await assert.rejects(sql('production', 'SELECT 1'), /allowlist/);
  await assert.rejects(sql('payflow_account', 'DELETE FROM accounts'), /read-only/);
});

test('polling returns real evidence, propagates failures and rejects expired waits', async () => {
  assert.equal(await poll('ready', async () => 'evidence'), 'evidence');
  await assert.rejects(poll('failed', async () => { throw new Error('explicit failure'); }), /explicit failure/);
  await assert.rejects(poll('expired', async () => false, { timeout: 0 }), /Timed out/);
});

test('safe browser reporter excludes raw errors, requests and credentials', t => {
  t.mock.method(console, 'log', () => {});
  const reporter = new SafeReporter();
  const marker = 'sensitive-test-marker';
  reporter.onTestEnd({ title: 'reporter fixture' }, {
    status: 'failed', duration: 1, retry: 0,
    error: { message: marker }, stdout: [marker], attachments: [{ body: marker }],
  });
  assert.deepEqual(reporter.results, [{
    title: 'reporter fixture', status: 'failed', durationMs: 1, retry: 0, failed: true,
  }]);
  assert.equal(JSON.stringify(reporter.results).includes(marker), false);
});

test('fault recovery starts only the validated container, without Compose dependencies', () => {
  const id = 'a'.repeat(64);
  assert.deepEqual(containerStartArgs(id), ['start', id]);
  assert.throws(() => containerStartArgs('transfer-service'));
  assert.throws(() => containerStartArgs(`${id} ledger-service`));
});

test('empty Kafka partitions need no commit, but every nonempty target must be consumed', () => {
  const target = new Map([[0, 2], [1, 0], [2, 4]]);
  assert.equal(offsetsConsumed(target, new Map([[0, 2], [2, 4]])), true);
  assert.equal(offsetsConsumed(target, new Map([[0, 2], [2, 3]])), false);
  assert.equal(offsetsConsumed(target, new Map([[0, 2]])), false);
  assert.equal(offsetsConsumed(new Map([[0, 0]]), new Map()), true);
  assert.throws(() => offsetsConsumed(new Map(), new Map()));
  assert.throws(() => offsetsConsumed(new Map([[0, -1]]), new Map()));
});

test('Kafka group output parses commits and keeps missing offsets distinct from zero', () => {
  const output = `
GROUP TOPIC PARTITION CURRENT-OFFSET LOG-END-OFFSET LAG CONSUMER-ID HOST CLIENT-ID
payflow-notifications payflow.transfer.completed 0 2 2 0 consumer host client
payflow-notifications payflow.transfer.completed 1 - 0 - consumer host client
payflow-notifications payflow.transfer.completed 2 4 4 0 consumer host client
payflow-notifications payflow.transfer.completed-retry-1000 0 9 9 0 consumer host client
another-group payflow.transfer.completed 0 99 99 0 consumer host client
`;
  assert.deepEqual(parseCommittedOffsets(output), new Map([[0, 2], [2, 4]]));
});

test('replay acknowledgement targets only the partition containing the appended record', () => {
  const before = new Map([[0, 2], [1, 0], [2, 4]]);
  const after = new Map([[0, 2], [1, 0], [2, 5]]);
  const target = replayOffsets(before, after);
  assert.deepEqual(target, new Map([[2, 5]]));
  assert.equal(offsetsConsumed(target, new Map([[2, 4]])), false);
  assert.equal(offsetsConsumed(target, new Map([[2, 5]])), true);
  assert.throws(() => replayOffsets(before, before));
  assert.throws(() => replayOffsets(before, new Map([[0, 3], [1, 0], [2, 5]])));
  assert.throws(() => replayOffsets(before, new Map([[0, 2], [1, 0], [2, 6]])));
});
