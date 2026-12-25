import assert from 'node:assert/strict';
import { defineConfig } from '@playwright/test';
import { fileURLToPath } from 'node:url';
import { localOrigin } from './acceptance-api.mjs';

assert.equal(process.env.CI, 'true', 'Browser acceptance is hosted-CI-only');
assert.equal(process.env.PAYFLOW_COMPOSE_ACCEPTANCE, 'true', 'Disposable-stack opt-in is required');
assert.match(process.env.COMPOSE_PROJECT_NAME ?? '', /^payflow-ci-[0-9]+-[0-9]+$/);
assert.ok(process.env.ADMIN_EMAIL && process.env.ADMIN_PASSWORD, 'Load the generated ephemeral .env');

export default defineConfig({
  testDir: fileURLToPath(new URL('.', import.meta.url)),
  testMatch: 'browser.spec.mjs',
  fullyParallel: false,
  workers: 1,
  retries: 0,
  forbidOnly: true,
  timeout: 180000,
  globalTimeout: 600000,
  expect: { timeout: 20000 },
  outputDir: fileURLToPath(new URL('./test-results/browser', import.meta.url)),
  reporter: [[fileURLToPath(new URL('./safe-reporter.mjs', import.meta.url))]],
  // Upload only the safe summary and masked screenshots, never automatic error-context files.
  captureGitInfo: { commit: false, diff: false },
  use: {
    browserName: 'chromium',
    headless: true,
    baseURL: localOrigin(process.env.PAYFLOW_FRONTEND_URL ?? 'http://localhost:3000', 3000),
    viewport: { width: 1440, height: 1000 },
    trace: 'off',
    video: 'off',
    screenshot: 'off', // Only explicitly masked failure screenshots in afterEach.
    storageState: undefined,
    serviceWorkers: 'block',
    actionTimeout: 15000,
    navigationTimeout: 30000,
  },
});
