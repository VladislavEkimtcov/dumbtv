package tv.dumbtv.home;

/** Which keys on which inputs {@link KeyLink} passes on. No Android classes, for the host tests. */
final class MediaKeys {
    private MediaKeys() {}

    /**
     * {@code media} and {@code pointer} are the two settings, comma-separated input ids; null or
     * empty passes nothing.
     */
    static boolean passes(int code, String id, String media, String pointer) {
        return (media(code) && listed(id, media)) || (dpad(code) && listed(id, pointer));
    }

    static boolean listed(String id, String inputs) {
        if (id == null || id.isEmpty() || inputs == null) return false;
        for (String s : inputs.split(",")) if (id.equals(s.trim())) return true;
        return false;
    }

    /** KEYCODE_MEDIA_PLAY_PAUSE, STOP, NEXT, PREVIOUS, REWIND, FAST_FORWARD (85-90), PLAY, PAUSE. */
    private static boolean media(int code) {
        return (code >= 85 && code <= 90) || code == 126 || code == 127;
    }

    /** KEYCODE_DPAD_UP, DOWN, LEFT, RIGHT, CENTER. */
    private static boolean dpad(int code) {
        return code >= 19 && code <= 23;
    }
}
