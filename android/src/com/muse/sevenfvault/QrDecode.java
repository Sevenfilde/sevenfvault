package com.muse.sevenfvault;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.InvertedLuminanceSource;
import com.google.zxing.LuminanceSource;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;

import java.util.EnumMap;
import java.util.Map;

/** QR decoding for TOTP setup codes, via the vendored ZXing core
 *  subset (libs/zxing-core-qr-3.5.3.jar, Apache-2.0). Pure Java:
 *  the gallery path feeds ARGB pixels, the camera path feeds the
 *  Y plane of YUV_420_888 frames. Returns the decoded text, or null
 *  when no QR code is found. */
public final class QrDecode {
    private QrDecode() {}

    /** Decode from ARGB pixels (gallery image). */
    public static String decodePixels(int[] argb, int width, int height) {
        if (argb == null || width <= 0 || height <= 0
                || argb.length < width * height) return null;
        return decode(new RGBLuminanceSource(width, height, argb));
    }

    /** Decode from a planar YUV luminance plane (camera frame). The
     *  crop is the full frame; rowStride may exceed width. */
    public static String decodeYuv(byte[] yPlane, int width, int height,
                                   int rowStride) {
        if (yPlane == null || width <= 0 || height <= 0) return null;
        try {
            return decode(new PlanarYUVLuminanceSource(
                yPlane, rowStride, height, 0, 0, width, height, false));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String decode(LuminanceSource source) {
        Map<DecodeHintType,Object> hints = new EnumMap<>(DecodeHintType.class);
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        hints.put(DecodeHintType.CHARACTER_SET, "UTF-8");
        QRCodeReader reader = new QRCodeReader();
        // Normal, then inverted (white-on-dark setup codes exist).
        for (int attempt = 0; attempt < 2; attempt++) {
            LuminanceSource src = attempt == 0
                ? source : new InvertedLuminanceSource(source);
            try {
                Result result = reader.decode(
                    new BinaryBitmap(new HybridBinarizer(src)), hints);
                if (result != null && result.getText() != null
                        && !result.getText().trim().isEmpty())
                    return result.getText().trim();
            } catch (Exception notFound) {
                // fall through to inverted / null
            } finally {
                reader.reset();
            }
        }
        return null;
    }
}
