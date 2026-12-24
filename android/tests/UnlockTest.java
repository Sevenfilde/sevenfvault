import com.muse.sevenfvault.UnlockPolicy;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

public class UnlockTest {
    static int passed = 0, failed = 0;
    static void check(String name, boolean cond) {
        if (cond) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name); }
    }
    public static void main(String[] args) throws Exception {
        // policy: offer enable only first time, with auth, not declined
        check("offer enable first unlock", UnlockPolicy.shouldOfferEnable(false, true, false));
        check("no offer when already saved", !UnlockPolicy.shouldOfferEnable(true, true, false));
        check("no offer without auth hardware", !UnlockPolicy.shouldOfferEnable(false, false, false));
        check("no offer after declined", !UnlockPolicy.shouldOfferEnable(false, true, true));

        // policy: attempt gating
        check("attempt when saved+auth+vault", UnlockPolicy.canAttemptQuickUnlock(true, true, true));
        check("no attempt without saved", !UnlockPolicy.canAttemptQuickUnlock(false, true, true));
        check("no attempt without vault", !UnlockPolicy.canAttemptQuickUnlock(true, true, false));
        check("no attempt without auth", !UnlockPolicy.canAttemptQuickUnlock(true, false, true));

        // policy: fallback decisions
        check("cancel falls back keep saved",
            UnlockPolicy.onPromptError(UnlockPolicy.ERR_USER_CANCELED) == UnlockPolicy.Fallback.PASSWORD_FORM);
        check("lockout falls back keep saved",
            UnlockPolicy.onPromptError(UnlockPolicy.ERR_LOCKOUT) == UnlockPolicy.Fallback.PASSWORD_FORM);
        check("no biometrics clears saved",
            UnlockPolicy.onPromptError(UnlockPolicy.ERR_NO_BIOMETRICS) == UnlockPolicy.Fallback.PASSWORD_FORM_CLEAR_SAVED);
        check("key invalidated clears saved",
            UnlockPolicy.onKeyInvalidated() == UnlockPolicy.Fallback.PASSWORD_FORM_CLEAR_SAVED);
        check("saved password rejected clears saved",
            UnlockPolicy.onSavedPasswordRejected() == UnlockPolicy.Fallback.PASSWORD_FORM_CLEAR_SAVED);

        // credential storage crypto mirror: AES-256-GCM, only iv+ct persisted
        KeyGenerator gen = KeyGenerator.getInstance("AES");
        gen.init(256);
        SecretKey key = gen.generateKey();
        Cipher enc = Cipher.getInstance("AES/GCM/NoPadding");
        enc.init(Cipher.ENCRYPT_MODE, key);
        String master = "MasterPass123";
        byte[] ct = enc.doFinal(master.getBytes(StandardCharsets.UTF_8));
        String storedIv = Base64.getEncoder().encodeToString(enc.getIV());
        String storedCt = Base64.getEncoder().encodeToString(ct);
        check("stored credential has no plaintext", !storedCt.contains(master) && !storedIv.contains(master));
        Cipher dec = Cipher.getInstance("AES/GCM/NoPadding");
        dec.init(Cipher.DECRYPT_MODE, key,
            new GCMParameterSpec(128, Base64.getDecoder().decode(storedIv)));
        String back = new String(dec.doFinal(Base64.getDecoder().decode(storedCt)), StandardCharsets.UTF_8);
        check("credential roundtrip", back.equals(master));

        // tampered stored credential rejected
        byte[] bad = Base64.getDecoder().decode(storedCt);
        bad[0] ^= 1;
        boolean rejected = false;
        try {
            Cipher d2 = Cipher.getInstance("AES/GCM/NoPadding");
            d2.init(Cipher.DECRYPT_MODE, key,
                new GCMParameterSpec(128, Base64.getDecoder().decode(storedIv)));
            d2.doFinal(bad);
        } catch (Exception e) { rejected = true; }
        check("tampered credential rejected", rejected);

        // random IV each save
        Cipher enc2 = Cipher.getInstance("AES/GCM/NoPadding");
        enc2.init(Cipher.ENCRYPT_MODE, key);
        check("random iv per save", !java.util.Arrays.equals(enc.getIV(), enc2.getIV()));

        // session policy: fingerprint only after device screen lock
        check("no re-auth when unlocked and no screen lock",
            !UnlockPolicy.shouldRequireAuthOnEnter(true, false));
        check("re-auth after screen lock",
            UnlockPolicy.shouldRequireAuthOnEnter(true, true));
        check("re-auth on cold start / manual lock",
            UnlockPolicy.shouldRequireAuthOnEnter(false, false));
        check("screen off locks unlocked vault", UnlockPolicy.shouldLockOnScreenOff(true));
        check("screen off no-op when already locked", !UnlockPolicy.shouldLockOnScreenOff(false));
        check("no inactivity/background auto-lock",
            !UnlockPolicy.shouldAutoLock(999_999_999L, 999_999_999L));

        // switch away and back without screen lock: never fingerprint
        check("resume keyguard misreading alone never locks",
            !UnlockPolicy.shouldLockOnResume(true, false));
        check("resume without screen lock never locks",
            !UnlockPolicy.shouldLockOnResume(false, false));
        check("resume after real screen lock locks",
            UnlockPolicy.shouldLockOnResume(false, true));
        check("resume after screen lock + keyguard locks",
            UnlockPolicy.shouldLockOnResume(true, true));
        // Activity recreation (MIUI reclaim) with live process session
        check("recreated activity restores unlocked session",
            UnlockPolicy.shouldRestoreSessionOnCreate(true, false));
        check("recreated activity after screen lock requires auth",
            !UnlockPolicy.shouldRestoreSessionOnCreate(true, true));
        check("cold start (process killed) requires auth",
            !UnlockPolicy.shouldRestoreSessionOnCreate(false, false));
        check("destroy by system reclaim keeps session",
            !UnlockPolicy.shouldWipeSessionOnDestroy(false));
        check("destroy by explicit exit wipes session",
            UnlockPolicy.shouldWipeSessionOnDestroy(true));

        System.out.println("UnlockTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
