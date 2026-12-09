package com.dd.crop;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.util.Log;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;

import androidx.annotation.NonNull;

import com.aphex3k.eo1.BuildConfig;
import com.aphex3k.eo1.FrameGapWindow;

import java.io.IOException;

/*
 *    The MIT License (MIT)
 *
 *   Copyright (c) 2014 Danylyk Dmytro
 *
 *   Permission is hereby granted, free of charge, to any person obtaining a copy
 *   of this software and associated documentation files (the "Software"), to deal
 *   in the Software without restriction, including without limitation the rights
 *   to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 *   copies of the Software, and to permit persons to whom the Software is
 *   furnished to do so, subject to the following conditions:
 *
 *   The above copyright notice and this permission notice shall be included in all
 *   copies or substantial portions of the Software.
 *
 *   THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 *   IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 *   FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 *   AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 *   LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 *   OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 *   SOFTWARE.
 */

public class TextureVideoView extends TextureView implements TextureView.SurfaceTextureListener {

    // Indicate if logging is on
    public static final boolean LOG_ON = true;

    // Log tag
    private static final String TAG = TextureVideoView.class.getName();

    private MediaPlayer mMediaPlayer;
    private Surface mVideoSurface;
    /** The texture {@link #mVideoSurface} was made from; only a different one justifies a re-bind. */
    private SurfaceTexture mBoundTexture;
    /** The buffer size last pushed into the texture, so a repeat {@code onVideoSizeChanged} is inert. */
    private int mBufferedWidth;
    private int mBufferedHeight;

    private float mVideoHeight;
    private float mVideoWidth;
    private int mVideoRotation;
    // Display rotation supplied by the app (VideoHeaderProbe); -1 when unknown.
    private int mDisplayRotationHint = -1;

    private boolean mIsDataSourceSet;
    private boolean mIsViewAvailable;
    private boolean mIsVideoPrepared;
    private boolean mIsPlayCalled;

    // Uptime of the last frame this view actually composited, 0 until one arrives. This is the only
    // evidence the app can get that pixels reached the screen: a player that reports a position and an
    // error-free prepare while painting nothing leaves every other signal looking healthy.
    //
    // Monotonic, and deliberately not the wall clock. The one reader that turns this into a number asks how
    // long ago a frame arrived, and that question is decided by a threshold: a forward clock correction
    // would make the answer exceed it and hand a healthy clip to the freeze rung (which degrades it to a
    // still and remembers it as render-silent for the process), while a backward one would make the answer
    // negative and hide a real freeze. These frames run no time sync, so both corrections happen. See
    // FrameGapWindow's clock contract, which is the same rule for the same reason.
    private volatile long mLastFrameAtElapsed;

    // Spacing between the buffers behind that stamp. The stamp alone says only when the last one
    // arrived, so it cannot separate a long interval with nothing new on the surface from a clip that
    // stopped painting. The media clock settles neither question either: it can run at 1.00x, or stall
    // outright the way the one recorded tail stalled. FrameGapWindow states what each reading proves.
    private final FrameGapWindow mFrameGaps = new FrameGapWindow();

    private State mState;

    public enum State {
        UNINITIALIZED, PLAY, STOP, PAUSE, END
    }

    public TextureVideoView(Context context) {
        super(context);
        initView();
    }

    public TextureVideoView(Context context, AttributeSet attrs) {
        super(context, attrs);
        initView();
    }

    public TextureVideoView(Context context, AttributeSet attrs, int defStyle) {
        super(context, attrs, defStyle);
        initView();
    }

    private void initView() {
        initPlayer();
        setSurfaceTextureListener(this);
    }

    private void updateTextureViewSize() {
        if (mVideoWidth <= 0 || mVideoHeight <= 0 || getWidth() <= 0 || getHeight() <= 0) {
            return;
        }

        float viewWidth = getWidth();
        float viewHeight = getHeight();
        float pivotX = viewWidth / 2f;
        float pivotY = viewHeight / 2f;
        // TextureView maps the surface buffer stretched into the view bounds, so a uniform
        // scale alone renders distorted/over-zoomed — compensate that anisotropic stretch
        // with per-axis factors.
        // No rotation term, and no app-side postRotate: the platform MediaPlayer on these frames
        // applies the display rotation while decoding, so mVideoWidth/mVideoHeight are the size of
        // the buffer it produced *after* rotating — already the orientation this view must fill.
        // Feeding the angle in a second time transposes an already-aligned buffer.
        float[] factors = cropScaleFactors(viewWidth, viewHeight, mVideoWidth, mVideoHeight);

        Matrix transformMatrix = new Matrix();
        transformMatrix.setScale(factors[0], factors[1], pivotX, pivotY);
        transformMatrix.postRotate(0, pivotX, pivotY);
        setTransform(transformMatrix);

        if (BuildConfig.DEBUG) {
            log(String.format(
                    "view=%dx%d video=%dx%d rotation=%d scale=(%.3f,%.3f)",
                    getWidth(),
                    getHeight(),
                    (int) mVideoWidth,
                    (int) mVideoHeight,
                    mVideoRotation,
                    factors[0],
                    factors[1]));
        }
    }

    /**
     * Calculate the aspect-ratio correct scale matrix to display the video with center-crop
     * @param viewWidth The width of the target view
     * @param viewHeight The height of the target view
     * @param videoWidth The width of the video to play
     * @param videoHeight The height of the video to play
     * @return The matrix that displays the video content scaled and translated to the correct dimensions
     */
    public static float aspectScale(float viewWidth, float viewHeight, float videoWidth, float videoHeight) {
        return Math.max(viewWidth / videoWidth, viewHeight / videoHeight);
    }

    /**
     * Per-axis transform factors that display the buffer with true center-crop (aspect-fill),
     * undistorted, in the view. TextureView first stretches the surface buffer into the view
     * bounds, so each axis is then compensated by an inverse of that stretch.
     *
     * <p>Rotation is deliberately not an input. The platform decoder applies the display rotation
     * before the frames reach this view, so the dimensions it reports already carry the turn: an
     * EO2 playing a 1920x1080 clip whose matrix says -90 degrees logged
     * {@code view=1080x1920 video=1080x1920} — already aligned, and the transform it wants is the
     * identity. Turning the axes again for a 90/270 angle put the fill term at 1.7778 on both
     * axes, which draws a 1080x1920 video at 1.78x scale: 3.2x the pixels, sampled out of a region
     * about 1920x3413 wide, on hardware whose entire margin went into compositing that. What that
     * cost on screen looked like a framerate problem, not a zoom one.
     */
    public static float[] cropScaleFactors(float viewWidth, float viewHeight,
                                           float videoWidth, float videoHeight) {
        float fillScale = aspectScale(viewWidth, viewHeight, videoWidth, videoHeight);
        return new float[]{
                fillScale * videoWidth / viewWidth,
                fillScale * videoHeight / viewHeight};
    }

    private void initPlayer() {
        if (mMediaPlayer == null) {
            mMediaPlayer = new MediaPlayer();
        } else {
            mMediaPlayer.reset();
        }
        mIsVideoPrepared = false;
        mIsPlayCalled = false;
        mVideoRotation = 0;
        mVideoWidth = 0;
        mVideoHeight = 0;
        mLastFrameAtElapsed = 0L;
        mFrameGaps.reset();
        // MediaPlayer.reset() drops the surface along with everything else, so the next bind is a genuine
        // re-attachment rather than the repeat this method's other caller keeps trying to avoid.
        mBoundTexture = null;
        mBufferedWidth = 0;
        mBufferedHeight = 0;
        mState = State.UNINITIALIZED;
    }

    /**
     * Supply the display rotation (clockwise degrees, 0/90/180/270, or -1 when unknown) before
     * {@link #setDataSource(String)}, from the app's own ISOBMFF header probe.
     *
     * <p>Recorded and reported, <b>not applied</b>: the platform decoder turns the frames before they reach
     * this view, so the size it reports already carries the rotation, and feeding the angle into the scale
     * math a second time transposes an already-aligned buffer — the 1.78x over-zoom that {@link
     * #cropScaleFactors} documents. It stopped being an input to anything decisive long ago; it survives
     * because a log line and {@code /state} say what the file claimed.
     */
    public void setDisplayRotation(int rotationDeg) {
        mDisplayRotationHint = rotationDeg;
    }

    public void setDataSource(String path) {
        initPlayer();

        try {
            Matrix transformMatrix = new Matrix();
            transformMatrix.setScale(1, 1, 0, 0);
            setTransform(transformMatrix);

            // The caller's hint and nothing else. The MediaMetadataRetriever fallback that used to sit here
            // opened, parsed and released the file on the UI thread once per display — for a value that no
            // longer reaches any arithmetic (see cropScaleFactors: rotation is deliberately not an input),
            // on the one thread whose draw pass this view's frames need. An unknown hint is now simply 0.
            mVideoRotation = Math.max(0, mDisplayRotationHint);
            mMediaPlayer.setDataSource(path);
            mIsDataSourceSet = true;
            prepare();
        } catch (IOException e) {
            if (e.getMessage() != null)
                Log.d(TAG, e.getMessage());
            notifyListenerError();
        }
    }

    public void setVolume (int leftVolume, int rightVolume) {
        if (mMediaPlayer != null) {
            mMediaPlayer.setVolume(leftVolume, rightVolume);
        }
    }

    /**
     * @see android.media.MediaPlayer#setDataSource(android.content.Context, android.net.Uri)
     */
    public void setDataSource(Context context, Uri uri) {
        initPlayer();

        try {
            mMediaPlayer.setDataSource(context, uri);
            mIsDataSourceSet = true;
            prepare();
        } catch (IOException e) {
            if (e.getMessage() != null)
                Log.d(TAG, e.getMessage());
            notifyListenerError();
        }
    }

    /**
     * @see android.media.MediaPlayer#setDataSource(java.io.FileDescriptor)
     */
    public void setDataSource(AssetFileDescriptor afd) {
        initPlayer();

        try {
            long startOffset = afd.getStartOffset();
            long length = afd.getLength();
            mMediaPlayer.setDataSource(afd.getFileDescriptor(), startOffset, length);
            mIsDataSourceSet = true;
            prepare();
        } catch (IOException e) {
            if (e.getMessage() != null)
                Log.d(TAG, e.getMessage());
            notifyListenerError();
        }
    }

    private void prepare() {
        try {
            mMediaPlayer.setOnVideoSizeChangedListener(
                    new MediaPlayer.OnVideoSizeChangedListener() {
                        @Override
                        public void onVideoSizeChanged(MediaPlayer mp, int width, int height) {
                            mVideoWidth = width;
                            mVideoHeight = height;
                            if (mIsViewAvailable) {
                                bindVideoSurface(getSurfaceTexture());
                            }
                            updateTextureViewSize();
                        }
                    }
            );
            mMediaPlayer.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(MediaPlayer mp) {
                    mState = State.END;
                    log("Video has ended.");

                    if (mListener != null) {
                        mListener.onVideoEnd();
                    }
                }
            });

            // Play video when the media source is ready for playback.
            mMediaPlayer.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override
                public void onPrepared(MediaPlayer mediaPlayer) {
                    mIsVideoPrepared = true;
                    if (mIsPlayCalled && mIsViewAvailable) {
                        log("Player is prepared and play() was called.");
                        play();
                    }

                    if (mListener != null) {
                        mListener.onVideoPrepared();
                    }
                }
            });

            mMediaPlayer.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer mediaPlayer, int what, int extra) {
                    if (mListener != null) {
                        return mListener.onError(what, extra);
                    }
                    return false;
                }
            });
            // No OnInfoListener, deliberately. MediaPlayer posts every informational event to the looper of
            // the thread that created it, and on this engine that is the thread whose draw pass releases the
            // video buffers — so an event that decides nothing costs a queue slot per occurrence, ~40 a
            // minute of them on a starved pipeline. What the app used to learn from it (a first-frame
            // signal, buffering edges) it now learns from the composited-frame stamp, which is the same
            // fact with no traffic attached.

            bindVideoSurface(getSurfaceTexture());

            // don't forget to call MediaPlayer.prepareAsync() method when you use constructor for
            // creating MediaPlayer
            mMediaPlayer.prepareAsync();

        } catch (Exception e) {
            if (e.getMessage() != null)
                Log.d(TAG, e.getMessage());
            notifyListenerError();
        }
    }

    private void notifyListenerError() {
        if (mListener != null) {
            mListener.onError(MediaPlayer.MEDIA_ERROR_UNKNOWN, 0);
        }
    }

    /**
     * Bind MediaPlayer to the TextureView surface, and size the buffer to the native video pixels so the
     * absolute center-crop scale is correct.
     *
     * <p><b>Re-binding a surface that is already bound is not a no-op, and is not done here.</b> The path
     * that reaches this method most often is {@code onVideoSizeChanged}, and the version this replaces ran
     * {@code setSurface(null)} → release → {@code new Surface(texture)} → {@code setSurface(...)} on every
     * arrival, regardless of whether anything had changed. Handing a running player a fresh output surface
     * makes it re-negotiate buffers mid-stream, which on the one-plane boards (an EO1, where every clip is
     * this view) is an intervention in the pipeline whose starvation the app is trying to detect. Binding
     * happens when there is no surface yet, or when the {@code SurfaceTexture} behind it is a different
     * object — {@code onSurfaceTextureAvailable} and {@link #release()} are those cases. A newly-known video
     * size on an already-bound surface still updates the buffer size, because that is a property of the
     * texture rather than a reconnection.
     */
    private void bindVideoSurface(SurfaceTexture surfaceTexture) {
        if (!mIsViewAvailable || mMediaPlayer == null || surfaceTexture == null) {
            return;
        }

        boolean sameSurface = mVideoSurface != null && surfaceTexture == mBoundTexture;
        int width = (int) mVideoWidth;
        int height = (int) mVideoHeight;
        if (mVideoWidth > 0 && mVideoHeight > 0
                && (width != mBufferedWidth || height != mBufferedHeight)) {
            surfaceTexture.setDefaultBufferSize(width, height);
            mBufferedWidth = width;
            mBufferedHeight = height;
        }

        if (sameSurface) {
            return;
        }

        if (mVideoSurface != null) {
            mMediaPlayer.setSurface(null);
            mVideoSurface.release();
        }

        mVideoSurface = new Surface(surfaceTexture);
        mMediaPlayer.setSurface(mVideoSurface);
        mBoundTexture = surfaceTexture;
    }

    /**
     * Play or resume video. Video will be played as soon as view is available and media player is
     * prepared.
     *
     * If video is stopped or ended and play() method was called, video will start over.
     */
    public void play() {
        if (!mIsDataSourceSet) {
            log("play() was called but data source was not set.");
            return;
        }

        mIsPlayCalled = true;

        if (!mIsVideoPrepared) {
            log("play() was called but video is not prepared yet, waiting.");
            return;
        }

        if (!mIsViewAvailable) {
            log("play() was called but view is not available yet, waiting.");
            return;
        }

        if (mState == State.PLAY) {
            log("play() was called but video is already playing.");
            return;
        }

        if (mState == State.PAUSE) {
            log("play() was called but video is paused, resuming.");
            mState = State.PLAY;
            mMediaPlayer.start();
            return;
        }

        if (mState == State.END || mState == State.STOP) {
            log("play() was called but video already ended, starting over.");
            mState = State.PLAY;
            mMediaPlayer.seekTo(0);
            mMediaPlayer.start();
            return;
        }

        mState = State.PLAY;
        mMediaPlayer.start();
    }

    /**
     * Pause video. If video is already paused, stopped or ended nothing will happen.
     */
    public void pause() {
        if (mMediaPlayer == null) {
            return;
        }
        if (mState == State.PAUSE) {
            log("pause() was called but video already paused.");
            return;
        }

        if (mState == State.STOP) {
            log("pause() was called but video already stopped.");
            return;
        }

        if (mState == State.END) {
            log("pause() was called but video already ended.");
            return;
        }

        mState = State.PAUSE;
        if (mMediaPlayer.isPlaying()) {
            mMediaPlayer.pause();
        }
    }

    /**
     * Stop video (pause and seek to beginning). If video is already stopped or ended nothing will
     * happen.
     */
    public void stop() {
        if (mMediaPlayer == null) {
            return;
        }
        if (mState == State.STOP) {
            log("stop() was called but video already stopped.");
            return;
        }

        if (mState == State.END) {
            log("stop() was called but video already ended.");
            return;
        }

        mState = State.STOP;
        if (mMediaPlayer.isPlaying()) {
            mMediaPlayer.pause();
            mMediaPlayer.seekTo(0);
        }
    }

    /**
     * Release the native MediaPlayer. A merely stopped player stays prepared and keeps its
     * decoder — and with it the exclusive Amlogic video pipeline — which starves a TsPlayer
     * started afterwards. The instance is unusable after release(), so it is discarded and the
     * next {@link #setDataSource(String)} creates a fresh one.
     */
    public void release() {
        if (mMediaPlayer != null) {
            try {
                mMediaPlayer.release();
            } catch (Exception e) {
                if (e.getMessage() != null) {
                    Log.d(TAG, e.getMessage());
                }
            }
            mMediaPlayer = null;
        }
        if (mVideoSurface != null) {
            mVideoSurface.release();
            mVideoSurface = null;
        }
        mBoundTexture = null;
        mBufferedWidth = 0;
        mBufferedHeight = 0;
        mIsDataSourceSet = false;
        mIsVideoPrepared = false;
        mIsPlayCalled = false;
        mVideoWidth = 0;
        mVideoHeight = 0;
        mVideoRotation = 0;
        mDisplayRotationHint = -1;
        mState = State.UNINITIALIZED;
    }

    /**
     * @see android.media.MediaPlayer#setLooping(boolean)
     */
    public void setLooping(boolean looping) {
        if (mMediaPlayer != null) {
            mMediaPlayer.setLooping(looping);
        }
    }

    /**
     * @see android.media.MediaPlayer#seekTo(int)
     */
    public void seekTo(int milliseconds) {
        if (mMediaPlayer != null) {
            mMediaPlayer.seekTo(milliseconds);
        }
    }

    /**
     * @see android.media.MediaPlayer#getDuration()
     */
    public int getDuration() {
        if (mMediaPlayer == null) {
            return NO_ANSWER;
        }
        return mMediaPlayer.getDuration();
    }

    /**
     * @see android.media.MediaPlayer#getCurrentPosition()
     */
    public int getCurrentPosition() {
        if (mMediaPlayer == null) {
            // -1, not 0. A released player and a player sitting at the head of its file are different facts,
            // and 0 collapses them: RenderSilentVerdict's `>= 0` guard reads a 0 baseline as measured, so a
            // player that no longer exists would answer "the clock has not advanced" — the one verdict that
            // retires a clip as render-silent. This is the same in-band-zero trap AGENTS.md records for an
            // unprepared MediaPlayer, at the other end of the player's life.
            return NO_ANSWER;
        }
        return mMediaPlayer.getCurrentPosition();
    }

    /** What "this player cannot answer" means here, and what every caller already treats as unknown. */
    static final int NO_ANSWER = -1;

    static void log(String message) {
        if (LOG_ON) {
            Log.d(TAG, message);
        }
    }

    private MediaPlayerListener mListener;

    /**
     * Listener trigger 'onVideoPrepared' and `onVideoEnd` events
     */
    public void setListener(MediaPlayerListener listener) {
        mListener = listener;
    }

    public interface MediaPlayerListener {

        public void onVideoPrepared();

        public void onVideoEnd();

        public boolean onError(int what, int extra);
    }

    @Override
    public void onSurfaceTextureAvailable(@NonNull SurfaceTexture surfaceTexture, int width, int height) {
        mIsViewAvailable = true;
        bindVideoSurface(surfaceTexture);
        updateTextureViewSize();
        if (mIsDataSourceSet && mIsPlayCalled && mIsVideoPrepared) {
            log("View is available and play() was called.");
            play();
        }
    }

    @Override
    public void onSurfaceTextureSizeChanged(@NonNull SurfaceTexture surface, int width, int height) {
        updateTextureViewSize();
    }

    @Override
    public boolean onSurfaceTextureDestroyed(@NonNull SurfaceTexture surface) {
        if (mMediaPlayer != null) {
            mMediaPlayer.setSurface(null);
        }
        if (mVideoSurface != null) {
            mVideoSurface.release();
            mVideoSurface = null;
        }
        mBoundTexture = null;
        // The buffer-size memo goes with the texture, not with the data source: setDefaultBufferSize is a
        // property of the SurfaceTexture object, and the next bind makes a new one. Leaving the memo set
        // would let the rebind attach a surface but skip the sizing the center-crop scale depends on.
        mBufferedWidth = 0;
        mBufferedHeight = 0;
        mIsViewAvailable = false;
        // The surface is gone, so any interval measured across this point belongs to whichever
        // surface replaces it rather than to the clip in hand.
        mFrameGaps.reset();
        return false;
    }

    @Override
    public void onSurfaceTextureUpdated(@NonNull SurfaceTexture surface) {
        // Runs on every composited frame: no allocation, nothing that can throw, no lock, one clock read.
        //
        // One clock, monotonic, shared by both uses. The age and the spacing answer different questions —
        // when the last buffer arrived, and how far apart they came — but neither wants the wall clock,
        // because both are compared against a threshold and these frames run no time sync, so a correction
        // would land in either as a stall that never happened (or hide one that did). Taking the stamp once
        // also means the two numbers cannot describe two different instants.
        // See FrameGapWindow's clock contract.
        // Deliberately unguarded, unlike the visibility paths: a frame cannot reach a surface before
        // the view is attached and drawn, so mFrameGaps is initialised here by construction. Adding a
        // null test would imply a hazard that does not exist on this path.
        mLastFrameAtElapsed = SystemClock.elapsedRealtime();
        mFrameGaps.recordFrame(mLastFrameAtElapsed);
    }

    @Override
    protected void onVisibilityChanged(@NonNull View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        suspendFrameGapSampling();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        suspendFrameGapSampling();
    }

    /**
     * Any change in either kind of visibility means the interval across it says nothing about the clip:
     * the app hides this view for quiet hours and on pause, and an {@code INVISIBLE} TextureView
     * composites no frames at all. Without suspension, the first frame after the panel comes back would
     * record the whole dark window as the clip's worst gap and keep it there for the rest of the source.
     *
     * <p><b>Why the null test stays.</b> This view is declared {@code android:visibility="invisible"} in
     * {@code activity_main.xml}, and {@code View}'s {@code (Context, AttributeSet)} constructor routes
     * that through {@code setFlags()}, which can reach these callbacks — so whether it fires before
     * field initializers run is a real question, and a wrong answer is an NPE inside
     * {@code LayoutInflater.inflate} on an unattended frame. Measured rather than assumed: disassembling
     * this ROM's {@code framework.jar} shows {@code View.setFlags} branching on
     * {@code mParent instanceof ViewGroup} <em>before</em> its {@code dispatchVisibilityChanged} call,
     * and {@code mParent} is necessarily null while a constructor runs because {@code LayoutInflater}
     * builds children before attaching them. So on API 19 as shipped here neither path can precede
     * initialisation — but that ordering is a private detail of one vendor build, not a documented
     * contract, and this APK runs on boards nobody has measured. Skipping is also the semantically
     * right answer where it does fire early: nothing has been recorded, so there is no stamp to drop.
     */
    private void suspendFrameGapSampling() {
        if (mFrameGaps != null) {
            mFrameGaps.suspendSampling();
        }
    }

    /**
     * How long ago a buffer reached this view's draw pass.
     *
     * <p>The age is computed here rather than handed out as a stamp on purpose: every caller wants the
     * interval, and a caller that subtracts from a stamp gets to choose the clock — which is exactly how a
     * wall/monotonic mix would come back after this fix. {@code 0} is a legitimate age (a frame arrived this
     * instant), so {@code -1} carries "no frame", never zero.
     *
     * @return milliseconds since the last composited frame, or -1 when none has arrived since the current
     *         data source was set
     */
    public long getLastFrameAgeMs() {
        long at = mLastFrameAtElapsed;
        return at == 0L ? -1L : SystemClock.elapsedRealtime() - at;
    }



    /**
     * @return both frame-gap numbers in the one word they were published in, so a caller reporting the
     *         pair reads one value rather than two samples of a changing one
     */
    public long getGapSnapshot() {
        return mFrameGaps.snapshot();
    }
}