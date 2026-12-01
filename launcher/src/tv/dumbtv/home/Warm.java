package tv.dumbtv.home;

import android.content.Context;
import android.database.ContentObserver;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;

import java.util.WeakHashMap;

/**
 * Night warmth for an app's own screen, driven by the quick settings sidebar.
 *
 * Fire TV draws every app on a graphics plane that the TV's picture hardware never touches, so the
 * sidebar's warmth slider can't warm it. An overlay can't either: it can only mix toward a color,
 * which lifts blacks. So each app warms itself with a true multiply on the GPU (black stays black,
 * nothing is drawn at rest) and listens for how much the sidebar wants.
 *
 * Contract: the sidebar writes {@link #KEY} to Settings.Global, an int from 0 (off, the default
 * when the key is absent) to {@link #MAX} (full warmth, about 2700 K). Apps call
 * {@link #follow(View)} once on the root of each window they own. At 0 the view is left exactly as
 * it was, with no layer and no filter.
 *
 * A SurfaceView can't be warmed this way (a filtered layer above it hides it): use
 * {@link #watch} and multiply {@link #gains} in its own shader, and {@link #followChildren} for
 * the views around it.
 *
 * One source file, kept in livingroom-tv/tools/warmlib/Warm.java and stamped into each app with
 * sync.sh. Don't edit the copies.
 */
public final class Warm {
    /** Settings.Global key the sidebar writes and apps watch. */
    public static final String KEY = "dumbtv_warmth";
    /** The value of {@link #KEY} at full warmth. */
    public static final int MAX = 1000;

    /** Per-channel multiplier at full warmth: candlelight, about 2700 K (rated "about right"). */
    private static final float[] FULL = {1f, 0.66f, 0.40f};

    private static final WeakHashMap<View, Follower> FOLLOWERS = new WeakHashMap<>();

    private Warm() {}

    public static int clamp(int permille) {
        return Math.max(0, Math.min(MAX, permille));
    }

    /** Sidebar level (0 to steps, may be fractional mid-ramp) as a {@link #KEY} value. */
    public static int fromLevel(float level, int steps) {
        return clamp(Math.round(level * MAX / steps));
    }

    /** Red, green and blue multipliers for a {@link #KEY} value. */
    public static float[] gains(int permille) {
        float s = clamp(permille) / (float) MAX;
        return new float[] {
            1f - (1f - FULL[0]) * s,
            1f - (1f - FULL[1]) * s,
            1f - (1f - FULL[2]) * s,
        };
    }

    /** The 4x5 color matrix (row-major, as android.graphics.ColorMatrix takes it) for a value. */
    public static float[] matrix(int permille) {
        float[] g = gains(permille);
        return new float[] {
            g[0], 0, 0, 0, 0,
            0, g[1], 0, 0, 0,
            0, 0, g[2], 0, 0,
            0, 0, 0, 1, 0,
        };
    }

    /** The current value; 0 when the sidebar never set it. */
    public static int read(Context c) {
        return clamp(Settings.Global.getInt(c.getContentResolver(), KEY, 0));
    }

    /** For the sidebar: publish a value. False if the app may not write secure settings. */
    public static boolean publish(Context c, int permille) {
        try {
            return Settings.Global.putInt(c.getContentResolver(), KEY, clamp(permille));
        } catch (SecurityException e) {
            return false;
        }
    }

    /** Called on the main thread with the current {@link #KEY} value. */
    public interface Listener {
        void onWarmth(int permille);
    }

    /**
     * For code that draws with its own GL shader (a SurfaceView can't sit under a filtered layer):
     * tells the listener the current value now and after every change, until {@link #unwatch}.
     */
    public static ContentObserver watch(final Context c, final Listener l) {
        ContentObserver o = new ContentObserver(new Handler(Looper.getMainLooper())) {
            @Override
            public void onChange(boolean selfChange) {
                l.onWarmth(read(c));
            }
        };
        c.getContentResolver().registerContentObserver(Settings.Global.getUriFor(KEY), false, o);
        l.onWarmth(read(c));
        return o;
    }

    public static void unwatch(Context c, ContentObserver o) {
        c.getContentResolver().unregisterContentObserver(o);
    }

    /** {@link #follow} on every child of parent except skip (a SurfaceView that warms itself). */
    public static void followChildren(ViewGroup parent, View skip) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            View v = parent.getChildAt(i);
            if (v != skip) follow(v);
        }
    }

    /**
     * Warms this view and everything under it, and keeps following the sidebar for as long as the
     * view is attached to a window. Call it on the main thread, once per window root; calling it
     * again on the same view does nothing.
     */
    public static void follow(View root) {
        if (FOLLOWERS.containsKey(root)) return;
        Follower f = new Follower(root);
        FOLLOWERS.put(root, f);
        root.addOnAttachStateChangeListener(f);
        if (root.isAttachedToWindow()) f.onViewAttachedToWindow(root);
    }

    private static final class Follower extends ContentObserver implements View.OnAttachStateChangeListener {
        private final View root;
        private final int baseLayer;
        private int shown = 0;

        Follower(View root) {
            super(new Handler(Looper.getMainLooper()));
            this.root = root;
            this.baseLayer = root.getLayerType();
        }

        @Override
        public void onViewAttachedToWindow(View v) {
            Context c = root.getContext();
            c.getContentResolver().registerContentObserver(Settings.Global.getUriFor(KEY), false, this);
            show(read(c));
        }

        @Override
        public void onViewDetachedFromWindow(View v) {
            root.getContext().getContentResolver().unregisterContentObserver(this);
        }

        @Override
        public void onChange(boolean selfChange) {
            show(read(root.getContext()));
        }

        private void show(int permille) {
            if (permille == shown) return;
            shown = permille;
            if (permille == 0) {
                root.setLayerType(baseLayer, null);
                return;
            }
            Paint p = new Paint();
            p.setColorFilter(new ColorMatrixColorFilter(new ColorMatrix(matrix(permille))));
            root.setLayerType(View.LAYER_TYPE_HARDWARE, p);
        }
    }
}
