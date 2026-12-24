import com.muse.sevenfvault.Core;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public class TestMain {
    static int passed = 0, failed = 0;
    static void check(String name, boolean cond) {
        if (cond) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name); }
    }
    static final class MockTransport implements Core.Transport {
        byte[] remote; boolean authFail = false; int uploads = 0;
        public byte[] download(Core.NextcloudConfig cfg, String[] etag) throws Exception {
            if (authFail) throw new java.io.IOException("Nextcloud 认证失败：检查用户名和应用密码");
            etag[0] = "\"etag1\"";
            return remote;
        }
        public String upload(Core.NextcloudConfig cfg, byte[] bytes) { uploads++; remote = bytes; return "\"etag2\""; }
    }
    public static void main(String[] args) throws Exception {
        // PBKDF2 known vector (RFC 7914-ish): P=password S=salt c=1 dkLen=32
        byte[] dk = Core.pbkdf2("password".toCharArray(), "salt".getBytes(StandardCharsets.UTF_8), 1, 32);
        StringBuilder hex = new StringBuilder();
        for (byte b : dk) hex.append(String.format("%02x", b));
        check("pbkdf2 vector", hex.toString().equals("120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b"));

        Core.VaultData data = new Core.VaultData();
        Core.Entry e = new Core.Entry();
        e.title = "示例邮箱"; e.username = "demo@example.com"; e.password = "FakeDemo123!";
        e.url = "https://example.com"; e.category = "常用"; e.tags.add("重要"); e.favorite = true;
        data.entries.add(e);
        data.nextcloud.enabled = true;
        data.nextcloud.serverUrl = "https://cloud.example.com";
        data.nextcloud.username = "malan";
        data.nextcloud.appPassword = "app-pass-secret-xyz";
        char[] master = "MasterPass123".toCharArray();

        byte[] enc = Core.encryptVault(data, master);
        String encStr = new String(enc, StandardCharsets.UTF_8);
        check("ciphertext no plaintext password", !encStr.contains("FakeDemo123"));
        check("ciphertext no plaintext title", !encStr.contains("示例邮箱"));
        check("ciphertext no nextcloud app password", !encStr.contains("app-pass-secret"));
        check("envelope magic", encStr.contains("MALANVAULT1"));
        check("envelope iterations 600k", encStr.contains("600000"));

        Core.VaultData back = Core.decryptVault(enc, master);
        check("roundtrip entries", back.entries.size() == 1 && back.entries.get(0).password.equals("FakeDemo123!"));
        check("roundtrip tags/favorite", back.entries.get(0).favorite && back.entries.get(0).tags.contains("重要"));
        check("roundtrip nextcloud", back.nextcloud.appPassword.equals("app-pass-secret-xyz")
            && back.nextcloud.remotePath.equals("SevenfVault/vault.mvlt"));

        boolean wrongRejected = false;
        try { Core.decryptVault(enc, "WrongPass123".toCharArray()); }
        catch (Core.WrongPasswordException ex) { wrongRejected = true; }
        check("wrong master rejected", wrongRejected);

        byte[] enc2 = Core.encryptVault(data, master);
        check("random salt/nonce differ", !Arrays.equals(enc, enc2));

        // tamper
        String tampered = encStr.replaceFirst("\"Ciphertext\": ?\"[A-Za-z0-9+/]", "\"Ciphertext\":\"A");
        if (tampered.equals(encStr)) tampered = encStr.replace("MALANVAULT1", "MALANVAULT1");
        boolean tamperRejected = false;
        try { Core.decryptVault(tampered.getBytes(StandardCharsets.UTF_8), master); }
        catch (Exception ex) { tamperRejected = true; }
        check("tampered ciphertext rejected", tamperRejected);

        // CRUD-ish on model
        Core.Entry e2 = new Core.Entry(); e2.title = "银行"; e2.password = "x";
        data.entries.add(e2);
        data.entries.removeIf(x -> x.title.equals("银行"));
        check("crud add/remove", data.entries.size() == 1);

        // generator
        boolean genOk = true;
        for (int i = 0; i < 50; i++) {
            String pw = Core.generatePassword(20, true, true, true, true);
            if (pw.length() != 20) genOk = false;
            boolean hasU=false,hasL=false,hasD=false,hasS=false;
            for (char c : pw.toCharArray()) {
                if (Character.isUpperCase(c)) hasU = true;
                else if (Character.isLowerCase(c)) hasL = true;
                else if (Character.isDigit(c)) hasD = true;
                else hasS = true;
            }
            if (!(hasU && hasL && hasD && hasS)) genOk = false;
        }
        check("generator length+charsets x50", genOk);
        check("strength label", Core.strengthLabel("aB3!xY9#qW7$zK2&").equals("很强") || Core.strengthLabel("aB3!xY9#qW7$zK2&").equals("强"));

        // merge: newer wins
        Core.VaultData local = new Core.VaultData(), remote = new Core.VaultData();
        Core.Entry a = new Core.Entry(); a.id = "id1"; a.title = "本地新"; a.updatedAt = "2026-12-16T10:00:00Z";
        Core.Entry b = new Core.Entry(); b.id = "id1"; b.title = "远程旧"; b.updatedAt = "2026-12-15T10:00:00Z";
        Core.Entry cOnly = new Core.Entry(); cOnly.id = "id2"; cOnly.title = "远程独有";
        local.entries.add(a); remote.entries.add(b); remote.entries.add(cOnly);
        Core.VaultData merged = Core.merge(local, remote);
        check("merge newer wins + union", merged.entries.size() == 2
            && merged.entries.stream().anyMatch(x -> x.title.equals("本地新")));

        // sync scenarios with mock
        Core.NextcloudConfig cfg = data.nextcloud;
        byte[] localBytes = enc;
        // 1 remote missing -> upload
        MockTransport m1 = new MockTransport();
        Core.SyncState s1 = new Core.SyncState();
        Core.SyncResult r1 = Core.sync(cfg, localBytes, s1, m1);
        check("sync remote-missing upload", r1.outcome == Core.SyncOutcome.REMOTE_MISSING_UPLOADED && m1.uploads == 1);
        // 2 up to date
        Core.SyncResult r2 = Core.sync(cfg, localBytes, s1, m1);
        check("sync up-to-date", r2.outcome == Core.SyncOutcome.UP_TO_DATE);
        // 3 local changed -> upload
        byte[] local2 = Core.encryptVault(data, master);
        Core.SyncResult r3 = Core.sync(cfg, local2, s1, m1);
        check("sync local upload", r3.outcome == Core.SyncOutcome.UPLOADED);
        // 4 remote changed -> download
        byte[] remoteNew = Core.encryptVault(data, master);
        m1.remote = remoteNew;
        Core.SyncResult r4 = Core.sync(cfg, local2, s1, m1);
        check("sync remote download", r4.outcome == Core.SyncOutcome.DOWNLOADED && Arrays.equals(r4.remoteBytes, remoteNew));
        // 5 both changed -> conflict (state hash = remoteNew after r4; change both)
        byte[] local3 = Core.encryptVault(data, master);
        m1.remote = Core.encryptVault(data, master);
        Core.SyncResult r5 = Core.sync(cfg, local3, s1, m1);
        check("sync both-changed conflict", r5.outcome == Core.SyncOutcome.CONFLICT && r5.remoteBytes != null);
        // 6 first sync differing remote -> conflict
        MockTransport m6 = new MockTransport(); m6.remote = Core.encryptVault(data, master);
        Core.SyncResult r6 = Core.sync(cfg, localBytes, new Core.SyncState(), m6);
        check("sync first-sync conflict", r6.outcome == Core.SyncOutcome.CONFLICT);
        // 7 auth fail
        MockTransport m7 = new MockTransport(); m7.authFail = true;
        boolean authErr = false;
        try { Core.sync(cfg, localBytes, new Core.SyncState(), m7); }
        catch (Exception ex) { authErr = ex.getMessage().contains("认证失败"); }
        check("sync auth error surfaced", authErr);

        // URL building
        check("webdav url", Core.buildFileUrl(cfg).equals(
            "https://cloud.example.com/remote.php/dav/files/malan/SevenfVault/vault.mvlt"));
        Core.NextcloudConfig cfg2 = new Core.NextcloudConfig();
        cfg2.serverUrl = "cloud.example.com"; cfg2.username = "user name";
        check("webdav url https+escape", Core.buildFileUrl(cfg2).contains("https://cloud.example.com/remote.php/dav/files/user%20name/"));
        // URL normalization variants users actually paste (404 regression)
        String[][] urlCases = {
            {"https://cloud.example.com/", "https://cloud.example.com/remote.php/dav/files/malan/SevenfVault/vault.mvlt"},
            {"https://cloud.example.com/index.php", "https://cloud.example.com/remote.php/dav/files/malan/SevenfVault/vault.mvlt"},
            {"https://cloud.example.com/remote.php/dav", "https://cloud.example.com/remote.php/dav/files/malan/SevenfVault/vault.mvlt"},
            {"https://cloud.example.com/remote.php/dav/files", "https://cloud.example.com/remote.php/dav/files/malan/SevenfVault/vault.mvlt"},
            {"https://cloud.example.com/remote.php/dav/files/malan", "https://cloud.example.com/remote.php/dav/files/malan/SevenfVault/vault.mvlt"},
            {"https://cloud.example.com/remote.php/dav/files/malan/", "https://cloud.example.com/remote.php/dav/files/malan/SevenfVault/vault.mvlt"},
            {"https://cloud.example.com/remote.php/webdav", "https://cloud.example.com/remote.php/webdav/SevenfVault/vault.mvlt"},
            {"https://cloud.example.com/nextcloud", "https://cloud.example.com/nextcloud/remote.php/dav/files/malan/SevenfVault/vault.mvlt"},
        };
        for (String[] c : urlCases) {
            Core.NextcloudConfig cc = new Core.NextcloudConfig();
            cc.serverUrl = c[0]; cc.username = " malan "; cc.remotePath = " /SevenfVault/vault.mvlt ";
            check("webdav url normalize " + c[0], Core.buildFileUrl(cc).equals(c[1]));
        }

        // cross-format: file produced by Python implementation of desktop spec (arg), and write ours for Python
        if (args.length >= 2) {
            byte[] pyBytes = Files.readAllBytes(Paths.get(args[0]));
            Core.VaultData pyData = Core.decryptVault(pyBytes, master);
            check("desktop-spec (python) vault decrypts in java",
                pyData.entries.size() == 1 && pyData.entries.get(0).title.equals("跨端测试")
                && pyData.entries.get(0).password.equals("CrossPass456!"));
            Files.write(Paths.get(args[1]), enc);
        }

        System.out.println("TOTAL passed=" + passed + " failed=" + failed);
        if (failed > 0) System.exit(1);
    }
}
// (appended marker - see UnlockTest.java for hybrid unlock tests)
