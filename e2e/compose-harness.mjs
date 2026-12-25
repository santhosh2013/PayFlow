import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { access, realpath } from 'node:fs/promises';
import { constants } from 'node:fs';
import { isAbsolute, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { poll } from './acceptance-api.mjs';

const root = fileURLToPath(new URL('../', import.meta.url));
const composeFile = resolve(root, 'compose.yaml');
const services = new Set(['postgres', 'redis', 'kafka', 'notification-service', 'ledger-service',
  'transfer-service', 'gateway-service']);
const databases = new Set(['payflow_transfer', 'payflow_account', 'payflow_ledger', 'payflow_notification']);
let dockerPath;
let project;
let initialized = false;
const stopped = new Set();

function guard() {
  assert.equal(process.env.PAYFLOW_COMPOSE_ACCEPTANCE, 'true', 'Explicit destructive-test opt-in is required');
  assert.equal(process.env.CI, 'true', 'Fault injection is CI-only');
  assert.match(process.env.COMPOSE_PROJECT_NAME ?? '', /^payflow-ci-[0-9]+-[0-9]+$/,
    'A unique disposable CI Compose project is required');
  assert.equal(process.platform, 'linux', 'Fault injection requires the hosted Linux runner');
  assert.ok(isAbsolute(process.env.PAYFLOW_DOCKER_PATH ?? ''), 'An absolute Docker executable is required');
}

async function run(args, { input, timeout = 20000 } = {}) {
  guard();
  assert.ok(initialized, 'Compose safety validation has not completed');
  return new Promise((resolvePromise, reject) => {
    let inputError;
    const child = execFile(dockerPath, args, {
      cwd: root, timeout, maxBuffer: 2 * 1024 * 1024, encoding: 'utf8', shell: false,
    }, (error, stdout) => {
      // execFile errors contain command/stdout/stderr: deliberately do not expose them.
      if (error || inputError) reject(new Error(`Docker acceptance command failed or timed out (${args[0]})`));
      else resolvePromise(stdout.trim());
    });
    child.stdin.on('error', error => { inputError = error; });
    child.stdin.end(input);
  });
}

const compose = (args, options) => run([
  'compose', '--project-name', project, '--file', composeFile, ...args,
], options);

async function owned(service) {
  assert.ok(services.has(service), 'Service is outside the acceptance allowlist');
  const id = await compose(['ps', '--all', '--quiet', service]);
  assert.match(id, /^[0-9a-f]{12,64}$/, 'Expected exactly one existing Compose container');
  const raw = await run(['inspect', '--format',
    '{{json .Config.Labels}}', id]);
  const labels = JSON.parse(raw);
  assert.equal(labels['com.docker.compose.project'], project, 'Container belongs to another project');
  assert.equal(labels['com.docker.compose.service'], service, 'Container service ownership mismatch');
  assert.equal(await realpath(labels['com.docker.compose.project.working_dir']), await realpath(root),
    'Compose working directory ownership mismatch');
  assert.equal(await realpath(labels['com.docker.compose.project.config_files']), await realpath(composeFile),
    'Expected only the repository compose.yaml, not an override stack');
  return id;
}

export async function initialize() {
  guard();
  dockerPath = await realpath(process.env.PAYFLOW_DOCKER_PATH);
  await access(dockerPath, constants.X_OK);
  project = process.env.COMPOSE_PROJECT_NAME;
  initialized = true;
  for (const service of services) await owned(service);
}

export async function healthy(service) {
  const id = await owned(service);
  await poll(`${service} healthy`, async () =>
    (await run(['inspect', '--format', '{{.State.Status}} {{if .State.Health}}{{.State.Health.Status}}{{end}}', id]))
      === 'running healthy', { timeout: 180000, interval: 2000 });
}

export async function stop(service) {
  await owned(service);
  stopped.add(service); // Restore even when a stop command times out after reaching Docker.
  await compose(['stop', '--timeout', '10', service], { timeout: 30000 });
  await assertStopped(service);
}

export async function assertStopped(service) {
  const id = await owned(service);
  assert.equal(await run(['inspect', '--format', '{{.State.Status}}', id]), 'exited',
    `${service} must remain stopped for this fault-injection phase`);
}

export function containerStartArgs(id) {
  assert.match(id, /^[0-9a-f]{12,64}$/, 'Expected a validated container ID');
  // Compose may start dependencies too, which would invalidate a deliberate Ledger outage.
  return ['start', id];
}

export async function start(service) {
  const id = await owned(service);
  await run(containerStartArgs(id), { timeout: 30000 });
  await healthy(service);
  stopped.delete(service);
}

export async function restore() {
  const failures = [];
  // Start all first: one unhealthy dependency must not prevent restoring another service.
  for (const service of [...stopped]) {
    try {
      const id = await owned(service);
      await run(containerStartArgs(id), { timeout: 30000 });
    } catch { failures.push(service); }
  }
  for (const service of [...stopped]) {
    try { await healthy(service); stopped.delete(service); }
    catch { failures.push(service); }
  }
  assert.equal(failures.length, 0, `Could not restore CI services: ${[...new Set(failures)].join(', ')}`);
}

export async function withStopped(service, work) {
  try { await stop(service); return await work(); }
  finally { await restore(); }
}

export async function resetRates() {
  await owned('redis');
  assert.equal(await compose(['exec', '-T', 'redis', 'redis-cli', 'FLUSHDB']), 'OK',
    'Disposable Redis rate-bucket reset failed');
}

export async function sql(database, query) {
  assert.ok(databases.has(database), 'Database is outside the acceptance allowlist');
  assert.match(query.trim(), /^SELECT\b/i, 'Acceptance SQL must be read-only');
  await owned('postgres');
  // Fixed script only. Credentials come from the container environment, never host argv or output.
  // The allowlisted DB is positional; SQL is stdin, never executable shell text.
  const script = 'export PGPASSWORD="$POSTGRES_PASSWORD"; export PGOPTIONS="-c statement_timeout=5000 -c default_transaction_read_only=on"; exec psql -X -q -A -t -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$1"';
  return compose(['exec', '-T', 'postgres', 'sh', '-ec', script, 'acceptance-psql', database],
    { input: `${query}\n` });
}

export async function kafka(tool, args, input) {
  assert.ok(['kafka-console-producer.sh', 'kafka-get-offsets.sh', 'kafka-consumer-groups.sh',
    'kafka-topics.sh'].includes(tool), 'Kafka CLI is outside the acceptance allowlist');
  await owned('kafka');
  return compose(['exec', '-T', 'kafka', `/opt/kafka/bin/${tool}`,
    '--bootstrap-server', 'localhost:9092', ...args], { input, timeout: 30000 });
}

export const topic = 'payflow.transfer.completed';

export async function endOffsets() {
  const output = await kafka('kafka-get-offsets.sh', ['--topic', topic, '--time', '-1']);
  const offsets = new Map();
  for (const line of output.split('\n')) {
    const match = line.trim().match(/^payflow\.transfer\.completed:(\d+):(\d+)$/);
    if (match) offsets.set(Number(match[1]), Number(match[2]));
  }
  assert.equal(offsets.size, 3, 'Expected all three completed-event Kafka partitions');
  return offsets;
}

export function parseCommittedOffsets(output) {
  const committed = new Map();
  for (const line of output.split('\n')) {
    const columns = line.trim().split(/\s+/);
    if (columns[0] === 'payflow-notifications' && columns[1] === topic
        && /^\d+$/.test(columns[2]) && /^\d+$/.test(columns[3])) {
      committed.set(Number(columns[2]), Number(columns[3]));
    }
  }
  return committed;
}

export function offsetsConsumed(target, committed) {
  assert.ok(target.size > 0, 'Expected at least one target partition');
  return [...target].every(([partition, offset]) => {
    assert.ok(Number.isSafeInteger(partition) && partition >= 0
      && Number.isSafeInteger(offset) && offset >= 0, 'Invalid target offset');
    // An empty partition has no record to acknowledge and may have no committed offset.
    return offset === 0 || (committed.get(partition) ?? -1) >= offset;
  });
}

export function replayOffsets(before, after) {
  assert.equal(after.size, before.size, 'Kafka partition set changed during replay');
  const advanced = new Map();
  for (const [partition, previous] of before) {
    const current = after.get(partition);
    assert.ok(Number.isSafeInteger(current) && current >= previous, 'Kafka end offset regressed or disappeared');
    if (current > previous) {
      assert.equal(current, previous + 1, 'Expected exactly one replay record');
      advanced.set(partition, current);
    }
  }
  assert.equal(advanced.size, 1, 'Replay must append exactly one record to one partition');
  return advanced;
}

export async function consumedThrough(target) {
  let committed = new Map();
  try {
    await poll('notification consumer committed replay offsets', async () => {
      const output = await kafka('kafka-consumer-groups.sh', [
        '--group', 'payflow-notifications', '--describe',
      ]);
      committed = parseCommittedOffsets(output);
      return offsetsConsumed(target, committed);
    });
  } catch (cause) {
    throw new Error(`Notification offset verification failed: target=${JSON.stringify([...target])}; `
      + `committed=${JSON.stringify([...committed])}`, { cause });
  }
}

export async function produce(key, payload) {
  assert.match(key, /^[0-9a-f-]{36}$/i, 'Kafka key must be a synthetic UUID');
  assert.ok(!/[\r\n\t]/.test(payload), 'Kafka payload must be one JSON line');
  JSON.parse(payload);
  await kafka('kafka-console-producer.sh', [
    '--topic', topic, '--property', 'parse.key=true', '--property', 'key.separator=\t',
    '--producer-property', 'acks=all', '--producer-property', 'max.block.ms=10000',
    '--producer-property', 'delivery.timeout.ms=15000', '--producer-property', 'request.timeout.ms=10000',
  ], `${key}\t${payload}\n`);
}
