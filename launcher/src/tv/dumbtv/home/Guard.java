package tv.dumbtv.home;

import android.accessibilityservice.AccessibilityService;
import android.app.Activity;
import android.app.ActivityOptions;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.PixelFormat;
import android.media.tv.TvInputManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;

import java.util.ArrayList;
import java.util.List;

/**
 * Fire OS keeps HOME bound to Amazon's protected launcher and handles the HOME key before any
 * accessibility filter sees it, so this service waits for Amazon's home window and replaces it.
 *
 * A plain startActivity right after a HOME press is held back by Android's five-second
 * app-switch delay. An alarm-fired PendingIntent is sent by system_server, which is exempt,
 * so {@link #home} launches through an alarm. That alarm only fires at once with
 * {@code min_futurity=0}, which install.sh sets: in the global {@code alarm_manager_constants}
 * up to Android 11, in DeviceConfig {@code alarm_manager} from Android 12.
 *
 * Amazon's home is covered with a plain overlay until ours has drawn, so it never shows.
 *
 * Android 11 refuses an activity start from an app with no visible window, even one sent
 * through system_server by an alarm ("Background activity start ... callingUidHasAnyVisibleWindow:
 * false"). The cover is such a window, so the launch waits until the cover has reached the
 * window manager: {@link #launchWhenCovered} fires it from the cover's first draw pass.
 * Android 14 counts the cover only once the window manager has shown its surface, a frame or
 * more after that draw, so there the alarm is set {@link #SHOWN_DELAY_MS} later (issue #57).
 *
 * Going to standby, Fire OS 7 brings Amazon's home to the front with the screen already off.
 * The launch alarm is a wakeup alarm because Android holds back other alarms for minutes while
 * the screen is off, so ours came back up to three minutes into standby, or not before the wake.
 * Waking resumes whatever was on screen without a new window event. If the last window was
 * Amazon's home screen, ours is brought up at once. Amazon's other launcher screens, such as
 * its settings grid, are left alone, as is a wake before any window was seen.
 *
 * The remote's settings (cog) button never reaches an app or an accessibility key filter: Fire
 * OS's key policy sends it as a GLOBAL_BUTTON broadcast to Amazon's quick settings. dumbtv quick
 * settings, where installed, reads the press from the log and asks this service, with the ordered
 * broadcast {@link #ACTION_SETTINGS_KEY}, whether its panel replaces Amazon's here
 * ({@link Quick#enabled}); it keeps Amazon's overlay from opening itself (quick/AmazonQs.java).
 * This service only passes on what it alone sees: a window of {@link #AMAZON_QS} coming to the
 * front, and, when the panel asks for it, the BACK that is the last way to close that window.
 */
public final class Guard extends AccessibilityService {
    static final String AMAZON = "com.amazon.tv.launcher";
    private static final String AMAZON_HOME = "com.amazon.tv.launcher.ui.HomeActivity_vNext";
    static final String AMAZON_QS = "com.amazon.tv.quicksettings.ui";
    static final String ACTION_SETTINGS_KEY = "tv.dumbtv.home.KEY_SETTINGS";
    static final String ACTION_APP_BUTTON = "tv.dumbtv.home.APP_BUTTON";
    /**
     * From dumbtv quick settings, which may read the log: Amazon's own player (its Inputs screen,
     * Alexa, a device that takes over through HDMI-CEC) tuned to the TV input {@code input}. Its
     * window alone does not say which.
     */
    static final String ACTION_TUNED = "tv.dumbtv.home.TUNED";
    /** A sound bar that wakes with the TV hears nothing yet at screen-on. */
    private static final long WOKE_TELL_MS = 8000;
    /** From dumbtv quick settings: Amazon's overlay outlived the panel and its own toggle. */
    static final String ACTION_AMAZON_BACK = "tv.dumbtv.home.AMAZON_QS_BACK";
    /** One BACK per overlay: a second one would leave the app or input beneath it. */
    private static final long BACK_DEBOUNCE_MS = 1500;
    private static final long COVER_MAX_MS = 1500;
    private static final long LAUNCH_FALLBACK_MS = 150;
    /**
     * How long after a rebound press a stock window is sent back to the target. Amazon's app store
     * starts cold on some presses and only then launches the stock app (Prime Video came up 2.9 s
     * after the press, and its app store page 3.4 s after it, 2026-12-07; the store page 9.2 s
     * and 10.7 s after it, 2026-12-21, which sent a running input home), so the watch runs well
     * past that, and each stock window it catches keeps it open {@link #REBOUND_EXTEND_MS} longer.
     */
    private static final long REBOUND_WINDOW_MS = 20000;
    private static final long REBOUND_EXTEND_MS = 4000;
    private static final long REBOUND_COOLDOWN_MS = 120;
    /** After sending a leftover home, a stock window this soon is still that leftover's doing. */
    private static final long LEFTOVER_HOLD_MS = 3000;
    private static final long REBOUND_SETTLE_MS = 450;
    private static final long REBOUND_CHECK_MS = 600;
    private static final int REBOUND_CHECKS = 3;
    private static final long KILL_DELAY_MS = 350;
    private static final long SHOWN_DELAY_MS = Build.VERSION.SDK_INT >= 34 ? 300 : 0;
    private static final String[] STOCK_BUTTON_PKGS = {
            "com.amazon.venezia",
            "com.amazon.firebat",
            "com.amazon.tv.keypolicymanager",
            "com.netflix.ninja",
            "com.disney.disneyplus",
            "com.amazon.bueller.music",
    };

    private static volatile boolean paused;
    private static Guard running;
    /**
     * elapsedRealtime of the last screen-on, 0 once {@link Home} has acted on it. Home reads it to
     * go on to the {@code wake_input} from home.conf; the resume and the broadcast arrive in either
     * order, so both sides check.
     */
    static volatile long wokeAt;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable uncover = this::uncover;
    private final Runnable launch = () -> home(this);
    private final HomeRetry homeRetry = new HomeRetry();
    private final Runnable retry = this::retryHome;
    /**
     * The panel's question for each press, and with {@code query} for no press: OK with the accent
     * and where the press landed when the panel replaces Amazon's, no answer when it does not.
     */
    private final BroadcastReceiver settingsKeyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            Config cfg = Config.get(Guard.this);
            cfg.refresh();
            if (!Quick.enabled(Guard.this, cfg)) return;
            if (isOrderedBroadcast()) {
                setResultCode(Activity.RESULT_OK);
                android.os.Bundle res = new android.os.Bundle();
                res.putInt(Quick.EXTRA_ACCENT, cfg.accent());
                if (Home.inFront) {
                    res.putString(Quick.EXTRA_FROM, "home");
                    res.putString(Quick.EXTRA_IDLE_PAUSE, cfg.get(Quick.CONF_IDLE_PAUSE, null));
                    int idleMin = 0;
                    try {
                        idleMin = Integer.parseInt(cfg.get("idle_input", "0").trim());
                    } catch (NumberFormatException ignored) {}
                    res.putInt(Quick.EXTRA_IDLE_MINUTES, idleMin);
                } else if (Input.isOpen()) {
                    res.putString(Quick.EXTRA_FROM, "input");
                } else {
                    res.putString(Quick.EXTRA_FROM, "app");
                }
                setResultExtras(res);
            }
        }
    };
    private long amazonBackAt = -BACK_DEBOUNCE_MS;
    private View cover;
    private boolean onAmazonHome;
    private Intent reboundIntent;
    private String reboundPkg, reboundClass;
    private long reboundUntil, reboundFiredAt, reboundAt;
    private String reboundTag;
    /**
     * A press leaves Amazon's app store screens under the target: its launch screen, cut short,
     * and any stock app or install page caught during the watch. BACK out of the target, or the
     * target crashing, brings them back up, and the launch screen then carries on with the stock
     * app. From the press until our home is in front again, such a window goes home instead.
     */
    private boolean leftovers;
    private long leftoverHoldUntil;
    /**
     * Stock activity windows already sent back in this watch. The first sighting may be part of
     * the press (a warm app store brings its launch screen forward at +0.3 s, a cold one starts the
     * stock app or its install page seconds later), so it goes back to the target. A second one
     * was uncovered: the target went away (BACK, or it crashed), and it goes home.
     */
    private final java.util.Set<String> seenStock = new java.util.HashSet<>();
    /** The last app window seen in front, for a press whose target is already there. */
    private String frontPkg, frontCls;
    private final Runnable clearRebound = this::clearRebound;
    private final Runnable reboundFallback = this::fireReboundTarget;
    private final Runnable reboundCheck = this::checkRebound;
    private int reboundChecks;
    private final Runnable killStock = this::killStockNow;

    /**
     * dumbtv quick settings sends this only after its panel's window is gone and while Amazon's
     * own broadcast says its overlay is up, so the BACK reaches that overlay and nothing else.
     */
    private final BroadcastReceiver amazonBackReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            long now = SystemClock.uptimeMillis();
            if (now - amazonBackAt < BACK_DEBOUNCE_MS) return;
            amazonBackAt = now;
            performGlobalAction(GLOBAL_ACTION_BACK);
        }
    };

    private final BroadcastReceiver screenChange = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            boolean on = Intent.ACTION_SCREEN_ON.equals(i.getAction());
            Showing.screen(Guard.this, on);
            if (!on) {
                handler.removeCallbacks(tellWoke);
                return;
            }
            wokeAt = SystemClock.elapsedRealtime();
            if (Home.inFront) Home.woke();
            else if (!paused && onAmazonHome) launchWhenCovered();
            handler.removeCallbacks(tellWoke);
            if (Showing.wanted(Guard.this)) handler.postDelayed(tellWoke, WOKE_TELL_MS);
        }
    };

    private final Runnable tellWoke = () -> {
        if (((PowerManager) getSystemService(POWER_SERVICE)).isInteractive()) Showing.woke(this);
    };

    private final BroadcastReceiver tunedReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            Showing.input(Guard.this, intent.getStringExtra("input"), true);
        }
    };

    private final BroadcastReceiver appButtonReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            String tag = intent == null ? null : intent.getStringExtra("tag");
            if (tag == null || tag.isEmpty()) return;
            onAppButton(tag);
        }
    };

    /** Lets Amazon's home stay on screen until the user leaves it. */
    static void pause() {
        paused = true;
        if (running != null) running.cancelRetry();
        Keeper.pause();
    }

    static void home(Context c) {
        home(c, 0);
    }

    private static void launchPending(Context c, int req, Intent i, long delayMs) {
        c.sendBroadcast(Quick.message(c, "CLOSE"));
        PendingIntent pi = PendingIntent.getActivity(c, req, i, PendingIntent.FLAG_UPDATE_CURRENT,
                ActivityOptions.makeCustomAnimation(c, 0, 0).toBundle());
        AlarmManager alarms = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        alarms.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delayMs, pi);
    }

    private static void home(Context c, long delayMs) {
        launchPending(c, 0, homeIntent(c), delayMs);
    }

    /** Drops a queued launch, so it cannot pull the user back after they opened an app. */
    static void arrived(Context c) {
        AlarmManager alarms = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        alarms.cancel(launch(c));
    }

    /** Called once our home window is on screen. */
    static void shown() {
        if (running != null) running.uncover();
    }

    private static Intent homeIntent(Context c) {
        return new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .setClass(c, Home.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
    }

    private static PendingIntent launch(Context c) {
        return PendingIntent.getActivity(c, 0, homeIntent(c), PendingIntent.FLAG_UPDATE_CURRENT,
                ActivityOptions.makeCustomAnimation(c, 0, 0).toBundle());
    }

    static void amazon(Context c) {
        pause();
        Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .setPackage(AMAZON).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            c.startActivity(i);
        } catch (ActivityNotFoundException e) {
            paused = false;
        }
    }

    @Override
    protected void onServiceConnected() {
        running = this;
        View view = new View(this);
        view.setVisibility(View.GONE);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.OPAQUE);
        lp.windowAnimations = 0;
        ((WindowManager) getSystemService(WINDOW_SERVICE)).addView(view, lp);
        cover = view;
        IntentFilter screen = new IntentFilter(Intent.ACTION_SCREEN_ON);
        screen.addAction(Intent.ACTION_SCREEN_OFF);
        registerReceiver(screenChange, screen);
        registerReceiver(settingsKeyReceiver, new IntentFilter(ACTION_SETTINGS_KEY));
        registerReceiver(amazonBackReceiver, new IntentFilter(ACTION_AMAZON_BACK));
        registerReceiver(appButtonReceiver, new IntentFilter(ACTION_APP_BUTTON));
        registerReceiver(tunedReceiver, new IntentFilter(ACTION_TUNED));
        Filter.watch(this);
    }

    @Override
    public void onDestroy() {
        cancelRetry();
        handler.removeCallbacks(uncover);
        handler.removeCallbacks(launch);
        handler.removeCallbacks(clearRebound);
        handler.removeCallbacks(reboundFallback);
        handler.removeCallbacks(reboundCheck);
        handler.removeCallbacks(killStock);
        handler.removeCallbacks(tellWoke);
        try {
            unregisterReceiver(tunedReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        try {
            unregisterReceiver(screenChange);
        } catch (IllegalArgumentException ignored) {
        }
        try {
            unregisterReceiver(settingsKeyReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        try {
            unregisterReceiver(amazonBackReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        try {
            unregisterReceiver(appButtonReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        if (cover != null) ((WindowManager) getSystemService(WINDOW_SERVICE)).removeView(cover);
        if (running == this) running = null;
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        if (e.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        CharSequence pkg = e.getPackageName(), cls = e.getClassName();
        if (pkg == null) return;
        if (AMAZON_QS.contentEquals(pkg)) {
            // An overlay over whatever is in front: the panel decides whether it stays.
            sendBroadcast(Quick.message(this, "AMAZON_WINDOW"));
            return;
        }
        noteFront(pkg, cls);
        if (handleReboundWindow(pkg, cls)) return;
        if (isStockButtonPkg(pkg) && (leftovers || SystemClock.uptimeMillis() < leftoverHoldUntil)) {
            leftoverHome(pkg, cls);
            return;
        }
        if (leftovers && getPackageName().contentEquals(pkg) && Home.class.getName().contentEquals(cls)
                && SystemClock.uptimeMillis() >= leftoverHoldUntil) {
            leftovers = false;
        }
        if (!AMAZON.contentEquals(pkg)) {
            if (Quick.isQuickPkg(pkg) || "com.android.systemui".contentEquals(pkg) || "android".contentEquals(pkg)) return;
            boolean own = getPackageName().contentEquals(pkg);
            if (own && !OwnWindow.showsWhatIsInFront(cls, View.class.getName(),
                    Home.class.getName(), Home.inFront)) return;
            cancelRetry();
            onAmazonHome = false;
            paused = false;
            if (!own) {
                arrived(this);
                Showing.window(this, pkg, cls);
            } else if (cls != null && Input.class.getName().contentEquals(cls)) {
                Showing.input(this, Input.currentId(), false);
            } else if (cls != null && Home.class.getName().contentEquals(cls)) {
                Showing.home(this);
            }
            return;
        }
        onAmazonHome = cls != null && AMAZON_HOME.contentEquals(cls);
        if (paused || !onAmazonHome) {
            cancelRetry();
            return;
        }
        homeRetry.request();
        retryHome();
    }

    /** Retain a throttled HOME event: Fire OS may leave Amazon Home on top after a burst. */
    private void retryHome() {
        handler.removeCallbacks(retry);
        if (running != this || paused || !onAmazonHome || Home.inFront) {
            homeRetry.cancel();
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (homeRetry.take(now)) launchWhenCovered();
        long delay = homeRetry.delay(now);
        if (delay >= 0) handler.postAtTime(retry, now + delay);
    }

    private void cancelRetry() {
        handler.removeCallbacks(retry);
        homeRetry.cancel();
    }

    /**
     * Shows the cover, then starts the launch once that window is visible to the window manager.
     * A cover that is already on screen (a repeat within {@link #COVER_MAX_MS}) gets no new draw
     * pass, so the launch goes out at once; otherwise it waits for the first pre-draw, which runs
     * after the window's relayout. A short fallback covers a window that never draws.
     */
    private void launchWhenCovered() {
        handler.removeCallbacks(launch);
        if (cover == null) {
            home(this);
            return;
        }
        boolean shown = cover.getVisibility() == View.VISIBLE;
        cover();
        if (shown) {
            home(this);
            return;
        }
        final ViewTreeObserver observer = cover.getViewTreeObserver();
        observer.addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                cover.getViewTreeObserver().removeOnPreDrawListener(this);
                handler.removeCallbacks(launch);
                home(Guard.this, SHOWN_DELAY_MS);
                return true;
            }
        });
        handler.postDelayed(launch, LAUNCH_FALLBACK_MS);
    }

    /** The overlay window exists from service start; a GONE root keeps its surface hidden. */
    private void cover() {
        if (cover == null) return;
        cover.setBackgroundColor(Config.get(this).background());
        cover.setVisibility(View.VISIBLE);
        handler.removeCallbacks(uncover);
        handler.postDelayed(uncover, COVER_MAX_MS);
    }

    private void uncover() {
        handler.removeCallbacks(uncover);
        if (cover != null) cover.setVisibility(View.GONE);
    }

    private void onAppButton(String tag) {
        Config cfg = Config.get(this);
        cfg.refresh();
        String targetId = cfg.get(Config.BUTTON_PREFIX + tag, null);
        if (targetId == null || targetId.trim().isEmpty()) return;
        Intent target = resolveButtonTarget(cfg, targetId.trim());
        if (target == null) {
            Log.w("dumbtv", "button." + tag + ": no target for " + targetId);
            return;
        }
        cancelRetry();
        onAmazonHome = false;
        paused = false;
        long now = SystemClock.uptimeMillis();
        reboundTag = tag;
        reboundAt = now;
        leftovers = true;
        seenStock.clear();
        reboundIntent = target;
        reboundPkg = target.getComponent() != null ? target.getComponent().getPackageName() : target.getPackage();
        reboundClass = target.getComponent() != null && Input.class.getName().equals(target.getComponent().getClassName())
                ? Input.class.getName() : null;
        reboundUntil = now + REBOUND_WINDOW_MS;
        reboundFiredAt = 0;
        handler.removeCallbacks(clearRebound);
        handler.postDelayed(clearRebound, REBOUND_WINDOW_MS);
        Log.i("dumbtv", "button." + tag + " -> " + targetId.trim());
        fireReboundWhenCovered();
        scheduleReboundCheck();
        // If the target was already in front (e.g. pressing its button again), no new window
        // event arrives for it; drop the cover shortly while keeping the stock-window guard up.
        boolean inFront = Input.class.getName().equals(reboundClass)
                ? targetId.trim().equals(Input.currentId())
                : reboundPkg != null && reboundPkg.equals(frontPkg);
        if (inFront) {
            handler.postDelayed(uncover, REBOUND_SETTLE_MS);
            // An input tells it itself, from its new intent.
            if (reboundClass == null) Showing.app(this, reboundPkg, true);
        }
        handler.removeCallbacks(killStock);
        handler.postDelayed(killStock, KILL_DELAY_MS);
    }

    private void noteFront(CharSequence pkg, CharSequence cls) {
        if (AMAZON_QS.contentEquals(pkg) || Quick.isQuickPkg(pkg)
                || "com.android.systemui".contentEquals(pkg) || "android".contentEquals(pkg)) return;
        if (getPackageName().contentEquals(pkg) && View.class.getName().contentEquals(cls)) return;
        frontPkg = pkg.toString();
        frontCls = cls == null ? null : cls.toString();
    }

    /**
     * As {@link #launchWhenCovered}: Android lets the alarm bring the target's task forward only
     * while the cover is on screen. Fired the moment the cover was asked for, after the target had
     * uncovered it, the relaunch was refused ("Abort background activity starts", 2026-12-07) and
     * the install page stayed in front.
     */
    private void fireReboundWhenCovered() {
        handler.removeCallbacks(reboundFallback);
        if (cover == null) {
            fireReboundTarget();
            return;
        }
        boolean shown = cover.getVisibility() == View.VISIBLE;
        cover();
        if (shown) {
            fireReboundTarget();
            return;
        }
        cover.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                cover.getViewTreeObserver().removeOnPreDrawListener(this);
                handler.removeCallbacks(reboundFallback);
                fireReboundTarget();
                return true;
            }
        });
        handler.postDelayed(reboundFallback, LAUNCH_FALLBACK_MS);
    }

    private void scheduleReboundCheck() {
        reboundChecks = 0;
        handler.removeCallbacks(reboundCheck);
        handler.postDelayed(reboundCheck, REBOUND_CHECK_MS);
    }

    /**
     * Android refuses a launch now and then even with the cover up (seen once on
     * 2026-12-07), and a bare app store window may hide a stock activity that sends no event of
     * its own; so look again at what is in front, and launch the target again while it is stock.
     */
    private void checkRebound() {
        if (reboundIntent == null || frontPkg == null) return;
        if (frontPkg.equals(reboundPkg) && (reboundClass == null || reboundClass.equals(frontCls))) {
            uncover();
            return;
        }
        if (!isStockButtonPkg(frontPkg) || ++reboundChecks > REBOUND_CHECKS) return;
        fireReboundWhenCovered();
        handler.postDelayed(reboundCheck, REBOUND_CHECK_MS);
    }

    private void fireReboundTarget() {
        if (reboundIntent == null) return;
        long now = SystemClock.uptimeMillis();
        if (now - reboundFiredAt < REBOUND_COOLDOWN_MS) {
            // A stock window right after the last launch may have landed over it: launch again.
            handler.removeCallbacks(reboundFallback);
            handler.postDelayed(reboundFallback, REBOUND_COOLDOWN_MS - (now - reboundFiredAt));
            return;
        }
        reboundFiredAt = now;
        launchPending(this, 1, new Intent(reboundIntent), SHOWN_DELAY_MS);
    }

    private boolean handleReboundWindow(CharSequence pkg, CharSequence cls) {
        if (reboundIntent == null) return false;
        if (SystemClock.uptimeMillis() >= reboundUntil) {
            clearRebound();
            return false;
        }
        if (Quick.isQuickPkg(pkg) || "com.android.systemui".contentEquals(pkg) || "android".contentEquals(pkg)) {
            return false;
        }
        boolean own = getPackageName().contentEquals(pkg);
        if (own && View.class.getName().contentEquals(cls)) return false;
        if (isStockButtonPkg(pkg) && (reboundPkg == null || !reboundPkg.contentEquals(pkg))) {
            long now = SystemClock.uptimeMillis();
            boolean activity = cls != null && !cls.toString().startsWith("android.");
            if (activity && !seenStock.add(pkg + "/" + cls)) {
                // Not a late launch over the target: the target went away and uncovered this.
                clearRebound();
                leftoverHome(pkg, cls);
                return true;
            }
            Log.i("dumbtv", "button." + reboundTag + ": sent back " + pkg + "/" + cls
                    + " at +" + (now - reboundAt) + " ms");
            if (reboundUntil - now < REBOUND_EXTEND_MS) {
                reboundUntil = now + REBOUND_EXTEND_MS;
                handler.removeCallbacks(clearRebound);
                handler.postDelayed(clearRebound, REBOUND_EXTEND_MS);
            }
            // A stock activity is in front: back to the target at once. A bare window of the app
            // store (its translucent leftovers flicker on HOME, too) only gets the cover until
            // the check shows what is really in front.
            if (activity) fireReboundWhenCovered();
            else cover();
            scheduleReboundCheck();
            return true;
        }
        if (reboundPkg != null && reboundPkg.contentEquals(pkg)) {
            if (reboundClass == null || (cls != null && reboundClass.contentEquals(cls))) {
                uncover();
                handler.removeCallbacks(killStock);
                handler.postDelayed(killStock, KILL_DELAY_MS);
                return false;
            }
            // Another window of ours over the input (its label): still the target. Only our home
            // means the user went somewhere else.
            if (!(own && Home.class.getName().contentEquals(cls))) return false;
        }
        Log.i("dumbtv", "button." + reboundTag + ": left for " + pkg + "/" + cls + ", watch ends");
        clearRebound();
        return false;
    }

    /** Covers a leftover stock window and brings our home up over it. */
    private void leftoverHome(CharSequence pkg, CharSequence cls) {
        Log.i("dumbtv", "button: leftover " + pkg + "/" + cls + ", going home");
        leftoverHoldUntil = SystemClock.uptimeMillis() + LEFTOVER_HOLD_MS;
        cancelRetry();
        onAmazonHome = false;
        paused = false;
        launchWhenCovered();
    }

    private void clearRebound() {
        handler.removeCallbacks(clearRebound);
        handler.removeCallbacks(reboundCheck);
        handler.removeCallbacks(reboundFallback);
        reboundIntent = null;
        reboundPkg = null;
        reboundClass = null;
        uncover();
    }

    private void killStockNow() {
        String skip = reboundPkg;
        List<String> list = new ArrayList<>();
        for (String pkg : STOCK_BUTTON_PKGS) {
            if (!pkg.equals(skip)) list.add(pkg);
        }
        if (list.isEmpty()) return;
        sendBroadcast(Quick.message(this, "KILL_BG")
                .putExtra("pkgs", list.toArray(new String[0])));
    }

    private static boolean isStockButtonPkg(CharSequence pkg) {
        for (String s : STOCK_BUTTON_PKGS) {
            if (s.contentEquals(pkg)) return true;
        }
        return false;
    }

    private Intent resolveButtonTarget(Config cfg, String targetId) {
        TvInputManager tv = (TvInputManager) getSystemService(Context.TV_INPUT_SERVICE);
        if (tv != null) {
            for (Item it : Catalog.inputs(this, tv)) {
                if (it.id.equals(targetId)) {
                    Intent own = Input.intent(this, cfg, it, Catalog.label(cfg, it));
                    if (own != null) {
                        return own.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    }
                    return new Intent(it.intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                }
            }
        }
        PackageManager pm = getPackageManager();
        for (String cat : new String[] {Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER}) {
            Intent query = new Intent(Intent.ACTION_MAIN).addCategory(cat).setPackage(targetId);
            List<ResolveInfo> matches = pm.queryIntentActivities(query, 0);
            if (!matches.isEmpty()) {
                android.content.pm.ActivityInfo ai = matches.get(0).activityInfo;
                return new Intent(Intent.ACTION_MAIN).addCategory(cat)
                        .setClassName(ai.packageName, ai.name)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            }
        }
        return null;
    }

    @Override
    public void onInterrupt() {}
}
