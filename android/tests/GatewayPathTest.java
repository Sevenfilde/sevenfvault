import com.muse.sevenfvault.Core;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;

/** 3.9.8: legacy/directory-only remote path correction (full URL
 *  assertions, sub-directories stay under SevenfVault/) and
 *  502/503/504 gateway handling. Raw-socket integration cannot run
 *  in this sandbox (direct TCP is blocked), so the retry loop is
 *  verified by response parsing + source regression checks; the
 *  transport itself is compile-checked by build.sh. */
public class GatewayPathTest {
    static int passed = 0, failed = 0;
    static void check(String name, boolean cond) {
        if (cond) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name); }
    }
    public static void main(String[] args) throws Exception {
        check("3.9.8 MalanVault/vault.mvlt 纠正",
            Core.NextcloudConfig.normalizeRemotePath("MalanVault/vault.mvlt")
                .equals("SevenfVault/vault.mvlt"));
        check("3.9.8 旧路径保留文件名",
            Core.NextcloudConfig.normalizeRemotePath("/malanvault/custom.mvlt")
                .equals("SevenfVault/custom.mvlt"));
        check("3.9.8 目录式 SevenfVault/ 补文件名",
            Core.NextcloudConfig.normalizeRemotePath("SevenfVault/")
                .equals("SevenfVault/vault.mvlt")
            && Core.NextcloudConfig.normalizeRemotePath("SevenfVault")
                .equals("SevenfVault/vault.mvlt")
            && Core.NextcloudConfig.normalizeRemotePath("MalanVault/")
                .equals("SevenfVault/vault.mvlt")
            && Core.NextcloudConfig.normalizeRemotePath("vault.mvlt")
                .equals("SevenfVault/vault.mvlt")
            && Core.NextcloudConfig.normalizeRemotePath("MyDir/")
                .equals("MyDir/vault.mvlt"));
        check("3.9.8 自定义/空路径",
            Core.NextcloudConfig.normalizeRemotePath("MyVault/vault.mvlt")
                .equals("MyVault/vault.mvlt")
            && Core.NextcloudConfig.normalizeRemotePath("")
                .equals("SevenfVault/vault.mvlt")
            && Core.NextcloudConfig.normalizeRemotePath(null)
                .equals("SevenfVault/vault.mvlt"));

        Core.NextcloudConfig dirCfg = new Core.NextcloudConfig();
        dirCfg.serverUrl = "https://cloud.example.com";
        dirCfg.username = "admin";
        dirCfg.appPassword = "fake-app-pass";
        dirCfg.remotePath = "SevenfVault/";
        check("3.9.8 SevenfVault/ 文件URL完整路径",
            Core.buildFileUrl(dirCfg).equals(
                "https://cloud.example.com/remote.php/dav/files/admin/SevenfVault/vault.mvlt")
            && dirCfg.remotePath.equals("SevenfVault/vault.mvlt"));
        boolean subsOk = true;
        for (String sub : new String[]{"entries", "tombstones", "trash",
                "backup", "totp", "totp-tombstones"})
            subsOk &= Core.buildRelUrl(dirCfg, sub).equals(
                "https://cloud.example.com/remote.php/dav/files/admin/SevenfVault/" + sub);
        check("3.9.8 子目录URL全在SevenfVault下", subsOk);

        // Gateway responses parse with code + Retry-After intact,
        // which is what the retry loop keys on.
        for (int code : new int[]{502, 503, 504}) {
            String raw = "HTTP/1.1 " + code + " Gateway\r\nContent-Length: 0\r\n"
                + "Retry-After: 2\r\nConnection: close\r\n\r\n";
            Core.WebDavTransport.Resp r = Core.WebDavTransport.readResponse(
                new BufferedInputStream(new ByteArrayInputStream(
                    raw.getBytes(StandardCharsets.UTF_8))));
            check("3.9.8 网关响应解析 " + code,
                r.code == code && r.header("retry-after").equals("2"));
        }
        String src = Files.readString(Path.of(
            "src/com/muse/sevenfvault/Core.java"));
        check("3.9.8 网关重试3次退避源码",
            src.contains("gatewayRetryDelaysMs = {600, 1500}")
            && src.contains("code == 502 || code == 503 || code == 504")
            && src.contains("if (!isGatewayError(r.code) || attempt >= 2) return r;"));
        check("3.9.8 网关错误提示源码",
            src.contains("服务器网关错误（HTTP ")
            && src.contains("不是账号密码问题。已自动重试仍失败，请稍后重试，")
            && src.contains("并检查 Nextcloud 服务/反向代理是否正常。路径 "));
        String ui = Files.readString(Path.of(
            "src/com/muse/sevenfvault/MainActivity.java"));
        check("3.9.8 保存配置纠正路径源码",
            ui.contains("Core.NextcloudConfig.normalizeRemotePath(")
            && ui.contains("path.setText(cfg.remotePath)"));

        System.out.println("GatewayPathTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
