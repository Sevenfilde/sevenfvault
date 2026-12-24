import com.muse.sevenfvault.Core;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Password-update logic (3.9.4): edit -> pending -> manual sync
 *  uploads the new password and MOVEs the old cloud file to trash/;
 *  re-creating a same-title+same-account entry overwrites instead of
 *  duplicating; concurrent edits during a sync are not reverted.
 *  In-memory mock transport, fake data only. */
public class UpdateLogicTest {
    static int passed = 0, failed = 0;
    static void check(String name, boolean cond) {
        if (cond) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name); }
    }

    static final class Mock implements Core.EntryTransport {
        final Map<String,byte[]> files = new LinkedHashMap<>();
        final Map<String,String> etags = new HashMap<>();
        final List<String> ops = new ArrayList<>();
        int counter = 0;
        public synchronized List<Core.RemoteFile> list(Core.NextcloudConfig cfg, String dir) {
            List<Core.RemoteFile> out = new ArrayList<>();
            for (String k : files.keySet())
                if (k.startsWith(dir + "/") && k.indexOf('/', dir.length() + 1) < 0)
                    out.add(new Core.RemoteFile(k.substring(dir.length() + 1),
                        etags.getOrDefault(k, "")));
            return out;
        }
        public synchronized byte[] download(Core.NextcloudConfig cfg, String rel, String[] etag) {
            etag[0] = etags.getOrDefault(rel, "");
            return files.get(rel);
        }
        public synchronized String upload(Core.NextcloudConfig cfg, String rel, byte[] bytes) {
            files.put(rel, bytes);
            String etag = "\"etag" + (++counter) + "\"";
            etags.put(rel, etag);
            ops.add("upload " + rel);
            return etag;
        }
        public synchronized void delete(Core.NextcloudConfig cfg, String rel) {
            files.remove(rel); etags.remove(rel); ops.add("delete " + rel);
        }
        public synchronized void move(Core.NextcloudConfig cfg, String from, String to) throws Exception {
            if (files.containsKey(to)) throw new IOException("move dest exists");
            byte[] b = files.remove(from);
            if (b == null) throw new IOException("move source missing");
            files.put(to, b); etags.put(to, etags.remove(from));
            ops.add("move " + from + " -> " + to);
        }
        public synchronized void ensureDir(Core.NextcloudConfig cfg, String dir) {}
        long trashCount() {
            return files.keySet().stream().filter(k -> k.startsWith("trash/")).count();
        }
        List<String> trashPasswords(char[] pw) throws Exception {
            List<String> out = new ArrayList<>();
            for (Map.Entry<String,byte[]> en : files.entrySet())
                if (en.getKey().startsWith("trash/")) {
                    Core.VaultData d = Core.decryptVault(en.getValue(), pw);
                    if (!d.entries.isEmpty()) out.add(d.entries.get(0).password);
                }
            return out;
        }
    }

    static final char[] PW = "MasterPass123".toCharArray();
    static Core.NextcloudConfig cfg() {
        Core.NextcloudConfig c = new Core.NextcloudConfig();
        c.enabled = true; c.serverUrl = "https://cloud.example.com";
        c.username = "malan"; c.appPassword = "app-pass-secret-xyz";
        c.remotePath = "SevenfVault/vault.mvlt";
        return c;
    }
    static Core.Entry entry(String id, String title, String user, String pw) {
        Core.Entry e = new Core.Entry();
        e.id = id; e.title = title;
        e.accounts.add(new Core.Account(user, pw));
        e.username = user; e.password = pw;
        e.category = "常用"; e.url = "https://example.com";
        e.createdAt = "2026-12-15T09:00:00Z";
        e.updatedAt = "2026-12-15T10:00:00Z";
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
    static void editPassword(Core.Entry e, String pw, String updatedAt) {
        Core.normalizeAccounts(e);
        e.accounts.get(0).password = pw;
        Core.normalizeAccounts(e);
        e.updatedAt = updatedAt;
    }
    static String cloudPassword(Mock m, String rel) throws Exception {
        Core.VaultData d = Core.decryptVault(m.files.get(rel), PW);
        return d.entries.get(0).password;
    }

    public static void main(String[] args) throws Exception {
        Core.NextcloudConfig cfg = cfg();

        // ---- 1. same title + same account: overwrite, no duplicate ----
        Core.VaultData d1 = vault(entry("id000001", "GitHub", "User@X.com", "OldPw1!"));
        find(d1, "id000001").favorite = true;
        Core.Entry cand = entry("newid999", "  github ", " user@x.com ", "NewPw2!");
        cand.category = ""; cand.url = ""; cand.favorite = false;
        Core.UpsertResult up = Core.upsertNewEntry(d1, cand);
        check("same title+account merges, no duplicate",
            up.merged && up.passwordReplaced && d1.entries.size() == 1);
        check("merge keeps id/category/favorite/url, new password",
            up.entry.id.equals("id000001") && up.entry.category.equals("常用")
            && up.entry.favorite && up.entry.url.equals("https://example.com")
            && up.entry.password.equals("NewPw2!")
            && up.entry.accounts.get(0).password.equals("NewPw2!"));

        // ---- 2. same title, different account: new account group ----
        Core.Entry cand2 = entry("newid888", "GitHub", "work@x.com", "WorkPw3!");
        cand2.category = ""; cand2.url = "";
        up = Core.upsertNewEntry(d1, cand2);
        check("same title diff account merges as account group",
            up.merged && up.accountAdded && d1.entries.size() == 1
            && up.entry.accounts.size() == 2
            && up.entry.accounts.get(1).username.equals("work@x.com"));
        // candidate matching the second group overwrites that group
        Core.Entry cand3 = entry("newid777", "GITHUB", "WORK@x.com", "WorkPw4!");
        cand3.category = ""; cand3.url = "";
        up = Core.upsertNewEntry(d1, cand3);
        check("match on later account group overwrites its password",
            up.passwordReplaced && d1.entries.size() == 1
            && up.entry.accounts.size() == 2
            && up.entry.accounts.get(1).password.equals("WorkPw4!")
            && up.entry.accounts.get(0).password.equals("NewPw2!"));
        // different title: genuinely new entry
        up = Core.upsertNewEntry(d1, entry("other001", "银行", "user@x.com", "BankPw1!"));
        check("different title creates new entry",
            !up.merged && d1.entries.size() == 2);
        // whitespace-collapsed title match
        Core.VaultData d1b = vault(entry("id000002", "My  Bank", "u@x.com", "PwA1!"));
        up = Core.upsertNewEntry(d1b, entry("newid666", "my bank", "u@x.com", "PwB2!"));
        check("title whitespace/case normalized merge",
            up.merged && d1b.entries.size() == 1
            && up.entry.password.equals("PwB2!"));

        // ---- 3. generator quick-add merges the same way ----
        Core.VaultData d2 = vault(entry("id000003", "邮箱", "me@x.com", "MailOld1!"));
        Core.UpsertResult qup = Core.quickAddEntryResult(
            d2, "邮箱", "me@x.com", "MailNew2!", "", "");
        check("quickAdd same title+account overwrites",
            qup != null && qup.merged && qup.passwordReplaced
            && d2.entries.size() == 1 && qup.entry.id.equals("id000003")
            && qup.entry.password.equals("MailNew2!"));

        // ---- 4. passwordsChanged ----
        Core.Entry base = entry("id000004", "站", "u@x.com", "Pw1!");
        Core.Entry favOnly = Core.cloneEntry(base); favOnly.favorite = true;
        Core.Entry pwDiff = Core.cloneEntry(base);
        pwDiff.accounts.get(0).password = "Pw2!"; Core.normalizeAccounts(pwDiff);
        Core.Entry accAdded = Core.cloneEntry(base);
        accAdded.accounts.add(new Core.Account("v@x.com", "Pw3!"));
        check("passwordsChanged: pw change / favorite / account added",
            Core.passwordsChanged(base, pwDiff)
            && !Core.passwordsChanged(base, favOnly)
            && Core.passwordsChanged(base, accAdded));

        // ---- 5. edit password -> pending -> manual sync -> cloud new,
        //         old file in trash, other device downloads new ----
        Mock mock = new Mock();
        Core.SyncState stateA = new Core.SyncState();
        Core.VaultData a = vault(entry("entry001", "示例站", "me@x.com", "FakeOld1!"));
        Core.EntrySyncResult r = Core.syncEntries(cfg, a, PW, stateA, mock);
        a = r.data;
        check("initial sync uploads entry",
            mock.files.containsKey("entries/示例站.mvlt")
            && cloudPassword(mock, "entries/示例站.mvlt").equals("FakeOld1!"));
        editPassword(find(a, "entry001"), "FakeNew2!", "2026-12-16T10:00:00Z");
        stateA.pendingUploads.put("entry001", Core.nowIso()); // edit saved pending
        mock.ops.clear();
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data;
        check("manual sync after edit uploads new password",
            r.uploaded >= 1
            && cloudPassword(mock, "entries/示例站.mvlt").equals("FakeNew2!"));
        check("old cloud file moved to trash with old password",
            mock.trashCount() == 1
            && mock.trashPasswords(PW).contains("FakeOld1!"));
        int moveIdx = -1, uploadIdx = -1;
        for (int i = 0; i < mock.ops.size(); i++) {
            if (mock.ops.get(i).startsWith("move entries/示例站.mvlt -> trash/")) moveIdx = i;
            if (mock.ops.get(i).equals("upload entries/示例站.mvlt")) uploadIdx = i;
        }
        check("trash MOVE happens before new upload",
            moveIdx >= 0 && uploadIdx > moveIdx);
        check("pending queue drained after manual sync",
            stateA.pendingUploads.isEmpty());
        Core.SyncState stateB = new Core.SyncState();
        Core.VaultData b = vault();
        r = Core.syncEntries(cfg, b, PW, stateB, mock); b = r.data;
        check("other device downloads new password, trash not resurrected",
            b.entries.size() == 1
            && find(b, "entry001").password.equals("FakeNew2!"));

        // ---- 6. edit without pending queue (hash detection) also
        //         trashes old and uploads new ----
        editPassword(find(a, "entry001"), "FakeNew3!", "2026-12-16T11:00:00Z");
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data;
        check("hash-detected edit uploads new + trashes previous",
            cloudPassword(mock, "entries/示例站.mvlt").equals("FakeNew3!")
            && mock.trashCount() == 2
            && mock.trashPasswords(PW).contains("FakeNew2!"));

        // ---- 7. metadata-only edit uploads without trashing ----
        find(a, "entry001").favorite = true;
        find(a, "entry001").updatedAt = "2026-12-16T12:00:00Z";
        r = Core.syncEntries(cfg, a, PW, stateA, mock); a = r.data;
        check("favorite edit uploads, no trash",
            r.uploaded >= 1 && mock.trashCount() == 2
            && cloudPassword(mock, "entries/示例站.mvlt").equals("FakeNew3!"));

        // ---- 8. poisoned state hash + pending: explicit queue wins ----
        Mock mock8 = new Mock();
        Core.SyncState state8 = new Core.SyncState();
        Core.VaultData a8 = vault(entry("entry008", "毒化站", "me@x.com", "PoisonOld1!"));
        r = Core.syncEntries(cfg, a8, PW, state8, mock8); a8 = r.data;
        editPassword(find(a8, "entry008"), "PoisonNew2!", "2026-12-16T10:00:00Z");
        // Simulate the old bug: state hash recorded for the new version
        // although it never uploaded; etag still matches the old file.
        state8.entryHashes.put("entry008", Core.entryHash(find(a8, "entry008")));
        state8.pendingUploads.put("entry008", Core.nowIso());
        r = Core.syncEntries(cfg, a8, PW, state8, mock8); a8 = r.data;
        check("poisoned hash + pending still uploads new password",
            cloudPassword(mock8, "entries/毒化站.mvlt").equals("PoisonNew2!")
            && mock8.trashPasswords(PW).contains("PoisonOld1!"));

        // ---- 9. both sides changed, remote newer, local explicitly
        //         queued: local new password wins, loser kept ----
        Mock mock9 = new Mock();
        Core.SyncState s9a = new Core.SyncState(), s9b = new Core.SyncState();
        Core.VaultData a9 = vault(entry("entry009", "冲突站", "me@x.com", "BasePw1!"));
        r = Core.syncEntries(cfg, a9, PW, s9a, mock9); a9 = r.data;
        Core.VaultData b9 = vault();
        r = Core.syncEntries(cfg, b9, PW, s9b, mock9); b9 = r.data;
        editPassword(find(b9, "entry009"), "RemotePw2!", "2026-12-16T15:00:00Z");
        r = Core.syncEntries(cfg, b9, PW, s9b, mock9); b9 = r.data;
        editPassword(find(a9, "entry009"), "LocalPw3!", "2026-12-16T14:00:00Z");
        s9a.pendingUploads.put("entry009", Core.nowIso());
        r = Core.syncEntries(cfg, a9, PW, s9a, mock9); a9 = r.data;
        check("explicit queued edit wins over newer remote",
            cloudPassword(mock9, "entries/冲突站.mvlt").equals("LocalPw3!")
            && find(a9, "entry009").password.equals("LocalPw3!"));
        check("remote loser kept as conflict copy + old file in trash",
            a9.entries.stream().anyMatch(e -> e.title.contains("冲突副本")
                && e.password.equals("RemotePw2!"))
            && mock9.trashPasswords(PW).contains("RemotePw2!"));

        // ---- 10. concurrent edits during sync are re-applied ----
        Core.VaultData baseV = vault(entry("entry010", "并发站", "me@x.com", "ConcOld1!"),
                                     entry("entry011", "待删站", "me@x.com", "DelPw1!"));
        Core.VaultData current = Core.cloneVault(baseV);
        editPassword(find(current, "entry010"), "ConcNew2!", "2026-12-16T10:00:00Z");
        current.entries.removeIf(e -> e.id.equals("entry011"));
        current.entries.add(entry("entry012", "新建站", "me@x.com", "AddPw1!"));
        Core.VaultData merged = Core.cloneVault(baseV); // sync result (pre-edit)
        Set<String> chE = new HashSet<>(), delE = new HashSet<>();
        Set<String> chT = new HashSet<>(), delT = new HashSet<>();
        int concurrent = Core.reapplyConcurrentChanges(
            baseV, current, merged, chE, delE, chT, delT);
        check("concurrent edit/add/delete re-applied over sync result",
            concurrent == 3
            && find(merged, "entry010").password.equals("ConcNew2!")
            && find(merged, "entry011") == null
            && find(merged, "entry012") != null
            && chE.contains("entry010") && chE.contains("entry012")
            && delE.contains("entry011"));
        Core.VaultData clone = Core.cloneVault(baseV);
        editPassword(find(clone, "entry010"), "ClonePw9!", "2026-12-16T11:00:00Z");
        check("cloneVault is independent of the original",
            find(baseV, "entry010").password.equals("ConcOld1!"));

        // ---- 11. skipped (undecryptable) remote: hash not poisoned,
        //          pending kept, recovery uploads new + trashes old ----
        Mock mock11 = new Mock();
        Core.SyncState s11 = new Core.SyncState();
        Core.VaultData a11 = vault(entry("entry011x", "跳过站", "me@x.com", "SkipOld1!"));
        r = Core.syncEntries(cfg, a11, PW, s11, mock11); a11 = r.data;
        byte[] goodCloud = mock11.files.get("entries/跳过站.mvlt");
        Core.VaultData foreign = vault(entry("entry011x", "跳过站", "me@x.com", "ForeignPw1!"));
        mock11.upload(cfg, "entries/跳过站.mvlt",
            Core.encryptVault(foreign, "OtherMaster9".toCharArray()));
        editPassword(find(a11, "entry011x"), "SkipNew2!", "2026-12-16T10:00:00Z");
        s11.pendingUploads.put("entry011x", Core.nowIso());
        r = Core.syncEntries(cfg, a11, PW, s11, mock11); a11 = r.data;
        check("skipped remote keeps local edit + pending, hash unpoisoned",
            r.skipped >= 1
            && find(a11, "entry011x").password.equals("SkipNew2!")
            && s11.pendingUploads.containsKey("entry011x")
            && !Core.entryHash(find(a11, "entry011x"))
                .equals(s11.entryHashes.get("entry011x")));
        mock11.files.put("entries/跳过站.mvlt", goodCloud); // cloud repaired
        r = Core.syncEntries(cfg, a11, PW, s11, mock11); a11 = r.data;
        check("after cloud repair, pending edit uploads + old trashed",
            cloudPassword(mock11, "entries/跳过站.mvlt").equals("SkipNew2!")
            && mock11.trashPasswords(PW).contains("SkipOld1!")
            && s11.pendingUploads.isEmpty());

        // ---- 12. re-created duplicate then sync: one cloud file ----
        Mock mock12 = new Mock();
        Core.SyncState s12 = new Core.SyncState();
        Core.VaultData a12 = vault(entry("entry012x", "重建站", "me@x.com", "ReOld1!"));
        r = Core.syncEntries(cfg, a12, PW, s12, mock12); a12 = r.data;
        Core.UpsertResult up12 = Core.upsertNewEntry(a12,
            entry("brandnew1", "重建站", "me@x.com", "ReNew2!"));
        s12.pendingUploads.put(up12.entry.id, Core.nowIso());
        r = Core.syncEntries(cfg, a12, PW, s12, mock12); a12 = r.data;
        long entryFiles = mock12.files.keySet().stream()
            .filter(k -> k.startsWith("entries/")).count();
        check("re-create same title+account: single cloud file, new pw, old in trash",
            entryFiles == 1 && a12.entries.size() == 1
            && cloudPassword(mock12, "entries/重建站.mvlt").equals("ReNew2!")
            && mock12.trashPasswords(PW).contains("ReOld1!"));

        // ---- 13. UI source wiring ----
        String src = Files.readString(Path.of(
            "src/com/muse/sevenfvault/MainActivity.java"));
        check("edit save goes pending, no immediate sync",
            src.contains("saveEditedEntryPending(e)")
            && src.contains("已保存，待同步（点右上角同步图标上传）"));
        check("new entry still uploads immediately",
            src.contains("saveNewEntryAndUpload(up.entry)"));
        check("sync snapshot is a deep clone",
            src.contains("Core.VaultData snapshot = Core.cloneVault(data)"));
        check("pending status wording",
            src.contains("待同步 \" + pendingCount + \" 条（点右上角同步图标上传）"));
        check("generator add-entry password copy button same row right",
            src.contains("iconButton(\"ic_copy\", \"复制密码\", false, false, 36)")
            && src.contains("addPwRow.addView(addPw); addPwRow.addView(addPwCopy)")
            && src.contains("copyWithAutoClear(addPw.getText().toString(), \"密码\")"));

        System.out.println("UpdateLogicTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
