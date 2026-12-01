'use strict';
// The Windows version of the Android app's background parts: market hours, price checks and alerts,
// fund log, Google Sheet (Realised), news, backup and restore.
const store = require('./store');
const fetcher = require('./fetcher');

const IST_OFFSET = 330 * 60 * 1000;
const DAY = 86400000;

// ---------------- time in IST ----------------
function ist(ms) {               // fields of the IST wall clock
  const d = new Date(ms + IST_OFFSET);
  return { y: d.getUTCFullYear(), mo: d.getUTCMonth(), d: d.getUTCDate(), h: d.getUTCHours(), mi: d.getUTCMinutes(), wd: d.getUTCDay() };
}
const istMs = (y, mo, d, h, mi) => Date.UTC(y, mo, d, h, mi) - IST_OFFSET;
const pad = (n) => String(n).padStart(2, '0');
function today(ms = Date.now()) { const z = ist(ms); return z.y + '-' + pad(z.mo + 1) + '-' + pad(z.d); }
function hm(ms) { const z = ist(ms); const h = z.h % 12 || 12; return h + ':' + pad(z.mi) + ' ' + (z.h < 12 ? 'AM' : 'PM'); }

const Market = {
  OPEN: 9 * 60 + 12, CLOSE: 15 * 60 + 30,
  isOpen(ms) { const z = ist(ms); if (z.wd === 0 || z.wd === 6) return false; const m = z.h * 60 + z.mi; return m >= this.OPEN && m <= this.CLOSE; },
  nextOpen(ms) {
    const z = ist(ms);
    let t = istMs(z.y, z.mo, z.d, 9, 12);
    if (t <= ms) t += DAY;
    while ([0, 6].includes(ist(t).wd)) t += DAY;
    return t;
  },
};

// ---------------- notifications (set by main.js) ----------------
let notify = () => {};
let emit = () => {};
function setHooks(h) { notify = h.notify; emit = h.emit; }

const rupees = (v) => '₹' + Number(v).toLocaleString('en-IN', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
const fmtQty = (q) => (q === Math.round(q) ? String(q) : String(q));
function acctName(id) {
  const a = (store.settings().accounts || []);
  const f = a.find((x) => x.id === id) || a[0];
  return f ? f.name || '' : '';
}
const Notifier = {
  alertHit(slot, q, alert, count) {
    const below = (q.price - alert) / alert * 100;
    notify({ title: '🔔 BUY ALERT — ' + q.sym + ' · price dropped to your level',
      body: 'Now ' + rupees(q.price) + ', at or below your buy alert ' + rupees(alert) + ' (' + below.toFixed(2) + '%).' + (count > 1 ? ' Reminder #' + count + '.' : ''),
      tab: 'alerts', slot });
  },
  alertNear(slot, q, alert) {
    const above = (q.price - alert) / alert * 100;
    notify({ title: '⏳ NEAR BUY ALERT — ' + q.sym + ' · ' + above.toFixed(1) + '% away',
      body: 'Now ' + rupees(q.price) + ', just ' + above.toFixed(1) + '% above your buy alert ' + rupees(alert) + '.', tab: 'alerts', slot });
  },
  targetHit(i, q, target, count) {
    const h = store.holdings()[i] || {};
    const buy = Number(h.buy) || 0, qty = Number(h.qty) || 0;
    let text = 'Now ' + rupees(q.price) + ', at or above your target ' + rupees(target) + '.';
    if (buy > 0 && qty > 0) {
      const pl = (q.price - buy) * qty;
      text += ' ' + fmtQty(qty) + ' × ' + rupees(buy) + ' → profit ' + (pl >= 0 ? '+' : '−') + rupees(Math.abs(pl)) + '.';
    }
    const ac = acctName(h.acct || '');
    if (ac) text += ' Account: ' + ac + '.';
    if (count > 1) text += ' Reminder #' + count + '.';
    notify({ title: '🎯 TARGET HIT — ' + q.sym + ' · time to sell', body: text, tab: 'my' });
  },
  test() { notify({ title: 'Wealthora test alert', body: 'Alerts will appear like this on your PC.', tab: 'settings' }); },
  backupReminder(last) {
    const when = last > 0 ? 'Your last backup was ' + Math.round((Date.now() - last) / DAY) + ' days ago.' : "You haven't backed up yet.";
    notify({ title: 'Time to back up Wealthora', body: when + ' Click to save a fresh copy.', tab: 'settings' });
  },
};

// ---------------- fund log (Account › Fund growth) ----------------
function isFno(h) { const f = h.fno; if (typeof f === 'boolean') return f; if (typeof f === 'number') return f === 1; return f != null && String(f).toLowerCase().startsWith('y'); }
function recordFund() {
  const st = store.settings();
  let accs = st.accounts;
  if (!Array.isArray(accs) || !accs.length) accs = [{ id: 'a1', name: 'My account' }];
  const first = accs[0].id || 'a1';
  const per = {}; accs.forEach((a) => { per[a.id] = 0; });
  let any = false;
  const bal = st.balances || {};
  for (const id of Object.keys(bal)) { if (!(id in per) || !bal[id]) continue; per[id] += Number(bal[id].v) || 0; any = true; }
  const q = store.quotes();
  for (const h of store.holdings()) {
    const qty = Number(h.qty) || 0;
    if (!h.sym || !(qty > 0) || isFno(h)) continue;
    const id = h.acct in per ? h.acct : first;
    const qt = q[h.sym];
    const p = qt && qt.price > 0 ? qt.price : Number(h.buy) || 0;
    per[id] += p * qty; any = true;
  }
  if (!any) return;
  let total = 0; const a = {};
  for (const id of Object.keys(per)) { const v = Math.round(per[id] * 100) / 100; a[id] = v; total += v; }
  store.putFundPoint(today(), { t: Date.now(), total: Math.round(total * 100) / 100, a });
}

// ---------------- price check + alerts ----------------
let checking = null;
function hist(sym, q, alert, t, kind, n) { return { sym, price: q.price, alert, t, kind, n, src: q.src }; }
async function check(evaluate) {
  if (checking) return checking;
  checking = (async () => {
    const slots = store.slots(), holds = store.holdings();
    const syms = new Set();
    slots.forEach((s) => { const v = (s.sym || '').trim(); if (v) syms.add(v); });
    holds.forEach((h) => { const v = (h.sym || '').trim(); if (v) syms.add(v); });
    syms.add('NIFTY'); syms.add('BANKNIFTY');
    const r = { asked: syms.size, got: 0, error: '' };
    const got = await fetcher.fetchAll([...syms]);
    r.got = Object.keys(got).length; r.error = fetcher.lastError;
    const now = Date.now();
    const quotes = store.quotes(); const sources = [];
    for (const q of Object.values(got)) {
      quotes[q.sym] = { price: q.price, chg: q.chg, pchg: q.pchg, hasChg: q.hasChange, name: q.name, src: q.src, t: now };
      if (!sources.includes(q.src)) sources.push(q.src);
    }
    store.saveQuotes(quotes);
    recordFund();
    store.saveLastFetch({ t: now, asked: r.asked, got: r.got, src: sources.length ? sources.join(' + ') : '—', err: r.got < r.asked ? r.error : '' });
    if (evaluate) { evalAlerts(slots, got, now); evalTargets(holds, got, now); }
    emit('updated', '');
    return r;
  })();
  try { return await checking; } finally { checking = null; }
}
function evalAlerts(slots, got, now) {
  const s = store.settings();
  const repeatMs = Math.max(1, Number(s.repeatMin) || 5) * 60000;
  const nearWarn = s.nearWarn !== false, nearPct = Number(s.nearPct) || 2;
  const state = store.alertState();
  slots.forEach((sl, i) => {
    const sym = (sl.sym || '').trim(), alert = Number(sl.alert) || 0;
    if (!sym || alert <= 0) return;
    const q = got[sym]; if (!q) return;
    const st = state[sym] || {};
    if ((st.pausedUntil || 0) > now) { state[sym] = st; return; }
    if (q.price <= alert) {
      const last = st.lastHit || 0;
      if (!last || now - last >= repeatMs - 5000) {
        const count = (st.count || 0) + 1;
        st.lastHit = now; st.count = count;
        Notifier.alertHit(i, q, alert, count);
        store.addHistory(hist(sym, q, alert, now, 'hit', count));
      }
      st.nearSent = true;
    } else {
      st.lastHit = 0; st.count = 0;
      const near = q.price <= alert * (1 + nearPct / 100);
      if (nearWarn && near && !st.nearSent) {
        st.nearSent = true;
        Notifier.alertNear(i, q, alert);
        store.addHistory(hist(sym, q, alert, now, 'near', 0));
      } else if (!near) st.nearSent = false;
    }
    state[sym] = st;
  });
  store.saveAlertState(state);
}
function evalTargets(holds, got, now) {
  const repeatMs = Math.max(1, Number(store.settings().repeatMin) || 5) * 60000;
  const paused = store.alertState(); const state = store.targetState();
  holds.forEach((h, i) => {
    const sym = (h.sym || '').trim(), target = Number(h.target) || 0;
    if (!sym || target <= 0) return;
    const q = got[sym]; if (!q) return;
    const key = String(i); const st = state[key] || {};
    const ps = paused[sym];
    if (ps && (ps.pausedUntil || 0) > now) { state[key] = st; return; }
    if (q.price >= target) {
      const last = st.lastHit || 0;
      if (!last || now - last >= repeatMs - 5000) {
        const count = (st.count || 0) + 1;
        st.lastHit = now; st.count = count;
        Notifier.targetHit(i, q, target, count);
        store.addHistory(hist(sym, q, target, now, 'target', count));
      }
    } else { st.lastHit = 0; st.count = 0; }
    state[key] = st;
  });
  store.saveTargetState(state);
}

// ---------------- background loop (like the phone's price service) ----------------
let loopTimer = null, running = false;
function startLoop() { running = true; kick(); }
function stopLoop() { running = false; if (loopTimer) clearTimeout(loopTimer); loopTimer = null; }
function kick() { if (!running) return; if (loopTimer) clearTimeout(loopTimer); loopTimer = setTimeout(tick, 50); }
async function tick() {
  loopTimer = null;
  if (!store.monitoring()) { running = false; return; }
  const now = Date.now();
  const pollMs = store.pollMs();
  try { await Sheets.maybeSync(); } catch (e) { /* ignore */ }
  try { maybeRemindBackup(); } catch (e) { /* ignore */ }
  let wait;
  if (Market.isOpen(now)) {
    try { await check(true); } catch (e) { /* ignore */ }
    wait = Math.max(3000, pollMs - (Date.now() - now));
  } else {
    wait = Math.min(15 * 60000, Math.max(60000, Market.nextOpen(now) - now));
  }
  if (running) loopTimer = setTimeout(tick, wait);
}
const isRunning = () => running;

// ---------------- Google Sheet (Realised tab) ----------------
const SUA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36';
class HttpErr extends Error { constructor(c) { super('HTTP ' + c); this.code = c; } }
async function sget(url) {
  let u = url;
  for (let hop = 0; hop < 5; hop++) {
    const ctl = new AbortController(); const t = setTimeout(() => ctl.abort(), 20000);
    let res;
    try { res = await fetch(u, { headers: { 'User-Agent': SUA, Accept: 'text/csv,text/plain,*/*' }, redirect: 'manual', signal: ctl.signal }); }
    catch (e) { clearTimeout(t); const x = new Error('network'); x.net = true; throw x; }
    clearTimeout(t);
    if (res.status >= 300 && res.status < 400) {
      const loc = res.headers.get('location');
      if (!loc) throw new HttpErr(res.status);
      if (loc.includes('accounts.google.com') || loc.includes('ServiceLogin')) throw new HttpErr(403);
      u = new URL(loc, u).toString(); continue;
    }
    if (res.status < 200 || res.status >= 300) throw new HttpErr(res.status);
    return await res.text();
  }
  throw new HttpErr(310);
}
const MON = ['jan', 'feb', 'mar', 'apr', 'may', 'jun', 'jul', 'aug', 'sep', 'oct', 'nov', 'dec'];
const Sheets = {
  url: () => String(store.settings().sheetUrl || '').trim(),
  tab: () => String(store.settings().sheetTab || '').trim() || 'Realised Trades',
  writeUrl: () => String(store.settings().sheetWrite || '').trim(),
  every() { const m = Number(store.settings().sheetEvery) || 60; return m < 30 ? 60 : m; },
  state() { const r = store.realised(); r.url = this.url(); r.tab = this.tab(); r.every = this.every(); r.writeUrl = this.writeUrl(); return r; },
  async maybeSync() {
    if (!this.url()) return;
    const last = store.realised().tried || 0;
    if (Date.now() - last >= this.every() * 60000 - 5000) await this.sync();
  },
  async script(base, query) {
    if (!base.startsWith('https://script.google.com/')) throw new Error('Paste the Web app URL (https://script.google.com/macros/s/…/exec)');
    let body;
    try { body = await sget(base + (base.includes('?') ? '&' : '?') + query); }
    catch (e) {
      if (e.code === 403 || e.code === 401) throw new Error('Google refused access. In Apps Script deploy again with "Who has access: Anyone"');
      if (e.code === 404) throw new Error("That Web app link wasn't found. Copy the URL from Deploy → Manage deployments");
      if (e.net) throw new Error('No internet connection');
      throw new Error("The helper didn't answer (" + e.message + ')');
    }
    const t = body.trim();
    if (!t.startsWith('{')) throw new Error(t.startsWith('<') ? "The helper isn't set up right. Paste the helper again, Save, and deploy as a Web app" : 'Unexpected answer from the helper');
    const o = JSON.parse(t);
    if (!o.ok) throw new Error(o.err || 'The sheet refused the change');
    return o;
  },
  async testWrite(url) {
    try { const o = await this.script(url.trim(), 'action=test&tab=' + encodeURIComponent(this.tab())); return { ok: true, last: o.last | 0, rows: o.rows | 0 }; }
    catch (e) { return { ok: false, err: e.message }; }
  },
  async append(t) {
    try {
      const w = this.writeUrl();
      if (!w) throw new Error('Finish the one-time sheet setup in Settings first');
      const e = (v) => encodeURIComponent(v == null ? '' : String(v));
      const q = 'action=add&tab=' + e(this.tab()) + '&stock=' + e(t.stock) + '&acct=' + e(t.acct) + '&date=' + e(t.date)
        + '&buy=' + e(t.buy) + '&sell=' + e(t.sell) + '&qty=' + e(t.qty) + '&fno=' + e(t.fno || 'No');
      const o = await this.script(w, q);
      const r = store.realised(); r.tried = 0; store.saveRealised(r);
      return { ok: true, sr: o.sr | 0, row: o.row | 0 };
    } catch (e) { return { ok: false, err: e.message }; }
  },
  async sync() {
    const link = this.url(); const old = store.realised(); const now = Date.now();
    let res;
    try {
      if (!link) throw new Error('Paste your Google Sheet link in Settings');
      const m = link.match(/\/spreadsheets\/d\/([a-zA-Z0-9_-]{20,})/);
      if (!m) throw new Error("That doesn't look like a Google Sheets link");
      const g = link.match(/[#&?]gid=(\d+)/);
      const base = 'https://docs.google.com/spreadsheets/d/' + m[1];
      const tries = [base + '/gviz/tq?tqx=out:csv&sheet=' + encodeURIComponent(this.tab())];
      if (g) tries.unshift(base + '/export?format=csv&gid=' + g[1]);
      tries.push(base + '/export?format=csv');
      let rows = null, why = '', denied = false;
      for (const u of tries) {
        try {
          const body = await sget(u);
          if (body.trim().startsWith('<')) { denied = true; continue; }
          const p = parseSheet(body);
          if (p) { rows = p; break; }
          why = 'headings';
        } catch (e) {
          if (e.net) why = 'network';
          else if ([401, 403, 404].includes(e.code)) denied = true;
          else why = 'HTTP ' + e.code;
        }
      }
      if (!rows) {
        if (why === 'network') throw new Error('No internet connection, will try again');
        if (why === 'headings') throw new Error('Couldn\'t find the headings (Stock Name, Date of Selling, Profit/Loss) in tab "' + this.tab() + '"');
        if (denied) throw new Error("Can't open the sheet. In Google Sheets click Share → Anyone with the link → Viewer");
        throw new Error("Couldn't read the sheet" + (why ? ' (' + why + ')' : ''));
      }
      const changed = JSON.stringify(rows) !== JSON.stringify(old.rows || null);
      store.saveRealised({ rows, t: now, tried: now, err: '' });
      res = { ok: true, n: rows.length, changed };
    } catch (e) {
      old.tried = now; old.err = e.message; store.saveRealised(old);
      res = { ok: false, err: e.message };
    }
    emit('sheet', JSON.stringify(res));
    return res;
  },
};
function csv(s) {
  const rows = []; let row = []; let f = ''; let q = false;
  for (let i = 0; i < s.length; i++) {
    const ch = s[i];
    if (q) { if (ch === '"') { if (s[i + 1] === '"') { f += '"'; i++; } else q = false; } else f += ch; }
    else if (ch === '"') q = true;
    else if (ch === ',') { row.push(f); f = ''; }
    else if (ch === '\n' || ch === '\r') { if (ch === '\r' && s[i + 1] === '\n') i++; row.push(f); f = ''; rows.push(row); row = []; }
    else f += ch;
  }
  if (f.length || row.length) { row.push(f); rows.push(row); }
  return rows;
}
function snum(s) {
  if (s == null) return NaN;
  let v = String(s).replace(/₹/g, '').replace(/Rs\.?/g, '').replace(/,/g, '').replace(/−/g, '-').replace(/ /g, '').trim();
  const neg = v.startsWith('(') && v.endsWith(')');
  if (neg) v = v.slice(1, -1);
  if (!v || v === '-') return NaN;
  const d = Number(v); return isNaN(d) ? NaN : (neg ? -d : d);
}
function month(s) { if (/^\d+$/.test(s)) return parseInt(s, 10); for (let i = 0; i < 12; i++) if (s.startsWith(MON[i])) return i + 1; return -1; }
function sdate(s) {
  if (!s) return null;
  const v = String(s).trim().toLowerCase(); if (!v) return null;
  const p = v.split(/[-/. ]+/); if (p.length < 3) return null;
  let a, b, y;
  try {
    const int = (x) => { const n = parseInt(String(x).replace(/\D.*/, ''), 10); if (isNaN(n)) throw 0; return n; };
    if (p[0].length === 4) { y = int(p[0]); b = month(p[1]); a = int(p[2]); }
    else {
      y = int(p[2]); const m2 = month(p[1]); if (m2 < 0) return null;
      const d1 = month(p[0]);
      if (!/^\d+$/.test(p[0]) && d1 > 0) { a = int(p[1]); b = d1; }
      else { a = int(p[0]); b = m2; if (b > 12 && a <= 12) { const x = a; a = b; b = x; } }
    }
  } catch (e) { return null; }
  if (y < 100) y += 2000;
  if (b < 1 || b > 12 || a < 1 || a > 31 || y < 1990 || y > 2100) return null;
  return y + '-' + pad(b) + '-' + pad(a);
}
function parseSheet(text) {
  const t = csv(text);
  let hr = -1, c = {};
  for (let i = 0; i < Math.min(t.length, 15) && hr < 0; i++) {
    const k = { st: -1, ac: -1, dt: -1, by: -1, sl: -1, qt: -1, pl: -1, sr: -1, fo: -1 };
    t[i].forEach((cell, j) => {
      const h = cell.toLowerCase().replace(/\n/g, ' ').trim(); if (!h) return;
      const set = (n) => { if (k[n] < 0) k[n] = j; };
      if (h.includes('f&o') || h.includes('f & o') || h === 'fno' || h.includes('f&amp;o') || h.includes('futures')) set('fo');
      else if (h.includes('date')) set('dt');
      else if (h.includes('profit') || h.includes('p&l') || h.includes('p/l') || h.includes('loss')) set('pl');
      else if (h.includes('stock') || h.includes('symbol') || h.includes('scrip') || h.includes('company')) set('st');
      else if (h.includes('account') || h.includes('broker') || h.includes('demat')) set('ac');
      else if (h.includes('buy')) set('by');
      else if (h.includes('sell') || h.includes('sale')) set('sl');
      else if (h.includes('qty') || h.includes('quantity') || h.includes('shares')) set('qt');
      else if (/\bsr\b/.test(h) || h.includes('serial') || /\bs\.? ?no\b/.test(h)) set('sr');
    });
    if (k.st >= 0 && k.dt >= 0 && (k.pl >= 0 || (k.by >= 0 && k.sl >= 0 && k.qt >= 0))) { hr = i; c = k; }
  }
  if (hr < 0) return null;
  const cell = (r, j) => (j >= 0 && j < r.length ? String(r[j]).trim() : '');
  const out = [];
  for (let i = hr + 1; i < t.length; i++) {
    const r = t[i];
    const stock = cell(r, c.st).toUpperCase(); if (!stock) continue;
    const date = sdate(cell(r, c.dt)); if (!date) continue;
    const buy = snum(cell(r, c.by)), sell = snum(cell(r, c.sl)), qty = snum(cell(r, c.qt));
    let pl = snum(cell(r, c.pl));
    if (isNaN(pl)) { if (isNaN(buy) || isNaN(sell) || isNaN(qty)) continue; pl = (sell - buy) * qty; }
    const acct = cell(r, c.ac);
    const o = { stock, acct: acct || 'Main', fno: cell(r, c.fo).toLowerCase().startsWith('y'), date,
      buy: isNaN(buy) ? 0 : buy, sell: isNaN(sell) ? 0 : sell, qty: isNaN(qty) ? 0 : qty, pl: Math.round(pl * 100) / 100 };
    const srn = snum(cell(r, c.sr)); if (!isNaN(srn)) o.sr = Math.trunc(srn);
    out.push(o);
  }
  return out;
}

// ---------------- news (Google News, five times a day) ----------------
const SLOTS_MIN = [8 * 60 + 30, 9 * 60 + 30, 14 * 60, 19 * 60, 22 * 60];
const KEEP_MS = 4 * DAY, MAX_ITEMS = 400, PER_STOCK = 5, PER_MARKET = 8, MAX_STOCKS = 60, MKT = '#MARKET';
function slotTime(baseMs, dayOff, min) { const z = ist(baseMs); return istMs(z.y, z.mo, z.d, Math.floor(min / 60), min % 60) + dayOff * DAY; }
function nextSlot(now) { for (let d = 0; d < 2; d++) for (const m of SLOTS_MIN) { const t = slotTime(now, d, m); if (t > now + 60000) return t; } return now + 6 * 3600000; }
function lastSlot(now) { for (let d = 0; d < 2; d++) for (let i = SLOTS_MIN.length - 1; i >= 0; i--) { const t = slotTime(now, -d, SLOTS_MIN[i]); if (t <= now) return t; } return 0; }
const isIdx = (s) => s.includes('NIFTY') || s === 'SENSEX' || s.startsWith('MIDCAP') || s.startsWith('BANKEX');
const cleanName = (n) => n.replace(/\b(limited|ltd\.?)\s*$/i, '').replace(/\./g, '').trim();
function decode(s) {
  return s.replace(/<!\[CDATA\[([\s\S]*?)\]\]>/g, '$1').replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&quot;/g, '"')
    .replace(/&#39;|&apos;/g, "'").replace(/&#(\d+);/g, (m, d) => String.fromCharCode(+d)).replace(/&amp;/g, '&');
}
async function rss(query, max) {
  const url = 'https://news.google.com/rss/search?q=' + encodeURIComponent(query) + '&hl=en-IN&gl=IN&ceid=IN:en';
  const ctl = new AbortController(); const tm = setTimeout(() => ctl.abort(), 15000);
  let xml;
  try {
    const res = await fetch(url, { headers: { 'User-Agent': SUA, 'Accept-Language': 'en-IN,en;q=0.9' }, signal: ctl.signal });
    if (!res.ok) throw new Error('HTTP ' + res.status);
    xml = await res.text();
  } finally { clearTimeout(tm); }
  const out = [];
  const items = xml.match(/<item>[\s\S]*?<\/item>/g) || [];
  for (const it of items) {
    if (out.length >= max) break;
    const tag = (n) => { const m = it.match(new RegExp('<' + n + '[^>]*>([\\s\\S]*?)</' + n + '>')); return m ? decode(m[1]).trim() : null; };
    let title = tag('title'); const link = tag('link'); const src = tag('source') || ''; const date = tag('pubDate');
    if (!title || !link) continue;
    if (src && title.endsWith(' - ' + src)) title = title.slice(0, title.length - src.length - 3).trim();
    let ts = Date.parse(date || ''); if (!ts) ts = Date.now();
    out.push({ title, src, link, ts });
  }
  return out;
}
let newsBusy = false;
function mergeSyms(g, more) { if (!more) return; g.syms = g.syms || []; for (const s of more) if (!g.syms.includes(s)) g.syms.push(s); }
function addNews(got, it, sym, mkt) {
  const key = it.title.toLowerCase().replace(/[^a-z0-9]/g, ''); if (!key) return;
  it.id = key.slice(0, 80);
  let g = got.get(it.id);
  if (!g) { g = it; g.syms = []; got.set(it.id, g); }
  if (sym) mergeSyms(g, [sym]);
  if (mkt) g.mkt = true;
}
async function fetchNews() {
  if (newsBusy) return false;
  newsBusy = true;
  try {
    const q = store.quotes(); const all = new Set();
    store.holdings().forEach((h) => { if (h.sym && !isIdx(h.sym)) all.add(h.sym); });
    store.slots().forEach((a) => { if (a.sym && !isIdx(a.sym)) all.add(a.sym); });
    const newest = {};
    for (const o of store.news().items || []) {
      for (const s of o.syms || []) if (!(s in newest) || o.ts > newest[s]) newest[s] = o.ts;
      if (o.mkt && (!(MKT in newest) || o.ts > newest[MKT])) newest[MKT] = o.ts;
    }
    const got = new Map(); let ok = 0, n = 0;
    for (const sym of all) {
      if (n++ >= MAX_STOCKS) break;
      const name = q[sym] ? cleanName(q[sym].name || '') : '';
      const query = name.length > 3 && name.toLowerCase() !== sym.toLowerCase() ? '"' + name + '" share when:4d' : sym + ' NSE share when:4d';
      try { const items = await rss(query, PER_STOCK); ok++; for (const it of items) if (!(sym in newest) || it.ts > newest[sym]) addNews(got, it, sym, false); } catch (e) { /* skip */ }
    }
    for (const query of ['Sensex Nifty stock market when:1d', 'Indian stock market RBI SEBI FII when:2d']) {
      try { const items = await rss(query, PER_MARKET); ok++; for (const it of items) if (!(MKT in newest) || it.ts > newest[MKT]) addNews(got, it, null, true); } catch (e) { /* skip */ }
    }
    const prev = store.news(); const now = Date.now();
    for (const o of prev.items || []) {
      const g = got.get(o.id);
      if (now - (o.ts || 0) >= KEEP_MS) { got.delete(o.id); continue; }
      if (g) { if (o.read) g.read = true; mergeSyms(g, o.syms); if (o.mkt) g.mkt = true; }
      else got.set(o.id, o);
    }
    const list = [...got.values()].filter((x) => now - (x.ts || 0) < KEEP_MS).sort((a, b) => (b.ts || 0) - (a.ts || 0)).slice(0, MAX_ITEMS);
    const res = { items: list, t: ok > 0 ? now : prev.t || 0, next: nextSlot(now) };
    if (!ok) res.err = 'Could not reach the news sites. Will try again at the next update time.';
    store.saveNews(res);
    return ok > 0;
  } catch (e) { return false; } finally { newsBusy = false; }
}
let newsTimer = null;
function scheduleNews() {
  if (newsTimer) clearTimeout(newsTimer);
  const now = Date.now(), next = nextSlot(now);
  const n = store.news(); n.next = next; store.saveNews(n);
  newsTimer = setTimeout(async () => {
    if (Date.now() - (store.news().t || 0) > 20 * 60000) { await fetchNews(); emit('news', 'ok'); }
    scheduleNews();
  }, Math.min(next - now, 2147000000));
}
function newsCatchUp() {
  const now = Date.now(), last = store.news().t || 0, slot = lastSlot(now);
  if (slot > 0 && last < slot && now - slot < 3 * 3600000) fetchNews().then((ok) => emit('news', ok ? 'ok' : 'err'));
}

// ---------------- backup ----------------
function backupFileName() {
  const z = ist(Date.now());
  return 'Wealthora-backup-' + z.d + '-' + ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'][z.mo] + '-' + z.y + '.json';
}
function buildBackup() {
  return JSON.stringify({
    app: 'wealthora', version: 2, made: Date.now(), device: 'Windows PC',
    slots: store.slots(), holdings: store.holdings(), settings: store.settings(), history: store.history(),
    fundLog: store.fundLog(), realised: store.realised(), quotes: store.quotes(), news: store.news(),
  }, null, 1);
}
function readBackup(text) {
  let o;
  try { o = JSON.parse(text); } catch (e) { throw new Error('That file is not a Wealthora backup'); }
  if (!o || o.app !== 'wealthora' || !Array.isArray(o.slots)) throw new Error('That file is not a Wealthora backup');
  return o;
}
function previewBackup(o, name) {
  const st = o.settings || {};
  let alerts = 0, stocks = 0, targets = 0;
  (o.slots || []).forEach((x) => { if (x && x.sym) alerts++; });
  (o.holdings || []).forEach((x) => { if (x && x.sym) { stocks++; if (Number(x.target) > 0) targets++; } });
  return {
    ok: true, name, made: o.made || 0, device: o.device || '', alerts, stocks, targets,
    accounts: Array.isArray(st.accounts) && st.accounts.length ? st.accounts.length : 1,
    sectors: Array.isArray(st.sectors) && st.sectors.length ? st.sectors.length : 4,
    sheet: !!st.sheetUrl, fundDays: o.fundLog ? Object.keys(o.fundLog).length : 0,
    history: Array.isArray(o.history) ? o.history.length : 0, full: (o.version || 1) >= 2, lock: !!st.lockOn,
  };
}
const KEEP = ['accounts', 'sectors', 'repeatMin', 'pollSec', 'pollMin', 'nearPct', 'nearWarn', 'sound', 'vibrate', 'sheetUrl', 'sheetTab', 'sheetEvery', 'sheetWrite', 'backupEvery', 'balances'];
function applyBackup(o) {
  const full = (o.version || 1) >= 2;
  store.replaceAll(o.slots || [], o.holdings || []);
  const st = o.settings;
  if (st) {
    const keep = {};
    if (full) { for (const k of Object.keys(st)) if (k !== 'monitoring') keep[k] = st[k]; }
    else for (const k of KEEP) if (k in st) keep[k] = st[k];
    store.mergeSettings(keep);
  }
  if (Array.isArray(o.history)) store.saveHistory(o.history);
  if (o.fundLog) {
    const cur = store.fundLog();
    for (const d of Object.keys(o.fundLog)) { const a = o.fundLog[d], b = cur[d]; if (a && (!b || (a.t || 0) >= (b.t || 0))) cur[d] = a; }
    store.saveFundLog(cur);
  }
  if (o.quotes && !Object.keys(store.quotes()).length) store.saveQuotes(o.quotes);
  if (o.news && !store.news().items) store.saveNews(o.news);
  if (o.realised && Object.keys(o.realised).length) store.saveRealised(o.realised);
  store.saveAlertState({}); store.saveTargetState({});
  const r = store.realised(); r.tried = 0; store.saveRealised(r);
}
function savedBackup(where) { const b = store.backupInfo(); b.last = Date.now(); b.where = where; store.saveBackupInfo(b); }
function maybeRemindBackup() {
  const e = String(store.settings().backupEvery || 'month');
  const days = e === 'off' ? 0 : e === 'week' ? 7 : e === '3m' ? 91 : 30;
  const has = store.slots().some((x) => x.sym) || store.holdings().some((x) => x.sym);
  if (!days || !has) return;
  const now = Date.now(); const h = ist(now).h;
  if (h < 10 || h >= 20) return;
  const b = store.backupInfo(); const last = b.last || 0;
  if (last > 0 && now - last < days * DAY) return;
  if (now - (b.reminded || 0) < DAY) return;
  if (!last) { if (!b.firstSeen) { b.firstSeen = now; store.saveBackupInfo(b); return; } if (now - b.firstSeen < 3 * DAY) return; }
  b.reminded = now; store.saveBackupInfo(b);
  Notifier.backupReminder(last);
}

module.exports = {
  Market, Notifier, Sheets, setHooks, check, recordFund, startLoop, stopLoop, kick, isRunning,
  fetchNews, scheduleNews, newsCatchUp, parseSheet, sdate, backupFileName, buildBackup, readBackup, previewBackup, applyBackup, savedBackup, hm,
};
