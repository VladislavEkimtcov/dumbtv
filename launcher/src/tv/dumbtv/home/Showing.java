package tv.dumbtv.home;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;

/**
 * Tells one other app what is on screen, so that app can set up what hangs off the TV (a sound
 * bar's input, a computer's display). Home itself stays without network access and knows nothing
 * about those devices. Off unless home.conf names the app: {@code showing_app=<package>}.
 *
 * The broadcast {@link #ACTION} goes to that package only, with {@code what} and {@code id}:
 * {@code input} and the TV input id, {@code app} and the package, or {@code home}. {@code again}
 * marks an input that was just opened or a button pressed for what is already in front, which
 * the receiver should act on even if it thinks nothing changed. {@code signal} says whether the
 * open input ({@code id}) has a picture ({@code on}). {@code wake} comes a little after the
 * screen came on, when devices that wake with the TV can hear again: nothing new is on screen.
 * {@code asleep} and {@code awake} come as the screen goes off and on.
 */
final class Showing {
    static final String CONF = "showing_app";
    static final String ACTION = "tv.dumbtv.home.SHOWING";
    /** The last thing told, and whether the open input had a picture: repeats are not sent. */
    private static String last, lastSignal;

    private Showing() {}

    static void input(Context c, String id, boolean again) {
        if (id != null) tell(c, "input", id, again);
    }

    static void app(Context c, String pkg, boolean again) {
        tell(c, "app", pkg, again);
    }

    static void home(Context c) {
        tell(c, "home", "", false);
    }

    static boolean wanted(Context c) {
        return target(c) != null;
    }

    static void woke(Context c) {
        String to = target(c);
        if (to != null) c.sendBroadcast(message(to, "wake", ""));
    }

    static void screen(Context c, boolean on) {
        String to = target(c);
        if (to != null) c.sendBroadcast(message(to, on ? "awake" : "asleep", ""));
    }

    /**
     * A window of another app came to the front. Only its activities count: keyboards, toasts and
     * dialogs send the same event under the app's name or their own.
     */
    static void window(Context c, CharSequence pkg, CharSequence cls) {
        if (cls == null || target(c) == null || ("app " + pkg).equals(last)) return;
        try {
            c.getPackageManager().getActivityInfo(new ComponentName(pkg.toString(), cls.toString()), 0);
        } catch (PackageManager.NameNotFoundException e) {
            return;
        }
        app(c, pkg.toString(), false);
    }

    static void signal(Context c, String id, boolean on) {
        String now = id + " " + on;
        String to = target(c);
        if (to == null || id == null || now.equals(lastSignal)) return;
        lastSignal = now;
        c.sendBroadcast(message(to, "signal", id).putExtra("on", on));
    }

    private static void tell(Context c, String what, String id, boolean again) {
        String now = what + " " + id;
        String to = target(c);
        if (to == null || (!again && now.equals(last))) return;
        last = now;
        lastSignal = null;
        c.sendBroadcast(message(to, what, id).putExtra("again", again));
    }

    static String target(Context c) {
        return Config.get(c).get(CONF, null);
    }

    private static Intent message(String to, String what, String id) {
        return new Intent(ACTION).setPackage(to).putExtra("what", what).putExtra("id", id)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND | Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
    }
}
