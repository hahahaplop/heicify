package net.alexhome.heicify;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

/**
 * Foreground service + partial wake lock that keep the app's process alive and the CPU awake while a
 * scan or conversion runs, even with the screen off or the app in the background. The work itself
 * still runs on MainActivity's worker thread; this service only shields it from being killed.
 */
public class ConvertService extends Service {

    private static final String CHANNEL = "heicify_run";
    private static final int NOTIF_ID = 1;
    private static final String EXTRA_TEXT = "text";
    private static long lastUpdate;
    static final String APP_NAME = "Photo & Video space saver";
    /** Set when Android's background time budget (6 h per service type per day) is used up. */
    static volatile boolean timedOut;
    private boolean switchedToDataSync;

    private PowerManager.WakeLock wakeLock;

    static void start(Context c, String text) {
        Intent i = new Intent(c, ConvertService.class).putExtra(EXTRA_TEXT, text);
        c.startForegroundService(i);
    }

    static void stop(Context c) {
        c.stopService(new Intent(c, ConvertService.class));
    }

    /** Updates the ongoing notification (throttled to once every 2 s). */
    static void update(Context c, String text) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastUpdate < 2000) return;
        lastUpdate = now;
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm != null) nm.notify(NOTIF_ID, build(c, text));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String text = intent != null && intent.hasExtra(EXTRA_TEXT) ? intent.getStringExtra(EXTRA_TEXT) : "Working…";
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Conversion progress",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Shown while the app scans or converts");
            nm.createNotificationChannel(ch);
        }
        timedOut = false;
        switchedToDataSync = false;
        // mediaProcessing first; when its 6-hour daily budget runs out we continue as dataSync,
        // which Android tracks separately (see onTimeout)
        startForeground(NOTIF_ID, build(this, text), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING);
        if (wakeLock == null) {
            PowerManager pm = getSystemService(PowerManager.class);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SpaceSaver:convert");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire(16 * 60 * 60 * 1000L); // safety cap: 16 hours
        }
        return START_NOT_STICKY;
    }

    private static Notification build(Context c, String text) {
        Intent open = new Intent(c, MainActivity.class)
                .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(c, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(c, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(APP_NAME)
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pi)
                .build();
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        Diag.log("Android background time limit reached for service type " + fgsType);
        if (!switchedToDataSync && fgsType == ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING) {
            try {
                startForeground(NOTIF_ID, build(this, "Still working…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                switchedToDataSync = true;
                Diag.log("continuing as dataSync");
                return;
            } catch (Throwable t) {
                Diag.log("could not continue as dataSync: " + t);
            }
        }
        timedOut = true;     // the worker pauses cleanly at the next file
        stopSelf();
    }

    @Override
    public void onDestroy() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        wakeLock = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
