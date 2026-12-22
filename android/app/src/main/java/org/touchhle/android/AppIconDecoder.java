/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.touchhle.android;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Decodes app bundle icons (PNG, JPEG, and Apple's CgBI-compressed PNG icons found
 * in iOS 2/3/4-era IPAs that Android's BitmapFactory often cannot read).
 */
public final class AppIconDecoder {
    private static final byte[] PNG_MAGIC = new byte[]{
            (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A
    };

    private AppIconDecoder() {
    }

    public static Bitmap decodeIcon(byte[] bytes, int maxSize) {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        try {
            Bitmap bmp = decodeStandard(bytes, maxSize);
            if (bmp != null) {
                return bmp;
            }
        } catch (Throwable ignored) {
        }
        try {
            return decodeCgBi(bytes, maxSize);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Bitmap decodeStandard(byte[] bytes, int maxSize) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return null;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        int sample = 1;
        while (bounds.outWidth / sample > maxSize || bounds.outHeight / sample > maxSize) {
            sample *= 2;
        }
        opts.inSampleSize = Math.max(1, sample);
        Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
        if (bmp != null) {
            return scaleDown(bmp, maxSize);
        }
        return null;
    }

    private static Bitmap scaleDown(Bitmap bmp, int maxSize) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        if (w <= maxSize && h <= maxSize) {
            return bmp;
        }
        float scale = Math.min((float) maxSize / w, (float) maxSize / h);
        int nw = Math.max(1, Math.round(w * scale));
        int nh = Math.max(1, Math.round(h * scale));
        Bitmap scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true);
        if (scaled != bmp && bmp != null) {
            bmp.recycle();
        }
        return scaled;
    }

    private static int readIntBE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static boolean hasPngMagic(byte[] bytes) {
        if (bytes.length < 8) {
            return false;
        }
        for (int i = 0; i < 8; i++) {
            if (bytes[i] != PNG_MAGIC[i]) {
                return false;
            }
        }
        return true;
    }

    private static Bitmap decodeCgBi(byte[] bytes, int maxSize) {
        if (!hasPngMagic(bytes)) {
            return null;
        }
        int pos = 8;
        boolean isCgBi = false;
        int width = 0, height = 0, bitDepth = 0, colorType = 0;
        ByteArrayOutputStream idat = new ByteArrayOutputStream();

        while (pos + 12 <= bytes.length) {
            int len = readIntBE(bytes, pos);
            String type = new String(bytes, pos + 4, 4, StandardCharsets.US_ASCII);
            if (len < 0 || (long) pos + 12L + (long) len > (long) bytes.length) {
                break;
            }
            int dataPos = pos + 8;
            if ("CgBI".equals(type)) {
                isCgBi = true;
            } else if ("IHDR".equals(type) && len >= 13) {
                width = readIntBE(bytes, dataPos);
                height = readIntBE(bytes, dataPos + 4);
                bitDepth = bytes[dataPos + 8] & 0xFF;
                colorType = bytes[dataPos + 9] & 0xFF;
            } else if ("IDAT".equals(type)) {
                idat.write(bytes, dataPos, len);
            } else if ("IEND".equals(type)) {
                break;
            }
            pos = dataPos + len + 4; // data + 4-byte CRC
        }

        if (!isCgBi || bitDepth != 8 || (colorType != 6 && colorType != 2)) {
            return null;
        }
        if (width <= 0 || height <= 0 || width > 4096 || height > 4096) {
            return null;
        }
        int channels = (colorType == 6) ? 4 : 3;
        long strideLong = (long) width * channels;
        long expectedLong = (strideLong + 1L) * (long) height;
        if (expectedLong <= 0 || expectedLong > 256 * 1024 * 1024L) {
            return null;
        }
        int stride = (int) strideLong;
        byte[] raw = inflate(idat.toByteArray(), (int) expectedLong);
        if (raw == null || raw.length < expectedLong) {
            return null;
        }

        byte[] recon = new byte[stride * height];
        for (int y = 0; y < height; y++) {
            int rowIn = y * (stride + 1);
            int filter = raw[rowIn] & 0xFF;
            int src = rowIn + 1;
            int dst = y * stride;
            for (int x = 0; x < stride; x++) {
                int val = raw[src + x] & 0xFF;
                int left = (x >= channels) ? (recon[dst + x - channels] & 0xFF) : 0;
                int up = (y > 0) ? (recon[dst - stride + x] & 0xFF) : 0;
                int upLeft = (x >= channels && y > 0) ? (recon[dst - stride + x - channels] & 0xFF) : 0;
                int outVal;
                switch (filter) {
                    case 1:
                        outVal = val + left;
                        break;
                    case 2:
                        outVal = val + up;
                        break;
                    case 3:
                        outVal = val + ((left + up) >>> 1);
                        break;
                    case 4:
                        outVal = val + paeth(left, up, upLeft);
                        break;
                    default:
                        outVal = val;
                        break;
                }
                recon[dst + x] = (byte) (outVal & 0xFF);
            }
        }

        int[] argb = new int[width * height];
        for (int y = 0; y < height; y++) {
            int row = y * stride;
            int outRow = y * width;
            for (int x = 0; x < width; x++) {
                int p = row + x * channels;
                int b = recon[p] & 0xFF;
                int g = recon[p + 1] & 0xFF;
                int r = recon[p + 2] & 0xFF;
                int a = (channels == 4) ? (recon[p + 3] & 0xFF) : 0xFF;
                // CgBI pixels are already premultiplied BGRA; keep premultiplied.
                argb[outRow + x] = ((a & 0xFF) << 24) | ((r & 0xFF) << 16)
                        | ((g & 0xFF) << 8) | (b & 0xFF);
            }
        }
        Bitmap bmp = Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888);
        return scaleDown(bmp, maxSize);
    }

    private static byte[] inflate(byte[] compressed, int expectedLen) {
        byte[] out = tryInflate(compressed, expectedLen, false);
        if (out != null) {
            return out;
        }
        return tryInflate(compressed, expectedLen, true);
    }

    private static byte[] tryInflate(byte[] compressed, int expectedLen, boolean nowrap) {
        Inflater inflater = new Inflater(nowrap);
        try {
            inflater.setInput(compressed);
            byte[] out = new byte[expectedLen];
            int total = 0;
            while (!inflater.finished() && total < expectedLen) {
                int n = inflater.inflate(out, total, expectedLen - total);
                if (n <= 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) {
                        break;
                    }
                    break;
                }
                total += n;
            }
            if (total == expectedLen) {
                return out;
            }
            return null;
        } catch (DataFormatException e) {
            return null;
        } finally {
            inflater.end();
        }
    }

    private static int paeth(int a, int b, int c) {
        int p = a + b - c;
        int pa = Math.abs(p - a);
        int pb = Math.abs(p - b);
        int pc = Math.abs(p - c);
        if (pa <= pb && pa <= pc) {
            return a;
        } else if (pb <= pc) {
            return b;
        } else {
            return c;
        }
    }
}
