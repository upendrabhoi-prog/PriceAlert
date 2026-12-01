'use strict';
// Live prices: NSE India first, then Google Finance, then Yahoo Finance (same order as the Android app).
const UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36';
const NSE = 'https://www.nseindia.in';

// ---------- tiny cookie jar (NSE needs its cookies) ----------
const jar = new Map();
let cookieTime = 0;
function storeCookies(res) {
  const list = typeof res.headers.getSetCookie === 'function' ? res.headers.getSetCookie() : [];
  for (const c of list) {
    const kv = c.split(';')[0]; const i = kv.indexOf('=');
    if (i > 0) jar.set(kv.slice(0, i).trim(), kv.slice(i + 1).trim());
  }
}
const cookieHeader = () => [...jar.entries()].map(([k, v]) => k + '=' + v).join('; ');

class HttpError extends Error { constructor(code) { super('HTTP ' + code); this.code = code; } }

async function get(url, referer, json, timeout = 15000) {
  const ctl = new AbortController();
  const t = setTimeout(() => ctl.abort(), timeout);
  try {
    const headers = {
      'User-Agent': UA,
      'Accept-Language': 'en-IN,en;q=0.9',
      Accept: json ? 'application/json, text/plain, */*' : 'text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8',
    };
    if (referer) headers.Referer = referer;
    if (url.startsWith(NSE) && jar.size) headers.Cookie = cookieHeader();
    const res = await fetch(url, { headers, redirect: 'follow', signal: ctl.signal });
    if (url.startsWith(NSE)) storeCookies(res);
    if (res.status < 200 || res.status >= 300) throw new HttpError(res.status);
    return await res.text();
  } finally { clearTimeout(t); }
}
const enc = encodeURIComponent;

async function warmNse(force) {
  const now = Date.now();
  if (!force && now - cookieTime < 5 * 60 * 1000) return;
  if (force) jar.clear();
  try { await get(NSE + '/', null, false); } catch (e) { /* ignore */ }
  cookieTime = Date.now();
}

// Typed name -> [Google code, Yahoo code, display name]
const INDICES = {};
(() => {
  const nifty = ['NIFTY_50:INDEXNSE', '^NSEI', 'NIFTY 50'];
  const bank = ['NIFTY_BANK:INDEXNSE', '^NSEBANK', 'NIFTY BANK'];
  const fin = ['NIFTY_FIN_SERVICE:INDEXNSE', 'NIFTY_FIN_SERVICE.NS', 'NIFTY FINANCIAL SERVICES'];
  const mid100 = [null, 'NIFTY_MIDCAP_100.NS', 'NIFTY MIDCAP 100'];
  const mid50 = [null, '^NSEMDCP50', 'NIFTY MIDCAP 50'];
  Object.assign(INDICES, {
    NIFTY: nifty, NIFTY50: nifty, BANKNIFTY: bank, NIFTYBANK: bank, FINNIFTY: fin, NIFTYFIN: fin,
    NIFTYIT: ['NIFTY_IT:INDEXNSE', '^CNXIT', 'NIFTY IT'], SENSEX: ['SENSEX:INDEXBOM', '^BSESN', 'BSE SENSEX'],
    MIDCAP100: mid100, NIFTYMIDCAP100: mid100, MIDCAP50: mid50, NIFTYMIDCAP50: mid50,
  });
})();

async function nse(sym) {
  await warmNse(false);
  const url = NSE + '/api/NextApi/apiClient/GetQuoteApi?functionName=getSymbolData&marketType=N&series=EQ&symbol=' + enc(sym);
  const ref = NSE + '/get-quote/equity/' + enc(sym);
  let body;
  try { body = await get(url, ref, true); }
  catch (e) {
    if (e.code === 404) return null;
    if (e.code !== 401 && e.code !== 403) throw e;
    await warmNse(true);
    body = await get(url, ref, true);
  }
  const arr = JSON.parse(body).equityResponse;
  const r = arr && arr[0];
  if (!r) return null;
  const meta = r.metaData || null, trade = r.tradeInfo || null, book = r.orderBook || null;
  let p = NaN;
  if (book) p = Number(book.lastPrice);
  if (!(p > 0) && trade) p = Number(trade.lastPrice);
  if (!(p > 0) && meta) p = Number(meta.closePrice);
  if (!(p > 0)) return null;
  const q = { sym, price: p, src: 'NSE', name: '', chg: 0, pchg: 0, hasChange: false };
  if (meta) {
    q.name = meta.companyName || '';
    const prev = Number(meta.previousClose) || 0;
    if (prev > 0) { q.chg = p - prev; q.pchg = q.chg / prev * 100; q.hasChange = true; }
  }
  return q;
}

const escRe = (s) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
const num = (s) => Number(String(s).replace(/,/g, ''));
async function google(code, sym) {
  const [a, b] = code.split(':');
  const html = await get('https://www.google.com/finance/quote/' + enc(a) + ':' + b + '?hl=en', null, false);
  const q = { sym, src: 'Google Finance', name: '', price: 0, chg: 0, pchg: 0, hasChange: false };
  const data = new RegExp('\\["' + escRe(a) + '","' + escRe(b) + '"\\],"([^"]*)",\\d+,(?:"[A-Z]{3}"|null),\\[([0-9.]+),(-?[0-9.Ee-]+),(-?[0-9.Ee-]+)');
  const m = html.match(data);
  if (m) {
    q.name = m[1]; q.price = Number(m[2]); q.chg = Number(m[3]); q.pchg = Number(m[4]); q.hasChange = true;
  } else {
    const s = html.match(/jsname="Pdsbrc"[^>]*><span>[^0-9<]*([0-9][0-9,]*(?:\.[0-9]+)?)</);
    const o = html.match(/data-last-price="([0-9.]+)"/);
    if (s) q.price = num(s[1]); else if (o) q.price = num(o[1]); else return null;
    const pm = html.match(/Prev(?:ious|\.) close[\s\S]{0,400}?[^0-9]([0-9][0-9,]*\.[0-9]+)/);
    if (pm) { const prev = num(pm[1]); if (prev > 0) { q.chg = q.price - prev; q.pchg = q.chg / prev * 100; q.hasChange = true; } }
  }
  return q.price > 0 ? q : null;
}

async function yahoo(code, sym) {
  let body;
  try { body = await get('https://query1.finance.yahoo.com/v8/finance/chart/' + enc(code) + '?range=1d&interval=1d', null, true); }
  catch (e) { if (e.code === 404) return null; throw e; }
  const res = JSON.parse(body).chart?.result;
  const meta = res && res[0] && res[0].meta;
  if (!meta) return null;
  const p = Number(meta.regularMarketPrice);
  if (!(p > 0)) return null;
  const q = { sym, price: p, src: 'Yahoo Finance', name: meta.longName || meta.shortName || '', chg: 0, pchg: 0, hasChange: false };
  const prev = Number(meta.chartPreviousClose ?? meta.previousClose) || 0;
  if (prev > 0) { q.chg = p - prev; q.pchg = q.chg / prev * 100; q.hasChange = true; }
  return q;
}

async function one(s, errors) {
  let q = null;
  const idx = INDICES[s];
  if (!idx) { try { q = await nse(s); } catch (e) { errors.push('NSE ' + s + ': ' + e.message); } }
  const gCode = idx ? idx[0] : s + ':NSE';
  if (!q && gCode) { try { q = await google(gCode, s); } catch (e) { errors.push('Google ' + s + ': ' + e.message); } }
  if (!q) { try { q = await yahoo(idx ? idx[1] : s + '.NS', s); } catch (e) { errors.push('Yahoo ' + s + ': ' + e.message); } }
  if (q && idx) q.name = idx[2];
  if (!q) errors.push(s + ': symbol not found');
  return q;
}

// Runs jobs with at most `n` at a time.
async function pool(items, n, fn) {
  const out = new Array(items.length); let k = 0;
  const workers = Array.from({ length: Math.min(n, items.length) }, async () => {
    while (k < items.length) { const i = k++; try { out[i] = await fn(items[i]); } catch (e) { out[i] = null; } }
  });
  await Promise.all(workers);
  return out;
}

let lastError = '';
async function fetchAll(symbols) {
  const want = [...new Set(symbols)];
  const out = {}; const errors = [];
  if (!want.length) { lastError = ''; return out; }
  await warmNse(false);
  const res = await pool(want, 6, (s) => Promise.race([one(s, errors), new Promise((r) => setTimeout(() => { errors.push(s + ': timed out'); r(null); }, 60000))]));
  want.forEach((s, i) => { if (res[i]) out[s] = res[i]; });
  lastError = errors[0] || '';
  return out;
}

async function giftNifty() {
  await warmNse(false);
  let body;
  try { body = await get(NSE + '/api/marketStatus', NSE + '/', true); }
  catch (e) { await warmNse(true); body = await get(NSE + '/api/marketStatus', NSE + '/', true); }
  const g = JSON.parse(body).giftnifty;
  if (!g || !(Number(g.LASTPRICE) > 0)) throw new Error('GIFT Nifty value not available right now');
  const last = Number(g.LASTPRICE), chg = Number(g.DAYCHANGE) || 0;
  const pct = g.PERCHANGE != null && g.PERCHANGE !== '' ? Number(g.PERCHANGE) : (last - chg !== 0 ? chg / (last - chg) * 100 : 0);
  return { last, chg, pct, prev: last - chg, ts: g.TIMESTMP || '', t: Date.now() };
}

const GLOBAL = [
  ['DJI', 'Dow Jones', 'United States', 'US', 'AMERICAS', '.DJI:INDEXDJX', '^DJI'],
  ['SPX', 'S&P 500', 'United States', 'US', 'AMERICAS', '.INX:INDEXSP', '^GSPC'],
  ['IXIC', 'Nasdaq', 'United States', 'US', 'AMERICAS', '.IXIC:INDEXNASDAQ', '^IXIC'],
  ['TSX', 'S&P/TSX', 'Canada', 'CA', 'AMERICAS', 'OSPTX:INDEXTSI', '^GSPTSE'],
  ['BVSP', 'Bovespa', 'Brazil', 'BR', 'AMERICAS', 'IBOV:INDEXBVMF', '^BVSP'],
  ['FTSE', 'FTSE 100', 'United Kingdom', 'UK', 'EUROPE', 'UKX:INDEXFTSE', '^FTSE'],
  ['DAX', 'DAX', 'Germany', 'DE', 'EUROPE', 'DAX:INDEXDB', '^GDAXI'],
  ['CAC', 'CAC 40', 'France', 'FR', 'EUROPE', 'PX1:INDEXEURO', '^FCHI'],
  ['SX5E', 'Euro Stoxx 50', 'Eurozone', 'EU', 'EUROPE', 'SX5E:INDEXSTOXX', '^STOXX50E'],
  ['N225', 'Nikkei 225', 'Japan', 'JP', 'ASIA-PACIFIC', 'NI225:INDEXNIKKEI', '^N225'],
  ['HSI', 'Hang Seng', 'Hong Kong', 'HK', 'ASIA-PACIFIC', 'HSI:INDEXHANGSENG', '^HSI'],
  ['SSE', 'Shanghai', 'China', 'CN', 'ASIA-PACIFIC', '000001:SHA', '000001.SS'],
  ['KOSPI', 'KOSPI', 'South Korea', 'KR', 'ASIA-PACIFIC', 'KOSPI:KRX', '^KS11'],
  ['ASX', 'S&P/ASX 200', 'Australia', 'AU', 'ASIA-PACIFIC', 'XJO:INDEXASX', '^AXJO'],
  ['TWII', 'Taiwan Weighted', 'Taiwan', 'TW', 'ASIA-PACIFIC', 'IX0001:TPE', '^TWII'],
];
async function globalIndices() {
  const res = await pool(GLOBAL, 6, async (g) => {
    let q = null;
    try { q = await yahoo(g[6], g[0]); } catch (e) { /* next */ }
    if (!q || !q.hasChange) { try { const q2 = await google(g[5], g[0]); if (q2) q = q2; } catch (e) { /* none */ } }
    return q;
  });
  let ok = 0;
  const items = GLOBAL.map((g, i) => {
    const o = { id: g[0], name: g[1], ctry: g[2], cc: g[3], reg: g[4] };
    const q = res[i];
    if (q && q.price > 0) { Object.assign(o, { last: q.price, chg: q.chg, pct: q.pchg, has: q.hasChange }); ok++; }
    return o;
  });
  if (!ok) throw new Error('Could not reach the market data sites');
  return { items, t: Date.now() };
}

module.exports = { fetchAll, giftNifty, globalIndices, get lastError() { return lastError; } };
