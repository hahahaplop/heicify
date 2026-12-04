package net.alexhome.heicify;

/**
 * Rewrites the image-size tags inside a raw EXIF block ("Exif\0\0" + TIFF) in place, so a
 * downscaled photo doesn't keep claiming the camera's original resolution (galleries read
 * PixelXDimension/PixelYDimension rather than decoding the picture).
 */
final class ExifDims {

    private static final int IMAGE_WIDTH = 0x0100, IMAGE_LENGTH = 0x0101,
            EXIF_IFD = 0x8769, PIXEL_X = 0xA002, PIXEL_Y = 0xA003;

    private ExifDims() { }

    /** Returns how many tags were updated (0 if the block isn't understood; it is then left unchanged). */
    static int patch(byte[] exif, int width, int height) {
        try {
            if (exif == null || exif.length < 14 || exif[0] != 'E' || exif[1] != 'x') return 0;
            int t = 6; // TIFF header start
            boolean le;
            if (exif[t] == 'I' && exif[t + 1] == 'I') le = true;
            else if (exif[t] == 'M' && exif[t + 1] == 'M') le = false;
            else return 0;
            int ifd0 = (int) u32(exif, t + 4, le);
            int[] changed = {0};
            int exifIfd = walk(exif, t, t + ifd0, le, width, height, changed);
            if (exifIfd > 0) walk(exif, t, t + exifIfd, le, width, height, changed);
            return changed[0];
        } catch (Throwable e) {
            return 0;
        }
    }

    /** Patches size tags in one IFD; returns the Exif sub-IFD offset if this IFD points to one. */
    private static int walk(byte[] b, int t, int ifd, boolean le, int w, int h, int[] changed) {
        if (ifd + 2 > b.length) return 0;
        int n = u16(b, ifd, le);
        int sub = 0;
        for (int i = 0; i < n; i++) {
            int e = ifd + 2 + i * 12;
            if (e + 12 > b.length) break;
            int tag = u16(b, e, le), type = u16(b, e + 2, le);
            long count = u32(b, e + 4, le);
            if (tag == EXIF_IFD) { sub = (int) u32(b, e + 8, le); continue; }
            int value;
            if (tag == IMAGE_WIDTH || tag == PIXEL_X) value = w;
            else if (tag == IMAGE_LENGTH || tag == PIXEL_Y) value = h;
            else continue;
            if (count != 1) continue;
            if (type == 3) { put16(b, e + 8, value, le); changed[0]++; }        // SHORT
            else if (type == 4) { put32(b, e + 8, value, le); changed[0]++; }   // LONG
        }
        return sub;
    }

    private static int u16(byte[] b, int o, boolean le) {
        return le ? (b[o] & 0xFF) | (b[o + 1] & 0xFF) << 8 : (b[o] & 0xFF) << 8 | (b[o + 1] & 0xFF);
    }

    private static long u32(byte[] b, int o, boolean le) {
        long v = le ? (b[o] & 0xFFL) | (b[o + 1] & 0xFFL) << 8 | (b[o + 2] & 0xFFL) << 16 | (b[o + 3] & 0xFFL) << 24
                : (b[o] & 0xFFL) << 24 | (b[o + 1] & 0xFFL) << 16 | (b[o + 2] & 0xFFL) << 8 | (b[o + 3] & 0xFFL);
        return v;
    }

    private static void put16(byte[] b, int o, int v, boolean le) {
        if (v > 0xFFFF) v = 0xFFFF;
        if (le) { b[o] = (byte) v; b[o + 1] = (byte) (v >> 8); }
        else { b[o] = (byte) (v >> 8); b[o + 1] = (byte) v; }
    }

    private static void put32(byte[] b, int o, int v, boolean le) {
        if (le) { b[o] = (byte) v; b[o + 1] = (byte) (v >> 8); b[o + 2] = (byte) (v >> 16); b[o + 3] = (byte) (v >> 24); }
        else { b[o] = (byte) (v >> 24); b[o + 1] = (byte) (v >> 16); b[o + 2] = (byte) (v >> 8); b[o + 3] = (byte) v; }
    }
}
