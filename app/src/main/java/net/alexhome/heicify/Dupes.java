package net.alexhome.heicify;

import android.graphics.Bitmap;
import android.graphics.ImageDecoder;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Near-duplicate photo finder. Each picture gets a 256-bit perceptual "difference hash" computed on
 * a tiny grayscale copy, after applying its orientation. Resized, recompressed, renamed or
 * JPEG→HEIC copies of the same shot produce (almost) the same hash; different photos don't.
 */
final class Dupes {

    /** Max differing bits (of 256) for two pictures to count as the same: strict / normal / loose. */
    static final int[] THRESHOLDS = {8, 16, 26};

    static final class Entry {
        File file;
        int width, height;     // as displayed (orientation applied)
        long size;
        long[] hash;
        double aspect;
    }

    private Dupes() { }

    /** Decodes a picture with its orientation applied, subsampled to at least `target` px on each side. */
    static Bitmap decodeOriented(File f, int target) throws Exception {
        final int[] dims = new int[2];
        Bitmap b = ImageDecoder.decodeBitmap(ImageDecoder.createSource(f), (dec, info, src) -> {
            int w = info.getSize().getWidth(), h = info.getSize().getHeight();
            dims[0] = w;
            dims[1] = h;
            int s = 1;
            while (w / (s * 2) >= target && h / (s * 2) >= target) s *= 2;
            dec.setTargetSampleSize(s);
            dec.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
        });
        return b;
    }

    static Entry fingerprint(File f) throws Exception {
        final int[] dims = new int[2];
        Bitmap b = ImageDecoder.decodeBitmap(ImageDecoder.createSource(f), (dec, info, src) -> {
            int w = info.getSize().getWidth(), h = info.getSize().getHeight();
            dims[0] = w;
            dims[1] = h;
            int s = 1;
            while (w / (s * 2) >= 64 && h / (s * 2) >= 64) s *= 2;
            dec.setTargetSampleSize(s);
            dec.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
        });
        try {
            Entry e = new Entry();
            e.file = f;
            e.size = f.length();
            // keep the header's pixel count, but take orientation from the decoded bitmap
            boolean portrait = b.getHeight() > b.getWidth();
            int big = Math.max(dims[0], dims[1]), small = Math.min(dims[0], dims[1]);
            e.width = portrait ? small : big;
            e.height = portrait ? big : small;
            e.aspect = (double) b.getWidth() / b.getHeight();
            e.hash = dhash(b);
            return e;
        } finally {
            b.recycle();
        }
    }

    /** 16 rows × 16 horizontal gradients on a 17×16 grayscale thumbnail = 256 bits. */
    static long[] dhash(Bitmap src) {
        Bitmap s = Bitmap.createScaledBitmap(src, 17, 16, true);
        int[] px = new int[17 * 16];
        s.getPixels(px, 0, 17, 0, 0, 17, 16);
        if (s != src) s.recycle();
        long[] h = new long[4];
        int bit = 0;
        for (int y = 0; y < 16; y++) {
            for (int x = 0; x < 16; x++) {
                if (luma(px[y * 17 + x + 1]) > luma(px[y * 17 + x])) h[bit >> 6] |= 1L << (bit & 63);
                bit++;
            }
        }
        return h;
    }

    private static int luma(int c) {
        return (((c >> 16) & 0xFF) * 77 + ((c >> 8) & 0xFF) * 150 + (c & 0xFF) * 29) >> 8;
    }

    static int distance(long[] a, long[] b) {
        return Long.bitCount(a[0] ^ b[0]) + Long.bitCount(a[1] ^ b[1])
                + Long.bitCount(a[2] ^ b[2]) + Long.bitCount(a[3] ^ b[3]);
    }

    /** Groups entries whose hashes are within `threshold` bits and whose shapes match. */
    static List<List<Entry>> group(List<Entry> es, int threshold) {
        int n = es.size();
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) parent[i] = i;
        for (int i = 0; i < n; i++) {
            Entry a = es.get(i);
            for (int j = i + 1; j < n; j++) {
                Entry b = es.get(j);
                double ar = Math.abs(a.aspect - b.aspect) / Math.max(a.aspect, b.aspect);
                if (ar > 0.03) continue;
                if (distance(a.hash, b.hash) <= threshold) union(parent, i, j);
            }
        }
        Map<Integer, List<Entry>> m = new HashMap<>();
        for (int i = 0; i < n; i++) {
            int r = find(parent, i);
            List<Entry> l = m.get(r);
            if (l == null) { l = new ArrayList<>(); m.put(r, l); }
            l.add(es.get(i));
        }
        List<List<Entry>> out = new ArrayList<>();
        for (List<Entry> l : m.values()) if (l.size() > 1) out.add(l);
        return out;
    }

    /** The copy to keep: most pixels, then the bigger (less compressed) file. */
    static int bestIndex(List<Entry> g) {
        int best = 0;
        for (int i = 1; i < g.size(); i++) {
            Entry a = g.get(i), b = g.get(best);
            long pa = (long) a.width * a.height, pb = (long) b.width * b.height;
            if (pa > pb || (pa == pb && a.size > b.size)) best = i;
        }
        return best;
    }

    private static int find(int[] p, int x) {
        while (p[x] != x) { p[x] = p[p[x]]; x = p[x]; }
        return x;
    }

    private static void union(int[] p, int a, int b) { p[find(p, a)] = find(p, b); }
}
