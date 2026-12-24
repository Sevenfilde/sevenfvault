import com.muse.sevenfvault.Core;
import java.time.Instant;
import com.muse.sevenfvault.NavPolicy;

public class NavTest {
    static int passed = 0, failed = 0;
    static void check(String name, boolean cond) {
        if (cond) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name); }
    }
    public static void main(String[] args) {
        check("detail back -> main", NavPolicy.backAction(NavPolicy.Screen.DETAIL) == NavPolicy.BackAction.TO_MAIN);
        check("edit back -> return layer", NavPolicy.backAction(NavPolicy.Screen.EDIT) == NavPolicy.BackAction.TO_EDIT_RETURN);
        check("generator back -> vault tab", NavPolicy.backAction(NavPolicy.Screen.MAIN_GENERATOR) == NavPolicy.BackAction.TO_VAULT_TAB);
        check("settings back -> vault tab", NavPolicy.backAction(NavPolicy.Screen.MAIN_SETTINGS) == NavPolicy.BackAction.TO_VAULT_TAB);
        check("vault home back -> confirm exit", NavPolicy.backAction(NavPolicy.Screen.MAIN_VAULT) == NavPolicy.BackAction.EXIT_CONFIRM);
        check("download back -> unlock", NavPolicy.backAction(NavPolicy.Screen.DOWNLOAD) == NavPolicy.BackAction.TO_UNLOCK);
        check("unlock back -> exit", NavPolicy.backAction(NavPolicy.Screen.UNLOCK) == NavPolicy.BackAction.EXIT);
        check("no sub-screen exits directly",
            NavPolicy.backAction(NavPolicy.Screen.DETAIL) != NavPolicy.BackAction.EXIT
            && NavPolicy.backAction(NavPolicy.Screen.EDIT) != NavPolicy.BackAction.EXIT
            && NavPolicy.backAction(NavPolicy.Screen.MAIN_GENERATOR) != NavPolicy.BackAction.EXIT
            && NavPolicy.backAction(NavPolicy.Screen.MAIN_SETTINGS) != NavPolicy.BackAction.EXIT);

        Core.VaultData data = new Core.VaultData();
        Core.Entry e = Core.quickAddEntry(data, "  示例站 ", " user@x.com ", "GenPw123!", " https://x.com ", "");
        check("quickAdd creates trimmed entry", e != null && e.title.equals("示例站")
            && e.username.equals("user@x.com") && e.url.equals("https://x.com")
            && e.category.equals("") && data.entries.size() == 1);
        check("quickAdd empty title rejected", Core.quickAddEntry(data, "  ", "u", "pw", "", "") == null
            && data.entries.size() == 1);
        check("quickAdd empty password rejected", Core.quickAddEntry(data, "t", "u", "", "", "") == null
            && data.entries.size() == 1);
        Core.Entry e2 = Core.quickAddEntry(data, "第二站", "", "Pw2!", "", "常用");
        check("quickAdd custom category", e2 != null && e2.category.equals("常用") && data.entries.size() == 2);

        check("decode back -> settings tab", NavPolicy.backAction(NavPolicy.Screen.DECODE) == NavPolicy.BackAction.TO_SETTINGS_TAB);

        // decode cloud file roundtrip (fake data only)
        try {
            Core.VaultData src = new Core.VaultData();
            Core.Entry de = new Core.Entry();
            de.title = "云端示例"; de.username = "demo@x.com"; de.password = "DecodePw123!";
            de.url = "https://x.com"; de.category = "常用";
            src.entries.add(de);
            src.nextcloud.appPassword = "app-secret-xyz";
            byte[] enc = Core.encryptVault(src, "MasterPass123".toCharArray());
            String json = Core.decodeToPlaintextJson(enc, "MasterPass123".toCharArray());
            check("decode json has plaintext entry", json.contains("云端示例") && json.contains("DecodePw123!"));
            check("decode json roundtrip parse", Core.decryptVault(enc, "MasterPass123".toCharArray()).entries.size() == 1);
            String txt = Core.plaintextEntriesText(Core.decryptVault(enc, "MasterPass123".toCharArray()));
            check("decode readable text", txt.contains("共 1 条") && txt.contains("账号：demo@x.com") && txt.contains("密码：DecodePw123!"));
            boolean wrong = false;
            try { Core.decodeToPlaintextJson(enc, "WrongPass123".toCharArray()); }
            catch (Core.WrongPasswordException ex) { wrong = true; }
            check("decode wrong password rejected", wrong);
            boolean badFile = false;
            try { Core.decodeToPlaintextJson("not a vault".getBytes(java.nio.charset.StandardCharsets.UTF_8), "MasterPass123".toCharArray()); }
            catch (Exception ex) { badFile = !(ex instanceof Core.WrongPasswordException); }
            check("decode bad file explicit error", badFile);
        } catch (Exception ex) {
            check("decode tests no exception: " + ex, false);
        }

        // import decoded single entry: merge, never replace whole vault
        {
            Core.VaultData cur = new Core.VaultData();
            Core.Entry keep = new Core.Entry();
            keep.title = "已有条目"; keep.username = "keep@x.com"; keep.password = "KeepPw1!";
            keep.updatedAt = "2026-12-16T00:00:00Z";
            cur.entries.add(keep);
            Core.VaultData entryFile = new Core.VaultData();
            entryFile.kind = "entry";
            Core.Entry inc = new Core.Entry();
            inc.title = "导入条目"; inc.username = "in@x.com"; inc.password = "InPw1!";
            inc.category = "导入分类"; inc.updatedAt = "2026-12-16T01:00:00Z";
            entryFile.entries.add(inc);
            Core.ImportEntryResult r1 = Core.importDecodedEntry(cur, entryFile);
            check("import entry added, vault kept", "added".equals(r1.outcome)
                && cur.entries.size() == 2
                && cur.entries.stream().anyMatch(x -> x.title.equals("已有条目"))
                && cur.categories.contains("导入分类"));
            // same Id, incoming newer -> updated
            Core.VaultData newerFile = new Core.VaultData();
            newerFile.kind = "entry";
            Core.Entry newer = Core.cloneEntry(inc);
            newer.password = "InPw2!";
            if (!newer.accounts.isEmpty()) newer.accounts.get(0).password = "InPw2!";
            newer.updatedAt = Instant.now().plusSeconds(3600).toString();
            newerFile.entries.add(newer);
            Core.ImportEntryResult r2 = Core.importDecodedEntry(cur, newerFile);
            check("import entry newer wins", "updated".equals(r2.outcome)
                && cur.entries.size() == 2
                && cur.entries.stream().filter(x -> x.id.equals(inc.id))
                    .findFirst().get().password.equals("InPw2!"));
            // same Id, incoming older -> local kept
            Core.ImportEntryResult r3 = Core.importDecodedEntry(cur, entryFile);
            check("import entry older kept local", "kept-local".equals(r3.outcome)
                && cur.entries.stream().filter(x -> x.id.equals(inc.id))
                    .findFirst().get().password.equals("InPw2!"));
            // tombstone and whole-vault rejected for single import
            Core.VaultData tomb = new Core.VaultData();
            tomb.kind = "tombstone"; tomb.deletedId = inc.id;
            check("import tombstone rejected",
                "rejected".equals(Core.importDecodedEntry(cur, tomb).outcome)
                && cur.entries.size() == 2);
            check("import whole vault rejected as single",
                "rejected".equals(Core.importDecodedEntry(cur, new Core.VaultData()).outcome));
        }

        System.out.println("NavTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
