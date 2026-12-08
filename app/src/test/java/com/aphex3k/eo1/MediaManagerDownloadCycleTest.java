package com.aphex3k.eo1;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.HttpUrl;

/**
 * The close of the download window, which is what the progress indicator is a picture of.
 *
 * <p>The bar used to be cleared only by a {@code done} progress event, and {@code done} is emitted
 * solely when the response body returns -1 from a read. A transfer that ends any other way — a read
 * timeout, a reset, the write failing — produces no such event, so the bar kept its last partial
 * percent over whatever the frame went on to display, until some later download happened to finish
 * cleanly. That is the stalled bar an operator sees; the counter's descent to zero is the only edge
 * that also covers it.
 */
public class MediaManagerDownloadCycleTest {

    private static class RecordingListener implements ApiServiceGenerator.ProgressListener {
        int closes;
        int bytesEvents;

        @Override
        public void clientProgressUpdates(long bytesRead, long contentLength, boolean done,
                                          HttpUrl url) {
            bytesEvents++;
        }

        @Override
        public void downloadCycleClosed() {
            closes++;
        }
    }

    /** A listener that throws must not be able to speak over the download's own failure. */
    private static class ThrowingListener extends RecordingListener {
        @Override
        public void downloadCycleClosed() {
            super.downloadCycleClosed();
            throw new IllegalStateException("the UI went away");
        }
    }

    @Test
    public void theLastDownloadLeavingClosesTheCycleOnce() {
        RecordingListener listener = new RecordingListener();
        AtomicInteger counter = new AtomicInteger(1);

        MediaManager.releaseActiveDownload(counter, listener);

        assertEquals(1, listener.closes);
        assertEquals(0, counter.get());
    }

    @Test
    public void aCycleStaysOpenWhileAnotherDownloadIsUp() {
        RecordingListener listener = new RecordingListener();
        AtomicInteger counter = new AtomicInteger(2);

        MediaManager.releaseActiveDownload(counter, listener);
        assertEquals("one download still in flight", 0, listener.closes);
        assertEquals(1, counter.get());

        MediaManager.releaseActiveDownload(counter, listener);
        assertEquals(1, listener.closes);
        assertEquals(0, counter.get());
    }

    /**
     * The listener reaches {@link MediaManager} through a WeakReference, so it can legitimately be
     * gone by the time the last download finishes. Retiring the count must not be conditional on
     * having someone to tell: a counter left one high closes the forwarding gate for every download
     * after it, which is a worse version of the bug this class exists for.
     */
    @Test
    public void aGoneListenerStillRetiresTheCount() {
        AtomicInteger counter = new AtomicInteger(1);

        MediaManager.releaseActiveDownload(counter, null);

        assertEquals(0, counter.get());
    }

    /**
     * This runs inside a {@code finally} on the thread reading the socket. An exception thrown here
     * would displace the download's own exception on its way to the ladder, and reach a handler that
     * exits the process.
     */
    @Test
    public void aThrowingListenerCannotReachBackIntoTheDownload() {
        ThrowingListener listener = new ThrowingListener();
        AtomicInteger counter = new AtomicInteger(1);

        // Reaching the assertions at all is the assertion: nothing was rethrown.
        MediaManager.releaseActiveDownload(counter, listener);

        assertEquals(1, listener.closes);
        assertEquals(0, counter.get());
    }

    @Test
    public void twoCyclesBackToBackEachCloseOnce() {
        RecordingListener listener = new RecordingListener();
        AtomicInteger counter = new AtomicInteger(0);

        for (int round = 0; round < 2; round++) {
            counter.incrementAndGet();
            MediaManager.releaseActiveDownload(counter, listener);
        }

        assertEquals(2, listener.closes);
        assertEquals(0, counter.get());
    }

    /**
     * Who the bar may report, which is the other half of the window above.
     *
     * <p>The operator's report was a bar that "animates backwards and forwards inside the first third and
     * never fills" — and that is not a broken percentage, it is several correct ones: the progress
     * interceptor is bound per OkHttpClient, so a prefetch body, a {@code Range} size probe, a thumbnail and
     * a paged listing all reach it with fractions of their own denominators while the real download is
     * running. Drawing whichever spoke last cannot be monotonic. This rule is what makes the bar a picture
     * of <em>one</em> transfer, and it is extracted because the ordering decisions are the product while the
     * caller is a socket read on whichever thread happens to be draining.
     */
    @Test
    public void onlyOneTransferAtATimeDescribesTheBar() {
        Object counted = new Object();
        Object peer = new Object();

        assertFalse("an uncounted body reports nothing, not even into an empty window — that cell is the "
                + "prefetch ramp the operator was watching",
                MediaManager.barReportsTransfer(null, null));
        assertFalse("nor does it displace the incumbent",
                MediaManager.barReportsTransfer(counted, null));
        assertTrue("whichever counted transfer speaks first holds the window",
                MediaManager.barReportsTransfer(counted, counted));
        assertFalse("a peer counted transfer cannot take it — two denominators in one fill is the regression",
                MediaManager.barReportsTransfer(counted, peer));
        assertFalse("a counted transfer does not report an empty window it has not yet claimed",
                MediaManager.barReportsTransfer(null, peer));
    }

    /**
     * The handoff after the owner finishes: the window is empty again, so the next counted transfer to
     * speak takes the bar — which is why no registry of live transfers is needed, and why a bar cannot stay
     * owned by a download that has already returned.
     */
    @Test
    public void aTransferThatOutlivesTheOwnerTakesTheBarOnItsNextEvent() {
        Object stillRunning = new Object();

        // The incumbent's finally releases the claim (compareAndSet(token, null), owner-only), which empties
        // the window; the survivor's next event claims it in the gate before asking, so no registry of live
        // transfers has to stay current for the handoff to happen — and nothing reports a window nobody owns.
        assertFalse(MediaManager.barReportsTransfer(null, stillRunning));
        assertTrue(MediaManager.barReportsTransfer(stillRunning, stillRunning));
    }
}
