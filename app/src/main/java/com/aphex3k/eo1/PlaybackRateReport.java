package com.aphex3k.eo1;

import java.util.Locale;

/**
 * Renders what this process remembers of one clip's media rate, in the one form every surface uses.
 *
 * <p>The reason this is a class rather than a format string at the two call sites is AGENTS.md's
 * own account of a measurement that was read wrong for weeks. {@code MainActivity} samples the media
 * clock in ~5 s windows and retains their <em>minimum</em> and <em>maximum</em> for the life of the
 * attempt, but until now only the freshest window was ever printed — including on the loop-seam line,
 * where a single {@code rate=1.00x} sat beside evidence of an interval in which ~6 s of wall produced
 * 255 ms of media. That {@code rate=} is not a statement about the body of a lap: the window re-anchors
 * on every backwards step, so at a restart it usually straddles the wrap or sits inside the crawl, and
 * across 99 seam lines from 14 clip identities it prints anywhere from 0.00x to 1.74x and excludes
 * nothing. A reader who saw {@code rate=1.00x} on a seam line and concluded the lap was healthy did
 * exactly what those 99 lines invited.
 *
 * <p>Printing the extremes beside the freshest value makes that reading impossible: the min is the one
 * number that cannot be a coincidence of sampling, and the sample count states how much of the attempt
 * any of it covers — which is the difference between "the slowest 5 s of 240 windows" and "one window,
 * so far".
 *
 * <p>Free of {@code android.*} for the standing reason in this repository: the rendering is the
 * product, and its caller is an {@code Activity} no JVM test can instantiate.
 */
public final class PlaybackRateReport {

    private PlaybackRateReport() {
    }

    /**
     * @param x100     the freshest window, or {@code -1} when no window has completed
     * @param minX100   lowest window of this attempt ({@code -1} with no samples)
     * @param maxX100   highest window of this attempt ({@code -1} with no samples)
     * @param samples  windows retained for this attempt; the number that bounds everything above
     */
    public static String describe(int x100, int minX100, int maxX100, int samples) {
        if (samples <= 0) {
            // Distinct from "n/a" below: this says the attempt is too young to have a window, which is
            // a statement about timing, while an unknown value says a player could not answer at all.
            return "no window yet";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(rate(x100)).append("/min ").append(rate(minX100))
                .append("/max ").append(rate(maxX100))
                .append("/over ").append(samples).append(" window(s)");
        return sb.toString();
    }

    /** One value, in the same shape wherever it appears, so a grep for {@code 0.06x} finds it anywhere. */
    public static String rate(int x100) {
        if (x100 < 0) {
            return "n/a";
        }
        return String.format(Locale.ROOT, "%.2fx", x100 / 100.0);
    }
}
