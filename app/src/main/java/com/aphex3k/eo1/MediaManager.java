package com.aphex3k.eo1;

import android.app.Activity;
import android.util.Log;

import androidx.annotation.Nullable;

import com.aphex3k.eo1.trust.TrustCensus;
import com.aphex3k.immichApi.ImmichType;
import com.aphex3k.media.MediaAsset;
import com.aphex3k.media.MediaBackend;
import com.aphex3k.media.MediaSource;
import com.aphex3k.media.MediaType;
import com.aphex3k.media.flickr.FlickrMediaBackend;
import com.aphex3k.media.immich.ImmichMediaBackend;
import com.aphex3k.media.local.LocalMediaBackend;
import com.aphex3k.media.web.WebsiteBackend;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import okhttp3.HttpUrl;

/**
 * Drives rotation across every configured {@link MediaBackend}.
 *
 * <p>The pool holds compact {@link MediaAsset} records from all backends (N Immich hosts, an
 * optional local uploads backend, and any number of web-page backends). Each rotation tick consumes
 * one record, asks its backend for the original bytes (local file or download with integrity
 * checks), and hands the result to the UI. A web record is the exception: it has no bytes, so it
 * goes straight to the browser view and its failure is reported back later through
 * {@link #webDisplayFailed}. A per-backend failure disables only that backend for the cycle; all
 * assets failing after a refetch surfaces {@link NoMediaFoundException} as today.
 *
 * <p>After a successful display, the next pool record is prefetched in a background thread
 * ({@link #prefetchNext}) so the fixed-interval tick normally finds it already cached and the
 * on-screen display duration is independent of download time.
 */
public class MediaManager implements MediaManagerInterface, ApiServiceGenerator.ProgressListener {

    private static final String TAG = "EO1";

    /**
     * Per-file ceiling for downloaded originals (mirrors {@code ImmichMediaBackend}). A storage figure,
     * not a memory one: the partition is gigabytes, and what a download must really fit inside is the free
     * space {@code MediaCacheManager} has left after its margin, or the heap if it were buffered.
     */
    public static final long MAX_ASSET_BYTES = 1073741824L;

    /**
     * Transient download failures (truncated streams, timeouts) are retried this many times
     * per acquire; integrity-check failures consume the same budget.
     */
    private static final int MAX_DOWNLOAD_ATTEMPTS = 3;

    /**
     * One rotation tick gives up after this many consecutive acquire failures and defers to
     * the next tick instead of sweeping (and possibly refetching) the whole pool.
     */
    private static final int MAX_CONSECUTIVE_ACQUIRE_FAILURES = 3;

    /**
     * How many dead web pages one rotation cycle will walk past. Page failures arrive long after
     * the tick that dispatched them ({@link #webDisplayFailed}), so the acquire-failure cap above
     * cannot cover them; without a cap, a pool of nothing but unreachable pages advances forever.
     */
    private static final int MAX_WEB_FALLBACKS_PER_CYCLE = 3;

    /**
     * Serializes the <em>swap and the removal</em> of cache files, so a download finishing and a cache
     * removal can never truncate or read each other's file.
     *
     * <p><b>What it must never hold: an open socket.</b> It used to cover the whole response-body copy, and
     * the cost was whoever asked for the cache next — including {@code MainActivity}'s ladder, which deletes
     * a poisoned artifact from the UI thread. A stall snapshot on an EO1 (2026-12-02,
     * {@code report-1796277474101}) shows that wait precisely: main thread {@code WAITING} on this lock, and
     * {@code media-prefetch} {@code RUNNABLE} in {@code Posix.recvfrom} holding it, with a thumbnail thread
     * parked behind them both. There is no bound to put on that hold — OkHttp's 25 s timeout is per
     * {@code read()}, not per transfer — so a server that dribbles bytes could stop the panel for as long as
     * it liked. Downloads now stream to a {@code .part-} file outside the lock and take it only to rename,
     * which is the mutual exclusion the sentence above actually describes.
     *
     * <p>Every taker is therefore bounded by filesystem work: {@link #acquireRemoteFile} (one rename),
     * {@link #dropCachedAsset} (a directory walk and two unlinks), {@link #removeFromCache} and
     * {@link #deleteCachedFile} (one unlink each, plus the registered part where there is one). Order is
     * always outer-first, never the reverse: no site may take this lock and then block on anything that wants
     * it — which is also why the digest comparison that decides ownership ({@link #cacheStillOurs}) reads a
     * 40-byte sidecar rather than re-hashing the file under the lock.
     */
    private static final ReentrantLock downloadMutex = new ReentrantLock();

    /**
     * Infix of an in-flight download's file name: {@code <cacheName>.part-<n>}, in the cache directory.
     *
     * <p>The name is deliberately <em>not</em> matched by
     * {@link MediaCacheManager#isOwnedMediaCacheFile} — that is what keeps a half-written download from being
     * chosen as an eviction victim out from under the thread writing it. The same invisibility is why an
     * orphan needs its own sweeper: see {@link #sweepPartFiles}.
     */
    private static final String PART_INFIX = ".part-";

    /** Per-attempt suffix, so the rotation worker and {@code media-prefetch} may fetch one asset at once. */
    private static final AtomicInteger partSequence = new AtomicInteger();

    /**
     * Part path &rarr; that part, while some transfer is streaming into it.
     *
     * <p>A deletion has to be able to reach bytes that are still arriving, or a privacy removal
     * ({@link #dropCachedAsset}, which carries Flickr's terms) would unlink nothing and let the rename land
     * the removed photo back on disk. A registry rather than a directory scan because the thread that calls
     * {@link #removeFromCache} is often the UI thread, and a scan is the very cost this file's history keeps
     * putting back somewhere it does not belong.
     */
    private static final ConcurrentHashMap<String, File> partsInFlight = new ConcurrentHashMap<>();

    /** Invalidates a transfer that was already streaming when a whole-store clear ran. */
    private static final AtomicLong cacheClearGeneration = new AtomicLong();

    /**
     * One whole-store clear at a time. A second is refused rather than queued on downloadMutex: a clear
     * runs synchronously on one of WebServer's three worker threads, and two more clears parked on the
     * mutex would occupy all three and take /state and update-reset down with them — the two things an
     * operator needs when the frame is in trouble.
     */
    private static final AtomicBoolean cacheClearInFlight = new AtomicBoolean();

    /**
     * The cache directory this instance has already swept.
     *
     * <p>An instance field, not a static one: a {@code MediaManager} is built per Activity, so a process that
     * restarts its Activity re-sweeps, which is the moment a part left by a killed download most needs
     * finding. The registry above stays static because the lock it guards is.
     */
    private final AtomicReference<File> partSweepDir = new AtomicReference<>();

    /** Prevents overlapping showNextImage worker threads (timer + retry + web control). */
    private final AtomicBoolean showNextInFlight = new AtomicBoolean(false);
    private final WeakReference<SettingsManager> settingsManager;
    private final WeakReference<MediaManagerListener> listener;
    private final WeakReference<ApiServiceGenerator.ProgressListener> downloadProgressListener;
    private final MediaCacheManager mediaCacheManager;

    /** Merged rotation pool; the worker thread consumes it with {@link #poolCursor}. */
    private final ArrayList<MediaAsset> pool = new ArrayList<>();
    /**
     * Keys of {@link #pool}, kept in step by every pool mutation. Concurrent because it is the only
     * safe way to ask "is this asset in the rotation" from a thread that is not the rotation worker —
     * the pool itself is read and written on that worker alone.
     */
    private final Set<String> poolKeys =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private int poolCursor;
    /**
     * Asset key pinned for the next rotation tick by {@link #queueAssetDisplay}; consumed (cleared)
     * by that tick's {@link #applyAssetPin}. Null when nothing is pending.
     */
    private final AtomicReference<String> pinnedAssetKey = new AtomicReference<>();
    /** Backends of the current pool, keyed by configured backend id. */
    private final ConcurrentHashMap<String, MediaBackend> backendById = new ConcurrentHashMap<>();
    /** Live backends of the current pool generation; closed on the next rebuild. */
    private final ArrayList<MediaBackend> generation = new ArrayList<>();
    /** Video durations keyed by asset key ("backendId:rawId"); read from the UI thread. */
    private final ConcurrentHashMap<String, Integer> videoDurationMsByKey = new ConcurrentHashMap<>();
    /**
     * What a file's own {@code moov} said, keyed by <b>that file's name</b>, captured at the one place that
     * was already reading it — the source gates.
     *
     * <p>{@code MainActivity.routingAllowsTsPlayer} needs the same rotation and coded size to choose an
     * engine, and used to re-open the file on the display path to get them. That is file IO on the thread
     * whose draw pass is what releases this clip's buffers, once per display, on the board with one plane.
     * Re-probing is still what happens when nothing is cached here (a local upload, a clip whose original
     * was never fetched), so the cache may make the choice cheaper but never different.
     *
     * <p>The key is the file and not the asset, because a probe is a fact about bytes and one asset has two
     * sets of them: an original and the server's transcode of it share an asset key and describe different
     * dimensions, frame rates and rotation. Keyed by key, the {@code _fb.mp4} would have inherited the
     * original's header — which is the stage-blindness AGENTS.md already forbids for the panel record,
     * arriving through a cache instead of a field. The cache name already carries the stage, so this needs
     * no second term.
     *
     * <p>An entry is dropped with the file it describes wherever a deletion comes through {@link
     * #removeFromCache}; capacity eviction inside {@link MediaCacheManager} unlinks a victim without
     * reaching this map, and that route is what the ceiling is for: past {@link #PROBE_CACHE_ENTRIES} the
     * map starts over, because the cost of a miss is one header read on a path that was doing that on every
     * display until
     * this cache existed, while the cost of an unbounded map is one record per video this process has ever
     * touched, on a heap AGENTS.md says is the binding limit in this app. An LRU would make the read path
     * take a lock on the thread that has to draw, which is a worse instrument than the stale entry it
     * replaces.
     */
    private final ConcurrentHashMap<String, VideoHeaderProbe.Probe> probeByCacheName =
            new ConcurrentHashMap<String, VideoHeaderProbe.Probe>();

    /** How many file probes to hold before starting over. See {@link #probeByCacheName}. */
    static final int PROBE_CACHE_ENTRIES = 4096;
    /**
     * Asset keys whose original was byte-verified as undecodable on this device (e.g. HEIF
     * content served under a .jpg name). Remembers the verdict across pool rebuilds for the
     * life of this process, so the original is downloaded once and every later rotation of
     * that asset goes straight to the backend's fallback source. Forgotten on restart, which
     * is the point: a re-encoded original gets tried again.
     */
    private final Set<String> knownIncompatibleKeys =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    /**
     * Asset keys whose video asks for more sustained decode load than this device can keep up with —
     * either macroblock throughput ({@link MediaCompatibility#MAX_VIDEO_MACROBLOCKS_PER_SECOND}) or
     * bitrate ({@link MediaCompatibility#MAX_VIDEO_BIT_RATE_BPS}); both share this one set because both
     * mean "decodable, just slow" and both get the identical routing treatment.
     *
     * <p>Kept apart from {@link #knownIncompatibleKeys} on purpose, and it must stay that way: these
     * files are decodable, they are only decoded too slowly, so nothing here may be discarded and
     * nothing may be tagged. Same lifetime by design — forgotten on restart, so a server that later
     * produces an encode, or a device that gets a faster replacement, is re-judged from the bytes.
     */
    private final Set<String> tooDemandingVideoKeys =
            Collections.newSetFromMap(new ConcurrentHashMap<String,Boolean>());
    /**
     * Asset keys whose video would have to be center-cropped to fill this frame's panel, because its
     * displayed aspect is not the panel's own — see
     * {@link MediaCompatibility#incompatibleVideoUpscale}. Routed rather than tagged, for the reason
     * every budget has: the clip is decodable, it only runs slow.
     *
     * <p>Kept apart from {@link #tooDemandingVideoKeys} because it is a different kind of fact. A
     * byte budget is a property of the file, and holds however the frame is hung; this is a property
     * of the file <em>and</em> the panel. So each entry carries the panel shape it was decided under,
     * and {@link #originalSkipReason} honors it only while that is still the published one — which is what
     * makes a verdict retire itself when a frame is turned without anything having to clear it first.
     * A set plus a clear would not: the acquisition and prefetch threads read the shape and then write
     * the verdict, so a {@code clear()} racing between the two could leave a stale entry that
     * outlived the panel which produced it. Merging this into the byte-budget set would have
     * the same problem, and would additionally force a throughput verdict to be re-earned every time
     * a frame is moved.
     */
    private final ConcurrentHashMap<String, MediaCompatibility.PanelShape> upscaledVideoKeys =
            new ConcurrentHashMap<String, MediaCompatibility.PanelShape>();
    /**
     * The frame's own measured shape — the live viewport in layout pixels, not an orientation flag and
     * not a spec figure. {@code null} until the activity publishes one, which keeps the crop gate
     * dark; that is the conservative direction — an unpublished panel shows originals and keeps its
     * default engine, exactly as every build before this gate did.
     *
     * <p>This replaced a {@code Boolean} for portrait-versus-landscape. A shape is strictly more
     * information and it subsumes the orientation: a panel you can measure is a panel you can say the
     * orientation of, and the reverse is not true — the crop question needs the ratio, which an
     * orientation bit cannot answer.
     */
    private volatile MediaCompatibility.PanelShape frameShape;
    /**
     * Whether this frame has a second video engine to route to, i.e. {@code preferTsPlayer}. It scopes
     * the crop gate as {@link MediaCompatibility#incompatibleVideoUpscale} describes: on a frame where
     * the engine choice is already settled by hardware, the gate keeps its original 1080p-only reach so
     * nothing about what such a frame downloads changes.
     *
     * <p>Written once from {@code MainActivity.onCreate} before any acquisition, and deliberately not
     * part of the verdict key above: it cannot change within a process, so a verdict taken under one
     * answer can never be judged against the other.
     */
    private volatile boolean secondEngine;
    /** How many times this process declined a transcode for being no smaller. A total, not a set:
     *  per-asset membership is exactly what would go stale. */
    private int declinedLargerTranscodes;
    private final Set<String> noTranscodeVideoKeys =
            Collections.newSetFromMap(new ConcurrentHashMap<String,Boolean>());
    /**
     * Video assets that were handed to a player at every rung and put nothing on the screen.
     *
     * <p>Deliberately <em>not</em> written to the backend as a tag, unlike every other verdict here.
     * The fourcc tier asserts something about the file, and this asserts only that this device's
     * decoder produced no pixels from it — a claim the sample description can look clean while the
     * profile, level or sustained throughput says otherwise. Flagging such an asset would tell the
     * operator their library is broken when all they own is a black panel, and a wrongly-written tag is
     * visible in Immich long after the frame that made it is gone. So the mark is in-memory, forgotten on
     * restart, and its only effect is that the asset is shown as its still preview instead.
     */
    private final Set<String> renderSilentVideoKeys =
            Collections.newSetFromMap(new ConcurrentHashMap<String,Boolean>());
    /**
     * Assets shown as their still preview for this cycle <em>after having painted earlier</em> — a runtime
     * freeze, which is a fact about this frame's draw pass and not about the file.
     *
     * <p>This set exists because {@link #renderSilentVideoKeys} was doing two jobs and the freeze path needs
     * only one of them. Its membership both refuses the server tag and suppresses all later decoding of that
     * asset for the process — the second is right for a clip that never produced a pixel at any rung, and
     * wrong for a clip that played and then stalled: retiring it to a photograph for the rest of the uptime
     * is exactly the claim AGENTS.md's freeze rule says a freeze cannot support ("it painted before, so this
     * says nothing about the file"). So the freeze records its refusal here, where the tag gate listens and
     * {@code isRenderSilent} does not, and the next rotation hands these bytes to a player again — a
     * re-decoded clip being the smaller error this repo already accepts over a retired healthy one.
     */
    private final Set<String> stillSubstitutedKeys =
            Collections.newSetFromMap(new ConcurrentHashMap<String,Boolean>());
    /**
     * Backend warnings already shown, keyed by backend id, config fingerprint and the warning
     * text itself. A failing pool makes {@link #rebuildPool} run again on every tick, so
     * without this a degraded backend would toast once per rotation interval. Keying on the
     * text rather than clearing the set means the same backend speaks up again when its
     * situation changes — the server upgraded, or the version probe starting to fail.
     */
    private final Set<String> warningsShown =
            Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private volatile String currentPlaybackPath;
    /** Last successfully displayed asset; read on the UI thread by /state. */
    private volatile MediaAsset currentAsset;
    /** Dead web pages walked past so far in this rotation cycle; see {@link #MAX_WEB_FALLBACKS_PER_CYCLE}. */
    private volatile int webFallbackDepth;
    /**
     * The last catalog fetch of each backend, as
     * {@code ok|failed|degraded at <wall clock> — <detail>, N asset(s)}.
     *
     * <p>{@link #rebuildPool}'s two unhappy exits reach only {@code Log.e}/{@code Log.w}. On a
     * sideloaded frame {@code READ_LOGS} is signature-level, so those lines land nowhere a person can
     * read — which left "the server answered with nothing displayable" and "the server never answered"
     * indistinguishable after the fact. This map is the difference, and it is what the diagnostics
     * report reads.
     */
    private final ConcurrentHashMap<String, String> backendLastFetch = new ConcurrentHashMap<>();
    /** Pool rebuilds that raised. Separates "the library is empty" from "the pool keeps failing". */
    private volatile int rebuildFailureCount;
    /** Acquire failures in the tail of the current sweep, and when the last one landed. */
    private volatile int acquireFailureRun;
    private volatile long lastAcquireFailureAtMs;
    /**
     * Acquire failures since the process started, next to the run above: a run of 2 on a frame that
     * has failed 20 000 times is a healthy retry, and the same 2 is the whole story on a frame that
     * has never failed before this minute.
     */
    private volatile long acquireFailureCount;
    /** Cache dir of the rotation currently in flight; guards removeFromCache's location check. */
    private volatile File mediaCacheDir;
    private volatile boolean poolStale;
    private volatile String currentConfigurationFingerprint = "";
    /**
     * One-record-ahead warm-up: after each successful display the next pool record is
     * staged in the background ({@link #prefetchNext}). Package-private so the cycling
     * tests can switch it off for exact download-count assertions.
     */
    volatile boolean prefetchEnabled = true;

    /**
     * Delay between retry attempts of a transient download failure. Package-private so the
     * cycling tests can zero it out.
     */
    volatile long downloadRetryBackoffMs = 1000L;

    /** Remote downloads currently in flight; gates progress forwarding to the UI. */
    private final AtomicInteger activeDownloads = new AtomicInteger(0);
    /**
     * Which body's bytes the bar may describe, or {@code null} while nothing owns it.
     *
     * <p>One OkHttpClient is shared by everything this class fetches, and its progress interceptor is bound
     * per client rather than per acquisition — so <em>every</em> response body read on any thread lands in
     * {@link #clientProgressUpdates} carrying its own {@code bytesRead}/{@code contentLength}: a background
     * prefetch, the {@code Range: bytes=0-0} probe that sizes a transcode, a thumbnail, a paged asset
     * listing, a tag call. Drawing the last fraction that spoke is a bar that animates backwards and
     * forwards inside its first third and never completes — several denominators, alternating. That was
     * rare enough to pass unnoticed while {@code downloadMutex} serialised the byte copy app-wide; taking
     * the socket out of that lock on 2026-12-04 (the UI thread had been waiting on it) made two bodies
     * streaming at once the ordinary case, and this is the half of that change which had to come with it.
     *
     * <p>{@link #READING_TRANSFER} says which body the <em>calling</em> thread is draining. Every HTTP call
     * in this app is synchronous — {@code execute()} and a caller-thread read of {@code byteStream()}, no
     * {@code enqueue()} anywhere — so the thread that asked for a response is the thread that consumes it,
     * which makes thread identity a sound attribution and a URL an unsound one (two attempts on one asset
     * fetch the same address). An uncounted transfer never claims and never moves the fill; the first
     * counted one to arrive holds it, and a counted transfer whose predecessor has finished takes over on
     * its next event rather than through a live-set nobody would keep current.
     */
    private final AtomicReference<Object> barTransfer = new AtomicReference<>();
    private final ThreadLocal<Object> READING_TRANSFER = new ThreadLocal<>();

    private final Random random;
    @Nullable private final List<MediaBackend> fixedBackends;
    @Nullable private final Configuration fixedConfiguration;

    public MediaManager(MediaManagerListener listener, SettingsManager settingsManager,
                        ApiServiceGenerator.ProgressListener downloadProgressListener) {
        this(listener, settingsManager, downloadProgressListener, new MediaCacheManager());
    }

    public MediaManager(MediaManagerListener listener, SettingsManager settingsManager,
                        ApiServiceGenerator.ProgressListener downloadProgressListener,
                        MediaCacheManager mediaCacheManager) {
        this(listener, settingsManager, downloadProgressListener, mediaCacheManager,
                new Random(), null, null);
    }

    // Test seam: explicit backends + deterministic RNG, no SettingsManager/Android involvement.
    MediaManager(MediaManagerListener listener, List<MediaBackend> backends,
                 Configuration configuration, Random random, MediaCacheManager mediaCacheManager) {
        this(listener, null, null, mediaCacheManager, random, backends, configuration);
    }

    private MediaManager(MediaManagerListener listener, SettingsManager settingsManager,
                         ApiServiceGenerator.ProgressListener downloadProgressListener,
                         MediaCacheManager mediaCacheManager, Random random,
                         @Nullable List<MediaBackend> fixedBackends,
                         @Nullable Configuration fixedConfiguration) {
        this.listener = new WeakReference<>(listener);
        this.settingsManager = new WeakReference<>(settingsManager);
        this.downloadProgressListener = new WeakReference<>(downloadProgressListener);
        this.mediaCacheManager = mediaCacheManager != null ? mediaCacheManager : new MediaCacheManager();
        this.random = random != null ? random : new Random();
        this.fixedBackends = fixedBackends;
        this.fixedConfiguration = fixedConfiguration;
    }

    // ---------------------------------------------------------------- rotation

    @Override
    public void showNextImage(Activity activity) {
        startRotation(activity, false);
    }

    /**
     * @param afterWebFailure {@code true} when this rotation was triggered by a page that failed to
     *        render: it continues the current cycle's web-fallback count instead of starting a new
     *        cycle and resetting it.
     */
    private void startRotation(final Activity activity, final boolean afterWebFailure) {
        MediaManagerListener mediaManagerListener = this.listener.get();
        if (mediaManagerListener == null) {
            Log.i(TAG, "showNextImage: no listener, abort");
            return;
        }
        if (!showNextInFlight.compareAndSet(false, true)) {
            Log.i(TAG, "showNextImage: already in flight, skip parallel start");
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    showNextImageLocked(activity.getCacheDir(),
                            UploadedMedia.dirFor(activity), activity.getFilesDir(),
                            new UiPoster() {
                                @Override
                                public void post(Runnable action) {
                                    activity.runOnUiThread(action);
                                }
                            },
                            false, afterWebFailure);
                } finally {
                    showNextInFlight.set(false);
                }
            }
        }).start();
    }

    /**
     * Called from the UI thread when the kiosk browser reports that the page it was handed did not
     * render. Advances to the next asset of the same rotation cycle rather than holding a blank
     * panel, up to {@link #MAX_WEB_FALLBACKS_PER_CYCLE} dead pages per cycle.
     */
    @Override
    public void webDisplayFailed(Activity activity, String assetKey) {
        if (consumeWebFallbackSlot(assetKey)) {
            startRotation(activity, true);
        }
    }

    /**
     * Decides whether a page that failed to render may advance the rotation, and counts it if so.
     * Split out from {@link #webDisplayFailed} so the cap is testable without an {@code Activity}.
     */
    boolean consumeWebFallbackSlot(String assetKey) {
        MediaAsset shown = currentAsset;
        if (shown == null || shown.type != MediaType.WEB || !Objects.equals(assetKey, shown.key())) {
            Log.i(TAG, "webDisplayFailed: ignoring report for " + assetKey
                    + " (no longer the displayed web asset)");
            return false;
        }
        if (webFallbackDepth >= MAX_WEB_FALLBACKS_PER_CYCLE) {
            Log.w(TAG, "webDisplayFailed: " + webFallbackDepth + " pages failed this cycle; "
                    + "waiting for the next tick instead of sweeping the pool again");
            return false;
        }
        webFallbackDepth++;
        Log.i(TAG, "webDisplayFailed: " + shown.key() + " did not render, advancing ("
                + webFallbackDepth + "/" + MAX_WEB_FALLBACKS_PER_CYCLE + " this cycle)");
        return true;
    }

    /**
     * UI-thread dispatcher; {@code Activity::runOnUiThread} in production, direct execution in
     * tests.
     */
    interface UiPoster {
        void post(Runnable action);
    }

    /** A tick that starts here rather than walking on from a failed page: resets the fallback count. */
    void showNextImageLocked(File cacheDir, File uploadsDir, UiPoster ui, boolean refetched) {
        showNextImageLocked(cacheDir, uploadsDir, null, ui, refetched, false);
    }

    /**
     * One rotation tick. Runs on the caller's thread (production: rotation worker; tests: the
     * test thread). Consumes records from the merged pool until one resolves to something
     * displayable: a playable file, or — for a {@link MediaType#WEB} record — a page address.
     *
     * @param afterWebFailure true when this sweep continues a cycle that a failed page walked on
     *        from; keeps {@link #webFallbackDepth} counting instead of resetting it
     */
    /**
     * @param filesDir this install's private directory, from which each backend derives its own state
     *        store. {@code null} leaves a backend with no durable state — a test convenience, never a
     *        production path, and a backend that needs durability must say so in its own report rather
     *        than looking healthy while retaining nothing.
     */
    void showNextImageLocked(File cacheDir, @Nullable File uploadsDir, @Nullable File filesDir,
                             UiPoster ui, boolean refetched, boolean afterWebFailure) {
        if (!afterWebFailure) {
            webFallbackDepth = 0;
        }
        mediaCacheDir = cacheDir;
        Configuration configuration = loadConfiguration();

        if (pool.isEmpty() || poolStale || !fingerprint(configuration).equals(currentConfigurationFingerprint)) {
            rebuildPool(configuration, uploadsDir, filesDir, ui);
        }
        refreshLocalUploads();
        if (pool.isEmpty()) {
            Log.e(TAG, "showNextImage: no media found (no assets from any configured backend)");
            postException(ui, new NoMediaFoundException());
            return;
        }
        applyAssetPin();

        MediaAsset acquired = null;
        File playbackFile = null;
        String playbackUrl = null;
        int consecutiveAcquireFailures = 0;
        boolean failureCapHit = false;
        while (poolCursor < pool.size()) {
            if (consecutiveAcquireFailures >= MAX_CONSECUTIVE_ACQUIRE_FAILURES) {
                failureCapHit = true;
                break;
            }
            MediaAsset asset = pool.get(poolCursor);
            poolCursor++;
            if (asset.type == MediaType.WEB) {
                // Nothing to acquire: a page has no bytes on this device. The browser view on the
                // UI thread is what finds out whether it actually rendered.
                playbackUrl = resolvePageUrl(asset);
                if (playbackUrl != null) {
                    acquired = asset;
                    break;
                }
                continue;
            }
            try {
                playbackFile = acquireAsset(asset, cacheDir);
            } catch (Exception e) {
                Log.w(TAG, "showNextImage: asset " + asset.key() + " failed", e);
                postException(ui, e);
                consecutiveAcquireFailures++;
                acquireFailureRun = consecutiveAcquireFailures;
                acquireFailureCount++;
                lastAcquireFailureAtMs = System.currentTimeMillis();
                continue;
            }
            if (playbackFile != null) {
                acquired = asset;
                acquireFailureRun = 0;
                break;
            }
        }

        if (acquired == null) {
            if (failureCapHit) {
                // Stream trouble, not a stale pool: deferring to the next tick avoids a
                // refetch plus second sweep of the same failing assets on this tick.
                Log.w(TAG, "showNextImage: " + MAX_CONSECUTIVE_ACQUIRE_FAILURES
                        + " consecutive acquire failures; deferring to next tick");
                return;
            }
            if (!refetched) {
                // The whole remaining pool failed: refetch every backend's catalog once, retry.
                Log.w(TAG, "showNextImage: all assets failed, refetching backend catalogs");
                rebuildPool(configuration, uploadsDir, filesDir, ui);
                if (pool.isEmpty()) {
                    Log.e(TAG, "showNextImage: no media found after refetch");
                    postException(ui, new NoMediaFoundException());
                    return;
                }
                showNextImageLocked(cacheDir, uploadsDir, filesDir, ui, true, afterWebFailure);
                return;
            }
            Log.e(TAG, "showNextImage: all assets failed after refetch, deferring to next tick");
            postException(ui, new NoMediaFoundException());
            return;
        }

        // A page has no path; null keeps it out of the cache-eviction guard.
        currentPlaybackPath = playbackFile != null ? playbackFile.getAbsolutePath() : null;
        currentAsset = acquired;
        if (acquired.type == MediaType.VIDEO && acquired.durationMs > 0) {
            videoDurationMsByKey.put(acquired.key(), acquired.durationMs);
        }
        final MediaAsset shown = acquired;
        final File shownFile = playbackFile;
        final String shownUrl = playbackUrl;
        ui.post(new Runnable() {
            @Override
            public void run() {
                MediaManagerListener mediaManagerListener = listener.get();
                if (mediaManagerListener == null) {
                    return;
                }
                if (shownFile != null && !shownFile.isFile()) {
                    Log.w(TAG, "showNextImage: " + shown.key() + " was cleared before its handoff;"
                            + " retrying on the next rotation");
                    return;
                }
                if (shown.type == MediaType.IMAGE) {
                    mediaManagerListener.displayPicture(shownFile, shown.key());
                } else if (shown.type == MediaType.VIDEO) {
                    mediaManagerListener.displayVideo(shownFile, shown.key());
                } else if (shown.type == MediaType.WEB) {
                    mediaManagerListener.displayWebsite(shownUrl, shown.key());
                } else {
                    Log.e(TAG, "showNextImage: no display path for media type " + shown.type);
                }
            }
        });
        prefetchNext(cacheDir);
    }

    /**
     * Stages the next pool record for the upcoming tick: runs it through the same
     * {@link #acquireAsset} pipeline as the display path, in a background daemon thread, so
     * its bytes land in the exact cache file + integrity sidecar the next tick checks. This
     * keeps the fixed-interval display off the network: on a healthy link the next tick is a
     * cache hit and the switch is effectively instant.
     *
     * <p>Strictly best-effort and side-effect free for the pipeline: it never advances
     * {@link #poolCursor}, never fetches catalogs, and never posts to the listener — a failure
     * is logged only and the next tick simply re-acquires normally. The record is snapshotted
     * on the rotation worker (the only thread that mutates {@link #pool}) before the thread
     * starts, so the prefetch thread never reads the pool concurrently.
     *
     * <p>A {@link MediaType#WEB} next asset is skipped outright: there is nothing to stage, and
     * pre-loading it would render a page nobody asked to see yet.
     */
    private void prefetchNext(File cacheDir) {
        if (!prefetchEnabled || poolCursor >= pool.size()) {
            return;
        }
        final MediaAsset next = pool.get(poolCursor);
        if (next.type == MediaType.WEB) {
            return;
        }
        final File dir = cacheDir;
        Thread prefetcher = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    acquireAsset(next, dir, false);
                    Log.i(TAG, "prefetch: " + next.key() + " ready for next tick");
                } catch (Exception e) {
                    Log.i(TAG, "prefetch: " + next.key() + " not staged, next tick will fetch: " + e);
                }
            }
        }, "media-prefetch");
        prefetcher.setDaemon(true);
        prefetcher.start();
    }

    // ---------------------------------------------------------------- pool

    /**
     * Rebuilds the merged pool: one backend per valid config entry, each fetched in its own
     * try/catch so a failing backend only loses its own assets this cycle.
     */
    private void rebuildPool(Configuration configuration, @Nullable File uploadsDir,
                             @Nullable File filesDir, UiPoster ui) {
        closeGeneration();
        pool.clear();
        poolKeys.clear();
        poolCursor = 0;
        backendById.clear();
        final String generationFingerprint = fingerprint(configuration);

        List<MediaBackend> next;
        synchronized (generationLock) {
            next = buildGeneration(configuration, uploadsDir, filesDir);
        }
        for (MediaBackend backend : next) {
            String backendId = backend.getId();
            if (backendById.containsKey(backendId)) {
                Log.w(TAG, "rebuildPool: duplicate backend id '" + backendId + "', skipping later entry");
                continue;
            }
            try {
                backend.initialize();
            } catch (Exception e) {
                Log.e(TAG, "rebuildPool: backend '" + backendId + "' initialization failed", e);
                // A backend that cannot come up makes rebuildPool run on every tick, so without the
                // same once-per-thing guard the degraded path above uses, an unreachable server or
                // a wrong password would toast for the rest of the frame's life. Keyed on the root
                // cause's class: what actually changed between one failing tick and the next.
                String reason = "init:" + rootCause(e).getClass().getName();
                if (warningsShown.add(backendId + '@' + generationFingerprint + '@' + reason)) {
                    postException(ui, new BackendUnavailableException(e));
                }
                rebuildFailureCount++;
                noteBackendFetch(backendId, "init-failed", 0,
                        rootCause(e).getClass().getName() + ": "
                                + clampFetchDetail(String.valueOf(e.getMessage()))
                                + TrustCensus.gateNote(e));
                continue;
            }
            // A backend that came up degraded still belongs in the rotation; tell the user
            // once per thing that changed rather than once per tick.
            String warning = backend.compatibilityWarning();
            String warnSuffix = warning == null ? "" : " | " + clampFetchDetail(warning);
            if (warning != null) {
                if (warningsShown.add(backendId + '@' + generationFingerprint + '@' + warning)) {
                    Log.w(TAG, "rebuildPool: backend '" + backendId + "' is degraded: " + warning);
                    postWarning(ui, "Media backend '" + backendId + "': " + warning);
                }
            }
            try {
                List<MediaAsset> catalog = backend.fetchCatalog();
                int count = 0;
                if (catalog != null) {
                    // An asset in an album is also in the timeline result, so one backend's catalog
                    // can name the same picture twice. The pool is a pass consumed in order, so a
                    // second entry is not a second copy of the photo — it is that photo coming up
                    // twice while the rest of the library waits. Guarded the way the per-tick local
                    // rescan already guards, and only within this backend: two hosts serving the same
                    // asset id hold different keys, and both belong in the rotation.
                    for (MediaAsset asset : catalog) {
                        if (poolKeys.add(asset.key())) {
                            pool.add(asset);
                            count++;
                        }
                    }
                    int repeated = catalog.size() - count;
                    if (repeated > 0) {
                        Log.d(TAG, "rebuildPool: backend '" + backendId + "' listed " + repeated
                                + " asset(s) more than once; each takes one slot in the pass");
                    }
                    seedVideoDurations(catalog);
                }
                backendById.put(backendId, backend);
                generation.add(backend);
                String version = backend.describeVersion();
                Log.i(TAG, "rebuildPool: backend '" + backendId + "' (" + backend.getType() + ")"
                        + (version != null ? " " + version : "")
                        + " contributed " + count + " asset(s)");
                noteBackendFetch(backendId, warning == null ? "ok" : "ok, degraded", count,
                        backend.getType() + (version == null ? "" : " " + version) + warnSuffix);
            } catch (Exception e) {
                Log.e(TAG, "rebuildPool: backend '" + backendId + "' catalog fetch failed", e);
                postException(ui, new BackendUnavailableException(e));
                rebuildFailureCount++;
                noteBackendFetch(backendId, "failed", 0, e.getClass().getSimpleName() + ": "
                        + clampFetchDetail(String.valueOf(e.getMessage())) + warnSuffix
                        + TrustCensus.gateNote(e));
            }
        }

        currentConfigurationFingerprint = generationFingerprint;
        poolStale = false;
        if (!pool.isEmpty()) {
            Collections.shuffle(pool, random);
            Log.i(TAG, "rebuildPool: merged pool holds " + pool.size() + " asset(s) across "
                    + backendById.size() + " backend(s)");
        }
    }

    /**
     * Swaps in a new generation under {@link #generationLock}, so a removal in flight cannot be applied
     * to a backend that is on its way out — the point of a durable mark is that the next generation
     * honours it too.
     */
    private List<MediaBackend> buildGeneration(Configuration configuration,
                                               @Nullable File uploadsDir,
                                               @Nullable File filesDir) {
        List<MediaBackend> generation = new ArrayList<>();
        if (fixedBackends != null) {
            generation.addAll(fixedBackends);
            return generation;
        }
        for (ConfigurationBackendEntry entry : configuration.backendsOrEmpty()) {
            if (!entry.enabled) {
                Log.i(TAG, "rebuildPool: backend entry '" + entry.id + "' (" + entry.type
                        + ") is disabled, skipping");
                continue;
            }
            if (!entry.isValid()) {
                Log.w(TAG, "rebuildPool: backend entry '" + entry.id + "' (" + entry.type
                        + ") is incomplete, skipping");
                continue;
            }
            MediaBackend backend = null;
            if (entry.isLocal()) {
                backend = new LocalMediaBackend(entry.id, uploadsDir);
            } else if (entry.isImmich()) {
                backend = new ImmichMediaBackend(entry, this);
            } else if (entry.isWeb()) {
                backend = new WebsiteBackend(entry);
            } else if (entry.isFlickr()) {
                // `this` twice on purpose: the backend needs the manager for deletion and tagging, and the
                // progress listener for the download bar. MediaManager is both, but they are different
                // promises — a Flickr original that raises the count and reports nothing would leave the
                // indicator's window open with nothing able to fill it.
                backend = new FlickrMediaBackend(entry,
                        filesDir == null ? null : new File(filesDir, "backends"), this, this);
            }
            if (backend == null) {
                Log.w(TAG, "rebuildPool: unknown backend type '" + entry.type + "' for '"
                        + entry.id + "', skipping");
            } else {
                generation.add(backend);
            }
        }
        return generation;
    }

    private void closeGeneration() {
        // Same lock as a removal, so closing a generation and marking an asset cannot interleave.
        synchronized (generationLock) {
            for (MediaBackend backend : generation) {
                try {
                    backend.close();
                } catch (Exception e) {
                    Log.w(TAG, "rebuildPool: closing backend '" + backend.getId() + "' failed", e);
                }
            }
            generation.clear();
        }
    }

    /**
     * Local uploads are re-scanned every tick so a web upload joins the rotation on the next
     * interval without a restart or pool rebuild. New ids are appended to the pool tail and the
     * unshown tail is reshuffled so they mix in; already-picked assets are never touched.
     */
    private void refreshLocalUploads() {
        for (MediaBackend backend : generation) {
            if (!ConfigurationBackendEntry.TYPE_LOCAL.equalsIgnoreCase(backend.getType())) {
                continue;
            }
            List<MediaAsset> current;
            try {
                current = backend.fetchCatalog();
            } catch (Exception e) {
                Log.w(TAG, "refreshLocalUploads: rescan of backend '" + backend.getId() + "' failed", e);
                continue;
            }
            if (current == null) {
                continue;
            }
            int added = 0;
            for (MediaAsset asset : current) {
                if (poolKeys.add(asset.key())) {
                    pool.add(asset);
                    added++;
                }
            }
            if (added > 0 && poolCursor < pool.size()) {
                int tailSize = pool.size() - poolCursor;
                List<MediaAsset> tail = new ArrayList<>(pool.subList(poolCursor, pool.size()));
                Collections.shuffle(tail, random);
                for (int i = 0; i < tailSize; i++) {
                    pool.set(poolCursor + i, tail.get(i));
                }
                Log.i(TAG, "refreshLocalUploads: " + added + " new local upload(s) added to rotation");
            }
        }
    }

    // ---------------------------------------------------------------- by-asset display

    /**
     * Asks that one specific rotation asset be what the next tick displays — the by-ID control
     * {@code ?action=next} cannot offer, because a shuffled thousand-asset pool gives no way to land
     * on a chosen record. Only the request is made here: {@link #applyAssetPin} resolves it on the
     * rotation worker after that tick has fetched its catalogs, so no pool record is touched from the
     * calling thread and a request that arrives before this process's first tick is still honored.
     * Everything the tick then does is the ordinary rotation path, fallback ladder included.
     *
     * @param assetKey the pipeline key, {@code "backendId:rawId"} — the form {@code /state}'s
     *                 {@code media.current.key} reports
     * @return {@code false} when the key is empty or this generation's pool is known not to hold it.
     *         A pool that has never been fetched is accepted on trust, and {@link #applyAssetPin}
     *         reports it in the log if it turns out not to contain the asset.
     */
    boolean queueAssetDisplay(String assetKey) {
        if (assetKey == null || assetKey.isEmpty()) {
            return false;
        }
        if (!poolKeys.isEmpty() && !poolKeys.contains(assetKey)) {
            Log.w(TAG, "queueAssetDisplay: " + assetKey + " is not in the rotation pool ("
                    + poolKeys.size() + " asset(s))");
            return false;
        }
        pinnedAssetKey.set(assetKey);
        return true;
    }

    /**
     * Drops a pending request no tick is going to consume — the caller knows that when the screen is
     * meant to be off and the rotation loop is standing down. Compares before clearing, so an
     * abandoned dispatch cannot cancel a later request's pin; a pin left set would otherwise put that
     * asset on screen at the next real rotation, hours later and unprompted.
     */
    void cancelAssetDisplay(String assetKey) {
        if (assetKey != null && pinnedAssetKey.compareAndSet(assetKey, null)) {
            Log.i(TAG, "cancelAssetDisplay: dropped pending display of " + assetKey);
        }
    }

    /**
     * Moves the pinned record to {@link #poolCursor} so the sweep takes it first. A swap, not an
     * insertion: the record that was next in line takes the pinned one's place, so it still comes up
     * in this cycle instead of being skipped.
     *
     * <p>With the whole pool already consumed, the cursor restarts at the head — otherwise a pinned
     * asset that had its turn earlier in the cycle would lose to the refetch that begins a fresh,
     * reshuffled generation, and the request would display something else.
     */
    private void applyAssetPin() {
        String key = pinnedAssetKey.getAndSet(null);
        if (key == null) {
            return;
        }
        int pinned = -1;
        for (int i = 0; i < pool.size(); i++) {
            if (key.equals(pool.get(i).key())) {
                pinned = i;
                break;
            }
        }
        if (pinned < 0) {
            Log.w(TAG, "showNextImage: pinned asset " + key + " is not in this cycle's pool");
            postDebugInformation("Show", "Asset not in the rotation pool: " + key, key);
            return;
        }
        int at = poolCursor;
        if (at >= pool.size()) {
            at = 0;
            poolCursor = 0;
        }
        MediaAsset wasNext = pool.get(at);
        pool.set(at, pool.get(pinned));
        pool.set(pinned, wasNext);
        Log.i(TAG, "showNextImage: pinned asset " + key + " takes this tick");
    }

    private void seedVideoDurations(List<MediaAsset> catalog) {
        for (MediaAsset asset : catalog) {
            if (asset.type == MediaType.VIDEO && asset.durationMs > 0) {
                videoDurationMsByKey.put(asset.key(), asset.durationMs);
            }
        }
    }

    /**
     * Backend list changed since the current pool was built? Marks the pool stale so the next
     * tick refetches; unrelated setting changes (quiet hours, interval) do not.
     */
    public void invalidatePoolIfStale() {
        String fp = fingerprint(loadConfiguration());
        if (!fp.equals(currentConfigurationFingerprint)) {
            Log.i(TAG, "invalidatePoolIfStale: backend configuration changed; pool will be refetched");
            poolStale = true;
        }
    }

    private Configuration loadConfiguration() {
        if (fixedConfiguration != null) {
            return fixedConfiguration;
        }
        SettingsManager settings = settingsManager.get();
        if (settings != null) {
            settings.loadConfiguration();
            Configuration c = settings.getConfiguration();
            if (c != null) {
                return c;
            }
        }
        return new Configuration();
    }

    /** SHA-1 over the valid backend entries' type/id/enabled/host/userid/apiVersion/password. */
    private static String fingerprint(Configuration configuration) {
        StringBuilder sb = new StringBuilder();
        for (ConfigurationBackendEntry e : configuration.backendsOrEmpty()) {
            if (!e.isValid()) {
                continue;
            }
            sb.append(e.type).append('|')
                    .append(e.id).append('|')
                    .append(e.enabled).append('|')
                    .append(e.host).append('|')
                    .append(e.userid).append('|')
                    .append(e.apiVersion).append('|')
                    .append(e.password).append('|')
                    // A Flickr entry's identity is its key and the stream it names, and neither is
                    // covered by host/userid/password. Left out, editing one would keep the old pool
                    // rotating until the frame restarted, and two flickr entries would share a
                    // fingerprint and look unchanged.
                    .append(e.apiKey).append('|')
                    .append(e.source).append('\n');
        }
        try {
            byte[] d = MessageDigest.getInstance("SHA-1")
                    .digest(sb.toString().getBytes("UTF-8"));
            StringBuilder hex = new StringBuilder(d.length * 2);
            for (byte b : d) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            // Fingerprint only needs to change with the config; the raw text still does.
            return sb.toString();
        }
    }

    private void postWarning(UiPoster ui, String message) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                MediaManagerListener mediaManagerListener = listener.get();
                if (mediaManagerListener != null) {
                    mediaManagerListener.warnUser(message);
                }
            }
        });
    }

    /** The innermost cause — the part of a wrapped failure that distinguishes one from another. */
    private static Throwable rootCause(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c) {
            c = c.getCause();
        }
        return c;
    }

    private void postException(UiPoster ui, Exception e) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                MediaManagerListener mediaManagerListener = listener.get();
                if (mediaManagerListener != null) {
                    mediaManagerListener.handleException(e);
                }
            }
        });
    }

    // ---------------------------------------------------------------- acquisition

    /**
     * Resolves one record to a playable file. The original is always the first attempt; only
     * when it cannot be used — byte-verified undecodable, or physically out of reach of this
     * device (bigger than its cache, a video with a coded side beyond the panel) — does the
     * asset fall back to the backend's degraded source. Null (not an exception) when the asset
     * should be skipped this cycle: the backend declines it (deleted file, no source), or its
     * original is unusable and the backend has no fallback.
     */
    private File acquireAsset(MediaAsset asset, File cacheDir) throws Exception {
        return acquireAsset(asset, cacheDir, true);
    }

    /**
     * {@code reportProgress=false} is used by the background prefetch so its download does not
     * move the UI progress bar ({@link #clientProgressUpdates} gates on {@link #activeDownloads}).
     */
    private File acquireAsset(MediaAsset asset, File cacheDir, boolean reportProgress) throws Exception {
        MediaBackend backend = backendById.get(asset.backendId);
        if (backend == null) {
            Log.w(TAG, "acquireAsset: no backend for asset " + asset.key());
            return null;
        }
        if (noTranscodeVideoKeys.contains(asset.key())) {
            // Taking the original because there is nothing to degrade to must not mean quietly
            // tolerating a duplicate left on disk by the run that worked that out.
            discardByteIdenticalFallback(asset, cacheDir);
        }
        OriginalSkip skip = originalSkipReason(asset);
        if (skip != OriginalSkip.NONE) {
            return acquireResolvedFallback(asset, backend, cacheDir, reportProgress, skip);
        }
        MediaSource source = backend.resolveOriginal(asset);
        if (source == null) {
            return null;
        }
        if (source.isLocal()) {
            return source.localFile;
        }
        File original;
        try {
            original = acquireRemoteFile(asset, source, cacheDir, reportProgress);
        } catch (MediaDownloadFailedException e) {
            if (e.getCause() != null) {
                // Something on the wire failed, not this asset: reporting it to the rotation is
                // right, and falling back would spend 1000 thumbnail requests on a dead network.
                throw e;
            }
            MediaSource fallback = backend.resolveThumbnailFallback(asset);
            if (fallback == null || fallback.opener == null) {
                // Nothing left to try: report the failure to the rotation rather than bury an
                // asset that is both unobtainable and has no degraded source.
                throw e;
            }
            Log.w(TAG, "acquireAsset: " + asset.key() + " original is unobtainable ("
                    + e.getMessage() + "); falling back");
            return acquireFallbackSource(asset, fallback, cacheDir, reportProgress);
        }
        if (original == null) {
            // A null here is not a failed download — that throws. It is a verdict taken once the
            // bytes were on disk, and there are two of them, on opposite sides of the question the
            // fallback-size check asks:
            //
            //   the codec is wrong   -> the original is a dead end, so a larger transcode is often
            //                           the only playable artifact and must be taken
            //   the cost is wrong    -> the original would play, so a stream that is not smaller is
            //                           no improvement and the original is kept
            //
            // Assuming the second for both re-introduces, through this door, the exact bug the
            // classification was introduced to fix: the first acquisition of an HEVC video whose
            // H.264 transcode is bigger would reject that transcode, re-fetch the rejected original,
            // and skip the asset.
            //
            // Membership distinguishes them because both codec-rejection paths add the key
            // immediately before returning null, and neither budget path does. A key that was
            // already here would have been caught by originalSkipReason() before the download, so
            // finding it now means this acquisition is what put it here.
            OriginalSkip postDownload = knownIncompatibleKeys.contains(asset.key())
                    ? OriginalSkip.ORIGINAL_UNUSABLE
                    : OriginalSkip.OVER_BUDGET;
            return acquireResolvedFallback(asset, backend, cacheDir, reportProgress, postDownload);
        }
        return original;
    }

    /**
     * Why the pipeline is about to use the fallback rather than the original.
     *
     * <p>The distinction is not cosmetic. Every one of these paths ends in the same place — the
     * degraded source — but only the budget group is there because the original <em>costs</em> too
     * much. For a budget route, a "smaller" stream that is not actually smaller buys nothing, so it
     * is refused; for a decodability or resolution route the original is a dead end whatever its
     * size, and a bigger transcode is often the only playable artifact in existence (an H.264
     * transcode of a small HEVC original is routinely larger than the file it replaced). Refusing
     * that one would re-download undecodable bytes and skip the asset on every cycle, which is a
     * worse outcome than the duplicate the check exists to prevent.
     */
    private enum OriginalSkip {
        /** No skip: download and display the original. */
        NONE,
        /** The original cannot be shown at all — undecodable, oversized, or beyond the byte cap. */
        ORIGINAL_UNUSABLE,
        /** The original would play, but costs more to decode or crop than the frame has. */
        OVER_BUDGET
    }

    /**
     * Whether an original is worth a download attempt at all, and if not, why. What this can settle
     * without the bytes: more of them than the cache can hold, a video with a coded side beyond the
     * panel, or a verdict already reached on this asset's bytes since the last restart — which for a
     * video is the only pre-download codec knowledge the pipeline ever gets, since no backend reports
     * a codec and a container extension is a claim rather than a fact. Everything else gets
     * displayed and judged by the decoder, which is the only thing that can be right.
     */
    private OriginalSkip originalSkipReason(MediaAsset asset) {
        String key = asset.key();
        if (knownIncompatibleKeys.contains(key)) {
            Log.i(TAG, "acquireAsset: " + key + " original verified undecodable earlier this"
                    + " run; going straight to the fallback source");
            return OriginalSkip.ORIGINAL_UNUSABLE;
        }
        if (asset.localPath != null) {
            // Already on disk: no download to avoid and no cache to overflow, so the decoder gets
            // the bytes and decides. Its verdict is filed as a sidecar report, not a silent skip.
            // No routing verdict is consulted here — throughput, bitrate or crop: a local upload
            // has no degraded source to be routed to, so rerouting it would mean not showing it at all.
            return OriginalSkip.NONE;
        }
        if (tooDemandingVideoKeys.contains(key) && !noTranscodeVideoKeys.contains(key)) {
            Log.i(TAG, "acquireAsset: " + key + " exceeds this device's decode budget;"
                    + " starting at the fallback source");
            return OriginalSkip.OVER_BUDGET;
        }
        MediaCompatibility.PanelShape routedForPanel = upscaledVideoKeys.get(key);
        if (routedForPanel != null && routedForPanel.equals(frameShape)
                && !noTranscodeVideoKeys.contains(key)) {
            Log.i(TAG, "acquireAsset: " + key + " needs a center-crop fill on this "
                    + frameShape + " panel; starting at the fallback source");
            return OriginalSkip.OVER_BUDGET;
        }
        if (asset.sizeBytes != null && asset.sizeBytes > MAX_ASSET_BYTES) {
            Log.w(TAG, "acquireAsset: " + key + " original is " + asset.sizeBytes
                    + " bytes, beyond this app's " + MAX_ASSET_BYTES
                    + " byte ceiling; routing to the fallback source");
            return OriginalSkip.ORIGINAL_UNUSABLE;
        }
        String oversized = MediaCompatibility.incompatibleVideoResolution(
                asset.type, asset.width, asset.height);
        if (oversized != null) {
            Log.w(TAG, "acquireAsset: " + key + " - " + oversized
                    + "; routing to the fallback source");
            return OriginalSkip.ORIGINAL_UNUSABLE;
        }
        return OriginalSkip.NONE;
    }

    /**
     * Notes that an asset's original is decodable but asks more sustained decode load — macroblock
     * throughput or bitrate — than this device can keep up with, so every later acquisition of it
     * starts at the backend's fallback source. What a clip costs the <em>compositor</em> because of
     * how it is hung on this panel is a separate verdict, in {@link #upscaledVideoKeys}.
     *
     * <p>Returning true only means "descend now". {@link #acquireAsset} already falls through to the
     * fallback when obtaining an original yields null, so a verdict taken on bytes already in hand
     * costs one download and never a slow display cycle — which is the whole reason this is decided
     * against the file rather than from catalog metadata that never carries a frame rate.
     *
     * <p>The original is deliberately <em>not</em> discarded, unlike every other verdict in this
     * class. If the server has no encode, its fallback endpoint serves these same bytes, and keeping
     * the cached copy is what stops the frame fetching 158 MB twice over to display one clip.
     *
     * @param probe the probe already run on the file for the codec check, reused here so a video's
     *              {@code moov} is read once per acquisition rather than twice
     */
    private boolean noteVideoOverDecodeBudget(MediaAsset asset,
                                              @Nullable VideoHeaderProbe.Probe probe) {
        if (asset.type != MediaType.VIDEO || probe == null
                || noTranscodeVideoKeys.contains(asset.key())) {
            return false;
        }
        String throughput = MediaCompatibility.incompatibleVideoThroughput(
                asset.type, probe.codedWidth, probe.codedHeight, probe.stats.fpsMilli);
        String bitrate = MediaCompatibility.incompatibleVideoBitrate(
                asset.type, probe.stats.bitRateBps);
        if (throughput == null && bitrate == null) {
            return false;
        }
        // Both budgets mean the same thing here: decodable, just too slow, so route and keep the
        // original. Join the reasons so a clip over both (a 1080p60 high-bitrate encode) says so once.
        String reason = throughput != null
                ? (bitrate != null ? throughput + "; " + bitrate : throughput)
                : bitrate;
        tooDemandingVideoKeys.add(asset.key());
        Log.w(TAG, "acquireRemoteFile: " + asset.key() + " - " + reason
                + "; starting it at the fallback source, original kept cached");
        // Durable record: Log.w above is logcat-only (~13 min on the device), and once this asset
        // routes, /state's video.bitRateBps reflects the *displayed* fallback, not these bytes. So the
        // exact numbers that triggered the verdict live only in this report.
        postDebugInformation("videoBudget", asset.key() + " - " + reason, asset.key());
        return true;
    }

    /**
     * Notes that an asset's video displays with an aspect that is not <em>this</em> frame's panel shape,
     * so it is the platform MediaPlayer — never TsPlayer, whose {@code .so} cannot turn or scale — that
     * has to composite it, and this hardware has not kept up with that. Same treatment as
     * {@link #noteVideoOverDecodeBudget}: descend to the fallback now, remember the key so every later
     * acquisition starts there, keep the original cached.
     *
     * <p>What the degraded source actually saves is the source, not the fill. A center-crop's factors
     * depend on the clip's <em>aspect</em> and the viewport alone — {@code cropScaleFactors(1080, 1920,
     * 1920, 1080)} and {@code (1080, 1920, 1280, 720)} both come out at {@code (3.16, 1.0)} — so a 720p
     * transcode is composited over the same region as the 1080p original and asks only less decode and
     * fewer source pixels of the pipeline. That is the whole claim this verdict can make from the code:
     * if a routed clip still plays slowly on the wall, the cost is the composite rather than the stream,
     * and the lever is {@code TextureVideoView}'s fill-not-letterbox choice, not the source. It is also
     * why the verdict is no longer limited to 1080p on a two-engine frame: the viewport sets the crop,
     * so the clip's own size was never what put it over the margin.
     *
     * <p>Decided from the file rather than the catalog for the same reason the frame rate is: no
     * backend reports a display matrix, and without it a portrait-coded clip cannot be told apart from
     * a landscape-coded one carrying a 90-degree turn — which is precisely the pair this gate splits.
     * So an asset's first appearance pays one original fetch and already plays the fallback.
     *
     * @param probe the probe already run on the file for the codec check, reused here so a video's
     *              {@code moov} is read once per acquisition rather than twice
     */
    private boolean noteVideoNeedsUpscale(MediaAsset asset,
                                          @Nullable VideoHeaderProbe.Probe probe) {
        if (asset.type != MediaType.VIDEO || probe == null
                || noTranscodeVideoKeys.contains(asset.key())) {
            return false;
        }
        // One read, and the same value stamped onto the verdict, so what is remembered is the panel
        // this was decided against rather than whatever is published by the time the write lands.
        MediaCompatibility.PanelShape panel = frameShape;
        String reason = MediaCompatibility.incompatibleVideoUpscale(
                asset.type, probe.codedWidth, probe.codedHeight, probe.rotationDeg, panel,
                secondEngine);
        if (reason == null) {
            return false;
        }
        upscaledVideoKeys.put(asset.key(), panel);
        Log.w(TAG, "acquireRemoteFile: " + asset.key() + " - " + reason
                + "; starting it at the fallback source, original kept cached");
        // Durable record, as above: /state's video block will describe the fallback this verdict put
        // on screen, so the coded size, matrix and panel shape that decided it exist nowhere
        // else once logcat has rolled over.
        postDebugInformation("videoBudget", asset.key() + " - " + reason, asset.key());
        return true;
    }

    /**
     * Publishes what this frame's display pipeline looks like, so {@link #noteVideoNeedsUpscale} can
     * judge a clip against it: the panel's measured shape, and whether there is a second engine to
     * route to. {@code MainActivity} is the only holder of a {@code Context} and of the engine
     * decision; this class has neither, so both values are handed over rather than read.
     *
     * <p>One method rather than two setters because the two facts must never be published apart. A
     * shape without the engine count would widen the gate on a frame that has nothing to widen it
     * for; an engine count without a shape would be read against a stale panel. Neither mistake is
     * possible when there is one call to make.
     *
     * <p>What keeps a crop verdict correctable is that each entry is <em>stamped</em> with the panel
     * it was decided against (see {@link #upscaledVideoKeys}) and is ignored once a different panel is
     * published. The clear here is only housekeeping — it bounds the map on a frame that gets moved
     * often, and it deliberately carries no correctness. Re-deriving a forgotten verdict costs a
     * cache hit plus a {@code moov} read, except on a frame whose cache has since evicted that original
     * for room, where it costs a download again on the tick that asks for it. The byte budgets need
     * neither: nothing about how a frame is hung changes what a file asks of its decoder.
     *
     * @param shape the panel's live viewport in layout pixels, or {@code null} while it cannot be
     *              measured — which leaves the crop gate dark rather than guessing
     * @param secondEngine {@code preferTsPlayer}: whether this frame has two engines, which is what
     *                     decides the gate's scope as
     *                     {@link MediaCompatibility#incompatibleVideoUpscale} explains
     */
    void publishPanel(@Nullable MediaCompatibility.PanelShape shape, boolean secondEngine) {
        MediaCompatibility.PanelShape previous = frameShape;
        frameShape = shape;
        this.secondEngine = secondEngine;
        if (previous != null && !previous.equals(shape) && !upscaledVideoKeys.isEmpty()) {
            Log.i(TAG, "publishPanel: panel is now " + shape + " (was " + previous
                    + "), forgetting " + upscaledVideoKeys.size() + " crop verdict(s)");
            upscaledVideoKeys.clear();
        }
    }

    /**
     * Takes the original because this asset has no transcode, and makes sure no byte-identical
     * fallback survives to say otherwise.
     *
     * <p>A duplicate under the {@code _fb} name is pure loss twice over: it doubles the bytes on a
     * partition already crowded with the media worth keeping, and because the cache keys eviction on file name it
     * competes for that space with files that decode differently. It also buys nothing — those bytes
     * are the same stream the original already failed to keep up with. So it is not merely avoided
     * going forward: an existing one, left by an earlier build or by a probe the server could not
     * answer, is deleted here.
     *
     * <p>Remembering the asset in {@link #noTranscodeVideoKeys} is what keeps this from looping. The
     * a routing verdict says "go to the fallback", the fallback says "there isn't one", and without
     * the mark each would re-arm the other every cycle.
     */
    @Nullable
    private File useOriginalWithoutTranscode(MediaAsset asset, MediaBackend backend, File cacheDir,
                                             boolean reportProgress, @Nullable String why,
                                             boolean transcodeIsAbsent) throws Exception {
        // The mark means "this server has nothing transcoded for this asset", and it is read later
        // as exactly that: hasNoDistinctFallback() answers from it whenever the size probe cannot
        // decide, and originalSkipReason() lets it cancel a budget verdict. Recording an asset
        // whose transcode merely happens to be bigger under that claim would tell the display
        // path there is nothing to fall back to, and the one case where a larger stream is
        // precisely the answer is an original that failed to play. So the mark belongs to the
        // finding, not to the decision to keep showing the original.
        if (transcodeIsAbsent) {
            noTranscodeVideoKeys.add(asset.key());
        }
        discardByteIdenticalFallback(asset, cacheDir);
        if (why != null) {
            Log.i(TAG, "acquireAsset: " + asset.key() + " - " + why);
        }
        MediaSource original = backend.resolveOriginal(asset);
        if (original == null) {
            return null;
        }
        return original.isLocal() ? original.localFile
                // Hard-coded rather than passed in from the caller. Whatever branch arrived here,
                // everything this method does next IS the immediate original retry. Threading a
                // second flag through here would make that rest on the statement order above (the
                // absence mark happens to suppress the verdicts today), and reordering those two
                // lines would silently restore the display-nothing behaviour this flag prevents.
                : acquireRemoteFile(asset, original, cacheDir, reportProgress, true);
    }

    /**
     * Deletes a fallback artifact that turns out to be the original's bytes under another name.
     *
     * <p>Called separately from the paths that discover this, because both verdicts live only for the
     * life of the process: an asset already marked as having no transcode goes straight to the
     * original and would never again walk the branch that removes a duplicate an earlier run wrote.
     * A file whose length differs from the asset's is a real transcode and is left alone — the point
     * is to remove copies, not to discard the degraded source the gates exist to reach.
     */
    private void discardByteIdenticalFallback(MediaAsset asset, File cacheDir) {
        if (asset.type != MediaType.VIDEO) {
            return;
        }
        File duplicate = new File(cacheDir, cacheFileName(asset.id, asset.originalFileName,
                asset.originalPath, ImmichType.VIDEO, true));
        if (!duplicate.isFile()) {
            return;
        }
        if (asset.sizeBytes != null && duplicate.length() != asset.sizeBytes) {
            return;
        }
        Log.i(TAG, "acquireAsset: " + asset.key() + " removing byte-identical fallback "
                + duplicate.getName() + " (" + duplicate.length() + " B) from cache");
        deleteCachedFile(duplicate);
    }

    /** The backend's degraded source for an asset, or a quiet skip when it has none. */
    @Nullable
    private File acquireResolvedFallback(MediaAsset asset, MediaBackend backend, File cacheDir,
                                         boolean reportProgress, OriginalSkip skip) throws Exception {
        MediaSource fallback = backend.resolveThumbnailFallback(asset);
        if (fallback == null || fallback.opener == null) {
            Log.w(TAG, "acquireAsset: " + asset.key() + " - no fallback source, skipping");
            return null;
        }
        // Every video gate — throughput, bitrate, crop — routes here assuming the degraded
        // source is the SMALLER one. A server with nothing transcoded answers /video/playback with the
        // ORIGINAL file, so that assumption is simply false, and paying it off means fetching 158 MB
        // twice to display the same slow clip twice — measured on an EO2, where the cache ended up
        // holding the asset's bytes under two names. When the endpoint reports its answer is the
        // asset's own size there is nothing to degrade to, so take the original and remember that,
        // which is also what stops the routing verdicts and this probe from driving each other round
        // and round.
        //
        // Two comparisons, deliberately different widths, because the reason for the skip decides
        // whether a big transcode is a waste or the only hope.
        //
        // EQUALITY applies whatever the reason: if the "degraded" answer is the original byte for
        // byte, the server has nothing transcoded, and fetching it would hold the same bytes under
        // two names — measured on an EO2 as a 158 MB asset cached twice, still playing at 0.18x.
        //
        // "NOT SMALLER" applies only to an OVER_BUDGET skip. The crop gate now fires far below a
        // server's transcode ladder, and a 480p original routed to a 720p stream would download more
        // bytes and decode more pixels than the file it was sent away from — a negative saving, on
        // exactly the small clips that were never a problem.
        //
        // It must NOT apply to ORIGINAL_UNUSABLE. An asset skipped for codec, resolution or byte cap
        // has a dead end where the original is, so a larger transcode is often the only playable
        // artifact that exists — an H.264 encode of a small HEVC original is routinely bigger than
        // the file it replaced. Refusing it would re-download undecodable bytes and skip the asset
        // every cycle, which is far worse than the duplicate this guard prevents.
        if (fallback.isVideoPlayback() && fallback.expectedBytes != null
                && asset.sizeBytes != null) {
            long advertised = fallback.expectedBytes.longValue();
            long originalBytes = asset.sizeBytes.longValue();
            if (advertised == originalBytes) {
                return useOriginalWithoutTranscode(asset, backend, cacheDir, reportProgress,
                        "the degraded source is the original byte for byte (" + originalBytes
                                + " B); no transcode exists", true);
            }
            if (skip == OriginalSkip.OVER_BUDGET && advertised > originalBytes) {
                // Counted, never marked. A larger transcode is still a transcode, and the only
                // persistent mark in this family means "nothing is transcoded", which the display
                // path reads as "nowhere to fall back to" -- writing it here would hide a playable
                // stream behind a false claim. A counter cannot go stale, so nothing downstream has
                // to remember to invalidate it when the panel is turned or the server re-encodes.
                declinedLargerTranscodes++;
                return useOriginalWithoutTranscode(asset, backend, cacheDir, reportProgress,
                        "the degraded source (" + advertised + " B) is larger than the original ("
                                + originalBytes + " B) and this asset was only routed for cost,"
                                + " so switching streams would buy nothing", false);
            }
        }
        return acquireFallbackSource(asset, fallback, cacheDir, reportProgress);
    }

    /**
     * Acquires an already-resolved degraded source. A failure that belongs to this asset rather
     * than to the wire is the ladder's last rung falling over: the original was already given up
     * on, so the asset is flagged. The display-error path flags the same case when the fallback
     * arrives but will not decode.
     */
    @Nullable
    private File acquireFallbackSource(MediaAsset asset, MediaSource fallback, File cacheDir,
                                       boolean reportProgress) throws Exception {
        try {
            File artifact = acquireRemoteFile(asset, fallback, cacheDir, reportProgress);
            if (artifact == null) {
                return null;
            }
            // The probe is the cheap way to avoid a fallback that is only a copy of the original;
            // this is the guarantee that one does not survive when the probe could not answer. A
            // server with nothing transcoded answers the degraded request with the original bytes
            // under a different name, and the file is worthless in that shape whatever it cost to
            // obtain, so it is deleted rather than kept and reasoned about later.
            if (asset.type == MediaType.VIDEO && fallback.isVideoPlayback()
                    && asset.sizeBytes != null && artifact.length() == asset.sizeBytes) {
                MediaBackend backend = backendById.get(asset.backendId);
                if (backend == null) {
                    return artifact;
                }
                return useOriginalWithoutTranscode(asset, backend, cacheDir, reportProgress,
                        "the fetched degraded source is the original byte for byte ("
                                + artifact.length() + " B); discarding the duplicate", true);
            }
            // A server with nothing transcoded answers the degraded request with the original
            // bytes, so this rung can be exactly as undecodable as the first one. Handing it to a
            // player would paint a black frame and call that success: it is the ladder running
            // out, which is decided here rather than left to a decoder that may never complain.
            String unusable = MediaCompatibility.incompatibleReasonForFile(asset.type, artifact);
            if (unusable != null) {
                Log.w(TAG, "acquireAsset: " + asset.key() + " fallback source is " + unusable
                        + "; flagging it as incompatible with this device");
                deleteCachedFile(artifact);
                knownIncompatibleKeys.add(asset.key());
                tagAssetAsIncompatible(asset.key());
                return null;
            }
            return artifact;
        } catch (MediaDownloadFailedException e) {
            if (e.getCause() != null) {
                throw e;
            }
            Log.w(TAG, "acquireAsset: " + asset.key() + " fallback is unobtainable ("
                    + e.getMessage() + "); flagging it as incompatible with this device");
            tagAssetAsIncompatible(asset.key());
            return null;
        }
    }

    /**
     * Resolves a {@link MediaType#WEB} asset to the page address its backend holds for it. Deliberately
     * outside {@link #acquireAsset}: a page has no bytes, so it must never reach the download, cache
     * or integrity paths.
     */
    @Nullable
    private String resolvePageUrl(MediaAsset asset) {
        MediaBackend backend = backendById.get(asset.backendId);
        if (backend == null) {
            Log.w(TAG, "resolvePageUrl: no backend for asset " + asset.key());
            return null;
        }
        MediaSource source = backend.resolveOriginal(asset);
        if (source == null || source.kind != MediaSource.Kind.REMOTE_URL || source.url == null) {
            Log.w(TAG, "resolvePageUrl: backend '" + asset.backendId
                    + "' gave no page address for " + asset.key());
            return null;
        }
        return source.url;
    }

    private static File requireCacheFile(File cacheFile) throws MediaDownloadFailedException {
        if (!cacheFile.isFile()) {
            // A clear or another removal won the race after the rename. This is a wire/deletion failure,
            // not evidence that the asset's bytes are incompatible.
            throw new MediaDownloadFailedException(new IOException(
                    "Cached asset disappeared before display: " + cacheFile.getName()));
        }
        return cacheFile;
    }

    /**
     * Downloads (or verifies the cache for) a remote asset, original or fallback alike. A cached
     * file is reused only after an integrity check — checksum and size against the backend's
     * reference where the backend reports one (originals), otherwise against the hex sidecar
     * ({@code <file>.sha1}) written when the bytes landed; fresh bytes are digested in flight.
     * Mismatched files are discarded and re-fetched. A fallback lives under its own cache name,
     * so a degraded stream never overwrites the original it stands in for.
     *
     * <p>Returns {@code null} when an original's bytes turn out to be a format this device cannot
     * decode (e.g. HEIF content served under a {@code .jpg} name): the file is discarded and the
     * asset key is remembered in {@link #knownIncompatibleKeys} so the original is not
     * re-downloaded for the life of this process. Only originals are byte-checked this way — a
     * fallback that cannot be decoded is reported by the display path, which flags the asset.
     */
    private File acquireRemoteFile(MediaAsset asset, MediaSource source, File cacheDir)
            throws MediaDownloadFailedException, IOException {
        return acquireRemoteFile(asset, source, cacheDir, true);
    }

    /**
     * {@code reportProgress=false} (background prefetch) leaves {@link #activeDownloads}
     * untouched so the download does not drive the UI progress bar.
     */
    private File acquireRemoteFile(MediaAsset asset, MediaSource source, File cacheDir,
                                   boolean reportProgress)
            throws MediaDownloadFailedException, IOException {
        return acquireRemoteFile(asset, source, cacheDir, reportProgress, false);
    }

    /**
     * @param declinedOriginal true ONLY for the call that already IS the decision to play this asset
     *                         as its original. The budget verdicts below answer "fetch the degraded
     *                         stream instead", and when the caller is on its way to hand back the
     *                         original anyway, obeying that answer sends the acquisition straight
     *                         back through the branch that just declined the stream. That is how an
     *                         asset whose only transcode is larger came to display nothing at all,
     *                         every cycle, before this flag existed.
     *
     *                         Carried as an argument rather than a field or a ThreadLocal because
     *                         acquisition runs on both the rotation thread and a fresh prefetch
     *                         thread, so instance state would leak between them, and because a
     *                         parameter puts the guarantee in the signature where a reader can see
     *                         it instead of in a finally block three methods away.
     */
    private File acquireRemoteFile(MediaAsset asset, MediaSource source, File cacheDir,
                                   boolean reportProgress, boolean declinedOriginal)
            throws MediaDownloadFailedException, IOException {
        final long clearGeneration = cacheClearGeneration.get();
        boolean fallback = source.isFallback();
        ImmichType type = asset.type == MediaType.VIDEO ? ImmichType.VIDEO : ImmichType.IMAGE;
        File cacheFile = new File(cacheDir,
                cacheFileName(asset.id, asset.originalFileName, asset.originalPath, type, fallback));

        if (cacheFile.exists() && cacheFile.length() > 0) {
            if (MediaIntegrity.isCacheFileUsable(cacheFile, source.expectedChecksum, source.expectedBytes)) {
                if (fallback) {
                    // Refresh the header on a cache hit, not only on a landing. The original's entry is
                    // rewritten on every hit just below, so a fallback remembered once at download time
                    // would have no point at which replaced bytes under the same name could correct it —
                    // and `answered()` is not a staleness gate, only a refusal to remember a file that could
                    // not be read. One moov parse on the acquisition thread, which is where reading a file
                    // belongs; the alternative is the display path opening it on the draw thread instead.
                    rememberVideoFacts(asset, cacheFile);
                    return requireCacheFile(cacheFile);
                }
                VideoHeaderProbe.Probe probe = rememberVideoFacts(asset, cacheFile);
                String reason = MediaCompatibility.incompatibleReasonForFile(
                        asset.type, cacheFile, probe);
                if (reason == null) {
                    // Two statements, not one || : a clip over a byte budget *and* the crop
                    // gate should leave both records behind, not just the first one checked.
                    if (!declinedOriginal) {
                        boolean descend = noteVideoOverDecodeBudget(asset, probe);
                        descend |= noteVideoNeedsUpscale(asset, probe);
                        if (descend) {
                            return null;
                        }
                    }
                    return requireCacheFile(cacheFile);
                }
                Log.w(TAG, "acquireRemoteFile: cached " + cacheFile.getName() + " is " + reason
                        + "; discarding it and falling back for " + asset.key());
                deleteCachedFile(cacheFile);
                knownIncompatibleKeys.add(asset.key());
                return null;
            }
            Log.w(TAG, "acquireRemoteFile: cached " + cacheFile.getName()
                    + " failed integrity check, discarding and re-downloading");
            deleteCachedFile(cacheFile);
        }

        // Swept here, on a download thread, before any space figure is taken: a part left by a killed process
        // is invisible to eviction (its name is outside the cache manager's pattern by design), so this is the
        // only reclamation it will ever see — and sweeping after bytesNeeded would quote a free-space number
        // that the sweep had already changed.
        sweepPartFiles(cacheDir);

        // An unknown size is not a licence to reserve the ceiling: ceiling+margin is ~1.15 GB, which is
        // more than a working frame keeps free, because this app's own cache fills the /data partition
        // (4.8 GB on an EO2, nearly all of it media — the "~800 MB" figure this line used to cite as the
        // partition's size is its RAM). So the ask is satisfiable only by evicting several hundred MB of
        // wanted originals — the whole shared cache, including other backends' — and on a pool with
        // nothing left to evict it fails with a cause-less error the ladder reads as
        // "this asset is broken". Asking for
        // everything that fits instead triggers no eviction at all, and a genuinely full disk still
        // surfaces as the IOException the write below already turns it into.
        long bytesNeeded = source.expectedBytes != null && source.expectedBytes > 0
                ? source.expectedBytes
                : Math.max(0L,
                        mediaCacheManager.usableSpace(cacheDir) - MediaCacheManager.SAFETY_MARGIN_BYTES);
        if (!mediaCacheManager.ensureSpace(cacheDir, bytesNeeded, protectedCachePaths(null))) {
            throw new MediaDownloadFailedException("Insufficient cache space for asset download");
        }

        // Raised outside the try on purpose: the finally retires the count unconditionally, so a
        // throw between the two would leave it permanently one short of the truth — and no later
        // download would ever be seen at the zero that clears the progress bar.
        //
        // The bar token is installed in the same statement for the same reason: a body read between the
        // increment and the claim would be a counted transfer whose bytes attributed to nobody, which is
        // the drop-the-bar failure mode in the other direction. A prefetch (reportProgress == false)
        // claims nothing and leaves READING_TRANSFER unset on its thread, which is what keeps its bytes
        // off the indicator even while a counted download is up.
        Object barToken = null;
        if (reportProgress) {
            barToken = new Object();
            activeDownloads.incrementAndGet();
        }
        try {
            for (int attempt = 1; attempt <= MAX_DOWNLOAD_ATTEMPTS; attempt++) {
                if (attempt > 1) {
                    try {
                        Thread.sleep(downloadRetryBackoffMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new MediaDownloadFailedException(e);
                    }
                }
                final InputStream body;
                try {
                    body = source.opener.open();
                } catch (MediaDownloadFailedException e) {
                    throw e;
                } catch (IOException e) {
                    if (attempt < MAX_DOWNLOAD_ATTEMPTS) {
                        Log.w(TAG, "acquireRemoteFile: open of " + asset.key()
                                + " failed, attempt " + attempt + "/" + MAX_DOWNLOAD_ATTEMPTS + ": " + e);
                        continue;
                    }
                    throw new MediaDownloadFailedException(e);
                } catch (Exception e) {
                    throw new MediaDownloadFailedException(e);
                }

                // The bar's attribution window: from here to the copy's finally, every byte this thread reads
                // belongs to the transfer the indicator describes. Installed <em>after</em> open() rather than
                // for the whole acquisition because the client can make other calls on this very thread inside
                // it — a login POST, a 401 re-login, a server-version probe — and their JSON bodies would
                // otherwise be attributed to a 400 MB download and drawn as their own near-instant 100%.
                if (barToken != null) {
                    READING_TRANSFER.set(barToken);
                }
                // Stream to a part, OUTSIDE the lock: see downloadMutex for why the copy may not hold it.
                // The bytes are not visible under their final name until the swap below, which also means a
                // process killed mid-download can no longer leave a truncated file at the cache name for the
                // integrity gate to discover later.
                final File partFile = newPartFile(cacheFile);
                byte[] digest = null;
                boolean partSurvived = false;
                boolean swapped = false;
                // Registered for the whole of the transfer <em>and</em> the swap. Retiring it as soon as the
                // last byte lands would open the hole the guard below exists to close: a removal arriving
                // between the end of the stream and the rename would consult the registry, find nothing, see
                // no file at the final name either, and delete nothing — and then the rename would land the
                // bytes it was supposed to have destroyed.
                //
                // What this cannot close, and no ordering of it can: a removal that arrives <em>before</em>
                // this line finds nothing registered and deletes nothing either. That window is held shut by
                // the backend's durable mark, not by the registry — the mark is what keeps a forgotten photo
                // out of {@code resolveOriginal}, and the next catalog pass is what evicts anything that
                // landed in the meantime. Wrapping this put in downloadMutex has been suggested and does not
                // help: a deletion that finishes before the lock is taken still sees an empty registry.
                registerPart(partFile);
                try {
                    try (InputStream in = body) {
                        digest = MediaIntegrity.writeStreamToFile(partFile, in);
                    } catch (IOException e) {
                        deletePart(partFile);
                        if (attempt < MAX_DOWNLOAD_ATTEMPTS) {
                            Log.w(TAG, "acquireRemoteFile: download of " + asset.key()
                                    + " truncated mid-stream, attempt " + attempt + "/"
                                    + MAX_DOWNLOAD_ATTEMPTS + ": " + e);
                            continue;
                        }
                        throw e;
                    }

                    // The swap is the whole critical section: one rename, no socket, no directory walk.
                    downloadMutex.lock();
                    try {
                        // A part that vanished was removed on purpose — removeFromCache unlinks the registered
                        // part together with the file it belongs to, and dropCachedAsset reaches it that way
                        // for a photo the listing no longer describes. Renaming our bytes onto the cache name
                        // would put a forgotten asset back with no later catalog pass able to notice, so
                        // refusing is the terms-of-use behaviour, not a filesystem quirk. Failing WITH a cause
                        // is equally deliberate: a cause-less failure is the rung-failure the ladder reads as a
                        // verdict about the asset, and this one is nobody's asset — it is somebody's deletion.
                        partSurvived = partFile.isFile()
                                && cacheClearGeneration.get() == clearGeneration;
                        swapped = partSurvived && partFile.renameTo(cacheFile);
                    } finally {
                        downloadMutex.unlock();
                    }
                } finally {
                    // Out of the attribution window the moment this attempt stops draining bytes: the gates
                    // and the next attempt's open() run from here on, and anything they fetch over HTTP is not
                    // this transfer — a stale token would report it as though it were.
                    READING_TRANSFER.remove();
                    retirePart(partFile);
                    // After a successful swap there is nothing at this path to collect; after any abrupt
                    // exit — a RuntimeException out of the writer, a failed rename onto a busy name — this is
                    // the only thing that ever removes the part. The once-per-manager sweep is for a part whose
                    // owner stopped existing, which is a different event and a slower one.
                    if (partFile.exists()) {
                        deletePart(partFile);
                    }
                }
                if (!swapped) {
                    // The part is already collected by the finally above, which is the only unlink for it.
                    //
                    // Failing WITH a cause is what keeps this out of the ladder's asset-verdict path. What it
                    // does NOT do is stop a re-fetch: the rotation loop treats a caused failure as stream
                    // trouble and may refetch the catalog and try this asset again, and nothing here refuses
                    // the second attempt. That is deliberate and safe only because of the backend's durable
                    // mark — for Flickr, retention.markForgotten is persisted before this code runs, so the
                    // refetch resolves to null and the next catalog pass evicts whatever is on disk. The
                    // guarantee that a forgotten photo stays gone is held by that mark; this guard's job is
                    // narrower — a removal that did land must not be undone by the transfer already running.
                    throw new MediaDownloadFailedException(new IOException(partSurvived
                            ? "Could not rename " + partFile.getName() + " onto " + cacheFile.getName()
                            : "In-flight download of " + asset.key()
                                    + " was removed from the cache during the transfer"));
                }

                requireCacheFile(cacheFile);
                if (MediaIntegrity.isDownloadValid(cacheFile, digest, fallback,
                        source.expectedChecksum, source.expectedBytes)) {
                    try {
                        MediaIntegrity.writeSidecar(cacheFile, MediaIntegrity.toHex(digest));
                    } catch (IOException e) {
                        Log.w(TAG, "acquireRemoteFile: failed to write integrity sidecar for "
                                + cacheFile.getName(), e);
                    }
                    if (!fallback) {
                        VideoHeaderProbe.Probe probe = rememberVideoFacts(asset, cacheFile);
                        String reason = MediaCompatibility.incompatibleReasonForFile(
                                asset.type, cacheFile, probe);
                        if (reason != null) {
                            Log.w(TAG, "acquireRemoteFile: " + cacheFile.getName() + " is " + reason
                                    + "; discarding it and falling back for " + asset.key());
                            // Only ours: a sibling attempt may have renamed onto this name since the swap,
                            // and this verdict is about the bytes this attempt probed, not whatever is there
                            // by the time the verdict is acted on.
                            if (cacheStillOurs(cacheFile, digest)) {
                                deleteCachedFile(cacheFile);
                            }
                            knownIncompatibleKeys.add(asset.key());
                            return null;
                        }
                        if (!declinedOriginal) {
                            boolean descend = noteVideoOverDecodeBudget(asset, probe);
                            descend |= noteVideoNeedsUpscale(asset, probe);
                            if (descend) {
                                return null;
                            }
                        }
                    } else {
                        // Remember the degraded artifact's header too. The gates above stay original-only —
                        // they decide <em>which source to fetch</em>, and this file was fetched because they
                        // already decided — but the probe cache is not a gate: it is what lets the display
                        // path ask what these bytes are instead of opening the file on the thread whose draw
                        // pass releases this clip's buffers. Skipping the fallback used to be harmless while
                        // a degraded clip was a rarity; with every non-native aspect and every descended
                        // ladder landing there, it had become the common display, quietly re-probing on the
                        // UI thread once per showing. Safe because the cache is keyed by cache name, and
                        // `cacheFileName(…, fallback)` gives this artifact its own name.
                        rememberVideoFacts(asset, cacheFile);
                    }
                    return requireCacheFile(cacheFile);
                }

                Log.w(TAG, "acquireRemoteFile: download of " + cacheFile.getName()
                        + " failed integrity check, attempt " + attempt + "/" + MAX_DOWNLOAD_ATTEMPTS);
                // Our bytes, our removal — unless a sibling attempt has since renamed valid bytes onto this
                // name, in which case an unlink keyed on the name alone would leave the File it handed the
                // display path pointing at nothing. See cacheStillOurs for what this does and does not prove.
                if (cacheStillOurs(cacheFile, digest)) {
                    deleteCachedFile(cacheFile);
                }
            }
        } finally {
            if (reportProgress) {
                // Thread-local first: this thread is going back to the pool, and a stale token would
                // attribute some later transfer's socket reads to a download that already ended.
                READING_TRANSFER.remove();
                // Only the incumbent can release the bar — a second counted transfer that never claimed it
                // must not blank the fill of the one that did. Whoever is left running takes the bar on its
                // next event, so handing off needs no registry of live transfers to stay current.
                barTransfer.compareAndSet(barToken, null);
                releaseActiveDownload(activeDownloads, downloadProgressListener.get());
            }
        }

        throw new MediaDownloadFailedException("Downloaded asset " + asset.key() + " failed integrity check");
    }

    // ---------------------------------------------------------------- cache maintenance

    /**
     * Cache file name for a media file.
     *
     * <p>Uses the raw asset id (never the "backendId:rawId" key): the ownership guard in
     * {@link MediaCacheManager} only recognises id-shaped names, and per-host UUIDs make raw ids
     * unique in practice; any rare cross-host collision is caught by the integrity gate, which
     * discards a cached file whose checksum does not match.
     */
    static String cacheFileName(String uuid, String originalFileName, String originalPath,
                                ImmichType type, boolean fallback) {
        if (fallback) {
            // Marked, because an original named ".jpg" would otherwise cache the thumbnail under
            // its own file name and the two sources would evict each other every rotation.
            return uuid + "_fb." + defaultExtension(type);
        }

        String extension = extensionFromFileName(originalFileName);
        if (extension == null) {
            extension = extensionFromFileName(originalPath);
        }
        if (extension == null) {
            extension = "." + defaultExtension(type);
        }
        return uuid + extension;
    }

    /** Extracts a safe lower-case ".ext" (1-10 alphanumeric chars) from the last path component. */
    static String extensionFromFileName(String input) {
        if (input == null) {
            return null;
        }
        int slash = Math.max(input.lastIndexOf('/'), input.lastIndexOf('\\'));
        String base = slash >= 0 ? input.substring(slash + 1) : input;
        int dot = base.lastIndexOf('.');
        if (dot < 0 || dot == base.length() - 1) {
            return null;
        }
        String candidate = base.substring(dot + 1).toLowerCase();
        if (candidate.matches("[a-z0-9]{1,10}")) {
            return "." + candidate;
        }
        return null;
    }

    private static String defaultExtension(ImmichType type) {
        return type == ImmichType.VIDEO ? "mp4" : "jpg";
    }

    /**
     * Deletes a cache file and its integrity sidecar, under the same lock as the swap. No-op for files the
     * cache manager does not own.
     *
     * <p>The lock is not what decides <em>whether</em> this may delete — {@link #cacheStillOurs} does. It is
     * what keeps a removal from being seen half-done: a sibling inspecting the name between the sidecar
     * unlink and the file unlink would find media bytes whose reference value has already vanished. The lock
     * is reentrant and {@link #removeFromCache} takes it too, so paths already holding it are unaffected.
     */
    private void deleteCachedFile(File file) {
        if (file == null || !MediaCacheManager.isOwnedMediaCacheFile(file)) {
            return;
        }
        downloadMutex.lock();
        try {
            MediaIntegrity.deleteSidecar(file);
            if (file.exists() && !file.delete()) {
                Log.w(TAG, "deleteCachedFile: could not delete " + file.getAbsolutePath());
            }
            // The header read out of these bytes goes with them. Both unlink routes need this line: the
            // ladder's rungs go through {@link #removeFromCache}, while the sweep that discards a degraded
            // source which turned out to be the original under another name comes through here — and now
            // that fallback artifacts are remembered too, that route was the one that could leave a probe
            // describing nothing. Removal rather than invalidation, because the name is the key: a file
            // deleted and later re-fetched lands under the same name with different bytes.
            probeByCacheName.remove(file.getName());
        } finally {
            downloadMutex.unlock();
        }
    }

    /**
     * Whether the bytes at {@code cacheFile} are still the ones this attempt wrote, judged by the sidecar
     * that names {@code digest}.
     *
     * <p>Why the lock alone does not cover this: the rotation worker and {@code media-prefetch} can be
     * fetching one asset at the same time, and a sibling can rename its part onto this name between our swap
     * and our failure-path unlink. An unlink keyed on the name alone then takes <em>their</em> freshly valid
     * cache away, and the {@code File} they handed the display path points at nothing. The sidecar is the
     * only per-landing token that exists — it is written with the digest of the attempt whose bytes are
     * under it — so a sidecar naming different bytes means somebody else owns that name now and our verdict
     * does not reach their file.
     *
     * <p>No sidecar, or an unreadable one, is answered as ours: the alternative would let an incompatible or
     * corrupt original stay cached merely because ownership could not be proved, and a redundant cached file
     * costs a re-fetch, never a wrong picture.
     */
    /**
     * Package-private as the seam {@code MediaManagerCyclingTest} uses to pin the sidecar rule directly;
     * driving a real sibling rename into place is not something a JVM test can schedule.
     */
    static boolean cacheStillOurs(File cacheFile, byte[] digest) {
        try {
            String stored = MediaIntegrity.readSidecar(cacheFile);
            if (stored == null || stored.equalsIgnoreCase(MediaIntegrity.toHex(digest))) {
                return true;
            }
            Log.w(TAG, "not deleting " + cacheFile.getName()
                    + ": its sidecar names another attempt's bytes");
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    /** The file an in-flight download is streaming into, named after the name it will be renamed onto. */
    private static File newPartFile(File cacheFile) {
        return new File(cacheFile.getParentFile(),
                cacheFile.getName() + PART_INFIX + partSequence.incrementAndGet());
    }

    /**
     * Declares a part as belonging to a transfer in flight. Package-private as the seam
     * {@code MediaManagerCyclingTest} uses to put two attempts on one cache name on disk without driving two
     * real downloads through a socket.
     *
     * <p><b>Keyed by the part's own path, never by the cache name it is streaming toward.</b> Two attempts can
     * be fetching one asset at once — the rotation worker and {@code media-prefetch} — and a key of
     * {@code cacheFile.getAbsolutePath()} means the second {@code put} silently replaces the first entry, so a
     * privacy deletion would unlink one part and let the other attempt rename its bytes into place. The value
     * is the same {@code File}: {@link #removePartFor} answers "which parts belong to this cache name" by
     * parsing each registered part's name, which is the one relation the key no longer has to carry.
     */
    static void registerPart(File part) {
        partsInFlight.put(part.getAbsolutePath(), part);
    }

    /**
     * Whether any transfer in flight is streaming toward {@code cacheFile}, which is how
     * {@link #removeFromCache} knows there is something to remove when nothing exists at that name yet.
     */
    static boolean hasPartFor(File cacheFile) {
        String cachePath = cacheFile.getAbsolutePath();
        for (File part : partsInFlight.values()) {
            File owner = cacheFileOfPart(part);
            if (owner != null && owner.getAbsolutePath().equals(cachePath)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Unregisters the part of the attempt that owns it, by its own path — so one attempt finishing can never
     * retire a sibling's registration.
     */
    private static void retirePart(File part) {
        partsInFlight.remove(part.getAbsolutePath());
    }

    private static void deletePart(File part) {
        if (part.exists() && !part.delete()) {
            Log.w(TAG, "download: could not delete part " + part.getAbsolutePath());
        }
    }

    /**
     * Unlinks <b>every</b> part currently streaming toward {@code cacheFile}. Callers hold
     * {@link #downloadMutex}.
     *
     * <p>This is the half of the swap guard that makes it mean anything: without it, a removal during a
     * transfer unlinks a file that does not exist yet, and the rename then lands the bytes anyway — turning a
     * privacy removal into a no-op with a completed download on top of it. Every, not first: with two
     * concurrent attempts at one name, deleting one of them still leaves the other free to land the bytes the
     * operator asked this frame to stop holding. Deletion paths only; an attempt finishing its own cleanup uses
     * {@link #retirePart}, which touches nothing but its own entry.
     */
    private static void removePartFor(File cacheFile) {
        String cachePath = cacheFile.getAbsolutePath();
        for (File part : partsInFlight.values()) {
            File owner = cacheFileOfPart(part);
            if (owner != null && owner.getAbsolutePath().equals(cachePath)
                    && partsInFlight.remove(part.getAbsolutePath(), part)) {
                deletePart(part);
            }
        }
    }

    /**
     * The cache file a part belongs to, or {@code null} when {@code candidate} is not a name this class
     * minted. Parsing the name rather than searching the registry because {@link #dropCachedAsset} walks the
     * directory and reaches a part directly, without ever naming the file it is streaming toward.
     */
    @Nullable
    private static File cacheFileOfPart(File candidate) {
        String name = candidate.getName();
        int infix = name.indexOf(PART_INFIX);
        if (infix <= 0) {
            return null;
        }
        return new File(candidate.getParentFile(), name.substring(0, infix));
    }

    /**
     * Deletes part files a previous process left behind, once per {@code MediaManager} — which, since one is
     * built per Activity, is once per launch.
     *
     * <p>Mandatory, not tidiness. A part's name is deliberately outside
     * {@link MediaCacheManager#isOwnedMediaCacheFile} — so eviction cannot pick a half-written download as a
     * victim — and {@link MediaCacheManager#ensureSpace} is the only sweep this app has, which together means
     * an orphan is invisible to every reclamation path forever. On a 4.8 GB partition this app's own cache
     * already fills, that is a permanent leak with no route to notice it. Called from a download, never from
     * the UI thread, and once per directory: it is a directory walk.
     */
    private void sweepPartFiles(File cacheDir) {
        if (cacheDir == null || !cacheDir.isDirectory()) {
            return;
        }
        File sweptFor = partSweepDir.get();
        if (sweptFor != null) {
            // Once per manager, whatever the directory named. A second cache dir is not a thing this app
            // does — mediaCacheDir can be re-assigned on an Activity recreation, but to the same
            // getCacheDir() — and a MediaManager is built per Activity, so "one sweep per manager" already
            // means "one sweep per launch". Falling through to re-walk a directory of thousands of files
            // before every download because the path object differs would make this the most expensive
            // thing a fetch does, and it is the walk, not the finding, that has to be bounded.
            return;
        }
        if (!partSweepDir.compareAndSet(null, cacheDir)) {
            return;   // another thread is sweeping right now
        }
        File[] children = cacheDir.listFiles();
        if (children == null) {
            // A transient failure must not spend the one sweep this process gets: hand the marker back so
            // the next download tries again, or a single unreadable listing disables the only reclamation
            // path an orphaned part ever has.
            partSweepDir.compareAndSet(cacheDir, null);
            return;
        }
        int swept = 0;
        for (File child : children) {
            // The registry is asked afresh per child, never snapshotted: a part created after a snapshot of
            // the values would be deleted out from under the transfer writing it. The question is cheap, the
            // map is a handful of entries, and this is the only place that could destroy a live download.
            if (child.isFile() && child.getName().contains(PART_INFIX)
                    && !partsInFlight.containsKey(child.getAbsolutePath()) && child.delete()) {
                swept++;
            }
        }
        if (swept > 0) {
            Log.i(TAG, "swept " + swept + " leftover download part(s) from " + cacheDir.getAbsolutePath());
        }
    }

    /**
     * Routes a removal request to the backend that owns the asset, and asks it to mark rather than
     * merely delete: {@code MediaCacheManager} has no idea what a service owes its users, and a delete
     * the next catalog build undoes would violate the clause it was meant to satisfy.
     */
    @Override
    public int forgetAssets(String backendId, @Nullable String assetKey) {
        String rawId = null;
        if (assetKey != null) {
            int colon = assetKey.indexOf(':');
            if (colon > 0) {
                String owner = assetKey.substring(0, colon);
                if (!owner.equals(backendId)) {
                    // A key is only meaningful with its own backend. Pasting a key from another source
                    // and reporting success would mark the wrong ledger and free the wrong bytes.
                    throw new IllegalArgumentException("asset key belongs to backend '" + owner
                            + "', not '" + backendId + "'");
                }
                rawId = assetKey.substring(colon + 1);
            } else {
                rawId = assetKey;
            }
        }
        int forgotten;
        // Held for the whole call: a removal that lands while a pool rebuild is swapping generations can
        // otherwise reach the backend being retired, whose ledger it then rewrites — and the replacement
        // never sees the mark.
        synchronized (generationLock) {
            MediaBackend backend = backendId == null ? null : backendById.get(backendId);
            if (backend == null) {
                Log.w(TAG, "forgetAssets: backend '" + backendId + "' is not in the current generation");
                return 0;
            }
            try {
                forgotten = backend.forget(rawId);
            } catch (Exception e) {
                Log.w(TAG, "forgetAssets: backend '" + backendId + "' failed", e);
                throw new IllegalStateException("backend '" + backendId + "' could not honour the request",
                        e);
            }
        }
        Log.i(TAG, "forgetAssets: backend '" + backendId + "' stopped holding " + forgotten
                + " asset(s)");
        return forgotten;
    }

    /** Guards the generation list and its id map against a swap racing a removal. */
    private final Object generationLock = new Object();

    /**
     * Deletes every cached file this backend's asset id accounts for — the original and its
     * {@code _fb} sibling — through {@link #removeFromCache(File)} so the ownership guards still apply.
     *
     * <p>The lookup is a prefix on an id the caller surfaced, never a glob over the directory: the ids
     * two backends produce can share an alphabet, and eviction driven by a pattern would let one
     * backend's privacy sweep destroy another's library.
     */
    @Override
    public int dropCachedAsset(String backendId, String rawId) {
        File dir = mediaCacheDir;
        if (dir == null || rawId == null || rawId.isEmpty()) {
            return 0;
        }
        int removed = 0;
        downloadMutex.lock();
        try {
            File[] children = dir.listFiles();
            if (children == null) {
                return 0;
            }
            for (File child : children) {
                String name = child.getName();
                if (name.startsWith(rawId + ".") || name.startsWith(rawId + "_fb.")) {
                    removeFromCache(child);
                    removed++;
                }
            }
        } finally {
            downloadMutex.unlock();
        }
        return removed;
    }

    /**
     * Mirrors {@link #dropCachedAsset(String,String)} — same mutex and {@link #removeFromCache(File)}
     * ownership path — with {@code MediaCacheManager}'s name pattern rather than an id prefix. The
     * caller supplies the real cache directory, so this works before the first rotation publishes one.
     * The walk includes owned part files and registered parts, never leaves {@code cacheDir}, and leaves
     * uploads and foreign names alone. A failed unlink throws rather than reporting a successful purge.
     *
     * <p>Counted only when the file is gone afterwards, sidecars included: an owned {@code .sha1}
     * sidecar is a target in its own right, orphan ones included, so a sidecar that survives its unlink
     * makes the clear fail rather than answer a successful purge with a file left on disk.
     */
    @Override
    public int clearMediaCache(File cacheDir) {
        if (cacheDir == null) {
            throw new IllegalArgumentException("media cache directory is required");
        }
        if (!cacheClearInFlight.compareAndSet(false, true)) {
            throw new IllegalStateException("a cache clear is already running");
        }
        try {
            return clearMediaCacheHeld(cacheDir);
        } finally {
            cacheClearInFlight.set(false);
        }
    }

    /** True when {@code file} is a {@code .sha1} sidecar of an owned media cache name. */
    private static boolean isOwnedSidecar(File file) {
        String name = file.getName();
        return name.endsWith(".sha1") && MediaCacheManager.isOwnedMediaCacheName(
                name.substring(0, name.length() - ".sha1".length()));
    }

    /** The walk itself, reached only with {@link #cacheClearInFlight} held by the caller. */
    private int clearMediaCacheHeld(File cacheDir) {
        final File dir = cacheDir.getAbsoluteFile();
        // The activity supplies getCacheDir() even before the first rotation publishes mediaCacheDir,
        // and removeFromCache's directory guard only bites when that field is set — so the walk needs
        // no assignment of its own. Writing mediaCacheDir here would be a web thread publishing the
        // rotation's cache directory as a side effect of a button press, for nothing.
        int removed = 0;
        downloadMutex.lock();
        try {
            // Any transfer that started before this point must refuse its final rename, even if it
            // registered its part after the directory snapshot was taken.
            cacheClearGeneration.incrementAndGet();
            if (!dir.exists()) {
                return 0;
            }
            if (!dir.isDirectory()) {
                throw new IllegalStateException("media cache is not a directory: " + dir);
            }
            File[] children = dir.listFiles();
            if (children == null) {
                throw new IllegalStateException("could not list media cache: " + dir);
            }
            Set<File> targets = new HashSet<File>();
            for (File child : children) {
                File owner = cacheFileOfPart(child);
                if (owner != null) {
                    // A part is owned when its eventual media name is owned, not by the part suffix.
                    if (MediaCacheManager.isOwnedMediaCacheName(owner.getName())) {
                        targets.add(owner.getAbsoluteFile());
                        targets.add(child.getAbsoluteFile());
                    }
                } else if (MediaCacheManager.isOwnedMediaCacheName(child.getName())) {
                    targets.add(child.getAbsoluteFile());
                }
                if (isOwnedSidecar(child)) {
                    // An owned sidecar is a target in its own right. Orphan ones — whose media file is
                    // already gone — would otherwise be debris the clear leaves behind, and a sidecar
                    // whose unlink fails after its media file went must be seen by the verification
                    // below rather than let the route answer ok:true.
                    targets.add(child.getAbsoluteFile());
                }
            }
            // A registered part need not have been created yet, and therefore need not appear in the
            // directory snapshot. Unregister it through removeFromCache so its later rename is refused.
            for (File part : partsInFlight.values()) {
                File owner = cacheFileOfPart(part);
                File parent = part.getParentFile();
                if (owner != null && parent != null
                        && parent.getAbsolutePath().equals(dir.getAbsolutePath())
                        && MediaCacheManager.isOwnedMediaCacheName(owner.getName())) {
                    targets.add(owner.getAbsoluteFile());
                    targets.add(part.getAbsoluteFile());
                }
            }
            Set<String> existed = new HashSet<String>();
            for (File target : targets) {
                if (target.exists()) {
                    existed.add(target.getAbsolutePath());
                }
            }
            for (File target : targets) {
                if (isOwnedSidecar(target)) {
                    // removeFromCache refuses a sidecar name — it is not an owned media name — so the
                    // media file's own removal takes the sidecar with it, and an orphan sidecar, which
                    // has no media file to take it, is unlinked here directly. The result is left to the
                    // verification pass below rather than swallowed here.
                    target.delete();
                } else {
                    removeFromCache(target);
                }
            }
            for (File target : targets) {
                if (target.exists()) {
                    // removeFromCache is best-effort for the rotation ladder. The operator-facing clear
                    // must not turn an unlink failure into a successful purge.
                    throw new IllegalStateException("could not delete cached file " + target);
                }
                if (existed.contains(target.getAbsolutePath())) {
                    removed++;
                }
            }
        } finally {
            downloadMutex.unlock();
        }
        return removed;
    }

    @Override
    public void removeFromCache(final File file) {
        if (file == null) {
            return;
        }
        // A download still streaming has no file under its final name yet, only a registered part, and the
        // removal still has to reach it: otherwise a privacy delete that lands mid-transfer unlinks nothing
        // and the rename at the end of the transfer puts the bytes back. So "is there anything by this name"
        // is asked of the name and the registry, not of the disk.
        File partOwner = cacheFileOfPart(file);
        boolean fileIsPart = partOwner != null;
        if (!file.isFile() && !fileIsPart && !hasPartFor(file)) {
            return;
        }
        // The cache dir changes per-activity in theory; only remove from the dir we know about. A bare
        // relative name has no parent at all, and File.getParentFile() answers that with null rather than
        // throwing something readable — this runs on the UI thread, so the refusal has to be a log line.
        File parent = file.getParentFile();
        if (mediaCacheDir != null && (parent == null
                || !parent.getAbsolutePath().equals(mediaCacheDir.getAbsolutePath()))) {
            Log.i(TAG, "removeFromCache: refusing, " + file + " not in " + mediaCacheDir);
            return;
        }
        // The name, not the file: while a download streams, nothing exists at this path yet and the only
        // question is whether the name is one this cache owns. isOwnedMediaCacheFile() answers that with
        // "is it on disk", which would refuse exactly the removal this branch is here for.
        if (!fileIsPart && !MediaCacheManager.isOwnedMediaCacheName(file.getName())) {
            Log.i(TAG, "removeFromCache: refusing, " + file + " not owned media cache file");
            return;
        }

        try {
            downloadMutex.lock();
            if (fileIsPart) {
                // Somebody named the part directly — dropCachedAsset walks the cache directory, and a part
                // lies next to the media name it is streaming toward, matched by the same id prefix. The
                // ownership regex above does not describe a name this class minted, so the branch that does
                // not need it is the one that works. Dropping the registry entry first means the attempt that
                // owns these bytes sees them gone at its swap and refuses to land them — keyed by the part's
                // own path, which is what registerPart stores.
                partsInFlight.remove(file.getAbsolutePath(), file);
                if (file.exists() && !file.delete()) {
                    Log.w(TAG, "removeFromCache: could not delete part " + file.getAbsolutePath());
                }
            } else {
                removePartFor(file);
                MediaIntegrity.deleteSidecar(file);
                // These bytes are going away, so what was read out of them goes too: the probe cache is
                // keyed by this name, and an entry left behind would describe a file that no longer exists
                // until the ceiling happened to sweep it. Outside the mutex, because the map is concurrent
                // and a removal here must never be able to wait on a socket for the sake of a cache miss.
                probeByCacheName.remove(file.getName());
                if (file.exists() && !file.delete()) {
                    Log.w(TAG, "removeFromCache: could not delete " + file.getAbsolutePath());
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "removeFromCache: " + file.getAbsolutePath(), e);
        } finally {
            downloadMutex.unlock();
        }
    }

    /**
     * True when {@code file} is a complete local media file the rotation pipeline would reuse
     * as a cache hit: non-empty and digest-matching when an integrity sidecar exists. The
     * fallback path uses this to replay a failed video's original instead of re-downloading
     * the same bytes through the backend's fallback stream.
     */
    public boolean isUsableLocalVideo(File file) {
        return MediaIntegrity.isCacheFileUsable(file, null, null);
    }

    /** Paths the cache manager must never evict while a download is reserving space. */
    private Set<String> protectedCachePaths(File extra) {
        Set<String> paths = new HashSet<>();
        if (currentPlaybackPath != null) {
            paths.add(currentPlaybackPath);
        }
        if (extra != null) {
            paths.add(extra.getAbsolutePath());
        }
        return paths;
    }

    // ---------------------------------------------------------------- asset-key operations

    /**
     * Shows a preview thumbnail (image) or a /video/playback stream (video) for an asset whose
     * original failed to display. This is the second and last attempt: a backend with no
     * fallback source, or a fallback that cannot be fetched, flags the asset as incompatible.
     */
    @Override
    public void displayThumbnailAsset(Activity activity, String assetKey, boolean isVideo) {
        displayFallbackSource(activity, assetKey, isVideo, true, false);
    }

    /**
     * The same rung, for a descent that happened because the rung above put <b>nothing</b> on the
     * panel rather than because it was refused.
     *
     * <p>The distinction decides what a dead end here means. A clip that decoded to no pixels is a
     * fact about this device's decoder, so running out of rungs records render-silence and shows the
     * still preview, and never reaches the server. A clip that was refused is a verdict on the file,
     * and gets the tag. Only the last rung can tell them apart, which is why the caller says so.
     */
    public void displayThumbnailAsset(Activity activity, String assetKey, boolean isVideo,
                                      boolean silentDescent) {
        displayFallbackSource(activity, assetKey, isVideo, true, silentDescent);
    }

    /**
     * @param tagOnDeadEnd false when the asset reaching this rung is not evidence about the file. The
     *                     ladder's own terminal rung passes true; the render-silent still passes false,
     *                     because a frame that produced no pixels has already been judged by this
     *                     device once and a server that cannot answer with a preview is not the user's
     *                     problem to be tagged for.
     * @param silentDescent the descent that arrived here left its rung because that rung put <b>nothing</b>
     *                      on the panel rather than because it was refused. Every dead end below folds it
     *                      into its own tag decision (one {@code mayTag}), because "the preview would not
     *                      arrive" and "the server has no preview" are statements about the server, and a
     *                      clip that was painting a lap ago has already been failed by this device, not by
     *                      its own bytes.
     */
    private void displayFallbackSource(final Activity activity, final String assetKey,
                                       final boolean isVideo, final boolean tagOnDeadEnd,
                                       final boolean silentDescent) {
        final String key = assetKey;
        // Read on the caller's thread: currentAsset belongs to the rotation, and this Runnable is free
        // to run after it has moved on. A stale reference costs nothing — the key comparison below is
        // what decides whether it describes this asset.
        final MediaAsset held = currentAsset;
        new Thread(new Runnable() {
            @Override
            public void run() {
                MediaBackend backend = backendForKey(key);
                if (backend == null) {
                    Log.w(TAG, "displayFallbackSource: no backend for asset " + key);
                    return;
                }
                // A descent that nobody refused says nothing about the file, whichever door it reaches.
                // `tagOnDeadEnd` is the ladder's tag authority, and until now it was the ONLY test at three
                // of these four doors — so a clip that had been painting and then stalled could still be
                // written up as `EO1_INCOMPATIBLE` in the operator's library because the server would not
                // name a preview, or because the preview's bytes would not arrive. Both of those are facts
                // about a server and a wire, and AGENTS.md already rules a failure with a cause out of the
                // asset-verdict path for exactly this reason. The fourth door,
                // `finishWithoutDistinctSource`, keeps its own reading: it is the designed render-silent
                // dead end and it branches on `silentDescent` itself. Withholding both verdicts here means
                // the next rotation tries these bytes again, which is the direction this repo takes whenever
                // the alternative is retiring something healthy on a guess.
                final boolean mayTag = tagOnDeadEnd && !silentDescent;
                MediaAsset asset = fallbackAssetFor(key, isVideo, held);
                MediaSource source;
                try {
                    source = backend.resolveThumbnailFallback(asset);
                } catch (Exception e) {
                    Log.w(TAG, "displayFallbackSource: " + key, e);
                    postDebugInformation("Thumbnail", "Failed to get thumbnail for asset: " + key, key);
                    if (mayTag) {
                        tagAssetAsIncompatible(key);
                    }
                    return;
                }
                if (hasNoDistinctFallback(key, asset, source, isVideo, noTranscodeVideoKeys)) {
                    // `mayTag`, not `tagOnDeadEnd`: one authority decides whether a dead end may speak for
                    // the file, so a future door cannot reintroduce the split this comment block is about.
                    finishWithoutDistinctSource(activity, key, asset, activity.getCacheDir(), isVideo,
                            mayTag, silentDescent, "not fetching a second copy");
                    return;
                }
                if (source == null || source.opener == null) {
                    Log.i(TAG, "displayFallbackSource: backend '" + backend.getId()
                            + "' has no fallback for " + key);
                    // Not the render-silent door either: there is no still preview to substitute, so
                    // recording the verdict would retire the clip for the process while showing it as
                    // nothing. AGENTS.md documents this rung as a dead end that stays visible in the log
                    // only, retried next cycle — and that is what a withheld tag leaves behind.
                    if (mayTag) {
                        tagAssetAsIncompatible(key);
                    }
                    return;
                }
                try {
                    mediaCacheDir = activity.getCacheDir();
                    final File cacheDir = mediaCacheDir;
                    File thumbnail = acquireRemoteFile(asset, source, cacheDir);
                    if (thumbnail != null) {
                        requireCacheFile(thumbnail);
                    }
                    // The probe is the cheap way to avoid a fallback that is only a copy of the
                    // original; this is the guarantee that one does not survive when the probe could
                    // not answer — and, on this path, when acquireRemoteFile handed back a duplicate
                    // an earlier run had already cached, which it compares against nothing.
                    if (thumbnail != null && source.isVideoPlayback() && asset.sizeBytes != null
                            && thumbnail.length() == asset.sizeBytes.longValue()) {
                        finishWithoutDistinctSource(activity, key, asset, cacheDir, isVideo,
                                mayTag, silentDescent, "the fetched copy is the original");
                        return;
                    }
                    final File shown = thumbnail;
                    activity.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            MediaManagerListener mediaManagerListener = listener.get();
                            if (mediaManagerListener == null) {
                                return;
                            }
                            if (shown != null && !shown.isFile()) {
                                Log.w(TAG, "displayFallbackSource: " + key + " was cleared before its handoff;"
                                        + " retrying on the next rotation without tagging it");
                                return;
                            }
                            if (isVideo) {
                                mediaManagerListener.displayFallbackVideo(shown, key);
                            } else {
                                mediaManagerListener.displayFallbackPicture(shown, key);
                            }
                        }
                    });
                } catch (Exception e) {
                    // Includes a caused MediaDownloadFailedException: the preview's bytes did not arrive,
                    // which is the wire talking, not the clip.
                    Log.w(TAG, "displayFallbackSource: " + key, e);
                    postDebugInformation("Thumbnail", "Failed to get thumbnail for asset: " + key, key);
                    if (mayTag && e instanceof MediaDownloadFailedException
                            && e.getCause() == null) {
                        // Only a cause-less asset verdict may reach the server. A caused download or
                        // filesystem failure is somebody else's deletion or a wire problem; retry it.
                        tagAssetAsIncompatible(key);
                    }
                }
            }
        }, "thumbnail-" + key).start();
    }

    /**
     * Whether this asset's video is known to put nothing on this device's screen. True only for the
     * life of the process; a restart re-judges it from the pixels.
     */
    public boolean isRenderSilent(String assetKey) {
        return assetKey != null && renderSilentVideoKeys.contains(assetKey);
    }

    /**
     * Records that a video produced no frame at every rung of the ladder. Never tags anything — see
     * {@link #renderSilentVideoKeys} for why this verdict is different from the rest.
     *
     * @return true the first time this key is recorded, so the caller can log once and skip otherwise
     */
    public boolean noteRenderSilent(String assetKey) {
        if (assetKey == null) {
            return false;
        }
        if (!renderSilentVideoKeys.add(assetKey)) {
            return false;
        }
        Log.w(TAG, "noteRenderSilent: " + assetKey + " put nothing on screen at every rung; showing its"
                + " still preview instead (not tagging it — this says nothing about the file, and is"
                + " forgotten on restart)");
        postDebugInformation("video", "render-silent " + assetKey, assetKey);
        return true;
    }

    /**
     * Whether this asset was shown as a still after a runtime freeze — a refusal of the tag, nothing more.
     */
    public boolean isStillSubstituted(String assetKey) {
        return assetKey != null && stillSubstitutedKeys.contains(assetKey);
    }

    /**
     * Refuses the server tag for an asset that <em>had</em> been putting frames on the panel and then
     * stopped, without retiring the file. The freeze path's record: see {@link #stillSubstitutedKeys} for why
     * {@link #noteRenderSilent} is the wrong verb here, and {@link #tagAssetAsIncompatible} for the gate that
     * makes this set load-bearing rather than cosmetic.
     *
     * @return true the first time this key is recorded, so the caller states it once
     */
    public boolean noteStillSubstituted(String assetKey) {
        if (assetKey == null) {
            return false;
        }
        if (!stillSubstitutedKeys.add(assetKey)) {
            return false;
        }
        Log.i(TAG, "noteStillSubstituted: " + assetKey + " painted, then stopped compositing; shown as its"
                + " still for this cycle and retried next one — nothing concluded about the file, and the"
                + " backend will not be tagged for it this process");
        // No debug-board row here on purpose: the board row belongs to the refusal, in
        // tagAssetAsIncompatible, which is the door an operator would otherwise have to trust was closed.
        // Two rows for one episode would also disagree about which event was being reported.
        return true;
    }

    /** Displays a render-silent video as its still preview. Idempotent; records nothing. */
    public void showRenderSilentStill(Activity activity, String assetKey) {
        displayFallbackSource(activity, assetKey, false, false, false);
    }

    /**
     * The ladder has run out on a video whose degraded source is the original under another name.
     *
     * <p>The rung is genuinely spent — routing is content-deterministic, so the same bytes reach the
     * same player that just declined to draw them — but what that <em>means</em> depends on the rung
     * above. Arrived at after a clip put no pixels on the panel, this is the device failing, and the
     * asset is remembered as render-silent and shown as a still, exactly as the paint watchdog would
     * have concluded after spending a download to observe it. Arrived at after an explicit refusal, it
     * is the file's verdict and the tag is the only channel the operator has. Getting this backwards
     * writes {@code EO1_INCOMPATIBLE} into a real library for a clip the frame merely cannot draw, and
     * makes the clip retry as video forever instead of showing its preview.
     */
    private void finishWithoutDistinctSource(Activity activity, String key, MediaAsset asset,
                                            File cacheDir, boolean isVideo, boolean tagOnDeadEnd,
                                            boolean silentDescent, String why) {
        noTranscodeVideoKeys.add(key);
        // The display side of the sweep the acquisition path cannot reach: a duplicate this build or
        // an older one left in the cache is removed here, not merely skipped.
        discardByteIdenticalFallback(asset, cacheDir);
        Log.i(TAG, "displayFallbackSource: " + key + " has no degraded source distinct from its"
                + " original (" + why + ")");
        if (silentDescent && isVideo) {
            // A clip that had been painting and then stopped is already in the refusal set — stated by the
            // freeze rung, which is the only place that knows it painted. Such a key is not promoted to a
            // retirement here, because this door cannot tell the two silences apart and the freeze's answer
            // ("the ladder ran out, nothing was refused, and the file was working a minute ago") is not a
            // verdict that suppresses every later attempt for the process.
            if (!isStillSubstituted(key)) {
                noteRenderSilent(key);
            }
            showRenderSilentStill(activity, key);
            return;
        }
        if (tagOnDeadEnd) {
            tagAssetAsIncompatible(key);
        }
    }

    /**
     * Marks an asset with the backend's incompatible tag (Immich: find-or-create
     * EO1_INCOMPATIBLE). Local backends no-op. No-op for unknown keys.
     *
     * <p>Called only after both the original and the fallback source failed to display, and
     * repeated on every rotation that fails: the tag exists to surface the asset in the Immich
     * UI for the operator to fix (regenerate its thumbnails) or take out of the frame's albums,
     * so a stale tag must never retire an asset the app would happily show again. The app does
     * not read this tag back as a filter, and re-tagging an already-tagged asset is a no-op
     * server-side.
     */
    @Override
    public void tagAssetAsIncompatible(final String assetKey) {
        if (isStillSubstituted(assetKey)) {
            // The freeze case: the tag is refused without retiring the clip, because a file that was drawing
            // a lap ago has not been failed by this device — its compositor has. See the set's javadoc for
            // why this cannot be folded into the render-silent gate below: the two differ in exactly the one
            // consequence that matters to the wall, whether the next rotation tries these bytes again.
            Log.i(TAG, "tagAssetAsIncompatible: " + assetKey + " froze mid-play on this device; refusing the"
                    + " tag and leaving the asset in the video rotation");
            postDebugInformation("Incompatible", "skipped " + assetKey
                    + " — froze after painting; tag refused, asset retried next cycle", assetKey);
            return;
        }
        if (isRenderSilent(assetKey)) {
            // Refused on purpose, and checked here rather than at each call site because this is the
            // one verdict that must never reach the server. A render-silent clip is displayed as its
            // still preview from here on, and that still is itself displayed through the ladder's
            // terminal rung — so without this gate, a preview Glide cannot decode would tag an asset
            // whose video this device merely failed to draw, on every rotation that reaches it.
            Log.i(TAG, "tagAssetAsIncompatible: " + assetKey + " is held as render-silent on this"
                    + " device, not incompatible with it; leaving the backend untagged");
            postDebugInformation("Incompatible", "skipped " + assetKey
                    + " — render-silent verdict, deliberately never tagged", assetKey);
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                MediaBackend backend = backendForKey(assetKey);
                if (backend == null) {
                    Log.w(TAG, "tagAssetAsIncompatible: no backend for asset " + assetKey);
                    postDebugInformation("Incompatible", "No backend for asset: " + assetKey, assetKey);
                    return;
                }
                try {
                    backend.markIncompatible(assetFromKey(assetKey, false));
                    Log.i(TAG, "tagAssetAsIncompatible: flagged " + assetKey + " in backend '"
                            + backend.getId() + "'");
                } catch (Exception e) {
                    // Reported through the listener, so it reaches /logs and eo1-app.log and not
                    // only the 13-minute logcat buffer: a tag the server refused is otherwise
                    // indistinguishable from an asset that never needed one.
                    //
                    // Subject-named, and this is the case that forced the whole rule: this line is written
                    // from the tag thread whenever the backend finally answers, which can be a rotation or
                    // several after the asset left the panel. Attributing it by when it arrives would print
                    // "Incompatible: could not flag <gone asset>" over whatever is up now — the exact false
                    // present tense this is all meant to prevent, arriving through a door no ordering rule
                    // could watch, because nothing in the display path knows this write is coming.
                    Log.w(TAG, "tagAssetAsIncompatible: " + assetKey, e);
                    postDebugInformation("Incompatible", "could not flag " + assetKey + " in '"
                            + backend.getId() + "': " + e, assetKey);
                }
            }
        }, "tag-incompatible-" + assetKey).start();
    }

    private MediaBackend backendForKey(String key) {
        if (key == null) {
            return null;
        }
        int colon = key.indexOf(':');
        if (colon <= 0) {
            return null;
        }
        return backendById.get(key.substring(0, colon));
    }

    /**
     * Whether the display path's degraded source is worth fetching at all.
     *
     * <p>A server with nothing transcoded answers {@code /video/playback} with the original's own
     * bytes, so the "degraded" source can be a second copy of the file whose display just failed — the
     * same trap {@link #acquireResolvedFallback} refuses on the acquisition path, which could not
     * reach this one while the record built from a key carried no size. Refusing it is not a softer
     * verdict: the asset still lands on the ladder's dead-end branch, having failed to display rather
     * than having failed to download.
     *
     * <p>The remembered mark is a stand-in for a probe that could not answer, and nothing more: when
     * this call <em>can</em> compare sizes, the comparison wins, both ways. A mark that outranked a
     * fresh answer would suppress a transcode the operator produced yesterday until the frame was
     * power-cycled — and metadata is the one thing in this pipeline that is allowed to be stale.
     *
     * <p>The mark applies to video-shaped calls only. A still preview is always a different artifact,
     * and honouring it on an image-shaped call would leave a render-silent clip showing nothing at all.
     */
    static boolean hasNoDistinctFallback(String key, MediaAsset asset, MediaSource source,
                                         boolean isVideo, Set<String> alreadyKnown) {
        if (source == null) {
            return false;
        }
        boolean comparable = source.isVideoPlayback()
                && source.expectedBytes != null && asset.sizeBytes != null;
        if (comparable) {
            return source.expectedBytes.longValue() == asset.sizeBytes.longValue();
        }
        return isVideo && alreadyKnown.contains(key);
    }

    /**
     * What {@link #assetFromKey} can rebuild from a key alone, enriched with the byte size and file
     * names that only the asset still in hand carries.
     *
     * <p>The display path has no pool record to look at, and every guard that refuses a degraded source
     * which is really a second copy of the original compares against {@code sizeBytes} — so with a bare
     * {@code assetFromKey} record they are structurally incapable of firing here, and an Immich with
     * nothing transcoded gets fetched in full twice.
     *
     * <p>{@code type} stays the caller's rather than the asset's, deliberately: {@code isVideo} is what
     * selects the endpoint and the {@code _fb} extension, and {@link #showRenderSilentStill} passes
     * false for a video on purpose — handing a render-silent clip its own VIDEO record would ask the
     * server for the playback stream that just produced no pixels, under a different cache name.
     */
    static MediaAsset fallbackAssetFor(String key, boolean isVideo, MediaAsset held) {
        MediaAsset minimal = assetFromKey(key, isVideo);
        if (held == null || !key.equals(held.key())) {
            return minimal;
        }
        return new MediaAsset(minimal.id, minimal.backendId, minimal.type, held.durationMs,
                held.checksum, held.originalFileName, held.originalPath, held.sizeBytes,
                held.localPath, held.width, held.height);
    }

    /** Rebuilds the minimal record a fallback/tagging call needs from an opaque asset key. */
    private static MediaAsset assetFromKey(String key, boolean isVideo) {
        int colon = key.indexOf(':');
        String rawId = colon > 0 ? key.substring(colon + 1) : key;
        String backendId = colon > 0 ? key.substring(0, colon) : "";
        return new MediaAsset(rawId, backendId, isVideo ? MediaType.VIDEO : MediaType.IMAGE,
                -1, null, null, null, null, null, 0, 0);
    }

    /**
     * Publishes a diagnostic that describes one asset, naming which.
     *
     * <p>The subject is not decoration. These verdicts are written on the manager's own threads, so they
     * land both <em>before</em> the asset they name reaches the panel (a routing or thumbnail verdict on
     * the way to a display) and <em>after</em> it has left — {@code Incompatible}'s "could not flag" line
     * is emitted when a backend tag call finally fails, which can be a whole rotation later. Nothing that
     * runs on a schedule can be ordered correctly by where its write sits in the code, so each one carries
     * the asset it is about and the board decides visibility from the panel. The durable log still gets
     * every line either way.
     *
     * @param subjectKey the asset this line describes
     */
    private void postDebugInformation(String key, String value, String subjectKey) {
        MediaManagerListener mediaManagerListener = listener.get();
        if (mediaManagerListener != null) {
            mediaManagerListener.debugInformationProvided(new DebugInformation(key, value, subjectKey));
        }
    }

    // ---------------------------------------------------------------- misc accessors

    /** Last successfully displayed asset, or null before the first display. */
    public MediaAsset getCurrentAsset() {
        return currentAsset;
    }

    /** Duration in ms of a previously-shown video, or -1 when unknown. */
    /**
     * Probes an original's header once, remembers what it said for the display path, and returns the probe
     * for the caller's own gates. Null for anything that is not a video.
     */
    @Nullable
    private VideoHeaderProbe.Probe rememberVideoFacts(MediaAsset asset, File cacheFile) {
        if (asset.type != MediaType.VIDEO) {
            return null;
        }
        VideoHeaderProbe.Probe probe = VideoHeaderProbe.probe(cacheFile);
        // An unanswered probe is returned but not remembered: probe() answers a missing or truncated file
        // with a sentinel rather than null, and caching that would let a file that vanished mid-write have
        // its nothing remembered — the one thing that would make this cache able to change an answer, which
        // the field's javadoc promises it cannot. A later display re-probes and may find the bytes back.
        if (probe != null && cacheFile != null && probe.answered()) {
            if (probeByCacheName.size() >= PROBE_CACHE_ENTRIES) {
                // Not an LRU, deliberately: see the field. A miss re-reads a header; a leak costs heap on the
                // one partition of memory this app has to share with a decoder.
                probeByCacheName.clear();
            }
            probeByCacheName.put(cacheFile.getName(), probe);
        }
        return probe;
    }

    /**
     * The header probe taken for {@code cacheFile} when it was acquired, or null if nothing probed it. Read
     * from the UI thread, which is the whole point: the display path asks instead of re-opening the file. A
     * probe is immutable value data, so handing the same object to two callers changes nothing.
     *
     * <p>The argument is a file and not an asset key, and that is the whole of why this method can be trusted
     * for a clip at any rung: {@code _fb.mp4} and {@code .mp4} are different bytes and are asked about
     * separately. A caller holding only an asset could not use this, and should re-probe rather than guess.
     */
    @Nullable
    public VideoHeaderProbe.Probe cachedVideoProbe(@Nullable File cacheFile) {
        if (cacheFile == null) {
            return null;
        }
        return probeByCacheName.get(cacheFile.getName());
    }

    /**
     * The cached artifact named {@code name}, or null when there is no such thing to serve.
     *
     * <p>Nothing here resolves an asset key, opens a backend, or fetches a byte: the file must already be
     * on disk in this generation's media cache, because the caller is a page asking to look at what the
     * frame already has. Two bounds make that safe rather than an arbitrary-read primitive, and neither is
     * invented for this route — {@link MediaCacheManager#isOwnedMediaCacheName} is the same existence-free
     * ownership test eviction and privacy deletion already use, and its hex/UUID pattern cannot contain a
     * slash or a {@code ..}, so there is no name to escape <em>into</em> a path. The second is the
     * directory: the lookup is inside {@code mediaCacheDir} and nowhere else, which is the check
     * {@link #removeFromCache} already applies before unlinking.
     *
     * <p>Part files (a download still streaming) are not served: they are not owned cache names, and half
     * a file rendered as a preview would look like corrupt media rather than an in-flight transfer.
     */
    @Nullable
    public File cachedMediaFile(@Nullable String name) {
        if (!MediaCacheManager.isOwnedMediaCacheName(name)) {
            return null;
        }
        File dir = mediaCacheDir;
        if (dir == null) {
            // Before the first rotation there is no cache directory published, and guessing one would
            // be a path this method was not given.
            return null;
        }
        File f = new File(dir, name);
        return f.isFile() ? f : null;
    }

    public int getVideoDurationMs(String assetKey) {
        if (assetKey == null) {
            return -1;
        }
        Integer ms = videoDurationMsByKey.get(assetKey);
        return ms != null ? ms : -1;
    }

    /**
     * Assets the rotation has not reached yet in THIS pass — a position in the cycle, never the size of
     * the library. A pool of 40,000 with 3 left answers 3, and an exhausted-but-healthy pool answers 0,
     * which is the difference between a thin library and a frame rotating normally.
     *
     * <p>It used to be called {@code rotationListSize()}, which described none of this and made the
     * eleven assertions below it read as pool sizes; the name is the thing that was wrong, so the method
     * is renamed rather than annotated. The {@code /state} key it fills is still {@code media.rotationAssets}
     * — a published field name, changed only with the docs that describe it — and the durable dump calls
     * the same value {@code remainingThisPass}, which is the honest word for it.
     *
     * <p>{@code poolCursor} belongs to the rotation worker and is not {@code volatile}, so a read from
     * one of {@code WebServer}'s threads — which is what fills {@code /state}, and the dump — may answer
     * a little behind the rotation. That is what a report wants anyway: a lagging position is still a
     * position, where the pool's total is not.
     */
    public int rotationRemainingInPass() {
        return Math.max(0, pool.size() - poolCursor);
    }

    /** Assets in the rotation pool, from the concurrent key set. Safe to call from any thread. */
    public int poolKeyCount() {
        return poolKeys.size();
    }


    /**
     * Whether at least one catalog pass has run to completion, so an empty pool means <em>nothing to
     * show</em> rather than <em>still asking</em>.
     *
     * <p>{@link #rebuildPool} clears {@code poolKeys} before it starts fetching and sets the
     * fingerprint only when the pass finishes, so between those two moments the count is 0 for a pool
     * that is merely in flight — and a fetch that hangs with the link up keeps it there indefinitely.
     * A caller that treats 0 as an answer would hold a frame's recovery on a question it never got an
     * answer to. Same rule this file already applies to an absent asset key: an unknown is not a
     * measurement.
     */
    public boolean catalogPassCompleted() {
        return !currentConfigurationFingerprint.isEmpty();
    }

    // Merged with main, which added this accessor alongside a `poolRemaining()` wrapper whose body was
    // `return rotationListSize();`. The wrapper is the half that is not carried, and not because nothing
    // called it -- main called it from the durable dump's `remainingThisPass=` line, and from
    // `rotationAssets` through the name it wrapped. Both sites now read rotationRemainingInPass().
    // Keeping the wrapper would have put two names back on one number, which is exactly the ambiguity
    // 920de70 removed; deleting the call without resolving those two lines would not have compiled.

    /** How far the current cycle has walked past dead web pages. */
    public int webFallbackDepth() {
        return webFallbackDepth;
    }

    /** Acquire failures in the tail of the current sweep. */
    public int acquireFailureRun() {
        return acquireFailureRun;
    }

    /** Acquire failures since the process started. */
    public long acquireFailureCount() {
        return acquireFailureCount;
    }

    public long lastAcquireFailureAtMs() {
        return lastAcquireFailureAtMs;
    }

    /** Pool rebuilds that raised since the process started. */
    public int rebuildFailureCount() {
        return rebuildFailureCount;
    }

    /**
     * Per-backend account of the last catalog fetch, newest answer wins. Keys are backend ids from
     * configuration, so this names a host only as the operator already named it.
     */
    public java.util.Map<String, String> backendFetchRecords() {
        return new java.util.LinkedHashMap<>(backendLastFetch);
    }

    /**
     * The five verdict sets, as counts. Keys are deliberately withheld: a library of 40 000 assets
     * would otherwise spend half a report's budget listing uuids, and the number is what answers
     * "has this frame quietly given up on a slice of the library". Counts only is also what keeps a
     * throughput, bitrate or crop verdict — a statement about this decoder, or about this
     * panel, never about the user's files — from reading like one.
     */
    public String verdictCounts() {
        return "incompatible=" + knownIncompatibleKeys.size()
                + " tooDemanding=" + tooDemandingVideoKeys.size()
                + " needsUpscale=" + upscaledVideoKeys.size()
                // Distinct from noTranscode below, and the difference is the whole point: this one
                // says a transcode exists and was declined for being bigger, the other says none was
                // found. An operator comparing two frames must not read them as the same state.
                + " declinedLarger=" + declinedLargerTranscodes
                + " noTranscode=" + noTranscodeVideoKeys.size()
                + " renderSilent=" + renderSilentVideoKeys.size();
    }

    private void noteBackendFetch(String backendId, String status, int count, String detail) {
        backendLastFetch.put(backendId, status + " at "
                + DiagnosticsReport.localTime(System.currentTimeMillis())
                + " — " + detail + ", " + count + " asset(s)");
    }

    /** Keeps one exception message from out-growing the record it belongs to. */
    private static String clampFetchDetail(String s) {
        if (s == null) {
            return "";
        }
        String one = s.replace('\n', ' ').replace('\r', ' ').trim();
        return one.length() <= 200 ? one : one.substring(0, 200) + "...";
    }

    /**
     * Whether any download is in flight right now. The progress bar's visibility is decided against
     * this on the UI thread, because a byte event that cleared the gate below is already off the
     * thread that raised the count, and can therefore arrive after the close that follows it.
     */
    public boolean isDownloadInFlight() {
        return activeDownloads.get() > 0;
    }

    @Override
    public void clientProgressUpdates(long bytesRead, long contentLength, boolean done,
                                      @Nullable HttpUrl url) {
        // Whose body this is, decided before anything else: the interceptor is bound per HTTP client rather
        // than per acquisition, so prefetches, size probes, thumbnails and paged listings all arrive here
        // with fractions of their own. See barTransfer for why thread identity is the honest key.
        Object mine = READING_TRANSFER.get();
        if (mine != null && barTransfer.get() == null) {
            barTransfer.compareAndSet(null, mine);
        }
        if (!barReportsTransfer(barTransfer.get(), mine)) {
            // Either this thread is not draining a counted body at all, or it lost the window to the
            // transfer that claimed it first — including the race where two counted threads both found the
            // window empty: the loser reports nothing, so a second denominator never enters the fill.
            return;
        }
        ApiServiceGenerator.ProgressListener progressListener = downloadProgressListener.get();
        if (progressListener != null) {
            progressListener.clientProgressUpdates(bytesRead, contentLength, done, url);
        }
    }

    /**
     * Whether an event drained by {@code mine} may move the bar while {@code owner} holds it.
     *
     * <p>Extracted because the rule is the whole product and each of its two halves has been reported as a
     * bug: an uncounted body reports nothing ({@code null} matches nothing, not even an empty window —
     * otherwise a prefetch's or a login's ramp would speak whenever nothing else had claimed the bar), and a
     * counted peer never displaces the incumbent. A bar that reports one denominator cannot go backwards;
     * one that reports whoever shouted last can, and did.
     */
    static boolean barReportsTransfer(@Nullable Object owner, @Nullable Object mine) {
        return mine != null && owner == mine;
    }

    /**
     * Forwards the end of the download window to the Activity, ungated — the byte events above are gated on
     * <em>attribution</em> (only the transfer holding the bar reports), and by the time a close arrives that
     * transfer's token is no longer the owner, so a gate on either test would drop the one fact this event
     * carries. Dropping it is what left a bar on screen forever.
     *
     * <p>Nothing calls this yet — the close is raised below, where the count is retired. It exists
     * because {@link MediaManager} is a {@code ProgressListener} to its own backends, so it must
     * answer whatever they can be told to report.
     */
    @Override
    public void downloadCycleClosed() {
        ApiServiceGenerator.ProgressListener progressListener = downloadProgressListener.get();
        if (progressListener != null) {
            progressListener.downloadCycleClosed();
        }
    }

    /**
     * Retires one in-flight download and, when it was the last, tells the listener to clear whatever
     * it shows for a transfer.
     *
     * <p>This, not {@code done}, is the close a display can rely on. {@code done} comes only from a
     * read that returns -1, so a body that ends any other way — a socket timeout, a reset, the write
     * failing — never produces one, and a bar waiting for it keeps its last partial percent until
     * some later download happens to finish cleanly.
     *
     * <p>Static and package-private so the ordering rule (exactly one close when the last download
     * leaves, none while another is still up) is testable in a plain JVM with no Android context. The
     * counter is decremented before anything is examined, including the null test below: a listener
     * that has been collected must still retire the count, or the gate above closes for good. The
     * call is fenced because this runs in a {@code finally} on a socket thread, where a throw would
     * displace the download's own exception and reach a handler that exits the process.
     */
    static void releaseActiveDownload(AtomicInteger counter,
                                      @Nullable ApiServiceGenerator.ProgressListener listener) {
        if (counter.decrementAndGet() != 0) {
            return;
        }
        if (listener == null) {
            return;
        }
        try {
            listener.downloadCycleClosed();
        } catch (Throwable t) {
            Log.w(TAG, "downloadCycleClosed listener threw", t);
        }
    }
}
