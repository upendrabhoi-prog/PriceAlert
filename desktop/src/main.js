'use strict';
// Wealthora for Windows: the app's own screens in a window, with the phone's background parts
// (price checks, alerts, news, backup) running here. Closing the window keeps alerts running in the tray.
const { app, BrowserWindow, ipcMain, Notification, Tray, Menu, shell, dialog, clipboard, nativeImage } = require('electron');
const path = require('path');
const fs = require('fs');
const store = require('./store');
const core = require('./core');
const fetcher = require('./fetcher');

const APP_VERSION = '4.5';
let win = null, tray = null, quitting = false;
let openTab = '', focusSlot = -1, pendingRestore = null;
const hidden = process.argv.includes('--hidden');

if (!app.requestSingleInstanceLock()) { app.quit(); }
app.setAppUserModelId('com.pricealert.app.desktop');

function emit(ev, data) {
  if (!win || win.isDestroyed()) return;
  const js = 'window.onNative && window.onNative(' + JSON.stringify(String(ev)) + ',' + JSON.stringify(data == null ? '' : String(data)) + ')';
  win.webContents.executeJavaScript(js).catch(() => {});
}

function showWindow(tab, slot) {
  if (tab) openTab = tab;
  if (slot != null && slot >= 0) focusSlot = slot;
  if (!win || win.isDestroyed()) createWindow();
  else { if (win.isMinimized()) win.restore(); win.show(); win.focus(); emit('resume', ''); }
}

function notify(n) {
  if (!Notification.isSupported()) return;
  const s = store.settings();
  const note = new Notification({ title: n.title, body: n.body, silent: s.sound === false, icon: path.join(__dirname, 'icon.png') });
  note.on('click', () => showWindow(n.tab, n.slot));
  note.show();
}

function createWindow() {
  win = new BrowserWindow({
    width: 460, height: 900, minWidth: 360, minHeight: 600,
    title: 'Wealthora', backgroundColor: '#0A0F1C', show: !hidden,
    icon: path.join(__dirname, 'icon.png'), autoHideMenuBar: true,
    webPreferences: { preload: path.join(__dirname, 'preload.js'), contextIsolation: true, nodeIntegration: false, sandbox: false },
  });
  win.setMenuBarVisibility(false);
  win.loadFile(path.join(__dirname, '..', 'www', 'index.html'));
  win.webContents.setWindowOpenHandler(({ url }) => { if (/^https?:\/\//.test(url)) shell.openExternal(url); return { action: 'deny' }; });
  win.webContents.on('will-navigate', (e, url) => { if (!url.startsWith('file://')) { e.preventDefault(); if (/^https?:\/\//.test(url)) shell.openExternal(url); } });
  win.on('close', (e) => {
    if (quitting) return;
    e.preventDefault();
    win.hide();
    if (!store.obj('desktop').trayTold) {
      const d = store.obj('desktop'); d.trayTold = true; store.put('desktop', d);
      notify({ title: 'Wealthora is still running', body: 'Price alerts keep working in the background. Right-click the Wealthora icon near the clock to open or quit.' });
    }
  });
}

function createTray() {
  const img = nativeImage.createFromPath(path.join(__dirname, 'icon.png')).resize({ width: 16, height: 16 });
  tray = new Tray(img);
  tray.setToolTip('Wealthora — price alerts');
  const menu = Menu.buildFromTemplate([
    { label: 'Open Wealthora', click: () => showWindow() },
    { label: 'Check prices now', click: () => core.check(true).catch(() => {}) },
    { type: 'separator' },
    { label: 'Start with Windows', type: 'checkbox', checked: app.getLoginItemSettings().openAtLogin,
      click: (m) => app.setLoginItemSettings({ openAtLogin: m.checked, args: ['--hidden'] }) },
    { type: 'separator' },
    { label: 'Quit Wealthora', click: () => { quitting = true; app.quit(); } },
  ]);
  tray.setContextMenu(menu);
  tray.on('click', () => showWindow());
}

// ---------------- state for the screens ----------------
function lockState() {
  return { on: false, fp: false, pin: false, when: 'always', fpAvail: false, pinAvail: false, fpApi: false, locked: false, privOpen: true };
}
function getState() {
  const s = store.settings();
  const bk = store.backupInfo();
  const now = Date.now();
  return JSON.stringify({
    slots: store.slots(), holdings: store.holdings(), settings: s, quotes: store.quotes(), history: store.history(),
    alertState: store.alertState(), lastFetch: store.lastFetch(), realised: core.Sheets.state(), fundLog: store.fundLog(),
    lock: lockState(), news: store.news(), gift: store.gift(), global: store.global(), appVersion: APP_VERSION + ' (Windows)',
    backup: { last: bk.last || 0, where: bk.where || '', every: s.backupEvery || 'month' },
    running: core.isRunning(), marketOpen: core.Market.isOpen(now), nextOpen: core.Market.nextOpen(now),
    notifAllowed: true, batteryFree: true, now,
  });
}

const num = (v) => { const d = parseFloat(v == null ? '0' : String(v).trim()); return d > 0 ? d : 0; };

const SYNC = {
  getState,
  takeTab: () => { const t = openTab; openTab = ''; return t || ''; },
  takeFocusSlot: () => { const f = focusSlot; focusSlot = -1; return f; },
  notificationsAllowed: () => true,
  batteryUnrestricted: () => true,
};

const CALLS = {
  saveSlot(i, sym, alert) {
    const s = String(sym || '').trim().toUpperCase();
    let a = parseFloat(alert || '0'); if (!(a >= 0)) a = 0;
    store.setSlot(i, s, a);
    if (s) store.resetAlertState(s);
    core.check(true).then(() => {
      const q = store.quotes()[s];
      const fresh = q && Date.now() - (q.t || 0) < 60000;
      const r = { i, sym: s, alert: a, ok: !s || !!fresh };
      if (q) Object.assign(r, { price: q.price, name: q.name || '', src: q.src || '' });
      emit('slot', JSON.stringify(r));
    }).catch(() => emit('slot', JSON.stringify({ i, ok: false })));
  },
  saveHolding(i, sym, buy, qty, target, acct) {
    const s = String(sym || '').trim().toUpperCase(); const t = num(target);
    store.setHolding(i, s, num(buy), num(qty), t, acct);
    store.resetTargetState(i);
    core.check(true).then(() => {
      const q = store.quotes()[s];
      const fresh = q && Date.now() - (q.t || 0) < 60000;
      const r = { i, sym: s, target: t, ok: !s || !!fresh };
      if (q) r.price = q.price;
      emit('holding', JSON.stringify(r));
    }).catch(() => emit('holding', JSON.stringify({ i, sym: s, ok: false })));
  },
  resume(sym) { if (sym) store.resetAlertState(sym); },
  saveSettings(json) {
    let ch; try { ch = JSON.parse(json); } catch (e) { return; }
    store.mergeSettings(ch);
    if ('balances' in ch || 'accounts' in ch) core.recordFund();
    if ('monitoring' in ch) { if (store.monitoring()) core.startLoop(); else core.stopLoop(); }
    else core.kick();
  },
  refresh() {
    core.check(true).then((r) => emit('refreshed', JSON.stringify({ asked: r.asked, got: r.got, err: r.error })))
      .catch((e) => emit('refreshed', JSON.stringify({ err: String(e.message) })));
    if (store.monitoring() && !core.isRunning()) core.startLoop();
  },
  setHoldingFno(i, f) { store.setHoldingFno(i, f); },
  setSlotSector(i, s) { store.setSlotSector(i, s); },
  async backupSave() {
    try {
      const r = await dialog.showSaveDialog(win, { title: 'Save Wealthora backup', defaultPath: path.join(app.getPath('documents'), core.backupFileName()), filters: [{ name: 'Wealthora backup', extensions: ['json'] }] });
      if (r.canceled || !r.filePath) { emit('backup', JSON.stringify({ ok: false })); return; }
      fs.writeFileSync(r.filePath, core.buildBackup(), 'utf8');
      core.savedBackup('PC · ' + path.basename(r.filePath));
      emit('backup', JSON.stringify({ ok: true, where: 'your PC' }));
    } catch (e) { emit('backup', JSON.stringify({ ok: false, err: 'Could not save: ' + e.message })); }
  },
  backupShare() { CALLS.backupSave(); },
  async backupRestore() {
    try {
      const r = await dialog.showOpenDialog(win, { title: 'Choose a Wealthora backup', properties: ['openFile'], filters: [{ name: 'Wealthora backup', extensions: ['json', 'txt'] }, { name: 'All files', extensions: ['*'] }] });
      if (r.canceled || !r.filePaths.length) return;
      const f = r.filePaths[0];
      if (fs.statSync(f).size > 5000000) throw new Error('That file is too big to be a Wealthora backup');
      const o = core.readBackup(fs.readFileSync(f, 'utf8'));
      pendingRestore = o;
      const pv = core.previewBackup(o, path.basename(f));
      pv.token = 'r' + Date.now();
      emit('restorePreview', JSON.stringify(pv));
    } catch (e) { emit('restorePreview', JSON.stringify({ ok: false, err: String(e.message) })); }
  },
  backupApply() {
    const o = pendingRestore; pendingRestore = null;
    if (!o) return;
    try {
      const pv = core.previewBackup(o, '');
      core.applyBackup(o);
      emit('restored', JSON.stringify({ alerts: pv.alerts, stocks: pv.stocks }));
      if (store.monitoring()) core.startLoop();
      core.check(false).catch(() => {});
    } catch (e) { emit('backup', JSON.stringify({ ok: false, err: 'Restore failed: ' + e.message })); }
  },
  syncSheet() { core.Sheets.sync(); },
  async addRealised(json) {
    let r; try { r = await core.Sheets.append(JSON.parse(json)); } catch (e) { r = { ok: false, err: String(e.message) }; }
    emit('realisedAdded', JSON.stringify(r));
    if (r.ok) core.Sheets.sync();
  },
  async setSheetWrite(url) {
    const u = String(url || '').trim();
    const r = u ? await core.Sheets.testWrite(u) : {};
    if (!u || r.ok) { store.mergeSettings({ sheetWrite: u }); if (!u) { r.ok = true; r.off = true; } }
    emit('sheetWrite', JSON.stringify(r));
  },
  copyText(t) { clipboard.writeText(String(t || '')); },
  async newsRefresh() { const ok = await core.fetchNews(); emit('news', ok ? 'ok' : 'err'); },
  async giftRefresh() {
    try { store.saveGift(await fetcher.giftNifty()); emit('gift', 'ok'); }
    catch (e) { emit('gift', 'Could not get GIFT Nifty right now. Try again in a moment.'); }
  },
  async globalRefresh() {
    try {
      try { store.saveGift(await fetcher.giftNifty()); } catch (e) { /* GIFT optional */ }
      store.saveGlobal(await fetcher.globalIndices());
      emit('global', 'ok');
    } catch (e) { emit('global', 'Could not get the global indices right now. Try again in a moment.'); }
  },
  newsRead(id) {
    const n = store.news(); if (!n.items) return;
    n.items.forEach((it) => { if (it && (id === 'all' || it.id === id)) it.read = true; });
    store.saveNews(n);
  },
  openLink(url) { if (/^https?:\/\//.test(String(url || ''))) shell.openExternal(url); },
  unlock() { emit('auth', JSON.stringify({ ok: true, token: '', err: '' })); },
  confirmOwner(token) { emit('auth', JSON.stringify({ ok: false, token: token || 'check', err: 'Fingerprint and PIN lock are available on the phone app only' })); },
  privOpen() {},
  openSecuritySettings() { shell.openExternal('ms-settings:signinoptions'); },
  testNotification() { core.Notifier.test(); },
  clearHistory() { store.clearHistory(); },
  askNotificationPermission() { shell.openExternal('ms-settings:notifications'); },
  openBatterySettings() { shell.openExternal('ms-settings:batterysaver'); },
  hideServiceNotification() {},
  openChannelSettings() { shell.openExternal('ms-settings:notifications'); },
};

ipcMain.on('w-sync', (e, name, args) => {
  try { e.returnValue = SYNC[name] ? SYNC[name](...(args || [])) : null; } catch (err) { e.returnValue = null; }
});
ipcMain.on('w-call', (_e, name, args) => {
  try { const f = CALLS[name]; if (f) Promise.resolve(f(...(args || []))).catch(() => {}); } catch (err) { /* ignore */ }
});

app.on('second-instance', () => showWindow());
app.on('before-quit', () => { quitting = true; store.flush(); });
app.on('window-all-closed', (e) => { /* keep running in the tray */ });

app.whenReady().then(() => {
  store.init(app.getPath('userData'));
  core.setHooks({ notify, emit });
  const d = store.obj('desktop');
  if (!d.loginSet) {                       // first run: start with Windows so alerts keep working
    try { app.setLoginItemSettings({ openAtLogin: true, args: ['--hidden'] }); } catch (e) { /* ignore */ }
    d.loginSet = true; store.put('desktop', d);
  }
  createWindow();
  createTray();
  if (store.monitoring()) core.startLoop();
  core.scheduleNews();
  core.newsCatchUp();
  core.check(false).catch(() => {});
});

module.exports = { SYNC, CALLS };   // used by tests
