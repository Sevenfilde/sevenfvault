import com.muse.sevenfvault.Core;
import java.util.*;

/** Entry-level sync over the real WebDavTransport against a local DAV server
 *  (arg = base url, e.g. http://127.0.0.1:18080). Fake data only.
 *  Exercises PROPFIND list, PUT/GET/DELETE/MOVE/MKCOL raw-socket paths. */
public class WebDavEntryTest {
    public static void main(String[] args) throws Exception {
        Core.NextcloudConfig cfg = new Core.NextcloudConfig();
        cfg.enabled = true;
        cfg.serverUrl = args[0];
        cfg.username = " malan ";
        cfg.appPassword = " app-pass-123 ";
        cfg.remotePath = "SevenfVault/vault.mvlt";
        char[] pw = "MasterPass123".toCharArray();
        Core.WebDavTransport t = new Core.WebDavTransport();

        // Seed a legacy single file, then migrate through real HTTP.
        Core.VaultData legacy = new Core.VaultData();
        Core.Entry e1 = new Core.Entry();
        e1.id = "webdav01"; e1.title = "旧文件条目"; e1.password = "WebDavPw1!";
        e1.updatedAt = "2026-12-15T10:00:00Z";
        legacy.entries.add(e1);
        t.upload(cfg, Core.encryptVault(legacy, pw));

        Core.VaultData local = new Core.VaultData();
        local.nextcloud = cfg;
        Core.Entry e2 = new Core.Entry();
        e2.id = "webdav02"; e2.title = "本地条目"; e2.password = "WebDavPw2!";
        e2.updatedAt = "2026-12-15T11:00:00Z";
        local.entries.add(e2);
        Core.SyncState state = new Core.SyncState();
        Core.EntrySyncResult r = Core.syncEntries(cfg, local, pw, state, t);
        local = r.data;
        if (!r.migrated || local.entries.size() != 2)
            throw new AssertionError("migration over http: " + r.message);
        System.out.println("PASS webdav migration " + r.message);

        List<Core.RemoteFile> entries = t.list(cfg, "entries");
        if (entries.size() != 2) throw new AssertionError("list entries=" + entries.size());
        for (Core.RemoteFile f : entries)
            if (!f.name.endsWith(".mvlt") || f.name.contains("条目"))
                throw new AssertionError("bad remote name " + f.name);
        System.out.println("PASS webdav propfind list " + entries.size() + " files, etag=" + entries.get(0).etag);

        // No-change sync (etag skip), then delete -> tombstone over HTTP.
        r = Core.syncEntries(cfg, local, pw, state, t); local = r.data;
        if (r.uploaded != 0 || r.downloaded != 0)
            throw new AssertionError("no-change sync transferred: " + r.message);
        System.out.println("PASS webdav no-change sync " + r.message);
        local.entries.removeIf(e -> e.id.equals("webdav01"));
        r = Core.syncEntries(cfg, local, pw, state, t); local = r.data;
        List<Core.RemoteFile> tombs = t.list(cfg, "tombstones");
        if (r.deleted != 1 || tombs.size() != 1 || t.list(cfg, "entries").size() != 1)
            throw new AssertionError("delete over http: " + r.message + " tombs=" + tombs.size());
        System.out.println("PASS webdav delete+tombstone " + r.message);

        // Legacy file was renamed to a backup in the base directory.
        List<Core.RemoteFile> base = t.list(cfg, "");
        boolean backup = base.stream().anyMatch(f -> f.name.startsWith("vault-legacy-backup-"));
        boolean legacyGone = base.stream().noneMatch(f -> f.name.equals("vault.mvlt"));
        if (!backup || !legacyGone) throw new AssertionError("legacy backup rename missing");
        System.out.println("PASS webdav legacy renamed to backup");
    }
}
