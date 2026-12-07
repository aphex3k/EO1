package com.aphex3k.eo1;


/**
 * What a display failure that produced no frame is allowed to claim, given the two facts the app can
 * actually see: which media stack the ROM chose, and whether this file has an audio track.
 *
 * <p>It exists because the app's own failure line — {@code no frame within 12s stage=… pos=…} — was being
 * read as one diagnosis when it is at least three, and the wrong reading sends an operator to the wrong
 * half of the system. Measured on the Kitchen EO1 (2026-12-06, release 23, a 1920x1080 avc1 file at
 * 17.1 Mbps that had been routed to its {@code _fb.mp4} by the bitrate gate):
 * {@code no frame within 12s stage=ORIGINAL pos=0}. On the previous build the same failure shape carried
 * {@code pos=3349} and {@code pos=2817}, and <b>those are different claims</b>: a nonzero position with no
 * composited frame is the stalled-consumer case this file documents at length, while a position pinned at
 * 0 says the media clock never moved — which, on the player a filesystem source gets by default in 4.4,
 * means the <em>video</em> decoder had not emitted a single sample, because that player's reported position
 * is the timestamp of the last video sample and an audio track would not have shown up in it at all.
 *
 * <p>So the two inputs are not decoration:
 * <ul>
 *   <li><b>{@code playerImpl}</b> decides what a position of 0 is a measurement <em>of</em>. See
 *       {@link MediaRuntime} for why the app cannot ask the framework and has to read a property.</li>
 *   <li>{@code audioTrack} decides whether "the clock never anchored" is available as an explanation at
 *       all: on the alternative player the anchor comes from the first audio write, so a video-only file
 *       can sit at 0 for reasons that say nothing about its decoder.</li>
 * </ul>
 *
 * <p>Every sentence here states the observation and its limit, never a cause: the app cannot see inside the
 * codec, and this repo's standing rule is that a reading which cannot distinguish two faults must say so
 * rather than pick one. Free of {@code android.*} for the usual reason — the wording is the product, and
 * its caller is an {@code Activity} behind a live player.
 */
public final class NoFrameEvidence {

    /** A position above zero: the timeline ran and the compositor did not. */
    public static final String SHAPE_CLOCK_RAN = "clock advanced, nothing composited";

    /** The player refused the read entirely (released, or in a state that does not answer). */
    public static final String SHAPE_UNANSWERABLE = "player would not answer the position read";

    /** Zero on the default 4.4 player: no video sample out of the decoder yet. */
    public static final String SHAPE_NO_VIDEO_SAMPLE = "no decoded video sample yet";

    /** Zero on the alternative player, with audio available to anchor a clock. */
    public static final String SHAPE_UNANCHORED = "clock never anchored, though the file has audio to anchor it";

    /** Zero on the alternative player, with nothing to anchor with. */
    public static final String SHAPE_NO_ANCHOR_SOURCE = "clock never anchored, and this file has no audio track";

    /** Zero on the alternative player, with no handler recorded for the file. */
    public static final String SHAPE_ANCHOR_UNREADABLE =
            "clock never anchored, and whether this file has audio could not be read";

    /** Zero, on a ROM that did not say which player it is. */
    public static final String SHAPE_UNSPECIFIED = "no media clock progress";

    private NoFrameEvidence() {
    }

    /**
     * Which of the shapes above a reading is. {@code positionNowMs} is the value the failure branch read,
     * where {@code -1} means the player would not answer at all (see
     * {@code TextureVideoView.getCurrentPosition()}).
     */
    public static String shape(String playerImpl, int audioTrack, int positionNowMs) {
        if (positionNowMs < 0) {
            return SHAPE_UNANSWERABLE;
        }
        if (positionNowMs > 0) {
            return SHAPE_CLOCK_RAN;
        }
        if (MediaRuntime.PLAYER_NUPLAYER.equals(playerImpl)) {
            if (audioTrack == VideoHeaderProbe.Probe.HAS_AUDIO) {
                return SHAPE_UNANCHORED;
            }
            // "unread" must not borrow "none"'s sentence: the second is a fact about the file, the first is
            // a fact about this app's ability to read it, and a report that blurs them tells an operator to
            // go re-encode something that may have had audio all along.
            return audioTrack == VideoHeaderProbe.Probe.NO_AUDIO
                    ? SHAPE_NO_ANCHOR_SOURCE : SHAPE_ANCHOR_UNREADABLE;
        }
        if (MediaRuntime.PLAYER_STAGEFRIGHT.equals(playerImpl)) {
            return SHAPE_NO_VIDEO_SAMPLE;
        }
        return SHAPE_UNSPECIFIED;
    }

    /**
     * The clause the failure line ends with: the shape, what it does and does not rule out, and the two
     * inputs the reader needs to weigh it. The file's audio flag is named even when it is unknown, because
     * "the probe could not read the tracks" is itself part of what is not known.
     */
    public static String explain(String playerImpl, int audioTrack, int positionNowMs) {
        String shape = shape(playerImpl, audioTrack, positionNowMs);
        StringBuilder sb = new StringBuilder(160);
        sb.append(" — ").append(shape)
                .append(" (player=").append(playerImpl == null ? MediaRuntime.PLAYER_UNKNOWN : playerImpl)
                .append(", audio=").append(describeAudio(audioTrack));
        if (positionNowMs >= 0) {
            sb.append(", pos=").append(positionNowMs).append("ms");
        }
        sb.append(")");
        if (SHAPE_NO_VIDEO_SAMPLE.equals(shape)) {
            sb.append("; on this player the position is the last video sample's timestamp, so the audio ")
              .append("track running would not have shown here either way");
        } else if (SHAPE_UNANCHORED.equals(shape) || SHAPE_NO_ANCHOR_SOURCE.equals(shape)
                || SHAPE_ANCHOR_UNREADABLE.equals(shape)) {
            sb.append("; on this player the clock is anchored by the first audio write, so a silent ")
              .append("position is not evidence about the video decoder");
        } else if (SHAPE_UNSPECIFIED.equals(shape)) {
            sb.append("; which media stack this ROM picked could not be read, so a silent position rules ")
              .append("out nothing");
        } else if (SHAPE_CLOCK_RAN.equals(shape)) {
            sb.append(" — the decoder is producing samples and the draw pass is not presenting them");
        }
        return sb.toString();
    }

    /** How to print the track fact, with the unknown case distinct from the no-audio case. */
    public static String describeAudio(int audioTrack) {
        if (audioTrack == VideoHeaderProbe.Probe.HAS_AUDIO) {
            return "yes";
        }
        if (audioTrack == VideoHeaderProbe.Probe.NO_AUDIO) {
            return "none";
        }
        return "unread";
    }
}
