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
 * composited frame is the stalled-consumer case, while a zero says the reported clock never moved off its
 * starting value — which is a weaker statement than it looks, because a file's first sample normally carries
 * {@code t=0}, so "nothing came out" and "one frame came out, then nothing" read identically.
 *
 * <p>What decides the reading is {@code AwesomePlayer::getPosition} in {@code kitkat-release}, whose body is
 * a four-way branch and is worth having written down because the app cannot see it at runtime:
 * <ol>
 *   <li>a seek in flight answers {@code mSeekTimeUs} — <b>the target that was asked for, not the player's
 *       answer</b>. This app issues such a seek itself (the freeze rung's {@code seekTo(0)}), and the seek
 *       cache also sits in {@code android::MediaPlayer::getCurrentPosition} in front of <em>every</em> player,
 *       so a {@code /state} position pair taken during a seek can read 0 on either media stack. Nothing in
 *       the three inputs below can tell that case apart, which is why it is recorded here rather than
 *       carried as a fourth parameter: a flag this app could only ever set false on the path that prints it
 *       would be a lie with a name on it.</li>
 *   <li>while a video source exists and video has <b>not</b> reached end of stream, the value is
 *       {@code mVideoTimeUs} — the timestamp stamped immediately after the source's {@code read()} returns,
 *       before the schedule-and-present decision, so it speaks about the source and not about the panel.</li>
 *   <li>once video <em>has</em> reached end of stream — including the case where the very first video read
 *       failed, which is what a silent codec looks like — an audio player's clock answers instead. So
 *       "audio would never appear in this field" is false, and a rising position can be audio advancing
 *       after video produced nothing.</li>
 *   <li>otherwise a literal 0.</li>
 * </ol>
 * The alternative player is different again: it publishes an extrapolation from an anchor the audio sink owns
 * whenever the file has audio, and a never-established anchor prints the same 0 as an anchor at media time 0.
 *
 * <p>So the two inputs are not decoration:
 * <ul>
 *   <li><b>{@code playerImpl}</b> decides which of those code paths a number came from. See
 *       {@link MediaRuntime} for why the app cannot ask the framework and has to read a property.</li>
 *   <li>{@code audioTrack} decides it on <b>both</b> players, not only the alternative one: it is what tells
 *       a video timestamp apart from an audio clock at zero on the default player, and on the other it says
 *       whether an anchor was ever available to form.</li>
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
     * Zero on the default 4.4 player with no audio track in the file, where the position can only have come
     * from {@code mVideoTimeUs}: no video sample with a timestamp past zero has been <em>read out of the
     * source</em> during this data source. Note "read", not "rendered" — the field is stamped right after the
     * source's {@code read()} succeeds and before the schedule-and-present decision, so nothing about the
     * panel is in it. And note the ambiguity it keeps: a file's first sample normally carries {@code t=0}, so
     * "nothing came out" and "one frame came out at zero, then nothing" read identically.
     */
    public static final String SHAPE_VIDEO_CLOCK_UNMOVED = "no video sample past t=0 read from this source";

    /**
     * Zero on the default 4.4 player when the file has audio — which is <em>not</em> the same claim as the row
     * above, because that player reports the video timestamp only while the video stream is running, and
     * switches to the audio clock as soon as video reaches end of stream. A zero here is consistent with a
     * video source that was never read <em>and</em> with an audio track that never started.
     */
    public static final String SHAPE_ZERO_EITHER_CLOCK =
            "no clock moved off zero — video's, or audio's once video ended";

    /**
     * Zero on the default 4.4 player when the file's track kinds could not be read, so which clock the value
     * came from is unknown. Kept separate from both of the rows above: this repo never collapses "unread"
     * into a claim about the file.
     */
    public static final String SHAPE_ZERO_UNQUALIFIED =
            "no media clock moved off zero, and which clock it is could not be said";

    /** Zero on the alternative player, with audio available to anchor a clock. */
    public static final String SHAPE_UNANCHORED =
            "no position ever published, or an anchor at media time 0 — this player prints both as 0";

    /** Zero on the alternative player, with nothing to anchor with. */
    public static final String SHAPE_NO_ANCHOR_SOURCE =
            "no position ever published; a silent file anchors on its first presented video frame";

    /** Zero on the alternative player, with no handler recorded for the file. */
    public static final String SHAPE_ANCHOR_UNREADABLE =
            "no position ever published, and whether this file has audio could not be read";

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
            // The default player's four-way branch (kitkat-release AwesomePlayer::getPosition): a pending
            // seek target, then the video timestamp while a video source exists and video has not reached
            // end-of-stream, then the audio clock, then a literal 0. Which of those a zero came from is
            // settled by whether there is an audio track at all — but only for the "video ended, audio
            // silent" reading, and the seek branch is not visible here at all (see the class javadoc).
            if (audioTrack == VideoHeaderProbe.Probe.NO_AUDIO) {
                return SHAPE_VIDEO_CLOCK_UNMOVED;
            }
            if (audioTrack == VideoHeaderProbe.Probe.HAS_AUDIO) {
                return SHAPE_ZERO_EITHER_CLOCK;
            }
            return SHAPE_ZERO_UNQUALIFIED;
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
        if (SHAPE_VIDEO_CLOCK_UNMOVED.equals(shape)) {
            sb.append("; with no audio track this player can only have been answering the video timestamp, ")
              .append("which is stamped where the source hands a sample up, before anything is presented — so ")
              .append("video has not produced a sample past its first frame, and a first sample at t=0 reads ")
              .append("the same as none at all");
        } else if (SHAPE_ZERO_EITHER_CLOCK.equals(shape)) {
            sb.append("; this player answers from the video timestamp while video is running and from the ")
              .append("audio clock once video reaches end of stream, so a zero fits a video source never read ")
              .append("and an audio track that never started, and is evidence about neither decoder");
        } else if (SHAPE_ZERO_UNQUALIFIED.equals(shape)) {
            sb.append("; the file's track kinds could not be read, so which of this player's clocks a zero ")
              .append("came from is unknown, and the reading supports no claim about either stream");
        } else if (SHAPE_UNANCHORED.equals(shape) || SHAPE_NO_ANCHOR_SOURCE.equals(shape)
                || SHAPE_ANCHOR_UNREADABLE.equals(shape)) {
            sb.append("; on this player the value is an extrapolation from an anchor — held by the audio ")
              .append("sink when the file has audio — and a position that was never established prints the ")
              .append("same 0 as an anchor legitimately at media time 0");
        } else if (SHAPE_UNSPECIFIED.equals(shape)) {
            sb.append("; which media stack this ROM picked could not be read, so the position rules out ")
              .append("nothing on its own — and a zero is what three different code paths print");
        } else if (SHAPE_CLOCK_RAN.equals(shape)) {
            // What a moving position proves depends on which clock moved, and only the player and the file
            // know that. Naming a component from here is the over-reach this class exists to stop.
            if (MediaRuntime.PLAYER_NUPLAYER.equals(playerImpl)) {
                sb.append("; on this player that number is an extrapolation from the anchor rather than a ")
                  .append("count of frames, so it measures elapsed time and is not evidence that video ")
                  .append("samples are being produced");
            } else if (MediaRuntime.PLAYER_STAGEFRIGHT.equals(playerImpl)) {
                sb.append("; while the video stream is running this player reports the last sample read from ")
                  .append("the source, so a frame did leave it during this attempt — but once video reports ")
                  .append("end of stream the same field is the audio clock, so it cannot say video is still ")
                  .append("advancing, and it never says which stage stopped");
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
