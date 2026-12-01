'use strict';
// Gives the app's screens the same window.Android.* methods they use on the phone.
const { contextBridge, ipcRenderer } = require('electron');

const SYNC = ['getState', 'takeTab', 'takeFocusSlot', 'notificationsAllowed', 'batteryUnrestricted'];
const ASYNC = ['saveSlot', 'saveHolding', 'resume', 'saveSettings', 'refresh', 'setHoldingFno', 'setSlotSector',
  'backupSave', 'backupShare', 'backupRestore', 'backupApply', 'syncSheet', 'addRealised', 'setSheetWrite', 'copyText',
  'newsRefresh', 'giftRefresh', 'globalRefresh', 'newsRead', 'openLink', 'unlock', 'confirmOwner', 'privOpen',
  'openSecuritySettings', 'testNotification', 'clearHistory', 'askNotificationPermission', 'openBatterySettings',
  'hideServiceNotification', 'openChannelSettings'];

const api = {};
for (const n of SYNC) api[n] = (...a) => ipcRenderer.sendSync('w-sync', n, a);
for (const n of ASYNC) api[n] = (...a) => { ipcRenderer.send('w-call', n, a); };
contextBridge.exposeInMainWorld('Android', api);
contextBridge.exposeInMainWorld('WealthoraDesktop', true);

// Native -> page events are delivered by main.js with executeJavaScript (window.onNative lives in the page).

// Hide phone-only settings on Windows (widgets, vibration, battery, fingerprint lock, Android notification).
const PHONE_PANELS = ['Background notification', 'Home-screen widgets', 'Phone permissions'];
function hidePhoneOnly() {
  document.querySelectorAll('.panel').forEach((p) => {
    const h = p.querySelector('h3');
    if ((h && PHONE_PANELS.includes(h.textContent.trim())) || p.id === 'privPanel') p.style.display = 'none';
  });
  const vib = document.querySelector('button.sw[data-k="vibrate"]');
  if (vib) vib.closest('.trow').style.display = 'none';
  ['#drawer [data-v="bio"]', '#battWarn', '#chanBtn'].forEach((s) => { const e = document.querySelector(s); if (e) e.style.display = 'none'; });
}
let hpTimer = null;
window.addEventListener('DOMContentLoaded', () => {
  hidePhoneOnly();
  new MutationObserver(() => { if (hpTimer) return; hpTimer = setTimeout(() => { hpTimer = null; hidePhoneOnly(); }, 50); })
    .observe(document.body, { childList: true, subtree: true });
});
