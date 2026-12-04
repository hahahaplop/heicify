package net.alexhome.heicify;

import android.os.Environment;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Crash capture and a persistent log file in Documents/, so problems survive the app being killed. */
final class Diag {

    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static volatile boolean installed;

    private Diag() { }

    static File dir() {
        File d = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS);
        d.mkdirs();
        return d;
    }

    static File crashFile() { return new File(dir(), "spacesaver_crash.txt"); }

    static File logFile() { return new File(dir(), "spacesaver_log.txt"); }

    private static String now() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
    }

    static String trace(Throwable t) {
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        return sw.toString();
    }

    /** Writes any uncaught exception (any thread) to heicify_crash.txt before the process dies. */
    static void install() {
        if (installed) return;
        installed = true;
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((th, ex) -> {
            try (FileWriter w = new FileWriter(crashFile(), true)) {
                w.write("=== " + now() + " · thread " + th.getName() + " ===\n" + trace(ex) + "\n");
            } catch (Throwable ignored) { }
            appendNow("CRASH in thread " + th.getName() + ": " + ex);
            if (prev != null) prev.uncaughtException(th, ex);
        });
    }

    /** Appends a line to heicify_log.txt in the background (rotates at 2 MB). */
    static void log(String line) {
        final String stamped = now() + "  " + line;
        IO.execute(() -> appendNow(stamped));
    }

    private static synchronized void appendNow(String line) {
        try {
            File f = logFile();
            if (f.length() > 2_000_000) {
                File old = new File(dir(), "spacesaver_log.old.txt");
                old.delete();
                f.renameTo(old);
            }
            try (FileWriter w = new FileWriter(f, true)) {
                w.write(line);
                w.write('\n');
            }
        } catch (Throwable ignored) { }
    }
}
