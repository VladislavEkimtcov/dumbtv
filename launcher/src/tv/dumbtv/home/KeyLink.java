package tv.dumbtv.home;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.util.Log;
import android.view.KeyEvent;

import java.util.HashSet;
import java.util.Set;

/**
 * Hands the remote's keys to the {@link Showing} app while an HDMI input is open: a computer behind
 * that input cannot hear the remote. Off unless home.conf names inputs, {@code showing_keys} for the
 * media keys and {@code showing_pointer} for the arrows and OK; on all other inputs the keys go
 * where they did. BACK, Menu and Home are never passed on.
 *
 * The app offers a service for {@link #ACTION} that returns a Messenger. Bound rather than
 * broadcast: presses and releases must arrive at once and in order, and how long a key was held
 * matters. {@link #KEY} carries {@code input}, {@code code} (Android's number), {@code down} and,
 * with the release, {@code held} in ms. {@link #CLEAR} means nothing is held any more.
 */
final class KeyLink implements ServiceConnection {
    static final String CONF_KEYS = "showing_keys", CONF_POINTER = "showing_pointer";
    static final String ACTION = "tv.dumbtv.home.KEYS";
    static final int KEY = 1, CLEAR = 2;

    private final Context context;
    private final String input;
    private final Set<Integer> held = new HashSet<>();
    private String keys, pointer;
    private Messenger app;
    private boolean bound;

    KeyLink(Context context, String input) {
        this.context = context;
        this.input = input;
    }

    void open() {
        Config cfg = Config.get(context);
        keys = cfg.get(CONF_KEYS, null);
        pointer = cfg.get(CONF_POINTER, null);
        String to = Showing.target(context);
        if (bound || to == null || !(MediaKeys.listed(input, keys) || MediaKeys.listed(input, pointer))) return;
        bound = true;      // an unbind is needed even when the bind fails
        try {
            if (!context.bindService(new Intent(ACTION).setPackage(to), this, Context.BIND_AUTO_CREATE)) {
                Log.w("dumbtv", to + " takes no keys");
            }
        } catch (SecurityException e) {
            Log.w("dumbtv", to + " takes no keys: " + e.getMessage());
        }
    }

    void close() {
        clear();
        app = null;
        if (!bound) return;
        bound = false;
        context.unbindService(this);
    }

    /** Nothing is held any more: the window lost the keys, and the release may go elsewhere. */
    void clear() {
        if (!held.isEmpty()) send(Message.obtain(null, CLEAR));
        held.clear();
    }

    /** True when the key is the other app's, so the input must not see it, neither press nor release. */
    boolean take(KeyEvent e) {
        int code = e.getKeyCode();
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        if (!down && held.remove(code)) {
            tell(code, false, e.getEventTime() - e.getDownTime());
            return true;
        }
        if (app == null || !MediaKeys.passes(code, input, keys, pointer)) return false;
        if (down && e.getRepeatCount() == 0 && held.add(code)) tell(code, true, 0);
        return true;
    }

    private void tell(int code, boolean down, long ms) {
        Message m = Message.obtain(null, KEY);
        Bundle b = new Bundle();
        b.putString("input", input);
        b.putInt("code", code);
        b.putBoolean("down", down);
        b.putLong("held", ms);
        m.setData(b);
        send(m);
    }

    private void send(Message m) {
        if (app == null) return;
        try {
            app.send(m);
        } catch (RemoteException e) {
            app = null;
        }
    }

    @Override
    public void onServiceConnected(ComponentName n, IBinder b) {
        if (bound) app = new Messenger(b);
    }

    @Override
    public void onServiceDisconnected(ComponentName n) {
        app = null;
        held.clear();
    }
}
