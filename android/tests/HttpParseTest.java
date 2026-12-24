import com.muse.sevenfvault.Core;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public class HttpParseTest {
    static int passed = 0, failed = 0;
    static void check(String name, boolean cond) {
        if (cond) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name); }
    }
    static Core.WebDavTransport.Resp parse(String raw) throws Exception {
        return Core.WebDavTransport.readResponse(
            new BufferedInputStream(new ByteArrayInputStream(raw.getBytes(StandardCharsets.UTF_8))));
    }
    public static void main(String[] args) throws Exception {
        // First sync: GET vault -> 404 (treated as remote-missing by download())
        check("parse 404", parse("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n").code == 404);
        // MKCOL creates SevenfVault dir -> 201; already exists -> 405 (both accepted by ensureParents)
        check("parse MKCOL 201", parse("HTTP/1.1 201 Created\r\nContent-Length: 0\r\n\r\n").code == 201);
        check("parse MKCOL 405 exists", parse("HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\n\r\n").code == 405);
        // PUT -> 201 with ETag
        Core.WebDavTransport.Resp put = parse("HTTP/1.1 201 Created\r\nETag: \"abc123\"\r\nContent-Length: 0\r\n\r\n");
        check("parse PUT 201 etag", put.code == 201 && put.header("etag").equals("\"abc123\""));
        // GET existing vault, chunked body (Nextcloud/Apache commonly chunk)
        Core.WebDavTransport.Resp get = parse(
            "HTTP/1.1 200 OK\r\nETag: \"e1\"\r\nTransfer-Encoding: chunked\r\n\r\n"
            + "5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n");
        check("parse chunked body", get.code == 200
            && Arrays.equals(get.body, "hello world".getBytes(StandardCharsets.UTF_8)));
        // GET with Content-Length
        Core.WebDavTransport.Resp len = parse("HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\ndata");
        check("parse content-length body", Arrays.equals(len.body, "data".getBytes(StandardCharsets.UTF_8)));
        // Auth failure surfaces as 401
        check("parse 401", parse("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\n\r\n").code == 401);
        // Keep-alive reuse (3.9.5): exact framing is reusable, a
        // Connection: close or unframed body is not. Two responses on
        // one stream parse back to back without bleeding into each other.
        check("reusable content-length", len.reusable);
        check("reusable chunked", get.reusable);
        check("not reusable connection close",
            !parse("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").reusable);
        check("not reusable unframed",
            !parse("HTTP/1.1 200 OK\r\n\r\ndata").reusable);
        check("reusable 204",
            parse("HTTP/1.1 204 No Content\r\n\r\n").reusable);
        BufferedInputStream two = new BufferedInputStream(new ByteArrayInputStream(
            ("HTTP/1.1 201 Created\r\nETag: \"x\"\r\nContent-Length: 0\r\n\r\n"
             + "HTTP/1.1 207 Multi-Status\r\nContent-Length: 2\r\n\r\nok")
            .getBytes(StandardCharsets.UTF_8)));
        Core.WebDavTransport.Resp first = Core.WebDavTransport.readResponse(two);
        Core.WebDavTransport.Resp second = Core.WebDavTransport.readResponse(two);
        check("keep-alive two responses one stream",
            first.code == 201 && first.reusable && second.code == 207
            && Arrays.equals(second.body, "ok".getBytes(StandardCharsets.UTF_8)));
        System.out.println("HttpParseTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
