package com.muse.sevenfvault;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.CancellationSignal;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.concurrent.Executor;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Hybrid unlock storage: the master password is encrypted with an Android
 *  Keystore AES-256-GCM key that requires biometric (strong) or device
 *  credential authentication for every use, and is invalidated when the
 *  fingerprint enrollment changes. Only IV + ciphertext touch disk. */
public final class QuickUnlock {
    private static final String KEY_ALIAS = "sevenfvault_quick_unlock";
    private static final String PREF_IV = "quickIv";
    private static final String PREF_CT = "quickCt";
    private static final String PREF_DECLINED = "quickDeclined";

    private QuickUnlock() {}

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("sevenfvault", Context.MODE_PRIVATE);
    }

    public static boolean hasSaved(Context ctx) {
        SharedPreferences p = prefs(ctx);
        return p.contains(PREF_IV) && p.contains(PREF_CT);
    }

    public static boolean userDeclined(Context ctx) {
        return prefs(ctx).getBoolean(PREF_DECLINED, false);
    }

    public static void setDeclined(Context ctx, boolean declined) {
        prefs(ctx).edit().putBoolean(PREF_DECLINED, declined).apply();
    }

    /** Remove saved credential and the Keystore key. */
    public static void clear(Context ctx) {
        prefs(ctx).edit().remove(PREF_IV).remove(PREF_CT).apply();
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            if (ks.containsAlias(KEY_ALIAS)) ks.deleteEntry(KEY_ALIAS);
        } catch (Exception ignored) {}
    }

    /** True when strong biometric or a device credential can authenticate. */
    public static boolean authAvailable(Context ctx) {
        try {
            BiometricManager bm = ctx.getSystemService(BiometricManager.class);
            if (bm == null) return false;
            int result;
            if (Build.VERSION.SDK_INT >= 30) {
                result = bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG
                        | BiometricManager.Authenticators.DEVICE_CREDENTIAL);
            } else {
                result = bm.canAuthenticate();
            }
            return result == BiometricManager.BIOMETRIC_SUCCESS;
        } catch (Exception e) {
            return false;
        }
    }

    private static SecretKey getOrCreateKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) {
            return (SecretKey) ks.getKey(KEY_ALIAS, null);
        }
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        KeyGenParameterSpec.Builder builder = new KeyGenParameterSpec.Builder(
                KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(true)
                .setInvalidatedByBiometricEnrollment(true);
        if (Build.VERSION.SDK_INT >= 30) {
            // Authenticate on every use, fingerprint or lock-screen credential.
            builder.setUserAuthenticationParameters(0,
                    KeyProperties.AUTH_BIOMETRIC_STRONG | KeyProperties.AUTH_DEVICE_CREDENTIAL);
        } else {
            builder.setUserAuthenticationValidityDurationSeconds(-1);
        }
        gen.init(builder.build());
        return gen.generateKey();
    }

    /** Cipher for encrypting the master password; usable only inside a
     *  successful BiometricPrompt CryptoObject callback. */
    public static Cipher encryptCipher() throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
        return cipher;
    }

    /** Cipher for decrypting the saved master password. Throws
     *  KeyPermanentlyInvalidatedException after fingerprint enrollment changes. */
    public static Cipher decryptCipher(Context ctx) throws Exception {
        String ivB64 = prefs(ctx).getString(PREF_IV, null);
        if (ivB64 == null) throw new IllegalStateException("没有已保存的凭据");
        byte[] iv = Base64.decode(ivB64, Base64.NO_WRAP);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(128, iv));
        return cipher;
    }

    /** Persist master password encrypted by the (authenticated) cipher. */
    public static void save(Context ctx, Cipher cipher, char[] masterPassword) throws Exception {
        byte[] plain = new String(masterPassword).getBytes(StandardCharsets.UTF_8);
        byte[] ct = cipher.doFinal(plain);
        prefs(ctx).edit()
                .putString(PREF_IV, Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
                .putString(PREF_CT, Base64.encodeToString(ct, Base64.NO_WRAP))
                .putBoolean(PREF_DECLINED, false)
                .apply();
    }

    /** Recover master password with the (authenticated) cipher. */
    public static char[] load(Context ctx, Cipher cipher) throws Exception {
        String ctB64 = prefs(ctx).getString(PREF_CT, null);
        if (ctB64 == null) throw new IllegalStateException("没有已保存的凭据");
        byte[] plain = cipher.doFinal(Base64.decode(ctB64, Base64.NO_WRAP));
        return new String(plain, StandardCharsets.UTF_8).toCharArray();
    }

    public interface Callback {
        void onAuthenticated(Cipher cipher);
        void onError(int errorCode, CharSequence message);
        void onFailed();
    }

    /** Show the system biometric / lock-screen prompt bound to a cipher. */
    public static void prompt(Context ctx, Executor executor, Cipher cipher,
                              String title, String subtitle, Callback cb) {
        BiometricPrompt.Builder builder = new BiometricPrompt.Builder(ctx)
                .setTitle(title)
                .setSubtitle(subtitle)
                .setConfirmationRequired(false);
        if (Build.VERSION.SDK_INT >= 30) {
            builder.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG
                    | BiometricManager.Authenticators.DEVICE_CREDENTIAL);
        } else {
            builder.setDeviceCredentialAllowed(true);
        }
        builder.build().authenticate(new BiometricPrompt.CryptoObject(cipher),
                new CancellationSignal(), executor,
                new BiometricPrompt.AuthenticationCallback() {
                    @Override public void onAuthenticationSucceeded(
                            BiometricPrompt.AuthenticationResult result) {
                        Cipher c = result.getCryptoObject() != null
                                ? result.getCryptoObject().getCipher() : cipher;
                        cb.onAuthenticated(c);
                    }
                    @Override public void onAuthenticationError(int errorCode, CharSequence msg) {
                        cb.onError(errorCode, msg);
                    }
                    @Override public void onAuthenticationFailed() {
                        cb.onFailed();
                    }
                });
    }

    public interface ActionCallback {
        void onAuthenticated();
        void onError(int errorCode, CharSequence message);
        void onFailed();
    }

    /** Show the system biometric / lock-screen prompt without a
     *  CryptoObject, to confirm a sensitive action (deleting a TOTP
     *  record). Same authenticators as unlock: BIOMETRIC_STRONG |
     *  DEVICE_CREDENTIAL. On API < 28 the framework prompt does not
     *  exist, so this reports an error and the caller falls back to
     *  the master password. */
    public static void promptForAction(Context ctx, Executor executor,
                                       String title, String subtitle,
                                       ActionCallback cb) {
        if (Build.VERSION.SDK_INT < 28) {
            cb.onError(BiometricPrompt.BIOMETRIC_ERROR_HW_NOT_PRESENT,
                    "系统版本不支持指纹验证");
            return;
        }
        BiometricPrompt.Builder builder = new BiometricPrompt.Builder(ctx)
                .setTitle(title)
                .setSubtitle(subtitle)
                .setConfirmationRequired(false);
        if (Build.VERSION.SDK_INT >= 30) {
            builder.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG
                    | BiometricManager.Authenticators.DEVICE_CREDENTIAL);
        } else {
            builder.setDeviceCredentialAllowed(true);
        }
        builder.build().authenticate(new CancellationSignal(), executor,
                new BiometricPrompt.AuthenticationCallback() {
                    @Override public void onAuthenticationSucceeded(
                            BiometricPrompt.AuthenticationResult result) {
                        cb.onAuthenticated();
                    }
                    @Override public void onAuthenticationError(int errorCode, CharSequence msg) {
                        cb.onError(errorCode, msg);
                    }
                    @Override public void onAuthenticationFailed() {
                        cb.onFailed();
                    }
                });
    }

    public static boolean isKeyInvalidated(Exception e) {
        return e instanceof KeyPermanentlyInvalidatedException;
    }
}
