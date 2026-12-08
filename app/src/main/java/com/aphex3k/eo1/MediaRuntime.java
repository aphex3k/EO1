package com.aphex3k.eo1;

import java.lang.reflect.Method;

/**
 * Which media stack this ROM actually plays through — the one playback fact no Android 4.4 API exposes.
 *
 * <p>It exists because "no frame and position 0" is three different faults wearing one number, and the
 * player implementation separates two of them. On {@code kitkat-release} a filesystem data source is
 * scored to <b>Stagefright</b> ({@code MediaPlayerFactory::getDefaultPlayerType}), and the alternative
 * engine is chosen only when the system property {@code media.stagefright.use-nuplayer} is set — the
 * two players report position differently: Stagefright's is the timestamp of the last sample the
 * <em>video</em> decoder output, while the other anchors its clock from the first audio write. So the
 * same silence means "the codec emitted no frame" on one and possibly "the clock never started" on the
 * other, and no amount of reading the app's own state can tell them apart.
 *
 * <p>Read reflectively, the same way {@link VideoSilicon} reads {@code ro.board.platform} and
 * {@code AdbdInstallClient} reads its properties: {@code android.os.SystemProperties} is hidden from the
 * compile-time SDK. A failure to read is {@link #PLAYER_UNKNOWN}, never a guess — this app runs on boards
 * whose vendor build nobody has measured, and naming the wrong player in a report is worse than admitting
 * the read failed.
 */
public final class MediaRuntime {

    /** The AOSP default for a file on 4.4: AwesomePlayer. */
    public static final String PLAYER_STAGEFRIGHT = "Stagefright";

    /** The alternative, taken only when the ROM opts in by property. */
    public static final String PLAYER_NUPLAYER = "NuPlayer";

    /** The read failed, or the ROM did not say. */
    public static final String PLAYER_UNKNOWN = "unknown";

    private MediaRuntime() {
    }

    /**
     * One of {@link #PLAYER_STAGEFRIGHT}, {@link #PLAYER_NUPLAYER}, {@link #PLAYER_UNKNOWN}.
     *
     * <p>Called once at startup, beside the silicon classification, and never on a display path: it is a
     * property read, and a hidden-class reflection call on the thread that has to draw is the pattern this
     * app just spent a change removing from the video path.
     *
     * <p><b>What it cannot see.</b> This reports the choice a property encodes, not the binary that answers:
     * a vendor ROM that patches {@code AwesomePlayer}'s time reporting, or routes some sources through its
     * own player, is indistinguishable from stock here. That is not hypothetical on this fleet — an EO2
     * measured 2026-12-07 carries Amlogic player properties ({@code media.amsuperplayer.m4aplayer}) beside
     * the stock one, and nothing in this app can ask which code a given file reached. So treat an answer of
     * {@code Stagefright} as "the ROM did not opt into the other stack", which is what the AOSP chooser does
     * with it, and let {@code dumpsys media.player} on a board with adb settle the rest.
     */
    public static String playerImplementation() {
        return classifyNuplayerProperty(nuplayerProperty());
    }

    /** {@code media.stagefright.use-nuplayer}, or null when the platform will not say. */
    private static String nuplayerProperty() {
        try {
            Class<?> props = Class.forName("android.os.SystemProperties");
            Method get = props.getMethod("get", String.class);
            Object value = get.invoke(null, "media.stagefright.use-nuplayer");
            return value instanceof String ? (String) value : null;
        } catch (Throwable t) {
            // Throwable, not Exception: on a ROM where the hidden class exists but its method does not,
            // this is a linkage error, and a startup-time read must not be able to take the process down.
            return null;
        }
    }

    /**
     * The property's meaning, as a pure function so it can be tested on a JVM where the reflection above
     * can only ever return null. Truthy spellings are {@code 1} and {@code true} (case-insensitive); any other
     * non-empty value is the default player, which is what {@code SystemProperties.getBoolean} decides.
     */
    public static String classifyNuplayerProperty(String rawValue) {
        if (rawValue == null) {
            return PLAYER_UNKNOWN;
        }
        String v = rawValue.trim();
        if (v.isEmpty()) {
            // A blank is "unset", which on this platform means the default player — SystemProperties.get
            // answers the empty string for a property nobody set, so treating it as unknown would make
            // every stock ROM read as indeterminate.
            return PLAYER_STAGEFRIGHT;
        }
        return ("1".equals(v) || "true".equalsIgnoreCase(v)) ? PLAYER_NUPLAYER : PLAYER_STAGEFRIGHT;
    }
}
