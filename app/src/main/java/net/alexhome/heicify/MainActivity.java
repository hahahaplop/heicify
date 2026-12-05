package net.alexhome.heicify;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaCodecInfo;
import android.media.MediaMetadataRetriever;
import android.media.ThumbnailUtils;
import android.util.Size;
import androidx.media3.common.Effect;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.effect.Presentation;
import androidx.media3.transformer.Composition;
import androidx.media3.transformer.DefaultEncoderFactory;
import androidx.media3.transformer.EditedMediaItem;
import androidx.media3.transformer.Effects;
import androidx.media3.transformer.ExportException;
import androidx.media3.transformer.ExportResult;
import androidx.media3.transformer.InAppMuxer;
import androidx.media3.transformer.ProgressHolder;
import androidx.media3.transformer.Transformer;
import androidx.media3.transformer.VideoEncoderSettings;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import android.media.MediaCodecList;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.InputType;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;

import androidx.exifinterface.media.ExifInterface;
import androidx.heifwriter.HeifWriter;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Converts JPEG photos to HEIC in place, using Android's hardware HEVC encoder.
 * - copies the EXIF block (date, GPS, camera) into the HEIC
 * - keeps rotation and the original file modification time
 * - skips motion photos, or keeps only the still image if "strip motion" is ticked
 * - optionally downscales high-res shots (50/108/200 MP) to ~12 MP
 * - discards the HEIC if it is not smaller than the JPEG
 * - Scan = dry run with a gallery to review and pick which photos to convert
 */
public class MainActivity extends Activity {

    private static final int OK = 0, SKIP_MOTION = 1, SKIP_EXISTS = 2, SKIP_BIGGER = 3, FAIL = 4;
    private static final double TARGET_PX = 12_000_000;   // 12 MP
    private static final double TOLERANCE_PX = 12_600_000; // don't touch anything already ~12 MP

    private static final int K_CONVERT = 0, K_SKIP_MOTION = 1, K_DONE = 2, K_ERROR = 3, K_SKIP = 4;
    private static final String[] MODES = {"Photos (JPEG → HEIC)", "Videos (→ HEVC / H.265)"};
    private static final String[] RES_LABELS = {"Keep resolution", "Max 1080p (4K → 1080p)", "Max 720p"};
    private static final String[] VQ_LABELS = {"High quality", "Medium (recommended)", "Small files"};
    private static final String[] FILTERS = {
            "All", "Will convert", "Downscale", "Strip motion", "Skipped / done"};

    /** One scanned photo and its planned treatment. */
    static class Item {
        File file;
        String rel;
        double px;
        long size;
        boolean motion, scale, video;
        double durationS;
        int group;          // duplicates: 1-based group number, 0 = none
        boolean keep;       // duplicates: the copy that stays
        int kind;
        String action = "", tag = "";
        double est;
        boolean selected;
        boolean convertible() { return kind == K_CONVERT; }
    }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean cancel = new AtomicBoolean();
    /** True while any scan/convert runs, even one started by an earlier (closed) screen. */
    private static volatile boolean running;
    private Thread worker;

    // per-file flags reported back from convert()
    private boolean lastStripped, lastDownscaled;
    private long lastHeicSize;

    // main screen
    private LinearLayout mainRoot;
    private EditText folder;
    private SeekBar quality;
    private TextView qualityLabel, status, log;
    private CheckBox deleteOriginals, stripMotion, downscale;
    private Spinner encoderSpinner, resSpinner, vqSpinner;
    private LinearLayout photoOpts, videoOpts;
    private boolean scanVideos, scanDup;
    private LinearLayout dupOpts, afterCard;
    private Spinner dupSpinner;
    private TextView modeDupes;
    private Button goButton;
    private static final String[] DUP_LEVELS = {"Strict – near-identical only (recommended)",
            "Normal – also stronger edits / compression", "Loose – may include similar shots"};
    private static final String[] FILTERS_DUP = {"All groups", "To delete", "Kept"};
    private int scanRes, scanVq;
    private static final String[] ENCODERS = {
            "Software HEVC – slow, smallest (recommended)",
            "Hardware HEVC, quality mode – fast",
            "Hardware HEVC, QP cap – fast",
            "Android HeifWriter (old, files may be bigger)"};
    private static final int ENC_HEIFWRITER = 3;
    private Button permButton, scanButton, startButton, stopButton, galleryButton, findButton;
    private ScrollView logScroll; // the main page scroller

    // gallery screen
    private LinearLayout galleryRoot;
    private TextView galleryHeader;
    private Spinner filterSpinner;
    private EditText batchSize;
    private GalleryAdapter adapter;
    private boolean galleryShown;
    private List<Item> items = new ArrayList<>();
    private final List<Item> visible = new ArrayList<>();
    private boolean scanStrip, scanShrink;

    // thumbnails
    private final ExecutorService thumbPool = Executors.newFixedThreadPool(3);
    private final LruCache<String, Bitmap> thumbs = new LruCache<String, Bitmap>(
            (int) Math.min(Runtime.getRuntime().maxMemory() / 6, 96L * 1024 * 1024)) {
        @Override protected int sizeOf(String k, Bitmap b) { return b.getByteCount(); }
    };

    // ================================================================== main screen
    // ------------------------------------------------------------------ look & feel
    static final int C_BG = 0xFFF3F5F8, C_CARD = 0xFFFFFFFF, C_PRIMARY = 0xFF00897B, C_PRIMARY_DARK = 0xFF00695C,
            C_INDIGO = 0xFF3949AB, C_TEXT = 0xFF1B1F24, C_MUTED = 0xFF5F6B76, C_TONAL = 0xFFE0F2F1,
            C_DANGER = 0xFFC62828, C_LINE = 0xFFE3E7EC;
    private LinearLayout header, bottomBar, galleryTop, galleryBottom;
    private TextView lastLine, modePhotos, modeVideos;
    private int modeIndex;

    private boolean uiReady;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Diag.install();
        try {
            buildUi();
            uiReady = true;
        } catch (Throwable t) {
            showFatal(APP_NAME + " could not build its screen", t);
        }
    }

    /** Shows an error with its stack trace (selectable) instead of crashing. */
    private void showFatal(String title, Throwable t) {
        Diag.log("FATAL " + title + ": " + t);
        try (java.io.FileWriter w = new java.io.FileWriter(Diag.crashFile(), true)) {
            w.write("=== " + title + " ===\n" + Diag.trace(t) + "\n");
        } catch (Throwable ignored) { }
        ScrollView sv = new ScrollView(this);
        TextView tv = new TextView(this);
        tv.setTextIsSelectable(true);
        tv.setTextSize(12);
        tv.setPadding(dp(16), dp(48), dp(16), dp(48));
        tv.setText(title + "\n\nPlease screenshot this or send Documents/heicify_crash.txt.\n\n" + Diag.trace(t));
        sv.addView(tv);
        setContentView(sv);
    }

    private void buildUi() {
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);

        mainRoot = new LinearLayout(this);
        mainRoot.setOrientation(LinearLayout.VERTICAL);
        mainRoot.setBackgroundColor(C_BG);

        // header (draws under the status bar)
        header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setBackground(gradient());
        header.setPadding(dp(20), dp(16), dp(20), dp(18));
        TextView title = text(APP_NAME, 24, Color.WHITE, true);
        header.addView(title);
        TextView sub = text("Shrink photos & videos without visible loss", 14, 0xDDFFFFFF, false);
        Pending.load(this);
        header.addView(sub);
        mainRoot.addView(header);

        // scrolling content
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(12), dp(12), dp(12), dp(12));
        scroll.addView(content);
        logScroll = scroll;
        mainRoot.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        permButton = primaryButton("Allow access to photos & videos");
        permButton.setOnClickListener(v -> requestMediaAccess());
        content.addView(permButton, fullWidth(0, 0, 0, dp(10)));
        manageMediaButton = tonalButton("Skip delete confirmations (media management)");
        manageMediaButton.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_REQUEST_MANAGE_MEDIA, Uri.parse("package:" + getPackageName())));
            } catch (Throwable t) { appendLog("Media management settings unavailable: " + t); }
        });
        content.addView(manageMediaButton, fullWidth(0, 0, 0, dp(10)));

        // --- card: source
        LinearLayout src = card();
        src.addView(section("What to convert"));
        LinearLayout seg = new LinearLayout(this);
        seg.setBackground(rounded(C_TONAL, dp(22)));
        seg.setPadding(dp(4), dp(4), dp(4), dp(4));
        modePhotos = segment("Photos");
        modeVideos = segment("Videos");
        modeDupes = segment("Duplicates");
        seg.addView(modePhotos, new LinearLayout.LayoutParams(0, dp(40), 1f));
        seg.addView(modeVideos, new LinearLayout.LayoutParams(0, dp(40), 1f));
        seg.addView(modeDupes, new LinearLayout.LayoutParams(0, dp(40), 1.3f));
        modePhotos.setOnClickListener(v -> setMode(0));
        modeVideos.setOnClickListener(v -> setMode(1));
        modeDupes.setOnClickListener(v -> setMode(2));
        src.addView(seg, fullWidth(0, dp(4), 0, dp(12)));

        src.addView(fieldLabel("Folder (subfolders included)"));
        folder = new EditText(this);
        folder.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        folder.setText(new File(Environment.getExternalStorageDirectory(), "DCIM/Camera").getAbsolutePath());
        folder.setTextSize(14);
        folder.setTextColor(C_TEXT);
        folder.setSingleLine(true);
        folder.setBackground(outlined(C_LINE, dp(10)));
        folder.setPadding(dp(12), dp(10), dp(12), dp(10));
        src.addView(folder, fullWidth(0, dp(4), 0, dp(8)));
        findButton = tonalButton("Find photo folders");
        findButton.setOnClickListener(v -> findFolders());
        src.addView(findButton, fullWidth(0, 0, 0, 0));
        content.addView(src, cardParams());

        // --- card: photo options
        photoOpts = card();
        photoOpts.addView(section("Photo options"));
        qualityLabel = fieldLabel("");
        photoOpts.addView(qualityLabel);
        quality = new SeekBar(this);
        quality.setMax(100);
        quality.setProgress(60);
        quality.setProgressTintList(android.content.res.ColorStateList.valueOf(C_PRIMARY));
        quality.setThumbTintList(android.content.res.ColorStateList.valueOf(C_PRIMARY));
        quality.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean u) { updateQualityLabel(); }
            public void onStartTrackingTouch(SeekBar s) { }
            public void onStopTrackingTouch(SeekBar s) { }
        });
        photoOpts.addView(quality, fullWidth(0, dp(2), 0, dp(10)));
        updateQualityLabel();
        photoOpts.addView(fieldLabel("Encoder"));
        encoderSpinner = spinner(ENCODERS);
        photoOpts.addView(encoderSpinner, fullWidth(0, 0, 0, dp(6)));
        stripMotion = checkbox("Strip motion from motion photos (keep the still only)");
        photoOpts.addView(stripMotion);
        downscale = checkbox("Downscale photos above 12 MP to ~12 MP (50 MP → 12.5 MP)");
        photoOpts.addView(downscale);
        content.addView(photoOpts, cardParams());

        // --- card: video options
        videoOpts = card();
        videoOpts.setVisibility(View.GONE);
        videoOpts.addView(section("Video options"));
        videoOpts.addView(fieldLabel("Resolution"));
        resSpinner = spinner(RES_LABELS);
        resSpinner.setSelection(VideoProbe.RES_1080);
        videoOpts.addView(resSpinner, fullWidth(0, 0, 0, dp(8)));
        videoOpts.addView(fieldLabel("Quality"));
        vqSpinner = spinner(VQ_LABELS);
        vqSpinner.setSelection(VideoProbe.Q_MEDIUM);
        videoOpts.addView(vqSpinner, fullWidth(0, 0, 0, dp(8)));
        videoOpts.addView(note("Audio is copied unchanged. Slow-motion and already-HEVC videos are skipped."));
        content.addView(videoOpts, cardParams());

        dupOpts = card();
        dupOpts.setVisibility(View.GONE);
        dupOpts.addView(section("Duplicate finder"));
        dupOpts.addView(fieldLabel("How similar must pictures be"));
        dupSpinner = spinner(DUP_LEVELS);
        dupOpts.addView(dupSpinner, fullWidth(0, 0, 0, dp(8)));
        dupOpts.addView(note("Finds copies of the same picture even when resized, recompressed, renamed or "
                + "converted (JPEG/HEIC/PNG/WebP), across all subfolders. App folders under Android/ "
                + "(WhatsApp etc.) are skipped. In each group the highest-resolution copy is kept; "
                + "the others are pre-selected for deletion – review before deleting."));
        content.addView(dupOpts, cardParams());

        // --- card: after conversion
        LinearLayout after = card();
        afterCard = after;
        after.addView(section("After conversion"));
        deleteOriginals = checkbox("Delete original JPEGs after conversion");
        after.addView(deleteOriginals);
        after.addView(note("Android asks you to approve deletions in batches (no prompt if \"media management\" is "
                + "allowed). Deletion is permanent – keep a backup. If storage runs low the run pauses until "
                + "you approve."));
        content.addView(after, cardParams());

        // --- card: log
        LinearLayout logCard = card();
        logCard.addView(section("Log"));
        log = new TextView(this);
        log.setTextSize(12);
        log.setTextColor(C_MUTED);
        log.setTypeface(android.graphics.Typeface.MONOSPACE);
        log.setTextIsSelectable(true);
        log.setText("Nothing yet – tap Scan to see what would change.");
        logCard.addView(log);
        content.addView(logCard, cardParams());

        // pinned bottom bar
        bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.VERTICAL);
        bottomBar.setBackgroundColor(C_CARD);
        bottomBar.setElevation(dp(8));
        bottomBar.setPadding(dp(16), dp(10), dp(16), dp(12));
        status = text("Idle", 14, C_TEXT, true);
        bottomBar.addView(status);
        lastLine = text("", 12, C_MUTED, false);
        lastLine.setMaxLines(2);
        lastLine.setEllipsize(android.text.TextUtils.TruncateAt.END);
        bottomBar.addView(lastLine);
        pendingButton = outlineButton("Delete originals", C_DANGER);
        pendingButton.setVisibility(View.GONE);
        pendingButton.setOnClickListener(v -> { deleteDeclined = false; maybeRequestDeletes(true); });
        bottomBar.addView(pendingButton, fullWidth(0, dp(8), 0, 0));
        galleryButton = primaryButton("Review last scan");
        galleryButton.setVisibility(View.GONE);
        galleryButton.setOnClickListener(v -> showGallery());
        bottomBar.addView(galleryButton, fullWidth(0, dp(8), 0, 0));
        LinearLayout row = new LinearLayout(this);
        scanButton = tonalButton("Scan");
        scanButton.setOnClickListener(v -> startScan());
        startButton = primaryButton("Convert all");
        startButton.setOnClickListener(v -> convertAll());
        stopButton = outlineButton("Stop", C_DANGER);
        stopButton.setEnabled(false);
        stopButton.setOnClickListener(v -> cancel.set(true));
        row.addView(scanButton, weighted(0));
        row.addView(startButton, weighted(dp(8)));
        row.addView(stopButton, weighted(dp(8)));
        bottomBar.addView(row, fullWidth(0, dp(8), 0, 0));
        mainRoot.addView(bottomBar);

        mainRoot.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(android.view.WindowInsets.Type.systemBars()
                    | android.view.WindowInsets.Type.ime());
            header.setPadding(dp(20), bars.top + dp(16), dp(20), dp(18));
            bottomBar.setPadding(dp(16), dp(10), dp(16), dp(12) + bars.bottom);
            return android.view.WindowInsets.CONSUMED;
        });

        setMode(0);
        buildGallery();
        setContentView(mainRoot);
        // only valid once the window's view exists (after setContentView)
        try {
            android.view.WindowInsetsController wic = getWindow().getInsetsController();
            if (wic != null) wic.setSystemBarsAppearance(
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                            | android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS);
        } catch (Throwable t) { Diag.log("insets controller: " + t); }
    }

    private void setMode(int m) {
        modeIndex = m;
        boolean vids = m == 1, dup = m == 2;
        styleSegment(modePhotos, m == 0);
        styleSegment(modeVideos, vids);
        styleSegment(modeDupes, dup);
        photoOpts.setVisibility(m == 0 ? View.VISIBLE : View.GONE);
        videoOpts.setVisibility(vids ? View.VISIBLE : View.GONE);
        dupOpts.setVisibility(dup ? View.VISIBLE : View.GONE);
        afterCard.setVisibility(dup ? View.GONE : View.VISIBLE);
        startButton.setVisibility(dup ? View.GONE : View.VISIBLE);
        scanButton.setText(dup ? "Find duplicates" : "Scan");
        deleteOriginals.setText(vids ? "Delete original videos after conversion"
                : "Delete original JPEGs after conversion");
        findButton.setText(vids ? "Find video folders" : dup ? "Find picture folders" : "Find photo folders");
        if (vids != scanVideos || dup != scanDup) { items = new ArrayList<>(); galleryButton.setVisibility(View.GONE); }
    }

    private boolean dupMode() { return modeIndex == 2; }

    // ------------------------------------------------------------------ small UI factory
    private android.graphics.drawable.GradientDrawable gradient() {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR, new int[]{0xFF00A389, C_INDIGO});
        return g;
    }

    private android.graphics.drawable.GradientDrawable rounded(int color, int radius) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radius);
        return g;
    }

    private android.graphics.drawable.GradientDrawable outlined(int stroke, int radius) {
        android.graphics.drawable.GradientDrawable g = rounded(C_CARD, radius);
        g.setStroke(dp(1), stroke);
        return g;
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        return t;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(rounded(C_CARD, dp(16)));
        c.setElevation(dp(1));
        c.setPadding(dp(16), dp(14), dp(16), dp(14));
        return c;
    }

    private LinearLayout.LayoutParams cardParams() { return fullWidth(0, 0, 0, dp(12)); }

    private LinearLayout.LayoutParams fullWidth(int l, int t, int r, int bm) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(l, t, r, bm);
        return lp;
    }

    private LinearLayout.LayoutParams weighted(int leftMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(48), 1f);
        lp.leftMargin = leftMargin;
        return lp;
    }

    private TextView section(String s) {
        TextView t = text(s, 15, C_PRIMARY_DARK, true);
        t.setPadding(0, 0, 0, dp(8));
        return t;
    }

    private TextView fieldLabel(String s) {
        TextView t = text(s, 13, C_MUTED, false);
        t.setPadding(0, dp(2), 0, dp(2));
        return t;
    }

    private TextView note(String s) {
        TextView t = text(s, 12, C_MUTED, false);
        t.setPadding(0, dp(6), 0, 0);
        return t;
    }

    private TextView segment(String s) {
        TextView t = text(s, 15, C_PRIMARY_DARK, true);
        t.setGravity(Gravity.CENTER);
        return t;
    }

    private void styleSegment(TextView t, boolean on) {
        t.setBackground(on ? rounded(C_PRIMARY, dp(18)) : null);
        t.setTextColor(on ? Color.WHITE : C_PRIMARY_DARK);
    }

    private CheckBox checkbox(String s) {
        CheckBox c = new CheckBox(this);
        c.setText(s);
        c.setTextSize(14);
        c.setTextColor(C_TEXT);
        c.setButtonTintList(android.content.res.ColorStateList.valueOf(C_PRIMARY));
        c.setPadding(dp(4), dp(6), 0, dp(6));
        return c;
    }

    private android.content.res.ColorStateList enabledColors(int on, int off) {
        return new android.content.res.ColorStateList(
                new int[][]{new int[]{-android.R.attr.state_enabled}, new int[]{}}, new int[]{off, on});
    }

    private Button baseButton(String s) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setStateListAnimator(null);
        b.setMinHeight(dp(44));
        b.setPadding(dp(12), 0, dp(12), 0);
        b.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        return b;
    }

    private Button primaryButton(String s) {
        Button b = baseButton(s);
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setCornerRadius(dp(24));
        g.setColor(enabledColors(C_PRIMARY, 0xFFB0BEC5));
        b.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x33FFFFFF), g, null));
        b.setTextColor(Color.WHITE);
        return b;
    }

    private Button tonalButton(String s) {
        Button b = baseButton(s);
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setCornerRadius(dp(24));
        g.setColor(enabledColors(C_TONAL, 0xFFECEFF1));
        b.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x2200897B), g, null));
        b.setTextColor(enabledColors(C_PRIMARY_DARK, 0xFF9AA5AE));
        return b;
    }

    private Button outlineButton(String s, int color) {
        Button b = baseButton(s);
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setCornerRadius(dp(24));
        g.setColor(C_CARD);
        g.setStroke(dp(1), enabledColors(color, 0xFFCFD8DC));
        b.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x22C62828), g, null));
        b.setTextColor(enabledColors(color, 0xFFB0BEC5));
        return b;
    }

    static final String APP_NAME = ConvertService.APP_NAME;
    private static final int REQ_MEDIA = 11, REQ_DELETE = 12;
    private static final String[] MEDIA_PERMS = {
            android.Manifest.permission.READ_MEDIA_IMAGES,
            android.Manifest.permission.READ_MEDIA_VIDEO,
            android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
            android.Manifest.permission.ACCESS_MEDIA_LOCATION,
            android.Manifest.permission.POST_NOTIFICATIONS};
    private boolean askedBackground, resumed, deleteOutstanding, deleteDeclined;
    private List<String> deleteRequested = new ArrayList<>();
    private final java.util.Map<String, Long> deleteSizes = new java.util.HashMap<>();
    private Button pendingButton, manageMediaButton;

    private boolean granted(String p) {
        return checkSelfPermission(p) == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    /** Full access to photos and videos (not just a few picked ones). */
    private boolean hasMediaAccess() {
        return granted(android.Manifest.permission.READ_MEDIA_IMAGES)
                && granted(android.Manifest.permission.READ_MEDIA_VIDEO);
    }

    private void requestMediaAccess() {
        boolean partial = granted(android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) && !hasMediaAccess();
        if (partial || shouldShowRequestPermissionRationale(android.Manifest.permission.READ_MEDIA_IMAGES)
                || askedMediaOnce()) {
            requestPermissions(MEDIA_PERMS, REQ_MEDIA);
            if (askedMediaOnce() && !partial) {
                // denied twice: Android won't show the dialog again – send the user to app settings
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
            }
        } else {
            requestPermissions(MEDIA_PERMS, REQ_MEDIA);
        }
        getPreferences(MODE_PRIVATE).edit().putBoolean("askedMedia", true).apply();
    }

    private boolean askedMediaOnce() { return getPreferences(MODE_PRIVATE).getBoolean("askedMedia", false); }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == REQ_MEDIA) refreshAccessUi();
    }

    /** Asks once per launch to be left alone by battery optimisation (via the settings list – no special permission). */
    private void askBackgroundPermissions() {
        if (askedBackground) return;
        askedBackground = true;
        android.os.PowerManager pm = getSystemService(android.os.PowerManager.class);
        if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName())
                && !getPreferences(MODE_PRIVATE).getBoolean("batteryAsked", false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("batteryAsked", true).apply();
            new AlertDialog.Builder(this)
                    .setTitle("Allow overnight runs?")
                    .setMessage("So long conversions keep going with the screen off, set " + APP_NAME
                            + " to \"Unrestricted\" / \"Not optimised\" in the battery list that opens next.")
                    .setPositiveButton("Open battery settings", (d, w) ->
                            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)))
                    .setNegativeButton("Not now", null)
                    .show();
        }
    }

    private void refreshAccessUi() {
        boolean ok = hasMediaAccess();
        boolean partial = !ok && granted(android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED);
        permButton.setText(partial ? "Allow access to ALL photos & videos (only some are allowed)"
                : "Allow access to photos & videos");
        permButton.setVisibility(ok ? View.GONE : View.VISIBLE);
        manageMediaButton.setVisibility(ok && !MediaStore.canManageMedia(this) ? View.VISIBLE : View.GONE);
        if (worker == null && !running) { startButton.setEnabled(ok); scanButton.setEnabled(ok); }
        updatePendingUi();
    }

    @Override
    protected void onPause() {
        resumed = false;
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!uiReady) return;
        resumed = true;
        showPreviousCrash();
        if (hasMediaAccess()) askBackgroundPermissions();
        refreshAccessUi();
        if (worker == null && running) {
            // a run started from a previous screen is still going in the background
            startButton.setEnabled(false);
            scanButton.setEnabled(false);
            stopButton.setEnabled(true);
            status.setText("A run is still going in the background – check the notification, or tap Stop.");
        }
        maybeRequestDeletes(false);
    }

    // ------------------------------------------------------------------ deleting originals (MediaStore)
    private void updatePendingUi() {
        int n = Pending.size();
        if (pendingButton == null) return;
        pendingButton.setVisibility(n > 0 ? View.VISIBLE : View.GONE);
        if (n > 0) pendingButton.setText(String.format(Locale.US, "Delete %d originals (frees ≈%.0f MB)",
                n, Pending.bytes() / 1e6));
    }

    /**
     * Asks Android to delete queued originals. Only possible while the app is on screen. Automatic
     * requests happen when a run ends, when 50+ are queued, or when storage runs low; `force` is a tap.
     */
    private void maybeRequestDeletes(boolean force) {
        updatePendingUi();
        if (!resumed || deleteOutstanding || Pending.size() == 0) return;
        if (!force) {
            if (deleteDeclined) return;
            boolean lowSpace = freeBytes() < LOW_SPACE;
            if (running && Pending.size() < 50 && !lowSpace) return;
        }
        deleteOutstanding = true;
        final List<String> paths = Pending.snapshot();
        thumbPool.submit(() -> {
            final List<Uri> uris = Pending.urisFor(getContentResolver(), paths);
            deleteSizes.clear();
            for (String p : paths) deleteSizes.put(p, new File(p).length());
            ui.post(() -> {
                if (uris.isEmpty()) {
                    deleteOutstanding = false;
                    appendLog("Nothing to delete: Android doesn't list those files any more.");
                    finishDeletes(paths);
                    return;
                }
                try {
                    deleteRequested = paths;
                    android.app.PendingIntent pi = MediaStore.createDeleteRequest(getContentResolver(), uris);
                    startIntentSenderForResult(pi.getIntentSender(), REQ_DELETE, null, 0, 0, 0);
                } catch (Throwable t) {
                    deleteOutstanding = false;
                    appendLog("Could not ask Android to delete: " + t);
                }
            });
        });
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code != REQ_DELETE) return;
        deleteOutstanding = false;
        if (result != RESULT_OK) {
            deleteDeclined = true;
            appendLog("Deletion not approved – originals kept. Tap \"Delete … originals\" to try again.");
            updatePendingUi();
            return;
        }
        deleteDeclined = false;
        finishDeletes(deleteRequested);
    }

    private void finishDeletes(List<String> paths) {
        List<String> rescan = new ArrayList<>();
        long freed = Pending.settle(paths, deleteSizes, rescan);
        int gone = 0;
        for (String p : paths) if (!new File(p).exists()) gone++;
        if (gone > 0) appendLog(String.format(Locale.US, "Deleted %d originals · freed %.0f MB", gone, freed / 1e6));
        scanFiles(rescan);
        // reflect deletions in the review gallery
        for (Item it : items) {
            if (it.kind == K_CONVERT && it.group > 0 && !it.file.exists()) {
                it.kind = K_DONE;
                it.selected = false;
                it.tag = "#" + it.group + " deleted";
            }
        }
        if (galleryShown) { adapter.notifyDataSetChanged(); updateGalleryHeader(); }
        android.app.NotificationManager nm = getSystemService(android.app.NotificationManager.class);
        if (nm != null && Pending.size() == 0) nm.cancel(2);
        updatePendingUi();
    }

    private static final long LOW_SPACE = 600L * 1024 * 1024;

    static long freeBytes() {
        try {
            return new android.os.StatFs(Environment.getExternalStorageDirectory().getPath()).getAvailableBytes();
        } catch (Throwable t) {
            return Long.MAX_VALUE;
        }
    }

    /** Called on the worker thread before each file: pauses while storage is low and originals await approval. */
    private boolean waitForSpace() {
        while (freeBytes() < LOW_SPACE && !cancel.get() && !ConvertService.timedOut) {
            if (Pending.size() == 0) {
                appendLog("Storage is almost full and nothing is waiting to be deleted – stopping.");
                return false;
            }
            String msg = String.format(Locale.US, "Paused – storage almost full. Open the app to approve deleting %d originals.",
                    Pending.size());
            setStatus(msg);
            postAttention(msg);
            ui.post(() -> maybeRequestDeletes(false));
            try { Thread.sleep(3000); } catch (InterruptedException e) { return false; }
        }
        return !cancel.get();
    }

    /** A tap-to-open notification (id 2) for things that need the user. */
    private void postAttention(String text) {
        try {
            android.app.NotificationManager nm = getSystemService(android.app.NotificationManager.class);
            if (nm == null) return;
            if (nm.getNotificationChannel("attention") == null)
                nm.createNotificationChannel(new android.app.NotificationChannel("attention", "Needs your attention",
                        android.app.NotificationManager.IMPORTANCE_DEFAULT));
            Intent open = new Intent(this, MainActivity.class)
                    .setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            android.app.PendingIntent pi = android.app.PendingIntent.getActivity(this, 2, open,
                    android.app.PendingIntent.FLAG_IMMUTABLE | android.app.PendingIntent.FLAG_UPDATE_CURRENT);
            nm.notify(2, new android.app.Notification.Builder(this, "attention")
                    .setSmallIcon(android.R.drawable.stat_notify_more)
                    .setContentTitle(APP_NAME)
                    .setContentText(text)
                    .setStyle(new android.app.Notification.BigTextStyle().bigText(text))
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build());
        } catch (Throwable ignored) { }
    }

    /** Stop reason shown when Android's background time budget ran out. */
    private static String stopWord() {
        return ConvertService.timedOut ? "Paused (Android's background time limit for today) – open the app and tap again to continue."
                : cancel.get() ? "Stopped." : "Done.";
    }

    private boolean crashShown;

    /** If the app crashed last time, show that trace once, then archive the file. */
    private void showPreviousCrash() {
        if (crashShown) return;
        crashShown = true;
        try {
            File f = Diag.crashFile();
            if (!f.exists() || f.length() == 0) return;
            String txt = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            if (txt.length() > 6000) txt = txt.substring(txt.length() - 6000);
            File seen = new File(Diag.dir(), "spacesaver_crash.seen.txt");
            seen.delete();
            f.renameTo(seen);
            final String shown = txt;
            new AlertDialog.Builder(this)
                    .setTitle(APP_NAME + " crashed last time")
                    .setMessage(shown)
                    .setPositiveButton("Copy", (d, w) -> {
                        android.content.ClipboardManager cm = getSystemService(android.content.ClipboardManager.class);
                        if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("crash", shown));
                    })
                    .setNegativeButton("Close", null)
                    .show();
        } catch (Throwable ignored) { }
    }

    // predictive back (Android 13+; required when targeting Android 16): only intercept in the gallery
    private final android.window.OnBackInvokedCallback galleryBack = () -> showMain();
    private boolean backRegistered;

    private void setGalleryBack(boolean on) {
        if (on == backRegistered) return;
        backRegistered = on;
        if (on) getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, galleryBack);
        else getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(galleryBack);
    }

    @Override
    protected void onDestroy() {
        // a running scan/convert keeps going in the background (ConvertService keeps us alive)
        if (worker == null) thumbPool.shutdownNow();
        super.onDestroy();
    }

    private Spinner spinner(String[] values) {
        Spinner sp = new Spinner(this);
        sp.setBackground(outlined(C_LINE, dp(10)));
        sp.setPadding(dp(4), dp(2), dp(4), dp(2));
        sp.setMinimumHeight(dp(44));
        ArrayAdapter<String> a = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, values);
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sp.setAdapter(a);
        return sp;
    }

    private boolean videoMode() { return modeIndex == 1; }

    private TextView label(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setPadding(0, dp(8), 0, 0);
        return t;
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private void updateQualityLabel() {
        qualityLabel.setText("Quality " + quality.getProgress() + "  ·  60 looks the same as the original");
    }

    private void appendLog(String s) {
        Diag.log(s);
        if (!uiReady) return;
        ui.post(() -> {
            CharSequence cur = log.getText();
            if (cur.length() > 30000) cur = cur.subSequence(cur.length() - 20000, cur.length());
            log.setText(cur + s + "\n");
            String last = s.contains("\n") ? s.substring(0, s.indexOf('\n')) : s;
            lastLine.setText(last);
        });
    }

    private void setStatus(String s) {
        ui.post(() -> status.setText(s));
        if (worker != null) ConvertService.update(getApplicationContext(), s);
    }

    private void beginRun() {
        cancel.set(false);
        running = true;
        try { ConvertService.start(this, "Starting…"); } catch (Throwable t) { appendLog("Background mode unavailable: " + t); }
        startButton.setEnabled(false);
        scanButton.setEnabled(false);
        galleryButton.setEnabled(false);
        stopButton.setEnabled(true);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        log.setText("");
        lastLine.setText("");
    }

    private void endRun(Runnable after) {
        ui.post(() -> {
            worker = null;
            running = false;
            try { ConvertService.stop(this); } catch (Throwable ignored) { }
            startButton.setEnabled(true);
            scanButton.setEnabled(true);
            galleryButton.setEnabled(true);
            stopButton.setEnabled(false);
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (after != null) after.run();
        });
    }

    private File currentDir() {
        File dir = new File(folder.getText().toString().trim());
        if (!dir.isDirectory()) { setStatus("Folder not found: " + dir); return null; }
        return dir;
    }

    // ================================================================== find folders
    /** Walks the whole shared storage, totals JPEGs per folder and offers the biggest ones. */
    private void findFolders() {
        if (worker != null) return;
        final File root = Environment.getExternalStorageDirectory();
        final boolean vids = videoMode();
        final String what = vids ? "videos" : dupMode() ? "pictures" : "JPEGs";
        findButton.setEnabled(false);
        setStatus("Looking for photo folders…");
        new Thread(() -> {
            java.util.Map<String, long[]> stats = new java.util.HashMap<>();
            walkForJpegs(root, root, stats, 0, dupMode() ? KIND_PICTURE : vids ? KIND_VIDEO : KIND_JPEG);
            List<java.util.Map.Entry<String, long[]>> list = new ArrayList<>(stats.entrySet());
            Collections.sort(list, (a, b) -> Long.compare(b.getValue()[1], a.getValue()[1]));
            long totalN = 0, totalB = 0;
            for (java.util.Map.Entry<String, long[]> e : list) { totalN += e.getValue()[0]; totalB += e.getValue()[1]; }

            List<String> labels = new ArrayList<>(), paths = new ArrayList<>();
            labels.add(String.format(Locale.US, "Whole phone (every folder) — %,d %s · %s", totalN, what, human(totalB)));
            paths.add(root.getAbsolutePath());
            for (int i = 0; i < Math.min(40, list.size()); i++) {
                java.util.Map.Entry<String, long[]> e = list.get(i);
                String rel = root.toPath().relativize(new File(e.getKey()).toPath()).toString();
                labels.add(String.format(Locale.US, "%s — %,d %s · %s",
                        rel.isEmpty() ? "(top level)" : rel, e.getValue()[0], what, human(e.getValue()[1])));
                paths.add(e.getKey());
            }
            final long fn = totalN;
            ui.post(() -> {
                findButton.setEnabled(true);
                setStatus(String.format(Locale.US, "Found %,d %s in %d folders", fn, what, list.size()));
                if (list.isEmpty()) return;
                new AlertDialog.Builder(this)
                        .setTitle("Folders with " + what + " (biggest first)")
                        .setItems(labels.toArray(new String[0]), (d, which) -> {
                            folder.setText(paths.get(which));
                            items = new ArrayList<>();
                            galleryButton.setVisibility(View.GONE);
                            setStatus("Folder set – tap Scan");
                        })
                        .setNegativeButton("Cancel", null)
                        .show();
            });
        }).start();
    }

    private static void walkForJpegs(File root, File dir, java.util.Map<String, long[]> stats, int depth, int vids) {
        if (depth > 12) return;
        String rel = root.toPath().relativize(dir.toPath()).toString();
        if (rel.equals("Android/data") || rel.equals("Android/obb")) return;   // app-private, not accessible
        if (vids == KIND_PICTURE && rel.equals("Android")) return;          // app folders skipped for duplicates
        File[] list = dir.listFiles();
        if (list == null) return;
        long n = 0, bytes = 0;
        for (File f : list) {
            if (f.getName().startsWith(".")) continue;
            if (f.isDirectory()) walkForJpegs(root, f, stats, depth + 1, vids);
            else if (wanted(f.getName(), vids)) { n++; bytes += f.length(); }
        }
        if (n > 0) stats.put(dir.getAbsolutePath(), new long[]{n, bytes});
    }

    private static String human(long b) {
        return b >= 1e9 ? String.format(Locale.US, "%.1f GB", b / 1e9) : String.format(Locale.US, "%.0f MB", b / 1e6);
    }

    // ================================================================== convert
    private void convertAll() {
        final File dir = currentDir();
        if (dir == null) return;
        final boolean strip = stripMotion.isChecked(), shrink = downscale.isChecked();
        final int q = quality.getProgress();
        final boolean del = deleteOriginals.isChecked();
        final int enc = encoderSpinner.getSelectedItemPosition();
        final boolean vids = videoMode();
        final int res = resSpinner.getSelectedItemPosition(), vq = vqSpinner.getSelectedItemPosition();
        confirmDelete(-1, () -> {
            beginRun();
            worker = new Thread(() -> {
                List<File> files = new ArrayList<>();
                collect(dir, files, vids ? KIND_VIDEO : KIND_JPEG);
                Collections.sort(files);
                appendLog("Found " + files.size() + (vids ? " videos in " : " JPEGs in ") + dir);
                if (vids) convertVideos(files, res, vq, del);
                else convertFiles(files, strip, shrink, q, del, enc);
            });
            worker.start();
        });
    }

    private void convertSelected() {
        if (scanDup) { deleteSelectedDuplicates(); return; }
        final List<File> files = new ArrayList<>();
        for (Item it : items) if (it.selected && it.convertible()) files.add(it.file);
        if (files.isEmpty()) { galleryHeader.setText("Nothing selected."); return; }
        final boolean strip = scanStrip, shrink = scanShrink;
        final int q = quality.getProgress();
        final boolean del = deleteOriginals.isChecked();
        final int enc = encoderSpinner.getSelectedItemPosition();
        confirmDelete(files.size(), () -> {
            showMain();
            beginRun();
            appendLog("Converting " + files.size() + " selected photos");
            final boolean vids = scanVideos;
            final int res = scanRes, vq = scanVq;
            worker = new Thread(() -> {
                if (vids) convertVideos(files, res, vq, del);
                else convertFiles(files, strip, shrink, q, del, enc);
            });
            worker.start();
        });
    }

    private void confirmDelete(int n, Runnable go) {
        if (!deleteOriginals.isChecked()) { go.run(); return; }
        new AlertDialog.Builder(this)
                .setTitle("Delete originals?")
                .setMessage((n < 0 ? "All converted" : n + " selected") + (videoMode() ? " videos" : " JPEGs")
                        + " will be deleted after conversion. This cannot be undone.")
                .setPositiveButton("Convert & delete", (d, w) -> go.run())
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Runs on the worker thread. */
    private void convertFiles(List<File> files, boolean strip, boolean shrink, int q, boolean del, int enc) {
        String encName = enc == ENC_HEIFWRITER ? "androidx HeifWriter" : HevcHeif.pickEncoder(enc);
        appendLog("Quality " + q + " · encoder: " + (encName == null ? "NONE for this mode" : encName)
                + (enc == HevcHeif.MODE_HW_QP ? " · QP " + HevcHeif.qpFor(q) : ""));
        if (encName == null) {
            appendLog("This phone has no encoder for that mode – pick another one. " + encoderInfo());
            setStatus("No encoder");
            endRun(null);
            return;
        }
        long before = 0, after = 0;
        int ok = 0, motion = 0, exists = 0, bigger = 0, fail = 0, stripped = 0, scaled = 0;
        List<String> scan = new ArrayList<>();
        final java.util.Map<String, Integer> outcome = new java.util.HashMap<>();

        for (int i = 0; i < files.size() && !cancel.get() && !ConvertService.timedOut; i++) {
            if (!waitForSpace()) break;
            File f = files.get(i);
            setStatus(String.format(Locale.US, "%d / %d · saved %.1f MB%s", i + 1, files.size(),
                    (before - after) / 1e6, Pending.size() > 0 ? " · " + Pending.size() + " to delete" : ""));
            long origSize = f.length();
            File out = new File(f.getParentFile(), baseName(f) + ".heic");
            int r;
            try {
                r = convert(f, out, q, strip, shrink, enc);
            } catch (Throwable t) {
                r = FAIL;
                appendLog("FAIL " + f.getName() + ": " + t);
            }
            outcome.put(f.getAbsolutePath(), r);
            switch (r) {
                case OK:
                    ok++;
                    appendLog(String.format(Locale.US, "ok %s  %.2f MB → %.2f MB (%.0f%%)", f.getName(),
                            origSize / 1e6, out.length() / 1e6, 100.0 * out.length() / Math.max(1, origSize)));
                    if (lastStripped) stripped++;
                    if (lastDownscaled) scaled++;
                    before += origSize;
                    after += out.length();
                    scan.add(out.getAbsolutePath());
                    if (del) { Pending.add(f, null); ui.post(() -> maybeRequestDeletes(false)); }
                    break;
                case SKIP_MOTION: motion++; break;
                case SKIP_EXISTS:
                    exists++;
                    if (del && out.length() > 0) Pending.add(f, null);   // converted earlier, original still there
                    break;
                case SKIP_BIGGER:
                    bigger++;
                    appendLog(String.format(Locale.US, "not smaller, JPEG kept: %s  JPEG %.2f MB → HEIC %.2f MB (%+.0f%%)",
                            f.getName(), origSize / 1e6, lastHeicSize / 1e6,
                            100.0 * (lastHeicSize - origSize) / Math.max(1, origSize)));
                    break;
                default: fail++;
            }
            if (scan.size() >= 50) { scanFiles(scan); scan.clear(); }
        }
        scanFiles(scan);

        appendLog(String.format(Locale.US,
                "%s\nConverted %d (motion stripped %d, downscaled %d) · motion skipped %d"
                        + " · already done %d · not smaller %d · failed %d\n"
                        + "%.1f MB → %.1f MB (saved %.1f MB)%s",
                stopWord(), ok, stripped, scaled, motion, exists, bigger, fail,
                before / 1e6, after / 1e6, (before - after) / 1e6,
                del ? "\n" + Pending.size() + " originals waiting for your approval to delete."
                        : "\nOriginals kept – tick 'Delete originals' to free the space."));
        setStatus(ConvertService.timedOut ? "Paused – time limit" : cancel.get() ? "Stopped" : "Done");
        endRun(() -> {
            afterRunDeletes();
            // keep the scan: mark what was just processed so the next batch can continue from it
            for (Item it : items) {
                Integer res = outcome.get(it.file.getAbsolutePath());
                if (res == null) continue;
                it.selected = false;
                if (res == OK || res == SKIP_EXISTS) {
                    File heic = new File(it.file.getParentFile(), baseName(it.file) + ".heic");
                    it.kind = K_DONE;
                    it.action = "converted";
                    it.tag = heic.exists() ? String.format(Locale.US, "done · %.1fMB", heic.length() / 1e6) : "done";
                    if (!it.file.exists() && heic.exists()) it.file = heic;   // original deleted: show the HEIC
                } else if (res == SKIP_BIGGER) {
                    it.kind = K_DONE;
                    it.action = "kept JPEG (HEIC not smaller)";
                    it.tag = "kept · not smaller";
                } else if (res == SKIP_MOTION) {
                    it.kind = K_SKIP_MOTION;
                    it.tag = "motion · skip";
                } else {
                    it.tag = "failed – " + it.tag;
                }
            }
            galleryButton.setVisibility(items.isEmpty() ? View.GONE : View.VISIBLE);
        });
    }

    /** When a run ends: ask to delete queued originals now, or leave a notification if the app isn't on screen. */
    private void afterRunDeletes() {
        if (Pending.size() == 0) return;
        if (resumed) maybeRequestDeletes(false);
        else postAttention(String.format(Locale.US, "Done. Tap to delete %d converted originals and free ≈%.0f MB.",
                Pending.size(), Pending.bytes() / 1e6));
    }

    private void scanFiles(List<String> paths) {
        if (!paths.isEmpty())
            MediaScannerConnection.scanFile(this, paths.toArray(new String[0]), null, null);
    }

    // ================================================================== scan (dry run)
    private void startScan() {
        final File dir = currentDir();
        if (dir == null) return;
        if (dupMode()) { startDupScan(dir); return; }
        final boolean strip = stripMotion.isChecked(), shrink = downscale.isChecked();
        final boolean vids = videoMode();
        final int res = resSpinner.getSelectedItemPosition(), vq = vqSpinner.getSelectedItemPosition();
        beginRun();

        worker = new Thread(() -> {
            List<File> files = new ArrayList<>();
            collect(dir, files, vids ? KIND_VIDEO : KIND_JPEG);
            Collections.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            appendLog("SCAN (nothing is changed) – " + files.size() + (vids ? " videos in " : " JPEGs in ") + dir);

            String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
            File report = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOCUMENTS), "heicify_scan_" + stamp + ".csv");
            report.getParentFile().mkdirs();

            List<Item> result = new ArrayList<>();
            try (PrintWriter csv = new PrintWriter(new FileWriter(report))) {
                csv.println("file,megapixels,size_mb,motion_photo,action,est_heic_mb");
                for (int i = 0; i < files.size() && !cancel.get(); i++) {
                    File f = files.get(i);
                    setStatus(String.format(Locale.US, "Scanning %d / %d", i + 1, files.size()));
                    Item it = vids ? analyseVideo(dir, f, res, vq) : analyse(dir, f, strip, shrink);
                    result.add(it);
                    csv.printf(Locale.US, "\"%s\",%.1f,%.2f,%s,%s,%.2f%n", it.rel, it.px / 1e6,
                            it.size / 1e6, it.motion ? "yes" : "no", it.action, it.est / 1e6);
                }
            } catch (Exception e) {
                appendLog("Could not write report: " + e);
            }
            MediaScannerConnection.scanFile(this, new String[]{report.getAbsolutePath()}, null, null);

            int nConv = 0, nScale = 0, nStrip = 0, nSkip = 0, nDone = 0, nErr = 0;
            long total = 0, est = 0;
            for (Item it : result) {
                switch (it.kind) {
                    case K_CONVERT:
                        nConv++;
                        if (it.scale) nScale++;
                        if (it.motion) nStrip++;
                        total += it.size;
                        est += (long) it.est;
                        break;
                    case K_SKIP_MOTION: case K_SKIP: nSkip++; break;
                    case K_DONE: nDone++; break;
                    default: nErr++;
                }
            }
            appendLog(String.format(Locale.US,
                    "%s\nWill convert %d (downscale %d, strip motion %d)\n"
                            + "Skipped %d · already converted %d · unreadable %d\n"
                            + "Estimated: %.0f MB → %.0f MB (save ≈%.0f MB)\nFull list: %s",
                    ConvertService.timedOut ? "Scan paused (time limit)." : cancel.get() ? "Scan stopped." : "Scan complete.",
                    nConv, nScale, nStrip, nSkip, nDone, nErr,
                    total / 1e6, est / 1e6, (total - est) / 1e6, report.getAbsolutePath()));
            setStatus(cancel.get() ? "Scan stopped" : "Scan complete");

            endRun(() -> {
                items = result;
                scanStrip = strip;
                scanShrink = shrink;
                scanVideos = vids;
                scanDup = false;
                scanRes = res;
                scanVq = vq;
                galleryButton.setVisibility(items.isEmpty() ? View.GONE : View.VISIBLE);
                if (!items.isEmpty()) showGallery();
            });
        });
        worker.start();
    }

    private Item analyse(File dir, File f, boolean strip, boolean shrink) {
        Item it = new Item();
        it.file = f;
        it.rel = dir.toPath().relativize(f.toPath()).toString();
        it.size = f.length();
        if (new File(f.getParentFile(), baseName(f) + ".heic").exists()) {
            it.kind = K_DONE;
            it.action = "already converted";
            it.tag = "done";
            return it;
        }
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            if (o.outWidth <= 0) throw new IllegalStateException("not a readable JPEG");
            it.px = (double) o.outWidth * o.outHeight;
            byte[][] ht = headTail(f);
            it.motion = isMotion(ht[0], ht[1]);
            long still = it.motion ? stillSizeFromHead(ht[0], it.size) : it.size;

            if (it.motion && !strip) {
                it.kind = K_SKIP_MOTION;
                it.action = "skip (motion photo)";
                it.tag = "motion · skip";
                it.est = it.size;
                return it;
            }
            it.kind = K_CONVERT;
            it.selected = true;
            List<String> parts = new ArrayList<>(), tags = new ArrayList<>();
            parts.add("HEIC");
            double ratio = 1;
            if (it.motion) { parts.add("strip motion"); tags.add("−motion"); }
            if (shrink && it.px > TOLERANCE_PX) {
                it.scale = true;
                double t = targetPixels(it.px);
                ratio = t / it.px;
                parts.add(String.format(Locale.US, "downscale %.0f→%.1f MP", it.px / 1e6, t / 1e6));
                tags.add(String.format(Locale.US, "%.0f→%.0fMP", it.px / 1e6, t / 1e6));
            }
            it.est = still * 0.5 * ratio;   // HEIC ≈ half a JPEG at the same quality
            it.action = String.join(" + ", parts);
            tags.add(String.format(Locale.US, "%.1f→%.1fMB", it.size / 1e6, it.est / 1e6));
            it.tag = String.join(" ", tags);
        } catch (Throwable t) {
            it.kind = K_ERROR;
            it.action = "error: " + t.getClass().getSimpleName();
            it.tag = "unreadable";
        }
        return it;
    }

    // ================================================================== duplicates
    private void startDupScan(File dir) {
        final int threshold = Dupes.THRESHOLDS[dupSpinner.getSelectedItemPosition()];
        beginRun();
        worker = new Thread(() -> {
            List<File> files = new ArrayList<>();
            collect(dir, files, KIND_PICTURE);
            appendLog("DUPLICATE SCAN (nothing is changed) – " + files.size() + " pictures in " + dir
                    + " · up to " + threshold + "/256 bits apart");
            List<Dupes.Entry> es = new ArrayList<>();
            int bad = 0;
            for (int i = 0; i < files.size() && !cancel.get(); i++) {
                setStatus(String.format(Locale.US, "Fingerprinting %d / %d", i + 1, files.size()));
                try { es.add(Dupes.fingerprint(files.get(i))); }
                catch (Throwable t) { bad++; }
            }
            setStatus("Comparing " + es.size() + " pictures…");
            List<List<Dupes.Entry>> groups = cancel.get() ? new ArrayList<>() : Dupes.group(es, threshold);
            // biggest savings first
            Collections.sort(groups, (a, b) -> Long.compare(savings(b), savings(a)));

            List<Item> result = new ArrayList<>();
            long freed = 0;
            int copies = 0;
            for (int g = 0; g < groups.size(); g++) {
                List<Dupes.Entry> grp = groups.get(g);
                int best = Dupes.bestIndex(grp);
                Dupes.Entry keep = grp.get(best);
                String keepRel = dir.toPath().relativize(keep.file.toPath()).toString();
                // kept copy first, then the others
                List<Dupes.Entry> ordered = new ArrayList<>(grp);
                ordered.remove(best);
                ordered.add(0, keep);
                for (Dupes.Entry e : ordered) {
                    Item it = new Item();
                    it.file = e.file;
                    it.rel = dir.toPath().relativize(e.file.toPath()).toString();
                    it.size = e.size;
                    it.px = (double) e.width * e.height;
                    it.group = g + 1;
                    it.keep = e == keep;
                    it.kind = K_CONVERT;
                    it.selected = !it.keep;
                    it.est = it.keep ? it.size : 0;
                    it.tag = String.format(Locale.US, "#%d %s · %.0fMP %.1fMB", it.group,
                            it.keep ? "keep" : "copy", it.px / 1e6, it.size / 1e6);
                    it.action = it.keep ? "best copy (most pixels) – kept by default"
                            : "duplicate of " + keepRel;
                    if (!it.keep) { freed += it.size; copies++; }
                    result.add(it);
                }
            }
            appendLog(String.format(Locale.US, "%s\n%d groups · %d extra copies · deleting them frees ≈%.0f MB%s",
                    cancel.get() ? "Stopped." : "Done.", groups.size(), copies, freed / 1e6,
                    bad > 0 ? " · " + bad + " unreadable" : ""));
            setStatus(groups.isEmpty() ? "No duplicates found" : "Duplicates found – review them");
            endRun(() -> {
                items = result;
                scanDup = true;
                scanVideos = false;
                galleryButton.setVisibility(items.isEmpty() ? View.GONE : View.VISIBLE);
                if (!items.isEmpty()) showGallery();
            });
        });
        worker.start();
    }

    private static long savings(List<Dupes.Entry> g) {
        long total = 0, max = 0;
        for (Dupes.Entry e : g) { total += e.size; max = Math.max(max, e.size); }
        return total - max;
    }

    private void deleteSelectedDuplicates() {
        // never delete every copy of a picture
        java.util.Map<Integer, int[]> left = new java.util.HashMap<>();
        for (Item it : items) {
            if (it.group == 0 || it.kind != K_CONVERT) continue;
            int[] c = left.get(it.group);
            if (c == null) { c = new int[2]; left.put(it.group, c); }
            c[0]++;
            if (it.selected) c[1]++;
        }
        final List<Item> del = new ArrayList<>();
        int unsafe = 0;
        long bytes = 0;
        for (Item it : items) {
            if (!it.selected || it.kind != K_CONVERT) continue;
            int[] c = left.get(it.group);
            if (c != null && c[1] >= c[0]) { unsafe++; continue; }
            del.add(it);
            bytes += it.size;
        }
        if (del.isEmpty()) {
            galleryHeader.setText(unsafe > 0 ? "Every copy of those pictures is selected – keep at least one per group."
                    : "Nothing selected.");
            return;
        }
        final int skippedGroups = unsafe;
        new AlertDialog.Builder(this)
                .setTitle("Delete " + del.size() + " duplicates?")
                .setMessage(String.format(Locale.US, "This frees ≈%.0f MB. Files are deleted permanently, not to "
                        + "the Recycle bin. Android may ask you to confirm.%s", bytes / 1e6, skippedGroups > 0
                        ? "\n\n" + skippedGroups + " pictures are skipped because every copy in their group was selected." : ""))
                .setPositiveButton("Delete", (d, w) -> {
                    // Android removes other apps' files only through its own delete request
                    for (Item it : del) {
                        Pending.add(it.file, null);
                        appendLog("delete requested: " + it.rel + " (" + it.action + ")");
                    }
                    deleteDeclined = false;
                    maybeRequestDeletes(true);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private Item analyseVideo(File dir, File f, int res, int vq) {
        Item it = new Item();
        it.video = true;
        it.file = f;
        it.rel = dir.toPath().relativize(f.toPath()).toString();
        it.size = f.length();
        if (f.getName().toLowerCase(Locale.US).endsWith("_hevc.mp4")) {
            it.kind = K_DONE; it.action = "converted copy"; it.tag = "done (converted copy)";
            return it;
        }
        if (new File(f.getParentFile(), baseName(f) + "_hevc.mp4").exists()) {
            it.kind = K_DONE; it.action = "already converted"; it.tag = "done";
            return it;
        }
        try {
            VideoProbe.Info info = VideoProbe.probe(f);
            VideoProbe.Plan plan = VideoProbe.plan(info, it.size, res, vq);
            it.px = (double) info.displayW * info.displayH;
            it.durationS = info.durationS;
            it.scale = plan.presentationHeight > 0;
            it.action = plan.reason;
            if (!plan.convert) {
                it.kind = K_SKIP;
                it.est = it.size;
                it.tag = plan.reason.replace(" – skipped", "") + " · skip";
                return it;
            }
            it.kind = K_CONVERT;
            it.selected = true;
            it.est = plan.estBytes;
            it.tag = String.format(Locale.US, "%s%s %.0f→%.0fMB",
                    it.scale ? VideoProbe.shortLabel(info) + "→" + Math.min(plan.outW, plan.outH) + "p " : "",
                    duration(info.durationS), it.size / 1e6, it.est / 1e6);
        } catch (Throwable t) {
            it.kind = K_ERROR;
            it.action = "error: " + t.getClass().getSimpleName();
            it.tag = "unreadable";
        }
        return it;
    }

    private static String duration(double s) {
        int t = (int) Math.round(s);
        return t >= 60 ? String.format(Locale.US, "%d:%02d", t / 60, t % 60) : t + "s";
    }

    // ================================================================== video conversion
    /** Runs on the worker thread. */
    private void convertVideos(List<File> files, int res, int vq, boolean del) {
        appendLog("Videos · " + RES_LABELS[res] + " · " + VQ_LABELS[vq]);
        long before = 0, after = 0;
        int ok = 0, skipped = 0, bigger = 0, fail = 0;
        List<String> scan = new ArrayList<>();
        final java.util.Map<String, Integer> outcome = new java.util.HashMap<>();
        final java.util.Map<String, File> newFile = new java.util.HashMap<>();

        for (int i = 0; i < files.size() && !cancel.get() && !ConvertService.timedOut; i++) {
            if (!waitForSpace()) break;
            File f = files.get(i);
            String prefix = String.format(Locale.US, "Video %d / %d · saved %.0f MB · ", i + 1, files.size(),
                    (before - after) / 1e6);
            setStatus(prefix + "starting");
            // written next to the original (our own file, so we may rename/delete it); ignored by scans
            File tmp = new File(f.getParentFile(), baseName(f) + PARTIAL + ".mp4");
            try {
                VideoProbe.Info info = VideoProbe.probe(f);
                VideoProbe.Plan plan = VideoProbe.plan(info, f.length(), res, vq);
                if (!plan.convert) {
                    skipped++;
                    outcome.put(f.getAbsolutePath(), SKIP_MOTION);
                    appendLog("skip " + f.getName() + ": " + plan.reason);
                    continue;
                }
                tmp.delete();
                long t0 = System.currentTimeMillis();
                runTransformer(f, tmp, plan, prefix);
                long origSize = f.length(), outSize = tmp.length();
                if (outSize == 0) throw new IllegalStateException("empty output");
                if (outSize >= origSize) {
                    tmp.delete();
                    bigger++;
                    outcome.put(f.getAbsolutePath(), SKIP_BIGGER);
                    appendLog(String.format(Locale.US, "not smaller, kept: %s %.0f MB → %.0f MB",
                            f.getName(), origSize / 1e6, outSize / 1e6));
                    continue;
                }
                String meta = metaCheck(tmp, info);
                long mtime = f.lastModified();
                File dest = new File(f.getParentFile(), baseName(f) + "_hevc.mp4");
                if (!tmp.renameTo(dest)) throw new IllegalStateException("rename failed");
                try { dest.setLastModified(mtime); } catch (Throwable ignored) { }
                if (del) {
                    // after Android deletes the original, the copy takes over its name (mp4 originals only)
                    boolean mp4 = f.getName().toLowerCase(Locale.US).endsWith(".mp4");
                    Pending.add(f, mp4 ? dest : null);
                    ui.post(() -> maybeRequestDeletes(false));
                }
                scan.add(dest.getAbsolutePath());
                ok++;
                before += origSize;
                after += dest.length();
                outcome.put(f.getAbsolutePath(), OK);
                newFile.put(f.getAbsolutePath(), dest);
                appendLog(String.format(Locale.US, "ok %s  %.0f MB → %.0f MB (%.0f%%) in %ds%s",
                        f.getName(), origSize / 1e6, dest.length() / 1e6, 100.0 * dest.length() / origSize,
                        (System.currentTimeMillis() - t0) / 1000, meta));
            } catch (Throwable t) {
                fail++;
                outcome.put(f.getAbsolutePath(), FAIL);
                if (tmp.exists() && f.exists()) tmp.delete();
                appendLog("FAIL " + f.getName() + ": " + t);
            }
            if (scan.size() >= 20) { scanFiles(scan); scan.clear(); }
        }
        scanFiles(scan);

        appendLog(String.format(Locale.US,
                "%s\nConverted %d · skipped %d · not smaller %d · failed %d\n%.0f MB → %.0f MB (saved %.0f MB)%s",
                stopWord(), ok, skipped, bigger, fail,
                before / 1e6, after / 1e6, (before - after) / 1e6,
                del ? "\n" + Pending.size() + " originals waiting for your approval to delete."
                        : "\nOriginals kept – converted copies end in _hevc.mp4."));
        setStatus(ConvertService.timedOut ? "Paused – time limit" : cancel.get() ? "Stopped" : "Done");
        endRun(() -> {
            afterRunDeletes();
            for (Item it : items) {
                Integer r = outcome.get(it.file.getAbsolutePath());
                if (r == null) continue;
                it.selected = false;
                if (r == OK) {
                    File d = newFile.get(it.file.getAbsolutePath());
                    it.kind = K_DONE;
                    it.action = "converted";
                    if (d != null) {
                        it.tag = String.format(Locale.US, "done · %.0fMB", d.length() / 1e6);
                        if (!it.file.exists()) it.file = d;
                    }
                } else if (r == SKIP_BIGGER) {
                    it.kind = K_DONE; it.tag = "kept · not smaller";
                } else if (r == SKIP_MOTION) {
                    it.kind = K_SKIP;
                } else {
                    it.tag = "failed – " + it.tag;
                }
            }
            galleryButton.setVisibility(items.isEmpty() ? View.GONE : View.VISIBLE);
        });
    }

    /** Re-encodes one video with Media3 Transformer (must be driven from the main looper). */
    private void runTransformer(File in, File out, VideoProbe.Plan plan, String prefix) throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        final Exception[] error = new Exception[1];
        final Transformer[] holder = new Transformer[1];
        ui.post(() -> {
            try {
                Transformer t = new Transformer.Builder(this)
                        .setVideoMimeType(MimeTypes.VIDEO_H265)
                        .setEncoderFactory(new DefaultEncoderFactory.Builder(this)
                                .setRequestedVideoEncoderSettings(new VideoEncoderSettings.Builder()
                                        .setBitrate(plan.videoBitrate).build())
                                .setEnableFallback(true)
                                .build())
                        .setMuxerFactory(new InAppMuxer.Factory.Builder().build())
                        .addListener(new Transformer.Listener() {
                            @Override
                            public void onCompleted(Composition composition, ExportResult result) {
                                latch.countDown();
                            }

                            @Override
                            public void onError(Composition composition, ExportResult result,
                                                ExportException e) {
                                error[0] = e;
                                latch.countDown();
                            }
                        })
                        .build();
                holder[0] = t;
                List<Effect> fx = new ArrayList<>();
                if (plan.presentationHeight > 0) fx.add(Presentation.createForHeight(plan.presentationHeight));
                EditedMediaItem item = new EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(in)))
                        .setEffects(new Effects(Collections.<AudioProcessor>emptyList(), fx))
                        .build();
                t.start(item, out.getAbsolutePath());
            } catch (Exception e) {
                error[0] = e;
                latch.countDown();
            }
        });
        final ProgressHolder progress = new ProgressHolder();
        while (!latch.await(500, TimeUnit.MILLISECONDS)) {
            if (cancel.get() || ConvertService.timedOut) {
                ui.post(() -> { if (holder[0] != null) holder[0].cancel(); });
                Thread.sleep(500);
                out.delete();
                throw new java.util.concurrent.CancellationException("stopped");
            }
            ui.post(() -> {
                Transformer t = holder[0];
                if (t != null && t.getProgress(progress) == Transformer.PROGRESS_STATE_AVAILABLE)
                {
                    status.setText(prefix + progress.progress + "%");
                    ConvertService.update(getApplicationContext(), prefix + progress.progress + "%");
                }
            });
        }
        if (error[0] != null) throw error[0];
    }

    /** Reports whether date and location survived (only mentions what the original had). */
    private static String metaCheck(File out, VideoProbe.Info in) {
        if (!in.hasDate && !in.hasLocation) return "";
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(out.getAbsolutePath());
            String d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE);
            boolean date = d != null && !d.startsWith("1904") && !d.startsWith("1970");
            boolean loc = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION) != null;
            return (in.hasDate ? " · date " + (date ? "✓" : "✗") : "") + (in.hasLocation ? " · location " + (loc ? "✓" : "✗") : "");
        } catch (Exception e) {
            return "";
        } finally {
            try { r.release(); } catch (Exception ignored) { }
        }
    }

    // ================================================================== gallery
    private TextView galleryCount;

    private void buildGallery() {
        galleryRoot = new LinearLayout(this);
        galleryRoot.setOrientation(LinearLayout.VERTICAL);
        galleryRoot.setBackgroundColor(C_BG);

        // top bar
        galleryTop = new LinearLayout(this);
        galleryTop.setOrientation(LinearLayout.VERTICAL);
        galleryTop.setBackground(gradient());
        galleryTop.setPadding(dp(8), dp(8), dp(16), dp(12));
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = text("←", 26, Color.WHITE, false);
        back.setPadding(dp(12), dp(4), dp(16), dp(4));
        back.setOnClickListener(v -> showMain());
        titleRow.addView(back);
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(text("Review", 22, Color.WHITE, true));
        galleryCount = text("", 13, 0xDDFFFFFF, false);
        titles.addView(galleryCount);
        titleRow.addView(titles);
        galleryTop.addView(titleRow);
        galleryRoot.addView(galleryTop);

        // tools strip
        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.VERTICAL);
        tools.setBackgroundColor(C_CARD);
        tools.setElevation(dp(2));
        tools.setPadding(dp(12), dp(10), dp(12), dp(6));

        LinearLayout rowA = new LinearLayout(this);
        rowA.setGravity(Gravity.CENTER_VERTICAL);
        filterSpinner = spinner(FILTERS);
        filterSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> p, View v, int pos, long id) { applyFilter(); }
            public void onNothingSelected(AdapterView<?> p) { }
        });
        rowA.addView(filterSpinner, new LinearLayout.LayoutParams(0, dp(44), 1f));
        batchSize = new EditText(this);
        batchSize.setInputType(InputType.TYPE_CLASS_NUMBER);
        batchSize.setText("200");
        batchSize.setTextSize(15);
        batchSize.setGravity(Gravity.CENTER);
        batchSize.setBackground(outlined(C_LINE, dp(10)));
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(dp(68), dp(44));
        bp.leftMargin = dp(8);
        rowA.addView(batchSize, bp);
        Button selBatch = tonalButton("Select N");
        selBatch.setOnClickListener(v -> selectBatch());
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        sp.leftMargin = dp(8);
        rowA.addView(selBatch, sp);
        tools.addView(rowA);

        LinearLayout rowB = new LinearLayout(this);
        rowB.setGravity(Gravity.CENTER_VERTICAL);
        TextView all = link("Select all");
        all.setOnClickListener(v -> setVisibleSelected(true));
        TextView none = link("Unselect all");
        none.setOnClickListener(v -> setVisibleSelected(false));
        rowB.addView(all);
        rowB.addView(none);
        TextView hint = text("Tap to pick · hold to preview", 12, C_MUTED, false);
        hint.setGravity(Gravity.END);
        rowB.addView(hint, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tools.addView(rowB, fullWidth(0, dp(4), 0, 0));
        galleryRoot.addView(tools);

        // grid
        GridView grid = new GridView(this);
        grid.setNumColumns(3);
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setHorizontalSpacing(dp(6));
        grid.setVerticalSpacing(dp(6));
        grid.setPadding(dp(8), dp(8), dp(8), dp(8));
        grid.setClipToPadding(false);
        grid.setSelector(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        adapter = new GalleryAdapter();
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((p, v, pos, id) -> {
            Item it = visible.get(pos);
            if (!it.convertible()) return;
            it.selected = !it.selected;
            adapter.notifyDataSetChanged();
            updateGalleryHeader();
        });
        grid.setOnItemLongClickListener((p, v, pos, id) -> { preview(visible.get(pos)); return true; });
        galleryRoot.addView(grid, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // bottom bar
        galleryBottom = new LinearLayout(this);
        galleryBottom.setOrientation(LinearLayout.VERTICAL);
        galleryBottom.setBackgroundColor(C_CARD);
        galleryBottom.setElevation(dp(8));
        galleryBottom.setPadding(dp(16), dp(10), dp(16), dp(12));
        galleryHeader = text("", 13, C_TEXT, false);
        galleryBottom.addView(galleryHeader);
        goButton = primaryButton("Convert selected");
        goButton.setOnClickListener(v -> convertSelected());
        galleryBottom.addView(goButton, fullWidth(0, dp(8), 0, 0));
        galleryRoot.addView(galleryBottom);

        galleryRoot.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(android.view.WindowInsets.Type.systemBars()
                    | android.view.WindowInsets.Type.ime());
            galleryTop.setPadding(dp(8), bars.top + dp(8), dp(16), dp(12));
            galleryBottom.setPadding(dp(16), dp(10), dp(16), dp(12) + bars.bottom);
            return android.view.WindowInsets.CONSUMED;
        });
    }

    private TextView link(String s) {
        TextView t = text(s, 14, C_PRIMARY, true);
        t.setPadding(dp(4), dp(8), dp(16), dp(8));
        return t;
    }

    private boolean galleryIsDup;

    private void showGallery() {
        if (galleryIsDup != scanDup) {
            galleryIsDup = scanDup;
            ArrayAdapter<String> a = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item,
                    scanDup ? FILTERS_DUP : FILTERS);
            a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            filterSpinner.setAdapter(a);
        }
        goButton.setText(scanDup ? "Delete selected" : "Convert selected");
        applyFilter();
        setGalleryBack(true);
        setContentView(galleryRoot);
        galleryShown = true;
    }

    private void showMain() {
        setContentView(mainRoot);
        galleryShown = false;
        setGalleryBack(false);
    }

    private boolean matchesFilter(Item it, int f) {
        if (scanDup) {
            if (f == 1) return it.selected;
            if (f == 2) return !it.selected;
            return true;
        }
        switch (f) {
            case 1: return it.kind == K_CONVERT;
            case 2: return it.kind == K_CONVERT && it.scale;
            case 3: return it.kind == K_CONVERT && it.motion;
            case 4: return it.kind != K_CONVERT;
            default: return true;
        }
    }

    private void applyFilter() {
        int f = filterSpinner.getSelectedItemPosition();
        visible.clear();
        for (Item it : items) if (matchesFilter(it, f)) visible.add(it);
        adapter.notifyDataSetChanged();
        updateGalleryHeader();
    }

    /** Unselects everything, then selects the first N convertible photos in the current filter/order. */
    private void selectBatch() {
        int n;
        try { n = Integer.parseInt(batchSize.getText().toString().trim()); } catch (Exception e) { n = 0; }
        if (n <= 0) { galleryHeader.setText("Enter a batch size above 0."); return; }
        for (Item it : items) it.selected = false;
        int picked = 0;
        for (Item it : visible) {
            if (picked >= n) break;
            if (it.convertible()) { it.selected = true; picked++; }
        }
        adapter.notifyDataSetChanged();
        updateGalleryHeader();
    }

    private void setVisibleSelected(boolean sel) {
        for (Item it : visible) if (it.convertible()) it.selected = sel;
        adapter.notifyDataSetChanged();
        updateGalleryHeader();
    }

    private void updateGalleryHeader() {
        int conv = 0, sel = 0;
        long size = 0, est = 0;
        for (Item it : items) {
            if (!it.convertible()) continue;
            conv++;
            if (it.selected) { sel++; size += it.size; est += (long) it.est; }
        }
        if (scanDup) {
            int groups = 0;
            long del = 0;
            for (Item it : items) {
                groups = Math.max(groups, it.group);
                if (it.selected && it.kind == K_CONVERT) del += it.size;
            }
            galleryCount.setText(String.format(Locale.US, "%d groups of duplicates · %d pictures", groups, items.size()));
            galleryHeader.setText(String.format(Locale.US, "%d selected to delete · frees ≈%.0f MB", sel, del / 1e6));
            return;
        }
        galleryCount.setText(String.format(Locale.US, "%d shown · %d can be converted", visible.size(), conv));
        galleryHeader.setText(String.format(Locale.US,
                "%d selected · ≈%.0f MB → %.0f MB · saves ≈%.0f MB%s%s",
                sel, size / 1e6, est / 1e6, (size - est) / 1e6,
                scanVideos ? " · videos" : (scanStrip ? " · strip motion" : ""),
                scanVideos ? "" : (scanShrink ? " · downscale" : "")));
    }

    /** Square tile: height follows width. */
    static class SquareFrame extends FrameLayout {
        SquareFrame(Context c) { super(c); }
        @Override protected void onMeasure(int w, int h) { super.onMeasure(w, w); }
    }

    static class Holder {
        SquareFrame tile;
        ImageView img;
        TextView check, label;
        GradientDrawable labelBg;
        volatile String path;
    }

    class GalleryAdapter extends BaseAdapter {
        @Override public int getCount() { return visible.size(); }
        @Override public Object getItem(int i) { return visible.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override
        public View getView(int pos, View convertView, ViewGroup parent) {
            Holder h;
            if (convertView == null) {
                h = new Holder();
                h.tile = new SquareFrame(MainActivity.this);
                h.tile.setPadding(dp(3), dp(3), dp(3), dp(3));
                h.tile.setClipToOutline(true);

                h.img = new ImageView(MainActivity.this);
                h.img.setScaleType(ImageView.ScaleType.CENTER_CROP);
                h.img.setBackground(rounded(0xFFDDE3E8, dp(10)));
                h.img.setClipToOutline(true);
                h.tile.addView(h.img, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

                h.check = new TextView(MainActivity.this);
                h.check.setGravity(Gravity.CENTER);
                h.check.setTextColor(Color.WHITE);
                h.check.setTextSize(14);
                FrameLayout.LayoutParams cl = new FrameLayout.LayoutParams(dp(26), dp(26), Gravity.TOP | Gravity.END);
                cl.setMargins(0, dp(4), dp(4), 0);
                h.tile.addView(h.check, cl);

                h.label = new TextView(MainActivity.this);
                h.label.setTextColor(Color.WHITE);
                h.label.setTextSize(10);
                android.graphics.drawable.GradientDrawable lb = new android.graphics.drawable.GradientDrawable();
                lb.setColor(0x99000000);
                float r = dp(10);
                lb.setCornerRadii(new float[]{0, 0, 0, 0, r, r, r, r});
                h.label.setBackground(lb);
                h.labelBg = lb;
                h.label.setPadding(dp(3), dp(1), dp(3), dp(1));
                h.label.setMaxLines(2);
                h.tile.addView(h.label, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

                h.tile.setTag(h);
                convertView = h.tile;
            } else {
                h = (Holder) convertView.getTag();
            }

            Item it = visible.get(pos);
            String path = it.file.getAbsolutePath();
            h.path = path;
            Bitmap cached = thumbs.get(path);
            if (cached != null) h.img.setImageBitmap(cached);
            else { h.img.setImageDrawable(null); loadThumb(it.file, h, path); }

            h.label.setText(it.tag);
            h.labelBg.setColor(it.group == 0 ? 0x99000000 : (it.group % 2 == 1 ? 0xCC00796B : 0xCC3949AB));
            GradientDrawable circle = new GradientDrawable();
            circle.setShape(GradientDrawable.OVAL);
            if (it.convertible() && scanDup) {
                // duplicates: selected = will be deleted (red ✕); unselected = kept
                h.check.setVisibility(View.VISIBLE);
                h.check.setText(it.selected ? "✕" : "✓");
                circle.setColor(it.selected ? C_DANGER : C_PRIMARY);
                circle.setStroke(dp(2), Color.WHITE);
                h.check.setBackground(circle);
                h.tile.setBackground(it.selected ? rounded(C_DANGER, dp(12)) : null);
                h.img.setAlpha(it.selected ? 0.7f : 1f);
            } else if (it.convertible()) {
                h.check.setVisibility(View.VISIBLE);
                h.check.setText(it.selected ? "✓" : "");
                circle.setColor(it.selected ? C_PRIMARY : 0x66000000);
                circle.setStroke(dp(2), Color.WHITE);
                h.check.setBackground(circle);
                h.tile.setBackground(it.selected ? rounded(C_PRIMARY, dp(12)) : null);
                h.img.setAlpha(it.selected ? 1f : 0.6f);
            } else {
                h.check.setVisibility(View.GONE);
                h.tile.setBackground(null);
                h.img.setAlpha(0.35f);
            }
            return convertView;
        }
    }

    private void loadThumb(File f, Holder h, String path) {
        thumbPool.submit(() -> {
            if (!path.equals(h.path)) return;          // scrolled away already
            Bitmap b = isVideoFile(f) ? videoThumb(f, 320) : decodeScaled(f, 320);
            if (b == null) return;
            thumbs.put(path, b);
            ui.post(() -> { if (path.equals(h.path)) h.img.setImageBitmap(b); });
        });
    }

    private void preview(Item it) {
        thumbPool.submit(() -> {
            Bitmap b = it.video ? videoThumb(it.file, 1280) : decodeScaled(it.file, 1600);
            ui.post(() -> {
                ImageView iv = new ImageView(this);
                iv.setAdjustViewBounds(true);
                iv.setImageBitmap(b);
                new AlertDialog.Builder(this)
                        .setTitle(it.file.getName())
                        .setMessage(it.video
                                ? String.format(Locale.US, "%s · %.0f MB · %.1f MP\n%s", duration(it.durationS),
                                        it.size / 1e6, it.px / 1e6, it.action)
                                : String.format(Locale.US, "%.1f MP · %.1f MB\n%s", it.px / 1e6,
                                        it.size / 1e6, it.action))
                        .setView(iv)
                        .setPositiveButton("Close", null)
                        .show();
            });
        });
    }

    private static boolean isVideoFile(File f) {
        String n = f.getName().toLowerCase(Locale.US);
        return n.endsWith(".mp4") || n.endsWith(".mov");
    }

    private static Bitmap videoThumb(File f, int size) {
        try {
            return ThumbnailUtils.createVideoThumbnail(f, new Size(size, size), null);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Decode for display: power-of-two subsampling, then EXIF rotation. */
    private static Bitmap decodeScaled(File f, int target) {
        try {
            return Dupes.decodeOriented(f, target);
        } catch (Throwable ignored) { }
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            int s = 1;
            while (o.outWidth / (s * 2) >= target && o.outHeight / (s * 2) >= target) s *= 2;
            o = new BitmapFactory.Options();
            o.inSampleSize = s;
            Bitmap b = BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            if (b == null) return null;
            int rot = new ExifInterface(f.getAbsolutePath()).getRotationDegrees();
            if (rot != 0) {
                Matrix m = new Matrix();
                m.postRotate(rot);
                Bitmap r = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
                if (r != b) b.recycle();
                b = r;
            }
            return b;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Which HEIC/HEVC encoder the phone has and whether it honours a quality setting. */
    private static String encoderInfo() {
        StringBuilder sb = new StringBuilder();
        try {
            for (MediaCodecInfo ci : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (!ci.isEncoder()) continue;
                for (String type : ci.getSupportedTypes()) {
                    if (!type.equalsIgnoreCase("image/vnd.android.heic") && !type.equalsIgnoreCase("video/hevc")) continue;
                    MediaCodecInfo.EncoderCapabilities ec = ci.getCapabilitiesForType(type).getEncoderCapabilities();
                    boolean cq = ec.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ);
                    if (sb.length() > 0) sb.append("; ");
                    sb.append(ci.getName()).append(" [").append(type.endsWith("heic") ? "HEIC" : "HEVC")
                            .append(cq ? ", CQ " + ec.getQualityRange() : ", no CQ").append("]");
                }
            }
        } catch (Throwable t) {
            sb.append("encoder info unavailable: ").append(t);
        }
        return sb.length() == 0 ? "no HEVC encoder found" : "encoders: " + sb;
    }

    // ================================================================== helpers
    private static final int KIND_JPEG = 0, KIND_VIDEO = 1, KIND_PICTURE = 2;
    /** Marker in names of files still being written (they get renamed when complete). */
    static final String PARTIAL = ".partial-spacesaver";

    private static void collect(File dir, List<File> out, int kind) {
        File[] list = dir.listFiles();
        if (list == null) return;
        for (File f : list) {
            if (f.getName().startsWith(".")) continue;
            if (f.isDirectory()) {
                if (kind == KIND_PICTURE && isAppFolder(f)) continue;
                collect(f, out, kind);
            } else if (wanted(f.getName(), kind)) out.add(f);
        }
    }

    /** Android/ (app-owned folders such as WhatsApp) directly under shared storage. */
    private static boolean isAppFolder(File d) {
        return d.getName().equals("Android")
                && d.getParentFile() != null
                && d.getParentFile().getAbsolutePath().equals(Environment.getExternalStorageDirectory().getAbsolutePath());
    }

    private static boolean wanted(String name, int kind) {
        String n = name.toLowerCase(Locale.US);
        if (n.contains(".heicify.tmp") || n.contains(PARTIAL)) return false;
        if (kind == KIND_VIDEO) return n.endsWith(".mp4") || n.endsWith(".mov");
        if (kind == KIND_PICTURE) return n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".heic")
                || n.endsWith(".heif") || n.endsWith(".png") || n.endsWith(".webp");
        return n.endsWith(".jpg") || n.endsWith(".jpeg");
    }

    private static String baseName(File f) {
        String n = f.getName();
        int dot = n.lastIndexOf('.');
        return dot > 0 ? n.substring(0, dot) : n;
    }

    /** First 256 KB and last 64 KB of a file — enough for XMP and motion-photo markers. */
    private static byte[][] headTail(File f) throws java.io.IOException {
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            long len = raf.length();
            int hn = (int) Math.min(len, 256 * 1024);
            byte[] head = new byte[hn];
            raf.readFully(head);
            int tn = (int) Math.max(0, Math.min(64 * 1024, len - hn));
            byte[] tail = new byte[tn];
            if (tn > 0) { raf.seek(len - tn); raf.readFully(tail); }
            return new byte[][]{head, tail};
        }
    }

    /** Same rule as isMotionPhoto(), from head/tail only. */
    private static boolean isMotion(byte[] head, byte[] tail) {
        String h = new String(head, StandardCharsets.ISO_8859_1);
        if (h.contains("MotionPhoto") || h.contains("MicroVideo")) return true;
        return new String(tail, StandardCharsets.ISO_8859_1).contains("MotionPhoto");
    }

    /** Still-image size from the XMP video offset; Samsung-style files fall back to an estimate. */
    private static long stillSizeFromHead(byte[] head, long len) {
        String h = new String(head, StandardCharsets.ISO_8859_1);
        Matcher m = MICRO_OFFSET.matcher(h);
        if (m.find()) return Math.max(0, len - Long.parseLong(m.group(1)));
        m = MP_ITEM.matcher(h);
        if (m.find()) return Math.max(0, len - Long.parseLong(m.group(1) != null ? m.group(1) : m.group(2)));
        return (long) (len * 0.4);
    }

    /** Megapixels the downscale step will actually produce (power-of-two decode, then exact scale). */
    private static double targetPixels(double px) {
        int sample = 1;
        while (px / ((double) (sample * 2) * (sample * 2)) >= TARGET_PX * 0.99) sample *= 2;
        double afterSample = px / ((double) sample * sample);
        return afterSample > TOLERANCE_PX ? TARGET_PX : afterSample;
    }

    private static final Pattern MICRO_OFFSET = Pattern.compile("MicroVideoOffset=\"(\\d+)\"");
    private static final Pattern MP_ITEM = Pattern.compile(
            "Item:Semantic=\"MotionPhoto\"[^>]*?Item:Length=\"(\\d+)\"|Item:Length=\"(\\d+)\"[^>]*?Item:Semantic=\"MotionPhoto\"");

    /** Approximate size of the still image inside a motion photo (file size minus embedded video). */
    private static long stillSize(byte[] d) {
        String head = new String(d, 0, Math.min(d.length, 256 * 1024), StandardCharsets.ISO_8859_1);
        Matcher m = MICRO_OFFSET.matcher(head);
        if (m.find()) return Math.max(0, d.length - Long.parseLong(m.group(1)));
        m = MP_ITEM.matcher(head);
        if (m.find()) {
            String g = m.group(1) != null ? m.group(1) : m.group(2);
            return Math.max(0, d.length - Long.parseLong(g));
        }
        // Samsung: video follows a "MotionPhoto_Data" marker
        String all = new String(d, StandardCharsets.ISO_8859_1);
        int idx = all.indexOf("MotionPhoto_Data");
        if (idx > 0) return idx;
        return (long) (d.length * 0.4);
    }

    // ================================================================== conversion
    private int convert(File in, File out, int q, boolean strip, boolean shrink, int enc) throws Exception {
        lastStripped = false;
        lastDownscaled = false;
        lastHeicSize = 0;
        if (out.exists()) return SKIP_EXISTS;
        byte[] data = Files.readAllBytes(in.toPath());
        if (isMotionPhoto(data)) {
            if (!strip) return SKIP_MOTION;
            // The embedded video sits after the JPEG's end marker; decoding only reads the still,
            // and only the EXIF block (not the motion XMP) is copied, so the HEIC is a plain photo.
            lastStripped = true;
        }

        int rotation = new ExifInterface(in.getAbsolutePath()).getRotationDegrees();
        byte[] exif = extractExif(data);

        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, o);
        double px = (double) o.outWidth * o.outHeight;

        o = new BitmapFactory.Options();
        o.inPreferredConfig = Bitmap.Config.ARGB_8888;
        boolean scaleIt = shrink && px > TOLERANCE_PX;
        if (scaleIt) {
            // decode at a power-of-two reduction first (fast, low memory), e.g. 50 MP → 12.5 MP
            int sample = 1;
            while (px / ((double) (sample * 2) * (sample * 2)) >= TARGET_PX * 0.99) sample *= 2;
            o.inSampleSize = sample;
        }
        Bitmap bmp = BitmapFactory.decodeByteArray(data, 0, data.length, o);
        data = null;
        if (bmp == null) { appendLog("FAIL decode " + in.getName()); return FAIL; }
        if (scaleIt) {
            double cur = (double) bmp.getWidth() * bmp.getHeight();
            if (cur > TOLERANCE_PX) {
                double k = Math.sqrt(TARGET_PX / cur);
                int nw = Math.max(1, (int) Math.round(bmp.getWidth() * k));
                int nh = Math.max(1, (int) Math.round(bmp.getHeight() * k));
                Bitmap scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true);
                if (scaled != bmp) bmp.recycle();
                bmp = scaled;
            }
            lastDownscaled = true;
            // the copied EXIF still states the camera's resolution – correct it for the new size
            if (exif != null) ExifDims.patch(exif, bmp.getWidth(), bmp.getHeight());
        }

        // encode into the app's private cache first (shared folders only accept media files)
        File tmp = new File(getCacheDir(), "encoding.heic");
        tmp.delete();
        if (enc != ENC_HEIFWRITER) {
            try {
                HevcHeif.encode(bmp, rotation, exif, tmp.getAbsolutePath(), enc, q);
            } catch (Exception e) {
                tmp.delete();
                throw e;
            } finally {
                bmp.recycle();
            }
            return finish(in, out, tmp);
        }
        HeifWriter w = null;
        try {
            w = new HeifWriter.Builder(tmp.getAbsolutePath(), bmp.getWidth(), bmp.getHeight(),
                    HeifWriter.INPUT_MODE_BITMAP)
                    .setQuality(q)
                    .setRotation(rotation)
                    .setMaxImages(1)
                    .build();
            w.start();
            w.addBitmap(bmp);
            if (exif != null) w.addExifData(0, exif, 0, exif.length);
            w.stop(120_000);
        } catch (Exception e) {
            tmp.delete();
            throw e;
        } finally {
            if (w != null) w.close();
            bmp.recycle();
        }
        return finish(in, out, tmp);
    }

    private int finish(File in, File out, File tmp) throws java.io.IOException {
        if (!tmp.exists() || tmp.length() == 0) { tmp.delete(); return FAIL; }
        lastHeicSize = tmp.length();
        if (tmp.length() >= in.length()) { tmp.delete(); return SKIP_BIGGER; }
        // copy next to the original under a temporary name, then rename: a crash never leaves a
        // half-written .heic that a later run would mistake for a finished conversion
        File partial = new File(out.getParentFile(), baseName(out) + PARTIAL + ".heic");
        partial.delete();
        try {
            java.nio.file.Files.copy(tmp.toPath(), partial.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally {
            tmp.delete();
        }
        if (!partial.renameTo(out)) { partial.delete(); return FAIL; }
        try { out.setLastModified(in.lastModified()); } catch (Throwable ignored) { }
        return OK;
    }

    /** Google (MotionPhoto / MicroVideo XMP) and Samsung (MotionPhoto_Data trailer) motion photos. */
    private static boolean isMotionPhoto(byte[] d) {
        int head = Math.min(d.length, 256 * 1024);
        String h = new String(d, 0, head, StandardCharsets.ISO_8859_1);
        if (h.contains("MotionPhoto") || h.contains("MicroVideo")) return true;
        int tailStart = Math.max(head, d.length - 64 * 1024);
        if (tailStart < d.length) {
            String t = new String(d, tailStart, d.length - tailStart, StandardCharsets.ISO_8859_1);
            return t.contains("MotionPhoto");
        }
        return false;
    }

    /** Returns the APP1 Exif payload starting with "Exif\0\0", or null. */
    private static byte[] extractExif(byte[] b) {
        int len = b.length;
        if (len < 4 || (b[0] & 0xFF) != 0xFF || (b[1] & 0xFF) != 0xD8) return null;
        int i = 2;
        while (i + 4 <= len) {
            if ((b[i] & 0xFF) != 0xFF) return null;
            int m = b[i + 1] & 0xFF;
            if (m == 0xFF) { i++; continue; }
            if (m == 0x01 || (m >= 0xD0 && m <= 0xD7)) { i += 2; continue; }
            if (m == 0xDA || m == 0xD9) return null;
            int segLen = ((b[i + 2] & 0xFF) << 8) | (b[i + 3] & 0xFF);
            int start = i + 4, payload = segLen - 2;
            if (payload < 0 || start + payload > len) return null;
            if (m == 0xE1 && payload >= 6 && b[start] == 'E' && b[start + 1] == 'x' && b[start + 2] == 'i'
                    && b[start + 3] == 'f' && b[start + 4] == 0 && b[start + 5] == 0) {
                return Arrays.copyOfRange(b, start, start + payload);
            }
            i = start + payload;
        }
        return null;
    }
}
