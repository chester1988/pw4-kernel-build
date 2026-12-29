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
 * Shows two small buttons at the bottom-right only while a scrollable comment
 * sheet is visible. Scrolling uses public accessibility APIs:
 *   1) ACTION_SCROLL_FORWARD / ACTION_SCROLL_BACKWARD on the comment list node
 *   2) dispatchGesture() confined to that node's bounds as a fallback
 * No INJECT_EVENTS, no Instrumentation.sendPointerSync, no system-img changes.
 *
 * Tunable via Settings.Global (survives APK reinstall):
 *   readom_comment_scroll_markers   comment words, default 评论,想法,划线
 *   readom_comment_scroll_steps     scroll actions per tap, default 3
 */
public class CommentScrollService extends AccessibilityService {
    private static final String TAG = "CommentScrollPad";
    private static final String DEFAULT_MARKERS = "评论,想法,划线";
    private static final long EVENT_THROTTLE_MS = 150L;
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
    }

    @Override
    public void onDestroy() {
        if (mPad != null && mWindowManager != null) {
            try {
                mWindowManager.removeViewImmediate(mPad);
            } catch (Exception ignored) {
            }
        }
        mPad = null;
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (mPad == null) return;
        long now = SystemClock.uptimeMillis();
        if (now - mLastEventMs < EVENT_THROTTLE_MS) return;
        mLastEventMs = now;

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

    /** Returns the scrollable comment-list node; caller must recycle it. */
    private AccessibilityNodeInfo findCommentList() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return null;
        String[] words = readMarkers().split(",");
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
                    if (h >= dm.heightPixels * 0.25 && bounds.top >= dm.heightPixels * 0.10) {
                        boolean marked = containsMarker(node, words, 120);
                        if (marked) {
                            int score = h + (bounds.top > dm.heightPixels * 0.35 ? 1000 : 0);
                            if (score > bestScore) {
                                if (best != null) best.recycle();
                                best = AccessibilityNodeInfo.obtain(node);
                                bestScore = score;
                            }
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

    private static boolean containsMarker(AccessibilityNodeInfo node, String[] words, int limit) {
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<AccessibilityNodeInfo>();
        q.add(node);
        int seen = 0;
        try {
            while (!q.isEmpty() && seen < limit) {
                AccessibilityNodeInfo n = q.removeFirst();
                seen++;
                if (n == null) continue;
                CharSequence text = n.getText();
                if (text != null) {
                    String s = text.toString();
                    for (String w : words) {
                        if (!w.trim().isEmpty() && s.contains(w.trim())) return true;
                    }
                }
                for (int i = 0; i < n.getChildCount(); i++) {
                    AccessibilityNodeInfo child = n.getChild(i);
                    if (child != null) q.addLast(child);
                }
                if (n != node) n.recycle();
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private void scroll(final boolean down) {
        if (mScrolling) return;
        mScrolling = true;
        final int total = Math.max(1, readInt("readom_comment_scroll_steps", 3));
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
