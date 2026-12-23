package tv.dumbtv.home;

/** Which remote keys on which inputs go to the showing_app instead of the input. */
public final class MediaKeysTest {
    private static final String PC = "tis/.Hdmi/HW2", CAST = "tis/.Hdmi/HW3";

    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
    }

    public static void main(String[] args) {
        int[] media = {85, 86, 87, 88, 89, 90, 126, 127}, dpad = {19, 20, 21, 22, 23};
        for (int code : media) {
            check(MediaKeys.passes(code, PC, PC, null), "media key " + code);
            check(!MediaKeys.passes(code, PC, null, PC), "arrows alone leave media key " + code);
        }
        for (int code : dpad) {
            check(MediaKeys.passes(code, PC, null, PC), "arrow " + code);
            check(!MediaKeys.passes(code, PC, PC, null), "media keys alone leave arrow " + code);
        }
        for (int code : new int[] {19, 23, 85, 90}) {
            check(!MediaKeys.passes(code, PC, null, null) && !MediaKeys.passes(code, PC, "", ""), "off by default " + code);
            check(!MediaKeys.passes(code, CAST, PC, PC), "another input keeps its keys " + code);
        }
        for (int code : new int[] {3, 4, 18, 24, 25, 66, 82, 84, 91, 130, 164, 165}) {
            check(!MediaKeys.passes(code, PC, PC, PC), "never passed on " + code);
        }
        check(MediaKeys.passes(85, CAST, PC + " , " + CAST, null), "a list, with spaces");
        check(!MediaKeys.listed("tis/.Hdmi/HW", PC) && !MediaKeys.listed(null, PC) && !MediaKeys.listed("", ","), "whole ids only");
        System.out.println("MediaKeysTest passed (off by default, one input only, never BACK, Menu or Home)");
    }
}
