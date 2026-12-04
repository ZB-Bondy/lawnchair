package app.lawnchair.glass;

import android.content.Context;
import android.graphics.Rect;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;

import com.android.launcher3.Launcher;
import com.android.launcher3.LauncherState;
import com.android.launcher3.allapps.AllAppsTransitionController;
import com.android.launcher3.allapps.SearchUiManager;
import com.android.launcher3.views.BaseDragLayer;
import com.android.launcher3.views.ScrimView;

/**
 * Lawnchair custom: liquid-glass search.
 *
 * Search opened by the pull-down gesture or the search bar gets a full-screen liquid-glass sheet
 * (GlassSheet) behind the search UI instead of the opaque scrim, covering the status bar too.
 *  - Pull-down: the glass follows the finger (a drop hangs under the thumb); release past
 *    openThreshold or flick down opens search, otherwise it springs back and nothing opens.
 *  - Search bar tap: the glass rises with the drawer, growing from the tap point.
 *  - Drag up on open pulled-down search: the glass follows the finger back up and closes.
 * Hook points (called from fork code): VerticalSwipeTouchController (finger pull),
 * Launcher.dispatchTouchEvent (dismiss + touch point), AllAppsTransitionController.setDropFromTop,
 * LawnQsbLayout (tap), ScrimView.onDraw / AllAppsState.getWorkspaceScrimColor /
 * ActivityAllAppsContainerView.drawOnScrimWithScaleAndBottomOffset (stock sheet hidden while active).
 * Ported from the dev.glasssearch Vector prototype (~/glasssearch).
 */
public final class GlassSearch {
    private GlassSearch() {}

    private static GlassSheet sheet;
    private static volatile boolean active;
    private static boolean fingerActive;
    private static float lastDownX = Float.NaN;
    private static View fingerHandle;
    private static float fingerHandleAlpha = 1f;
    private static boolean pastThreshold;

    /** RuntimeShader (AGSL) needs Android 13; older devices keep the stock search. */
    private static final boolean SUPPORTED = android.os.Build.VERSION.SDK_INT >= 33;

    /** True while a glass session owns the screen (stock scrim/sheet must not draw). */
    public static boolean isActive() { return active; }

    /** Theme scrim colour, used as the glass tint. */
    public static void setTint(int color) { if (sheet != null) sheet.setTint(color); }

    // ---- entry points -----------------------------------------------------------------------------

    /** AllAppsTransitionController.setDropFromTop(true): drop-in opened by something else. */
    public static void onDropFromTop(Launcher launcher, AllAppsTransitionController controller) {
        if (!SUPPORTED || (sheet != null && sheet.inFingerSession())) return;   // our own finger pull opened it
        startSession(launcher, controller, GlassSheet.PULL);
    }

    /** Search bar tapped (call before animateToAllApps). */
    public static void onSearchBarTap(Launcher launcher) {
        if (!SUPPORTED || active) return;
        AllAppsTransitionController ctl = launcher.getAllAppsController();
        if (ctl.getProgress() < 0.99f) return;                  // drawer already open: not a fresh tap
        startSession(launcher, ctl, GlassSheet.TAP);
    }

    /**
     * A committed (>= 32dp, mostly vertical) downward one-finger swipe frame for "open app search".
     * Returns true if the glass took it (the caller must not trigger the gesture itself).
     */
    public static boolean onFingerDrag(Launcher launcher, MotionEvent ev) {
        try {
            if (!fingerActive) {
                if (!SUPPORTED || ev.getPointerCount() != 1 || active) return false;
                if (!startFinger(launcher)) return false;
            }
            sheet.setFingerTip(ev.getRawX(), ev.getRawY());    // drop hangs under the thumb
            thresholdHaptic(sheet.fingerReach() > sheet.configNumber("openThreshold", 0.35));
            return true;
        } catch (Throwable t) { GlassSheet.log("finger drag: " + t); return false; }
    }

    public static boolean isFingerActive() { return fingerActive; }

    /** Finger lifted after onFingerDrag took the swipe. velocityY in px/ms, + = down. */
    public static void onFingerEnd(Launcher launcher, float velocityY) {
        if (!fingerActive) return;
        fingerActive = false;
        try {
            double thr = sheet.configNumber("openThreshold", 0.35);
            float o = sheet.fingerReach();
            boolean open = velocityY > 0.8f || (o > thr && velocityY > -0.3f);
            GlassSheet.log("finger release o=" + String.format("%.2f", o) + " vy=" + String.format("%.2f", velocityY) + " -> " + (open ? "OPEN" : "cancel"));
            if (open) {
                sheet.releaseFinger(true, null);
                openSearch(launcher);
            } else {
                sheet.releaseFinger(false, GlassSearch::finishFinger);
            }
        } catch (Throwable t) {
            GlassSheet.log("finger release: " + t);
            sheet.releaseFinger(false, GlassSearch::finishFinger);
        }
    }

    /**
     * Launcher.dispatchTouchEvent, first thing. Records the touch point and runs drag-to-dismiss.
     * Returns true if the event was consumed.
     */
    public static boolean dispatchTouch(Launcher launcher, MotionEvent e) {
        if (!SUPPORTED) return false;
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) lastDownX = e.getRawX();
        try { return dismissTouch(launcher, e); }
        catch (Throwable t) { dismissing = dismissCandidate = false; GlassSheet.log("dismiss: " + t); return false; }
    }

    // ---- finger pull --------------------------------------------------------------------------------

    private static boolean startFinger(Launcher launcher) {
        GlassSheet s = attach(launcher);
        if (s == null || !s.prepare(GlassSheet.PULL)) return false;
        if (s.configNumber("followFinger", 1) == 0) return false;
        s.capture(launcher);
        active = true;
        fingerActive = true;
        fingerHandle = sheetHandle(launcher);
        fingerHandleAlpha = fingerHandle != null ? fingerHandle.getAlpha() : 1f;
        if (fingerHandle != null) fingerHandle.setAlpha(0f);
        pastThreshold = false;
        s.beginFinger();
        return true;
    }

    /** Tick when the pull crosses the point where letting go changes the outcome (both ways). */
    private static void thresholdHaptic(boolean past) {
        if (past == pastThreshold) return;
        pastThreshold = past;
        // GESTURE_THRESHOLD_ACTIVATE = 23, _DEACTIVATE = 24 (API 34)
        sheet.haptic(past ? 23 : 24);
    }

    private static void finishFinger() {
        active = false;
        if (fingerHandle != null) fingerHandle.setAlpha(fingerHandleAlpha);
        fingerHandle = null;
    }

    /** What OpenAppSearchGestureHandler does, timed by the finger: focus, drop-in, open, keyboard. */
    private static void openSearch(Launcher launcher) {
        try {
            SearchUiManager ui = launcher.getAppsView().getSearchUiManager();
            ui.setDirectFocus(true);
            AllAppsTransitionController ctl = launcher.getAllAppsController();
            ctl.setDropFromTop(true);
            launcher.getStateManager().goToState(LauncherState.ALL_APPS, true);
            sheet.track(ctl, GlassSearch::finishFinger);
            final View et = ui.getEditText();
            if (et != null) et.postDelayed(() -> {
                et.requestFocus();
                InputMethodManager imm = (InputMethodManager) et.getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(et, 0);
            }, 60);
        } catch (Throwable t) {
            GlassSheet.log("openSearch: " + t);
            sheet.releaseFinger(false, GlassSearch::finishFinger);
        }
    }

    // ---- drag to dismiss ------------------------------------------------------------------------------
    // On search opened by the pull-down: a mostly-upward drag that starts where nothing can scroll
    // further takes the glass from the finger (the front follows the thumb up and swallows the
    // search UI). Release past the threshold or flick up = close; otherwise it settles back open.
    private static boolean dismissCandidate, dismissing;
    private static float dDownX, dDownY, dLastY, dVy;
    private static long dLastT;

    private static boolean dismissTouch(Launcher a, MotionEvent e) {
        int act = e.getActionMasked();
        float x = e.getRawX(), y = e.getRawY();
        if (act == MotionEvent.ACTION_DOWN) {
            dismissing = false;
            dismissCandidate = sheet != null && sheet.isSettledOpen() && !fingerActive
                    && !scrollsUnder(a.getWindow().getDecorView(), (int) x, (int) y);
            dDownX = x; dDownY = y; dLastY = y; dLastT = e.getEventTime(); dVy = 0f;
            return false;
        }
        if (!dismissCandidate) return false;
        if (act == MotionEvent.ACTION_MOVE) {
            long t = e.getEventTime();
            if (t > dLastT) { dVy = 0.6f * ((y - dLastY) / (t - dLastT)) + 0.4f * dVy; dLastY = y; dLastT = t; }
            if (!dismissing) {
                float up = dDownY - y, dx = Math.abs(x - dDownX);
                float dp = a.getResources().getDisplayMetrics().density;
                if (e.getPointerCount() != 1 || dx > 0.75f * Math.max(up, 1f) && dx > 16f * dp) { dismissCandidate = false; return false; }
                if (up < 32f * dp) return false;
                if (dx > 0.75f * up) { dismissCandidate = false; return false; }
                dismissing = true;
                // take the gesture away from the launcher views
                MotionEvent c = MotionEvent.obtain(e);
                c.setAction(MotionEvent.ACTION_CANCEL);
                a.getWindow().superDispatchTouchEvent(c);
                c.recycle();
                InputMethodManager imm = (InputMethodManager) a.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.hideSoftInputFromWindow(a.getWindow().getDecorView().getWindowToken(), 0);
                pastThreshold = true;
                sheet.beginDismiss();
                GlassSheet.log("dismiss drag started");
            }
            int h = a.getWindow().getDecorView().getHeight();
            sheet.setFingerTip(x, y + (h - dDownY));          // front starts at the bottom, moves 1:1
            thresholdHaptic(sheet.fingerReach() > 1f - sheet.configNumber("openThreshold", 0.35));
            return true;
        }
        if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
            dismissCandidate = false;
            if (!dismissing) return false;
            dismissing = false;
            float reach = sheet.fingerReach();
            boolean close = act == MotionEvent.ACTION_UP
                    && (dVy < -0.8f || (reach < 1f - sheet.configNumber("openThreshold", 0.35) && dVy < 0.3f));
            GlassSheet.log("dismiss release reach=" + String.format("%.2f", reach) + " vy=" + String.format("%.2f", dVy) + " -> " + (close ? "CLOSE" : "stay"));
            sheet.releaseDismiss(close, () -> a.getStateManager().goToState(LauncherState.NORMAL, false));
            return true;
        }
        return dismissing;
    }

    /** True if a visible view under (x, y) can still scroll its content up (finger moving up). */
    private static boolean scrollsUnder(View v, int x, int y) {
        if (v.getVisibility() != View.VISIBLE || v.getAlpha() < 0.05f) return false;
        Rect r = new Rect();
        if (!v.getGlobalVisibleRect(r) || !r.contains(x, y)) return false;
        if (v != sheet && v.canScrollVertically(1)) return true;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = g.getChildCount() - 1; i >= 0; i--) if (scrollsUnder(g.getChildAt(i), x, y)) return true;
        }
        return false;
    }

    // ---- sessions -------------------------------------------------------------------------------------

    /** One glass session: attach, load the look for `mode`, snapshot, hide stock sheet, track progress. */
    private static void startSession(Launcher launcher, AllAppsTransitionController controller, int mode) {
        try {
            GlassSheet s = attach(launcher);
            if (s == null || !s.prepare(mode)) { active = false; return; }
            if (!Float.isNaN(lastDownX)) s.setTouchX(lastDownX);      // grow from where you touched
            s.capture(launcher);
            active = true;
            final View handle = sheetHandle(launcher);
            final float handleAlpha = handle != null ? handle.getAlpha() : 1f;
            if (handle != null) handle.setAlpha(0f);
            final ScrimView scrim = launcher.getScrimView();
            s.track(controller, () -> {
                active = false;
                if (handle != null) handle.setAlpha(handleAlpha);
                if (scrim != null) scrim.invalidate();
            });
            if (scrim != null) scrim.invalidate();
            GlassSheet.log("session " + (mode == GlassSheet.PULL ? "PULL" : "TAP"));
        } catch (Throwable t) { active = false; GlassSheet.log("begin: " + t); }
    }

    private static View sheetHandle(Launcher launcher) {
        try { return launcher.getAppsView().getBottomSheetHandle(); } catch (Throwable t) { return null; }
    }

    /** Puts the sheet in the DragLayer right above the scrim (below overview + search), full screen. */
    private static GlassSheet attach(Launcher launcher) {
        ViewGroup dragLayer = launcher.getDragLayer();
        if (dragLayer == null) return null;
        if (sheet != null && sheet.getParent() == dragLayer) return sheet;
        if (sheet != null && sheet.getParent() != null) ((ViewGroup) sheet.getParent()).removeView(sheet);

        GlassSheet s = new GlassSheet(launcher);
        View scrim = launcher.getScrimView();
        int idx = scrim == null ? -1 : dragLayer.indexOfChild(scrim);
        BaseDragLayer.LayoutParams lp = new BaseDragLayer.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        lp.ignoreInsets = true;                               // full screen, under the status bar too
        if (idx >= 0) dragLayer.addView(s, idx + 1, lp); else dragLayer.addView(s, lp);
        sheet = s;
        GlassSheet.log("sheet attached at index " + (idx >= 0 ? idx + 1 : -1));
        return s;
    }
}
