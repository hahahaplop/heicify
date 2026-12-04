package net.alexhome.heicify;

import android.graphics.Bitmap;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Build;

import java.nio.ByteBuffer;

/**
 * Minimal HEIC writer that drives a chosen HEVC encoder directly (instead of androidx HeifWriter,
 * which always picks the vendor HEIC encoder and ignores quality on some Qualcomm phones).
 *
 * The image is cut into 512x512 tiles, each tile is encoded as an intra frame, and MediaMuxer
 * (HEIF output) assembles them into a grid image — the same layout phone cameras use.
 */
final class HevcHeif {

    static final int MODE_SOFTWARE = 0;   // c2.android.hevc.encoder, constant quality
    static final int MODE_HW_CQ = 1;      // hardware HEVC encoder with constant-quality mode
    static final int MODE_HW_QP = 2;      // hardware HEVC encoder, QP capped (Android 12+)

    private static final int TILE = 512;
    private static final int MUXER_DATA_FLAG = 16; // MediaCodec.BUFFER_FLAG_MUXER_DATA (hidden constant)
    private static final long TIMEOUT_US = 10_000;

    private HevcHeif() { }

    /** Name of the encoder that a mode will use, or null if the phone has none. */
    static String pickEncoder(int mode) {
        MediaCodecInfo[] infos = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
        String fallback = null;
        for (MediaCodecInfo ci : infos) {
            if (!ci.isEncoder() || !supports(ci, MediaFormat.MIMETYPE_VIDEO_HEVC)) continue;
            String n = ci.getName().toLowerCase();
            boolean sw = Build.VERSION.SDK_INT >= 29 ? ci.isSoftwareOnly()
                    : (n.startsWith("c2.android.") || n.startsWith("omx.google."));
            MediaCodecInfo.EncoderCapabilities ec =
                    ci.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC).getEncoderCapabilities();
            boolean cq = ec.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ);
            switch (mode) {
                case MODE_SOFTWARE:
                    if (n.equals("c2.android.hevc.encoder")) return ci.getName();
                    if (sw && cq && fallback == null) fallback = ci.getName();
                    break;
                case MODE_HW_CQ:
                    if (!sw && cq && !n.contains("hdr")) return ci.getName();
                    break;
                default: // MODE_HW_QP
                    if (!sw && !n.contains("hdr") && !n.contains(".cq") && !n.contains("secure")) return ci.getName();
                    if (!sw && fallback == null) fallback = ci.getName();
            }
        }
        return fallback;
    }

    private static boolean supports(MediaCodecInfo ci, String mime) {
        for (String t : ci.getSupportedTypes()) if (t.equalsIgnoreCase(mime)) return true;
        return false;
    }

    /** Quality 0-100 → HEVC QP for the QP-cap mode (85 → 22, 50 → 31, 30 → 36). */
    static int qpFor(int quality) {
        return Math.max(10, Math.min(48, Math.round(44 - quality * 0.26f)));
    }

    static void encode(Bitmap bmp, int rotation, byte[] exif, String outPath,
                       int mode, int quality) throws Exception {
        String name = pickEncoder(mode);
        if (name == null) throw new IllegalStateException("no suitable HEVC encoder for this mode");

        int w = bmp.getWidth(), h = bmp.getHeight();
        int cols = (w + TILE - 1) / TILE, rows = (h + TILE - 1) / TILE;
        int tiles = cols * rows;

        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, TILE, TILE);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 0);
        f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL);
        f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT601_PAL);
        f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
        if (mode == MODE_HW_QP) {
            int qp = qpFor(quality);
            f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
            f.setInteger(MediaFormat.KEY_BIT_RATE, 40_000_000);
            if (Build.VERSION.SDK_INT >= 31) {
                f.setInteger(MediaFormat.KEY_VIDEO_QP_I_MIN, qp);
                f.setInteger(MediaFormat.KEY_VIDEO_QP_I_MAX, qp);
                f.setInteger(MediaFormat.KEY_VIDEO_QP_MIN, qp);
                f.setInteger(MediaFormat.KEY_VIDEO_QP_MAX, qp);
            }
        } else {
            f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ);
            f.setInteger(MediaFormat.KEY_QUALITY, quality);
        }

        MediaCodec codec = MediaCodec.createByCodecName(name);
        MediaMuxer muxer = null;
        boolean muxStarted = false;
        try {
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            muxer = new MediaMuxer(outPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_HEIF);
            if (rotation != 0) muxer.setOrientationHint(rotation);

            int[] px = new int[TILE * TILE];
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int queued = 0, written = 0, track = -1;
            boolean eosQueued = false, done = false;
            long deadline = System.currentTimeMillis() + 120_000 + tiles * 5_000L;

            while (!done) {
                if (System.currentTimeMillis() > deadline) throw new IllegalStateException("encoder timeout");
                if (!eosQueued) {
                    int ib = codec.dequeueInputBuffer(TIMEOUT_US);
                    if (ib >= 0) {
                        if (queued < tiles) {
                            int tx = (queued % cols) * TILE, ty = (queued / cols) * TILE;
                            readTile(bmp, tx, ty, px);
                            Image img = codec.getInputImage(ib);
                            if (img == null) throw new IllegalStateException("encoder gave no input image");
                            fillYuv(img, px);
                            codec.queueInputBuffer(ib, 0, TILE * TILE * 3 / 2, pts(queued), 0);
                            queued++;
                        } else {
                            codec.queueInputBuffer(ib, 0, 0, pts(queued), MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            eosQueued = true;
                        }
                    }
                }
                int ob = codec.dequeueOutputBuffer(info, TIMEOUT_US);
                if (ob == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = codec.getOutputFormat();
                    of.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_IMAGE_ANDROID_HEIC);
                    of.setInteger(MediaFormat.KEY_WIDTH, w);
                    of.setInteger(MediaFormat.KEY_HEIGHT, h);
                    if (tiles > 1) {
                        of.setInteger(MediaFormat.KEY_TILE_WIDTH, TILE);
                        of.setInteger(MediaFormat.KEY_TILE_HEIGHT, TILE);
                        of.setInteger(MediaFormat.KEY_GRID_ROWS, rows);
                        of.setInteger(MediaFormat.KEY_GRID_COLUMNS, cols);
                    }
                    track = muxer.addTrack(of);
                    muxer.start();
                    muxStarted = true;
                } else if (ob >= 0) {
                    ByteBuffer buf = codec.getOutputBuffer(ob);
                    boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    if (!config && info.size > 0 && buf != null) {
                        if (!muxStarted) throw new IllegalStateException("output before format");
                        buf.position(info.offset);
                        buf.limit(info.offset + info.size);
                        muxer.writeSampleData(track, buf, info);
                        written++;
                    }
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) done = true;
                    codec.releaseOutputBuffer(ob, false);
                }
            }
            if (written != tiles)
                throw new IllegalStateException("encoder produced " + written + " of " + tiles + " tiles");

            if (exif != null && exif.length > 0) {
                ByteBuffer eb = ByteBuffer.allocateDirect(exif.length);
                eb.put(exif);
                eb.flip();
                MediaCodec.BufferInfo ei = new MediaCodec.BufferInfo();
                ei.set(0, exif.length, 0, MUXER_DATA_FLAG);
                muxer.writeSampleData(track, eb, ei);
            }
        } finally {
            try { codec.stop(); } catch (Throwable ignored) { }
            codec.release();
            if (muxer != null) {
                try { if (muxStarted) muxer.stop(); } finally { muxer.release(); }
            }
        }
    }

    private static long pts(int i) { return 132 + i * 1_000_000L / 30; }

    /** Copies a 512x512 tile, repeating the last column/row past the image edge. */
    private static void readTile(Bitmap bmp, int x0, int y0, int[] px) {
        int w = Math.min(TILE, bmp.getWidth() - x0), h = Math.min(TILE, bmp.getHeight() - y0);
        bmp.getPixels(px, 0, TILE, x0, y0, w, h);
        if (w < TILE) {
            for (int y = 0; y < h; y++) {
                int edge = px[y * TILE + w - 1];
                for (int x = w; x < TILE; x++) px[y * TILE + x] = edge;
            }
        }
        for (int y = h; y < TILE; y++) System.arraycopy(px, (h - 1) * TILE, px, y * TILE, TILE);
    }

    /** ARGB → full-range BT.601 YUV 4:2:0 into whatever plane layout the encoder exposes. */
    private static void fillYuv(Image img, int[] px) {
        Image.Plane[] p = img.getPlanes();
        ByteBuffer yb = p[0].getBuffer(), ub = p[1].getBuffer(), vb = p[2].getBuffer();
        int ys = p[0].getRowStride(), yp = p[0].getPixelStride();
        int us = p[1].getRowStride(), up = p[1].getPixelStride();
        int vs = p[2].getRowStride(), vp = p[2].getPixelStride();

        for (int y = 0; y < TILE; y++) {
            int row = y * TILE, yo = y * ys;
            for (int x = 0; x < TILE; x++) {
                int c = px[row + x];
                int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;
                yb.put(yo + x * yp, (byte) clamp((77 * r + 150 * g + 29 * b + 128) >> 8));
            }
        }
        for (int y = 0; y < TILE / 2; y++) {
            int r0 = 2 * y * TILE, r1 = r0 + TILE;
            for (int x = 0; x < TILE / 2; x++) {
                int a = px[r0 + 2 * x], bq = px[r0 + 2 * x + 1], c = px[r1 + 2 * x], d = px[r1 + 2 * x + 1];
                int r = (((a >> 16) & 0xFF) + ((bq >> 16) & 0xFF) + ((c >> 16) & 0xFF) + ((d >> 16) & 0xFF)) >> 2;
                int g = (((a >> 8) & 0xFF) + ((bq >> 8) & 0xFF) + ((c >> 8) & 0xFF) + ((d >> 8) & 0xFF)) >> 2;
                int b = ((a & 0xFF) + (bq & 0xFF) + (c & 0xFF) + (d & 0xFF)) >> 2;
                int u = clamp(((-43 * r - 85 * g + 128 * b + 128) >> 8) + 128);
                int v = clamp(((128 * r - 107 * g - 21 * b + 128) >> 8) + 128);
                ub.put(y * us + x * up, (byte) u);
                vb.put(y * vs + x * vp, (byte) v);
            }
        }
    }

    private static int clamp(int v) { return v < 0 ? 0 : (v > 255 ? 255 : v); }
}
