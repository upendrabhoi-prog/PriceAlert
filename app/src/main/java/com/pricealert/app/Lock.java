package com.pricealert.app;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.CancellationSignal;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * App lock using the phone's own fingerprint and screen-lock PIN. Wealthora never sees either:
 * Android checks them and only reports success or failure.
 */
public final class Lock {
    /** Unlocked since this app process started (cleared when the app is removed from recent apps). */
    static volatile boolean unlocked = false;
    /** Time the app last went to the background. */
    static volatile long bgAt = 0;
    /** Set when Wealthora itself opens another screen (file picker, share, settings), so returning doesn't lock. */
    static volatile boolean skipNext = false;
    static volatile boolean busy = false;
    /** Private tabs (Portfolio, Realised, Account, My Stocks) unlocked since the app process started. */
    static volatile boolean privOpen = false;

    static final int REQ_PIN = 51;

    private Lock() { }

    // ---------- settings ----------
    static boolean on(Context c) { return Store.get(c).settings().optBoolean("lockOn", false); }
    static boolean allowFp(Context c) { return Store.get(c).settings().optBoolean("lockFp", true); }
    static boolean allowPin(Context c) { return Store.get(c).settings().optBoolean("lockPin", true); }
    static String when(Context c) { return Store.get(c).settings().optString("lockWhen", "every"); }

    // ---------- what the phone has ----------
    static boolean fpAvailable(Context c) {
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                BiometricManager bm = c.getSystemService(BiometricManager.class);
                return bm != null && bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) == BiometricManager.BIOMETRIC_SUCCESS;
            }
            if (Build.VERSION.SDK_INT == 29) {
                BiometricManager bm = c.getSystemService(BiometricManager.class);
                return bm != null && bm.canAuthenticate() == BiometricManager.BIOMETRIC_SUCCESS;
            }
            if (Build.VERSION.SDK_INT == 28) {
                @SuppressWarnings("deprecation")
                android.hardware.fingerprint.FingerprintManager fm = c.getSystemService(android.hardware.fingerprint.FingerprintManager.class);
                //noinspection deprecation
                return fm != null && fm.isHardwareDetected() && fm.hasEnrolledFingerprints();
            }
        } catch (Exception ignored) { }
        return false;
    }

    static boolean pinAvailable(Context c) {
        KeyguardManager km = (KeyguardManager) c.getSystemService(Context.KEYGUARD_SERVICE);
        return km != null && km.isDeviceSecure();
    }

    /** True if the phone can actually lock the app with the methods switched on. */
    static boolean usable(Context c) {
        return (allowFp(c) && fpAvailable(c)) || (allowPin(c) && pinAvailable(c));
    }

    static boolean locked(Context c) {
        return on(c) && !unlocked && usable(c);
    }

    // ---------- activity lifecycle ----------
    static void onStop() {
        // Android's own PIN screen covers the app while it asks: that is not "leaving the app".
        bgAt = busy ? 0 : System.currentTimeMillis();
    }

    /** Called when the app comes back to the screen: re-locks according to the chosen rule. */
    static void onStart(Context c) {
        if (skipNext || busy) { skipNext = false; return; }
        if (!unlocked || bgAt == 0) return;
        long away = System.currentTimeMillis() - bgAt;
        String w = when(c);
        if ("every".equals(w)) unlocked = false;
        else if ("1m".equals(w) && away >= 60_000L) unlocked = false;
        else if ("5m".equals(w) && away >= 300_000L) unlocked = false;
        // "recents": stays unlocked until the app is removed from recent apps
    }

    /** The app was removed from recent apps (or closed): ask again next time. */
    static void onTaskGone() { unlocked = false; privOpen = false; }

    static JSONObject state(Context c) {
        JSONObject o = new JSONObject();
        try {
            o.put("on", on(c));
            o.put("fp", allowFp(c));
            o.put("pin", allowPin(c));
            o.put("when", when(c));
            o.put("fpAvail", fpAvailable(c));
            o.put("pinAvail", pinAvailable(c));
            o.put("fpApi", Build.VERSION.SDK_INT >= 28);
            o.put("locked", locked(c));
            o.put("privOpen", privOpen);
        } catch (JSONException ignored) { }
        return o;
    }

    // ---------- asking for fingerprint / PIN ----------
    interface Done { void result(boolean ok, String err); }

    /**
     * Shows Android's prompt. method: "fp", "pin" or "auto". allowBoth=true offers both ways even if
     * one is switched off in Biometric settings (used for confirming changes and Test unlock).
     */
    static void ask(MainActivity act, String method, boolean allowBoth, Done done) {
        Context c = act.getApplicationContext();
        boolean fpOk = fpAvailable(c) && (allowFp(c) || allowBoth);
        boolean pinOk = pinAvailable(c) && (allowPin(c) || allowBoth);
        boolean useFp = "fp".equals(method) ? fpOk : !"pin".equals(method) && fpOk;
        if ("fp".equals(method) && !fpOk) { done.result(false, "No fingerprint is saved on this phone"); return; }
        if (useFp && Build.VERSION.SDK_INT >= 28) { fingerprint(act, pinOk, done); return; }
        if (pinOk) { pin(act, done); return; }
        done.result(false, "Set a screen lock (PIN) or fingerprint on your phone first");
    }

    private static void fingerprint(MainActivity act, boolean pinOk, Done done) {
        busy = true;
        BiometricPrompt.Builder b = new BiometricPrompt.Builder(act)
                .setTitle("Unlock Wealthora")
                .setSubtitle("Use your fingerprint saved on this phone");
        if (Build.VERSION.SDK_INT >= 30) b.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK);
        b.setNegativeButton(pinOk ? "Use PIN" : "Cancel", act.getMainExecutor(), (d, w) -> {
            if (pinOk) pin(act, done); else { busy = false; done.result(false, ""); }
        });
        BiometricPrompt p = b.build();
        p.authenticate(new CancellationSignal(), act.getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
            @Override
            public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                busy = false;
                done.result(true, "");
            }

            @Override
            public void onAuthenticationError(int code, CharSequence msg) {
                if (code == 13 /* BIOMETRIC_ERROR_NEGATIVE_BUTTON */) return;   // handled by the button
                busy = false;
                boolean quiet = code == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED || code == BiometricPrompt.BIOMETRIC_ERROR_CANCELED;
                done.result(false, quiet ? "" : String.valueOf(msg));
            }
        });
    }

    private static void pin(MainActivity act, Done done) {
        busy = true;
        if (Build.VERSION.SDK_INT >= 30) {
            BiometricPrompt p = new BiometricPrompt.Builder(act)
                    .setTitle("Unlock Wealthora")
                    .setSubtitle("Enter your phone's screen-lock PIN")
                    .setAllowedAuthenticators(BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                    .build();
            p.authenticate(new CancellationSignal(), act.getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                @Override
                public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                    busy = false;
                    done.result(true, "");
                }

                @Override
                public void onAuthenticationError(int code, CharSequence msg) {
                    busy = false;
                    boolean quiet = code == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED || code == BiometricPrompt.BIOMETRIC_ERROR_CANCELED;
                    done.result(false, quiet ? "" : String.valueOf(msg));
                }
            });
            return;
        }
        KeyguardManager km = (KeyguardManager) act.getSystemService(Context.KEYGUARD_SERVICE);
        @SuppressWarnings("deprecation")
        Intent i = km == null ? null : km.createConfirmDeviceCredentialIntent("Unlock Wealthora", "Enter your phone's screen-lock PIN");
        if (i == null) { busy = false; done.result(false, "Set a screen lock (PIN) on your phone first"); return; }
        act.pinPending = true;
        act.pinDone = done;
        act.startActivityForResult(i, REQ_PIN);
    }
}
