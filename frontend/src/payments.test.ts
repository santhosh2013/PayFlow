import { describe, expect, it } from 'vitest';
import { canonicalAmount, money, paymentIntent } from './payments';

describe('payment submission identity', () => {
  const payment = { sourceAccountId: 'source', destinationAccountId: 'destination', amount: '1' };
  it('normalizes decimals exactly, without floating point arithmetic', () => {
    expect(canonicalAmount('0001.2')).toBe('1.20');
    expect(canonicalAmount('999999999999999.99')).toBe('999999999999999.99');
    expect(money('999999999999999.99')).toBe('$999,999,999,999,999.99');
  });
  it('rejects zero, negative, exponent, excessive precision and oversized amounts', () => {
    for (const value of ['0', '-1', '1e2', '0.001', '1000000000000000', 'NaN']) {
      expect(() => canonicalAmount(value)).toThrow();
    }
  });
  it('reuses the same key for uncertain retries and rejects changed payloads', () => {
    const first = paymentIntent(payment, null);
    expect(paymentIntent(payment, first)).toBe(first);
    expect(() => paymentIntent({ ...payment, amount: '2' }, first)).toThrow();
    expect(paymentIntent(payment, null).key).not.toBe(first.key);
  });
});
