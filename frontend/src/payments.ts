export type Payment = { sourceAccountId: string; destinationAccountId: string; amount: string };
export type Intent = { key: string; payment: Payment };

export function canonicalAmount(value: string): string {
  if (!/^\d{1,15}(\.\d{1,2})?$/.test(value) || /^0+(\.0{1,2})?$/.test(value)) {
    throw new Error('Enter a positive USD amount with no more than two decimal places.');
  }
  const [whole, cents = ''] = value.split('.');
  return `${BigInt(whole)}.${cents.padEnd(2, '0')}`;
}

export function paymentIntent(payment: Payment, prior: Intent | null): Intent {
  const normalized = { ...payment, amount: canonicalAmount(payment.amount) };
  if (prior) {
    if (JSON.stringify(prior.payment) !== JSON.stringify(normalized)) {
      throw new Error('Resolve the previous payment before changing its details.');
    }
    return prior;
  }
  return { key: crypto.randomUUID(), payment: normalized };
}

export function money(value: string | number): string {
  const [whole, fraction = ''] = String(value).split('.');
  return `$${new Intl.NumberFormat('en-US').format(BigInt(whole))}.${fraction.padEnd(2, '0')}`;
}
