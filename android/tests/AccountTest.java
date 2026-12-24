import com.muse.sevenfvault.Core;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Multi-account tests: add/remove groups, legacy migration, sync round-trip. */
public class AccountTest {
    static int passed = 0, failed = 0;
    static void check(String name, boolean cond) {
        if (cond) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name); }
    }
    static final char[] PW = "MasterPass123".toCharArray();

    static final class Mock implements Core.EntryTransport {
        final Map<String,byte[]> files = new LinkedHashMap<>();
        final Map<String,String> etags = new HashMap<>();
        int counter = 0;
        public synchronized List<Core.RemoteFile> list(Core.NextcloudConfig cfg, String dir) {
            List<Core.RemoteFile> out = new ArrayList<>();
            for (String k : files.keySet())
                if (k.startsWith(dir + "/") && k.indexOf('/', dir.length() + 1) < 0)
                    out.add(new Core.RemoteFile(k.substring(dir.length() + 1), etags.getOrDefault(k, "")));
            return out;
        }
        public synchronized byte[] download(Core.NextcloudConfig cfg, String rel, String[] etag) {
            etag[0] = etags.getOrDefault(rel, ""); return files.get(rel);
        }
        public synchronized String upload(Core.NextcloudConfig cfg, String rel, byte[] bytes) {
            files.put(rel, bytes);
            String etag = "\"etag" + (++counter) + "\""; etags.put(rel, etag); return etag;
        }
        public synchronized void delete(Core.NextcloudConfig cfg, String rel) { files.remove(rel); etags.remove(rel); }
        public synchronized void move(Core.NextcloudConfig cfg, String from, String to) throws Exception {
            byte[] b = files.remove(from);
            if (b == null) throw new IOException("move source missing");
            files.put(to, b); etags.put(to, etags.remove(from));
        }
        public synchronized void ensureDir(Core.NextcloudConfig cfg, String dir) {}
    }

    public static void main(String[] args) throws Exception {
        // legacy single account migrates to first group
        Core.Entry legacy = new Core.Entry();
        legacy.title = "旧站"; legacy.username = "old@example.com"; legacy.password = "FakeOld1!";
        Core.normalizeAccounts(legacy);
        check("legacy migrates to group 1", legacy.accounts.size() == 1
            && legacy.accounts.get(0).username.equals("old@example.com"));

        // multi-account entry round-trips through encryption
        Core.VaultData d = new Core.VaultData();
        Core.Entry e = new Core.Entry();
        e.title = "多账号站";
        e.accounts.add(new Core.Account("a@example.com", "FakePwA1!"));
        e.accounts.add(new Core.Account("b@example.com", "FakePwB2!"));
        e.accounts.add(new Core.Account("c@example.com", "FakePwC3!"));
        Core.normalizeAccounts(e);
        check("legacy fields mirror first group",
            e.username.equals("a@example.com") && e.password.equals("FakePwA1!"));
        d.entries.add(e);
        Core.VaultData back = Core.decryptVault(Core.encryptVault(d, PW), PW);
        Core.Entry be = back.entries.get(0);
        check("three groups survive round-trip", be.accounts.size() == 3
            && be.accounts.get(2).username.equals("c@example.com")
            && be.accounts.get(1).password.equals("FakePwB2!"));

        // remove a group, clone is deep
        be.accounts.remove(1);
        Core.Entry clone = Core.cloneEntry(be);
        clone.accounts.get(0).password = "Changed!";
        check("remove group + deep clone", be.accounts.size() == 2
            && !be.accounts.get(0).password.equals("Changed!"));

        // old-format JSON (no Accounts) decrypts and migrates: simulate by
        // encrypting a vault whose entry only has legacy fields set
        Core.VaultData old = new Core.VaultData();
        Core.Entry oe = new Core.Entry();
        oe.title = "旧格式"; oe.username = "legacy@example.com"; oe.password = "FakeLegacy!";
        old.entries.add(oe);
        Core.VaultData oldBack = Core.decryptVault(Core.encryptVault(old, PW), PW);
        check("old data migrates on load", oldBack.entries.get(0).accounts.size() == 1
            && oldBack.entries.get(0).accounts.get(0).username.equals("legacy@example.com"));

        // plaintext decode text lists every group
        String text = Core.plaintextEntriesText(back);
        check("plaintext lists all groups", text.contains("a@example.com")
            && text.contains("c@example.com") && text.contains("账号1"));

        // sync round-trip: multi-account entry uploads, other device downloads
        Core.NextcloudConfig cfg = new Core.NextcloudConfig();
        cfg.enabled = true; cfg.serverUrl = "https://cloud.example.com";
        cfg.username = "malan"; cfg.appPassword = "app-pass-secret-xyz";
        cfg.remotePath = "SevenfVault/vault.mvlt";
        Mock mock = new Mock();
        Core.VaultData a = new Core.VaultData(); a.nextcloud = cfg;
        Core.Entry se = new Core.Entry();
        se.title = "同步多账号";
        se.accounts.add(new Core.Account("x@example.com", "FakePwX!"));
        se.accounts.add(new Core.Account("y@example.com", "FakePwY!"));
        Core.normalizeAccounts(se);
        a.entries.add(se);
        Core.EntrySyncResult r = Core.syncEntries(cfg, a, PW, new Core.SyncState(), mock);
        check("multi-account entry uploaded", r.uploaded == 1);
        Core.VaultData b = new Core.VaultData(); b.nextcloud = cfg;
        Core.EntrySyncResult r2 = Core.syncEntries(cfg, b, PW, new Core.SyncState(), mock);
        Core.Entry dl = r2.data.entries.isEmpty() ? null : r2.data.entries.get(0);
        check("other device downloads both groups", dl != null && dl.accounts.size() == 2
            && dl.accounts.get(1).username.equals("y@example.com")
            && dl.accounts.get(1).password.equals("FakePwY!"));

        System.out.println("AccountTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
