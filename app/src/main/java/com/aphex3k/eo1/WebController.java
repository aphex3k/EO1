package com.aphex3k.eo1;

import com.aphex3k.update.ApkUploadResult;

import java.io.File;
import java.util.Map;

/**
 * The app-facing surface the {@link WebServer} uses to reach state, logs, uploads, and controls.
 *
 * <p>{@code MainActivity} implements this. Keeping the server behind an interface means the
 * server is unit-testable with a fake controller and never holds a hard reference to an Activity
 * beyond what the implementor chooses.
 */
public interface WebController {

    /** The device's LAN IP address (dotted-quad) for display in the UI. */
    String localIp();

    /** The hardware platform label ({@code "EO1"} or {@code "EO2"}) for display in the UI. */
    String platform();

    /**
     * The operator's label for this frame ("Kitchen"), for the page header. Device-local: like the
     * trusted-network flags it is never part of the configuration document, so exporting or importing
     * a configuration cannot relabel another frame.
     *
     * @return the name, or {@code ""} when unset — the caller then identifies the frame by platform
     *         and address alone.
     */
    String deviceName();

    /**
     * The attribution line a configured service requires, or "" when none does. Rendered in the index
     * page header: the notice has to appear somewhere a person looking at the frame or the LAN page can
     * read it, and a chrome-less kiosk has no other surface.
     */
    String serviceTermsNotice();

    /**
     * Honours a service's removal request by telling the named backend to stop showing and stop holding
     * one asset (or everything it has ever listed, when {@code assetKey} is null). Reported back as a
     * count so an operator can tell "done" from "this backend has no such obligation".
     */
    int forgetMedia(String backendId, String assetKey);

    /**
     * Replaces this frame's device name. Sanitised and persisted by the implementor, which also
     * refreshes the on-screen copy; nothing else about the running app changes.
     *
     * @param requested the name as submitted; empty clears it.
     * @return the name actually stored.
     */
    String setDeviceName(String requested);

    /**
     * This frame's font-scale multiplier, in percent (100 = as designed). Per-device display state like
     * {@link #deviceName()}: never part of the configuration document, so importing a configuration cannot
     * resize another frame's text.
     */
    int frameFontScalePercent();

    /**
     * Replaces this frame's font-scale multiplier and restates the text sizes on the panel. Persisted and
     * sanitised by the implementor — an out-of-range request changes nothing — and applied to the running
     * display without a restart, since the value is a calibration an operator reads off the wall.
     *
     * @param requested the multiplier in percent, as parsed from the request.
     * @return the scale now in effect, which is the previous one when {@code requested} was refused.
     */
    int setFrameFontScalePercent(int requested);

    /**
     * What one {@code sp} actually costs on this frame's own resources right now, in pixels — the measured
     * counterpart of {@link #frameFontScalePercent()}, which is what was <em>asked for</em>. Reported so a
     * scale the platform refused to install is visible from the browser instead of needing {@code /state}.
     *
     * @return the platform's {@code scaledDensity}, or {@code -1} when it would not say.
     */
    float frameFontScaleAppliedPxPerSp();

    /** Builds the full {@code /state} JSON document. */
    String buildStateJson();

    /**
     * The {@code /state} document with the named top-level blocks left out — the page's polled read, which
     * must not pay for the anchor census, two directory listings and the live player read every ten
     * seconds. Semantics (a denylist; unknown names ignored; nothing recognisable named means the whole
     * document) are {@link StateFilter}'s.
     *
     * @param skip comma-separated block names, from the {@code skip} query parameter.
     */
    String buildStateJson(String skip);

    /**
     * The source of the bundled web UI ({@code assets/web/}), handed to {@link WebAssets} at server
     * construction. The server holds no {@code Context} and must not need one; this is the one place it
     * borrows the activity's.
     */
    android.content.res.AssetManager assetManager();

    /**
     * One-line identity of the running build (version, variant, source commit, signing-key verdict)
     * for the page header. The certificate's own facts are only in {@code /state}: the server holds
     * no {@code Context}, and this has to stay renderable without one.
     */
    String appBuildSummary();

    /** Returns the recent in-memory log events as a JSON array (up to {@code lines}). */
    String getLogTail(int lines);

    /** Returns the recent on-disk log lines as plain text (up to {@code lines}). */
    String getFileLogTail(int lines);

    /** The persistent upload directory. */
    File uploadedDir();

    /** Lists the uploaded files, newest first. */
    UploadedMedia.FileInfo[] listUploadedFiles();

    /**
     * Resolves an uploaded file by name.
     *
     * @return the file, or {@code null} if missing/unsafe.
     */
    File uploadedFile(String name);

    /**
     * Resolves a name inside the media cache — the bytes of an asset the frame fetched, which for
     * anything not uploaded sits beside the cache's other artifacts and is served by no other route.
     *
     * <p>Read-only per name, and bounded by the same ownership rule eviction uses: the name must match
     * {@code MediaCacheManager}'s owned-cache pattern and already be a file in this generation's cache
     * directory. No backend is contacted to satisfy it.
     *
     * @return the file, or {@code null} when the name is not an owned cache name or is not on disk.
     */
    File cachedMediaFile(String name);

    /**
     * Frees the whole media cache: the originals and the {@code _fb} server transcodes this frame fetched
     * from Immich or Flickr, which the next rotation re-downloads whatever it still needs.
     *
     * <p>What it never deletes is what the operator uploaded ({@code filesDir/uploaded}), the crash and
     * diagnostics stores, the update staging directory, {@code configuration.json} or SharedPreferences.
     * There is no per-name delete beside {@link #cachedMediaFile(String)} and this adds none: the purge
     * goes through {@code MediaManager.removeFromCache} for every file it touches, so the ownership test
     * is that one test and not a second answer to "what may be unlinked here".
     *
     * @return how many cache files were actually freed; zero means the store was already empty, which is
     *         a normal answer and not a failure
     */
    int clearMediaCache();

    /** Deletes an uploaded file by name. */
    boolean deleteUploadedFile(String name);

    /** The crash-report directory, for callers that only need to size it. */
    File crashDir();

    /** Lists the stored crash reports, newest first. */
    CrashStore.Info[] listCrashDumps();

    /**
     * Resolves a crash report by name.
     *
     * @return the file, or {@code null} if missing/unsafe.
     */
    File crashDumpFile(String name);

    /** Deletes one crash report by explicit operator action. Retention pruning is separate. */
    boolean deleteCrashDump(String name);

    /**
     * The diagnostics-report directory ({@code filesDir/reports}). Held apart from the crash store on
     * purpose: a frame that rebooted itself without dying has nothing to report there, and a file that
     * appeared under {@code /crashes} would be read as a crash by the next person to open the page.
     */
    File reportDir();

    /** Lists the stored diagnostics reports, newest first, each with the {@code Reason} from its header. */
    DiagnosticsReport.Info[] listReports();

    /**
     * Resolves a diagnostics report by name.
     *
     * @return the file, or {@code null} if missing/unsafe.
     */
    File reportFile(String name);

    /** Deletes one diagnostics report by explicit operator action. Retention pruning is separate. */
    boolean deleteReport(String name);

    /**
     * Writes one diagnostics report now, because an operator asked, and returns what came of it.
     *
     * <p>Called on a web worker thread and expected to block it for up to
     * {@link DiagnosticsReport#CAPTURE_DEADLINE_MS}: the collection happens on a thread of its own,
     * which is what lets a capture that hangs on a wedged framework still answer. It must never reach
     * for the UI thread — the UI thread is frequently the thing being diagnosed.
     */
    DiagnosticsReport.Result captureReport();

    /**
     * The self-update staging directory ({@code filesDir/updates}). The web server uses it as
     * the temp dir for {@code POST /update} APK uploads — deliberately not the media upload
     * dir, which feeds the local rotation pool.
     */
    File apkUploadDir();

    /**
     * Verifies an uploaded APK with the same gates as the self-update download path
     * (SHA-256, JAR signature against the installed signing certificate, strictly newer
     * versionCode) and stages it for install when it passes. Not auto-installed: the web UI
     * shows the computed SHA-256 and the user confirms before firing {@code install-staged}.
     *
     * @param apk the uploaded file (temp location; moved into the updates dir on success,
     *            deleted on rejection).
     * @return the result (never null).
     */
    ApkUploadResult uploadApk(File apk);

    /**
     * Fires a device control action (mirrors a hardware key press).
     *
     * @param action one of {@code next}, {@code show} (displays one asset by ID; debug builds only,
     *               reads {@code asset}), {@code screen}, {@code brightness}, {@code config},
     *               {@code settings}, {@code update-site}, {@code check-updates} (re-reads the
     *               manifest, and does so even while an update is staged — a host-sourced stage is
     *               then replaced by whatever the host publishes once that build verifies),
     *               {@code install-staged} (installs a staged self-update, screen on),
     *               {@code update-reset} (drops staged update files and state),
     *               {@code watchdog} (forces one kiosk-watchdog rung, 1..5; debug builds only,
     *               POST-only — rung 5 reboots the device),
     *               {@code keyevent} (injects an arbitrary keycode; debug builds only,
     *               and the web server accepts it only via POST).
     * @param params the request's query/form parameters; {@code keyevent} reads {@code code},
     *               {@code watchdog} reads {@code level} and {@code show} reads {@code asset}
     *               (an {@code "backendId:assetId"} key) from it.
     * @return {@code true} if a known action was dispatched.
     */
    boolean control(String action, Map<String, String> params);

    /**
     * Whether the device is on a trusted network (off by default, toggled in the on-device
     * options dialog). Gates the configuration endpoints: full config incl. credentials,
     * backend manipulation, export and import.
     */
    boolean trustedNetwork();

    /**
     * The per-device configuration token that {@code /config*} requests must send (as the
     * {@code token} query parameter) in addition to the trusted-network flag. Lazily generated
     * and persisted; shown in the on-device options dialog while the flag is on. Never part of
     * the configuration document.
     */
    String trustedNetworkToken();

    /** Serializes the live device configuration to JSON (credentials included). */
    String exportConfigurationJson();

    /**
     * Applies {@code json} as the new device configuration (validated, normalized, written to
     * the configuration file, live configuration replaced).
     *
     * @return a human-readable error message, or {@code null} on success.
     */
    String importConfigurationJson(String json);

    /**
     * Injects a key press into the app (admin/debug: try keycodes on a device without ADB).
     * Not called from the UI thread.
     *
     * @param keyCode an Android keycode, e.g. {@code android.view.KeyEvent.KEYCODE_POWER} (26).
     * @return {@code true} if the injection was issued.
     */
    boolean sendKeyCode(int keyCode);
}
