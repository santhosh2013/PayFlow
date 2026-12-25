import { mkdir, writeFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';

// Deliberately do not serialize errors, steps, stdout/stderr, requests, DOM, attachments or config:
// Playwright's raw error/step text may contain values used by fill(), including passwords.
export default class SafeReporter {
  results = [];
  infrastructureErrors = 0;
  onTestEnd(test, result) {
    this.results.push({
      title: test.title, status: result.status, durationMs: result.duration,
      retry: result.retry,
      failed: result.status !== 'passed',
    });
    console.log(`[browser] ${result.status}: ${test.title}`);
  }
  onError() {
    this.infrastructureErrors++;
    console.error('[browser] Infrastructure or collection error; raw details suppressed to protect credentials.');
  }
  async onEnd(result) {
    const directory = fileURLToPath(new URL('./test-results', import.meta.url));
    await mkdir(directory, { recursive: true });
    const counts = { passed: 0, failed: 0, skipped: 0 };
    for (const test of this.results) {
      if (test.status === 'passed') counts.passed++;
      else if (test.status === 'skipped') counts.skipped++;
      else counts.failed++;
    }
    await writeFile(`${directory}/browser-summary.json`, JSON.stringify({
      status: result.status, counts, infrastructureErrors: this.infrastructureErrors,
      tests: this.results,
      note: 'This summary omits credentials and raw diagnostics. Only this summary and masked screenshots are uploaded.',
    }, null, 2));
    console.log(`[browser] ${result.status}; ${counts.passed} passed, ${counts.failed} failed, ${counts.skipped} skipped`);
  }
  printsToStdio() { return true; }
}
