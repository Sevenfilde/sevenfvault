import com.muse.sevenfvault.Core;
import java.util.*;

public class WebDavTest {
    public static void main(String[] args) throws Exception {
        Core.NextcloudConfig cfg = new Core.NextcloudConfig();
        cfg.enabled = true;
        cfg.serverUrl = args[0];
        cfg.username = " malan ";
        cfg.appPassword = " app-pass-123 "; // pasted spaces must be cleaned
        cfg.remotePath = "SevenfVault/vault.mvlt";
        Core.VaultData data = new Core.VaultData();
        Core.Entry e = new Core.Entry(); e.title = "同步测试"; e.password = "SyncPass789!";
        data.entries.add(e);
        byte[] local = Core.encryptVault(data, "MasterPass123".toCharArray());
        Core.SyncState state = new Core.SyncState();
        Core.WebDavTransport t = new Core.WebDavTransport();
        Core.SyncResult r1 = Core.sync(cfg, local, state, t);
        System.out.println("first sync: " + r1.outcome + " " + r1.message);
        if (r1.outcome != Core.SyncOutcome.REMOTE_MISSING_UPLOADED) throw new AssertionError("expected upload");
        Core.SyncResult r2 = Core.sync(cfg, local, state, t);
        System.out.println("second sync: " + r2.outcome + " " + r2.message);
        if (r2.outcome != Core.SyncOutcome.UP_TO_DATE) throw new AssertionError("expected up-to-date");
        // download raw and decrypt
        String[] etag = {""};
        byte[] remote = t.download(cfg, etag);
        Core.VaultData back = Core.decryptVault(remote, "MasterPass123".toCharArray());
        if (!back.entries.get(0).title.equals("同步测试")) throw new AssertionError("roundtrip");
        System.out.println("PASS webdav http transport upload/up-to-date/download-decrypt, etag=" + etag[0]);
        // wrong app password
        cfg.appPassword = "wrong";
        boolean authErr = false;
        try { t.download(cfg, etag); } catch (Exception ex) { authErr = ex.getMessage().contains("认证失败"); }
        if (!authErr) throw new AssertionError("expected auth error");
        System.out.println("PASS webdav wrong app password rejected");
    }
}
