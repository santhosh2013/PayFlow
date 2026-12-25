import { useCallback, useEffect, useState } from 'react';
import type { FormEvent } from 'react';
import { createRoot } from 'react-dom/client';
import { canonicalAmount, money, paymentIntent } from './payments';
import type { Intent } from './payments';
import './styles.css';

type User = { id: string; email: string; roles: string[] };
type Session = { accessToken: string; user: User };
type Account = { id: string; accountNumber: string; name: string; availableBalance: string; ledgerBalance: string };
type Transfer = { id: string; status: string; amount: string; sourceAccountId: string; destinationAccountId: string; lastError?: string };
type Entry = { id: string; transferId: string; kind: string; amount: string; balanceAfter: string; createdAt: string };
type Report = { id: string; status: string; examined: number; findings: string; failure?: string; createdAt: string };
type Page<T> = { content: T[] };
const terminal = (status: string) => ['COMPLETED', 'FAILED'].includes(status);
const describeError = (error: unknown) => error instanceof Error ? error.message : 'The request could not be completed.';
class ResponseFailure extends Error {
  constructor(message: string, readonly status: number) { super(message); }
}

function App() {
  const [session, setSession] = useState<Session | null>(null);
  const [register, setRegister] = useState(false);
  const [notice, setNotice] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [accounts, setAccounts] = useState<Account[]>([]);
  const [selected, setSelected] = useState('');
  const [history, setHistory] = useState<Entry[]>([]);
  const [page, setPage] = useState(0);
  const [intent, setIntent] = useState<Intent | null>(null);
  const [tracked, setTracked] = useState<Transfer | null>(null);
  const [transfers, setTransfers] = useState<Transfer[]>([]);
  const [reports, setReports] = useState<Report[]>([]);
  const [adminPage, setAdminPage] = useState(0);
  const [failuresOnly, setFailuresOnly] = useState(false);
  const [funding, setFunding] = useState<{ account: string; amount: string; key: string } | null>(null);
  const [tab, setTab] = useState<'accounts' | 'admin'>('accounts');
  const isAdmin = session?.user.roles.includes('ADMIN');

  const api = useCallback(async <T,>(path: string, method = 'GET', body?: unknown, key?: string): Promise<T> => {
    const headers: Record<string, string> = { Accept: 'application/json' };
    if (session) headers.Authorization = `Bearer ${session.accessToken}`;
    if (body !== undefined) headers['Content-Type'] = 'application/json';
    if (key) headers['Idempotency-Key'] = key;
    const response = await fetch(`/api${path}`, {
      method, headers, body: body === undefined ? undefined : JSON.stringify(body),
      signal: AbortSignal.timeout(25000),
    });
    const text = await response.text();
    const data = text ? JSON.parse(text) : null;
    if (!response.ok) {
      if (response.status === 401 && session) setSession(null);
      throw new ResponseFailure(data?.detail ?? data?.title ?? `Request failed (${response.status})`, response.status);
    }
    return data as T;
  }, [session]);

  const refresh = useCallback(async () => {
    const result = await api<Page<Account>>('/accounts?size=100');
    setAccounts(result.content);
    setSelected(current => current || result.content[0]?.id || '');
  }, [api]);
  const refreshAdmin = useCallback(async () => {
    const [payments, reconciliation] = await Promise.all([
      api<Page<Transfer>>(`/admin/transfers?page=${adminPage}&size=20`),
      api<Page<Report>>(`/admin/reconciliation?page=${adminPage}&size=20`),
    ]);
    setTransfers(payments.content); setReports(reconciliation.content);
  }, [api, adminPage]);

  useEffect(() => {
    if (session) void refresh().catch(e => setError(describeError(e)));
    else { setAccounts([]); setHistory([]); setTracked(null); setSelected(''); setIntent(null); setFunding(null); setTab('accounts'); }
  }, [session, refresh]);
  useEffect(() => {
    if (!session || !selected) return;
    let active = true;
    void api<Page<Entry>>(`/accounts/${selected}/transactions?page=${page}&size=10`)
      .then(result => { if (active) setHistory(result.content); })
      .catch(e => { if (active) setError(describeError(e)); });
    return () => { active = false; };
  }, [api, selected, page, session, tracked?.status]);
  useEffect(() => {
    if (session && isAdmin && tab === 'admin') void refreshAdmin().catch(e => setError(describeError(e)));
  }, [session, isAdmin, tab, refreshAdmin]);
  useEffect(() => {
    if (!tracked || terminal(tracked.status)) return;
    let active = true;
    let timer: ReturnType<typeof setTimeout>;
    let attempts = 0;
    const poll = async () => {
      try {
        const next = await api<Transfer>(`/transfers/${tracked.id}`);
        if (!active) return;
        setTracked(next);
        if (terminal(next.status)) { await refresh(); return; }
        if (++attempts < 90) timer = setTimeout(() => void poll(), 2000);
        else setNotice('This transfer is still processing. Use Refresh status; do not submit a replacement payment.');
      } catch (e) { if (active) setError(`${describeError(e)} Your transfer may still be processing.`); }
    };
    timer = setTimeout(() => void poll(), 1000);
    return () => { active = false; clearTimeout(timer); };
  }, [tracked?.id, api, refresh]);

  async function action(work: () => Promise<void>) {
    setBusy(true); setError(''); setNotice('');
    try { await work(); } catch (e) { setError(describeError(e)); } finally { setBusy(false); }
  }
  function login(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const data = new FormData(event.currentTarget);
    void action(async () => {
      const credentials = { email: String(data.get('email')), password: String(data.get('password')) };
      if (register) await api('/auth/register', 'POST', credentials);
      setSession(await api<Session>('/auth/login', 'POST', credentials));
    });
  }
  function send(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const data = new FormData(event.currentTarget);
    void action(async () => {
      const next = intent ?? paymentIntent({
        sourceAccountId: String(data.get('source')),
        destinationAccountId: String(data.get('destination')).trim(),
        amount: String(data.get('amount')),
      }, null);
      setIntent(next);
      try { setTracked(await api<Transfer>('/transfers', 'POST', next.payment, next.key)); }
      catch (failure) {
        if (failure instanceof ResponseFailure && [400, 403, 404, 422].includes(failure.status)) setIntent(null);
        throw failure;
      }
      setNotice('Transfer accepted. Settlement is confirmed only when the status is COMPLETED.');
    });
  }
  const chosen = accounts.find(account => account.id === selected);

  return <div className="app">
    <a className="skip" href="#main">Skip to content</a>
    <header className="topbar">
      <a className="brand" href="/" aria-label="PayFlow home"><span className="mark">P<span>↗</span></span>payflow<span className="brand-dot">.</span></a>
      <span className="environment"><span className="dot" /> SIMULATION / USD</span>
      {session && <button className="quiet light" onClick={() => { setSession(null); setError(''); setNotice(''); }}>Sign out</button>}
    </header>
    {import.meta.env.MODE === 'local-demo' && <div className="alert notice" role="status">
      <strong>Docker-free local demo.</strong> Financial data is stored in PostgreSQL.
      {' '}Kafka notifications are queued; the Redis gateway and its rate limiting are not running.
    </div>}
    {!session ? <main id="main" className="welcome">
      <section className="intro"><p className="eyebrow">EVERY TRANSFER. ACCOUNTED FOR.</p>
        <h1>Move money.<br /><em>Keep certainty.</em></h1>
        <p className="lead">A transparent workspace for simulated payments, account balances, and reliable settlement.</p>
        <div className="assurances"><div><strong>01</strong><span>Track every transaction</span></div><div><strong>02</strong><span>Retry without paying twice</span></div><div><strong>03</strong><span>Reconcile with confidence</span></div></div>
        <p className="fine">Demonstration platform. No real funds, bank connections, or financial services.</p>
      </section>
      <section className="auth-card"><p className="eyebrow">YOUR WORKSPACE</p><h2>{register ? 'Start with PayFlow' : 'Welcome back'}</h2>
        <p className="muted">{register ? 'Create a customer identity. Your accounts start at zero.' : 'Sign in to review your accounts and payments.'}</p>
        {error && <div className="alert error" role="alert">{error}</div>}
        <form onSubmit={login}><label>Email address<input name="email" type="email" autoComplete="username" required maxLength={254} /></label>
          <label>Password<input name="password" type="password" autoComplete={register ? 'new-password' : 'current-password'} required minLength={12} maxLength={72} /></label>
          <p className="fine">Use 12–72 UTF-8 bytes. Sessions expire after 15 minutes.</p>
          <button className="primary full" disabled={busy}>{busy ? 'Please wait…' : register ? 'Create account' : 'Sign in'} <span aria-hidden="true">↗</span></button>
        </form>
        <button className="text-button" onClick={() => { setRegister(!register); setError(''); }}>{register ? 'Already registered? Sign in' : 'New here? Create an account'}</button>
      </section>
    </main> : <div className="workspace">
      <aside className="sidebar"><p className="eyebrow">WORKSPACE</p>
        <nav aria-label="Main"><button aria-current={tab === 'accounts' ? 'page' : undefined} onClick={() => setTab('accounts')}>Accounts & payments <span>↗</span></button>
          {isAdmin && <button aria-current={tab === 'admin' ? 'page' : undefined} onClick={() => setTab('admin')}>Operations console <span>↗</span></button>}</nav>
        <div className="identity"><span className="avatar">{session.user.email[0].toUpperCase()}</span><strong>{isAdmin ? 'Administrator' : 'Customer'}</strong><span>{session.user.email}</span></div>
      </aside>
      <main id="main" className="content">
        <div className="page-heading"><div><p className="eyebrow">PAYFLOW / {tab === 'accounts' ? 'OVERVIEW' : 'OPERATIONS'}</p><h1>{tab === 'accounts' ? 'Your money, in view.' : 'Settlement control.'}</h1></div>
          <button className="secondary" disabled={busy} onClick={() => void action(tab === 'admin' ? refreshAdmin : refresh)}>Refresh <span aria-hidden="true">↻</span></button></div>
        {error && <div className="alert error" role="alert">{error}</div>}
        {notice && <div className="alert notice" role="status">{notice}</div>}
        {tab === 'accounts' ? <>
          <section className="account-grid" aria-label="Your accounts">{accounts.map(account => <button key={account.id} className={`balance-card ${selected === account.id ? 'selected' : ''}`}
            onClick={() => { setSelected(account.id); setPage(0); }} aria-pressed={selected === account.id}>
            <span className="card-top">{account.name}<span>USD</span></span><strong>{money(account.availableBalance)}</strong>
            <span className="balance-caption">Available balance</span><span className="account-number">{account.accountNumber}</span></button>)}
            <form className="new-account" onSubmit={event => { event.preventDefault(); const form = event.currentTarget; const name = String(new FormData(form).get('name')); void action(async () => { await api('/accounts', 'POST', { name }); form.reset(); await refresh(); }); }}>
              <span className="plus" aria-hidden="true">+</span><h2>Another account</h2><label className="sr-only" htmlFor="account-name">New account name</label>
              <input id="account-name" name="name" placeholder="Account name" required maxLength={80} /><button className="secondary" disabled={busy}>Open zero-balance account</button></form>
          </section>
          {chosen && <div className="account-meta"><span>Selected account ID <code>{chosen.id}</code></span><span>Ledger balance <strong>{money(chosen.ledgerBalance)}</strong></span></div>}
          <div className="two-column"><section className="panel"><div className="section-heading"><h2>Make a transfer</h2><span className="pill">USD ONLY</span></div>
            <form onSubmit={send}><fieldset disabled={busy || intent !== null}><label>From account<select name="source" required defaultValue={selected} key={selected}><option value="">Choose an account</option>{accounts.map(account => <option key={account.id} value={account.id}>{account.name} · {money(account.availableBalance)}</option>)}</select></label>
              <label>Destination account ID<input name="destination" required placeholder="Recipient account UUID" /></label>
              <label>Amount in USD<input name="amount" required inputMode="decimal" placeholder="0.00" /></label></fieldset>
              <button className="primary full" disabled={busy || accounts.length === 0 || (tracked !== null && !terminal(tracked.status)) || tracked?.status === 'COMPLETED'}>{intent && !tracked ? 'Retry the same transfer' : 'Send transfer'} <span aria-hidden="true">↗</span></button>
            </form>
            {intent && <div className="transfer-result"><p className="fine">Request key <code>{intent.key}</code></p>
              {tracked ? <><Status value={tracked.status} /><p>Transfer <code>{tracked.id}</code></p>{tracked.lastError && <p>{tracked.lastError}</p>}
                <button className="text-button" disabled={busy} onClick={() => void action(async () => { setTracked(await api<Transfer>(`/transfers/${tracked.id}`)); await refresh(); })}>Refresh status</button></> : <p role="status">Outcome not confirmed. Retry with the same key; your payment may already exist.</p>}
              {tracked && terminal(tracked.status) && <button className="secondary" onClick={() => { setIntent(null); setTracked(null); setNotice(''); }}>Start a new transfer</button>}
              {!tracked && <button className="text-button" onClick={() => { if (window.confirm('A previous transfer may still exist. Only discard this key after verifying no payment was created. Continue?')) { setIntent(null); setNotice('Previous request key discarded. Verify history before sending another payment.'); } }}>Discard unresolved request</button>}
            </div>}
            <p className="fine">Payments are processed asynchronously. Do not create a replacement while the outcome is uncertain.</p>
          </section><section className="panel"><div className="section-heading"><h2>Account activity</h2><span className="muted">Page {page + 1}</span></div>
            <div className="table-scroll"><table><thead><tr><th>Operation</th><th>Amount</th><th>Balance after</th></tr></thead><tbody>{history.map(entry => <tr key={entry.id}><td><strong>{entry.kind}</strong><small>{new Date(entry.createdAt).toLocaleString()}</small><code className="tiny">{entry.transferId}</code></td><td>{money(entry.amount)}</td><td>{money(entry.balanceAfter)}</td></tr>)}</tbody></table></div>
            {!history.length && <Empty text="No activity on this page. Fund this account through the administrator demo flow to get started." />}
            <Pagination page={page} onPage={setPage} hasNext={history.length === 10} />
          </section></div>
        </> : <>
          <div className="two-column"><section className="panel"><h2>Simulated funding</h2><p className="muted">Administrator-only demo funding. This does not connect to a bank.</p>
            <form onSubmit={event => { event.preventDefault(); const data = new FormData(event.currentTarget); void action(async () => {
              const next = funding ?? { account: String(data.get('account')).trim(), amount: canonicalAmount(String(data.get('amount'))), key: crypto.randomUUID() };
              setFunding(next);
              try { await api(`/admin/accounts/${next.account}/fund`, 'POST', { amount: next.amount }, next.key); }
              catch (failure) {
                if (failure instanceof ResponseFailure && [400, 403, 404, 409, 422].includes(failure.status)) setFunding(null);
                throw failure;
              }
              setFunding(null); setNotice('Simulated funds added.');
            }); }}>
              <fieldset disabled={busy || funding !== null}><label>Account UUID<input name="account" required /></label><label>USD amount<input name="amount" inputMode="decimal" required /></label></fieldset><button className="primary" disabled={busy}>{funding ? 'Retry the same funding request' : 'Add simulated funds'}</button></form>
            {funding && <p className="fine">Funding outcome uncertain. Retrying preserves its request key.</p>}
          </section><section className="panel accent"><p className="eyebrow">RECONCILIATION</p><h2>Trust, with a paper trail.</h2><p>Recover incomplete sagas and compare completed transfers with their immutable ledger entries. Downstream failures are recorded, never reported as clean.</p>
            <button className="primary" disabled={busy} onClick={() => void action(async () => { await api('/admin/reconciliation', 'POST'); await refreshAdmin(); setNotice('Reconciliation report recorded.'); })}>Run reconciliation <span aria-hidden="true">↗</span></button></section></div>
          <section className="panel"><div className="section-heading"><h2>Transfer monitoring</h2><label className="inline-label"><input type="checkbox" checked={failuresOnly} onChange={e => setFailuresOnly(e.target.checked)} /> Incomplete / failed only</label></div>
            <div className="table-scroll"><table><thead><tr><th>Transfer</th><th>Amount</th><th>Status</th><th>Last issue</th></tr></thead><tbody>{transfers.filter(t => !failuresOnly || t.status !== 'COMPLETED').map(t => <tr key={t.id}><td><code>{t.id}</code></td><td>{money(t.amount)}</td><td><Status value={t.status} /></td><td>{t.lastError ?? '—'}</td></tr>)}</tbody></table></div>
            {!transfers.length && <Empty text="No transfers on this page." />}
            <Pagination page={adminPage} onPage={setAdminPage} hasNext={transfers.length === 20 || reports.length === 20} />
          </section><section className="panel"><h2>Reconciliation reports</h2>{reports.map(report => <details key={report.id}><summary><Status value={report.status} /> {new Date(report.createdAt).toLocaleString()} · {report.examined} examined</summary><p>{report.failure}</p><pre>{report.findings}</pre></details>)}
            {!reports.length && <Empty text="No reconciliation reports yet." />}</section>
        </>}
        <footer>PayFlow · Distributed payment simulation <span>Exact amounts. Explicit outcomes.</span></footer>
      </main>
    </div>}
  </div>;
}
function Status({ value }: { value: string }) { return <span className={`status ${['COMPLETED', 'CLEAN'].includes(value) ? 'success' : value === 'FAILED' ? 'failure' : 'pending'}`}>{value}</span>; }
function Empty({ text }: { text: string }) { return <p className="empty">{text}</p>; }
function Pagination({ page, onPage, hasNext }: { page: number; onPage: (value: number) => void; hasNext: boolean }) {
  return <div className="pagination"><button className="quiet" disabled={page === 0} onClick={() => onPage(page - 1)}>← Previous</button><span>Page {page + 1}</span><button className="quiet" disabled={!hasNext} onClick={() => onPage(page + 1)}>Next →</button></div>;
}

createRoot(document.getElementById('root')!).render(<App />);
