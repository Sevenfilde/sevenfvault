import com.muse.sevenfvault.Core;
import java.io.IOException;
import java.time.Instant;
import java.util.*;

/** Independent TOTP-record sync tests with an in-memory mock transport:
 *  upload/download, delete tombstone+trash, resurrection, rename, bad
 *  file isolation, offline queues, and migration inside sync.
 *  Fake data only. */
public class TotpSyncTest {
    static int passed = 0, failed = 0;
    static void check(String name, boolean cond) {
        if (cond) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name); }
    }

    static final class Mock implements Core.EntryTransport {
        final Map<String,byte[]> files = new LinkedHashMap<>();
        final Map<String,String> etags = new HashMap<>();
        final List<String> uploadLog = new ArrayList<>(), moveLog = new ArrayList<>();
        boolean offline = false;
        int counter = 0;
        void resetLogs() { uploadLog.clear(); moveLog.clear(); }
        private void gate() throws Exception { if (offline) throw new IOException("offline"); }
        public synchronized List<Core.RemoteFile> list(Core.NextcloudConfig cfg, String dir) throws Exception {
            gate();
            List<Core.RemoteFile> out = new ArrayList<>();
            for (String k : files.keySet())
                if (k.startsWith(dir + "/") && k.indexOf('/', dir.length() + 1) < 0)
                    out.add(new Core.RemoteFile(k.substring(dir.length() + 1), etags.getOrDefault(k, "")));
            return out;
        }
        public synchronized byte[] download(Core.NextcloudConfig cfg, String rel, String[] etag) throws Exception {
            gate();
            etag[0] = etags.getOrDefault(rel, "");
            return files.get(rel);
        }
        public synchronized String upload(Core.NextcloudConfig cfg, String rel, byte[] bytes) throws Exception {
            gate();
            files.put(rel, bytes);
            String etag = "\"etag" + (++counter) + "\"";
            etags.put(rel, etag);
            uploadLog.add(rel);
            return etag;
        }
        public synchronized void delete(Core.NextcloudConfig cfg, String rel) throws Exception {
            gate(); files.remove(rel); etags.remove(rel);
        }
        public synchronized void move(Core.NextcloudConfig cfg, String from, String to) throws Exception {
            gate();
            if (files.containsKey(to)) throw new IOException("move dest exists (Overwrite: F)");
            byte[] b = files.remove(from);
            if (b == null) throw new IOException("move source missing");
            files.put(to, b); etags.put(to, etags.remove(from));
            moveLog.add(from + " -> " + to);
        }
        public synchronized void ensureDir(Core.NextcloudConfig cfg, String dir) throws Exception { gate(); }
    }

    static final char[] PW = "MasterPass123".toCharArray();
    static final String URI =
        "otpauth://totp/GitHub%3Auser%40example.com?secret=JBSWY3DPEHPK3PXP"
        + "&issuer=GitHub&algorithm=SHA1&digits=6&period=30";
    static Core.NextcloudConfig cfg() {
        Core.NextcloudConfig c = new Core.NextcloudConfig();
        c.enabled = true; c.serverUrl = "https://cloud.example.com";
        c.username = "malan"; c.appPassword = "app-pass-secret-xyz";
        c.remotePath = "SevenfVault/vault.mvlt";
        return c;
    }
    static Core.TotpRecord record(String id, String name, String updatedAt) {
        Core.TotpRecord r = new Core.TotpRecord();
        r.id = id; r.name = name; r.account = "user@example.com"; r.totp = URI;
        r.createdAt = "2026-12-15T09:00:00Z"; r.updatedAt = updatedAt;
        return r;
    }
    static Core.VaultData vault(Core.TotpRecord... records) {
        Core.VaultData d = new Core.VaultData();
        d.nextcloud = cfg();
        d.totps.addAll(Arrays.asList(records));
        return d;
    }
    static Core.TotpRecord find(Core.VaultData d, String id) {
        for (Core.TotpRecord r : d.totps) if (r.id.equals(id)) return r;
        return null;
    }

    public static void main(String[] args) throws Exception {
        Core.NextcloudConfig cfg = cfg();
        Mock mock = new Mock();
        Core.SyncState stateA = new Core.SyncState();
        Core.VaultData a = vault(record("totp0001", "GitHub甲", "2026-12-15T10:00:00Z"));

        // 1. new record uploads as totp/{Name}.mvlt, Kind=totp, no config
        Core.EntrySyncResult r = Core.syncEntries(cfg, a, PW, stateA, mock);
        a = r.data;
        check("totp uploaded=1 + message counts", r.totpUploaded == 1
            && r.message.contains("TOTP 上传 1、下载 0、删除 0"));
        check("totp file by name", mock.files.containsKey("totp/GitHub甲.mvlt"));
        Core.VaultData totpFile = Core.decryptVault(mock.files.get("totp/GitHub甲.mvlt"), PW);
        check("totp file kind/single/no config/no entries", "totp".equals(totpFile.kind)
            && totpFile.totps.size() == 1 && totpFile.entries.isEmpty()
            && totpFile.nextcloud.appPassword.isEmpty()
            && totpFile.nextcloud.serverUrl.isEmpty());
        check("backup contains totps", mock.files.keySet().stream()
            .filter(k -> k.startsWith("backup/vault-backup-"))
            .anyMatch(k -> {
                try {
                    Core.VaultData bk = Core.decryptVault(mock.files.get(k), PW);
                    return bk.totps.size() == 1 && bk.totps.get(0).name.equals("GitHub甲");
                } catch (Exception e) { return false; }
            }));
        check("state totp maps recorded", stateA.totpHashes.containsKey("totp0001")
            && "GitHub甲.mvlt".equals(stateA.totpFiles.get("totp0001"))
            && stateA.pendingTotpUploads.isEmpty());

        // 2. no-change sync transfers nothing, message has no TOTP counts
        mock.resetLogs();
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data;
        check("no-change totp sync idle", r.totpUploaded == 0 && r.totpDownloaded == 0
            && r.totpDeleted == 0 && !r.message.contains("TOTP 上传")
            && mock.uploadLog.isEmpty());

        // 3. other device downloads the record
        Core.SyncState stateB = new Core.SyncState();
        Core.VaultData b = vault();
        r = Core.syncEntries(cfg, b, PW, stateB, mock); b = r.data;
        check("totp downloads to other device", r.totpDownloaded == 1
            && find(b, "totp0001") != null
            && find(b, "totp0001").totp.equals(URI));

        // 4. rename on A renames the cloud file via MOVE
        find(a, "totp0001").name = "GitHub改名";
        find(a, "totp0001").updatedAt = "2026-12-15T11:00:00Z";
        mock.resetLogs();
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data;
        check("totp rename moves cloud file", mock.files.containsKey("totp/GitHub改名.mvlt")
            && !mock.files.containsKey("totp/GitHub甲.mvlt"));
        r = Core.syncEntries(cfg, b, PW, stateB, mock); b = r.data;
        check("rename downloads to peer", find(b, "totp0001").name.equals("GitHub改名"));

        // 5. duplicate names get short-id suffix
        a.totps.add(record("totp0002", "同名", "2026-12-15T11:05:00Z"));
        a.totps.add(record("totp0003", "同名", "2026-12-15T11:06:00Z"));
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data;
        check("duplicate totp names suffixed",
            mock.files.containsKey("totp/同名 (totp0002).mvlt")
            && mock.files.containsKey("totp/同名 (totp0003).mvlt"));
        r = Core.syncEntries(cfg, b, PW, stateB, mock); b = r.data;
        check("duplicates download to peer", b.totps.size() == 3);

        // 6. delete on A: tombstone + cloud file to trash/totp-{Name}
        Core.deleteTotpRecord(a, stateA, "totp0001");
        check("delete queues pending", stateA.pendingTotpDeletions.containsKey("totp0001"));
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data;
        check("totp delete tombstone+trash", r.totpDeleted == 1
            && mock.files.containsKey("totp-tombstones/GitHub改名.mvlt")
            && !mock.files.containsKey("totp/GitHub改名.mvlt")
            && mock.files.containsKey("trash/totp-GitHub改名.mvlt")
            && stateA.pendingTotpDeletions.isEmpty()
            && stateA.knownTotpTombstones.containsKey("totp0001"));
        Core.VaultData tomb = Core.decryptVault(
            mock.files.get("totp-tombstones/GitHub改名.mvlt"), PW);
        check("totp tombstone fields", "totp-tombstone".equals(tomb.kind)
            && tomb.deletedId.equals("totp0001") && !tomb.deletedAt.isEmpty()
            && tomb.deletedTitle.equals("GitHub改名")
            && tomb.totps.isEmpty() && tomb.entries.isEmpty()
            && tomb.nextcloud.appPassword.isEmpty());
        Core.VaultData trashed = Core.decryptVault(
            mock.files.get("trash/totp-GitHub改名.mvlt"), PW);
        check("trashed totp keeps record", trashed.totps.size() == 1
            && trashed.totps.get(0).id.equals("totp0001"));
        r = Core.syncEntries(cfg, b, PW, stateB, mock); b = r.data;
        check("peer deletes local via totp tombstone", r.totpDeleted == 1
            && find(b, "totp0001") == null);
        r = Core.syncEntries(cfg, b, PW, stateB, mock); b = r.data;
        check("trash totp does not resurrect", find(b, "totp0001") == null
            && mock.files.containsKey("trash/totp-GitHub改名.mvlt"));

        // 7. resurrection: re-import the trash file on B, explicit upload
        Core.ImportEntryResult imp = Core.importDecodedEntry(b, trashed);
        check("import trashed totp added", "added".equals(imp.outcome)
            && find(b, "totp0001") != null);
        stateB.knownTotpTombstones.remove("totp0001");
        stateB.pendingTotpDeletions.remove("totp0001");
        stateB.pendingTotpUploads.put("totp0001", Core.nowIso());
        r = Core.syncEntries(cfg, b, PW, stateB, mock); b = r.data;
        check("resurrected totp uploads, tombstone cleared",
            find(b, "totp0001") != null
            && mock.files.containsKey("totp/GitHub改名.mvlt")
            && !mock.files.containsKey("totp-tombstones/GitHub改名.mvlt")
            && mock.files.containsKey("trash/totp-GitHub改名.mvlt"));
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data;
        check("peer syncs resurrected totp", find(a, "totp0001") != null);

        // 8. newer local edit beats a tombstone (no explicit queue)
        Core.deleteTotpRecord(a, stateA, "totp0002");
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data;
        find(b, "totp0002").name = "同名复活";
        find(b, "totp0002").updatedAt = Instant.now().plusSeconds(86400).toString();
        r = Core.syncEntries(cfg, b, PW, stateB, mock); b = r.data;
        check("newer totp edit beats tombstone", find(b, "totp0002") != null
            && mock.files.containsKey("totp/同名复活.mvlt")
            && mock.files.keySet().stream()
                .noneMatch(k -> k.startsWith("totp-tombstones/同名")));

        // 9. offline add/delete queues retry
        a.totps.add(record("totp0009", "离线新增", "2026-12-15T12:00:00Z"));
        mock.offline = true;
        boolean threw = false;
        try { Core.syncEntries(cfg, a, PW, stateA, mock); }
        catch (Exception e) { threw = true; }
        check("offline totp add queued", threw
            && stateA.pendingTotpUploads.containsKey("totp0009"));
        mock.offline = false;
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data;
        check("queued totp uploads on retry", mock.files.containsKey("totp/离线新增.mvlt")
            && stateA.pendingTotpUploads.isEmpty());
        Core.deleteTotpRecord(a, stateA, "totp0009");
        mock.offline = true;
        threw = false;
        try { Core.syncEntries(cfg, a, PW, stateA, mock); }
        catch (Exception e) { threw = true; }
        check("offline totp delete queued", threw
            && stateA.pendingTotpDeletions.containsKey("totp0009"));
        mock.offline = false;
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data;
        check("queued totp delete propagates", r.totpDeleted == 1
            && mock.files.containsKey("totp-tombstones/离线新增.mvlt")
            && mock.files.containsKey("trash/totp-离线新增.mvlt")
            && stateA.pendingTotpDeletions.isEmpty());

        // 10. one bad totp file is isolated, entries/records still sync
        Mock foreignMock = new Mock();
        Core.syncEntries(cfg, vault(record("foreign1", "外来TOTP", "2026-12-15T10:00:00Z")),
            "OtherPass123".toCharArray(), new Core.SyncState(), foreignMock);
        mock.files.putAll(foreignMock.files);
        mock.etags.putAll(foreignMock.etags);
        a.totps.add(record("totp0010", "本地新建", "2026-12-15T13:00:00Z"));
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data;
        check("bad totp file isolated + noted", r.skipped >= 1
            && r.message.contains("跳过") && r.message.contains("totp/外来TOTP.mvlt")
            && mock.files.containsKey("totp/本地新建.mvlt")
            && mock.files.containsKey("totp/外来TOTP.mvlt")
            && find(a, "foreign1") == null);

        // 11. all cloud files undecryptable -> password mismatch error
        Mock mockBad = new Mock();
        mockBad.files.putAll(foreignMock.files);
        mockBad.etags.putAll(foreignMock.etags);
        threw = false;
        try {
            Core.syncEntries(cfg, vault(), PW, new Core.SyncState(), mockBad);
        } catch (Core.WrongPasswordException e) { threw = true; }
        check("all-bad totp cloud reports password mismatch", threw);

        // 12. migration inside sync: remote TOTP-only entry becomes a
        // record, its entry file trashes with a tombstone; a password
        // entry is re-uploaded cleared.
        Mock mock2 = new Mock();
        Core.VaultData oldDevice = new Core.VaultData();
        oldDevice.nextcloud = cfg();
        Core.Entry onlyEntry = new Core.Entry();
        onlyEntry.id = "migonly1"; onlyEntry.title = "旧TOTP条目";
        onlyEntry.username = "user@example.com";
        onlyEntry.accounts.add(new Core.Account("user@example.com", ""));
        onlyEntry.totp = URI;
        onlyEntry.createdAt = "2026-12-14T09:00:00Z";
        onlyEntry.updatedAt = "2026-12-14T10:00:00Z";
        Core.Entry pwEntry = new Core.Entry();
        pwEntry.id = "migpw001"; pwEntry.title = "旧密码条目";
        pwEntry.username = "user@example.com"; pwEntry.password = "FakePw123!";
        pwEntry.accounts.add(new Core.Account("user@example.com", "FakePw123!"));
        pwEntry.totp = URI;
        pwEntry.createdAt = "2026-12-14T09:00:00Z";
        pwEntry.updatedAt = "2026-12-14T10:00:00Z";
        // Seed the cloud as the old version would: entry files carrying Totp.
        // (Bypass syncEntries migration by writing files directly.)
        Core.VaultData seedOnly = new Core.VaultData();
        seedOnly.kind = "entry"; seedOnly.entries.add(Core.cloneEntry(onlyEntry));
        mock2.files.put("entries/旧TOTP条目.mvlt", Core.encryptVault(seedOnly, PW));
        Core.VaultData seedPw = new Core.VaultData();
        seedPw.kind = "entry"; seedPw.entries.add(Core.cloneEntry(pwEntry));
        mock2.files.put("entries/旧密码条目.mvlt", Core.encryptVault(seedPw, PW));
        Core.SyncState stateM = new Core.SyncState();
        Core.VaultData m = vault();
        r = Core.syncEntries(cfg, m, PW, stateM, mock2); m = r.data;
        check("sync migration: totp-only entry becomes record",
            find(m, "migonly1") != null
            && m.entries.stream().noneMatch(e -> e.id.equals("migonly1"))
            && mock2.files.containsKey("totp/旧TOTP条目.mvlt")
            && !mock2.files.containsKey("entries/旧TOTP条目.mvlt")
            && mock2.files.containsKey("trash/旧TOTP条目.mvlt")
            && mock2.files.containsKey("tombstones/旧TOTP条目.mvlt"));
        Core.Entry keptPw = m.entries.stream()
            .filter(e -> e.id.equals("migpw001")).findFirst().orElse(null);
        Core.VaultData cloudPw = Core.decryptVault(
            mock2.files.get("entries/旧密码条目.mvlt"), PW);
        check("sync migration: password entry kept + cloud cleared",
            keptPw != null && keptPw.totp.isEmpty()
            && cloudPw.entries.get(0).totp.isEmpty()
            && find(m, Core.migratedTotpRecordId("migpw001")) != null
            && mock2.files.containsKey("totp/旧密码条目.mvlt"));
        r = Core.syncEntries(cfg, m, PW, stateM, mock2); m = r.data;
        check("post-migration sync stable, no duplicates", m.totps.size() == 2
            && m.entries.size() == 1 && r.totpUploaded == 0 && r.uploaded == 0);

        // 13. local pre-migration: synced TOTP-only entry removed before
        // sync registers pending deletion and trashes cloud entry.
        Mock mock3 = new Mock();
        Core.SyncState stateL = new Core.SyncState();
        Core.VaultData seedVault = new Core.VaultData();
        seedVault.kind = "entry"; seedVault.entries.add(Core.cloneEntry(onlyEntry));
        mock3.files.put("entries/旧TOTP条目.mvlt", Core.encryptVault(seedVault, PW));
        Core.VaultData localOld = new Core.VaultData();
        localOld.nextcloud = cfg();
        localOld.entries.add(Core.cloneEntry(onlyEntry));
        stateL.entryHashes.put("migonly1", Core.entryHash(onlyEntry));
        stateL.entryFiles.put("migonly1", "旧TOTP条目.mvlt");
        r = Core.syncEntries(cfg, localOld, PW, stateL, mock3); localOld = r.data;
        check("local migration sync trashes entry + uploads record",
            localOld.entries.isEmpty() && find(localOld, "migonly1") != null
            && !mock3.files.containsKey("entries/旧TOTP条目.mvlt")
            && mock3.files.containsKey("trash/旧TOTP条目.mvlt")
            && mock3.files.containsKey("tombstones/旧TOTP条目.mvlt")
            && mock3.files.containsKey("totp/旧TOTP条目.mvlt")
            && stateL.pendingDeletions.isEmpty());

        // 14. SyncState JSON roundtrip incl. totp maps
        Core.SyncState restored = Core.syncStateFromJson(Core.syncStateToJson(stateA));
        check("sync state totp roundtrip", restored.totpHashes.equals(stateA.totpHashes)
            && restored.totpFiles.equals(stateA.totpFiles)
            && restored.totpTombstoneFiles.equals(stateA.totpTombstoneFiles)
            && restored.knownTotpTombstones.equals(stateA.knownTotpTombstones)
            && restored.pendingTotpDeletions.equals(stateA.pendingTotpDeletions)
            && restored.pendingTotpUploads.equals(stateA.pendingTotpUploads));
        check("sync state old json defaults totp empty",
            Core.syncStateFromJson("{}").totpHashes.isEmpty()
            && Core.syncStateFromJson("").pendingTotpUploads.isEmpty());

        System.out.println("TotpSyncTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
