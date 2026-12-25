import { expect, it } from 'vitest';
import { proxyForMode } from '../vite.config';

it('retains gateway routing outside the explicitly selected local demo', () => {
  expect(proxyForMode('production')['/api'].target).toBe('http://localhost:8080');
  expect(proxyForMode('development')['/api'].target).toBe('http://localhost:8080');
});

it('routes local public APIs to their owners without exposing internal paths', () => {
  const proxy = proxyForMode('local-demo');
  expect(proxy['/api/auth'].target).toBe('http://127.0.0.1:8081');
  expect(proxy['/api/admin/accounts'].target).toBe('http://127.0.0.1:8082');
  expect(proxy['/api/admin/reconciliation'].target).toBe('http://127.0.0.1:8086');
  expect(proxy['/api/transfers'].target).toBe('http://127.0.0.1:8083');
  expect(proxy['/internal']).toBeUndefined();
});
