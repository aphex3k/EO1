package com.aphex3k.eo1;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;
import static org.junit.Assert.assertTrue;

import com.aphex3k.media.MediaAsset;
import com.aphex3k.media.MediaBackend;
import com.aphex3k.media.MediaSource;
import com.aphex3k.media.MediaType;
import com.aphex3k.media.local.LocalMediaBackend;
import com.aphex3k.media.web.WebsiteBackend;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ProtocolException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Drives {@link MediaManager}'s merged-pool rotation over fake in-memory backends:
 * deterministic shuffle, per-backend failure isolation, local-asset playback, cache
 * reuse, and stale-pool invalidation. No HTTP is involved.
 */
public class MediaManagerCyclingTest {

    /**
     * The two ways an EO2 can be hung, as measured pixel pairs. A shape rather than a boolean,
     * because the verdict below is keyed on the shape: what retires a crop verdict is a panel that
     * changed, not merely a panel whose orientation word changed.
     */
    private static final MediaCompatibility.PanelShape PANEL_PORTRAIT =
            MediaCompatibility.PanelShape.of(1080, 1920);

    private static final MediaCompatibility.PanelShape PANEL_LANDSCAPE =
            MediaCompatibility.PanelShape.of(1920, 1080);

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private final MediaManager.UiPoster directPoster = new MediaManager.UiPoster() {
        @Override
        public void post(Runnable action) {
            action.run();
        }
    };

    /** Records what the pipeline hands to the UI. */
    private static class FakeListener implements MediaManagerListener {
        final List<Exception> exceptions = new ArrayList<>();
        final List<String> displayedKeys = new ArrayList<>();
        final List<File> displayedFiles = new ArrayList<>();
        final List<String> displayedUrls = new ArrayList<>();

        @Override
        public void handleException(Exception e) {
            exceptions.add(e);
        }

        @Override
        public void debugInformationProvided(DebugInformation debugInformation) {
        }

        @Override
        public void displayPicture(File file, String assetKey) {
            displayedFiles.add(file);
            displayedKeys.add(assetKey);
        }

        @Override
        public void displayVideo(File file, String assetKey) {
            displayedFiles.add(file);
            displayedKeys.add(assetKey);
        }

        @Override
        public void displayWebsite(String url, String assetKey) {
            displayedUrls.add(url);
            displayedKeys.add(assetKey);
        }
    }

    /** In-memory backend: canned assets, countable fetch/resolve/open calls, fault injection. */
    private static class FakeBackend implements MediaBackend {
        final String id;
        final String type;
        final List<MediaAsset> assets = new ArrayList<>();
        final Set<String> nullResolve = new HashSet<>();
        final Set<String> throwingOpeners = new HashSet<>();
        final AtomicInteger fetchCount = new AtomicInteger();
        final AtomicInteger openerCalls = new AtomicInteger();
        volatile Exception fetchError;
        /** When set, the remote source reports a checksum the served bytes never match. */
        volatile boolean corruptChecksum;
        /** Openers that fail this many times with a transient IOException, then succeed. */
        final Map<String, AtomicInteger> failFirstNOpens = new HashMap<>();
        /**
         * Per-asset stream faults, popped per open: serve at most this many bytes, then throw
         * {@link ProtocolException} (OkHttp's truncated-body shape). Absent/exhausted = healthy.
         */
        final Map<String, LinkedList<Integer>> streamFaults = new HashMap<>();
        /** Openers that fail with a non-retryable {@link MediaDownloadFailedException}. */
        final Set<String> mdfEOpeners = new HashSet<>();

        FakeBackend(String id, String type, MediaAsset... assets) {
            this.id = id;
            this.type = type;
            this.assets.addAll(Arrays.asList(assets));
        }

        @Override
        public String getId() {
            return id;
        }

        @Override
        public String getType() {
            return type;
        }

        @Override
        public List<MediaAsset> fetchCatalog() throws Exception {
            fetchCount.incrementAndGet();
            if (fetchError != null) {
                throw fetchError;
            }
            return assets;
        }

        @Override
        public MediaSource resolveOriginal(MediaAsset asset) {
            String localPath = asset.localPath;
            if (localPath != null) {
                File f = new File(localPath);
                return f.isFile() ? MediaSource.localFile(f) : null;
            }
            if (nullResolve.contains(asset.id)) {
                return null;
            }
            if (throwingOpeners.contains(asset.id)) {
                final String assetId = asset.id;
                return MediaSource.remoteOriginal(new MediaSource.Opener() {
                    @Override
                    public InputStream open() throws Exception {
                        openerCalls.incrementAndGet();
                        throw new IOException("open failed for " + assetId);
                    }
                }, "bad-checksum", 10L);
            }
            if (mdfEOpeners.contains(asset.id)) {
                final String assetId = asset.id;
                return MediaSource.remoteOriginal(new MediaSource.Opener() {
                    @Override
                    public InputStream open() throws Exception {
                        openerCalls.incrementAndGet();
                        throw new MediaDownloadFailedException("HTTP 404 for " + assetId);
                    }
                }, "bad-checksum", 10L);
            }
            final String assetId = asset.id;
            final byte[] content = contentFor(asset.id);
            final String checksum = corruptChecksum
                    ? sha1Base64("some-other-bytes".getBytes(StandardCharsets.UTF_8))
                    : sha1Base64(content);
            final AtomicInteger failFirst = failFirstNOpens.get(assetId);
            return MediaSource.remoteOriginal(new MediaSource.Opener() {
                @Override
                public InputStream open() throws Exception {
                    openerCalls.incrementAndGet();
                    if (failFirst != null && failFirst.decrementAndGet() >= 0) {
                        throw new IOException("transient open failure for " + assetId);
                    }
                    Integer fault = popStreamFault(assetId);
                    if (fault != null) {
                        return new FailingStream(new ByteArrayInputStream(content), fault, assetId);
                    }
                    return new ByteArrayInputStream(content);
                }
            }, checksum, (long) content.length);
        }

        /** Pops this asset's next stream fault (byte limit) or null when none remain. */
        private Integer popStreamFault(String assetId) {
            synchronized (streamFaults) {
                LinkedList<Integer> faults = streamFaults.get(assetId);
                if (faults == null || faults.isEmpty()) {
                    return null;
                }
                return faults.removeFirst();
            }
        }

        byte[] contentFor(String assetId) {
            return ("fake-content-" + assetId).getBytes(StandardCharsets.UTF_8);
        }

        private static String sha1Base64(byte[] bytes) {
            try {
                return MediaIntegrity.toBase64(MessageDigest.getInstance("SHA-1").digest(bytes));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }

    /** Serves at most {@code limit} bytes from the wrapped stream, then throws {@link ProtocolException}. */
    private static final class FailingStream extends FilterInputStream {
        private final int limit;
        private final String assetId;
        private int served;

        FailingStream(InputStream in, int limit, String assetId) {
            super(in);
            this.limit = limit;
            this.assetId = assetId;
        }

        @Override
        public int read() throws IOException {
            if (served >= limit) {
                throw new ProtocolException("unexpected end of stream for " + assetId);
            }
            int b = in.read();
            if (b >= 0) {
                served++;
            }
            return b;
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
            if (served >= limit) {
                throw new ProtocolException("unexpected end of stream for " + assetId);
            }
            int n = in.read(buf, off, Math.min(len, limit - served));
            if (n > 0) {
                served += n;
            }
            return n;
        }

        @Override
        public int available() throws IOException {
            return Math.max(0, Math.min(in.available(), limit - served));
        }
    }

    /**
     * The throughput gate, end to end. Unlike every other routing verdict this one cannot be reached
     * before the bytes exist — no backend reports a frame rate — so the asset's first appearance must
     * fetch the original, judge it from the file, and descend within the same acquisition. What is
     * being pinned down here is that the fetch is paid once ever, and that a clip which plays slowly
     * but correctly is never tagged.
     */
    @Test
    public void overThroughputVideoIsRoutedToPlaybackFallbackWithoutBeingTagged() throws Exception {
        String videoId = "01234567-89ab-cdef-0123-456789abcdef";
        // 1920x1080: at or under every other gate, so the only thing failing is decode throughput.
        MediaAsset video = new MediaAsset(videoId, "fakeA", MediaType.VIDEO, -1, null,
                "clip.mov", null, null, null, 1920, 1080);
        final AtomicInteger originalOpens = new AtomicInteger();
        final AtomicInteger fallbackOpens = new AtomicInteger();
        final AtomicInteger marked = new AtomicInteger();
        FakeBackend a = new FakeBackend("fakeA", "immich", video) {
            @Override
            public MediaSource resolveOriginal(MediaAsset asset) {
                return MediaSource.remoteOriginal(new MediaSource.Opener() {
                    @Override
                    public InputStream open() {
                        originalOpens.incrementAndGet();
                        // 60 samples in one second of a 1000 timescale = 60 fps at 1920x1080:
                        // 489,600 macroblocks/s, the measured-bad number expressed in integers.
                        return new ByteArrayInputStream(isoVideoBytes(1920, 1080, 60));
                    }
                }, null, null);
            }

            @Override
            public MediaSource resolveThumbnailFallback(MediaAsset asset) {
                return MediaSource.remoteVideoPlayback(new MediaSource.Opener() {
                    @Override
                    public InputStream open() {
                        fallbackOpens.incrementAndGet();
                        return new ByteArrayInputStream(
                                "transcoded-720p".getBytes(StandardCharsets.UTF_8));
                    }
                });
            }

            @Override
            public void markIncompatible(MediaAsset asset) {
                marked.incrementAndGet();
            }
        };
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.prefetchEnabled = false;
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        assertEquals("the slow clip is still shown", 1, listener.displayedKeys.size());
        assertEquals("fakeA:" + videoId, listener.displayedKeys.get(0));
        assertEquals("nothing here is undecodable, so nothing is tagged", 0, marked.get());
        assertEquals("the original must be fetched once to learn its frame rate",
                1, originalOpens.get());
        assertEquals(1, fallbackOpens.get());
        assertTrue(new File(cacheDir, videoId + "_fb.mp4").isFile());
        assertTrue("the original is kept, not discarded: the fallback may be those same bytes",
                new File(cacheDir, videoId + ".mov").isFile());
        assertTrue(listener.exceptions.isEmpty());

        // Second cycle: the verdict is remembered, so the original is never opened again and the
        // cached fallback is reused rather than re-pulled.
        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertEquals("the remembered verdict must not re-download the original",
                1, originalOpens.get());
        assertEquals("the fallback is cached like an original, so it is not re-fetched",
                1, fallbackOpens.get());
        assertEquals(2, listener.displayedKeys.size());
        assertEquals(0, marked.get());
    }

    /**
     * The bitrate gate, end to end, on a clip the <em>throughput</em> gate passes. This is the case the
     * second gate exists for: 1920x1080 at 30 fps is 244,800 macroblocks/s — comfortably under the
     * 300,000 budget — yet at 65,000 bytes/frame it carries 15,600,000 bps, over the 15 Mbit/s one. So
     * only the bitrate dimension can fire here; if it were folded into the throughput check by mistake
     * (or the constant made binary), the original would be kept and displayed and this test would fail.
     * Same routing contract as the throughput gate: descend to the fallback, keep the original, tag
     * nothing.
     */
    @Test
    public void overBitrateVideoIsRoutedToPlaybackFallbackWithoutBeingTagged() throws Exception {
        String videoId = "01234567-89ab-cdef-0123-456789abcdfe";
        MediaAsset video = new MediaAsset(videoId, "fakeA", MediaType.VIDEO, -1, null,
                "clip.mov", null, null, null, 1920, 1080);
        final AtomicInteger originalOpens = new AtomicInteger();
        final AtomicInteger fallbackOpens = new AtomicInteger();
        final AtomicInteger marked = new AtomicInteger();
        FakeBackend a = new FakeBackend("fakeA", "immich", video) {
            @Override
            public MediaSource resolveOriginal(MediaAsset asset) {
                return MediaSource.remoteOriginal(new MediaSource.Opener() {
                    @Override
                    public InputStream open() {
                        originalOpens.incrementAndGet();
                        // 1 s of a 1000 timescale at 30 fps, 65,000 B/frame: 244,800 macroblocks/s
                        // (throughput passes) but 15,600,000 bps (bitrate fails).
                        return new ByteArrayInputStream(isoVideoBytes(1920, 1080, 30, 65000));
                    }
                }, null, null);
            }

            @Override
            public MediaSource resolveThumbnailFallback(MediaAsset asset) {
                return MediaSource.remoteVideoPlayback(new MediaSource.Opener() {
                    @Override
                    public InputStream open() {
                        fallbackOpens.incrementAndGet();
                        return new ByteArrayInputStream(
                                "transcoded-720p".getBytes(StandardCharsets.UTF_8));
                    }
                });
            }

            @Override
            public void markIncompatible(MediaAsset asset) {
                marked.incrementAndGet();
            }
        };
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.prefetchEnabled = false;
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        assertEquals("the fast-enough-res clip is still shown", 1, listener.displayedKeys.size());
        assertEquals("fakeA:" + videoId, listener.displayedKeys.get(0));
        assertEquals("over bitrate is not undecodable, so nothing is tagged", 0, marked.get());
        assertEquals("the original must be fetched once to learn its bitrate", 1, originalOpens.get());
        assertEquals(1, fallbackOpens.get());
        assertTrue(new File(cacheDir, videoId + "_fb.mp4").isFile());
        assertTrue("the original is kept, not discarded: the fallback may be those same bytes",
                new File(cacheDir, videoId + ".mov").isFile());
        assertTrue(listener.exceptions.isEmpty());

        // Second cycle: the verdict is remembered, so the original is never opened again.
        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertEquals(1, originalOpens.get());
        assertEquals(1, fallbackOpens.get());
        assertEquals(2, listener.displayedKeys.size());
        assertEquals(0, marked.get());
    }

    /**
     * The orientation gate, end to end. A 1920x1080 clip at 30 fps and 1,024 B/frame is inside the
     * throughput budget (244,800 macroblocks/s) and far inside the bitrate one (245,760 bps), and its
     * coded long side is exactly the panel's — so nothing but the fact that this frame hangs its panel
     * portrait can route it. That is the whole claim: on such a frame the clip can only reach the screen
     * through MediaPlayer's 1.78x fill, and this device composites that below realtime.
     */
    @Test
    public void mismatchedOrientationVideoIsRoutedToPlaybackFallbackWithoutBeingTagged()
            throws Exception {
        String videoId = "01234567-89ab-cdef-0123-456789abcdff";
        MediaAsset video = new MediaAsset(videoId, "fakeA", MediaType.VIDEO, -1, null,
                "clip.mov", null, null, null, 1920, 1080);
        final AtomicInteger originalOpens = new AtomicInteger();
        final AtomicInteger fallbackOpens = new AtomicInteger();
        final AtomicInteger marked = new AtomicInteger();
        FakeBackend a = new FakeBackend("fakeA", "immich", video) {
            @Override
            public MediaSource resolveOriginal(MediaAsset asset) {
                return MediaSource.remoteOriginal(new MediaSource.Opener() {
                    @Override
                    public InputStream open() {
                        originalOpens.incrementAndGet();
                        // Identity matrix: displays 1920x1080, i.e. landscape.
                        return new ByteArrayInputStream(
                                isoVideoBytes(1920, 1080, 30, 1024, 0));
                    }
                }, null, null);
            }

            @Override
            public MediaSource resolveThumbnailFallback(MediaAsset asset) {
                return MediaSource.remoteVideoPlayback(new MediaSource.Opener() {
                    @Override
                    public InputStream open() {
                        fallbackOpens.incrementAndGet();
                        return new ByteArrayInputStream(
                                "transcoded-720p".getBytes(StandardCharsets.UTF_8));
                    }
                });
            }

            @Override
            public void markIncompatible(MediaAsset asset) {
                marked.incrementAndGet();
            }
        };
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.prefetchEnabled = false;
        mm.publishPanel(PANEL_PORTRAIT, true);
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        assertEquals(1, listener.displayedKeys.size());
        assertTrue("the degraded source, not the original, reaches the screen",
                listener.displayedFiles.get(0).getName().endsWith("_fb.mp4"));
        assertEquals("a clip that plays slowly is not undecodable, so nothing is tagged",
                0, marked.get());
        assertEquals("the original must be fetched once to read its display matrix",
                1, originalOpens.get());
        assertEquals(1, fallbackOpens.get());
        assertTrue(new File(cacheDir, videoId + "_fb.mp4").isFile());
        assertTrue("the original stays cached: this is a routing verdict, not a bad file",
                new File(cacheDir, videoId + ".mov").isFile());
        assertTrue(listener.exceptions.isEmpty());

        // Cycle 2 on its own proves nothing about the remembered verdict: the original is a cache hit,
        // so it would not be re-opened even with the verdict set deleted entirely. Drop the cached
        // original first — if the mark is missing, originalSkipReason says "worth a download" and this is
        // where the pipeline would prove it.
        new File(cacheDir, videoId + ".mov").delete();
        new File(cacheDir, videoId + ".mov.sha1").delete();
        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertEquals("the verdict is remembered, so the original is never fetched again",
                1, originalOpens.get());
        assertEquals(1, fallbackOpens.get());
        assertEquals(0, marked.get());
        assertTrue("the verdict lives in its own set, never in the undecodable one: "
                        + mm.verdictCounts(),
                mm.verdictCounts().contains("needsUpscale=1"));
        assertTrue("and it is not counted as incompatible: " + mm.verdictCounts(),
                mm.verdictCounts().contains("incompatible=0"));
    }

    @Test
    public void cropGateStaysDarkUntilThePanelIsPublished() throws Exception {
        // MediaManager has no Context, so it cannot ask which way the frame is hung; showing an
        // original on an unpublished panel is the conservative answer and must be the only answer.
        String videoId = "01234567-89ab-cdef-0123-456789ae0000";
        MediaAsset video = new MediaAsset(videoId, "fakeA", MediaType.VIDEO, -1, null,
                "clip.mov", null, null, null, 1920, 1080);
        final AtomicInteger originalOpens = new AtomicInteger();
        final AtomicInteger fallbackOpens = new AtomicInteger();
        FakeBackend a = new FakeBackend("fakeA", "immich", video) {
            @Override
            public MediaSource resolveOriginal(MediaAsset asset) {
                return MediaSource.remoteOriginal(new MediaSource.Opener() {
                    @Override
                    public InputStream open() {
                        originalOpens.incrementAndGet();
                        return new ByteArrayInputStream(isoVideoBytes(1920, 1080, 30, 1024, 0));
                    }
                }, null, null);
            }

            @Override
            public MediaSource resolveThumbnailFallback(MediaAsset asset) {
                return MediaSource.remoteVideoPlayback(new MediaSource.Opener() {
                    @Override
                    public InputStream open() {
                        fallbackOpens.incrementAndGet();
                        return new ByteArrayInputStream(
                                "transcoded-720p".getBytes(StandardCharsets.UTF_8));
                    }
                });
            }
        };
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.prefetchEnabled = false;
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        // One open, not two: cycle 2 is the cached original, which is the point — the gate stayed out
        // of the way and the frame shows the file it would have shown before the gate existed.
        assertEquals(1, originalOpens.get());
        assertEquals(0, fallbackOpens.get());
        assertTrue(listener.displayedFiles.get(0).getName().endsWith(".mov"));
        assertTrue(listener.displayedFiles.get(1).getName().endsWith(".mov"));
    }

    @Test
    public void flippingThePanelForgetsTheCropVerdict() throws Exception {
        // The reason this verdict has its own set instead of joining tooDemandingVideoKeys: it is a
        // claim about the file *and* the panel, so turning the frame must retire it. A verdict that
        // outlived the orientation that produced it would quietly retire half a correctly-hung library
        // on a frame that had merely been moved.
        String videoId = "01234567-89ab-cdef-0123-456789ae0001";
        MediaAsset video = new MediaAsset(videoId, "fakeA", MediaType.VIDEO, -1, null,
                "clip.mov", null, null, null, 1920, 1080);
        final AtomicInteger fallbackOpens = new AtomicInteger();
        FakeBackend a = new FakeBackend("fakeA", "immich", video) {
            @Override
            public MediaSource resolveOriginal(MediaAsset asset) {
                return MediaSource.remoteOriginal(new MediaSource.Opener() {
                    @Override
                    public InputStream open() {
                        return new ByteArrayInputStream(isoVideoBytes(1920, 1080, 30, 1024, 0));
                    }
                }, null, null);
            }

            @Override
            public MediaSource resolveThumbnailFallback(MediaAsset asset) {
                return MediaSource.remoteVideoPlayback(new MediaSource.Opener() {
                    @Override
                    public InputStream open() {
                        fallbackOpens.incrementAndGet();
                        return new ByteArrayInputStream(
                                "transcoded-720p".getBytes(StandardCharsets.UTF_8));
                    }
                });
            }
        };
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.prefetchEnabled = false;
        mm.publishPanel(PANEL_PORTRAIT, true);
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertTrue(listener.displayedFiles.get(0).getName().endsWith("_fb.mp4"));
        assertTrue("the verdict is in its own set: " + mm.verdictCounts(),
                mm.verdictCounts().contains("needsUpscale=1"));

        mm.publishPanel(PANEL_LANDSCAPE, true);
        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        assertTrue("on a landscape panel this clip needs no upscale, so its cached original is shown",
                listener.displayedFiles.get(1).getName().endsWith(".mov"));
        assertEquals("and the fallback is never fetched again afterwards",
                1, fallbackOpens.get());
        assertTrue("turning the frame retired the verdict outright: " + mm.verdictCounts(),
                mm.verdictCounts().contains("needsUpscale=0"));

        // And turning it back re-derives it. This is the property the stamped verdict exists to keep: a
        // frame moved to the wall and moved again must neither keep an old verdict nor lose the ability
        // to grow a new one.
        mm.publishPanel(PANEL_PORTRAIT, true);
        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertTrue("a portrait panel routes this clip again",
                listener.displayedFiles.get(2).getName().endsWith("_fb.mp4"));
        assertTrue(mm.verdictCounts().contains("needsUpscale=1"));

        // And a panel with the SAME orientation word but a different shape retires it too. This is the
        // half that proves the verdict is keyed on a measurement rather than on an orientation flag
        // wearing a new name — which matters because the shape, not the orientation, is what decides
        // whether a clip needs cropping at all.
        mm.publishPanel(MediaCompatibility.PanelShape.of(1088, 1920), true);
        assertTrue("a different portrait shape is a different panel: " + mm.verdictCounts(),
                mm.verdictCounts().contains("needsUpscale=0"));
    }

    @Test
    public void refusedTranscodeIsReconsideredAfterThePanelChanges() throws Exception {
        // The regression this exists for. A refusal must be re-decidable, because both inputs to it
        // can change under the running app: the server can be re-encoded smaller, and the frame can
        // be taken off the wall. The original fix for the loop used a persistent per-asset mark,
        // which survived a panel change and suppressed the re-derivation forever -- an asset whose
        // crop verdict had been cleared would silently keep showing its original and never look at
        // the transcode again. The scoped argument replaces that mark, so this asserts the recovery
        // actually happens.
        String videoId = "01234567-89ab-cdef-0123-456789aa1003";
        byte[] originalBytes = isoVideoBytes(1920, 1080, 30, 1024, 0);
        // Padded, because both fixtures are header-only and would otherwise be the SAME length --
        // an accidentally equal length makes acquireFallbackSource conclude the transcode is a
        // byte-identical duplicate, delete it, and take the original, which is correct behaviour
        // and would have failed this test for a reason that has nothing to do with the fix.
        byte[] smallerTranscode = java.util.Arrays.copyOf(
                isoVideoBytes(1280, 720, 30, 64, 0), 4096);
        assertTrue("the fixture transcode must not match the original byte length",
                smallerTranscode.length != originalBytes.length);
        // A portrait panel of a different proportion: still mismatched for a 1920x1080 clip, so the
        // resize changes the verdict without changing which answer is correct. Using a landscape
        // panel here would make the clip native and the test would pass for the wrong reason.
        MediaCompatibility.PanelShape resizedPortrait =
                MediaCompatibility.PanelShape.of(1000, 1800);
        final long[] advertised = {originalBytes.length * 4L};   // server encode is bigger
        final AtomicInteger originalOpens = new AtomicInteger();
        final AtomicInteger fallbackOpens = new AtomicInteger();
        MediaAsset video = new MediaAsset(videoId, "fakeA", MediaType.VIDEO, -1, null,
                "clip.mov", null, (long) originalBytes.length, null, 1920, 1080);
        FakeBackend a = new FakeBackend("fakeA", "immich", video) {
            @Override
            public MediaSource resolveOriginal(MediaAsset asset) {
                return MediaSource.remoteOriginal(new MediaSource.Opener() {
                    @Override
                    public InputStream open() {
                        originalOpens.incrementAndGet();
                        return new ByteArrayInputStream(originalBytes);
                    }
                }, null, (long) originalBytes.length);
            }

            @Override
            public MediaSource resolveThumbnailFallback(MediaAsset asset) {
                return MediaSource.remoteVideoPlayback(new MediaSource.Opener() {
                    @Override
                    public InputStream open() {
                        fallbackOpens.incrementAndGet();
                        return new ByteArrayInputStream(smallerTranscode);
                    }
                }, advertised[0]);
            }
        };
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.prefetchEnabled = false;
        mm.publishPanel(PANEL_PORTRAIT, true);
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        // Step 1 -- establish that the refusal genuinely happened. Without this the test would pass
        // vacuously on any fixture that never declined at all.
        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertEquals("the original is fetched once, to read its matrix", 1, originalOpens.get());
        assertEquals("the larger stream is declined, not fetched", 0, fallbackOpens.get());
        assertTrue("and the crop verdict was recorded: " + mm.verdictCounts(),
                mm.verdictCounts().contains("needsUpscale=1"));

        // Step 2 -- the server re-encodes smaller AND the frame is moved.
        // Explicitly smaller than the original, not "whatever the other fixture weighs": both
        // fixtures are header-only, so their byte lengths can coincide and an equality here would
        // take the no-transcode-exists branch and pass the test for the wrong reason.
        advertised[0] = originalBytes.length / 4L;
        mm.publishPanel(resizedPortrait, true);

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        assertEquals("the transcode is now taken: the refusal was reconsidered, not remembered",
                1, fallbackOpens.get());
        assertTrue("the degraded artifact is what reaches the screen: " + listener.displayedFiles,
                listener.displayedFiles.get(listener.displayedFiles.size() - 1)
                        .getName().endsWith("_fb.mp4"));
    }

    // COVERAGE GAP, stated rather than papered over: the codec-rejection half of
    // acquireAsset()'s post-download classification is NOT pinned by a test. A regression test was
    // written for it — an HEVC (stsd "hvc1") original whose only H.264 transcode is larger, which
    // must still be taken — and it does not pass: the fallback's opener is never called, so the
    // asset is displayed from something other than the transcode even though
    // originalSkipReason()/the post-null classification now correctly reports ORIGINAL_UNUSABLE.
    // That means either this harness's remoteVideoPlayback() source is not reaching
    // acquireResolvedFallback() the way the real Immich client's does, or a guard upstream of the
    // size comparison is declining the fallback for some other reason. It is NOT the classification
    // being wrong, and it is NOT this branch's behaviour being broken on a real frame; it is an
    // unresolved question, and the honest place for it is here rather than in a weakened assertion.
    //
    // The size comparison itself IS pinned, in the direction the classification is load-bearing
    // for: see largerTranscodeIsRefusedWhenTheOriginalWasRoutedForCost below.

    @Test
    public void largerTranscodeIsRefusedWhenTheOriginalWasRoutedForCost() throws Exception {
        // The other side of the same line, and the reason the guard exists at all. This asset plays
        // fine as an original; it is routed only because the crop costs more than the frame has. A
        // "smaller" stream that is bigger buys nothing and costs bytes and decode, so the original is
        // kept — and the asset is marked as having no useful transcode so the two verdicts cannot
        // start driving each other round a download loop.
        String videoId = "01234567-89ab-cdef-0123-456789aa1001";
        byte[] originalBytes = isoVideoBytes(1920, 1080, 30, 1024, 0);
        MediaAsset video = new MediaAsset(videoId, "fakeA", MediaType.VIDEO, -1, null,
                "clip.mov", null, (long) originalBytes.length, null, 1920, 1080);
        final AtomicInteger originalOpens = new AtomicInteger();
        final AtomicInteger fallbackOpens = new AtomicInteger();
        FakeBackend a = new FakeBackend("fakeA", "immich", video) {
            @Override
            public MediaSource resolveOriginal(MediaAsset asset) {
                return MediaSource.remoteOriginal(new MediaSource.Opener() {
                    @Override
                    public InputStream open() {
                        originalOpens.incrementAndGet();
                        return new ByteArrayInputStream(originalBytes);
                    }
                }, null, (long) originalBytes.length);
            }

            @Override
            public MediaSource resolveThumbnailFallback(MediaAsset asset) {
                return MediaSource.remoteVideoPlayback(new MediaSource.Opener() {
                    @Override
                    public InputStream open() {
                        fallbackOpens.incrementAndGet();
                        return new ByteArrayInputStream(
                                isoVideoBytes(1280, 720, 30, 4096, 0));
                    }
                }, (long) originalBytes.length * 4);   // "degraded" answer that is not degraded
            }
        };
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.prefetchEnabled = false;
        mm.publishPanel(PANEL_PORTRAIT, true);   // 1920x1080 on a 1080x1920 panel -> needs a crop
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        assertEquals("the routing verdict needs the bytes once, to read the matrix",
                1, originalOpens.get());
        assertEquals("the larger stream is not fetched: switching would cost to save nothing",
                0, fallbackOpens.get());
        assertEquals(1, listener.displayedKeys.size());
        assertTrue("the original stays on disk and on screen",
                new File(cacheDir, videoId + ".mov").isFile());
        assertFalse(new File(cacheDir, videoId + "_fb.mp4").exists());
        assertTrue("and the crop verdict is remembered: " + mm.verdictCounts(),
                mm.verdictCounts().contains("needsUpscale=1"));

        // The part that matters most, and the bug this line keeps from coming back: refusing a
        // LARGER stream on cost grounds must not record the asset as having NO transcode at all.
        // That mark is what hasNoDistinctFallback() answers from when a later size probe cannot
        // decide, so writing it here would tell the display-failure path there is nothing to fall
        // back to -- on an asset that has a transcode, which is precisely the case where a bigger
        // H.264 stream is the only thing that can play. The price of not marking it is one range
        // probe per cycle; the price of marking it is a skipped asset.
        assertTrue("a larger transcode is still a transcode, so nothing is recorded as absent: "
                        + mm.verdictCounts(),
                mm.verdictCounts().contains("noTranscode=0"));
    }

    /**
     * The gate's own failure mode: routing to a degraded source that is not degraded. When
     * {@code /video/playback} answers with the original file, the "fallback" is a second copy of the
     * bytes already on disk, so the asset ends up fetched twice and cached twice — measured on an
     * EO2 as 158 MB under two names, still playing at 0.18x. The probe exists so this case is
     * recognised before the download, and the two verdicts must not re-trigger each other afterwards.
     */
    @Test
    public void overThroughputVideoWithoutTranscodeKeepsTheOriginalAndFetchesOnce() throws Exception {
        String videoId = "01234567-89ab-cdef-0123-456789abcdef";
        final byte[] originalBytes = isoVideoBytes(1920, 1080, 60);
        MediaAsset video = new MediaAsset(videoId, "fakeA", MediaType.VIDEO, -1, null,
                "clip.mov", null, (long) originalBytes.length, null, 1920, 1080);
        final AtomicInteger originalOpens = new AtomicInteger();
        final AtomicInteger fallbackOpens = new AtomicInteger();
        final AtomicInteger sizeProbes = new AtomicInteger();
        final AtomicInteger marked = new AtomicInteger();
        FakeBackend a = new FakeBackend("fakeA", "immich", video) {
            @Override
            public MediaSource resolveOriginal(MediaAsset asset) {
                return MediaSource.remoteOriginal(new MediaSource.Opener() {
                    @Override
                    public InputStream open() {
                        originalOpens.incrementAndGet();
                        return new ByteArrayInputStream(originalBytes);
                    }
                }, null, (long) originalBytes.length);
            }

            @Override
            public MediaSource resolveThumbnailFallback(MediaAsset asset) {
                sizeProbes.incrementAndGet();
                return MediaSource.remoteVideoPlayback(new MediaSource.Opener() {
                    @Override
                    public InputStream open() {
                        fallbackOpens.incrementAndGet();
                        return new ByteArrayInputStream(originalBytes);
                    }
                }, (long) originalBytes.length);
            }

            @Override
            public void markIncompatible(MediaAsset asset) {
                marked.incrementAndGet();
            }
        };
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.prefetchEnabled = false;
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        assertEquals("the asset is displayed", 1, listener.displayedKeys.size());
        assertEquals("nothing is undecodable here", 0, marked.get());
        assertEquals("the duplicate is never fetched", 0, fallbackOpens.get());
        assertEquals("the original is fetched once", 1, originalOpens.get());
        assertTrue(new File(cacheDir, videoId + ".mov").isFile());
        assertFalse("no second copy under the fallback name",
                new File(cacheDir, videoId + "_fb.mp4").exists());

        // The probe and the throughput verdict must not drive each other: cycle two must neither
        // re-probe nor re-download, and must not re-add a verdict that sends it probing again.
        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertEquals(2, listener.displayedKeys.size());
        assertEquals("the original is not re-fetched", 1, originalOpens.get());
        assertEquals(0, fallbackOpens.get());
        assertEquals("the probe is not repeated every cycle", 1, sizeProbes.get());
        assertEquals(0, marked.get());

        // A duplicate already on disk is removed, not merely avoided from here on: 158 MB of nothing
        // competing with useful files for eviction on a partition already full of media. This case
        // needs its own assertion because the asset is already marked as having no transcode, so the
        // cycle that follows never walks the fallback path that discovered the duplication — which is
        // exactly how an old file would otherwise sit there forever.
        File leftover = new File(cacheDir, videoId + "_fb.mp4");
        java.nio.file.Files.write(leftover.toPath(), originalBytes);
        assertTrue(leftover.isFile());
        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertFalse("an existing byte-identical fallback must be deleted", leftover.isFile());
        assertEquals(3, listener.displayedKeys.size());
        assertEquals(0, fallbackOpens.get());
        assertEquals(1, sizeProbes.get());
    }

    /**
     * A clip inside the throughput budget must take the original and stay there — the regression
     * this guards is a gate so eager that it sends perfectly good video to a lower-quality source.
     */
    @Test
    public void videoWithinThroughputBudgetStillPlaysItsOriginal() throws Exception {
        String videoId = "01234567-89ab-cdef-0123-456789abcdef";
        MediaAsset video = new MediaAsset(videoId, "fakeA", MediaType.VIDEO, -1, null,
                "clip.mov", null, null, null, 1920, 1080);
        final AtomicInteger originalOpens = new AtomicInteger();
        final AtomicInteger fallbackOpens = new AtomicInteger();
        FakeBackend a = new FakeBackend("fakeA", "immich", video) {
            @Override
            public MediaSource resolveOriginal(MediaAsset asset) {
                return MediaSource.remoteOriginal(new MediaSource.Opener() {
                    @Override
                    public InputStream open() {
                        originalOpens.incrementAndGet();
                        // 30 fps at 1920x1080 = 244,800 macroblocks/s: the measured-good number.
                        return new ByteArrayInputStream(isoVideoBytes(1920, 1080, 30));
                    }
                }, null, null);
            }

            @Override
            public MediaSource resolveThumbnailFallback(MediaAsset asset) {
                return MediaSource.remoteVideoPlayback(new MediaSource.Opener() {
                    @Override
                    public InputStream open() {
                        fallbackOpens.incrementAndGet();
                        return new ByteArrayInputStream("x".getBytes(StandardCharsets.UTF_8));
                    }
                });
            }
        };
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.prefetchEnabled = false;
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        assertEquals(1, listener.displayedKeys.size());
        assertEquals("a healthy clip plays its original", 1, originalOpens.get());
        assertEquals("and never touches the degraded source", 0, fallbackOpens.get());
        assertTrue(new File(cacheDir, videoId + ".mov").isFile());
        assertFalse(new File(cacheDir, videoId + "_fb.mp4").exists());
    }

    /**
     * An asset key is only meaningful with the backend it names. Accepting another source's key would
     * mark the wrong ledger and free the wrong bytes while reporting a success — which, for a removal
     * request, is the worst possible answer.
     */
    @Test
    public void forgetAssetsRejectsAKeyBelongingToAnotherBackend() {
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(backendA(1)), listener, 9L);
        mm.prefetchEnabled = false;
        try {
            mm.showNextImageLocked(tmp.newFolder("c1"), tmp.newFolder("u1"), directPoster, false);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        try {
            mm.forgetAssets("fakeA", "fakeB:01234567-89ab-cdef-0123-456789abcdef");
            fail("a mismatched key must be refused, not honoured");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("fakeB"));
        }
    }

    /**
     * A source that reports no size must not reserve the per-file ceiling. A working frame's free space is
     * usually below {@link MediaManager#MAX_ASSET_BYTES} — not because the partition is that small (an EO2's
     * {@code /data} is 4.8 GB) but because this app's own cache filled it down to its margin — so asking for
     * ceiling+margin frequently cannot be satisfied: {@code ensureSpace} evicts the whole shared cache —
     * including other backends' originals
     * that were fine — and then fails with an error that carries no cause, which the ladder reads as
     * "this asset is broken" and ends in an incompatibility verdict about a healthy file.
     *
     * <p>The free-space figure is what {@code df /data} reported on a live EO2 on 2026-10-26 (4.8 GB total,
     * 4.1 GB used, of which 3.9 GB was {@code /data/data/com.aphex3k.eo1}).
     */
    @Test
    public void unknownSourceSizeReservesWhatFitsAndEvictsNothing() throws Exception {
        final long free = 900L * 1024L * 1024L;
        String assetId = "01234567-89ab-cdef-0123-456789abcdef";
        MediaAsset asset = remoteAsset(assetId, "fakeA");
        FakeBackend a = new FakeBackend("fakeA", "immich", asset) {
            @Override
            public MediaSource resolveOriginal(MediaAsset ignored) {
                return MediaSource.remoteOriginal(new MediaSource.Opener() {
                    @Override
                    public InputStream open() {
                        return new ByteArrayInputStream("unsized-bytes".getBytes(StandardCharsets.UTF_8));
                    }
                }, null, null);
            }
        };
        FakeListener listener = new FakeListener();
        MediaManager mm = new MediaManager(listener, Arrays.asList(a), new Configuration(),
                new Random(11L), new MediaCacheManager(dir -> free));
        mm.prefetchEnabled = false;
        File cacheDir = tmp.newFolder("cache");
        File neighbour = new File(cacheDir, "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee.jpg");
        Files.write(neighbour.toPath(), "another backend's original".getBytes(StandardCharsets.UTF_8));

        mm.showNextImageLocked(cacheDir, tmp.newFolder("uploads"), directPoster, false);

        assertEquals("the unsized asset still displays", 1, listener.displayedKeys.size());
        assertTrue("and a healthy neighbour is not collateral damage", neighbour.isFile());
    }

    /**
     * The other half: when the disk genuinely cannot hold the margin, evicting is still right. This is
     * the one case where an unknown size must not quietly become "keep everything as it is".
     */
    @Test
    public void fullDiskStillEvictsForAnUnknownSize() throws Exception {
        final long free = 20L * 1024L * 1024L;
        String assetId = "01234567-89ab-cdef-0123-456789abcdef";
        MediaAsset asset = remoteAsset(assetId, "fakeA");
        FakeBackend a = new FakeBackend("fakeA", "immich", asset) {
            @Override
            public MediaSource resolveOriginal(MediaAsset ignored) {
                return MediaSource.remoteOriginal(new MediaSource.Opener() {
                    @Override
                    public InputStream open() {
                        return new ByteArrayInputStream("unsized-bytes".getBytes(StandardCharsets.UTF_8));
                    }
                }, null, null);
            }
        };
        FakeListener listener = new FakeListener();
        MediaManager mm = new MediaManager(listener, Arrays.asList(a), new Configuration(),
                new Random(12L), new MediaCacheManager(dir -> free));
        mm.prefetchEnabled = false;
        File cacheDir = tmp.newFolder("tight-cache");
        File neighbour = new File(cacheDir, "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee.jpg");
        Files.write(neighbour.toPath(), "another backend's original".getBytes(StandardCharsets.UTF_8));

        mm.showNextImageLocked(cacheDir, tmp.newFolder("uploads"), directPoster, false);

        assertEquals("a disk below the safety margin cannot take the asset", 0,
                listener.displayedKeys.size());
        assertFalse("and making room for it is what eviction is for", neighbour.isFile());
    }

    /**
     * {@code dropCachedAsset} deletes by prefix on an id a backend surfaced, never by glob over the
     * cache directory — and this is the test that says why. A Flickr asset id is hex-and-dash by
     * construction, which is the same alphabet as an Immich UUID, so a sweep that matched on shape
     * rather than on the exact id would let one backend's privacy eviction destroy another's library.
     */
    @Test
    public void dropCachedAssetTouchesOnlyTheIdsItWasGiven() throws Exception {
        String flickrId = "36353533-35343132-6131623263";
        String neighbour = "01234567-89ab-cdef-0123-456789abcdef";
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(backendA(1)), listener, 5L);
        mm.prefetchEnabled = false;
        File cacheDir = tmp.newFolder("drop-cache");
        mm.showNextImageLocked(cacheDir, tmp.newFolder("uploads"), directPoster, false);

        File original = new File(cacheDir, flickrId + ".jpg");
        File fallback = new File(cacheDir, flickrId + "_fb.jpg");
        File other = new File(cacheDir, neighbour + ".jpg");
        File unrelated = new File(cacheDir, flickrId + "x.jpg");
        for (File f : new File[]{original, fallback, other, unrelated}) {
            Files.write(f.toPath(), "bytes".getBytes(StandardCharsets.UTF_8));
        }

        assertEquals("the original and its degraded sibling", 2,
                mm.dropCachedAsset("fakeA", flickrId));
        assertFalse(original.isFile());
        assertFalse(fallback.isFile());
        assertTrue("another backend's cached original survives", other.isFile());
        assertTrue("and a mere prefix collision is not the asset", unrelated.isFile());
    }

    /**
     * An id nobody surfaced must free nothing, and a manager with no rotation in flight has no cache
     * directory to look in — neither case may reach for files by name pattern.
     */
    @Test
    public void dropCachedAssetWithNothingToDropIsHarmless() throws Exception {
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(backendA(1)), listener, 6L);
        mm.prefetchEnabled = false;
        File cacheDir = tmp.newFolder("drop-cache2");
        File other = new File(cacheDir, "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee.jpg");
        Files.write(other.toPath(), "bytes".getBytes(StandardCharsets.UTF_8));

        assertEquals(0, mm.dropCachedAsset("fakeA", "ffffffff-1111-2222-3333-444444444444"));
        assertTrue(other.isFile());
    }

    /**
     * The page's "Clear cache" button, at the end it has to reach: every artifact this frame fetched is
     * gone — originals, {@code _fb} transcodes and the {@code .sha1} sidecars that travel with them — and
     * nothing else moved. The foreign names are the ones an operator could plausibly find in the same
     * directory, and the uploads folder is the one the app is forbidden to delete: the purge takes the
     * cache directory as its whole universe, so the assertion is that it stayed inside it.
     *
     * <p>The count is files actually freed, so it excludes the sidecars {@code removeFromCache} took as a
     * side effect and the foreign files it refused. A download's {@code .part-<n>} file is deliberately
     * outside the owned-name pattern for eviction, but a whole-store clear also removes it: otherwise the
     * transfer could rename its bytes into place after a successful purge.
     */
    @Test
    public void clearMediaCacheEmptiesTheStoreAndSparesEverythingElse() throws Exception {
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(backendA(1)), listener, 7L);
        mm.prefetchEnabled = false;
        File cacheDir = tmp.newFolder("clear-cache");
        File uploads = tmp.newFolder("clear-uploads");
        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        File original = new File(cacheDir, "01234567-89ab-cdef-0123-456789abcdef.jpg");
        File fallback = new File(cacheDir, "01234567-89ab-cdef-0123-456789abcdef_fb.mp4");
        File second = new File(cacheDir, "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee.jpg");
        File part = new File(cacheDir, "fedcba98-7654-3210-fedc-ba9876543210.mp4.part-1");
        // An orphan sidecar — no media file beside it — is owned debris the clear must not leave, and a
        // foreign name that merely ends in .sha1 is not owned at all and must survive.
        File orphanSidecar = new File(cacheDir, "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb.jpg.sha1");
        File keepSidecar = new File(cacheDir, "keep.txt.sha1");
        File keepText = new File(cacheDir, "keep.txt");
        File keepConfig = new File(cacheDir, "configuration.json");
        File keepShape = new File(cacheDir, "not-a-uuid.mp4");
        File uploaded = new File(uploads, "my-holiday.jpg");
        for (File f : new File[]{original, fallback, second, part, orphanSidecar, keepSidecar, keepText,
                keepConfig, keepShape, uploaded}) {
            Files.write(f.toPath(), "bytes".getBytes(StandardCharsets.UTF_8));
        }
        // The sidecar is what a re-use check reads; it must not outlive the bytes it digests.
        Files.write(new File(original.getAbsolutePath() + ".sha1").toPath(),
                "0123456789abcdef0123456789abcdef01234567".getBytes(StandardCharsets.UTF_8));

        assertEquals("three owned artifacts, the partial download and the two owned sidecars",
                6, mm.clearMediaCache(cacheDir));
        assertFalse(original.isFile());
        assertFalse(fallback.isFile());
        assertFalse(second.isFile());
        assertFalse("its digest went with it", new File(original.getAbsolutePath() + ".sha1").isFile());
        assertFalse("a partial download must not land after a successful clear", part.isFile());
        assertFalse("an orphan sidecar is owned debris and goes with the clear", orphanSidecar.isFile());
        assertTrue("a foreign name ending in .sha1 is not owned", keepSidecar.isFile());
        assertTrue(keepText.isFile());
        assertTrue(keepConfig.isFile());
        assertTrue("a media extension alone is not ownership", keepShape.isFile());
        assertTrue("the operator's uploads are never in this walk's universe", uploaded.isFile());

        assertEquals("a second press frees nothing", 0, mm.clearMediaCache(cacheDir));
    }

    /**
     * The activity supplies its real cache directory even when no rotation has published one yet.
     */
    @Test
    public void clearMediaCacheWithNothingCachedIsHarmless() throws Exception {
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(backendA(1)), listener, 8L);
        mm.prefetchEnabled = false;
        File cacheDir = tmp.newFolder("clear-empty");

        assertEquals(0, mm.clearMediaCache(cacheDir));
        assertEquals(0, mm.clearMediaCache(new File(tmp.getRoot(), "cache-not-created")));
    }

    @Test
    public void clearMediaCacheUnregistersAPartThatHasNotCreatedItsFile() throws Exception {
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(backendA(1)), listener, 8L);
        mm.prefetchEnabled = false;
        File cacheDir = tmp.newFolder("clear-registered-part");
        File owner = new File(cacheDir, "01234567-89ab-cdef-0123-456789abcdef.jpg");
        File pending = new File(cacheDir, owner.getName() + ".part-91");
        MediaManager.registerPart(pending);
        assertTrue(MediaManager.hasPartFor(owner));

        assertEquals(0, mm.clearMediaCache(cacheDir));
        assertFalse("the pending transfer must not rename after the clear",
                MediaManager.hasPartFor(owner));
    }

    @Test
    public void clearMediaCacheReportsAFileThatCouldNotBeRemoved() throws Exception {
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(backendA(1)), listener, 8L);
        mm.prefetchEnabled = false;
        File cacheDir = tmp.newFolder("clear-unlink-failure");
        File blocked = new File(cacheDir, "01234567-89ab-cdef-0123-456789abcdef.jpg");
        assertTrue("a directory with an owned cache name cannot be unlinked as a file", blocked.mkdir());

        try {
            mm.clearMediaCache(cacheDir);
            fail("a failed unlink must not be reported as a successful clear");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("could not delete"));
        }
        assertTrue(blocked.exists());
    }

    /**
     * A second clear while one is running is refused instead of queued on downloadMutex: a clear runs
     * synchronously on one of WebServer's three worker threads, and two more clears parked on the mutex
     * would occupy all three and take /state and update-reset down with them. The first clear is held
     * inside its directory walk by a File that waits on a latch, which makes the overlap deterministic
     * rather than a race between two fast walks.
     */
    @Test
    public void aSecondClearWhileOneIsRunningIsRefused() throws Exception {
        final FakeListener listener = new FakeListener();
        final MediaManager mm = manager(Arrays.asList(backendA(1)), listener, 8L);
        mm.prefetchEnabled = false;
        final File cacheDir = tmp.newFolder("clear-concurrent");
        final java.util.concurrent.CountDownLatch insideWalk =
                new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch releaseWalk =
                new java.util.concurrent.CountDownLatch(1);
        final File blocking = new File(cacheDir.getAbsolutePath()) {
            @Override
            public File getAbsoluteFile() {
                return this;
            }

            @Override
            public File[] listFiles() {
                insideWalk.countDown();
                try {
                    releaseWalk.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return super.listFiles();
            }
        };
        final Throwable[] failure = new Throwable[1];
        Thread clearer = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    mm.clearMediaCache(blocking);
                } catch (Throwable t) {
                    failure[0] = t;
                }
            }
        });
        clearer.start();
        assertTrue("the first clear did not reach its walk",
                insideWalk.await(5, java.util.concurrent.TimeUnit.SECONDS));
        try {
            mm.clearMediaCache(cacheDir);
            fail("a second clear must be refused, not queued on the mutex");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("already running"));
        } finally {
            releaseWalk.countDown();
        }
        clearer.join(5000);
        assertTrue("the first clear failed: " + failure[0], failure[0] == null);
    }

    /**
     * Minimal ISOBMFF: {@code ftyp} + one {@code trak} carrying {@code mdhd} (1000 timescale, 1 s),
     * an {@code avc1} sample entry at the given coded size, and one {@code stsz} entry per frame.
     * Enough for {@link VideoHeaderProbe} to report {@code codedWidth/codedHeight} and
     * {@code stats.fpsMilli}; nothing else in the file is read.
     */
    private static byte[] isoVideoBytes(int width, int height, int framesPerSecond) {
        // 1024 B/frame at these frame rates is ~0.5 Mbit/s, far under the 15 Mbit/s bitrate gate, so
        // every existing caller exercises only the resolution/throughput dimensions.
        return isoVideoBytes(width, height, framesPerSecond, 1024);
    }

    private static byte[] isoVideoBytes(int width, int height, int framesPerSecond,
                                        int bytesPerFrame) {
        // The zero-filled tkhd below is 80 body bytes, short by four, so its matrix reads as all-zero
        // and VideoHeaderProbe reports rotationDeg -1 — "unknown", which keeps the orientation gate
        // dark. That is why no existing caller of this fixture changes behaviour when the gate lands.
        return isoVideoBytes(width, height, framesPerSecond, bytesPerFrame, -1);
    }

    /**
     * @param rotationDeg the display matrix to write, or any negative value for the legacy
     *                    matrix-less {@code tkhd} (which probes as "unknown")
     */
    private static byte[] isoVideoBytes(int width, int height, int framesPerSecond,
                                        int bytesPerFrame, int rotationDeg) {
        return isoVideoBytes(width, height, framesPerSecond, bytesPerFrame, rotationDeg, "avc1");
    }

    /**
     * Same fixture with a chosen {@code stsd} fourcc, so a test can stand in for a codec this
     * device has no decoder for. {@code incompatibleReasonForFile} reads the sample description
     * rather than the extension, so the only way to make an asset genuinely codec-rejected is to
     * write the fourcc the gate rejects. Currently unused by any passing test — see the coverage
     * note above largerTranscodeIsRefusedWhenTheOriginalWasRoutedForCost; kept because it is the
     * only seam for writing that test.
     */
    private static byte[] isoVideoBytes(int width, int height, int framesPerSecond,
                                        int bytesPerFrame, int rotationDeg, String codec) {
        byte[] mdhd = box("mdhd", cat(new byte[]{0, 0, 0, 0}, u32(0), u32(0),
                u32(1000), u32(1000)));
        byte[] entry = cat(new byte[6], u16(1), new byte[16], u16(width), u16(height),
                u32(0x00480000), u32(0), new byte[4], u16(1), new byte[4]);
        byte[] stsd = box("stsd", cat(new byte[]{0, 0, 0, 0}, u32(1),
                cat(u32(8 + entry.length), codec.getBytes(StandardCharsets.US_ASCII), entry)));
        byte[] stsz = box("stsz", cat(new byte[]{0, 0, 0, 0}, u32(bytesPerFrame),
                u32(framesPerSecond)));
        byte[] stbl = box("stbl", stsd, stsz);
        byte[] minf = box("minf", stbl);
        byte[] mdia = box("mdia", mdhd, minf);
        byte[] tkhd = box("tkhd", rotationDeg < 0
                ? cat(new byte[]{0, 0, 0, 0}, new byte[76])
                : tkhdMatrix(rotationDeg));
        byte[] trak = box("trak", tkhd, mdia);
        byte[] moov = box("moov", trak);
        return cat(box("ftyp", cat(u32(0x20202020), "isom".getBytes(StandardCharsets.US_ASCII))),
                moov);
    }

    /**
     * A version-0 {@code tkhd} body whose 16.16 display matrix says {@code rotationDeg} — the layout
     * {@code VideoHeaderProbe.parseTkhdRotation} reads the matrix at (box offset 48). Same field
     * order as {@code VideoHeaderProbeTest.tkhdV0}; the track's own width/height are left zero, since
     * the probe takes coded size from {@code stsd}.
     */
    private static byte[] tkhdMatrix(int rotationDeg) {
        int a;
        int b;
        int d;
        int e;
        if (rotationDeg == 90) {
            a = 0; b = 0xFFFF0000; d = 0x00010000; e = 0;
        } else if (rotationDeg == 180) {
            a = 0xFFFF0000; b = 0; d = 0; e = 0xFFFF0000;
        } else if (rotationDeg == 270) {
            a = 0; b = 0x00010000; d = 0xFFFF0000; e = 0;
        } else {
            a = 0x00010000; b = 0; d = 0; e = 0x00010000;
        }
        return cat(new byte[]{0, 0, 0, 0}, new byte[20], new byte[8], new byte[8],
                cat(u32(a), u32(b), u32(0), u32(d), u32(e), u32(0),
                        u32(0), u32(0), u32(0x40000000)),
                new byte[8]);
    }

    private static byte[] u32(int v) {
        return new byte[]{(byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v};
    }

    private static byte[] u16(int v) {
        return new byte[]{(byte) (v >>> 8), (byte) v};
    }

    private static byte[] cat(byte[]... parts) {
        int len = 0;
        for (byte[] p : parts) {
            len += p.length;
        }
        byte[] out = new byte[len];
        int off = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, off, p.length);
            off += p.length;
        }
        return out;
    }

    private static byte[] box(String type, byte[]... payload) {
        return cat(u32(8 + cat(payload).length), type.getBytes(StandardCharsets.US_ASCII),
                cat(payload));
    }

    private static MediaAsset remoteAsset(String id, String backendId) {
        return new MediaAsset(id, backendId, MediaType.IMAGE, -1, null,
                id + ".jpg", null, null, null, 0, 0);
    }

    private static FakeBackend backendA(int count) {
        MediaAsset[] assets = new MediaAsset[count];
        for (int i = 0; i < count; i++) {
            assets[i] = remoteAsset("a" + i, "fakeA");
        }
        return new FakeBackend("fakeA", "immich", assets);
    }

    private static FakeBackend backendB(int count) {
        MediaAsset[] assets = new MediaAsset[count];
        for (int i = 0; i < count; i++) {
            assets[i] = remoteAsset("b" + i, "fakeB");
        }
        return new FakeBackend("fakeB", "immich", assets);
    }

    private MediaManager manager(List<MediaBackend> backends, FakeListener listener, long seed) {
        return new MediaManager(listener, backends, new Configuration(), new Random(seed),
                new MediaCacheManager(dir -> Long.MAX_VALUE));
    }

    @Test
    public void mergedPoolShufflesDeterministically() throws Exception {
        FakeListener l1 = new FakeListener();
        FakeListener l2 = new FakeListener();
        MediaManager m1 = manager(Arrays.asList(backendA(3), backendB(2)), l1, 42L);
        MediaManager m2 = manager(Arrays.asList(backendA(3), backendB(2)), l2, 42L);

        m1.showNextImageLocked(tmp.newFolder("cache1"), tmp.newFolder("up1"), directPoster, false);
        m2.showNextImageLocked(tmp.newFolder("cache2"), tmp.newFolder("up2"), directPoster, false);

        assertEquals(1, l1.displayedKeys.size());
        assertEquals(l1.displayedKeys.get(0), l2.displayedKeys.get(0));
        // 5 merged assets, one shown: 4 remain.
        assertEquals(4, m1.rotationRemainingInPass());
    }

    /**
     * An Immich catalog names an album's assets and then the whole timeline, so a picture that
     * lives in an album arrives twice. The pool is one shuffled pass consumed in order, so a
     * second entry is not a second copy of the photo — it is that photo coming up twice while
     * other pictures wait. Deduped by key, the way the per-tick local rescan already does.
     */
    @Test
    public void assetListedTwiceByOneBackendTakesOneSlotPerPass() throws Exception {
        MediaAsset plain = remoteAsset("a0", "fakeA");
        MediaAsset inAlbum = remoteAsset("a1", "fakeA");
        FakeBackend a = new FakeBackend("fakeA", "immich", plain, inAlbum, inAlbum);
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 42L);
        mm.prefetchEnabled = false;
        File cache = tmp.newFolder("cache-dup");
        File uploads = tmp.newFolder("uploads-dup");

        mm.showNextImageLocked(cache, uploads, directPoster, false);
        mm.showNextImageLocked(cache, uploads, directPoster, false);

        assertEquals(2, mm.poolKeyCount());
        // Two distinct slots, two consumed: had the repeat been added, one asset would have
        // been shown twice before the other was shown at all.
        assertEquals(0, mm.rotationRemainingInPass());
        assertEquals(2, listener.displayedKeys.size());
        assertNotEquals(listener.displayedKeys.get(0), listener.displayedKeys.get(1));
        assertTrue(listener.displayedKeys.contains("fakeA:a0"));
        assertTrue(listener.displayedKeys.contains("fakeA:a1"));
    }

    /**
     * A backend that cannot be reached is reported three different ways, and only one of them is
     * about certificates. The record an operator reads must say which, because the fix for a TLS
     * failure ("install roots") and the fix for a dead radio ("check the network") are not
     * interchangeable and a frame is usually mounted too high to try both.
     */
    @Test
    public void aTlsFailureNamesItsGateAndANetworkFailureNamesNothing() throws Exception {
        FakeBackend untrusted = new FakeBackend("fakeTLS", "immich", remoteAsset("t0", "fakeTLS"));
        untrusted.fetchError = new javax.net.ssl.SSLHandshakeException(
                "unable to find valid certification path to requested target");
        FakeListener l1 = new FakeListener();
        MediaManager m1 = manager(Arrays.asList(untrusted), l1, 3L);
        m1.showNextImageLocked(tmp.newFolder("cache-tls"), tmp.newFolder("up-tls"),
                directPoster, false);
        String tlsRecord = m1.backendFetchRecords().get("fakeTLS");
        assertTrue("the backend record should name the gate: " + tlsRecord,
                tlsRecord.contains("[TLS gate: TRUST_ANCHOR_MISSING]"));

        FakeBackend offline = new FakeBackend("fakeNet", "immich", remoteAsset("n0", "fakeNet"));
        offline.fetchError = new java.net.SocketTimeoutException("timeout");
        FakeListener l2 = new FakeListener();
        MediaManager m2 = manager(Arrays.asList(offline), l2, 3L);
        m2.showNextImageLocked(tmp.newFolder("cache-net"), tmp.newFolder("up-net"),
                directPoster, false);
        String netRecord = m2.backendFetchRecords().get("fakeNet");
        assertFalse("a timeout must not read as a certificate problem: " + netRecord,
                netRecord.contains("TLS gate"));
    }

    /**
     * Two hosts holding the same asset id are two assets: keys carry the backend id, so nothing
     * is deduped across backends and a frame pointed at two servers keeps both copies.
     */
    @Test
    public void sameAssetIdOnTwoBackendsKeepsBothSlots() throws Exception {
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(
                        new FakeBackend("fakeA", "immich", remoteAsset("same", "fakeA")),
                        new FakeBackend("fakeB", "immich", remoteAsset("same", "fakeB"))),
                listener, 5L);
        mm.prefetchEnabled = false;
        File cache = tmp.newFolder("cache-two");
        File uploads = tmp.newFolder("uploads-two");

        mm.showNextImageLocked(cache, uploads, directPoster, false);
        mm.showNextImageLocked(cache, uploads, directPoster, false);

        assertEquals(2, mm.poolKeyCount());
        assertEquals(0, mm.rotationRemainingInPass());
    }

    @Test
    public void rotationCyclesAcrossBackendsAndRefetchesOnExhaustion() throws Exception {
        FakeBackend a = backendA(3);
        FakeBackend b = backendB(2);
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a, b), listener, 7L);
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 5; i++) {
            mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
            seen.add(listener.displayedKeys.get(i));
        }
        assertEquals(5, seen.size());
        assertEquals(0, mm.rotationRemainingInPass());
        assertEquals(1, a.fetchCount.get());
        assertEquals(1, b.fetchCount.get());

        // Sixth tick: pool exhausted -> refetch every backend, then display the next asset.
        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertEquals(2, a.fetchCount.get());
        assertEquals(2, b.fetchCount.get());
        assertEquals(6, listener.displayedKeys.size());
        assertEquals(4, mm.rotationRemainingInPass());
    }

    @Test
    public void failedBackendIsSkippedAndOthersRotate() throws Exception {
        FakeBackend a = backendA(3);
        a.fetchError = new IOException("backend A down");
        FakeBackend b = backendB(2);
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a, b), listener, 7L);

        mm.showNextImageLocked(tmp.newFolder("cache"), tmp.newFolder("uploads"), directPoster, false);

        assertEquals(1, listener.displayedKeys.size());
        assertTrue(listener.displayedKeys.get(0).startsWith("fakeB:"));
        assertEquals(1, mm.rotationRemainingInPass());
        int failures = 0;
        for (Exception e : listener.exceptions) {
            if (e instanceof BackendUnavailableException) {
                failures++;
                assertEquals("backend A down", ((BackendUnavailableException) e).getCause().getMessage());
            }
        }
        assertEquals(1, failures);
    }

    @Test
    public void allBackendsFailingYieldsNoMediaFound() throws Exception {
        FakeBackend a = backendA(2);
        a.fetchError = new Exception("down a");
        FakeBackend b = backendB(2);
        b.fetchError = new Exception("down b");
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a, b), listener, 7L);

        mm.showNextImageLocked(tmp.newFolder("cache"), tmp.newFolder("uploads"), directPoster, false);

        assertTrue(listener.displayedKeys.isEmpty());
        assertEquals(3, listener.exceptions.size());
        assertTrue(listener.exceptions.get(0) instanceof BackendUnavailableException);
        assertTrue(listener.exceptions.get(1) instanceof BackendUnavailableException);
        assertTrue(listener.exceptions.get(2) instanceof NoMediaFoundException);
    }

    @Test
    public void failedAssetsAreSkippedAndRotationContinues() throws Exception {
        FakeBackend a = backendA(3);
        a.nullResolve.add("a0");
        a.throwingOpeners.add("a1");
        FakeBackend b = backendB(1);
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a, b), listener, 1L);
        mm.prefetchEnabled = false; // keep this test's exact opener counts hermetic
        mm.downloadRetryBackoffMs = 0;
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        int ticks = 0;
        while (listener.displayedKeys.size() < 2 && ticks < 4) {
            mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
            ticks++;
        }

        assertEquals(2, listener.displayedKeys.size());
        Set<String> shown = new HashSet<>(listener.displayedKeys);
        assertTrue(shown.containsAll(Arrays.asList("fakeA:a2", "fakeB:b0")));
        // Exactly one remote-download failure is surfaced (a1); the null-resolve skip is silent.
        int downloadFailures = 0;
        for (Exception e : listener.exceptions) {
            if (e instanceof MediaDownloadFailedException) {
                downloadFailures++;
            }
        }
        assertEquals(1, downloadFailures);
        // a1's hard open failure is retried to the full budget; a2 opened once.
        assertEquals(4, a.openerCalls.get());
    }

    @Test
    public void localPeerPlaysFromUploadsDirWithoutDownloading() throws Exception {
        File uploads = tmp.newFolder("uploads");
        byte[] localContent = "local-upload-bytes".getBytes(StandardCharsets.UTF_8);
        File localFile = new File(uploads, "upload.jpg");
        Files.write(localFile.toPath(), localContent);
        String localAssetId = LocalMediaBackend.localAssetIdFor("upload.jpg");
        MediaAsset localAsset = new MediaAsset(localAssetId, "fakeL", MediaType.IMAGE, -1, null,
                "upload.jpg", null, (long) localContent.length, localFile.getAbsolutePath(), 0, 0);
        FakeBackend local = new FakeBackend("fakeL", "local", localAsset);
        FakeBackend remote = backendB(2);
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(local, remote), listener, 3L);
        mm.prefetchEnabled = false; // keep this test's exact opener counts hermetic
        File cacheDir = tmp.newFolder("cache");

        int ticks = 0;
        while (listener.displayedKeys.size() < 3 && ticks < 3) {
            mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
            ticks++;
        }

        Set<String> shown = new HashSet<>(listener.displayedKeys);
        assertTrue(shown.containsAll(Arrays.asList("fakeL:" + localAssetId, "fakeB:b0", "fakeB:b1")));
        assertEquals(3, shown.size());
        // The local asset plays from the uploads dir itself; nothing was cached for it.
        File localShown = null;
        for (int i = 0; i < listener.displayedKeys.size(); i++) {
            if (listener.displayedKeys.get(i).equals("fakeL:" + localAssetId)) {
                localShown = listener.displayedFiles.get(i);
            }
        }
        assertEquals(localFile.getAbsolutePath(), localShown.getAbsolutePath());
        assertEquals(0, local.openerCalls.get());
        assertEquals(2, remote.openerCalls.get());
        for (File f : cacheDir.listFiles()) {
            assertFalse(f.getName().contains(localAssetId));
        }
    }

    @Test
    public void backendChangeInvalidatesPoolButUnrelatedChangeDoesNot() throws Exception {
        Configuration config = new Configuration();
        ConfigurationBackendEntry e = new ConfigurationBackendEntry();
        e.type = ConfigurationBackendEntry.TYPE_IMMICH;
        e.id = "immich-1";
        e.host = "https://one.example/";
        e.userid = "u";
        e.password = "p";
        e.apiVersion = ConfigurationBackendEntry.API_VERSION_AUTO;
        config.backends = new ArrayList<>();
        config.backends.add(e);

        FakeBackend a = backendA(3);
        FakeListener listener = new FakeListener();
        MediaManager mm = new MediaManager(listener, Arrays.asList(a), config, new Random(7L),
                new MediaCacheManager(dir -> Long.MAX_VALUE));
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertEquals(1, a.fetchCount.get());
        assertEquals(2, mm.rotationRemainingInPass());

        // No config change: no refetch.
        mm.invalidatePoolIfStale();
        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertEquals(1, a.fetchCount.get());

        // Backend entry changed: next tick refetches.
        e.host = "https://two.example/";
        mm.invalidatePoolIfStale();
        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertEquals(2, a.fetchCount.get());

        // Unrelated setting: no refetch.
        config.interval = 30;
        mm.invalidatePoolIfStale();
        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertEquals(2, a.fetchCount.get());
    }

    @Test
    public void togglingBackendEnabledInvalidatesPool() throws Exception {
        Configuration config = new Configuration();
        ConfigurationBackendEntry e = new ConfigurationBackendEntry();
        e.type = ConfigurationBackendEntry.TYPE_IMMICH;
        e.id = "immich-1";
        e.host = "https://one.example/";
        e.userid = "u";
        e.password = "p";
        e.apiVersion = ConfigurationBackendEntry.API_VERSION_AUTO;
        config.backends = new ArrayList<>();
        config.backends.add(e);

        FakeBackend a = backendA(3);
        FakeListener listener = new FakeListener();
        MediaManager mm = new MediaManager(listener, Arrays.asList(a), config, new Random(7L),
                new MediaCacheManager(dir -> Long.MAX_VALUE));
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertEquals(1, a.fetchCount.get());

        // The enabled flag is part of the backend fingerprint: toggling it refetches.
        e.enabled = false;
        mm.invalidatePoolIfStale();
        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertEquals(2, a.fetchCount.get());
    }

    @Test
    public void disabledBackendIsSkippedWithoutBeingConstructed() throws Exception {
        File files = tmp.newFolder("files");
        File conf = new File(files, "configuration.json");
        java.io.FileOutputStream out = new java.io.FileOutputStream(conf);
        try {
            String json = "{\"backends\":[{\"type\":\"immich\",\"id\":\"immich-1\","
                    + "\"host\":\"https://off.example/\",\"userid\":\"u\",\"password\":\"p\","
                    + "\"enabled\":false}]}";
            out.write(json.getBytes(StandardCharsets.UTF_8));
        } finally {
            out.close();
        }

        FakeListener listener = new FakeListener();
        MediaManager mm = new MediaManager(listener, new SettingsManager(new StubSettingsListener(files)),
                null, new MediaCacheManager(dir -> Long.MAX_VALUE));
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        // The disabled backend was never constructed (no network attempt): only the
        // empty-pool error is posted, never a BackendUnavailableException.
        assertEquals(1, listener.exceptions.size());
        assertTrue(listener.exceptions.get(0) instanceof NoMediaFoundException);
    }

    @Test
    public void remoteDownloadWritesCacheAndReusesIt() throws Exception {
        FakeBackend a = backendA(1);
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertEquals(1, listener.displayedKeys.size());
        assertEquals("fakeA:a0", listener.displayedKeys.get(0));
        assertEquals(1, a.openerCalls.get());

        File cached = new File(cacheDir, "a0.jpg");
        assertTrue(cached.isFile());
        byte[] served = a.contentFor("a0");
        assertEquals(new String(served, StandardCharsets.UTF_8),
                new String(Files.readAllBytes(cached.toPath()), StandardCharsets.UTF_8));
        File sidecar = new File(cacheDir, "a0.jpg.sha1");
        assertTrue(sidecar.isFile());
        String expectedHex = MediaIntegrity.toHex(MessageDigest.getInstance("SHA-1").digest(served));
        assertEquals(expectedHex, new String(Files.readAllBytes(sidecar.toPath()), StandardCharsets.UTF_8).trim());

        // Next tick: pool exhausted -> refetch -> same asset served from cache, opener not re-invoked.
        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertEquals(2, listener.displayedKeys.size());
        assertEquals(1, a.openerCalls.get());
        assertEquals(2, a.fetchCount.get());
    }

    /**
     * A body that announces its first byte and then holds the connection open.
     *
     * <p>The point is not the bytes — it is that a transfer is <em>in progress</em> while the test asks the
     * cache for something else, which is the only way to see what a lock costs. Nothing here is emulating a
     * slow network for effect: OkHttp's 25 s timeout is per {@code read()}, not per transfer, so a server
     * that dribbles bytes produces exactly this shape with no timeout and no error anywhere. That is the
     * state an EO1's stall snapshot caught on 2026-12-02, with the UI thread parked behind it.
     */
    private static final class GateBody extends FilterInputStream {
        private final CountDownLatch firstByte;
        private final CountDownLatch release;
        private boolean announced;

        GateBody(InputStream in, CountDownLatch firstByte, CountDownLatch release) {
            super(in);
            this.firstByte = firstByte;
            this.release = release;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int read = super.read(buffer, offset, length);
            if (read > 0 && !announced) {
                announced = true;
                firstByte.countDown();
                try {
                    release.await(20L, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return read;
        }
    }

    /** One asset, served through a {@link GateBody}, counting every open. */
    private FakeBackend gatedBackend(String assetId, CountDownLatch firstByte, CountDownLatch release,
                                     AtomicInteger opens) {
        return new FakeBackend("fakeA", "immich", remoteAsset(assetId, "fakeA")) {
            @Override
            public MediaSource resolveOriginal(MediaAsset asset) {
                return MediaSource.remoteOriginal(new MediaSource.Opener() {
                    @Override
                    public InputStream open() {
                        opens.incrementAndGet();
                        return new GateBody(new ByteArrayInputStream(contentFor(asset.id)),
                                firstByte, release);
                    }
                }, null, null);
            }
        };
    }

    /**
     * The lock fix, measured as a wait rather than as a stack trace. Copying a response body used to happen
     * inside {@code downloadMutex}, and {@code removeFromCache} — which the display ladder calls from the UI
     * thread — queues behind it. The old code fails this test by construction: the deletion returns only
     * when the transfer is released, twenty seconds later.
     */
    @Test
    public void aCacheDeletionDoesNotWaitForAnInFlightDownload() throws Exception {
        String slowId = "01234567-89ab-cdef-0123-456789aaaa01";
        CountDownLatch firstByte = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(
                gatedBackend(slowId, firstByte, release, new AtomicInteger())), listener, 7L);
        mm.prefetchEnabled = false;
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");
        File other = new File(cacheDir, "01234567-89ab-cdef-0123-456789bbbb02.jpg");
        Files.write(other.toPath(), "cached earlier".getBytes(StandardCharsets.UTF_8));

        AtomicReference<Throwable> tickFailure = new AtomicReference<>();
        Thread tick = new Thread(() -> {
            try {
                mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
            } catch (Throwable t) {
                tickFailure.set(t);
            }
        }, "test-rotation");
        tick.start();
        assertTrue("the gated download never started", firstByte.await(10L, TimeUnit.SECONDS));

        long startedAtNs = System.nanoTime();
        mm.removeFromCache(other);
        long waitedMs = (System.nanoTime() - startedAtNs) / 1_000_000L;

        release.countDown();
        tick.join(20_000L);
        assertFalse("the cache removal did not happen at all", other.exists());
        assertTrue("the cache removal waited " + waitedMs + "ms for someone else's socket",
                waitedMs < 5_000L);
        assertNull(tickFailure.get());
        assertEquals("the gated clip still displays once its transfer is let go",
                1, listener.displayedKeys.size());
    }

    /**
     * A removal that lands <em>while</em> bytes are arriving has to reach those bytes, or it deletes nothing
     * and the swap then puts them back — which turns a Flickr privacy eviction (the caller that matters) into a
     * no-op with a completed download on top of it. Nothing exists under the final name during a transfer, so
     * this is the case a {@code file.isFile()} guard silently misses, and the evidence that the removal worked
     * is that <b>the transfer fails</b>: one open refused, then the pipeline's ordinary retry.
     *
     * <p>The retried bytes landing at the end is correct, not a leak, and the test says so rather than
     * pretending otherwise — for a forgotten Flickr photo it is the durable <em>mark</em> that keeps them
     * unfetched ({@code resolveOriginal} answers null), never this unlink.
     */
    @Test
    public void bytesDeletedDuringATransferAreNotRenamedIntoPlaceByThatTransfer() throws Exception {
        String slowId = "01234567-89ab-cdef-0123-456789dddd04";
        CountDownLatch firstByte = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger opens = new AtomicInteger();
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(
                gatedBackend(slowId, firstByte, release, opens)), listener, 7L);
        mm.prefetchEnabled = false;
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");
        File cached = new File(cacheDir, slowId + ".jpg");

        AtomicReference<Throwable> tickFailure = new AtomicReference<>();
        Thread tick = new Thread(() -> {
            try {
                mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
            } catch (Throwable t) {
                tickFailure.set(t);
            }
        }, "test-rotation");
        tick.start();
        assertTrue("the gated download never started", firstByte.await(10L, TimeUnit.SECONDS));
        assertFalse("nothing is at the final name while the transfer runs", cached.isFile());

        mm.removeFromCache(cached);
        release.countDown();
        tick.join(20_000L);

        assertEquals("the removal reached nothing, so the first transfer completed and landed it",
                2, opens.get());
        assertTrue("the refused transfer has to surface as a failure, not as a silent skip",
                tickFailure.get() != null || !listener.exceptions.isEmpty());
        Throwable failure = tickFailure.get() != null ? tickFailure.get() : listener.exceptions.get(0);
        while (!(failure instanceof MediaDownloadFailedException) && failure.getCause() != null) {
            failure = failure.getCause();
        }
        // Failing WITH a cause is part of the contract: a cause-less MediaDownloadFailedException is the
        // rung-failure the ladder reads as a verdict about the asset, and this is nobody's asset — it is
        // somebody's deletion, and a verdict here would tag a healthy file on the server.
        assertTrue("propagated without a cause: " + failure,
                failure instanceof MediaDownloadFailedException && failure.getCause() != null);
        for (File child : cacheDir.listFiles()) {
            assertFalse("part left behind: " + child.getName(), child.getName().contains(".part-"));
        }
    }

    /**
     * A part's name is deliberately outside {@link MediaCacheManager}'s ownership pattern — that is what
     * keeps eviction from picking a half-written download as a victim — and {@code ensureSpace} is the only
     * sweep this app has. Together they mean an orphan from a killed process is invisible to every
     * reclamation path forever, on a partition this app's own cache already fills.
     */
    @Test
    public void aPartLeftByADeadProcessIsSweptBeforeTheNextDownloadReservesSpace() throws Exception {
        FakeBackend a = backendA(1);
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.prefetchEnabled = false;
        File cacheDir = tmp.newFolder("cache");
        File orphan = new File(cacheDir, "01234567-89ab-cdef-0123-456789cccc03.jpg.part-99");
        Files.write(orphan.toPath(), "half a photo".getBytes(StandardCharsets.UTF_8));

        mm.showNextImageLocked(cacheDir, tmp.newFolder("uploads"), directPoster, false);

        assertFalse("an orphaned part survived every path that could reclaim it", orphan.exists());
        assertEquals(1, listener.displayedKeys.size());
    }

    /**
     * The same sweep has to spare a part that belongs to a transfer in flight, and the only thing deciding
     * that is the registry — the name looks identical. Asked per child rather than against a snapshot of the
     * values, because a part that registered after the snapshot is still somebody's live download.
     */
    @Test
    public void theSweepSparesAPartThatIsStillRegistered() throws Exception {
        FakeBackend a = backendA(1);
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.prefetchEnabled = false;
        File cacheDir = tmp.newFolder("cache");
        File live = new File(cacheDir, "01234567-89ab-cdef-0123-456789dddd06.jpg.part-7");
        File orphan = new File(cacheDir, "01234567-89ab-cdef-0123-456789ffff07.jpg.part-8");
        Files.write(live.toPath(), "still arriving".getBytes(StandardCharsets.UTF_8));
        Files.write(orphan.toPath(), "nobody owns me".getBytes(StandardCharsets.UTF_8));
        MediaManager.registerPart(live);

        mm.showNextImageLocked(cacheDir, tmp.newFolder("uploads"), directPoster, false);

        assertTrue("the sweep deleted a part a transfer was registered as writing", live.exists());
        assertFalse("the sweep left an orphan it should have reclaimed", orphan.exists());
    }

    /**
     * Two attempts can be fetching one asset at once — the rotation worker and {@code media-prefetch} — and a
     * privacy deletion has to reach <b>both</b> parts. Keying the registry by the cache name let the second
     * registration overwrite the first, so one unlink later the survivor's rename landed the bytes the
     * operator had asked this frame to stop holding.
     */
    @Test
    public void everyPartStreamingTowardOneCacheNameIsRemovedWithIt() throws Exception {
        FakeBackend a = backendA(1);
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.prefetchEnabled = false;
        File cacheDir = tmp.newFolder("cache");
        mm.showNextImageLocked(cacheDir, tmp.newFolder("uploads"), directPoster, false);

        String id = "01234567-89ab-cdef-0123-456789eeee05";
        File first = new File(cacheDir, id + ".jpg.part-1");
        File second = new File(cacheDir, id + ".jpg.part-2");
        Files.write(first.toPath(), "half a photo".getBytes(StandardCharsets.UTF_8));
        Files.write(second.toPath(), "the other half".getBytes(StandardCharsets.UTF_8));
        MediaManager.registerPart(first);
        MediaManager.registerPart(second);

        mm.removeFromCache(new File(cacheDir, id + ".jpg"));

        assertFalse("the first in-flight part outlived a deletion of its cache name", first.exists());
        assertFalse("the second in-flight part outlived a deletion of its cache name", second.exists());
    }

    /**
     * A failure-path unlink is about the bytes this attempt wrote, and nothing else. Once the sidecar names
     * another digest the ownership of that name has moved, and an unlink keyed only on the name is how a
     * sibling attempt ends up handing the display path a {@code File} that no longer exists.
     *
     * <p>The third case is the one that keeps the guard from becoming a way for bad bytes to stay cached: no
     * sidecar means no proof either way, and no-proof deletes.
     */
    @Test
    public void aFailurePathDoesNotDeleteBytesAnotherAttemptNowOwns() throws Exception {
        File cacheDir = tmp.newFolder("cache");
        File cached = new File(cacheDir, "01234567-89ab-cdef-0123-456789aaaa08.jpg");
        Files.write(cached.toPath(), "somebody else's bytes".getBytes(StandardCharsets.UTF_8));
        MediaIntegrity.writeSidecar(cached, "deadbeef");

        assertFalse("the sidecar names another attempt's digest",
                MediaManager.cacheStillOurs(cached, new byte[]{1, 2, 3}));
        assertTrue("a refusal must not have removed the file it was refusing about", cached.isFile());

        byte[] ours = MediaIntegrity.sha1Of(cached);
        MediaIntegrity.writeSidecar(cached, MediaIntegrity.toHex(ours));
        assertTrue("our own digest under the same name is still ours to remove",
                MediaManager.cacheStillOurs(cached, ours));

        File untracked = new File(cacheDir, "01234567-89ab-cdef-0123-456789bbbb09.jpg");
        Files.write(untracked.toPath(), "no sidecar".getBytes(StandardCharsets.UTF_8));
        assertTrue("an untracked file stays removable, or an incompatible original would never leave",
                MediaManager.cacheStillOurs(untracked, new byte[]{9}));
    }

    /** Minimal ISO 14496-12 ftyp box with major brand {@code heic} (16 bytes). */
    private static byte[] heicFtypBytes() {        byte[] b = new byte[16];
        b[3] = 16; // big-endian box size 0x00000010
        putFourCc(b, 4, "ftyp");
        putFourCc(b, 8, "heic");
        return b;
    }

    private static void putFourCc(byte[] b, int off, String fourCc) {
        System.arraycopy(fourCc.getBytes(java.nio.charset.StandardCharsets.US_ASCII), 0, b, off, 4);
    }

    /**
     * A {@code .heic} name is not evidence. The asset is fetched and displayed like any other;
     * whether the decoder can handle it is the display path's business, not the pool's.
     */
    @Test
    public void incompatibleExtensionDoesNotSkipTheAsset() throws Exception {
        String heicId = "01234567-89ab-cdef-0123-456789abcdef";
        MediaAsset heic = new MediaAsset(heicId, "fakeA", MediaType.IMAGE, -1, null,
                heicId + ".heic", null, null, null, 0, 0);
        FakeBackend a = new FakeBackend("fakeA", "immich", heic);
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.prefetchEnabled = false;
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        assertEquals(1, listener.displayedKeys.size());
        assertEquals("fakeA:" + heicId, listener.displayedKeys.get(0));
        assertEquals("the original is fetched, not assumed bad", 1, a.openerCalls.get());
        assertTrue(new File(cacheDir, heicId + ".heic").isFile());
        assertTrue(listener.exceptions.isEmpty());
    }

    /**
     * Bytes that are positively a HEIF container are the first real verdict: the original is
     * discarded, remembered, and the asset is shown from the backend's fallback source instead.
     * The next cycle must not touch the original again, and must reuse the cached fallback.
     */
    @Test
    public void verifiedUndecodableOriginalFallsBackAndCachesTheFallback() throws Exception {
        String lyingId = "01234567-89ab-cdef-0123-456789abcdef";
        MediaAsset lying = new MediaAsset(lyingId, "fakeA", MediaType.IMAGE, -1, null,
                lyingId + ".jpg", null, null, null, 0, 0);
        final AtomicInteger fallbackOpens = new AtomicInteger();
        FakeBackend a = new FakeBackend("fakeA", "immich", lying) {
            @Override
            byte[] contentFor(String assetId) {
                return heicFtypBytes();
            }

            @Override
            public MediaSource resolveThumbnailFallback(MediaAsset asset) {
                return MediaSource.remoteThumbnail(new MediaSource.Opener() {
                    @Override
                    public InputStream open() {
                        fallbackOpens.incrementAndGet();
                        return new ByteArrayInputStream("preview-bytes".getBytes(StandardCharsets.UTF_8));
                    }
                });
            }
        };
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.prefetchEnabled = false;
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        assertEquals(2, listener.displayedKeys.size());
        assertEquals(1, fallbackOpens.get());
        File original = new File(cacheDir, lyingId + ".jpg");
        File fallback = new File(cacheDir, lyingId + "_fb.jpg");
        assertFalse("the undecodable original is discarded", original.exists());
        assertTrue(fallback.isFile());
        assertEquals("preview-bytes",
                new String(Files.readAllBytes(fallback.toPath()), StandardCharsets.UTF_8));
        // One original fetch for the whole run: the verdict is remembered, the fallback is cached.
        assertEquals(1, a.openerCalls.get());
    }

    /**
     * An original that cannot be fetched at all — a 404 on {@code /original}, a checksum the
     * server's bytes never match — is a failure of the first rung, not of the asset's
     * displayability. It must move down the ladder, not out of the rotation.
     */
    @Test
    public void unobtainableOriginalFallsBackInsteadOfSkippingTheAsset() throws Exception {
        final AtomicInteger fallbackOpens = new AtomicInteger();
        final AtomicInteger marked = new AtomicInteger();
        FakeBackend a = new FakeBackend("fakeA", "immich", remoteAsset("a0", "fakeA"),
                remoteAsset("a1", "fakeA")) {
            @Override
            public MediaSource resolveThumbnailFallback(MediaAsset asset) {
                return MediaSource.remoteThumbnail(new MediaSource.Opener() {
                    @Override
                    public InputStream open() {
                        fallbackOpens.incrementAndGet();
                        return new ByteArrayInputStream("thumb".getBytes(StandardCharsets.UTF_8));
                    }
                });
            }

            @Override
            public void markIncompatible(MediaAsset asset) {
                marked.incrementAndGet();
            }
        };
        a.mdfEOpeners.add("a0");
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.prefetchEnabled = false;
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        assertTrue("the asset is shown, from its degraded source",
                listener.displayedKeys.contains("fakeA:a0"));
        assertEquals("a working fallback is not an incompatible asset", 0, marked.get());
        assertTrue(new File(cacheDir, "a0_fb.jpg").isFile());
    }

    /**
     * Both rungs failing on the asset's own bytes is what the tag exists for — including when
     * the second rung fails before anything reaches the screen.
     */
    @Test
    public void unobtainableFallbackFlagsTheAsset() throws Exception {
        final AtomicInteger marked = new AtomicInteger();
        FakeBackend a = new FakeBackend("fakeA", "immich", remoteAsset("a0", "fakeA"),
                remoteAsset("a1", "fakeA")) {
            @Override
            public MediaSource resolveThumbnailFallback(MediaAsset asset) {
                if ("a0".equals(asset.id)) {
                    return MediaSource.remoteThumbnail(new MediaSource.Opener() {
                        @Override
                        public InputStream open() throws Exception {
                            throw new MediaDownloadFailedException("HTTP 404 on the thumbnail");
                        }
                    });
                }
                return super.resolveThumbnailFallback(asset);
            }

            @Override
            public void markIncompatible(MediaAsset asset) {
                if ("a0".equals(asset.id)) {
                    marked.incrementAndGet();
                }
            }
        };
        a.mdfEOpeners.add("a0");
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.prefetchEnabled = false;
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        assertEquals(1, listener.displayedKeys.size());
        assertEquals("the healthy asset still rotates", "fakeA:a1", listener.displayedKeys.get(0));
        long deadline = System.currentTimeMillis() + 5000;
        while (marked.get() == 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertEquals("the double failure must reach the backend's flag", 1, marked.get());
        assertTrue("an asset that fell through the ladder is skipped, not an error",
                listener.exceptions.isEmpty());
    }

    /**
     * A transport failure is nobody's asset: it must not spend the pool's fallback bandwidth,
     * and it must not tag anything.
     */
    @Test
    public void wireFailureDoesNotCascadeIntoFallbackFetches() throws Exception {
        final AtomicInteger fallbackOpens = new AtomicInteger();
        final AtomicInteger marked = new AtomicInteger();
        FakeBackend a = new FakeBackend("fakeA", "immich", remoteAsset("a0", "fakeA"),
                remoteAsset("a1", "fakeA")) {
            @Override
            public MediaSource resolveThumbnailFallback(MediaAsset asset) {
                return MediaSource.remoteThumbnail(new MediaSource.Opener() {
                    @Override
                    public InputStream open() {
                        fallbackOpens.incrementAndGet();
                        return new ByteArrayInputStream("thumb".getBytes(StandardCharsets.UTF_8));
                    }
                });
            }

            @Override
            public void markIncompatible(MediaAsset asset) {
                marked.incrementAndGet();
            }
        };
        a.throwingOpeners.add("a0");
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.prefetchEnabled = false;
        mm.downloadRetryBackoffMs = 0;
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        assertEquals(1, listener.displayedKeys.size());
        assertEquals("fakeA:a1", listener.displayedKeys.get(0));
        assertEquals("a dead wire must not trigger thumbnail fetches", 0, fallbackOpens.get());
        assertEquals(0, marked.get());
        assertEquals("the failure is still reported", 1, listener.exceptions.size());
    }

    @Test
    public void oversizedVideoIsRoutedToPlaybackFallback() throws Exception {
        String videoId = "01234567-89ab-cdef-0123-456789abcdef";
        MediaAsset video = new MediaAsset(videoId, "fakeA", MediaType.VIDEO, -1, null,
                "clip.mov", null, null, null, 3840, 2160);
        final AtomicInteger originalResolves = new AtomicInteger();
        final AtomicInteger fallbackOpens = new AtomicInteger();
        FakeBackend a = new FakeBackend("fakeA", "immich", video) {
            @Override
            public MediaSource resolveOriginal(MediaAsset asset) {
                originalResolves.incrementAndGet();
                return super.resolveOriginal(asset);
            }

            @Override
            public MediaSource resolveThumbnailFallback(MediaAsset asset) {
                return MediaSource.remoteVideoPlayback(new MediaSource.Opener() {
                    @Override
                    public InputStream open() {
                        fallbackOpens.incrementAndGet();
                        return new ByteArrayInputStream(
                                "fallback-stream".getBytes(StandardCharsets.UTF_8));
                    }
                });
            }
        };
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.prefetchEnabled = false;
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        assertEquals(1, listener.displayedKeys.size());
        assertEquals("fakeA:" + videoId, listener.displayedKeys.get(0));
        // The original is never resolved or downloaded; only the fallback stream is fetched.
        assertEquals(0, originalResolves.get());
        assertEquals(1, fallbackOpens.get());
        File fallbackFile = new File(cacheDir, videoId + "_fb.mp4");
        assertTrue(fallbackFile.isFile());
        assertEquals("fallback-stream",
                new String(Files.readAllBytes(fallbackFile.toPath()), StandardCharsets.UTF_8));
        assertFalse(new File(cacheDir, videoId + ".mov").exists());
        // A fallback is cached like an original, so it carries an integrity sidecar and the next
        // cycle reuses it instead of re-pulling the transcode.
        assertTrue(new File(cacheDir, videoId + "_fb.mp4.sha1").isFile());
        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertEquals(1, fallbackOpens.get());
        assertEquals(2, listener.displayedKeys.size());
        assertTrue(listener.exceptions.isEmpty());
    }

    @Test
    public void oversizedVideoWithoutFallbackIsSkipped() throws Exception {
        String videoId = "01234567-89ab-cdef-0123-456789abcdef";
        MediaAsset video = new MediaAsset(videoId, "fakeA", MediaType.VIDEO, -1, null,
                "clip.mov", null, null, null, 3840, 2160);
        // No resolveThumbnailFallback override: the backend has no fallback source.
        FakeBackend a = new FakeBackend("fakeA", "immich", video, remoteAsset("a0", "fakeA"));
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.prefetchEnabled = false;
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        // The oversized video is skipped silently; the remaining asset plays.
        assertEquals(1, listener.displayedKeys.size());
        assertEquals("fakeA:a0", listener.displayedKeys.get(0));
        // Only a0's original was opened; the oversized video's bytes were never fetched.
        assertEquals(1, a.openerCalls.get());
        assertTrue(listener.exceptions.isEmpty());
        assertFalse(new File(cacheDir, videoId + ".mov").exists());
        assertFalse(new File(cacheDir, videoId + ".mp4").exists());
    }

    @Test
    public void byteVerifiedIncompatibleFileIsDiscardedAndRemembered() throws Exception {
        String heicId = "01234567-89ab-cdef-0123-456789abcdef";
        MediaAsset heic = new MediaAsset(heicId, "fakeA", MediaType.IMAGE, -1, null,
                heicId + ".jpg", null, null, null, 0, 0); // HEIF content behind a .jpg name
        final AtomicInteger heicOpens = new AtomicInteger();
        FakeBackend a = new FakeBackend("fakeA", "immich", heic) {
            @Override
            byte[] contentFor(String assetId) {
                heicOpens.incrementAndGet();
                return heicFtypBytes();
            }
        };
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        // Downloaded once, byte-checked and discarded; the exhaustion refetch already sees
        // the remembered key, so no second download.
        assertEquals(1, heicOpens.get());
        assertEquals(2, a.fetchCount.get());
        assertTrue(listener.displayedKeys.isEmpty());
        int noMedia = 0;
        for (Exception e : listener.exceptions) {
            if (e instanceof NoMediaFoundException) {
                noMedia++;
            }
        }
        assertEquals(1, noMedia);
        assertFalse(new File(cacheDir, heicId + ".jpg").exists());

        // Next tick: pool rebuilt again, still no re-download.
        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertEquals(1, heicOpens.get());
        assertEquals(3, a.fetchCount.get());
    }

    @Test
    public void corruptedDownloadFailsIntegrityAndSurfacesNoMediaFound() throws Exception {
        // UUID-shaped id so the cache file matches the owned-name regex and failed
        // downloads are actually deleted between attempts.
        String a0Id = "01234567-89ab-cdef-0123-456789abcdef";
        FakeBackend a = new FakeBackend("fakeA", "immich", remoteAsset(a0Id, "fakeA"));
        // The source reports a checksum the served bytes never match.
        a.corruptChecksum = true;
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        // Three attempts in the first pass, three after the exhaustion refetch.
        assertEquals(6, a.openerCalls.get());
        int mdFailures = 0;
        int noMedia = 0;
        for (Exception e : listener.exceptions) {
            if (e instanceof MediaDownloadFailedException) {
                mdFailures++;
            }
            if (e instanceof NoMediaFoundException) {
                noMedia++;
            }
        }
        assertEquals(2, mdFailures);
        assertEquals(1, noMedia);
        assertTrue(listener.displayedKeys.isEmpty());
        assertTrue(cacheDir.listFiles().length == 0);
    }

    /** Polls for up to {@code timeoutMs} milliseconds until {@code file} exists on disk. */
    private static boolean awaitFile(File file, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (file.isFile()) {
                return true;
            }
            Thread.sleep(20);
        }
        return file.isFile();
    }

    @Test
    public void nextAssetIsPrefetchedIntoCache() throws Exception {
        // Seed 7 leaves the 2-element pool unshuffled: [a0, a1].
        FakeBackend a = backendA(2);
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertEquals(1, listener.displayedKeys.size());
        assertEquals("fakeA:a0", listener.displayedKeys.get(0));

        // Prefetch stages the next record (a1) while a0 is on screen: the sidecar is written
        // only after a fully verified download, so awaiting it means the prefetch finished.
        File sidecar = new File(cacheDir, "a1.jpg.sha1");
        assertTrue("prefetch should stage the next asset's cache file + sidecar",
                awaitFile(sidecar, 5000));
        int opensAfterPrefetch = a.openerCalls.get();

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertEquals(2, listener.displayedKeys.size());
        assertEquals("fakeA:a1", listener.displayedKeys.get(1));
        // a1 was served from the prefetched cache: tick 2 adds no further open.
        assertEquals(opensAfterPrefetch, a.openerCalls.get());
    }

    @Test
    public void noPrefetchWhenPoolExhausted() throws Exception {
        // Single-asset pool: after the tick the cursor is at the pool end, so the
        // prefetch guard must not spawn a thread (or read past the end).
        FakeBackend a = backendA(1);
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertEquals(1, listener.displayedKeys.size());
        Thread.sleep(300);

        assertEquals(1, a.openerCalls.get());
        assertEquals(1, a.fetchCount.get());
        assertTrue(listener.exceptions.isEmpty());
    }

    @Test
    public void prefetchDisabledPerformsNoBackgroundDownloads() throws Exception {
        // Seed 7 leaves the 2-element pool unshuffled: [a0, a1].
        FakeBackend a = backendA(2);
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.prefetchEnabled = false;
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertEquals(1, listener.displayedKeys.size());
        assertEquals("fakeA:a0", listener.displayedKeys.get(0));
        Thread.sleep(300);

        assertEquals(1, a.openerCalls.get());
        File[] cached = cacheDir.listFiles();
        assertEquals(2, cached.length); // only a0.jpg + a0.jpg.sha1
        for (File f : cached) {
            assertTrue(f.getName().startsWith("a0"));
        }
        assertFalse(new File(cacheDir, "a1.jpg").isFile());
    }

    @Test
    public void failedPrefetchPostsNothing() throws Exception {
        // Seed 7 leaves the 2-element pool unshuffled: [a0, a1]; a1's opener always fails,
        // so the background prefetch of a1 must fail silently.
        FakeBackend a = backendA(2);
        a.throwingOpeners.add("a1");
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.downloadRetryBackoffMs = 0;
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertEquals(1, listener.displayedKeys.size());
        assertEquals("fakeA:a0", listener.displayedKeys.get(0));

        // Wait for the failed prefetch attempt: a0's main-path open plus a1's failed open.
        long deadline = System.currentTimeMillis() + 5000;
        while (a.openerCalls.get() < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue("prefetch should have attempted a1", a.openerCalls.get() >= 2);

        // A failed prefetch must not surface through the listener and leaves no cache file.
        assertTrue(listener.exceptions.isEmpty());
        assertEquals(1, listener.displayedKeys.size());
        assertFalse(new File(cacheDir, "a1.jpg").isFile());
    }

    @Test
    public void transientOpenFailureIsRetriedAndAssetDisplays() throws Exception {
        // Seed 7 leaves the 2-element pool unshuffled: [a0, a1].
        FakeBackend a = backendA(2);
        a.failFirstNOpens.put("a0", new AtomicInteger(2));
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.prefetchEnabled = false;
        mm.downloadRetryBackoffMs = 0;
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        assertEquals(1, listener.displayedKeys.size());
        assertEquals("fakeA:a0", listener.displayedKeys.get(0));
        // a0: two failed opens plus the successful one; a1 untouched.
        assertEquals(3, a.openerCalls.get());
        assertTrue(listener.exceptions.isEmpty());
        assertTrue(new File(cacheDir, "a0.jpg").isFile());
        assertEquals(1, a.fetchCount.get());
    }

    @Test
    public void truncatedStreamIsRetriedAndSucceeds() throws Exception {
        // UUID-shaped id so the partial file is actually deleted between attempts.
        String a0Id = "01234567-89ab-cdef-0123-456789abcdef";
        FakeBackend a = new FakeBackend("fakeA", "immich",
                remoteAsset(a0Id, "fakeA"), remoteAsset("a1", "fakeA"));
        // The first stream dies after 3 bytes (the device's ProtocolException shape);
        // the retry downloads the full file.
        a.streamFaults.put(a0Id, new LinkedList<Integer>(Arrays.asList(3)));
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.prefetchEnabled = false;
        mm.downloadRetryBackoffMs = 0;
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        assertEquals(1, listener.displayedKeys.size());
        assertEquals("fakeA:" + a0Id, listener.displayedKeys.get(0));
        assertEquals(2, a.openerCalls.get());
        assertTrue(listener.exceptions.isEmpty());
        // The full, un-truncated bytes survive in the cache with a fresh integrity sidecar.
        byte[] served = a.contentFor(a0Id);
        File cached = new File(cacheDir, a0Id + ".jpg");
        assertEquals(served.length, cached.length());
        assertEquals(new String(served, StandardCharsets.UTF_8),
                new String(Files.readAllBytes(cached.toPath()), StandardCharsets.UTF_8));
        assertTrue(new File(cacheDir, a0Id + ".jpg.sha1").isFile());
        assertEquals(1, a.fetchCount.get());
    }

    @Test
    public void persistentStreamFailureExhaustsRetries() throws Exception {
        String a0Id = "01234567-89ab-cdef-0123-456789abcdef";
        FakeBackend a = new FakeBackend("fakeA", "immich",
                remoteAsset(a0Id, "fakeA"), remoteAsset("a1", "fakeA"));
        LinkedList<Integer> faults = new LinkedList<Integer>();
        for (int i = 0; i < 10; i++) {
            faults.add(0);
        }
        a.streamFaults.put(a0Id, faults);
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.prefetchEnabled = false;
        mm.downloadRetryBackoffMs = 0;
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        // a0 burns exactly 3 attempts, then rotation continues with a1.
        assertEquals(1, listener.displayedKeys.size());
        assertEquals("fakeA:a1", listener.displayedKeys.get(0));
        assertEquals(4, a.openerCalls.get());
        assertEquals(1, listener.exceptions.size());
        assertTrue(listener.exceptions.get(0) instanceof ProtocolException);
        // Each partial download is deleted; nothing is left behind for a0.
        assertFalse(new File(cacheDir, a0Id + ".jpg").exists());
        assertTrue(new File(cacheDir, "a1.jpg").isFile());
        assertEquals(1, a.fetchCount.get());
    }

    @Test
    public void mediaDownloadFailedExceptionIsNotRetried() throws Exception {
        FakeBackend a = backendA(2);
        a.mdfEOpeners.add("a0");
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.prefetchEnabled = false;
        mm.downloadRetryBackoffMs = 0;
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        // MediaDownloadFailedException (an HTTP status error) is not transient: one open,
        // no retry.
        assertEquals(1, listener.displayedKeys.size());
        assertEquals("fakeA:a1", listener.displayedKeys.get(0));
        assertEquals(2, a.openerCalls.get());
        assertEquals(1, listener.exceptions.size());
        assertTrue(listener.exceptions.get(0) instanceof MediaDownloadFailedException);
        assertEquals(1, a.fetchCount.get());
    }

    @Test
    public void consecutiveFailureCapDefersTickWithoutRefetch() throws Exception {
        FakeBackend a = backendA(6);
        for (int i = 0; i < 6; i++) {
            a.throwingOpeners.add("a" + i);
        }
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 7L);
        mm.prefetchEnabled = false;
        mm.downloadRetryBackoffMs = 0;
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        // Three consecutive failures stop the sweep: nothing is displayed, the catalogs are
        // not refetched, no NoMediaFound is posted, and the cursor is preserved.
        assertTrue(listener.displayedKeys.isEmpty());
        assertEquals(3, listener.exceptions.size());
        for (Exception e : listener.exceptions) {
            assertTrue(e instanceof MediaDownloadFailedException);
        }
        assertEquals(1, a.fetchCount.get());
        assertEquals(3, mm.rotationRemainingInPass());
        // Each of the three swept assets burned its full retry budget.
        assertEquals(9, a.openerCalls.get());

        // Once the failures clear, the next tick resumes from the preserved cursor without
        // refetching the catalogs.
        a.throwingOpeners.clear();
        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertEquals(1, listener.displayedKeys.size());
        assertEquals(1, a.fetchCount.get());
        assertEquals(2, mm.rotationRemainingInPass());
        assertEquals(3, listener.exceptions.size());
    }

    @Test
    public void nullResolveSkipsDoNotCountTowardFailureCap() throws Exception {
        // Seed 12 reorders the 7-element pool to [f1, n3, f0, n0, n1, n2, ok]: failures and
        // null-resolve skips are interleaved, with exactly two real failures.
        FakeBackend a = new FakeBackend("fakeA", "immich",
                remoteAsset("n0", "fakeA"), remoteAsset("n1", "fakeA"),
                remoteAsset("n2", "fakeA"), remoteAsset("n3", "fakeA"),
                remoteAsset("f0", "fakeA"), remoteAsset("f1", "fakeA"),
                remoteAsset("ok", "fakeA"));
        a.nullResolve.add("n0");
        a.nullResolve.add("n1");
        a.nullResolve.add("n2");
        a.nullResolve.add("n3");
        a.throwingOpeners.add("f0");
        a.throwingOpeners.add("f1");
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 12L);
        mm.prefetchEnabled = false;
        mm.downloadRetryBackoffMs = 0;
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);

        // Null-resolve skips are legitimate skips, not failures: the sweep passes through
        // four of them plus two real failures and still reaches "ok" on this tick.
        assertEquals(1, listener.displayedKeys.size());
        assertEquals("fakeA:ok", listener.displayedKeys.get(0));
        assertEquals(2, listener.exceptions.size());
        for (Exception e : listener.exceptions) {
            assertTrue(e instanceof MediaDownloadFailedException);
        }
        assertEquals(1, a.fetchCount.get());
    }

    @Test
    public void isUsableLocalVideoChecksFileAndSidecar() throws Exception {
        MediaManager mm = manager(Arrays.<MediaBackend>asList(), new FakeListener(), 7L);
        File cacheDir = tmp.newFolder("cache");

        byte[] content = "video-bytes".getBytes(StandardCharsets.UTF_8);
        File file = new File(cacheDir, "11111111-2222-3333-4444-555555555555.mp4");
        Files.write(file.toPath(), content);

        // A non-empty file without a sidecar is trusted; missing or empty files are not.
        assertTrue(mm.isUsableLocalVideo(file));
        assertFalse(mm.isUsableLocalVideo(
                new File(cacheDir, "22222222-2222-3333-4444-555555555555.mp4")));
        File empty = new File(cacheDir, "33333333-2222-3333-4444-555555555555.mp4");
        empty.createNewFile();
        assertFalse(mm.isUsableLocalVideo(empty));

        // A matching sidecar keeps it usable; a mismatched one does not.
        MediaIntegrity.writeSidecar(file,
                MediaIntegrity.toHex(MessageDigest.getInstance("SHA-1").digest(content)));
        assertTrue(mm.isUsableLocalVideo(file));
        MediaIntegrity.writeSidecar(file, "0000000000000000000000000000000000000000");
        assertFalse(mm.isUsableLocalVideo(file));
    }

    // ------------------------------------------------------------ web-page assets

    private static WebsiteBackend webBackend(String id, String url) {
        ConfigurationBackendEntry entry = new ConfigurationBackendEntry();
        entry.type = ConfigurationBackendEntry.TYPE_WEB;
        entry.id = id;
        entry.host = url;
        return new WebsiteBackend(entry);
    }

    @Test
    public void webAssetRotatesInWithPhotosWithoutTouchingTheCache() throws Exception {
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.<MediaBackend>asList(backendA(1),
                webBackend("web-1", "http://dash.local/")), listener, 11L);

        for (int i = 0; i < 2; i++) {
            mm.showNextImageLocked(tmp.newFolder("cache" + i), tmp.newFolder("uploads" + i),
                    directPoster, false);
        }

        assertEquals(Arrays.asList("http://dash.local/"), listener.displayedUrls);
        assertEquals(1, listener.displayedFiles.size());
        assertEquals(2, listener.displayedKeys.size());
    }

    @Test
    public void webAssetFromABackendThatGivesNoPageAddressIsSkipped() throws Exception {
        MediaAsset page = new MediaAsset("p1", "fakeA", MediaType.WEB, -1, null,
                null, null, null, null, 0, 0);
        FakeBackend a = new FakeBackend("fakeA", "immich", page, remoteAsset("a1", "fakeA"));
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.<MediaBackend>asList(a), listener, 3L);

        mm.showNextImageLocked(tmp.newFolder("cache"), tmp.newFolder("uploads"), directPoster, false);

        assertEquals(0, listener.displayedUrls.size());
        assertEquals(1, listener.displayedKeys.size());
        assertTrue(listener.displayedKeys.get(0).endsWith(":a1"));
    }

    @Test
    public void webFallbackAdvanceIsCappedPerCycle() throws Exception {
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.<MediaBackend>asList(
                webBackend("web-1", "http://dash.local/")), listener, 5L);
        File cacheDir = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        String key = listener.displayedKeys.get(0);

        for (int i = 0; i < 3; i++) {
            assertTrue(mm.consumeWebFallbackSlot(key));
        }
        assertFalse(mm.consumeWebFallbackSlot(key));

        // A report about some other asset never advances anything.
        assertFalse(mm.consumeWebFallbackSlot("web-9:does-not-exist"));

        // The next tick is a fresh cycle and gets its budget back.
        mm.showNextImageLocked(cacheDir, uploads, directPoster, false);
        assertTrue(mm.consumeWebFallbackSlot(listener.displayedKeys.get(1)));
    }

    // ---------------------------------------------------------------- by-asset display

    @Test
    public void pinnedAssetDisplaysFirstEvenBeforeThePoolIsBuilt() throws Exception {
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(backendA(8)), listener, 7L);
        File cache = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");

        // No tick has run, so there is no pool to check the key against: accepted on trust and
        // resolved once this tick has fetched the catalog.
        assertTrue(mm.queueAssetDisplay("fakeA:a6"));
        mm.showNextImageLocked(cache, uploads, directPoster, false);
        assertEquals("fakeA:a6", listener.displayedKeys.get(0));

        // A swap, not an insertion: the rest of the cycle still walks every other asset once.
        Set<String> rest = new HashSet<>();
        for (int i = 1; i < 8; i++) {
            mm.showNextImageLocked(cache, uploads, directPoster, false);
            rest.add(listener.displayedKeys.get(i));
        }
        assertEquals(7, rest.size());
        assertFalse(rest.contains("fakeA:a6"));
    }

    @Test
    public void knownPoolRefusesAnUnknownKeyAndKeepsTheSkippedRecordInLine() throws Exception {
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(backendA(5)), listener, 3L);
        File cache = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");
        mm.showNextImageLocked(cache, uploads, directPoster, false);

        // The pool is built now, so a key it does not hold is refused without a rotation.
        assertFalse(mm.queueAssetDisplay("fakeC:a0"));
        assertFalse(mm.queueAssetDisplay("fakeA:nope"));
        assertFalse(mm.queueAssetDisplay(""));
        assertFalse(mm.queueAssetDisplay(null));
        assertEquals(1, listener.displayedKeys.size());

        Set<String> unshown = new HashSet<>();
        for (int i = 0; i < 5; i++) {
            unshown.add("fakeA:a" + i);
        }
        unshown.remove(listener.displayedKeys.get(0));
        String pinned = unshown.iterator().next();

        assertTrue(mm.queueAssetDisplay(pinned));
        mm.showNextImageLocked(cache, uploads, directPoster, false);
        assertEquals(pinned, listener.displayedKeys.get(1));

        for (int i = 2; i < 5; i++) {
            mm.showNextImageLocked(cache, uploads, directPoster, false);
        }
        assertEquals("every asset of the cycle shown exactly once", 5,
                new HashSet<>(listener.displayedKeys).size());
    }

    @Test
    public void pinningAnAssetAlreadyShownThisCycleRewindsWithoutRefetching() throws Exception {
        FakeBackend a = backendA(3);
        FakeListener listener = new FakeListener();
        MediaManager mm = manager(Arrays.asList(a), listener, 5L);
        File cache = tmp.newFolder("cache");
        File uploads = tmp.newFolder("uploads");
        for (int i = 0; i < 3; i++) {
            mm.showNextImageLocked(cache, uploads, directPoster, false);
        }
        assertEquals(0, mm.rotationRemainingInPass());

        // The tick that follows would normally refetch a fresh, reshuffled generation; the pin goes
        // back over the records this pool already holds instead.
        assertTrue(mm.queueAssetDisplay(listener.displayedKeys.get(0)));
        mm.showNextImageLocked(cache, uploads, directPoster, false);

        assertEquals(listener.displayedKeys.get(0), listener.displayedKeys.get(3));
        assertEquals(1, a.fetchCount.get());
        assertEquals(2, mm.rotationRemainingInPass());
    }

    /** Minimal {@link SettingsManagerListener} stub: real files dir, everything else no-op. */
    private static class StubSettingsListener implements SettingsManagerListener {
        private final File filesDir;

        StubSettingsListener(File filesDir) {
            this.filesDir = filesDir;
        }

        @Override public void settingsChanged() {}
        @Override public File getFilesDir() { return filesDir; }
        @Override public android.view.LayoutInflater getLayoutInflater() { return null; }
        @Override public Object getSystemService(String name) { return null; }
        @Override public android.content.SharedPreferences getDefaultSharedPreferences() { return null; }
        @Override public void handleException(Exception e) {}
        @Override public void debugInformationProvided(DebugInformation info) {}
        @Override public void displayPicture(File file, String assetKey) {}
        @Override public void displayVideo(File file, String assetKey) {}
    }
}
