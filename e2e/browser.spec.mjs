import { test, expect } from '@playwright/test';
import { fixture, request, success, uuid } from './acceptance-api.mjs';

const frontend = 'http://localhost:3000';
let customer;
let transferId;

test.describe.configure({ mode: 'serial' });
test.beforeAll(async () => {
  // Fixtures also go through the deployed nginx -> gateway path, not private backend ports.
  customer = await fixture(frontend);
});

test.beforeEach(async ({ page }) => {
  // All browser tests start at home. This SPA exposes its flows through actual navigation controls.
  await page.goto('/');
  await expect(page.getByRole('heading', { name: 'Welcome back' })).toBeVisible();
});

test.afterEach(async ({ page }, info) => {
  if (info.status !== info.expectedStatus && !page.isClosed()) {
    try {
      await page.screenshot({
        path: info.outputPath('failure-masked.png'), fullPage: true, timeout: 5000,
        mask: [page.locator('input, textarea'), page.locator('.identity')],
      });
    } catch {
      // Screenshot failure must not expose raw errors or replace the original test result.
      console.warn('Masked failure screenshot could not be captured; the original test failure is retained.');
    }
  }
});

async function signIn(page, email, password) {
  await page.getByLabel('Email address', { exact: true }).fill(email);
  await page.getByLabel('Password', { exact: true }).fill(password);
  // Keyboard activation exercises the actual form, including native validation and auth.
  await page.getByRole('button', { name: 'Sign in', exact: true }).press('Enter');
  await expect(page.getByRole('heading', { name: 'Your money, in view.' })).toBeVisible();
  await expect(page.getByRole('alert')).toHaveCount(0);
}

async function noHorizontalOverflow(page) {
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
}

test('home keyboard navigation, customer balances, browser transfer, terminal status and account history', async ({ page }) => {
  await page.keyboard.press('Tab');
  await expect(page.getByRole('link', { name: 'Skip to content' })).toBeFocused();
  await page.keyboard.press('Enter');
  await expect(page.getByRole('main')).toBeVisible();
  await signIn(page, customer.email, customer.password);
  await expect(page.getByRole('navigation', { name: 'Main' })).toBeVisible();
  await expect(page.getByRole('button', { name: /Operations console/ })).toHaveCount(0);

  const accounts = page.getByRole('region', { name: 'Your accounts' });
  const source = accounts.getByRole('button', { name: /Acceptance source/ });
  const destination = accounts.getByRole('button', { name: /Acceptance destination/ });
  await expect(source).toContainText('$100.00');
  await expect(destination).toContainText('$0.00');
  await source.press('Enter');
  await expect(source).toHaveAttribute('aria-pressed', 'true');
  await expect(page.getByLabel('From account')).toHaveValue(customer.source);
  await noHorizontalOverflow(page);

  // The same real flow must remain usable at a narrow viewport.
  await page.setViewportSize({ width: 390, height: 844 });
  await noHorizontalOverflow(page);
  await page.getByLabel('From account').selectOption(customer.source);
  await page.getByLabel('Destination account ID').fill(customer.destination);
  await page.getByLabel('Amount in USD').fill('7.25');
  const submission = page.waitForResponse(response =>
    response.url() === `${frontend}/api/transfers` && response.request().method() === 'POST');
  await page.getByRole('button', { name: 'Send transfer', exact: true }).click();
  const response = await submission;
  expect(response.status()).toBe(202);
  const transfer = await response.json();
  transferId = uuid(transfer.id);
  const result = page.locator('.transfer-result'); // Actual source markup, scoped to this transfer.
  await expect(result).toContainText(transferId);
  await expect(result.getByText('COMPLETED', { exact: true })).toBeVisible({ timeout: 120000 });
  await expect(result.getByText('FAILED', { exact: true })).toHaveCount(0);
  await expect(page.getByRole('button', { name: 'Send transfer', exact: true })).toBeDisabled();
  await expect(page.getByRole('button', { name: 'Start a new transfer', exact: true })).toBeEnabled();
  await expect(source).toContainText('$92.75');
  await expect(destination).toContainText('$7.25');

  const history = page.getByRole('row').filter({ hasText: transferId });
  await expect(history).toHaveCount(1);
  await expect(history).toContainText('DEBIT');
  await expect(history).toContainText('$7.25');
  await expect(history).toContainText('$92.75');
  await destination.press('Enter');
  await expect(destination).toHaveAttribute('aria-pressed', 'true');
  await expect(history).toHaveCount(1);
  await expect(history).toContainText('CREDIT');
  await expect(history).toContainText('$7.25');
  await expect(page.getByRole('alert')).toHaveCount(0);
  await noHorizontalOverflow(page);

  // Confirm the rendered result is backed by the public deployed API, not client-only state.
  const persisted = success(await request(`/api/transfers/${transferId}`, {
    token: customer.token, origin: frontend,
  }));
  expect(persisted.status).toBe('COMPLETED');
  await page.getByRole('button', { name: 'Sign out', exact: true }).click();
  await expect(page.getByRole('heading', { name: 'Welcome back' })).toBeVisible();
});

test('administrator monitors the browser payment, filters status and reconciles through the real UI', async ({ page }) => {
  expect(transferId, 'Customer browser scenario must have created a real transfer').toBeTruthy();
  await signIn(page, process.env.ADMIN_EMAIL, process.env.ADMIN_PASSWORD);
  await page.getByRole('button', { name: /Operations console/ }).press('Enter');
  await expect(page.getByRole('heading', { name: 'Settlement control.' })).toBeVisible();
  await expect(page.getByLabel('Account UUID')).toBeVisible();
  await expect(page.getByLabel('USD amount')).toBeVisible();
  const monitoring = page.locator('section').filter({
    has: page.getByRole('heading', { name: 'Transfer monitoring', exact: true }),
  });
  const payment = monitoring.getByRole('row').filter({ hasText: transferId });
  await expect(payment).toHaveCount(1);
  await expect(payment).toContainText('COMPLETED');
  await expect(payment).toContainText('$7.25');
  await page.getByLabel('Incomplete / failed only').check();
  await expect(payment).toHaveCount(0);
  await page.getByLabel('Incomplete / failed only').uncheck();
  await expect(payment).toHaveCount(1);

  const reconciliation = page.waitForResponse(response =>
    response.url() === `${frontend}/api/admin/reconciliation` && response.request().method() === 'POST');
  await page.getByRole('button', { name: 'Run reconciliation', exact: true }).click();
  const response = await reconciliation;
  expect(response.status()).toBe(200);
  const report = await response.json();
  expect(report.status).toBe('CLEAN');
  expect(report.examined).toBeGreaterThan(0);
  expect(report.findings).toEqual([]);
  await expect(page.getByRole('status')).toContainText('Reconciliation report recorded.');
  const reports = page.locator('section').filter({
    has: page.getByRole('heading', { name: 'Reconciliation reports', exact: true }),
  });
  const latest = reports.locator('details').first();
  await expect(latest.locator('summary')).toContainText('CLEAN');
  await latest.locator('summary').press('Enter');
  await expect(latest.locator('pre')).toHaveText('[]');
  const persisted = success(await request('/api/admin/reconciliation?size=100', {
    token: customer.admin, origin: frontend,
  }));
  expect(persisted.content.some(item => item.id === report.id && item.status === 'CLEAN')).toBe(true);
  await expect(page.getByRole('alert')).toHaveCount(0);
  await noHorizontalOverflow(page);
});
