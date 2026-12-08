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
 * 0 says the reported clock never moved off its starting value — which, on the player a filesystem source
 * gets by default in 4.4, is the timestamp of the last <em>video</em> sample, so a zero means the video
 * timeline has not progressed past a first frame. Note what that is not: the first sample of a file normally
 * carries t=0, so a zero cannot separate "the codec emitted nothing" from "it emitted one frame and then
 * nothing", and this class says "not moved off its first frame" rather than picking between them. An audio
 * track running would not have shown up in that field either way.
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

    /**
     * A position above zero: some clock ran and the compositor did not. Which clock, and what that says about
     * the video decoder, is the player's business — see {@link #explain}.
     */
    public static final String SHAPE_CLOCK_RAN = "media clock advanced, nothing composited";

    /** The player refused the read entirely (released, or in a state that does not answer). */
    public static final String SHAPE_UNANSWERABLE = "player would not answer the position read";

    /**
     * Zero on the default 4.4 player, whose position is the timestamp of the last video sample. That is what
     * makes a zero worth reporting and what bounds it: no sample has arrived <em>with a timestamp past
     * zero</em>, which covers both "nothing came out of the codec" and "one sample came out carrying t=0 and
     * nothing followed it" — the ordinary first frame of a file. Both say the video pipeline is not
     * progressing; they do not say the decoder is incapable, and the sentence must not claim the second.
     */
    public static final String SHAPE_VIDEO_CLOCK_AT_ZERO = "no video sample past t=0 from the decoder";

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
            return SHAPE_VIDEO_CLOCK_AT_ZERO;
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
        if (SHAPE_VIDEO_CLOCK_AT_ZERO.equals(shape)) {
            sb.append("; on this player the position is the last video sample's timestamp, so a zero means ")
              .append("the video timeline has not moved off its first frame (a sample at t=0 counts as not ")
              .append("moved) — and an audio track running would not have shown here either way");
        } else if (SHAPE_UNANCHORED.equals(shape) || SHAPE_NO_ANCHOR_SOURCE.equals(shape)
                || SHAPE_ANCHOR_UNREADABLE.equals(shape)) {
            sb.append("; on this player the clock is anchored by the first audio write, so a silent ")
              .append("position is not evidence about the video decoder");
        } else if (SHAPE_UNSPECIFIED.equals(shape)) {
            sb.append("; which media stack this ROM picked could not be read, so the position rules out ")
              .append("nothing on its own");
        } else if (SHAPE_CLOCK_RAN.equals(shape)) {
            // What a moving position proves depends on which clock moved, and only the player knows that.
            // Claiming the decoder is producing samples on a player whose position is audio-anchored would
            // be the same over-reach this class exists to stop, in the opposite direction.
            if (MediaRuntime.PLAYER_NUPLAYER.equals(playerImpl)) {
                sb.append("; on this player the clock can be carried by the audio track alone, so a moving ")
                  .append("position is not evidence that video samples are being produced");
            } else if (MediaRuntime.PLAYER_STAGEFRIGHT.equals(playerImpl)) {
                // Observation and limit, not a verdict on a component. The field is the timestamp of the
                // last video sample that came out, so a non-zero reading proves that at least one frame
                // left the video decoder <em>at some point during this data source</em> — not that samples
                // are still leaving it now, and not which of the two stages stopped afterwards. Naming the
                // draw pass as the culprit from here is the same over-reach as naming the codec.
                sb.append("; on this player that position is the last video sample's timestamp, so a frame ")
                  .append("left the video decoder during this source while none reached the screen — which ")
                  .append("stage stopped after that is not visible from here");
            } else {
                sb.append("; a position above zero says some clock moved, and this ROM would not say which ")
                  .append("one, so it proves neither the decoder nor the draw pass");
            }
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
