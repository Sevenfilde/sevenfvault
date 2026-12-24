package com.muse.sevenfvault;

/** Pure unlock-flow decisions, unit-testable on the JVM (no Android deps).
 *  Hybrid scheme: master password is the vault key; after a successful
 *  master-password unlock it may be stored Keystore-encrypted behind
 *  biometric / device-credential auth for subsequent quick unlocks. */
public final class UnlockPolicy {
    private UnlockPolicy() {}

    // Mirrors android.hardware.biometrics.BiometricPrompt error codes we act on.
    public static final int ERR_USER_CANCELED = 10;
    public static final int ERR_NEGATIVE_BUTTON = 13;
    public static final int ERR_LOCKOUT = 7;
    public static final int ERR_LOCKOUT_PERMANENT = 9;
    public static final int ERR_NO_BIOMETRICS = 11;
    public static final int ERR_HW_NOT_PRESENT = 12;
    public static final int ERR_NO_DEVICE_CREDENTIAL = 14;

    public enum Fallback { PASSWORD_FORM, PASSWORD_FORM_CLEAR_SAVED }

    /** Offer to enable quick unlock after a master-password unlock. */
    public static boolean shouldOfferEnable(boolean alreadySaved, boolean authAvailable,
                                            boolean userDeclinedBefore) {
        return !alreadySaved && authAvailable && !userDeclinedBefore;
    }

    /** Quick unlock can be attempted only with a saved credential and auth hardware. */
    public static boolean canAttemptQuickUnlock(boolean hasSaved, boolean authAvailable,
                                                boolean vaultExists) {
        return hasSaved && authAvailable && vaultExists;
    }

    /** What to do when the biometric prompt errors out. Always fall back to
     *  the master-password form; clear the saved credential only when it can
     *  never work again (no biometrics enrolled / no device credential). */
    public static Fallback onPromptError(int errorCode) {
        if (errorCode == ERR_NO_BIOMETRICS || errorCode == ERR_NO_DEVICE_CREDENTIAL
                || errorCode == ERR_HW_NOT_PRESENT) {
            return Fallback.PASSWORD_FORM_CLEAR_SAVED;
        }
        return Fallback.PASSWORD_FORM;
    }

    /** Keystore key permanently invalidated (fingerprint enrollment changed):
     *  saved credential is useless, must be cleared and master password used. */
    public static Fallback onKeyInvalidated() {
        return Fallback.PASSWORD_FORM_CLEAR_SAVED;
    }

    // ---------- session policy: auth only after device screen lock ----------
    /** Entering the app needs fingerprint/master password only when the
     *  vault is not unlocked in this process (cold start / manual lock) or
     *  the device screen was locked since unlock. Switching to background
     *  and back without a screen lock never re-authenticates. */
    public static boolean shouldRequireAuthOnEnter(boolean vaultUnlockedInProcess,
                                                   boolean screenLockedSinceUnlock) {
        return !vaultUnlockedInProcess || screenLockedSinceUnlock;
    }
    /** Screen turning off (device lock) locks an unlocked vault so the next
     *  entry after unlocking the phone requires fingerprint/master password. */
    public static boolean shouldLockOnScreenOff(boolean vaultUnlockedInProcess) {
        return vaultUnlockedInProcess;
    }
    /** No inactivity auto-lock and no background auto-lock: only device
     *  screen lock or manual 立即锁定 locks the vault. */
    public static boolean shouldAutoLock(long idleMillis, long backgroundMillis) {
        return false;
    }
    /** Activity (re)creation restores the in-process unlocked session
     *  without auth when the device screen was not locked since unlock.
     *  MIUI/HyperOS may destroy a backgrounded Activity while the process
     *  survives; that recreation is not a lock event. Process death loses
     *  the session entirely, so cold start still authenticates once. */
    public static boolean shouldRestoreSessionOnCreate(boolean sessionUnlockedInProcess,
                                                       boolean screenLockedSinceUnlock) {
        return sessionUnlockedInProcess && !screenLockedSinceUnlock;
    }
    /** Returning to the foreground must never lock on a KeyguardManager
     *  reading alone: on MIUI isKeyguardLocked() can report true during
     *  the resume transition even though the user never locked the phone,
     *  which forced fingerprint on every switch-away-and-back. The
     *  authoritative lock signal is ACTION_SCREEN_OFF (recorded in
     *  screenLockedSinceUnlock); only that locks on resume. */
    public static boolean shouldLockOnResume(boolean keyguardLockedReading,
                                             boolean screenLockedSinceUnlock) {
        return screenLockedSinceUnlock;
    }
    /** Destroying the Activity wipes the session only when finishing
     *  (explicit exit). System reclaim of a backgrounded Activity keeps
     *  the in-process session so returning needs no fingerprint. */
    public static boolean shouldWipeSessionOnDestroy(boolean finishing) {
        return finishing;
    }

    /** Saved password no longer opens the vault (vault replaced/imported with
     *  a different master password): clear it so we don't loop. */
    public static Fallback onSavedPasswordRejected() {
        return Fallback.PASSWORD_FORM_CLEAR_SAVED;
    }
}
