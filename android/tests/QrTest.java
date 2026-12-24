import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import com.muse.sevenfvault.Core;
import com.muse.sevenfvault.QrDecode;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.EnumMap;
import java.util.Map;
import javax.imageio.ImageIO;

/** QR sample tests: generate a real otpauth QR image (PNG, written to
 *  tests/render-evidence/qr-otpauth-sample.png), then decode it back
 *  through the same QrDecode path the gallery/camera use, including
 *  a scaled/rotated variant and the YUV camera-plane entry point. */
public class QrTest {
    static int passed = 0, failed = 0;
    static void check(String name, boolean cond) {
        if (cond) { passed++; System.out.println("PASS " + name); }
        else { failed++; System.out.println("FAIL " + name); }
    }

    static final String CONTENT =
        "otpauth://totp/GitHub:user%40example.com"
        + "?secret=JBSWY3DPEHPK3PXP&issuer=GitHub";

    static BufferedImage renderQr(String content, int size, boolean inverted)
            throws Exception {
        Map<EncodeHintType,Object> hints = new EnumMap<>(EncodeHintType.class);
        hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
        hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
        hints.put(EncodeHintType.MARGIN, 2);
        BitMatrix matrix = new QRCodeWriter()
            .encode(content, BarcodeFormat.QR_CODE, size, size, hints);
        BufferedImage image = new BufferedImage(size, size,
            BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < size; y++)
            for (int x = 0; x < size; x++) {
                boolean dark = matrix.get(x, y);
                if (inverted) dark = !dark;
                image.setRGB(x, y, dark ? 0xFF000000 : 0xFFFFFFFF);
            }
        return image;
    }

    static String decodeImage(BufferedImage image) {
        int w = image.getWidth(), h = image.getHeight();
        int[] pixels = image.getRGB(0, 0, w, h, null, 0, w);
        return QrDecode.decodePixels(pixels, w, h);
    }

    public static void main(String[] args) throws Exception {
        // 1. Generated otpauth QR PNG sample decodes exactly.
        BufferedImage sample = renderQr(CONTENT, 512, false);
        File evidence = new File("tests/render-evidence/qr-otpauth-sample.png");
        evidence.getParentFile().mkdirs();
        ImageIO.write(sample, "png", evidence);
        BufferedImage reread = ImageIO.read(evidence);
        check("qr png sample written + reread", reread != null
            && reread.getWidth() == 512);
        String decoded = decodeImage(reread);
        check("qr png decodes to otpauth content", CONTENT.equals(decoded));
        String[] fields = Core.totpFieldsFromQr(decoded);
        check("qr fills name + secret", fields != null
            && fields[0].equals("GitHub")
            && fields[1].contains("secret=JBSWY3DPEHPK3PXP"));

        // 2. Smaller render (gallery screenshot scale) still decodes.
        check("qr small render decodes",
            CONTENT.equals(decodeImage(renderQr(CONTENT, 240, false))));

        // 3. Rotated 90 degrees (camera held sideways).
        BufferedImage base = renderQr(CONTENT, 400, false);
        BufferedImage rotated = new BufferedImage(400, 400,
            BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = rotated.createGraphics();
        g.rotate(Math.PI / 2, 200, 200);
        g.drawImage(base, 0, 0, null);
        g.dispose();
        check("qr rotated decodes", CONTENT.equals(decodeImage(rotated)));

        // 4. Inverted (white on dark) decodes via inverted pass.
        check("qr inverted decodes",
            CONTENT.equals(decodeImage(renderQr(CONTENT, 400, true))));

        // 5. Camera YUV plane entry point (luminance only, padded stride).
        int w = 400, h = 400, stride = w + 16;
        byte[] yPlane = new byte[stride * h];
        java.util.Arrays.fill(yPlane, (byte) 0xFF);
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                int rgb = base.getRGB(x, y);
                yPlane[y * stride + x] = (byte) ((rgb & 0xFF) > 127 ? 255 : 0);
            }
        check("qr yuv plane decodes",
            CONTENT.equals(QrDecode.decodeYuv(yPlane, w, h, stride)));

        // 6. Non-QR image and blank input return null, never throw.
        BufferedImage blank = new BufferedImage(200, 200,
            BufferedImage.TYPE_INT_ARGB);
        Graphics2D bg = blank.createGraphics();
        bg.setColor(java.awt.Color.WHITE);
        bg.fillRect(0, 0, 200, 200);
        bg.dispose();
        check("blank image no qr", decodeImage(blank) == null);
        check("null/empty inputs safe", QrDecode.decodePixels(null, 0, 0) == null
            && QrDecode.decodeYuv(null, 10, 10, 10) == null);

        // 7. A QR that is not TOTP decodes but is rejected as fields.
        String other = decodeImage(renderQr("https://example.com", 320, false));
        check("non-totp qr rejected for fill", "https://example.com".equals(other)
            && Core.totpFieldsFromQr(other) == null);

        System.out.println("QrTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
