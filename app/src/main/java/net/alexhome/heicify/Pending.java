package net.alexhome.heicify;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Originals waiting to be deleted. Without all-files access the app can't delete other apps' photos
 * directly: Android must approve a delete request (one dialog per batch, or none with "media
 * management" access). The queue is saved to disk so it survives the app being closed overnight.
 *
 * A queued item may carry a rename: after a video's original is gone, its converted copy
 * (name_hevc.mp4) takes over the original name.
 */
final class Pending {

    private static final Map<String, String> QUEUE = new LinkedHashMap<>(); // original path -> rename target or ""
    private static File store;

    private Pending() { }

    static synchronized void load(Context c) {
        store = new File(c.getFilesDir(), "pending_deletes.txt");
        QUEUE.clear();
        try {
            if (!store.exists()) return;
            for (String line : new String(Files.readAllBytes(store.toPath()), StandardCharsets.UTF_8).split("\n")) {
                if (line.isEmpty()) continue;
                String[] p = line.split("\t", -1);
                if (new File(p[0]).exists()) QUEUE.put(p[0], p.length > 1 ? p[1] : "");
            }
        } catch (Throwable t) {
            Diag.log("pending load: " + t);
        }
    }

    private static void save() {
        if (store == null) return;
        try (FileWriter w = new FileWriter(store)) {
            for (Map.Entry<String, String> e : QUEUE.entrySet()) w.write(e.getKey() + "\t" + e.getValue() + "\n");
        } catch (Throwable t) {
            Diag.log("pending save: " + t);
        }
    }

    /** Queue an original for deletion; `renameFrom` (may be null) takes its name afterwards. */
    static synchronized void add(File original, File renameFrom) {
        QUEUE.put(original.getAbsolutePath(), renameFrom == null ? "" : renameFrom.getAbsolutePath());
        save();
    }

    static synchronized int size() { return QUEUE.size(); }

    static synchronized long bytes() {
        long b = 0;
        for (String p : QUEUE.keySet()) b += new File(p).length();
        return b;
    }

    static synchronized List<String> snapshot() { return new ArrayList<>(QUEUE.keySet()); }

    /**
     * After a delete request: drop entries whose original is gone, apply their renames, and return
     * how many bytes were freed. Entries whose file still exists stay queued.
     */
    static synchronized long settle(List<String> requested, Map<String, Long> sizes, List<String> rescan) {
        long freed = 0;
        for (String p : requested) {
            if (new File(p).exists() || !QUEUE.containsKey(p)) continue;
            Long s = sizes.get(p);
            if (s != null) freed += s;
            String from = QUEUE.remove(p);
            if (from != null && !from.isEmpty()) {
                File src = new File(from), dst = new File(p);
                if (src.exists() && !dst.exists() && src.renameTo(dst)) {
                    rescan.add(src.getAbsolutePath());
                    rescan.add(dst.getAbsolutePath());
                }
            }
        }
        save();
        return freed;
    }

    /** Content URIs (Images or Video collection) for file paths; files MediaStore doesn't know are skipped. */
    static List<Uri> urisFor(ContentResolver cr, List<String> paths) {
        List<Uri> out = new ArrayList<>();
        Uri[] collections = {
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL),
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)};
        for (int start = 0; start < paths.size(); start += 200) {
            List<String> chunk = paths.subList(start, Math.min(paths.size(), start + 200));
            StringBuilder sel = new StringBuilder(MediaStore.MediaColumns.DATA + " IN (");
            for (int i = 0; i < chunk.size(); i++) sel.append(i == 0 ? "?" : ",?");
            sel.append(")");
            String[] args = chunk.toArray(new String[0]);
            for (Uri col : collections) {
                try (Cursor c = cr.query(col, new String[]{MediaStore.MediaColumns._ID}, sel.toString(), args, null)) {
                    if (c == null) continue;
                    while (c.moveToNext()) out.add(ContentUris.withAppendedId(col, c.getLong(0)));
                } catch (Throwable t) {
                    Diag.log("media lookup: " + t);
                }
            }
        }
        return out;
    }
}
