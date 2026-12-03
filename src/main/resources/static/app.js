/* Alpine component for the T-Pay Ledger UI. No build step. */
function app() {
  const rub = new Intl.NumberFormat('ru-RU', { style: 'currency', currency: 'RUB' });
  const store = {
    get(k) { try { return localStorage.getItem(k); } catch (e) { return null; } },
    set(k, v) { try { localStorage.setItem(k, v); } catch (e) { /* storage unavailable */ } },
    del(k) { try { localStorage.removeItem(k); } catch (e) { /* ignore */ } }
  };
  const uuid = () => (crypto.randomUUID ? crypto.randomUUID()
    : 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, c => {
        const r = Math.random() * 16 | 0; return (c === 'x' ? r : (r & 0x3 | 0x8)).toString(16);
      }));

  return {
    token: null,
    session: null,
    account: null,
    recipients: [],
    busy: false,
    authMode: 'login',
    authError: '',
    form: { username: '', password: '', displayName: '' },
    transfer: { to: '', manual: '', amount: '', description: '' },
    payment: { category: 'SUPERMARKETS', amount: '' },
    feed: { items: [], page: 0, size: 12, total: 0 },
    last: null,        // last money-moving request: { path, body, key, response }
    retryInfo: null,
    toasts: [],
    timer: null,
    demoUsers: [
      { name: 'Alex', hint: '50,000 RUB · a regular customer' },
      { name: 'Maria', hint: '10,000 RUB · send Alex a transfer' },
      { name: 'Merchant', hint: 'owns the TECH merchant account' }
    ],
    categories: [
      { id: 'SUPERMARKETS', label: 'Supermarkets', cashback: '5%' },
      { id: 'TAXI', label: 'Taxi', cashback: '5%' },
      { id: 'TECH', label: 'Tech', cashback: '1%' },
      { id: 'CAFES', label: 'Cafes', cashback: '1%' }
    ],

    // ------------------------------------------------------------ lifecycle
    async init() {
      this.token = store.get('tpay.token');
      const saved = store.get('tpay.session');
      if (this.token && saved) {
        try { this.session = JSON.parse(saved); await this.bootstrap(); } catch (e) { this.logout(); }
      }
    },

    async bootstrap() {
      await this.loadAccount();
      if (!this.account) return;
      const r = await this.api('/api/v1/accounts/recipients');
      if (r.ok) this.recipients = r.data;
      await this.loadFeed();
      clearInterval(this.timer);
      this.timer = setInterval(() => { if (!document.hidden) this.refresh(); }, 2000);
    },

    async refresh() {
      if (!this.session) return;
      await Promise.all([this.loadAccount(), this.loadFeed()]);
    },

    // ------------------------------------------------------------ http
    async api(path, { method = 'GET', body, key } = {}) {
      const headers = { 'Content-Type': 'application/json' };
      if (this.token) headers['Authorization'] = 'Bearer ' + this.token;
      if (key) headers['Idempotency-Key'] = key;
      let res;
      try {
        res = await fetch(path, { method, headers, body: body ? JSON.stringify(body) : undefined });
      } catch (e) {
        return { ok: false, status: 0, data: { message: 'Network error' }, replayed: null };
      }
      const text = await res.text();
      let data = null;
      try { data = text ? JSON.parse(text) : null; } catch (e) { data = { message: text }; }
      if (res.status === 401 && this.session) { this.logout(); this.toast('Session expired, please sign in again', 'warn'); }
      return { ok: res.ok, status: res.status, data, replayed: res.headers.get('Idempotent-Replayed') };
    },

    // ------------------------------------------------------------ auth
    async demoLogin(name) {
      this.busy = true;
      const r = await this.api('/api/v1/auth/demo-login', { method: 'POST', body: { username: name } });
      this.busy = false;
      if (!r.ok) return this.toast(r.data?.message || 'Demo login failed', 'error');
      await this.startSession(r.data);
    },

    async submitAuth() {
      this.authError = '';
      this.busy = true;
      const path = this.authMode === 'login' ? '/api/v1/auth/login' : '/api/v1/auth/register';
      const body = this.authMode === 'login'
        ? { username: this.form.username, password: this.form.password }
        : { ...this.form };
      const r = await this.api(path, { method: 'POST', body });
      this.busy = false;
      if (!r.ok) {
        const fields = r.data?.fields ? Object.values(r.data.fields).join(', ') : '';
        this.authError = fields || r.data?.message || 'Request failed';
        return;
      }
      this.form.password = '';
      await this.startSession(r.data);
    },

    async startSession(auth) {
      this.token = auth.token;
      this.session = { username: auth.username, displayName: auth.displayName, accountId: auth.accountId };
      store.set('tpay.token', this.token);
      store.set('tpay.session', JSON.stringify(this.session));
      this.last = null; this.retryInfo = null; this.feed = { items: [], page: 0, size: 12, total: 0 };
      await this.bootstrap();
    },

    logout() {
      clearInterval(this.timer);
      this.token = null; this.session = null; this.account = null; this.recipients = [];
      this.last = null; this.retryInfo = null;
      store.del('tpay.token'); store.del('tpay.session');
    },

    // ------------------------------------------------------------ data
    async loadAccount() {
      const r = await this.api('/api/v1/accounts/me');
      if (r.ok) this.account = r.data;
    },

    async loadFeed() {
      if (!this.session) return;
      const r = await this.api(`/api/v1/accounts/${this.session.accountId}/transactions?page=${this.feed.page}&size=${this.feed.size}`);
      if (r.ok) this.feed = r.data;
    },

    async goPage(p) { this.feed.page = Math.max(0, p); await this.loadFeed(); },

    // ------------------------------------------------------------ money movement
    async mutate(path, body, okText) {
      const key = uuid();
      this.busy = true;
      const r = await this.api(path, { method: 'POST', body, key });
      this.busy = false;
      if (r.ok) {
        this.last = { path, body, key, response: r.data };
        this.retryInfo = null;
        this.toast(okText, 'ok');
      } else {
        this.toast(this.errorText(r), r.status === 423 ? 'warn' : 'error');
      }
      await this.refresh();
      return r;
    },

    topUp() { return this.mutate('/api/v1/accounts/top-up', { amount: 5000 }, 'Topped up 5,000 RUB'); },

    async sendTransfer() {
      const to = (this.transfer.manual || this.transfer.to || '').trim();
      if (!to) return this.toast('Choose a recipient or paste an account number', 'warn');
      const r = await this.mutate('/api/v1/transfers',
        { toAccountNumber: to, amount: Number(this.transfer.amount), description: this.transfer.description || null },
        'Transfer sent');
      if (r.ok) { this.transfer.amount = ''; this.transfer.description = ''; }
    },

    async sendPayment() {
      const r = await this.mutate('/api/v1/payments',
        { category: this.payment.category, amount: Number(this.payment.amount) },
        'Payment accepted — cashback is on its way');
      if (r.ok) this.payment.amount = '';
    },

    /** Re-sends the exact same request with the same Idempotency-Key: the server must replay, not re-execute. */
    async retryLast() {
      if (!this.last) return;
      const before = this.account ? Number(this.account.balance) : null;
      this.busy = true;
      const r = await this.api(this.last.path, { method: 'POST', body: this.last.body, key: this.last.key });
      this.busy = false;
      await this.refresh();
      const after = this.account ? Number(this.account.balance) : null;
      const sameTx = r.ok && r.data && this.last.response && r.data.id === this.last.response.id;
      const replayed = r.replayed === 'true';
      if (r.ok && replayed && sameTx) {
        this.retryInfo = {
          good: true,
          title: `HTTP ${r.status} · Idempotent-Replayed: true`,
          detail: `Same transaction ${r.data.id.slice(0, 8)}… returned from Redis. Balance unchanged (${this.money(before)} → ${this.money(after)}). No second debit.`
        };
      } else if (r.ok) {
        this.retryInfo = { good: false, title: `HTTP ${r.status}`, detail: 'Response was not marked as a replay — check the server.' };
      } else {
        this.retryInfo = { good: false, title: `HTTP ${r.status}`, detail: this.errorText(r) };
      }
    },

    /** Seven quick 1 RUB transfers: the 6th crosses "more than 5 in 60 s", Kafka consumer flags + blocks the sender. */
    async fraudBurst() {
      const to = (this.transfer.manual || this.transfer.to || '').trim();
      this.busy = true;
      let sent = 0, blocked = false;
      for (let i = 0; i < 7; i++) {
        const r = await this.api('/api/v1/transfers', {
          method: 'POST', key: uuid(),
          body: { toAccountNumber: to, amount: 1, description: `burst ${i + 1}/7` }
        });
        if (r.ok) sent++;
        else { blocked = r.status === 423; if (!blocked) this.toast(this.errorText(r), 'error'); break; }
      }
      this.busy = false;
      this.toast(blocked ? `Blocked after ${sent} transfers by the anti-fraud rule`
                         : `${sent} transfers sent — watch the feed for a FRAUD_ALERT`, blocked ? 'warn' : 'ok');
      await this.refresh();
    },

    // ------------------------------------------------------------ view helpers
    money(v) { return v == null ? '' : rub.format(Number(v)); },

    formatNumber(n) { return n ? String(n).replace(/(.{4})/g, '$1 ').trim() : ''; },

    when(iso) { return iso ? new Date(iso).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', second: '2-digit' }) : ''; },

    typeClass(t) {
      return {
        TRANSFER: 'bg-sky-500/20 text-sky-300',
        PAYMENT: 'bg-violet-500/20 text-violet-300',
        TOP_UP: 'bg-emerald-500/20 text-emerald-300',
        CASHBACK: 'bg-brand text-ink',
        FRAUD_ALERT: 'bg-red-500/25 text-red-300'
      }[t] || 'bg-neutral-700 text-neutral-200';
    },

    errorText(r) {
      if (r.data?.fields) return Object.entries(r.data.fields).map(([k, v]) => `${k}: ${v}`).join('; ');
      return r.data?.message || `Request failed (${r.status})`;
    },

    async copy(text) {
      if (!text) return;
      try { await navigator.clipboard.writeText(text); this.toast('Account number copied', 'ok'); } catch (e) { /* clipboard blocked */ }
    },

    toast(text, kind = 'ok') {
      const t = { id: uuid(), text, kind };
      this.toasts.push(t);
      setTimeout(() => { this.toasts = this.toasts.filter(x => x.id !== t.id); }, 4500);
    }
  };
}
