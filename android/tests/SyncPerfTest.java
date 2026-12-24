import com.muse.sevenfvault.Core;
import java.io.IOException;
import java.util.*;

/** Sync speed regressions (3.9.5): unchanged tombstone/TOTP files are
 *  etag-skipped (no download, no PBKDF2 decrypt), remote directories
 *  are ensured once, and the whole-vault cloud backup is at most once
 *  a day while per-entry files still update on every sync.
 *  In-memory counting mock transport, fake data only. */
public class SyncPerfTest {
    static int passed = 0, failed = 0;
    static void check(String name, boolean cond) {
        if (cond) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name); }
    }

    static final class Mock implements Core.EntryTransport {
        final Map<String,byte[]> files = new LinkedHashMap<>();
        final Map<String,String> etags = new HashMap<>();
        final Map<String,Integer> counts = new HashMap<>();
        int counter = 0;
        void count(String k) { counts.merge(k, 1, Integer::sum); }
        int countOf(String k) { return counts.getOrDefault(k, 0); }
        void resetCounts() { counts.clear(); }
        long backupCount() {
            return files.keySet().stream()
                .filter(k -> k.startsWith("backup/vault-backup-")).count();
        }
        public synchronized List<Core.RemoteFile> list(Core.NextcloudConfig cfg, String dir) {
            count("list");
            List<Core.RemoteFile> out = new ArrayList<>();
            for (String k : files.keySet())
                if (k.startsWith(dir + "/") && k.indexOf('/', dir.length() + 1) < 0)
                    out.add(new Core.RemoteFile(k.substring(dir.length() + 1),
                        etags.getOrDefault(k, "")));
            return out;
        }
        public synchronized byte[] download(Core.NextcloudConfig cfg, String rel, String[] etag) {
            count("download");
            etag[0] = etags.getOrDefault(rel, "");
            return files.get(rel);
        }
        public synchronized String upload(Core.NextcloudConfig cfg, String rel, byte[] bytes) {
            count("upload");
            if (rel.startsWith("backup/")) count("backupUpload");
            files.put(rel, bytes);
            String etag = "\"etag" + (++counter) + "\"";
            etags.put(rel, etag);
            return etag;
        }
        public synchronized void delete(Core.NextcloudConfig cfg, String rel) {
            count("delete"); files.remove(rel); etags.remove(rel);
        }
        public synchronized void move(Core.NextcloudConfig cfg, String from, String to)
                throws Exception {
            count("move");
            if (files.containsKey(to)) throw new IOException("move dest exists");
            byte[] b = files.remove(from);
            if (b == null) throw new IOException("move source missing");
            files.put(to, b); etags.put(to, etags.remove(from));
        }
        public synchronized void ensureDir(Core.NextcloudConfig cfg, String dir) {
            count("ensureDir");
        }
    }

    static final char[] PW = "MasterPass123".toCharArray();
    static Core.NextcloudConfig cfg() {
        Core.NextcloudConfig c = new Core.NextcloudConfig();
        c.enabled = true; c.serverUrl = "https://cloud.example.com";
        c.username = "malan"; c.appPassword = "fake-app-pass";
        c.remotePath = "SevenfVault/vault.mvlt";
        return c;
    }
    static Core.Entry entry(String id, String title, String pw, String updatedAt) {
        Core.Entry e = new Core.Entry();
        e.id = id; e.title = title; e.username = "user-" + id + "@example.com";
        e.password = pw; e.category = "常用";
        e.createdAt = "2026-12-15T09:00:00Z"; e.updatedAt = updatedAt;
        return e;
    }
    static Core.TotpRecord totp(String id, String name, String updatedAt) {
        Core.TotpRecord r = new Core.TotpRecord();
        r.id = id; r.name = name; r.account = "user-" + id + "@example.com";
        r.totp = "otpauth://totp/x?secret=JBSWY3DPEHPK3PXP";
        r.createdAt = "2026-12-15T09:00:00Z"; r.updatedAt = updatedAt;
        return r;
    }
    static Core.VaultData vault() {
        Core.VaultData d = new Core.VaultData();
        d.nextcloud = cfg();
        return d;
    }

    public static void main(String[] args) throws Exception {
        check("backup name millis parse",
            Core.cloudBackupNameMillis("vault-backup-20261216-120000.mvlt") > 0
            && Core.cloudBackupNameMillis("vault-backup-junk.mvlt") == 0
            && Core.cloudBackupNameMillis("other.mvlt") == 0);

        Mock mock = new Mock();
        Core.SyncState peerState = new Core.SyncState();
        Core.VaultData peer = vault();
        for (int i = 1; i <= 4; i++)
            peer.entries.add(entry("perf000" + i, "站点" + i, "FakePw" + i + "!",
                "2026-12-15T10:00:00Z"));
        for (int i = 1; i <= 3; i++)
            peer.totps.add(totp("ptotp00" + i, "验证" + i, "2026-12-15T10:00:00Z"));
        peer = Core.syncEntries(cfg(), peer, PW, peerState, mock).data;
        check("first sync creates one whole-vault backup", mock.backupCount() == 1);
        check("dirs ensured remembered", peerState.dirsEnsured);

        // Delete one entry + one TOTP: tombstones upload at once, but
        // the whole-vault backup is throttled to once a day.
        peer.entries.removeIf(e -> e.id.equals("perf0004"));
        peer.totps.removeIf(r -> r.id.equals("ptotp003"));
        mock.resetCounts();
        peer = Core.syncEntries(cfg(), peer, PW, peerState, mock).data;
        check("delete sync uploads tombstones immediately",
            mock.files.keySet().stream().anyMatch(k -> k.startsWith("tombstones/"))
            && mock.files.keySet().stream().anyMatch(k -> k.startsWith("totp-tombstones/")));
        check("whole-vault backup throttled within a day",
            mock.backupCount() == 1 && mock.countOf("backupUpload") == 0
            && peerState.cloudBackupPending);
        check("no ensureDir after first sync", mock.countOf("ensureDir") == 0);

        // Password edit: single entry file updates immediately (old
        // version to trash), whole-vault backup still throttled.
        for (Core.Entry e : peer.entries)
            if (e.id.equals("perf0001")) {
                e.password = "FakePw1New!";
                e.updatedAt = "2026-12-16T10:00:00Z";
            }
        mock.resetCounts();
        peer = Core.syncEntries(cfg(), peer, PW, peerState, mock).data;
        check("entry edit uploads single file, backup throttled",
            mock.countOf("upload") == 1 && mock.countOf("backupUpload") == 0
            && mock.backupCount() == 1);

        // Device B downloads everything once, then a no-change sync
        // must transfer nothing: entries, TOTP and both tombstone
        // kinds are all etag-skipped (no download = no PBKDF2).
        Core.SyncState stateB = new Core.SyncState();
        Core.VaultData b = vault();
        b = Core.syncEntries(cfg(), b, PW, stateB, mock).data;
        check("device B downloaded entries+totp",
            b.entries.size() == 3 && b.totps.size() == 2);
        mock.resetCounts();
        Core.EntrySyncResult rb = Core.syncEntries(cfg(), b, PW, stateB, mock);
        b = rb.data;
        check("no-change sync downloads nothing",
            mock.countOf("download") == 0 && mock.countOf("upload") == 0
            && mock.countOf("ensureDir") == 0 && mock.countOf("list") == 4);
        check("no-change sync keeps data", b.entries.size() == 3 && b.totps.size() == 2);

        // B edits one entry: only that file uploads, backup throttled.
        for (Core.Entry e : b.entries)
            if (e.id.equals("perf0002")) {
                e.password = "FakePw2New!";
                e.updatedAt = "2026-12-16T11:00:00Z";
            }
        mock.resetCounts();
        b = Core.syncEntries(cfg(), b, PW, stateB, mock).data;
        check("B entry edit single upload, backup throttled",
            mock.countOf("upload") == 1 && mock.countOf("backupUpload") == 0
            && stateB.cloudBackupPending);

        // A day passes: the pending whole-vault backup is taken on
        // the next sync even though that round changes nothing.
        // (Age the cloud backup's file name too: a backup named today
        // would rightly count as today's one.)
        String oldStamp = java.time.format.DateTimeFormatter
            .ofPattern("yyyyMMdd-HHmmss").withZone(java.time.ZoneId.systemDefault())
            .format(java.time.Instant.now().minusSeconds(2 * 24 * 3600));
        for (String k : new ArrayList<>(mock.files.keySet()))
            if (k.startsWith("backup/vault-backup-")) {
                mock.files.put("backup/vault-backup-" + oldStamp + ".mvlt",
                    mock.files.remove(k));
                mock.etags.put("backup/vault-backup-" + oldStamp + ".mvlt",
                    mock.etags.remove(k));
            }
        stateB.lastCloudBackupAtMillis =
            System.currentTimeMillis() - Core.CLOUD_BACKUP_INTERVAL_MS - 1000;
        mock.resetCounts();
        b = Core.syncEntries(cfg(), b, PW, stateB, mock).data;
        check("pending backup taken after a day",
            mock.countOf("backupUpload") == 1 && mock.backupCount() == 2
            && !stateB.cloudBackupPending
            && mock.countOf("download") == 0);

        // Fresh device C: downloads everything (a changed round), but
        // today's whole-vault backup already exists, so no new one.
        Core.SyncState stateC = new Core.SyncState();
        Core.VaultData c = vault();
        mock.resetCounts();
        c = Core.syncEntries(cfg(), c, PW, stateC, mock).data;
        check("fresh device respects today's backup",
            c.entries.size() == 3 && mock.countOf("backupUpload") == 0
            && mock.backupCount() == 2 && stateC.lastCloudBackupAtMillis > 0);

        // New state fields survive the JSON round-trip; old JSON
        // without them still loads (first sync re-derives).
        Core.SyncState round = Core.syncStateFromJson(Core.syncStateToJson(stateB));
        check("state json roundtrip perf fields",
            round.dirsEnsured && round.lastCloudBackupAtMillis > 0
            && !round.totpEtags.isEmpty() && !round.tombstoneEtags.isEmpty()
            && !round.totpTombstoneEtags.isEmpty());
        Core.SyncState old = Core.syncStateFromJson("{\"syncHash\":\"x\"}");
        check("old state json loads", old.lastSyncedHash.equals("x")
            && old.totpEtags.isEmpty() && !old.dirsEnsured);

        System.out.println("TOTAL passed=" + passed + " failed=" + failed);
        if (failed > 0) System.exit(1);
    }
}
