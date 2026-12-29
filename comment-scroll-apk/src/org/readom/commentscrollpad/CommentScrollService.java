package org.readom.commentscrollpad;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayDeque;

/**
 * Standalone (no platform signature) accessibility service for WeRead's
 * comment sheet on Kindle PW4 / Readom.
 *
 * Shows two small buttons at the bottom-right only while the highlighted-text
 * comment popup ("划线" sheet, e.g. only first 3 comments visible) is open.
 * Scrolling uses public accessibility APIs:
 *   1) ACTION_SCROLL_FORWARD / ACTION_SCROLL_BACKWARD on the comment list node
 *   2) dispatchGesture() confined to that node's bounds as a fallback
 * No INJECT_EVENTS, no Instrumentation.sendPointerSync, no system-img changes.
 *
 * Tunable via Settings.Global (survives APK reinstall):
 *   readom_comment_scroll_markers   sheet marker words, default 划线
 *   readom_comment_scroll_steps     scroll actions per tap, default 1
 */
public class CommentScrollService extends AccessibilityService {
    private static final String TAG = "CommentScrollPad";
    private static final String DEFAULT_MARKERS = "划线";
    private static final long EVENT_THROTTLE_MS = 150L;
    private static final long POLL_INTERVAL_MS = 800L;
    private static final long STEP_INTERVAL_MS = 140L;
    private static final int MAX_NODES = 400;

    private WindowManager mWindowManager;
    private LinearLayout mPad;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private long mLastEventMs;
    private boolean mShown;
    private boolean mScrolling;

    @Override
    public void onServiceConnected() {
        super.onServiceConnected();
        mWindowManager = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        mPad = buildPad();
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.BOTTOM | Gravity.RIGHT;
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int btn = dp(dm, 44);
        lp.width = btn; // keep the touchable window as narrow as the buttons
        lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
        lp.x = dp(dm, 12);
        lp.y = dp(dm, 56); // clear of the 48dp navigation bar
        lp.windowAnimations = 0; // no transition animation on e-ink
        try {
            mWindowManager.addView(mPad, lp);
            mPad.setVisibility(View.GONE);
            mShown = false;
        } catch (Exception e) {
            Log.e(TAG, "cannot add overlay", e);
        }
        mMain.postDelayed(mRefresh, POLL_INTERVAL_MS);
    }

    @Override
    public void onDestroy() {
        mMain.removeCallbacks(mRefresh);
        if (mPad != null && mWindowManager != null) {
            try {
                mWindowManager.removeViewImmediate(mPad);
            } catch (Exception ignored) {
            }
        }
        mPad = null;
        super.onDestroy();
    }

    private final Runnable mRefresh = new Runnable() {
        @Override public void run() {
            refreshPad();
            mMain.postDelayed(this, POLL_INTERVAL_MS);
        }
    };

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (mPad == null) return;
        long now = SystemClock.uptimeMillis();
        if (now - mLastEventMs < EVENT_THROTTLE_MS) return;
        mLastEventMs = now;
        refreshPad();
    }

    private void refreshPad() {
        if (mPad == null) return;
        final boolean commentSheet = findCommentList() != null;
        mMain.post(new Runnable() {
            @Override public void run() {
                if (mPad == null || mShown == commentSheet) return;
                mShown = commentSheet;
                mPad.setVisibility(commentSheet ? View.VISIBLE : View.GONE);
            }
        });
    }

    @Override
    public void onInterrupt() {
    }

    private LinearLayout buildPad() {
        LinearLayout pad = new LinearLayout(this);
        pad.setOrientation(LinearLayout.VERTICAL);
        pad.setGravity(Gravity.CENTER);

        TextView up = button("\u25B2", getString(R.string.scroll_up));
        TextView down = button("\u25BC", getString(R.string.scroll_down));
        up.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { scroll(false); }
        });
        down.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { scroll(true); }
        });
        pad.addView(up);
        LinearLayout.LayoutParams sep = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(getResources().getDisplayMetrics(), 8));
        pad.addView(new View(this), sep);
        pad.addView(down);
        return pad;
    }

    private TextView button(String glyph, String description) {
        int size = dp(getResources().getDisplayMetrics(), 44);
        TextView tv = new TextView(this);
        tv.setText(glyph);
        tv.setContentDescription(description);
        tv.setTextSize(18);
        tv.setTextColor(Color.BLACK);
        tv.setBackgroundResource(R.drawable.pad_button);
        tv.setGravity(Gravity.CENTER);
        tv.setLayoutParams(new LinearLayout.LayoutParams(size, size));
        return tv;
    }

    /** Returns the scrollable highlighted-text comment sheet; caller must recycle it. */
    private AccessibilityNodeInfo findCommentList() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            Log.d(TAG, "find: root=null");
            return null;
        }
        CharSequence pkg = root.getPackageName();
        if (pkg == null || !pkg.toString().contains("weread")) {
            Log.d(TAG, "find: pkg=" + pkg);
            root.recycle();
            return null;
        }
        String[] words = readMarkers().split(",");
        boolean bottomBar = hasSheetBottomBar(root);
        DisplayMetrics dm = getResources().getDisplayMetrics();
        Rect bounds = new Rect();
        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<AccessibilityNodeInfo>();
        queue.add(root);
        AccessibilityNodeInfo best = null;
        int bestScore = -1;
        int visited = 0;
        try {
            while (!queue.isEmpty() && visited < MAX_NODES) {
                AccessibilityNodeInfo node = queue.removeFirst();
                visited++;
                if (node == null) continue;
                if (node.isScrollable()) {
                    node.getBoundsInScreen(bounds);
                    int h = bounds.height();
                    int top = bounds.top;
                    // The comment popup is a full-height RecyclerView (top near 0);
                    // also accept a partial-height sheet anchored lower on screen.
                    boolean fullScreen = h >= dm.heightPixels * 0.45 && top <= dm.heightPixels * 0.15;
                    boolean lower = h >= dm.heightPixels * 0.25 && top >= dm.heightPixels * 0.10;
                    boolean sheet = isCommentSheet(node, words, bottomBar);
                    Log.d(TAG, "scrollable " + bounds + " screenH=" + dm.heightPixels
                            + " full=" + fullScreen + " lower=" + lower + " sheet=" + sheet);
                    if ((fullScreen || lower) && sheet) {
                        int score = h + (top > dm.heightPixels * 0.35 ? 1000 : 0);
                        if (score > bestScore) {
                            if (best != null) best.recycle();
                            best = AccessibilityNodeInfo.obtain(node);
                            bestScore = score;
                        }
                    }
                }
                for (int i = 0; i < node.getChildCount(); i++) {
                    AccessibilityNodeInfo child = node.getChild(i);
                    if (child != null) queue.addLast(child);
                }
                if (node != root) node.recycle();
            }
        } finally {
            root.recycle();
        }
        return best;
    }

    /**
     * The sheet's bottom bar (bottombar_back/prev/next) is a sibling of the
     * scrollable list, not inside it.
     */
    private static boolean hasSheetBottomBar(AccessibilityNodeInfo root) {
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<AccessibilityNodeInfo>();
        q.add(root);
        int seen = 0;
        try {
            while (!q.isEmpty() && seen < 140) {
                AccessibilityNodeInfo n = q.removeFirst();
                seen++;
                if (n == null) continue;
                String id = n.getViewIdResourceName();
                if (id != null && (id.endsWith(":id/bottombar_back") || id.endsWith(":id/bottombar_next"))) {
                    Log.d(TAG, "bottomBar id=" + id + " seen=" + seen);
                    return true;
                }
                for (int i = 0; i < n.getChildCount(); i++) {
                    AccessibilityNodeInfo child = n.getChild(i);
                    if (child != null) q.addLast(child);
                }
                if (n != root) n.recycle();
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /**
     * A highlighted-text comment sheet shows a marker control ("划线") at the top
     * while unscrolled, and a bottom bar that stays present after the list
     * scrolls the marker off screen. Comment text in WeRead e-ink is exposed via
     * contentDescription, not text.
     */
    private static boolean isCommentSheet(AccessibilityNodeInfo node, String[] words, boolean bottomBar) {
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<AccessibilityNodeInfo>();
        q.add(node);
        int seen = 0;
        boolean marked = false;
        int commentDescs = 0;
        try {
            while (!q.isEmpty() && seen < 220) {
                AccessibilityNodeInfo n = q.removeFirst();
                seen++;
                if (n == null) continue;
                CharSequence text = n.getText();
                CharSequence desc = n.getContentDescription();
                String t = text == null ? "" : text.toString().trim();
                String d = desc == null ? "" : desc.toString().trim();
                if (matches(t, words) || matches(d, words)) marked = true;
                if (d.length() >= 4 && !matchesAny(d, words)) commentDescs++;
                for (int i = 0; i < n.getChildCount(); i++) {
                    AccessibilityNodeInfo child = n.getChild(i);
                    if (child != null) q.addLast(child);
                }
                if (n != node) n.recycle();
            }
        } catch (Exception ignored) {
        }
        boolean result = (marked || bottomBar) && commentDescs >= 1;
        Log.d(TAG, "sheetCheck marked=" + marked + " bottomBar=" + bottomBar
                + " descs=" + commentDescs + " seen=" + seen);
        return result;
    }

    private static boolean matches(String value, String[] words) {
        if (value.isEmpty()) return false;
        for (String w : words) {
            String m = w.trim();
            if (!m.isEmpty() && value.equals(m)) return true;
        }
        return false;
    }

    private static boolean matchesAny(String value, String[] words) {
        for (String w : words) {
            String m = w.trim();
            if (!m.isEmpty() && value.contains(m)) return true;
        }
        return false;
    }

    private void scroll(final boolean down) {
        if (mScrolling) return;
        mScrolling = true;
        final int total = Math.max(1, readInt("readom_comment_scroll_steps", 1));
        scrollStep(down, 0, total);
    }

    private void scrollStep(final boolean down, final int index, final int total) {
        if (index >= total || mPad == null) {
            mScrolling = false;
            return;
        }
        AccessibilityNodeInfo node = findCommentList();
        if (node == null) {
            mScrolling = false;
            return;
        }
        boolean acted = false;
        try {
            acted = node.performAction(down
                    ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);
        } catch (Exception ignored) {
        }
        if (!acted) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            if (r.height() > 40 && r.width() > 40) {
                float x = (r.left + r.right) / 2f;
                float y0 = down ? r.top + r.height() * 0.72f : r.top + r.height() * 0.28f;
                float y1 = down ? r.top + r.height() * 0.28f : r.top + r.height() * 0.72f;
                Path path = new Path();
                path.moveTo(x, y0);
                path.lineTo(x, y1);
                GestureDescription gd = new GestureDescription.Builder()
                        .addStroke(new GestureDescription.StrokeDescription(path, 0, 220))
                        .build();
                dispatchGesture(gd, null, mMain);
            }
        }
        node.recycle();
        mMain.postDelayed(new Runnable() {
            @Override public void run() { scrollStep(down, index + 1, total); }
        }, STEP_INTERVAL_MS);
    }

    private String readMarkers() {
        String s = Settings.Global.getString(getContentResolver(), "readom_comment_scroll_markers");
        return (s == null || s.trim().isEmpty()) ? DEFAULT_MARKERS : s;
    }

    private int readInt(String key, int fallback) {
        try {
            return Settings.Global.getInt(getContentResolver(), key, fallback);
        } catch (Exception e) {
            return fallback;
        }
    }

    private static int dp(DisplayMetrics dm, int value) {
        return (int) (value * dm.density + 0.5f);
    }
}
