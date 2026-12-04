package net.alexhome.heicify;

import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;

import java.io.File;
import java.util.Locale;

/** Reads what we need to know about a video and decides how (and whether) to re-encode it. */
final class VideoProbe {

    static final int RES_KEEP = 0, RES_1080 = 1, RES_720 = 2;
    static final int Q_HIGH = 0, Q_MEDIUM = 1, Q_LOW = 2;

    static final class Info {
        int width, height, rotation;   // coded size + rotation metadata
        int displayW, displayH;        // size as shown (rotation applied)
        double durationS;
        long bitrate;                  // whole-file bits per second
        double fps, captureFps;
        String videoMime = "";
        boolean hasDate, hasLocation;
    }

    static final class Plan {
        boolean convert;
        String reason = "";            // why it is skipped, or a short description of the job
        int presentationHeight;        // 0 = keep size; otherwise output height (display orientation)
        int outW, outH;                // display orientation
        int videoBitrate;
        long estBytes;
    }

    private VideoProbe() { }

    static Info probe(File f) throws Exception {
        Info i = new Info();
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(f.getAbsolutePath());
            i.width = parseInt(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            i.height = parseInt(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            i.rotation = parseInt(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION));
            i.durationS = parseInt(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)) / 1000.0;
            i.bitrate = parseLong(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE));
            i.captureFps = parseDouble(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE));
            String date = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE);
            i.hasDate = date != null && !date.startsWith("1904") && !date.startsWith("1970");
            i.hasLocation = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION) != null;
        } finally {
            r.release();
        }
        if (i.width <= 0 || i.height <= 0) throw new IllegalStateException("no video track");
        boolean swap = i.rotation == 90 || i.rotation == 270;
        i.displayW = swap ? i.height : i.width;
        i.displayH = swap ? i.width : i.height;
        if (i.bitrate <= 0 && i.durationS > 0) i.bitrate = (long) (f.length() * 8 / i.durationS);

        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(f.getAbsolutePath());
            for (int t = 0; t < ex.getTrackCount(); t++) {
                MediaFormat mf = ex.getTrackFormat(t);
                String mime = mf.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    i.videoMime = mime;
                    if (mf.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                        try { i.fps = mf.getInteger(MediaFormat.KEY_FRAME_RATE); }
                        catch (ClassCastException e) { i.fps = mf.getFloat(MediaFormat.KEY_FRAME_RATE); }
                    }
                    break;
                }
            }
        } finally {
            ex.release();
        }
        if (i.fps <= 0) i.fps = 30;
        return i;
    }

    static Plan plan(Info i, long fileSize, int res, int quality) {
        Plan p = new Plan();
        if (i.fps > 65 || i.captureFps > 65) {
            p.reason = "slow-motion / high frame rate – skipped";
            return p;
        }
        int shortSide = Math.min(i.displayW, i.displayH);
        int target = res == RES_1080 ? 1080 : res == RES_720 ? 720 : 0;
        boolean scale = target > 0 && shortSide > target + 8;
        if (scale) {
            double k = (double) target / shortSide;
            p.outW = even((int) Math.round(i.displayW * k));
            p.outH = even((int) Math.round(i.displayH * k));
            p.presentationHeight = p.outH;
        } else {
            p.outW = i.displayW;
            p.outH = i.displayH;
        }
        boolean hevc = i.videoMime.equalsIgnoreCase("video/hevc");
        if (hevc && !scale) {
            p.reason = "already HEVC at this size – skipped";
            return p;
        }
        double bpp = quality == Q_HIGH ? 0.10 : quality == Q_LOW ? 0.035 : 0.06;
        double fps = Math.min(60, i.fps);
        long br = Math.round(bpp * p.outW * p.outH * fps);
        p.videoBitrate = (int) Math.max(500_000, Math.min(40_000_000, br));
        p.estBytes = (long) ((p.videoBitrate + 192_000) * i.durationS / 8);
        if (p.estBytes >= fileSize * 0.85) {
            p.reason = "already small – skipped";
            return p;
        }
        p.convert = true;
        p.reason = String.format(Locale.US, "HEVC %s%.1f Mb/s",
                scale ? shortLabel(i) + "→" + Math.min(p.outW, p.outH) + "p · " : "",
                p.videoBitrate / 1e6);
        return p;
    }

    static String shortLabel(Info i) {
        int s = Math.min(i.displayW, i.displayH);
        if (s >= 4000) return "8K";
        if (s >= 2100) return "4K";
        return s + "p";
    }

    private static int even(int v) { return v + (v & 1); }

    private static int parseInt(String s) {
        try { return s == null ? 0 : Integer.parseInt(s.trim()); } catch (Exception e) { return 0; }
    }

    private static long parseLong(String s) {
        try { return s == null ? 0 : Long.parseLong(s.trim()); } catch (Exception e) { return 0; }
    }

    private static double parseDouble(String s) {
        try { return s == null ? 0 : Double.parseDouble(s.trim()); } catch (Exception e) { return 0; }
    }
}
