import com.muse.sevenfvault.Core;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

/** Entry-level sync tests with an in-memory mock transport. Fake data only. */
public class EntrySyncTest {
    static int passed = 0, failed = 0;
    static void check(String name, boolean cond) {
        if (cond) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name); }
    }

    static final class Mock implements Core.EntryTransport {
        final Map<String,byte[]> files = new LinkedHashMap<>();
        final Map<String,String> etags = new HashMap<>();
        final List<String> uploadLog = new ArrayList<>(), moveLog = new ArrayList<>(), deleteLog = new ArrayList<>();
        boolean offline = false;
        int failUploadAt = -1, uploadAttempts = 0, counter = 0;
        void resetLogs() { uploadLog.clear(); moveLog.clear(); deleteLog.clear(); }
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
            uploadAttempts++;
            if (uploadAttempts == failUploadAt) throw new IOException("simulated upload failure");
            files.put(rel, bytes);
            String etag = "\"etag" + (++counter) + "\"";
            etags.put(rel, etag);
            uploadLog.add(rel);
            return etag;
        }
        public synchronized void delete(Core.NextcloudConfig cfg, String rel) throws Exception {
            gate(); files.remove(rel); etags.remove(rel); deleteLog.add(rel);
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
    static Core.NextcloudConfig cfg() {
        Core.NextcloudConfig c = new Core.NextcloudConfig();
        c.enabled = true; c.serverUrl = "https://cloud.example.com";
        c.username = "malan"; c.appPassword = "app-pass-secret-xyz";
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
    static Core.VaultData vault(Core.Entry... entries) {
        Core.VaultData d = new Core.VaultData();
        d.nextcloud = cfg();
        d.entries.addAll(Arrays.asList(entries));
        return d;
    }
    static Core.Entry find(Core.VaultData d, String id) {
        for (Core.Entry e : d.entries) if (e.id.equals(id)) return e;
        return null;
    }
    static boolean hasTitle(Core.VaultData d, String title) {
        for (Core.Entry e : d.entries) if (e.title.equals(title)) return true;
        return false;
    }
    static long entryFileCount(Mock m) {
        return m.files.keySet().stream().filter(k -> k.startsWith("entries/")).count();
    }

    public static void main(String[] args) throws Exception {
        Core.NextcloudConfig cfg = cfg();
        Mock mock = new Mock();
        Core.SyncState stateA = new Core.SyncState();
        Core.VaultData a = vault(entry("entry0001", "示例邮箱甲", "FakePw111!", "2026-12-15T10:00:00Z"));

        // 1. new entry uploads as a single file named by its title
        Core.EntrySyncResult r = Core.syncEntries(cfg, a, PW, stateA, mock);
        a = r.data;
        check("new entry uploaded=1", r.uploaded == 1 && r.downloaded == 0 && r.deleted == 0 && r.conflicts == 0);
        check("single entry file only", entryFileCount(mock) == 1
            && mock.files.containsKey("entries/示例邮箱甲.mvlt"));
        check("cloud backup created on change", mock.files.keySet().stream()
            .anyMatch(k -> k.startsWith("backup/vault-backup-") && k.endsWith(".mvlt")));
        Core.VaultData entryFile = Core.decryptVault(mock.files.get("entries/示例邮箱甲.mvlt"), PW);
        check("entry file kind/entry/no config", "entry".equals(entryFile.kind)
            && entryFile.entries.size() == 1
            && entryFile.nextcloud.appPassword.isEmpty() && entryFile.nextcloud.serverUrl.isEmpty()
            && !entryFile.nextcloud.enabled);
        check("message format", r.message.startsWith("已同步：上传 1、下载 0、删除 0、冲突 0"));

        // 2. second entry, then modify only one -> only that file transfers
        a.entries.add(entry("entry0002", "示例银行乙", "FakePw222!", "2026-12-15T10:05:00Z"));
        mock.resetLogs();
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data;
        check("second entry upload only itself", r.uploaded == 1
            && mock.uploadLog.stream().filter(k -> k.startsWith("entries/")).count() == 1
            && mock.uploadLog.contains("entries/示例银行乙.mvlt"));
        mock.resetLogs();
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data;
        check("no-change sync transfers nothing", r.uploaded == 0 && r.downloaded == 0
            && mock.uploadLog.isEmpty());
        find(a, "entry0001").password = "FakePw111-new!";
        find(a, "entry0001").updatedAt = "2026-12-15T11:00:00Z";
        mock.resetLogs();
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data;
        check("modify uploads only changed entry", r.uploaded == 1 && r.downloaded == 0
            && mock.uploadLog.stream().filter(k -> k.startsWith("entries/")).count() == 1
            && mock.uploadLog.contains("entries/示例邮箱甲.mvlt"));

        // 3. device B downloads remote entries; remote addition downloads
        Core.SyncState stateB = new Core.SyncState();
        Core.VaultData b = vault();
        r = Core.syncEntries(cfg, b, PW, stateB, mock); b = r.data;
        check("remote entries download to new device", r.downloaded == 2 && b.entries.size() == 2);
        a.entries.add(entry("entry0003", "示例论坛丙", "FakePw333!", "2026-12-15T11:10:00Z"));
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data;
        r = Core.syncEntries(cfg, b, PW, stateB, mock); b = r.data;
        check("remote addition downloads", r.downloaded == 1 && find(b, "entry0003") != null);

        // 4. both-side conflict, second syncer newer -> local wins + conflict copy
        find(a, "entry0001").title = "甲-A版";
        find(a, "entry0001").updatedAt = "2026-12-15T12:00:00Z";
        find(b, "entry0001").title = "甲-B版更新";
        find(b, "entry0001").updatedAt = "2026-12-15T13:00:00Z";
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data;
        r = Core.syncEntries(cfg, b, PW, stateB, mock); b = r.data;
        check("conflict newer local wins", r.conflicts == 1
            && find(b, "entry0001").title.equals("甲-B版更新"));
        check("conflict loser kept as copy", hasTitle(b, "甲-A版（冲突副本）"));
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data;
        check("winner+copy propagate to other device", r.downloaded == 2
            && find(a, "entry0001").title.equals("甲-B版更新")
            && hasTitle(a, "甲-A版（冲突副本）"));

        // 5. both-side conflict, second syncer older -> remote wins + copy
        find(a, "entry0002").title = "乙-A版更新";
        find(a, "entry0002").updatedAt = "2026-12-15T15:00:00Z";
        find(b, "entry0002").title = "乙-B版旧";
        find(b, "entry0002").updatedAt = "2026-12-15T14:00:00Z";
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data;
        r = Core.syncEntries(cfg, b, PW, stateB, mock); b = r.data;
        check("conflict newer remote wins", r.conflicts == 1
            && find(b, "entry0002").title.equals("乙-A版更新")
            && hasTitle(b, "乙-B版旧（冲突副本）"));
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data; // pick up copy

        // 6. delete propagates: tombstone created, remote entry removed, peer deletes local
        a.entries.removeIf(e -> e.id.equals("entry0003"));
        mock.resetLogs();
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data;
        check("delete creates tombstone + trashes remote entry", r.deleted == 1
            && mock.files.containsKey("tombstones/示例论坛丙.mvlt")
            && !mock.files.containsKey("entries/示例论坛丙.mvlt")
            && mock.files.containsKey("trash/示例论坛丙.mvlt")
            && !mock.deleteLog.contains("entries/示例论坛丙.mvlt")
            && stateA.pendingDeletions.isEmpty());
        Core.VaultData trashed = Core.decryptVault(mock.files.get("trash/示例论坛丙.mvlt"), PW);
        check("trashed file keeps entry content", trashed.entries.size() == 1
            && trashed.entries.get(0).id.equals("entry0003"));
        Core.VaultData tomb = Core.decryptVault(mock.files.get("tombstones/示例论坛丙.mvlt"), PW);
        check("tombstone fields", "tombstone".equals(tomb.kind)
            && tomb.deletedId.equals("entry0003") && !tomb.deletedAt.isEmpty()
            && tomb.entries.isEmpty() && tomb.nextcloud.appPassword.isEmpty());
        r = Core.syncEntries(cfg, b, PW, stateB, mock); b = r.data;
        check("remote deletion deletes local", r.deleted == 1 && find(b, "entry0003") == null);
        r = Core.syncEntries(cfg, b, PW, stateB, mock); b = r.data;
        check("trash does not resurrect", find(b, "entry0003") == null
            && !mock.files.containsKey("entries/示例论坛丙.mvlt")
            && mock.files.containsKey("trash/示例论坛丙.mvlt"));

        // 7. local edit newer than tombstone resurrects and clears tombstone
        a.entries.removeIf(e -> e.id.equals("entry0002"));
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data;
        check("second delete tombstoned by title", mock.files.containsKey("tombstones/乙-A版更新.mvlt"));
        find(b, "entry0002").title = "乙-复活版";
        find(b, "entry0002").updatedAt = Instant.now().plusSeconds(86400).toString();
        r = Core.syncEntries(cfg, b, PW, stateB, mock); b = r.data;
        check("newer local edit beats tombstone", find(b, "entry0002") != null
            && mock.files.containsKey("entries/乙-复活版.mvlt")
            && !mock.files.containsKey("tombstones/乙-A版更新.mvlt"));
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data;
        check("resurrected entry downloads back", find(a, "entry0002") != null
            && find(a, "entry0002").title.equals("乙-复活版"));

        // 8. remote edit newer than pending local deletion restores entry
        find(b, "entry0001").title = "甲-B再更新";
        find(b, "entry0001").updatedAt = Instant.now().plusSeconds(2 * 86400).toString();
        r = Core.syncEntries(cfg, b, PW, stateB, mock); b = r.data;
        a.entries.removeIf(e -> e.id.equals("entry0001"));
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data;
        check("newer remote edit beats local deletion", find(a, "entry0001") != null
            && find(a, "entry0001").title.equals("甲-B再更新")
            && stateA.pendingDeletions.isEmpty());

        // 9. offline deletion queue: pending persisted on failure, retry propagates
        a.entries.add(entry("entry0009", "示例待删丁", "FakePw999!", "2026-12-15T16:00:00Z"));
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data;
        r = Core.syncEntries(cfg, b, PW, stateB, mock); b = r.data;
        a.entries.removeIf(e -> e.id.equals("entry0009"));
        mock.offline = true;
        boolean threw = false;
        try { Core.syncEntries(cfg, a, PW, stateA, mock); }
        catch (Exception e) { threw = true; }
        check("offline sync throws + pending recorded", threw
            && stateA.pendingDeletions.containsKey("entry0009"));
        String recordedDeletedAt = stateA.pendingDeletions.get("entry0009");
        mock.offline = false;
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data;
        Core.VaultData tomb2 = Core.decryptVault(mock.files.get("tombstones/示例待删丁.mvlt"), PW);
        check("offline deletion retry uses recorded deletedAt",
            tomb2.deletedAt.equals(recordedDeletedAt) && stateA.pendingDeletions.isEmpty()
            && !mock.files.containsKey("entries/示例待删丁.mvlt"));
        r = Core.syncEntries(cfg, b, PW, stateB, mock); b = r.data;
        check("queued deletion reaches peer", find(b, "entry0009") == null);

        // 10. file names carry the title (Malan's request) but never
        // username/password
        boolean namesClean = true, titleInName = false;
        for (String k : mock.files.keySet()) {
            if (k.contains("example.com") || k.contains("FakePw")) namesClean = false;
            if (k.contains("甲")) titleInName = true;
        }
        check("remote file names contain title, no account/password", namesClean && titleInName);

        // 11. decode single entry file and tombstone file
        String entryJson = Core.decodeToPlaintextJson(mock.files.get("entries/甲-B再更新.mvlt"), PW);
        check("decode single entry json", entryJson.contains("\"Kind\": \"entry\"")
            && entryJson.contains("甲-B再更新"));
        String entryText = Core.plaintextEntriesText(
            Core.decryptVault(mock.files.get("entries/甲-B再更新.mvlt"), PW));
        check("decode single entry text", entryText.contains("单个条目文件")
            && entryText.contains("甲-B再更新"));
        String tombJson = Core.decodeToPlaintextJson(mock.files.get("tombstones/示例待删丁.mvlt"), PW);
        String tombText = Core.plaintextEntriesText(
            Core.decryptVault(mock.files.get("tombstones/示例待删丁.mvlt"), PW));
        check("decode tombstone", tombJson.contains("\"Kind\": \"tombstone\"")
            && tombText.contains("删除标记") && tombText.contains("entry0009")
            && !tombText.contains("FakePw"));

        // 12. SyncState JSON roundtrip
        Core.SyncState restored = Core.syncStateFromJson(Core.syncStateToJson(stateA));
        check("sync state json roundtrip", restored.entryHashes.equals(stateA.entryHashes)
            && restored.entryFiles.equals(stateA.entryFiles)
            && restored.tombstoneFiles.equals(stateA.tombstoneFiles)
            && restored.knownTombstones.equals(stateA.knownTombstones)
            && restored.lastStatus.equals(stateA.lastStatus));
        check("sync state empty json defaults", Core.syncStateFromJson("").entryHashes.isEmpty()
            && Core.syncStateFromJson("not json").pendingDeletions.isEmpty());

        // 13. PROPFIND parsing (Nextcloud-style, d: prefix, quoted etag entity)
        String xml = "<?xml version=\"1.0\"?><d:multistatus xmlns:d=\"DAV:\">"
            + "<d:response><d:href>/remote.php/dav/files/malan/SevenfVault/entries/</d:href>"
            + "<d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>"
            + "<d:response><d:href>/remote.php/dav/files/malan/SevenfVault/entries/abc123.mvlt</d:href>"
            + "<d:propstat><d:prop><d:getetag>&quot;etag-9&quot;</d:getetag><d:resourcetype/></d:prop></d:propstat></d:response>"
            + "<d:response><d:href>/remote.php/dav/files/malan/SevenfVault/entries/def%20456.mvlt</d:href>"
            + "<d:propstat><d:prop><d:getetag>\"etag-10\"</d:getetag></d:prop></d:propstat></d:response>"
            + "</d:multistatus>";
        List<Core.RemoteFile> listed = Core.WebDavTransport.parsePropfind(xml);
        check("propfind parse names+etags, collection skipped", listed.size() == 2
            && listed.get(0).name.equals("abc123.mvlt") && listed.get(0).etag.equals("etag-9")
            && listed.get(1).name.equals("def 456.mvlt") && listed.get(1).etag.equals("etag-10"));

        // 14. relative URL building: default base, nested base, root legacy file
        check("rel url default base", Core.buildRelUrl(cfg, "entries/x.mvlt").equals(
            "https://cloud.example.com/remote.php/dav/files/malan/SevenfVault/entries/x.mvlt"));
        Core.NextcloudConfig nested = cfg(); nested.remotePath = "a/b/vault.mvlt";
        check("rel url nested base", Core.buildRelUrl(nested, "tombstones/y.mvlt").equals(
            "https://cloud.example.com/remote.php/dav/files/malan/a/b/tombstones/y.mvlt"));
        Core.NextcloudConfig root = cfg(); root.remotePath = "vault.mvlt";
        // 3.9.8: bare file name gains the SevenfVault folder so
        // sub-directories never land at the DAV root.
        check("rel url bare file under SevenfVault", Core.buildRelUrl(root, "entries/x.mvlt").equals(
            "https://cloud.example.com/remote.php/dav/files/malan/SevenfVault/entries/x.mvlt"));

        // 15. migration: legacy single file split into entries + renamed backup
        Mock mock2 = new Mock();
        Core.VaultData legacy = vault(
            entry("legacy01", "旧条目", "LegacyPw1!", "2026-12-15T10:00:00Z"),
            entry("shared01", "旧版共享", "LegacyPw2!", "2026-12-15T10:00:00Z"));
        mock2.files.put("vault.mvlt", Core.encryptVault(legacy, PW));
        Core.SyncState stateM = new Core.SyncState();
        Core.VaultData localM = vault(
            entry("shared01", "本地新版", "LocalPw2!", "2026-12-15T11:00:00Z"),
            entry("local01", "本地独有", "LocalPw3!", "2026-12-15T11:00:00Z"));
        r = Core.syncEntries(cfg, localM, PW, stateM, mock2); localM = r.data;
        String backupKey = null;
        for (String k : mock2.files.keySet()) if (k.startsWith("vault-legacy-backup-")) backupKey = k;
        check("migration splits legacy + renames backup", r.migrated && stateM.migrated
            && !mock2.files.containsKey("vault.mvlt") && backupKey != null
            && backupKey.endsWith(".mvlt") && entryFileCount(mock2) == 4);
        check("migration merge newer wins + copy + union", r.conflicts == 1
            && hasTitle(localM, "旧条目") && hasTitle(localM, "本地新版")
            && hasTitle(localM, "本地独有") && hasTitle(localM, "旧版共享（冲突副本）"));
        check("migration backup still decryptable",
            Core.decryptVault(mock2.files.get(backupKey), PW).entries.size() == 2);
        r = Core.syncEntries(cfg, localM, PW, stateM, mock2); localM = r.data;
        check("post-migration no-change sync", r.uploaded == 0 && r.downloaded == 0 && !r.migrated);

        // 16. migration failure mid-upload is retryable, no data loss
        Mock mock3 = new Mock();
        Core.VaultData legacy3 = vault(
            entry("mig00001", "迁移甲", "MigPw111!", "2026-12-15T10:00:00Z"),
            entry("mig00002", "迁移乙", "MigPw222!", "2026-12-15T10:00:00Z"));
        mock3.files.put("vault.mvlt", Core.encryptVault(legacy3, PW));
        Core.SyncState stateM3 = new Core.SyncState();
        Core.VaultData localM3 = vault();
        mock3.failUploadAt = 2; // first entry uploads, second fails
        threw = false;
        try { Core.syncEntries(cfg, localM3, PW, stateM3, mock3); }
        catch (Exception e) { threw = true; }
        check("migration mid-failure throws, state not migrated", threw
            && !stateM3.migrated && stateM3.migrationPending
            && mock3.files.containsKey("vault.mvlt") && entryFileCount(mock3) == 1
            && stateM3.entryHashes.isEmpty());
        mock3.failUploadAt = -1;
        r = Core.syncEntries(cfg, localM3, PW, stateM3, mock3); localM3 = r.data;
        boolean backup3 = mock3.files.keySet().stream().anyMatch(k -> k.startsWith("vault-legacy-backup-"));
        check("migration retry completes", r.migrated && stateM3.migrated && !stateM3.migrationPending
            && localM3.entries.size() == 2 && entryFileCount(mock3) == 2
            && !mock3.files.containsKey("vault.mvlt") && backup3);

        // 17. first sync both sides have same id, different content, no state -> conflict
        Mock mock4 = new Mock();
        Core.SyncState stateX = new Core.SyncState();
        Core.VaultData x = vault(entry("same0001", "X版", "XPw12345!", "2026-12-15T12:00:00Z"));
        Core.syncEntries(cfg, x, PW, stateX, mock4);
        Core.SyncState stateY = new Core.SyncState();
        Core.VaultData y = vault(entry("same0001", "Y版旧", "YPw12345!", "2026-12-15T11:00:00Z"));
        r = Core.syncEntries(cfg, y, PW, stateY, mock4); y = r.data;
        check("first-sync same-id conflict newer wins + copy", r.conflicts == 1
            && find(y, "same0001").title.equals("X版") && hasTitle(y, "Y版旧（冲突副本）"));

        // 18. remote entry with different master password fails, state untouched
        Mock mock5 = new Mock();
        Core.VaultData foreign = vault(entry("foreign1", "外来条目", "ForeignPw1!", "2026-12-15T10:00:00Z"));
        // build a single-entry file under another password via a throwaway sync
        Mock tmp = new Mock();
        Core.syncEntries(cfg, foreign, "OtherPass123".toCharArray(), new Core.SyncState(), tmp);
        mock5.files.putAll(tmp.files); mock5.etags.putAll(tmp.etags);
        Core.SyncState stateF = new Core.SyncState();
        threw = false;
        try { Core.syncEntries(cfg, vault(), PW, stateF, mock5); }
        catch (Core.WrongPasswordException e) { threw = true; }
        check("foreign-password remote rejected, state untouched", threw
            && stateF.entryHashes.isEmpty());

        // 19. title file names: sanitize, duplicates, retitle rename, UUID migration
        check("sanitize illegal chars", Core.sanitizeFileTitle("a/b\\c:d*e?f\"g<h>i|j").equals("a_b_c_d_e_f_g_h_i_j"));
        check("sanitize empty/reserved/trailing", Core.sanitizeFileTitle("  ").equals("未命名")
            && Core.sanitizeFileTitle("CON").equals("CON_")
            && Core.sanitizeFileTitle("name... ").equals("name")
            && Core.sanitizeFileTitle(".hidden").equals("_hidden"));
        Mock mock6 = new Mock();
        Core.SyncState stateN = new Core.SyncState();
        Core.VaultData n = vault(
            entry("dup00001", "同名条目", "DupPw111!", "2026-12-15T10:00:00Z"),
            entry("dup00002", "同名条目", "DupPw222!", "2026-12-15T10:00:00Z"),
            entry("bad00001", "非法/字符:条目", "BadPw333!", "2026-12-15T10:00:00Z"));
        r = Core.syncEntries(cfg, n, PW, stateN, mock6); n = r.data;
        check("duplicate titles get short-id suffix", mock6.files.containsKey("entries/同名条目 (dup00001).mvlt")
            && mock6.files.containsKey("entries/同名条目 (dup00002).mvlt"));
        check("illegal chars replaced in file name", mock6.files.containsKey("entries/非法_字符_条目.mvlt"));
        find(n, "bad00001").title = "改名后的条目";
        find(n, "bad00001").updatedAt = "2026-12-15T12:00:00Z";
        mock6.resetLogs();
        r = Core.syncEntries(cfg, n, PW, stateN, mock6); n = r.data;
        check("retitle renames remote file, old gone", mock6.files.containsKey("entries/改名后的条目.mvlt")
            && !mock6.files.containsKey("entries/非法_字符_条目.mvlt"));
        n.entries.removeIf(e -> e.id.equals("dup00002"));
        r = Core.syncEntries(cfg, n, PW, stateN, mock6); n = r.data;
        check("duplicate resolved: survivor renames to plain title",
            mock6.files.containsKey("entries/同名条目.mvlt")
            && !mock6.files.containsKey("entries/同名条目 (dup00001).mvlt")
            && mock6.files.containsKey("tombstones/同名条目.mvlt"));
        // UUID-named remote file migrates to title name without re-upload
        Mock mock7 = new Mock();
        Core.Entry uuidEntry = entry("uuid0001", "旧命名条目", "UuidPw111!", "2026-12-15T10:00:00Z");
        Core.VaultData seedVault = vault(uuidEntry);
        Mock seedMock = new Mock();
        Core.syncEntries(cfg, seedVault, PW, new Core.SyncState(), seedMock);
        mock7.files.put("entries/uuid0001.mvlt", seedMock.files.get("entries/旧命名条目.mvlt"));
        mock7.etags.put("entries/uuid0001.mvlt", "\"etag-uuid\"");
        Core.SyncState stateU = new Core.SyncState();
        Core.VaultData u = vault(entry("uuid0001", "旧命名条目", "UuidPw111!", "2026-12-15T10:00:00Z"));
        r = Core.syncEntries(cfg, u, PW, stateU, mock7); u = r.data;
        check("UUID file migrates to title name via MOVE", mock7.files.containsKey("entries/旧命名条目.mvlt")
            && !mock7.files.containsKey("entries/uuid0001.mvlt")
            && mock7.moveLog.contains("entries/uuid0001.mvlt -> entries/旧命名条目.mvlt")
            && r.uploaded == 0);
        check("state records title file name", "旧命名条目.mvlt".equals(stateU.entryFiles.get("uuid0001")));

        // 20. local new entry + cloud-side other update merge, no mismatch error;
        //     one foreign-password file is isolated, not fatal
        Mock mock8 = new Mock();
        Core.SyncState stateP = new Core.SyncState();
        Core.VaultData p1 = vault(entry("peer0001", "云端条目", "PeerPw111!", "2026-12-15T10:00:00Z"));
        Core.syncEntries(cfg, p1, PW, stateP, mock8);
        // cloud updates peer entry + adds another, from "another device"
        Core.SyncState stateQ = new Core.SyncState();
        Core.VaultData q = vault(
            entry("peer0001", "云端条目", "PeerPw222!", "2026-12-15T12:00:00Z"),
            entry("peer0002", "云端新增", "PeerPw333!", "2026-12-15T12:00:00Z"));
        Core.syncEntries(cfg, q, PW, stateQ, mock8);
        // foreign-password file sitting in entries/
        Mock foreignMock = new Mock();
        Core.syncEntries(cfg, vault(entry("foreign9", "外来文件", "ForeignPw9!", "2026-12-15T10:00:00Z")),
            "OtherPass123".toCharArray(), new Core.SyncState(), foreignMock);
        mock8.files.putAll(foreignMock.files); mock8.etags.putAll(foreignMock.etags);
        // local adds a brand-new entry, then syncs
        p1.entries.add(entry("localnew1", "本地新建", "LocalNewPw1!", "2026-12-15T13:00:00Z"));
        r = Core.syncEntries(cfg, p1, PW, stateP, mock8); p1 = r.data;
        check("new upload + cloud update merge, no mismatch failure",
            mock8.files.containsKey("entries/本地新建.mvlt")
            && find(p1, "peer0001").password.equals("PeerPw222!")
            && find(p1, "peer0002") != null
            && r.skipped == 1 && r.message.contains("跳过")
            && mock8.files.containsKey("entries/外来文件.mvlt"));
        check("pending uploads cleared after sync", stateP.pendingUploads.isEmpty());
        // offline new entry stays queued, retry uploads
        p1.entries.add(entry("localnew2", "离线新建", "LocalNewPw2!", "2026-12-15T14:00:00Z"));
        mock8.offline = true;
        threw = false;
        try { Core.syncEntries(cfg, p1, PW, stateP, mock8); }
        catch (Exception e) { threw = true; }
        check("offline new entry queued", threw && stateP.pendingUploads.containsKey("localnew2"));
        mock8.offline = false;
        r = Core.syncEntries(cfg, p1, PW, stateP, mock8); p1 = r.data;
        check("queued new entry uploads on retry", mock8.files.containsKey("entries/离线新建.mvlt")
            && stateP.pendingUploads.isEmpty());
        check("etag normalize", Core.normalizeEtag("\"abc\"").equals("abc")
            && Core.normalizeEtag("W/\"abc\"").equals("abc")
            && Core.normalizeEtag("abc").equals("abc"));

        // trash name clash + backup retention/restore
        Mock mock9 = new Mock();
        Core.SyncState stateT = new Core.SyncState(), stateT2 = new Core.SyncState();
        Core.VaultData t9 = vault(entry("trash0001", "待删条目", "TrashPw1!", "2026-12-15T10:00:00Z"));
        r = Core.syncEntries(cfg, t9, PW, stateT, mock9); t9 = r.data;
        String firstBackup = mock9.files.keySet().stream()
            .filter(k -> k.startsWith("backup/vault-backup-")).findFirst().orElse("");
        byte[] firstBackupBytes = mock9.files.get(firstBackup);
        // Prefill 12 old backups and simulate a day passing (whole-vault
        // backup is at most once a day): age the recorded backup time
        // and remove today's backup file, so the next changed sync
        // takes a fresh backup and prunes to the newest 10.
        for (int i = 1; i <= 12; i++)
            mock9.files.put(String.format("backup/vault-backup-20260101-%06d.mvlt", i),
                mock9.files.values().iterator().next());
        mock9.files.remove(firstBackup);
        stateT.lastCloudBackupAtMillis =
            System.currentTimeMillis() - Core.CLOUD_BACKUP_INTERVAL_MS - 1000;
        t9.entries.clear();
        r = Core.syncEntries(cfg, t9, PW, stateT, mock9); t9 = r.data;
        long backupCount = mock9.files.keySet().stream()
            .filter(k -> k.startsWith("backup/vault-backup-")).count();
        check("delete moves entry to trash", r.deleted == 1
            && mock9.files.containsKey("trash/待删条目.mvlt")
            && !mock9.files.containsKey("entries/待删条目.mvlt"));
        check("backup retention keeps newest 10", backupCount == Core.CLOUD_BACKUP_KEEP
            && !mock9.files.containsKey("backup/vault-backup-20260101-000001.mvlt")
            && mock9.files.containsKey("backup/vault-backup-20260101-000012.mvlt"));
        // peer with the entry syncs: local deleted, trash untouched, no resurrect
        Core.VaultData peer = vault(entry("trash0001", "待删条目", "TrashPw1!", "2026-12-15T10:00:00Z"));
        r = Core.syncEntries(cfg, peer, PW, stateT2, mock9); peer = r.data;
        check("peer sync deletes local via tombstone", find(peer, "trash0001") == null);
        r = Core.syncEntries(cfg, peer, PW, stateT2, mock9); peer = r.data;
        check("peer trash no resurrect", find(peer, "trash0001") == null
            && mock9.files.containsKey("trash/待删条目.mvlt"));
        // restore from newest backup: whole-vault file decrypts to entries
        Core.VaultData restoredBackup = Core.decryptVault(firstBackupBytes, PW);
        check("backup restorable whole vault", restoredBackup.kind.isEmpty()
            && restoredBackup.entries.size() == 1
            && restoredBackup.entries.get(0).title.equals("待删条目")
            && restoredBackup.nextcloud.appPassword.isEmpty());
        check("backup plaintext decode", Core.decodeToPlaintextJson(
            firstBackupBytes, PW).contains("待删条目"));
        // delete again with same title: trash clash gets suffix, both kept
        Core.VaultData t10 = vault(entry("trash0002", "待删条目", "TrashPw2!", Instant.now().toString()));
        Core.SyncState stateT3 = new Core.SyncState();
        r = Core.syncEntries(cfg, t10, PW, stateT3, mock9); t10 = r.data;
        t10.entries.clear();
        r = Core.syncEntries(cfg, t10, PW, stateT3, mock9);
        long trashCount = mock9.files.keySet().stream()
            .filter(k -> k.startsWith("trash/")).count();
        check("trash clash keeps both copies", trashCount == 2
            && mock9.files.containsKey("trash/待删条目.mvlt"));

        // resurrect a deleted entry by importing its trash file: tombstone
        // (deletedAt newer than the entry file) must not delete it again
        Core.VaultData trashDecoded = Core.decryptVault(
            mock9.files.get("trash/待删条目.mvlt"), PW);
        Core.ImportEntryResult imp = Core.importDecodedEntry(peer, trashDecoded);
        check("import deleted entry added", "added".equals(imp.outcome)
            && find(peer, "trash0001") != null);
        stateT2.knownTombstones.remove("trash0001");
        stateT2.pendingDeletions.remove("trash0001");
        stateT2.pendingUploads.put("trash0001", Core.nowIso());
        r = Core.syncEntries(cfg, peer, PW, stateT2, mock9); peer = r.data;
        check("resurrected entry uploads, tombstone cleared",
            find(peer, "trash0001") != null
            && mock9.files.containsKey("entries/待删条目.mvlt")
            && mock9.files.keySet().stream().filter(k -> k.startsWith("tombstones/")).count() == 1
            && mock9.files.containsKey("trash/待删条目.mvlt"));
        // deleter device syncs: gets the resurrected entry back, not deleted
        r = Core.syncEntries(cfg, t9, PW, stateT, mock9); t9 = r.data;
        check("peer syncs resurrected entry", find(t9, "trash0001") != null
            && find(t9, "trash0001").password.equals("TrashPw1!"));
        r = Core.syncEntries(cfg, peer, PW, stateT2, mock9); peer = r.data;
        check("resurrected entry stays alive", find(peer, "trash0001") != null
            && mock9.files.containsKey("entries/待删条目.mvlt"));

        System.out.println("EntrySyncTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
