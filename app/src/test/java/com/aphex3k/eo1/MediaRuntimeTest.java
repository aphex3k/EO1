package com.aphex3k.eo1;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * The one property read that decides what a silent video position means, tested on the half that is a
 * function.
 *
 * <p>The reflection in {@link MediaRuntime#playerImplementation()} cannot work on a JVM host —
 * {@code android.os.SystemProperties} does not exist there — so only the classification is under test,
 * which is the part with a wrong answer in it: the platform reports an unset property as the empty
 * string, and reading that as "unknown" would make every stock 4.4 ROM indeterminate about the one thing
 * this app cannot otherwise see.
 */
public class MediaRuntimeTest {

    @Test
    public void anUnsetPropertyIsTheDefaultPlayerRatherThanAnUnknown() {
        assertEquals(MediaRuntime.PLAYER_STAGEFRIGHT, MediaRuntime.classifyNuplayerProperty(""));
        assertEquals(MediaRuntime.PLAYER_STAGEFRIGHT, MediaRuntime.classifyNuplayerProperty("   "));
    }

    /** {@code SystemProperties.getBoolean}'s truth table, matched rather than assumed. */
    @Test
    public void onlyThePlatformsTruthySpellingsSelectTheOtherPlayer() {
        assertEquals(MediaRuntime.PLAYER_NUPLAYER, MediaRuntime.classifyNuplayerProperty("1"));
        assertEquals(MediaRuntime.PLAYER_NUPLAYER, MediaRuntime.classifyNuplayerProperty("true"));
        assertEquals(MediaRuntime.PLAYER_NUPLAYER, MediaRuntime.classifyNuplayerProperty("TRUE"));
        assertEquals(MediaRuntime.PLAYER_STAGEFRIGHT, MediaRuntime.classifyNuplayerProperty("0"));
        assertEquals(MediaRuntime.PLAYER_STAGEFRIGHT, MediaRuntime.classifyNuplayerProperty("false"));
        assertEquals(MediaRuntime.PLAYER_STAGEFRIGHT, MediaRuntime.classifyNuplayerProperty("yes"));
    }

    /**
     * A read that failed is reported as unknown, never defaulted. This is also the JVM case: the hidden
     * class is absent, so a host run of {@code playerImplementation()} must come back unknown rather than
     * guessing the AOSP default.
     */
    @Test
    public void aMissingPropertySaysNothingRatherThanGuessing() {
        assertEquals(MediaRuntime.PLAYER_UNKNOWN, MediaRuntime.classifyNuplayerProperty(null));
        assertEquals(MediaRuntime.PLAYER_UNKNOWN, MediaRuntime.playerImplementation());
    }
}
