'use strict';
// All app data, kept in one JSON file (same keys as the Android app, so backups move between them).
const fs = require('fs');
const path = require('path');

const SLOTS = 50, HSLOTS = 50, MAX_SLOTS = 500, HISTORY_MAX = 300, FUND_MAX_DAYS = 3700;
const DEFAULT_SYMBOLS = ['RELIANCE', 'TCS', 'INFY', 'HDFCBANK', 'ICICIBANK', 'SBIN', 'ITC', 'LT', 'TATAMOTORS', 'BHARTIARTL'];

let file = null, data = null, timer = null;

function init(dir) {
  file = path.join(dir, 'wealthora-data.json');
  try { data = JSON.parse(fs.readFileSync(file, 'utf8')); } catch (e) { data = {}; }
  if (!Array.isArray(data.slots)) {
    data.slots = [];
    for (let i = 0; i < SLOTS; i++) data.slots.push(slot(i < DEFAULT_SYMBOLS.length ? DEFAULT_SYMBOLS[i] : '', 0));
    saveNow();
  }
}

function saveNow() {
  if (!file) return;
  const tmp = file + '.tmp';
  try { fs.writeFileSync(tmp, JSON.stringify(data)); fs.renameSync(tmp, file); } catch (e) { /* ignore */ }
}
function save() { if (timer) return; timer = setTimeout(() => { timer = null; saveNow(); }, 300); }
function flush() { if (timer) { clearTimeout(timer); timer = null; } saveNow(); }

const clone = (v) => JSON.parse(JSON.stringify(v));
function obj(k) { const v = data[k]; return v && typeof v === 'object' && !Array.isArray(v) ? clone(v) : {}; }
function arr(k) { return Array.isArray(data[k]) ? clone(data[k]) : []; }
function put(k, v) { data[k] = clone(v); save(); }

function slot(sym, alert) { return { sym, alert, setAt: alert > 0 ? Date.now() : 0 }; }
function holding(sym, buy, qty, target, acct) { return { sym, buy, qty, target, acct: acct || '' }; }

// ---------- slots ----------
function slots() { const a = arr('slots'); while (a.length < SLOTS) a.push(slot('', 0)); return a; }
function setSlot(i, sym, alert) {
  if (i < 0 || i >= MAX_SLOTS) return;
  const a = slots(); while (a.length <= i) a.push(slot('', 0));
  const old = a[i] || {};
  a[i] = slot(sym, alert);
  if (old.sector && old.sym === sym) a[i].sector = old.sector;
  put('slots', a);
}
function setSlotSector(i, sector) { const a = slots(); if (!a[i]) return; a[i].sector = sector || ''; put('slots', a); }

// ---------- holdings ----------
function holdings() { const a = arr('holdings'); while (a.length < HSLOTS) a.push(holding('', 0, 0, 0, '')); return a; }
function setHolding(i, sym, buy, qty, target, acct) {
  if (i < 0 || i >= MAX_SLOTS) return;
  const a = holdings(); while (a.length <= i) a.push(holding('', 0, 0, 0, ''));
  const old = a[i] || {};
  a[i] = holding(sym, buy, qty, target, acct);
  if (old.fno && old.sym === sym) a[i].fno = old.fno;
  put('holdings', a);
}
function setHoldingFno(i, fno) { const a = holdings(); if (!a[i]) return; a[i].fno = !!fno; put('holdings', a); }
function replaceAll(s, h) { put('slots', s); put('holdings', h); }

// ---------- settings ----------
function settings() {
  const s = obj('settings');
  if (!('repeatMin' in s)) s.repeatMin = 5;
  if (!('pollMin' in s)) s.pollMin = 1;
  if (!('pollSec' in s)) s.pollSec = Math.max(15, (s.pollMin || 1) * 60);
  s.marketOnly = true;
  if (!('sound' in s)) s.sound = true;
  if (!('vibrate' in s)) s.vibrate = true;
  if (!('nearWarn' in s)) s.nearWarn = true;
  if (!('nearPct' in s)) s.nearPct = 2;
  if (!('monitoring' in s)) s.monitoring = true;
  return s;
}
function mergeSettings(ch) { const s = settings(); Object.assign(s, ch); put('settings', s); }
const pollMs = () => Math.max(15, Number(settings().pollSec) || 60) * 1000;
const monitoring = () => !!settings().monitoring;

// ---------- state ----------
function resetAlertState(sym) { const o = obj('alertState'); delete o[sym]; put('alertState', o); }
function resetTargetState(i) { const o = obj('targetState'); delete o[String(i)]; put('targetState', o); }
function pauseToday(sym, until) { const o = obj('alertState'); o[sym] = Object.assign(o[sym] || {}, { pausedUntil: until }); put('alertState', o); }
function addHistory(h) { const a = arr('history'); a.unshift(h); put('history', a.slice(0, HISTORY_MAX)); }
function putFundPoint(day, p) {
  const o = obj('fundLog'); o[day] = p;
  const keys = Object.keys(o).sort();
  for (let i = 0; i < keys.length - FUND_MAX_DAYS; i++) delete o[keys[i]];
  put('fundLog', o);
}

module.exports = {
  init, flush, obj, arr, put,
  slots, setSlot, setSlotSector, holdings, setHolding, setHoldingFno, replaceAll,
  settings, mergeSettings, pollMs, monitoring,
  quotes: () => obj('quotes'), saveQuotes: (v) => put('quotes', v),
  alertState: () => obj('alertState'), saveAlertState: (v) => put('alertState', v), resetAlertState, pauseToday,
  targetState: () => obj('targetState'), saveTargetState: (v) => put('targetState', v), resetTargetState,
  history: () => arr('history'), addHistory, clearHistory: () => put('history', []), saveHistory: (v) => put('history', v),
  realised: () => obj('realised'), saveRealised: (v) => put('realised', v),
  fundLog: () => obj('fundLog'), saveFundLog: (v) => put('fundLog', v), putFundPoint,
  news: () => obj('news'), saveNews: (v) => put('news', v),
  gift: () => obj('gift'), saveGift: (v) => put('gift', v),
  global: () => obj('global'), saveGlobal: (v) => put('global', v),
  lastFetch: () => obj('lastFetch'), saveLastFetch: (v) => put('lastFetch', v),
  backupInfo: () => obj('backupInfo'), saveBackupInfo: (v) => put('backupInfo', v),
};
