package app.lawnchair.glass;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RuntimeShader;
import android.graphics.Shader;
import android.os.Handler;
import android.os.Looper;
import android.view.PixelCopy;
import android.view.RoundedCorner;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;

import java.io.File;
import java.nio.file.Files;

import org.json.JSONObject;

import com.android.launcher3.allapps.AllAppsTransitionController;

/**
 * Full-screen liquid-glass sheet that sits between the scrim and the search UI.
 * progress follows AllAppsTransitionController's drop-in: 1 = closed (sheet above the screen),
 * 0 = open (sheet covers the whole screen, status bar included).
 *
 * Backdrop = still snapshot of the home screen, taken as the pull starts: the system wallpaper
 * (copied in by sync.sh; the launcher can't read it itself) with a PixelCopy of the launcher
 * window drawn on top. A small blurred copy is made once per open, so nothing blurs per frame.
 *
 * Looks ship in assets/glasssearch/. Live tuning files (files/glasssearch/ in the launcher's data
 * dir, pushed by ~/glasssearch/sync.sh) override them:
 *   glass_sheet.agsl  recompiled when its mtime changes, checked on every open
 *   glass.json        re-read on every open
 *   wallpaper.png + wp.txt (crop hint "l t r b")
 */
public class GlassSheet extends View {
    static final String TAG = "GlassSearch";
    static void log(String msg) { android.util.Log.d(TAG, msg); }

    private final File dir;
    private RuntimeShader shader;
    private long shaderStamp = -1;
    private JSONObject cfg = new JSONObject();
    private final Paint paint = new Paint();
    private final Paint fallback = new Paint(Paint.ANTI_ALIAS_FLAG);
    private Bitmap sharp, frosted;
    private BitmapShader sharpShader, frostedShader;
    private Bitmap wallpaper;
    private long wallpaperStamp = -1;
    private float progress = 1f;
    private final float[] tint = {0.08f, 0.08f, 0.1f, 1f};
    private float displayCorner = 123f;
    private int captureGen = 0;
    private boolean loggedDrawError;
    private java.util.Set<String> unknownUniforms = new java.util.HashSet<>();

    // Two looks: PULL = pull-down gesture (sheet drops from the top, edge at its bottom),
    // TAP = search-bar tap (sheet rises with the stock drawer, edge at its top).
    public static final int PULL = 0, TAP = 1;
    private static final String[][] FILES = {{"glass_sheet.agsl", "glass.json"}, {"tap_sheet.agsl", "tap.json"}};
    private final RuntimeShader[] shaders = new RuntimeShader[2];
    private final long[] stamps = {-1, -1};
    private final JSONObject[] cfgs = {new JSONObject(), new JSONObject()};
    @SuppressWarnings("unchecked")
    private final java.util.Set<String>[] unknowns = new java.util.Set[]{new java.util.HashSet<String>(), new java.util.HashSet<String>()};
    private int mode = PULL;
    private AllAppsTransitionController controller;

    public GlassSheet(Context c) {
        super(c);
        dir = new File(c.getFilesDir(), "glasssearch");
        setWillNotDraw(false);
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setVisibility(GONE);
    }

    /**
     * Selects the look for this open (PULL or TAP), recompiling its shader if the file changed and
     * re-reading its config. True if a shader is ready.
     */
    public boolean prepare(int m) {
        mode = m;
        File f = new File(dir, FILES[m][0]);
        long st = f.lastModified();                      // 0 = no tuning file: bundled asset
        if (shaders[m] == null || st != stamps[m]) {
            try {
                shaders[m] = new RuntimeShader(readLook(FILES[m][0]));
                stamps[m] = st;
                unknowns[m].clear();
                loggedDrawError = false;
                log(FILES[m][0] + " compiled");
            } catch (Throwable t) {
                log(FILES[m][0] + " compile failed (keeping previous): " + t.getMessage());
            }
        }
        try {
            cfgs[m] = new JSONObject(readLook(FILES[m][1]));
        } catch (Throwable t) { /* keep last config */ }
        shader = shaders[m];
        cfg = cfgs[m];
        unknownUniforms = unknowns[m];
        return shader != null;
    }

    /** files/glasssearch/<name> (live tuning via sync.sh) if present, else assets/glasssearch/<name>. */
    private String readLook(String name) throws java.io.IOException {
        File f = new File(dir, name);
        if (f.exists()) return new String(Files.readAllBytes(f.toPath()));
        try (java.io.InputStream in = getContext().getAssets().open("glasssearch/" + name)) {
            return new String(in.readAllBytes());
        }
    }

    public void setTint(int color) {
        tint[0] = Color.red(color) / 255f;
        tint[1] = Color.green(color) / 255f;
        tint[2] = Color.blue(color) / 255f;
        fallback.setColor(Color.rgb(Color.red(color), Color.green(color), Color.blue(color)));
        invalidate();
    }

    private boolean opened;                 // progress went below 1 during this session
    private int frames;

    // ---- per-frame tracking of AllAppsTransitionController.mProgress -------------------------
    // Reading the field before each frame avoids hooking setProgress/applyDropFromTop, which the
    // compiler can inline into their callers (a hook on an inlined method never fires).
    private android.view.ViewTreeObserver.OnPreDrawListener tracker;
    private android.view.ViewTreeObserver trackedObserver;
    private Runnable onClosed;

    public void track(final AllAppsTransitionController controller, Runnable closed) {
        stopTracking();
        this.controller = controller;
        onClosed = closed;
        trackedObserver = ((View) getParent()).getViewTreeObserver();
        tracker = () -> {
            try {
                float p = controller.getProgress();
                if (p != progress || (p < 1f && !opened)) setProgress(p);
                syncContent();
            } catch (Throwable t) { log("track: " + t); stopTracking(); }
            return true;
        };
        trackedObserver.addOnPreDrawListener(tracker);
    }

    private void stopTracking() {
        if (tracker != null && trackedObserver != null && trackedObserver.isAlive())
            trackedObserver.removeOnPreDrawListener(tracker);
        tracker = null;
        trackedObserver = null;
    }

    public boolean isOpen() { return opened; }

    // ---- search UI rides in on the glass ----------------------------------------------------------
    // Pull path only: the apps/search panel is revealed by the glass front instead of the fork's own
    // drop-in (scale + fade on stock timing). Runs in pre-draw, after the controller has set its
    // values for this frame, so ours win. Clip = the frosted area behind the curved band.
    // Dismiss: below the glass front we paint the home snapshot (coverOutside), because the live
    // launcher underneath is still in its search-open state (blurred wallpaper). On close the state
    // flips to NORMAL under that cover and the glass is removed a few frames later (holdCover).
    private boolean coverOutside, holdCover;
    private final Paint coverPaint = new Paint();
    private float lastFront = -1f;               // flat front y (screen px) from the last draw
    private View contentView;
    private void syncContent() {
        if (mode != PULL || !opened || controller == null || holdCover) return;
        try {
            if (contentView == null) contentView = controller.getAppsView();
            View v = contentView;
            if (v == null || lastFront < 0) return;
            int h = getHeight();
            float o = Float.isNaN(fingerO) ? 1f - progress * progress : fingerO;
            float e = Math.max(0f, Math.min(1f, (o - 0.2f) / 0.6f));
            float reveal = e * e * (3f - 2f * e);
            v.setScaleX(1f); v.setScaleY(1f);
            v.setTranslationY(-(1f - o) * 0.12f * h);              // slides down a little slower than the glass
            v.setAlpha(reveal);
            float clip = lastFront - 0.5f * (float) cfg.optDouble("edgeThickness", 200) - v.getTop() - v.getTranslationY();
            v.setClipBounds(new android.graphics.Rect(0, 0, v.getWidth(), Math.max(0, (int) clip)));
        } catch (Throwable t) { log("sync: " + t); controller = null; }
    }

    private void releaseContent() {
        if (contentView != null) {
            contentView.setClipBounds(null);
            contentView.setAlpha(1f);
            contentView.setScaleX(1f); contentView.setScaleY(1f);
            // Hand the panel back to the controller: re-run setProgress with a changed value so its
            // translation/alpha properties really re-apply (they skip unchanged values).
            if (controller != null) {
                try {
                    float p = controller.getProgress();
                    controller.setProgress(p > 0.5f ? p - 0.001f : p + 0.001f);
                    controller.setProgress(p);
                } catch (Throwable t) { log("release content: " + t); }
            }
        }
        contentView = null;
        lastFront = -1f;
    }

    // ---- drag to dismiss ------------------------------------------------------------------------
    /** Search is open: the finger takes the glass from fully open. */
    public void beginDismiss() {
        oSpring.x = 1f; oSpring.v = 0f; oSpring.target = 1f;
        oSpring.set(420f, 0.9f);
        dropSpring.x = dropSpring.v = 0f; dropSpring.target = 0f;
        dropSpring.set(260f, 0.75f);
        fingerO = 1f;
        fingerDragging = true;
        handoffPending = false;
        coverOutside = true;
        jellyKicked = true;                        // no wobble when it settles back open
        ensureLoop();
    }

    /** Dismiss released: close (glass springs up, then `closed` runs) or settle back open. */
    public void releaseDismiss(boolean close, Runnable closed) {
        fingerDragging = false;
        if (close) {
            oSpring.set(240f, 1f);
            oSpring.target = 0f;
            dropSpring.set(240f, 1f);
            fingerCancelled = closed;
        } else {
            oSpring.set(260f, 0.7f);
            oSpring.target = 1f;
            dropSpring.set(90f, 0.28f);
        }
        dropSpring.target = 0f;
        ensureLoop();
    }

    /** Haptic for crossing the open/close point and for landing. */
    public void haptic(int constant) {
        try { performHapticFeedback(constant); } catch (Throwable ignored) {}
    }

    // ---- finger-follow + springs -----------------------------------------------------------------
    // During a pull the sheet's openness o (0 = hidden, 1 = covering the screen) comes from a spring
    // chasing the finger (fingerO); after release it springs to 1 (open) or 0 (cancel). Once the
    // real drawer animation has finished opening, control hands back to mProgress (o = 1 - p^2).
    // jelly: a wobbly spring kicked when a session finishes opening (slab magnification wobbles).
    // motion: |do/dt|, makes the liquid edge's waves swell while the sheet moves.
    private static final class Spring {
        float x, v, target, k, zeta;
        void set(float k, float zeta) { this.k = k; this.zeta = zeta; }
        void step(float dt) {
            float c = 2f * zeta * (float) Math.sqrt(k);
            float a = -k * (x - target) - c * v;
            v += a * dt;
            x += v * dt;
        }
        boolean settled() { return Math.abs(x - target) < 0.002f && Math.abs(v) < 0.02f; }
    }
    private final Spring oSpring = new Spring(), jellySpring = new Spring(), dropSpring = new Spring();
    // The "drop": the liquid front sags toward the touch point (finger while pulling, tap point
    // when tapping), so the glass grows out of where you touched instead of a flat line.
    private float touchX = Float.NaN, touchTargetX = Float.NaN;
    public void setTouchX(float x) { touchTargetX = x; if (Float.isNaN(touchX)) touchX = x; }
    private float dropMax() { return (float) cfg.optDouble("dropDepth", 220.0); }
    private float fingerO = Float.NaN;          // NaN = not in a finger session
    private boolean fingerDragging, handoffPending, jellyKicked, looping;
    private long lastFrameNs;
    private float motion;
    private Runnable fingerCancelled;
    private final android.view.Choreographer.FrameCallback loop = new android.view.Choreographer.FrameCallback() {
        @Override public void doFrame(long now) {
            float dt = lastFrameNs == 0 ? 1f / 120f : Math.min(0.05f, (now - lastFrameNs) / 1e9f);
            lastFrameNs = now;
            boolean busy = false;
            if (!Float.isNaN(fingerO)) {
                float before = oSpring.x;
                // sub-step for stability with stiff springs
                for (int i = 0; i < 4; i++) oSpring.step(dt / 4f);
                fingerO = Math.max(0f, oSpring.x);
                motion = Math.min(1f, Math.abs(oSpring.x - before) / Math.max(dt, 1e-3f) / 4f);
                busy = fingerDragging || !oSpring.settled();
                // Settled open with the drawer at rest: hand back to mProgress (enables dismiss).
                if (!fingerDragging && !handoffPending && oSpring.target == 1f && oSpring.settled() && progress <= 0.01f) {
                    fingerO = Float.NaN;
                    coverOutside = false;
                    kickJelly();
                    busy = true;                       // keep stepping the jelly/drop springs
                }
                if (!fingerDragging && oSpring.target == 0f && oSpring.settled() && coverOutside) {
                    // dismissed: close search under the snapshot cover, then leave once it has settled
                    if (!holdCover) {
                        holdCover = true;
                        Runnable r = fingerCancelled; fingerCancelled = null;
                        if (r != null) r.run();
                        postDelayed(() -> { holdCover = false; coverOutside = false; fingerO = Float.NaN; endSession(); }, 160);
                    }
                    busy = false;
                } else if (!fingerDragging && oSpring.target == 0f && oSpring.settled()) {
                    fingerO = Float.NaN;               // cancelled pull has sprung back: end session
                    endSession();
                    Runnable r = fingerCancelled; fingerCancelled = null;
                    if (r != null) r.run();
                    busy = false;
                }
            } else {
                motion = 0f;
            }
            if (!Float.isNaN(touchTargetX) && !Float.isNaN(touchX)) {
                touchX += (touchTargetX - touchX) * Math.min(1f, dt * 14f);
                if (Math.abs(touchTargetX - touchX) > 0.5f) busy = true;
            }
            if (dropSpring.x != dropSpring.target || dropSpring.v != 0f) {
                for (int i = 0; i < 4; i++) dropSpring.step(dt / 4f);
                if (dropSpring.settled()) { dropSpring.x = dropSpring.target; dropSpring.v = 0f; }
                else busy = true;
            }
            if (jellySpring.x != 0f || jellySpring.v != 0f) {
                for (int i = 0; i < 4; i++) jellySpring.step(dt / 4f);
                if (jellySpring.settled()) { jellySpring.x = 0f; jellySpring.v = 0f; }
                else busy = true;
            }
            invalidate();
            if (busy) android.view.Choreographer.getInstance().postFrameCallback(this);
            else { looping = false; lastFrameNs = 0; }
        }
    };

    private void ensureLoop() {
        if (looping) return;
        looping = true;
        lastFrameNs = 0;
        android.view.Choreographer.getInstance().postFrameCallback(loop);
    }

    /** Start a finger-driven pull: sheet visible, openness 0, chasing the finger. */
    public void beginFinger() {
        oSpring.x = 0f; oSpring.v = 0f; oSpring.target = 0f;
        oSpring.set(420f, 0.9f);                      // trails the thumb a touch, like liquid
        dropSpring.x = dropSpring.v = 0f; dropSpring.target = 0f;
        dropSpring.set(260f, 0.75f);
        fingerO = 0f;
        fingerDragging = true;
        handoffPending = false;
        jellyKicked = false;
        opened = true; frames = 0;
        progress = 1f;
        setVisibility(VISIBLE);
        log("finger pull started (backdrop " + (sharp != null ? "ready" : "pending") + ")");
        ensureLoop();
    }

    public boolean inFingerSession() { return !Float.isNaN(fingerO); }

    /** Pulled-down search fully open and at rest (drag-to-dismiss may start). */
    public boolean isSettledOpen() {
        return mode == PULL && opened && Float.isNaN(fingerO) && progress <= 0.01f && getVisibility() == VISIBLE;
    }

    /** A number from the current look's config (after prepare), or def. */
    public double configNumber(String key, double def) { return cfg.optDouble(key, def); }

    public void setFingerTarget(float o) {
        oSpring.target = Math.max(0f, Math.min(1f, o));
        ensureLoop();
    }

    public float fingerTarget() { return oSpring.target; }

    /** Finger at (x, y) in screen px: the drop's tip hangs just under it, the flat front above. */
    public void setFingerTip(float x, float y) {
        int h = getHeight() > 0 ? getHeight() : getResources().getDisplayMetrics().heightPixels;
        float tip = y + 24f;
        float drop = Math.min(dropMax(), 0.45f * tip);
        dropSpring.target = drop;
        setTouchX(x);
        setFingerTarget((tip - drop) / h);
    }

    /** How far down the finger has brought the glass (tip), 0..1 of the screen. */
    public float fingerReach() {
        int h = getHeight() > 0 ? getHeight() : getResources().getDisplayMetrics().heightPixels;
        return (oSpring.target * h + dropSpring.target) / h;
    }

    /** Finger lifted: spring open (search is being opened) or back up (cancelled). */
    public void releaseFinger(boolean open, Runnable cancelled) {
        fingerDragging = false;
        if (open) {
            oSpring.set(170f, 0.8f);                   // glides open, a whisper of overshoot
            oSpring.target = 1f;
            handoffPending = true;
            dropSpring.set(90f, 0.28f);                // the drop lets go and the front ripples flat
            dropSpring.target = 0f;
        } else {
            oSpring.set(240f, 1f);                     // clean glide back up, no bounce
            oSpring.target = 0f;
            dropSpring.set(240f, 1f);
            dropSpring.target = 0f;
            fingerCancelled = cancelled;
        }
        ensureLoop();
    }

    private void kickJelly() {
        if (jellyKicked) return;
        jellyKicked = true;
        haptic(android.view.HapticFeedbackConstants.CONFIRM);      // the glass lands
        float kick = (float) cfg.optDouble("jellyKick", 7.0);
        if (kick == 0f) return;
        jellySpring.set((float) cfg.optDouble("jellyStiffness", 140.0), (float) cfg.optDouble("jellyDamping", 0.16));
        jellySpring.target = 0f;
        jellySpring.x = 0f;
        jellySpring.v = kick;
        ensureLoop();
    }

    private void endSession() {
        setVisibility(GONE);
        log("closed after " + frames + " frames (backdrop " + (sharp != null ? "ready" : "MISSING") + ")");
        sharp = frosted = null;            // free the per-open snapshot; wallpaper stays cached
        sharpShader = frostedShader = null;
        captureGen++;                       // ignore a capture still in flight
        opened = false;
        fingerO = Float.NaN;
        fingerDragging = handoffPending = false;
        jellySpring.x = jellySpring.v = 0f;
        dropSpring.x = dropSpring.v = dropSpring.target = 0f;
        touchX = touchTargetX = Float.NaN;
        coverOutside = holdCover = false;
        releaseContent();
        stopTracking();
        Runnable r = onClosed;
        onClosed = null;
        if (r != null) r.run();
    }

    public void setProgress(float p) {
        if (holdCover) { progress = p; return; }       // closing under the cover: ignore the state flip
        float prev = progress;
        progress = p;
        if (!Float.isNaN(fingerO)) {
            // Finger session: position comes from the spring. Watch mProgress only to hand back.
            if (handoffPending && p < 0.99f) handoffPending = false;     // drawer animation has begun
            if (!handoffPending && !fingerDragging) {
                if ((p <= 0.01f && oSpring.settled()) || p > prev + 0.0005f) {
                    fingerO = Float.NaN;                                   // hand back to mProgress
                    if (p <= 0.01f) kickJelly();
                }
            }
            frames++;
            invalidate();
            return;
        }
        if (p <= 0.01f && opened) kickJelly();
        if (p >= 1f) {
            setVisibility(GONE);
            // Only end the session once the sheet has actually been open: the animation can report
            // its closed start value (1) before the snapshot arrives, and that must not discard it.
            if (opened) endSession();
        } else {
            if (!opened) {
                opened = true; frames = 0;
                int[] loc = new int[2];
                getLocationOnScreen(loc);
                View parent = (View) getParent();
                log("opening (backdrop " + (sharp != null ? "ready" : "pending") + ") sheet "
                        + getWidth() + "x" + getHeight() + " at " + loc[0] + "," + loc[1]
                        + (parent != null ? " parent " + parent.getWidth() + "x" + parent.getHeight() : "")
                        + " screen " + getResources().getDisplayMetrics().widthPixels + "x" + getResources().getDisplayMetrics().heightPixels);
            }
            frames++;
            if (getVisibility() != VISIBLE) setVisibility(VISIBLE);
            invalidate();
        }
    }

    /** Snapshot the home screen now (call before the drawer starts moving). */
    public void capture(Activity a) {
        final int gen = ++captureGen;
        try {
            WindowInsets wi = a.getWindow().getDecorView().getRootWindowInsets();
            RoundedCorner rc = wi == null ? null : wi.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT);
            if (rc != null) displayCorner = rc.getRadius();
        } catch (Throwable ignored) {}

        final Window win = a.getWindow();
        final View decor = win.getDecorView();
        final int w = decor.getWidth(), h = decor.getHeight();
        if (w <= 0 || h <= 0) return;
        final Bitmap shot = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        final Handler main = new Handler(Looper.getMainLooper());
        final long t0 = android.os.SystemClock.uptimeMillis();
        final boolean[] done = {false};
        log("capture #" + gen + " requested " + w + "x" + h);
        // If the copy is slow, show wallpaper-only glass now; icons are added when the copy lands.
        main.postDelayed(() -> {
            if (gen == captureGen && !done[0] && sharp == null) {
                log("capture #" + gen + " slow (>120ms): wallpaper-only backdrop for now");
                buildBackdropAsync(gen, w, h, null);
            }
        }, 120);
        try {
            PixelCopy.request(win, shot, result -> {
                done[0] = true;
                log("capture #" + gen + " result=" + result + " after "
                        + (android.os.SystemClock.uptimeMillis() - t0) + "ms (current #" + captureGen + ")");
                if (gen != captureGen) return;
                buildBackdropAsync(gen, w, h, result == PixelCopy.SUCCESS ? shot : null);
            }, worker());
        } catch (Throwable t) {
            done[0] = true;
            log("PixelCopy: " + t);
            buildBackdropAsync(gen, w, h, null);
        }
    }

    // Compositing + blurring the snapshot takes 13-60ms: do it off the UI thread so the first frames
    // of the pull don't stall; results are published on the main thread (only if still current).
    private static android.os.HandlerThread workerThread;
    private static Handler workerHandler;
    private static synchronized Handler worker() {
        if (workerHandler == null) {
            workerThread = new android.os.HandlerThread("GlassBackdrop", android.os.Process.THREAD_PRIORITY_DISPLAY);
            workerThread.start();
            workerHandler = new Handler(workerThread.getLooper());
        }
        return workerHandler;
    }

    private void buildBackdropAsync(final int gen, final int w, final int h, final Bitmap launcherFrame) {
        worker().post(() -> {
            if (gen != captureGen) return;
            try { buildBackdrop(gen, w, h, launcherFrame); }
            catch (Throwable t) { log("backdrop: " + t); }
        });
    }

    private void buildBackdrop(final int gen, int w, int h, Bitmap launcherFrame) {
        long t0 = android.os.SystemClock.uptimeMillis();
        Bitmap comp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(comp);
        Bitmap wp = wallpaper(w, h);
        if (wp != null) c.drawBitmap(wp, 0, 0, null);
        else c.drawColor(fallback.getColor());
        if (launcherFrame != null) c.drawBitmap(launcherFrame, 0, 0, null);

        int ds = Math.max(1, cfg.optInt("blurDownscale", 8));
        int radius = Math.max(0, cfg.optInt("blurRadius", 4));
        Bitmap small = blur(comp, ds, radius);

        final BitmapShader ss = new BitmapShader(comp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        final BitmapShader fs = new BitmapShader(small, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        fs.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);
        ss.setFilterMode(BitmapShader.FILTER_MODE_LINEAR);
        Matrix m = new Matrix();
        m.setScale(w / (float) small.getWidth(), h / (float) small.getHeight());
        fs.setLocalMatrix(m);
        comp.prepareToDraw(); small.prepareToDraw();          // upload to GPU ahead of the first draw
        post(() -> {
            if (gen != captureGen) return;                   // session ended meanwhile
            sharp = comp; frosted = small;
            sharpShader = ss; frostedShader = fs;
            invalidate();
        });
        log("backdrop " + w + "x" + h + (wp != null ? " +wallpaper" : " (no wallpaper)")
                + (launcherFrame != null ? " +icons" : " (no icons)") + " in "
                + (android.os.SystemClock.uptimeMillis() - t0) + "ms");
    }

    /** System wallpaper, cropped to its crop hint and center-filled to the screen like ImageWallpaper. */
    /**
     * The home-screen wallpaper as it appears on screen (w x h).
     * With READ_WALLPAPER_INTERNAL (launcher installed as a privileged app) it is read straight from
     * WallpaperManager and re-read whenever the wallpaper id changes. Without it, the copy that
     * ~/glasssearch/sync.sh puts in files/glasssearch/ is used (plus its wp.txt crop, if any).
     */
    private Bitmap wallpaper(int w, int h) {
        Context c = getContext();
        if (c.checkSelfPermission("android.permission.READ_WALLPAPER_INTERNAL")
                == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            try {
                android.app.WallpaperManager wm = android.app.WallpaperManager.getInstance(c);
                int id = wm.getWallpaperId(android.app.WallpaperManager.FLAG_SYSTEM);
                long st = -2L - id;                                   // never clashes with file mtimes
                if (wallpaper != null && st == wallpaperStamp && wallpaper.getWidth() == w && wallpaper.getHeight() == h)
                    return wallpaper;
                try (android.os.ParcelFileDescriptor pfd = wm.getWallpaperFile(android.app.WallpaperManager.FLAG_SYSTEM)) {
                    if (pfd != null) {
                        Bitmap src = BitmapFactory.decodeFileDescriptor(pfd.getFileDescriptor());
                        if (src != null) {
                            log("wallpaper #" + id + " read from the system " + src.getWidth() + "x" + src.getHeight());
                            return fitWallpaper(src, visibleCrop(src, w, h), w, h, st);
                        }
                    }
                }
            } catch (Throwable t) { log("wallpaper (system): " + t); }
        }
        File f = new File(dir, "wallpaper.png");
        long st = f.lastModified();
        if (st == 0) return null;
        if (wallpaper != null && st == wallpaperStamp && wallpaper.getWidth() == w && wallpaper.getHeight() == h)
            return wallpaper;
        try {
            Bitmap src = BitmapFactory.decodeFile(f.getPath());
            if (src == null) return null;
            Rect crop = visibleCrop(src, w, h);
            try {
                String[] v = new String(Files.readAllBytes(new File(dir, "wp.txt").toPath())).trim().split("\\s+");
                Rect r = new Rect(Integer.parseInt(v[0]), Integer.parseInt(v[1]), Integer.parseInt(v[2]), Integer.parseInt(v[3]));
                if (r.width() > 0 && r.height() > 0 && new Rect(0, 0, src.getWidth(), src.getHeight()).contains(r)) crop = r;
            } catch (Throwable ignored) {}
            return fitWallpaper(src, crop, w, h, st);
        } catch (Throwable t) {
            log("wallpaper: " + t);
            return null;
        }
    }

    /**
     * The part of the wallpaper the system shows on the home screen: centred, cut to the screen's
     * aspect ratio, then zoomed in by `wallpaperZoom` (measured on a Pixel: 1.103; it matched a
     * screenshot-fitted crop to within 1px).
     */
    private Rect visibleCrop(Bitmap src, int w, int h) {
        float sw = src.getWidth(), sh = src.getHeight();
        float aspect = w / (float) h;
        float cw = Math.min(sw, sh * aspect), ch = cw / aspect;
        float zoom = (float) Math.max(1.0, cfg.optDouble("wallpaperZoom", 1.1028));
        cw /= zoom; ch /= zoom;
        float cx = sw / 2f, cy = sh / 2f;
        return new Rect(Math.round(cx - cw / 2f), Math.round(cy - ch / 2f), Math.round(cx + cw / 2f), Math.round(cy + ch / 2f));
    }

    private Bitmap fitWallpaper(Bitmap src, Rect crop, int w, int h, long stamp) {
        float scale = Math.max(w / (float) crop.width(), h / (float) crop.height());
        float dw = crop.width() * scale, dh = crop.height() * scale;
        float dx = (w - dw) / 2f + (float) cfg.optDouble("wallpaperOffsetX", 0);
        float dy = (h - dh) / 2f;
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
        new Canvas(out).drawBitmap(src, crop, new RectF(dx, dy, dx + dw, dy + dh), p);
        src.recycle();
        wallpaper = out;
        wallpaperStamp = stamp;
        return out;
    }

    /** Downscale then 3-pass separable box blur (≈ gaussian). Cheap: runs on a ~1/64-area bitmap. */
    static Bitmap blur(Bitmap src, int ds, int r) {
        int sw = Math.max(1, src.getWidth() / ds), sh = Math.max(1, src.getHeight() / ds);
        Bitmap s = Bitmap.createScaledBitmap(src, sw, sh, true);
        int[] px = new int[sw * sh];
        s.getPixels(px, 0, sw, 0, 0, sw, sh);
        if (r > 0) {
            int[] tmp = new int[px.length];
            for (int i = 0; i < 3; i++) {
                box(px, tmp, sw, sh, r, true);
                box(tmp, px, sw, sh, r, false);
            }
        }
        return Bitmap.createBitmap(px, sw, sh, Bitmap.Config.ARGB_8888);
    }

    private static void box(int[] in, int[] out, int w, int h, int r, boolean horizontal) {
        int lines = horizontal ? h : w, len = horizontal ? w : h;
        int div = 2 * r + 1;
        for (int l = 0; l < lines; l++) {
            int a = 0, rr = 0, gg = 0, bb = 0;
            for (int k = -r; k <= r; k++) {
                int c = in[idx(l, clamp(k, len), w, horizontal)];
                a += c >>> 24; rr += (c >> 16) & 255; gg += (c >> 8) & 255; bb += c & 255;
            }
            for (int i = 0; i < len; i++) {
                out[idx(l, i, w, horizontal)] = ((a / div) << 24) | ((rr / div) << 16) | ((gg / div) << 8) | (bb / div);
                int cOut = in[idx(l, clamp(i - r, len), w, horizontal)];
                int cIn = in[idx(l, clamp(i + r + 1, len), w, horizontal)];
                a += (cIn >>> 24) - (cOut >>> 24);
                rr += ((cIn >> 16) & 255) - ((cOut >> 16) & 255);
                gg += ((cIn >> 8) & 255) - ((cOut >> 8) & 255);
                bb += (cIn & 255) - (cOut & 255);
            }
        }
    }

    private static int clamp(int i, int len) { return i < 0 ? 0 : (i >= len ? len - 1 : i); }

    private static int idx(int line, int i, int w, boolean horizontal) {
        return horizontal ? line * w + i : i * w + line;
    }

    private void u(String k, float def) {
        try { shader.setFloatUniform(k, (float) cfg.optDouble(k, def)); } catch (Throwable ignored) {}
    }

    /** Signed drop (px, + = front sags down) for openness o. Finger sessions use the spring;
     *  animated opens/closes grow a drop from the touch point that melts flat as the glass fills. */
    private float dropNow(float o) {
        if (!Float.isNaN(fingerO)) return dropSpring.x;
        float shape = (float) Math.sin(Math.PI * Math.max(0f, Math.min(1f, o)));
        float d = dropMax() * shape * shape + dropSpring.x;
        return mode == PULL ? d : -d;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (progress >= 1f && Float.isNaN(fingerO)) return;
        int w = getWidth(), h = getHeight();
        float corner = (float) cfg.optDouble("cornerRadius", 0);
        if (corner <= 0) corner = displayCorner;
        // The sheet overhangs the screen on the left, right and top by `pad`, so its side edges and
        // corners are never on screen. Its bottom edge sweeps from the top of the screen to `pad`
        // below the bottom, so when fully open the lens edge is gone and only frosted glass remains.
        // waveAmp: the liquid edge's waves must not reveal the sheet's sides or top either.
        // waves can swell up to 3x while moving (motion uniform), so pad for that too
        float pad = (float) cfg.optDouble("edgeThickness", 140) + corner + 8f
                + 4.8f * (float) Math.abs(cfg.optDouble("waveAmp", 0));
        float top, bottom, left = -pad, right = w + pad;
        float visibleTop, visibleBottom;
        if (mode == PULL) {
            float o = Float.isNaN(fingerO) ? 1f - progress * progress : fingerO;   // drawer's drop-in ease
            bottom = (h + pad) * o;
            top = -pad;
            lastFront = bottom;
            if (coverOutside && sharpShader != null) {       // clean home below the front
                coverPaint.setShader(sharpShader);
                canvas.drawRect(0, Math.max(0f, bottom - (float) cfg.optDouble("edgeThickness", 200)), w, h, coverPaint);
            }
            if (bottom <= 0.5f) return;
            visibleTop = 0; visibleBottom = Math.min(h, bottom + Math.max(0f, dropNow(o)) + 2f);
        } else {
            // Rises with the stock drawer: the drawer sits at progress * shiftRange; the glass edge
            // leads it by up to `pad` and ends `pad` above the screen when fully open.
            float shift = h;
            try { shift = controller.getShiftRange(); }
            catch (Throwable ignored) {}
            top = progress * (shift + pad) - pad;
            bottom = h + pad;
            if (top >= h - 0.5f) return;
            visibleTop = Math.max(0, top - Math.max(0f, -dropNow(1f - progress)) - 2f); visibleBottom = h;
        }
        float drop = dropNow(mode == PULL ? (Float.isNaN(fingerO) ? 1f - progress * progress : fingerO) : 1f - progress);

        if (shader == null || sharpShader == null) {       // snapshot not ready yet: plain tinted sheet
            canvas.drawRect(0, visibleTop, w, visibleBottom, fallback);
            return;
        }
        try {
            shader.setFloatUniform("iResolution", w, h);
            shader.setFloatUniform("sheet", left, top, right, bottom);
            shader.setFloatUniform("cornerRadius", corner);
            // Highlight lit from the side the moving edge faces: below for PULL, above for TAP.
            if (!unknownUniforms.contains("lightDir")) {
                try { shader.setFloatUniform("lightDir", -0.287f, mode == PULL ? 0.958f : -0.958f); }
                catch (Throwable notDeclared) { unknownUniforms.add("lightDir"); }
            }
            // Every number in glass.json goes to the shader uniform of the same name, so a new effect
            // only needs a shader edit + sync.sh. Keys the shader doesn't declare are remembered and
            // skipped (setFloatUniform throws for unknown names).
            java.util.Iterator<String> keys = cfg.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                if (k.equals("cornerRadius") || unknownUniforms.contains(k)) continue;
                Object v = cfg.opt(k);
                if (!(v instanceof Number)) continue;
                try { shader.setFloatUniform(k, ((Number) v).floatValue()); }
                catch (Throwable notDeclared) { unknownUniforms.add(k); }
            }
            float tx = Float.isNaN(touchX) ? w * 0.5f : touchX;
            float[][] live = {{jellySpring.x}, {motion}, {tx}, {drop}};
            String[] liveNames = {"jelly", "motion", "touchX", "drop"};
            for (int i = 0; i < liveNames.length; i++) {
                if (unknownUniforms.contains(liveNames[i])) continue;
                try { shader.setFloatUniform(liveNames[i], live[i][0]); }
                catch (Throwable notDeclared) { unknownUniforms.add(liveNames[i]); }
            }
            if (!unknownUniforms.contains("time")) {
                try { shader.setFloatUniform("time", (android.os.SystemClock.uptimeMillis() % 100000L) / 1000f); }
                catch (Throwable notDeclared) { unknownUniforms.add("time"); }
            }
            shader.setFloatUniform("tintColor", tint[0], tint[1], tint[2], 1f);
            shader.setInputShader("sharp", sharpShader);
            shader.setInputShader("frosted", frostedShader);
            paint.setShader(shader);
            canvas.drawRect(0, visibleTop, w, visibleBottom, paint);
        } catch (Throwable t) {
            if (!loggedDrawError) { log("draw: " + t); loggedDrawError = true; }
            canvas.drawRect(0, visibleTop, w, visibleBottom, fallback);
        }
    }
}
