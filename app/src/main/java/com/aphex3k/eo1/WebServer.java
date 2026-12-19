package com.aphex3k.eo1;

import android.content.res.AssetManager;
import android.util.Log;

import com.aphex3k.update.ApkUploadResult;
import com.aphex3k.update.UpdateManifest;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.BindException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Minimal, unsecured, plain-HTTP web server for LAN debugging, control, and media upload.
 *
 * <p>Hand-rolled on {@link ServerSocket}: one daemon accept thread plus a small fixed worker pool.
 * Every response uses {@code Connection: close}. The server tries port 80 (privileged; only works
 * for a system/root install) and falls back to 8080. It is always-on for the life of the app.
 *
 * <p>All threads are defensive: a stray exception must never reach the app's global
 * {@code UncaughtExceptionHandler} (which calls {@code System.exit(2)}).
 *
 * <p>The page itself is not built here. {@code /} and the three legacy page URLs serve
 * {@code assets/web/index.html}, which pulls {@code /app.css} and {@code /app.js} and then drives
 * everything from the JSON routes — see {@link WebAssets} for why the UI lives in files and how it is
 * cached, and {@link WebController#buildStateJson(String)} for the {@code skip} parameter the page
 * polls with.
 */
public class WebServer {

    private static final String TAG = "EO1-web";

    /** Per-file upload size cap (512 MB). */
    public static final long MAX_UPLOAD_BYTES = 512L * 1024L * 1024L;
    /** Aggregate cap for all parts of one upload request (2 GB). */
    public static final long MAX_UPLOAD_TOTAL_BYTES = 2L * 1024L * 1024L * 1024L;
    /** Maximum number of parts accepted per upload request. */
    public static final int MAX_UPLOAD_PARTS = 32;
    /**
     * Uploads whose {@code Content-Length} is at or below this are drained off the socket in one
     * bulk read and parsed from memory; larger ones stream straight to disk. The bulk-read path
     * avoids pinning the socket through many small reads (see {@link #handleUpload}).
     */
    public static final long MAX_IN_MEMORY_UPLOAD_BYTES = 16L * 1024L * 1024L;
    /** Body cap for POST /config and /config/import: a device configuration is a few KB at most. */
    public static final long MAX_CONFIG_BODY_BYTES = 512L * 1024L;
    /**
     * Body cap for POST /devicename. Generous against the name's own bound
     * ({@link SettingsManager#DEVICE_NAME_MAX_UTF8_BYTES} bytes, applied after this by the
     * sanitiser), so a rejected request can never be a silently truncated name.
     */
    public static final long MAX_DEVICE_NAME_BODY_BYTES = 512L;
    /**
     * Body cap for POST /fontscale: the largest accepted spelling is a handful of characters
     * ({@code 1.25}, {@code 125%}), so anything bigger is not an attempt to set a font size. Kept well
     * above what parses so an oversized body is a transport problem, never a silently truncated number.
     */
    public static final long MAX_FONT_SCALE_BODY_BYTES = 64L;

    private static final int PORTS[] = {80, 8080};
    private static final int READ_TIMEOUT_MS = 60000;
    /**
     * Idle timeout while the request line + headers must arrive. Short on purpose: a slow-drip
     * connection (1 byte every ~55 s) must not be able to pin a worker through the 60 s body
     * timeout.
     */
    private static final int HEADER_READ_TIMEOUT_MS = 10000;
    /** Total request-header byte cap (bounds header memory on one connection). */
    private static final int MAX_HEADER_BYTES = 16384;
    private static final int WORKERS = 3;
    private static final Charset UTF_8 = Charset.forName("UTF-8");

    private final WebController controller;
    /**
     * Cached bytes of the bundled UI. Built lazily on the first page request, from
     * {@link WebController#assetManager()} — this class holds no {@code Context} and must not need one, and
     * binding the port must not wait on an asset read. Two web threads could race the first request; both
     * would build an equivalent cache, and {@link WebAssets} caches per path, so the worst case is one
     * wasted read of the same file.
     */
    private volatile WebAssets assets;
    private final Object lock = new Object();

    private volatile boolean shuttingDown = false;
    // Written on the accept thread, read on the UI thread by shutdown()/getBoundPort().
    private volatile ServerSocket serverSocket;
    private volatile int boundPort = -1;
    private ExecutorService executor;
    private Thread acceptThread;

    /**
     * @param controller the app-facing surface. The bundled UI is reached through
     *                 {@link WebController#assetManager()} on first use, so the constructor needs no
     *                 {@code Context}: binding the port must not wait on an asset read, and a controller
     *                 that cannot answer yields a plain-text page naming what is missing rather than a
     *                 blank 500 — every JSON route stays up either way.
     */
    public WebServer(WebController controller) {
        this.controller = controller;
    }

    /** The cached UI, built once. Never null; its reads may still fail, and {@link #assetBytes} reports that. */
    private WebAssets assets() {
        WebAssets a = this.assets;
        if (a != null) {
            return a;
        }
        AssetManager am = null;
        try {
            am = controller.assetManager();
        } catch (Throwable t) {
            Log.e(TAG, "assetManager() unavailable", t);
        }
        a = new WebAssets(am);
        this.assets = a;
        return a;
    }

    /**
     * Starts the server on a background daemon thread (bind + accept loop). Non-blocking.
     */
    public void start() {
        synchronized (lock) {
            if (acceptThread != null) {
                return;
            }
            shuttingDown = false;
            executor = Executors.newFixedThreadPool(WORKERS);
            acceptThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    bindAndAccept();
                }
            }, "eo1-web-accept");
            acceptThread.setDaemon(true);
            acceptThread.start();
        }
    }

    /**
     * Stops the server. Idempotent.
     */
    public void shutdown() {
        synchronized (lock) {
            shuttingDown = true;
        }
        ServerSocket ss = this.serverSocket;
        if (ss != null) {
            try {
                ss.close();
            } catch (IOException ignored) {
            }
        }
        if (executor != null) {
            executor.shutdownNow();
        }
        Thread t = this.acceptThread;
        if (t != null) {
            try {
                t.join(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (lock) {
            acceptThread = null;
            serverSocket = null;
        }
    }

    public int getBoundPort() {
        return boundPort;
    }

    public boolean isRunning() {
        return boundPort > 0 && !shuttingDown;
    }

    private void bindAndAccept() {
        ServerSocket ss = null;
        int bound = -1;
        for (int i = 0; i < PORTS.length; i++) {
            int port = PORTS[i];
            try {
                ss = new ServerSocket(port, 64);
                bound = port;
                break;
            } catch (BindException e) {
                Log.i(TAG, "bind " + port + " failed: " + e.getMessage());
            } catch (IOException e) {
                Log.i(TAG, "bind " + port + " io error: " + e.getMessage());
            }
        }
        if (ss == null) {
            Log.e(TAG, "no port available; web server not started");
            shuttingDown = true;
            return;
        }
        this.serverSocket = ss;
        this.boundPort = bound;
        Log.i(TAG, "listening on port " + bound + " ip=" + safeIp());

        while (!shuttingDown) {
            Socket socket;
            try {
                socket = ss.accept();
            } catch (IOException e) {
                if (shuttingDown) {
                    break;
                }
                Log.e(TAG, "accept error: " + e.getMessage());
                continue;
            }
            try {
                socket.setSoTimeout(READ_TIMEOUT_MS);
            } catch (IOException ignored) {
            }
            try {
                executor.submit(new ConnectionHandler(socket));
            } catch (Throwable t) {
                Log.e(TAG, "submit failed", t);
                closeQuietly(socket);
            }
        }
        Log.i(TAG, "accept loop exited");
    }

    private String safeIp() {
        try {
            return controller.localIp();
        } catch (Throwable t) {
            return "?";
        }
    }

    /** The trusted-network gate; any failure from the controller closes the gate. */
    private boolean trustedNetwork() {
        try {
            return controller.trustedNetwork();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * The per-device configuration token. Any failure from the controller fails closed
     * (an empty token rejects every request).
     */
    private String trustedNetworkToken() {
        try {
            String t = controller.trustedNetworkToken();
            return t == null ? "" : t;
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * The full configuration JSON served by {@code GET /config} and
     * {@code /config/download} (no longer embedded in the index page, so no HTML escaping).
     */
    private String configJson() {
        try {
            String json = controller.exportConfigurationJson();
            return json == null ? "{}" : json;
        } catch (Throwable t) {
            return "{}";
        }
    }

    /**
     * Classifies a request into a route key. Pure and static so it is unit-testable.
     */
    static String route(String method, String path) {
        if (path == null) {
            return "unknown";
        }
        if (path.equals("/") || path.equals("/index.html")) {
            return "uiShell";
        }
        // The UI's own two files. Exact names only — WebAssets.assetPathFor is an allowlist, so there is
        // no path here for a traversal to escape from.
        if (path.equals("/app.css") || path.equals("/app.js")) {
            return "uiAsset";
        }
        if (path.equals("/state")) {
            return "state";
        }
        if (path.equals("/boot")) {
            return "boot";
        }
        // Three URLs that used to be three server-rendered pages. They are the shell now, and the
        // client opens the Diagnostics view from location.pathname, so a bookmark or a link from
        // docs/WEBSERVER.md still lands where it always did. /log.json, /log/file, /crash.json and
        // /reports.json below are unchanged, and remain the way to read this frame from a script.
        if (path.equals("/logs") || path.equals("/crashes") || path.equals("/reports")) {
            return "uiShell";
        }
        if (path.equals("/log.json")) {
            return "logJson";
        }
        if (path.equals("/log/file")) {
            return "logFile";
        }
        if (path.equals("/files")) {
            return "fileList";
        }
        if (path.startsWith("/files/")) {
            String rest = path.substring("/files/".length());
            if (rest.endsWith("/delete")) {
                return "fileDelete";
            }
            return "fileGet";
        }
        // The one clear the store has, and it has to be matched before the prefix branch below or that
        // branch swallows it into cacheGet, whose handler refuses every verb — the button would then do
        // nothing at all and look like a dead page. There is still no per-name delete: this route goes
        // through MediaManager.removeFromCache, so the ownership test stays one answer rather than two.
        if (path.equals("/cache/clear")) {
            return "cacheClear";
        }
        // Read-only per name by design: there is no /cache/<name>/delete, because a second deletion path
        // beside MediaCacheManager's eviction would be a second answer to "what may be unlinked here".
        if (path.startsWith("/cache/")) {
            return "cacheGet";
        }
        if (path.equals("/crashes")) {
            return "crashesPage";
        }
        if (path.equals("/crash.json")) {
            return "crashJson";
        }
        if (path.startsWith("/crash/")) {
            String rest = path.substring("/crash/".length());
            if (rest.endsWith("/delete")) {
                return "crashDelete";
            }
            return "crashGet";
        }
        // Diagnostics reports. A family of their own rather than another CrashStore kind, because the
        // event they document is a decision the frame made, not a death — and /crashes would announce
        // them as one.
        if (path.equals("/reports")) {
            return "reportsPage";
        }
        if (path.equals("/reports.json")) {
            return "reportJson";
        }
        if (path.equals("/reports/capture")) {
            return "reportCapture";
        }
        if (path.startsWith("/report/")) {
            String rest = path.substring("/report/".length());
            if (rest.endsWith("/delete")) {
                return "reportDelete";
            }
            return "reportGet";
        }
        if (path.equals("/upload")) {
            return "upload";
        }
        if (path.equals("/update")) {
            return "update";
        }
        if (path.equals("/control")) {
            return "control";
        }
        if (path.equals("/config/download")) {
            return "configDownload";
        }
        if (path.equals("/config/import")) {
            return "configImport";
        }
        if (path.equals("/config")) {
            return "config";
        }
        if (path.equals("/devicename")) {
            return "deviceName";
        }
        if (path.equals("/fontscale")) {
            return "fontScale";
        }
        if (path.equals("/forget")) {
            return "forgetMedia";
        }
        if (path.equals("/health")) {
            return "health";
        }
        return "unknown";
    }

    /**
     * Actions that may only be fired by POST. They are admin/destructive — arbitrary key
     * injection, and forcing a kiosk-watchdog rung (whose top rung reboots the device) — or they
     * change something the frame will still be doing after this request, which is why
     * {@code brightness} is here: it walks the backlight step and <em>persists</em> the result, so a
     * cross-origin {@code <img src="http://frame:8080/control?action=brightness">} from any page the
     * operator ever visits would quietly dim a frame for good. Eight steps and it lands on the 0.3
     * floor. Other actions keep their existing GET/POST behavior.
     */
    private static final java.util.Set<String> POST_ONLY_ACTIONS =
            java.util.Collections.unmodifiableSet(new java.util.HashSet<String>(
                    java.util.Arrays.asList("keyevent", "watchdog", "brightness")));

    static boolean controlAllows(String method, String action) {
        if (action == null) {
            return false;
        }
        return !POST_ONLY_ACTIONS.contains(action) || "POST".equals(method);
    }

    /**
     * Compares a request's {@code token} parameter against the per-device configuration token,
     * constant-time. Fails closed on a missing parameter or an empty expected token
     * (settings unavailable).
     */
    static boolean configTokenOk(String provided, String expected) {
        if (provided == null || expected == null || expected.isEmpty()) {
            return false;
        }
        return java.security.MessageDigest.isEqual(
                provided.getBytes(UTF_8), expected.getBytes(UTF_8));
    }

    /**
     * Same-origin check for the state-changing config endpoints ({@code POST /config},
     * {@code POST /config/import}). Browsers always send an {@code Origin} header (or at least
     * {@code Referer}) on a POST issued from a page, so any request carrying one of those
     * provenance headers must have been made from this frame's own origin (host of the
     * {@code Host} header, the port the client used). A page on an attacker's host cannot
     * match it. Requests without any provenance header (curl, other tools) pass — they are
     * still token-gated.
     */
    static boolean configWriteAllowed(Map<String, String> headers, int serverPort) {
        String origin = headers.get("origin");
        String referer = headers.get("referer");
        String url = origin != null ? origin : referer;
        if (url == null) {
            return true;
        }
        String hostHeader = headers.get("host");
        if (hostHeader == null) {
            return false;
        }
        int hostColon = hostHeader.lastIndexOf(':');
        String hostHost = hostColon >= 0 ? hostHeader.substring(0, hostColon) : hostHeader;
        int expectedPort = serverPort;
        if (hostColon >= 0) {
            try {
                expectedPort = Integer.parseInt(hostHeader.substring(hostColon + 1));
            } catch (NumberFormatException e) {
                return false;
            }
        }
        int schemeEnd = url.indexOf("://");
        if (schemeEnd < 0) {
            return false;
        }
        String rest = url.substring(schemeEnd + 3);
        int slash = rest.indexOf('/');
        String authority = slash >= 0 ? rest.substring(0, slash) : rest;
        int colon = authority.lastIndexOf(':');
        String urlHost;
        int urlPort;
        if (colon >= 0) {
            urlHost = authority.substring(0, colon);
            try {
                urlPort = Integer.parseInt(authority.substring(colon + 1));
            } catch (NumberFormatException e) {
                return false;
            }
        } else {
            urlHost = authority;
            urlPort = 80;
        }
        return urlPort == expectedPort && urlHost.equalsIgnoreCase(hostHost);
    }

    /**
     * The trusted-network + token gate shared by all {@code /config*} routes.
     *
     * @return {@code null} when the request may proceed, otherwise the 403 error message.
     */
    private String configGateError(Map<String, String> params) {
        if (!trustedNetwork()) {
            return "trusted network is off";
        }
        if (!configTokenOk(params.get("token"), trustedNetworkToken())) {
            return "missing or invalid configuration token";
        }
        return null;
    }

    private final class ConnectionHandler implements Runnable {
        private final Socket socket;

        ConnectionHandler(Socket socket) {
            this.socket = socket;
        }

        @Override
        public void run() {
            try {
                handle(socket);
            } catch (Throwable t) {
                Log.e(TAG, "connection error", t);
            } finally {
                closeQuietly(socket);
            }
        }
    }

    private void handle(Socket socket) throws IOException {
        InputStream is = socket.getInputStream();
        OutputStream os = socket.getOutputStream();

        // Headers must arrive promptly; SO_TIMEOUT only fires on idle reads, so a 10 s cap
        // here prevents slow-drip connections from pinning a worker thread.
        socket.setSoTimeout(HEADER_READ_TIMEOUT_MS);

        String requestLine = readLine(is);
        if (requestLine == null || requestLine.trim().isEmpty()) {
            return;
        }
        String[] parts = requestLine.split(" ");
        if (parts.length < 2) {
            send(os, 400, "text/plain", "bad request");
            return;
        }
        final String method = parts[0].toUpperCase(Locale.US);
        String fullPath = parts[1];
        int q = fullPath.indexOf('?');
        String path = q >= 0 ? fullPath.substring(0, q) : fullPath;
        String query = q >= 0 ? fullPath.substring(q + 1) : "";

        Map<String, String> headers = readHeaders(is);

        socket.setSoTimeout(READ_TIMEOUT_MS); // restore the body-read timeout for uploads

        try {
            dispatch(method, path, query, headers, is, os);
        } catch (MultipartParser.MultipartException e) {
            Log.w(TAG, "upload rejected: " + e.getMessage());
            sendJson(os, 413, errorJson("upload exceeds size limit or malformed multipart"));
        } catch (Exception e) {
            Log.e(TAG, "handler error on " + method + " " + path, e);
            sendJson(os, 500, errorJson("internal error: " + e.getClass().getSimpleName()));
        } catch (Throwable t) {
            // Catch Errors too (NoSuchMethodError, OutOfMemoryError, ...) so the client gets a 500
            // instead of a silently-closed connection. Best effort: if the stream is already
            // broken the send throws and is swallowed; ConnectionHandler closes the socket.
            Log.e(TAG, "fatal handler error on " + method + " " + path, t);
            try {
                sendJson(os, 500, errorJson("internal error: " + t.getClass().getSimpleName()));
            } catch (Throwable ignored) {
                // nothing more we can do over this connection
            }
        }
    }

    private void dispatch(String method, String path, String query, Map<String, String> headers,
            InputStream is, OutputStream os) throws IOException {
        String routeKey = route(method, path);
        Map<String, String> params = parseQuery(query);

        switch (routeKey) {
            case "uiShell":
                if (!method.equals("GET")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                serveUi(WebAssets.assetPathFor(path), headers, os);
                break;

            case "uiAsset":
                if (!method.equals("GET")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                serveUi(WebAssets.assetPathFor(path), headers, os);
                break;

            case "boot":
                if (!method.equals("GET")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                sendJson(os, 200, bootJson());
                break;

            case "state":
                if (!method.equals("GET")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                // `skip` is the page's way of not paying for the expensive blocks every ten seconds.
                // Absent or unparseable means the whole document, exactly as every script sees it.
                send(os, 200, "application/json", controller.buildStateJson(params.get("skip")));
                break;

            case "logJson":
                if (!method.equals("GET")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                send(os, 200, "application/json", controller.getLogTail(intParam(params, "lines", 200)));
                break;

            case "logFile":
                if (!method.equals("GET")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                send(os, 200, "text/plain; charset=utf-8", controller.getFileLogTail(intParam(params, "lines", 200)));
                break;

            case "fileList":
                if (!method.equals("GET")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                send(os, 200, "application/json", renderFileListJson());
                break;

            case "fileGet": {
                if (!method.equals("GET")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                String name = urlDecode(decodePathSegment(path));
                File f = controller.uploadedFile(name);
                if (f == null || !f.isFile()) {
                    send(os, 404, "text/plain", "not found");
                    return;
                }
                serveMedia(os, f, params);
                break;
            }

            case "cacheGet": {
                if (!method.equals("GET")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                // Gated, and gated first. What this route hands out is the operator's library as fetched
                // from Immich or Flickr, not content this frame wrote about itself. The two ungated stores
                // outside the upload dir (crashes, reports) earn it by holding app-written evidence that
                // must answer on a frame that is down; a media preview has no such claim, and an
                // unauthenticated peer holding /state — which names the cached file on the wall — plus the
                // ungated rotation trigger could otherwise walk the whole library out of the cache one
                // asset at a time.
                String cacheGate = configGateError(params);
                if (cacheGate != null) {
                    sendJson(os, 403, errorJson(cacheGate));
                    return;
                }
                // The bytes of the asset currently on the wall, which for anything not uploaded lives in
                // the media cache and is reachable by no other route. Resolution is MediaManager's, and
                // it is bounded twice over — the name must match MediaCacheManager's owned-cache pattern
                // (hex/UUID, so it cannot carry a slash or a ..) and it must already be a file inside the
                // generation's cache directory. Nothing here fetches from a backend to make a preview
                // work: a page asking to look at media must not be able to spend the frame's data.
                String name = urlDecode(segmentAfter(path, "/cache/", null));
                File cf = controller.cachedMediaFile(name);
                if (cf == null) {
                    send(os, 404, "text/plain", "not in the media cache");
                    return;
                }
                serveMedia(os, cf, params);
                break;
            }

            case "fileDelete": {
                if (!method.equals("DELETE") && !method.equals("POST")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                // Same origin, closing the asymmetry docs/WEBSERVER.md recorded as one: this was the only
                // destructive route with neither a token nor a provenance check, so a plain cross-origin
                // form could remove an operator's photograph while the crash-report delete next door was
                // refused. The revamp puts a Delete button on every row of a phone page, which is the
                // moment that stopped being acceptable. A headerless client (curl, a script) still
                // passes, exactly as it does on the two evidence deletes.
                if (!configWriteAllowed(headers, boundPort)) {
                    sendJson(os, 403, errorJson("cross-origin request rejected"));
                    return;
                }
                String name = urlDecode(decodePathSegment(path, "/delete"));
                boolean ok = controller.deleteUploadedFile(name);
                sendJson(os, ok ? 200 : 404, ok ? okJson("deleted") : errorJson("not found"));
                break;
            }

            case "crashJson":
                if (!method.equals("GET")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                send(os, 200, "application/json", renderCrashListJson());
                break;

            case "crashGet": {
                if (!method.equals("GET")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                String name = urlDecode(segmentAfter(path, "/crash/", null));
                File f = controller.crashDumpFile(name);
                if (f == null || !f.isFile()) {
                    send(os, 404, "text/plain", "not found");
                    return;
                }
                streamFile(os, f, contentTypeFor(f.getName()));
                break;
            }

            case "crashDelete": {
                if (!method.equals("DELETE") && !method.equals("POST")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                // Same-origin, like the config writes. A delete needs no secret, but this frame
                // renders arbitrary LAN pages into its own kiosk WebView, and a simple cross-origin
                // POST is enough to wipe the only evidence of the crash being investigated.
                if (!configWriteAllowed(headers, boundPort)) {
                    sendJson(os, 403, errorJson("cross-origin request rejected"));
                    return;
                }
                String name = urlDecode(segmentAfter(path, "/crash/", "/delete"));
                boolean ok = controller.deleteCrashDump(name);
                sendJson(os, ok ? 200 : 404, ok ? okJson("deleted") : errorJson("not found"));
                break;
            }

            case "reportJson":
                if (!method.equals("GET")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                send(os, 200, "application/json", renderReportListJson());
                break;

            case "reportCapture": {
                if (!method.equals("POST")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                // Same-origin only, and deliberately not token-gated — the precedent is crashDelete
                // above: the flag that would carry the token can only be switched on at the dead
                // frame's own screen, which is the situation this button exists for.
                if (!configWriteAllowed(headers, boundPort)) {
                    sendJson(os, 403, errorJson("cross-origin request rejected"));
                    return;
                }
                // Blocks this worker for up to the capture deadline. Bounded, single-flighted and
                // spaced inside the activity, so a page reload loop cannot mint reports.
                DiagnosticsReport.Result r = controller.captureReport();
                JsonObject o = new JsonObject();
                if (r == null) {
                    o.addProperty("ok", false);
                    o.addProperty("msg", "no report was written: another capture is in flight, or"
                            + " one finished less than "
                            + (DiagnosticsReport.CAPTURE_SPACING_MS / 1000L) + "s ago, or the"
                            + " capture did not finish in time");
                } else {
                    o.addProperty("ok", r.ok);
                    o.addProperty("elapsedMs", r.elapsedMs);
                    o.addProperty("bytes", r.bytes);
                    if (r.ok) {
                        o.addProperty("name", r.name);
                        o.addProperty("url", "/report/" + urlEncode(r.name));
                    } else {
                        o.addProperty("msg", r.message);
                    }
                }
                sendJson(os, 200, o);
                break;
            }

            case "reportGet": {
                if (!method.equals("GET")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                String name = urlDecode(segmentAfter(path, "/report/", null));
                File f = controller.reportFile(name);
                if (f == null || !f.isFile()) {
                    send(os, 404, "text/plain", "not found");
                    return;
                }
                streamFile(os, f, contentTypeFor(f.getName()));
                break;
            }

            case "reportDelete": {
                if (!method.equals("DELETE") && !method.equals("POST")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                if (!configWriteAllowed(headers, boundPort)) {
                    sendJson(os, 403, errorJson("cross-origin request rejected"));
                    return;
                }
                String name = urlDecode(segmentAfter(path, "/report/", "/delete"));
                boolean ok = controller.deleteReport(name);
                sendJson(os, ok ? 200 : 404, ok ? okJson("deleted") : errorJson("not found"));
                break;
            }

            case "upload":
                if (!method.equals("POST")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                handleUpload(headers, is, os);
                break;

            case "update": {
                if (!method.equals("POST")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                String updateGateError = configGateError(params);
                if (updateGateError != null) {
                    sendJson(os, 403, errorJson(updateGateError));
                    return;
                }
                if (!configWriteAllowed(headers, boundPort)) {
                    sendJson(os, 403, errorJson("cross-origin request rejected"));
                    return;
                }
                handleUpdateUpload(headers, is, os);
                break;
            }

            case "control": {
                if (!method.equals("GET") && !method.equals("POST")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                String action = params.get("action");
                boolean fired = controlAllows(method, action) && controller.control(action, params);
                JsonObject o = new JsonObject();
                o.addProperty("ok", fired);
                o.addProperty("action", action);
                o.addProperty("fired", fired);
                send(os, 200, "application/json", o.toString());
                break;
            }

            case "config": {
                String gateError = configGateError(params);
                if (gateError != null) {
                    sendJson(os, 403, errorJson(gateError));
                    return;
                }
                if (method.equals("GET")) {
                    send(os, 200, "application/json", configJson());
                } else if (method.equals("POST")) {
                    if (!configWriteAllowed(headers, boundPort)) {
                        sendJson(os, 403, errorJson("cross-origin request rejected"));
                        return;
                    }
                    handleConfigPost(headers, is, os);
                } else {
                    send(os, 405, "text/plain", "method not allowed");
                }
                break;
            }

            case "configDownload": {
                String gateError = configGateError(params);
                if (gateError != null) {
                    sendJson(os, 403, errorJson(gateError));
                    return;
                }
                if (!method.equals("GET")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                byte[] configBytes = configJson().getBytes(UTF_8);
                writeHead(os, 200, "application/json", configBytes.length, "configuration.json");
                os.write(configBytes);
                os.flush();
                break;
            }

            case "configImport": {
                String gateError = configGateError(params);
                if (gateError != null) {
                    sendJson(os, 403, errorJson(gateError));
                    return;
                }
                if (!method.equals("POST")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                if (!configWriteAllowed(headers, boundPort)) {
                    sendJson(os, 403, errorJson("cross-origin request rejected"));
                    return;
                }
                handleConfigPost(headers, is, os);
                break;
            }

            case "deviceName": {
                if (!method.equals("POST")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                String nameGateError = configGateError(params);
                if (nameGateError != null) {
                    sendJson(os, 403, errorJson(nameGateError));
                    return;
                }
                if (!configWriteAllowed(headers, boundPort)) {
                    sendJson(os, 403, errorJson("cross-origin request rejected"));
                    return;
                }
                handleDeviceNamePost(headers, is, os);
                break;
            }

            case "fontScale": {
                // The same gate as the device name, for the same reason: it changes what this frame's
                // display looks like, and it is per-device state that must not be reachable from a page
                // the operator happened to visit. POST-only because it persists.
                if (!method.equals("POST")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                String scaleGate = configGateError(params);
                if (scaleGate != null) {
                    sendJson(os, 403, errorJson(scaleGate));
                    return;
                }
                if (!configWriteAllowed(headers, boundPort)) {
                    sendJson(os, 403, errorJson("cross-origin request rejected"));
                    return;
                }
                handleFontScalePost(headers, is, os);
                break;
            }

            case "forgetMedia": {
                // The honoured form of a service's removal request. POST-only and same-origin like the
                // other writes, and behind the configuration token: it deletes media this frame fetched
                // and marks it never to fetch again, which is a change to what the frame displays.
                if (!method.equals("POST")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                String forgetGate = configGateError(params);
                if (forgetGate != null) {
                    sendJson(os, 403, errorJson(forgetGate));
                    return;
                }
                if (!configWriteAllowed(headers, boundPort)) {
                    sendJson(os, 403, errorJson("cross-origin request rejected"));
                    return;
                }
                handleForgetPost(params, os);
                break;
            }

            case "cacheClear": {
                // Frees the whole media cache. POST-only, token-gated and same-origin like every other
                // destructive write, because what it unlinks is this frame's copy of the operator's
                // library. Synchronous is right: the work is a bounded walk of unlinks, exactly like
                // POST /forget, and a reply that says how many went is the whole product of the call.
                if (!method.equals("POST")) {
                    send(os, 405, "text/plain", "method not allowed");
                    return;
                }
                String clearGate = configGateError(params);
                if (clearGate != null) {
                    sendJson(os, 403, errorJson(clearGate));
                    return;
                }
                if (!configWriteAllowed(headers, boundPort)) {
                    sendJson(os, 403, errorJson("cross-origin request rejected"));
                    return;
                }
                int removed;
                try {
                    removed = controller.clearMediaCache();
                } catch (Exception e) {
                    sendJson(os, 500, errorJson("clear failed: " + e.getClass().getSimpleName()));
                    return;
                }
                JsonObject cleared = new JsonObject();
                cleared.addProperty("ok", true);
                cleared.addProperty("removed", removed);
                sendJson(os, 200, cleared);
                break;
            }

            case "health":
                send(os, 200, "text/plain", "ok");
                break;

            default:
                send(os, 404, "text/plain", "not found");
                break;
        }
    }

    private void handleUpload(Map<String, String> headers, InputStream is, OutputStream os)
            throws IOException {
        String boundary = MultipartParser.boundaryFromContentType(headers.get("content-type"));
        if (boundary == null) {
            sendJson(os, 400, errorJson("expected multipart/form-data with a boundary"));
            return;
        }
        File uploadDir = controller.uploadedDir();
        if (!uploadDir.isDirectory() && !uploadDir.mkdirs()) {
            sendJson(os, 500, errorJson("cannot create upload dir"));
            return;
        }
        // Unique per-request temp dir so parallel uploads cannot collide on part names or
        // clean each other's in-progress uploads.
        File incoming = new File(uploadDir, "incoming_" + System.nanoTime());
        if (!incoming.isDirectory() && !incoming.mkdirs()) {
            sendJson(os, 500, errorJson("cannot create upload temp dir"));
            return;
        }

        try {
            // For bounded uploads, drain the whole body off the socket in a single bulk read and
            // parse it from memory. Streaming the body straight off the socket (MultipartParser's
            // many small reads) has been observed to stall the subsequent response write on the
            // target device; reading it in one go sidesteps that. Oversized or missing
            // Content-Length falls back to the direct streaming path.
            InputStream bodyStream = is;
            long contentLength = parseLongLenient(headers.get("content-length"));
            if (contentLength >= 0 && contentLength <= MAX_IN_MEMORY_UPLOAD_BYTES) {
                bodyStream = new ByteArrayInputStream(readAll(is, contentLength));
            }
            List<MultipartParser.Part> parsed = MultipartParser.parse(bodyStream, boundary, incoming,
                    MAX_UPLOAD_BYTES, MAX_UPLOAD_TOTAL_BYTES, MAX_UPLOAD_PARTS);

            List<String> saved = new ArrayList<String>();
            for (MultipartParser.Part p : parsed) {
                if (p.isFile()) {
                    String safe = UploadedMedia.safeFileName(p.filename);
                    String uniq = UploadedMedia.uniqueName(uploadDir, safe);
                    File dest = new File(uploadDir, uniq);
                    if (p.file.renameTo(dest)) {
                        saved.add(uniq);
                    } else {
                        cleanFile(p.file);
                    }
                }
            }

            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            JsonArray arr = new JsonArray();
            for (String s : saved) {
                arr.add(s);
            }
            o.add("files", arr);
            send(os, 200, "application/json", o.toString());
        } finally {
            cleanDir(incoming);
            incoming.delete();
        }
    }

    /**
     * Serves one bundled UI file out of {@link WebAssets}' cache, or {@code 304 Not Modified} when the
     * client already holds this build's bytes.
     *
     * <p>Three requests are the whole page, and after the first visit they are three empty ones: this
     * server has three worker threads and closes every connection, so the cost of a page load is counted
     * in handshakes, not in bytes. The validator is the build plus a digest of these bytes
     * ({@link WebAssets#etagFor(String)}), which is why no URL versioning is needed: neither a new APK
     * nor a changed byte of the page can be described by the tag the browser already holds.
     */
    private void serveUi(String assetPath, Map<String, String> headers, OutputStream os)
            throws IOException {
        if (assetPath == null) {
            // Unreachable through dispatch(), which only ever passes what assetPathFor() returned.
            // Kept as a refusal rather than a fall-through, because a future route that guesses a path
            // should get a 404 and not a null open.
            send(os, 404, "text/plain", "not found");
            return;
        }
        // Bytes first, then their validator: the tag is derived from the content (see
        // WebAssets#etagFor), so it cannot be computed before the asset is in hand. The order is also
        // what makes the answer correct for two builds of one commit, which a build-derived tag got
        // wrong on real hardware: the browser revalidated, the frame said "not modified", and the page
        // kept running a script the APK no longer contained.
        byte[] body = assetBytes(assetPath);
        if (body == null) {
            send(os, 500, "text/plain; charset=utf-8",
                    "this build's web UI is not readable (" + assetPath + "). The JSON routes still"
                    + " work: /state, /files, /log/file, /crash.json, /reports.json.");
            return;
        }
        String etag = assetTag(assetPath);
        if (WebAssets.notModified(headers.get("if-none-match"), etag)) {
            writeNotModified(os, etag);
            return;
        }
        writeHead(os, 200, WebAssets.contentTypeForAsset(assetPath), body.length, null, etag);
        os.write(body);
        os.flush();
    }

    /**
     * The asset's bytes, or {@code null} with the reason logged. A frame whose assets cannot be read is
     * still a frame worth diagnosing, so this never takes the connection down — it says what failed and
     * leaves every route the page would have used standing.
     */
    /** The validator for one bundled asset — its build stamp and a digest of its bytes. */
    private String assetTag(String assetPath) {
        try {
            return assets().etagFor(assetPath);
        } catch (Throwable t) {
            // Never fail a response over its validator: the build tag is always available, and a
            // slightly coarser one means one more full transfer, not a broken page.
            return WebAssets.entityTag();
        }
    }

    private byte[] assetBytes(String assetPath) {
        try {
            return assets().get(assetPath);
        } catch (Throwable t) {
            Log.e(TAG, "asset " + assetPath + " unreadable", t);
            return null;
        }
    }

    /**
     * The page's one startup request: what frame this is, what build, whether the gated routes are open,
     * and the upload caps the page has to warn about <em>before</em> it sends anything.
     *
     * <p>The caps are reported rather than hardcoded in the script for the reason #133 was filed: an
     * operator learned the 32-part limit from a markdown file and lost a batch to it. A page that copies
     * a constant from a manual drifts from the code that enforces it; a page that reads it cannot.
     * Ungated like the rest of the page's startup reads, and carries no secret: {@code trustedNetwork}
     * is already in {@code /state}, and the token is in neither document.
     */
    private JsonObject bootJson() {
        JsonObject o = new JsonObject();
        o.addProperty("platform", safe(() -> controller.platform()));
        o.addProperty("deviceName", deviceName());
        o.addProperty("ip", safe(() -> controller.localIp()));
        o.addProperty("webPort", boundPort);
        o.addProperty("debug", BuildConfig.DEBUG);
        boolean trusted;
        try {
            trusted = controller.trustedNetwork();
        } catch (Throwable t) {
            trusted = false;
        }
        o.addProperty("trustedNetwork", trusted);
        o.addProperty("tokenExpected", !trustedNetworkToken().isEmpty());
        String summary;
        try {
            summary = controller.appBuildSummary();
        } catch (Throwable t) {
            summary = "";
        }
        o.addProperty("buildSummary", summary == null ? "" : summary);
        o.addProperty("uiEtag", WebAssets.entityTag());
        JsonObject caps = new JsonObject();
        caps.addProperty("maxBytesPerFile", MAX_UPLOAD_BYTES);
        caps.addProperty("maxBytesTotal", MAX_UPLOAD_TOTAL_BYTES);
        // MAX_UPLOAD_PARTS is deliberately not published. The page sends exactly one part per request,
        // so the part cap cannot be reached from it and there is nothing here for a client to warn
        // about; a published field no one reads is the dead shape this repo deletes. The route still
        // enforces it — a route is not a client.
        o.add("upload", caps);
        String reboot = bootNoteForReboot();
        if (reboot != null) {
            o.addProperty("rebootNote", reboot);
        }
        return o;
    }

    /**
     * One startup line naming the newest self-heal that was <em>not</em> a crash. Deliberately not
     * folded into the crash count: an EO2 that rebooted itself at 03:00 and the crash that emptied a
     * store want different sentences, and one badge covering both would hide whichever came second.
     */
    private String bootNoteForReboot() {
        try {
            File dir = controller.reportDir();
            DiagnosticsReport.Stats s = DiagnosticsReport.stats(dir);
            // The trigger token from the file name, not a boolean on Stats: a store whose newest report
            // is a manual capture is not evidence of a self-recovery, and saying it rebooted would be
            // reading a name as if it were a result.
            if (s.count == 0 || !DiagnosticsReport.TRIGGER_REBOOT.equals(s.lastTrigger)
                    || s.lastAtMs <= 0) {
                return null;
            }
            String refused = DiagnosticsReport.refusedDispatch(dir);
            return "last self-recovery reboot " + DiagnosticsReport.localTime(s.lastAtMs)
                    + (refused == null ? " — no record of that reboot command being refused"
                            : " — its reboot command was REFUSED: " + refused);
        } catch (Throwable t) {
            return null;
        }
    }

    /** A controller read that must never fail the page: the answer may be wrong, the request may not be. */
    private String safe(WebControllerRead read) {
        try {
            String v = read.get();
            return v == null ? "" : v;
        } catch (Throwable t) {
            return "";
        }
    }

    /** API 19 has no {@code java.util.function}; this is the one-call shape {@link #safe} needs. */
    private interface WebControllerRead {
        String get() throws Exception;
    }

    /**
     * {@code POST /update}: stages an APK uploaded from the web UI. Verification runs on the
     * device the same way as the self-update download path (size cap, SHA-256, signature
     * against the installed certificate, strictly newer versionCode); on success the APK is
     * moved into the update staging area, not installed. The response carries the computed
     * SHA-256 so the user can confirm it against the published release before installing.
     */
    private void handleUpdateUpload(Map<String, String> headers, InputStream is, OutputStream os)
            throws IOException {
        String boundary = MultipartParser.boundaryFromContentType(headers.get("content-type"));
        if (boundary == null) {
            sendJson(os, 400, errorJson("expected multipart/form-data with a boundary"));
            return;
        }
        File updatesDir = controller.apkUploadDir();
        if (updatesDir == null || (!updatesDir.isDirectory() && !updatesDir.mkdirs())) {
            sendJson(os, 500, errorJson("cannot create update dir"));
            return;
        }
        File incoming = new File(updatesDir, "apk_tmp_" + System.nanoTime());
        if (!incoming.isDirectory() && !incoming.mkdirs()) {
            sendJson(os, 500, errorJson("cannot create update temp dir"));
            return;
        }

        try {
            InputStream bodyStream = is;
            long contentLength = parseLongLenient(headers.get("content-length"));
            if (contentLength >= 0 && contentLength <= MAX_IN_MEMORY_UPLOAD_BYTES) {
                bodyStream = new ByteArrayInputStream(readAll(is, contentLength));
            }
            List<MultipartParser.Part> parsed = MultipartParser.parse(bodyStream, boundary, incoming,
                    UpdateManifest.MAX_APK_BYTES, UpdateManifest.MAX_APK_BYTES, 4);

            MultipartParser.Part apk = null;
            int fileParts = 0;
            for (MultipartParser.Part p : parsed) {
                if (p.isFile()) {
                    fileParts++;
                    if (apk == null) {
                        apk = p;
                    }
                }
            }
            if (apk == null) {
                sendJson(os, 400, errorJson("no file in upload"));
                return;
            }
            if (fileParts > 1) {
                sendJson(os, 400, errorJson("expected exactly one file"));
                return;
            }

            ApkUploadResult result = controller.uploadApk(apk.file);
            if (result == null) {
                sendJson(os, 500, errorJson("internal error: upload result unavailable"));
                return;
            }
            JsonObject o = new JsonObject();
            o.addProperty("ok", result.ok);
            o.addProperty("sha256", result.sha256);
            o.addProperty("sizeBytes", result.sizeBytes);
            o.addProperty("signatureValid", result.signatureValid);
            o.addProperty("reason", result.reason);
            sendJson(os, result.ok ? 200 : 400, o);
        } finally {
            cleanDir(incoming);
            incoming.delete();
        }
    }

    /**
     * Applies a raw JSON configuration body (shared by {@code POST /config} and
     * {@code POST /config/import}). The body is read off the socket with a hard cap before the
     * controller touches it.
     */
    private void handleConfigPost(Map<String, String> headers, InputStream is, OutputStream os)
            throws IOException {
        long declared = parseLongLenient(headers.get("content-length"));
        if (declared > MAX_CONFIG_BODY_BYTES) {
            sendJson(os, 413, errorJson("configuration exceeds " + (MAX_CONFIG_BODY_BYTES / 1024L)
                    + " KB size limit"));
            return;
        }
        // Read the declared length, not until EOF: a POSTing client (the config editor's Save
        // button, curl, fetch) keeps the connection open waiting for the response, so waiting for
        // end-of-stream deadlocks until the client times out — the write lands, but only after the
        // caller has given up. Only an undeclared body falls back to reading to EOF.
        byte[] body = declared >= 0 ? readAll(is, declared) : readBounded(is, MAX_CONFIG_BODY_BYTES);
        if (body.length > MAX_CONFIG_BODY_BYTES) {
            sendJson(os, 413, errorJson("configuration exceeds " + (MAX_CONFIG_BODY_BYTES / 1024L)
                    + " KB size limit"));
            return;
        }
        String error;
        try {
            error = controller.importConfigurationJson(new String(body, UTF_8));
        } catch (Exception e) {
            Log.e(TAG, "config import failed", e);
            error = "internal error: " + e.getClass().getSimpleName();
        }
        if (error == null) {
            sendJson(os, 200, okJson("configuration applied"));
        } else {
            sendJson(os, 400, errorJson(error));
        }
    }

    /**
     * Applies a {@code POST /devicename} body as this frame's label. The name travels in the body
     * rather than the query string so it cannot end up in a logged request line or a pasted URL; an
     * empty body clears it. Only the declared length is read, for the reason given in
     * {@link #handleConfigPost}. Sanitising and the overlay refresh are the implementor's, not ours.
     */
    private void handleDeviceNamePost(Map<String, String> headers, InputStream is, OutputStream os)
            throws IOException {
        long declared = parseLongLenient(headers.get("content-length"));
        if (declared > MAX_DEVICE_NAME_BODY_BYTES) {
            sendJson(os, 413, errorJson("device name exceeds " + MAX_DEVICE_NAME_BODY_BYTES
                    + " bytes"));
            return;
        }
        byte[] body = declared >= 0 ? readAll(is, declared) : readBounded(is, MAX_DEVICE_NAME_BODY_BYTES);
        if (body.length > MAX_DEVICE_NAME_BODY_BYTES) {
            sendJson(os, 413, errorJson("device name exceeds " + MAX_DEVICE_NAME_BODY_BYTES
                    + " bytes"));
            return;
        }
        String name;
        try {
            name = controller.setDeviceName(new String(body, UTF_8));
        } catch (Exception e) {
            Log.e(TAG, "device name write failed", e);
            sendJson(os, 500, errorJson("internal error: " + e.getClass().getSimpleName()));
            return;
        }
        JsonObject o = new JsonObject();
        o.addProperty("ok", true);
        // Echo the stored form, so a name the sanitiser shortened is visible instead of silent.
        o.addProperty("name", name);
        o.addProperty("cleared", name.isEmpty());
        sendJson(os, 200, o);
    }

    /**
     * Applies a {@code POST /fontscale} body as this frame's font-scale multiplier. The value travels in the
     * body rather than the query string for the reason given on {@link #handleDeviceNamePost}. Parsing and
     * the bounds are {@link FrameTypography}'s — one rule for the web page, the options dialog if one ever
     * grows one, and the stored value — and the response echoes the scale that is now <em>in effect</em>,
     * which is not necessarily the one that was sent: a request the frame refuses comes back with the
     * previous value beside {@code requestedPercent}, so the page can say so instead of the operator
     * watching a wall that did not change and assuming the button did nothing.
     */
    private void handleFontScalePost(Map<String, String> headers, InputStream is, OutputStream os)
            throws IOException {
        long declared = parseLongLenient(headers.get("content-length"));
        if (declared > MAX_FONT_SCALE_BODY_BYTES) {
            sendJson(os, 413, errorJson("font scale exceeds " + MAX_FONT_SCALE_BODY_BYTES + " bytes"));
            return;
        }
        byte[] body = declared >= 0
                ? readAll(is, declared) : readBounded(is, MAX_FONT_SCALE_BODY_BYTES);
        if (body.length > MAX_FONT_SCALE_BODY_BYTES) {
            sendJson(os, 413, errorJson("font scale exceeds " + MAX_FONT_SCALE_BODY_BYTES + " bytes"));
            return;
        }
        int requested = FrameTypography.parsePercent(new String(body, UTF_8));
        if (requested == FrameTypography.INVALID) {
            sendJson(os, 400, errorJson("font scale must be a multiplier from "
                    + (FrameTypography.MIN_PERCENT / 100f) + " to " + (FrameTypography.MAX_PERCENT / 100f)
                    + " (e.g. 1.25), or the same range as a percentage with a trailing % sign (e.g. 125%)"));
            return;
        }
        int applied;
        try {
            applied = controller.setFrameFontScalePercent(requested);
        } catch (Exception e) {
            Log.e(TAG, "font scale write failed", e);
            sendJson(os, 500, errorJson("internal error: " + e.getClass().getSimpleName()));
            return;
        }
        JsonObject o = new JsonObject();
        o.addProperty("ok", true);
        o.addProperty("requestedPercent", requested);
        o.addProperty("percent", applied);
        o.addProperty("pxPerSp", FrameTypography.pxPerSp(applied));
        // Deliberately no appliedPxPerSp here. The write lands on the UI thread asynchronously, so a
        // measurement taken on this worker half a millisecond later describes the instant, not the change —
        // it can read as the pre-write value on a frame that applied it fine. The page reloads after the
        // message, and the reloaded section prints the measured number, which is the honest place for it;
        // /state's font.appliedPxPerSp is the same read at any time.
        sendJson(os, 200, o);
    }

    /**
     * Reads the whole request body into memory, stopping just past {@code limit} bytes so an
     * oversized body is detected (and rejected by the caller) instead of pinning the socket or
     * exhausting the heap.
     */
    private static byte[] readBounded(InputStream in, long limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
            if (out.size() > limit) {
                break;
            }
        }
        return out.toByteArray();
    }

    /** Parses a non-negative long, returning -1 for null/empty/invalid input. */
    private static long parseLongLenient(String s) {
        if (s == null) {
            return -1;
        }
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * Reads up to {@code total} bytes from {@code in} into a fresh array. Returns exactly the bytes
     * read; if the stream ends early it returns the (shorter) array. Bounded by {@code total} so a
     * bogus oversized {@code Content-Length} cannot exhaust the heap.
     */
    private static byte[] readAll(InputStream in, long total) throws IOException {
        if (total <= 0) {
            return new byte[0];
        }
        int n = (int) Math.min(total, (long) Integer.MAX_VALUE);
        byte[] out = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(out, off, n - off);
            if (r < 0) {
                break;
            }
            off += r;
        }
        if (off == n) {
            return out;
        }
        byte[] trimmed = new byte[off];
        System.arraycopy(out, 0, trimmed, 0, off);
        return trimmed;
    }

    // --- what is still rendered here: JSON listings, and the frame's own facts ---
    //
    // Everything HTML this server used to build is gone: the page lives in assets/web/ (see
    // WebAssets) and reads the JSON routes below. The routes that return HTML now return that one file,
    // and the listings below are what a script — or the page — reads.

    /**
     * This frame's device name, for {@code /boot}: the header is the first thing the page renders, and a
     * controller that cannot reach its preferences must yield "no name" rather than a failed request.
     */
    private String deviceName() {
        try {
            String n = controller.deviceName();
            return n == null ? "" : n;
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * Forgets one asset ({@code asset} param) or a whole backend's worth ({@code backend} alone).
     * Reports how many the backend stopped holding, because "0" from a backend that has no such
     * obligation and "0" because nothing matched are different answers to give a person acting on a
     * removal request.
     */
    private void handleForgetPost(java.util.Map<String, String> params, java.io.OutputStream os)
            throws IOException {
        String backendId = params.get("backend");
        if (backendId == null || backendId.trim().isEmpty()) {
            sendJson(os, 400, errorJson("a backend id is required"));
            return;
        }
        int count;
        try {
            count = controller.forgetMedia(backendId.trim(), trimToNull(params.get("asset")));
        } catch (IllegalArgumentException e) {
            // The caller named one backend and pasted another's asset key. Refusing is the answer;
            // marking the wrong ledger would report a success that freed nothing.
            sendJson(os, 400, errorJson(e.getMessage()));
            return;
        } catch (Exception e) {
            sendJson(os, 500, errorJson("forget failed: " + e.getClass().getSimpleName()));
            return;
        }
        JsonObject out = new JsonObject();
        out.addProperty("forgotten", count);
        sendJson(os, 200, out);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** The {@code /reports.json} listing: what the names carry, plus each one's header {@code Reason}. */
    private String renderReportListJson() {
        JsonArray arr = new JsonArray();
        DiagnosticsReport.Info[] reports;
        try {
            reports = controller.listReports();
        } catch (Throwable t) {
            return arr.toString();
        }
        for (DiagnosticsReport.Info r : reports) {
            JsonObject o = new JsonObject();
            o.addProperty("name", r.name);
            o.addProperty("trigger", r.trigger);
            o.addProperty("epochMillis", r.epochMillis);
            o.addProperty("versionCode", r.versionCode);
            o.addProperty("reason", r.reason);
            o.addProperty("size", r.sizeBytes);
            o.addProperty("lastModified", r.lastModified);
            arr.add(o);
        }
        return arr.toString();
    }

    private String renderCrashListJson() {
        JsonArray arr = new JsonArray();
        CrashStore.Info[] dumps;
        try {
            dumps = controller.listCrashDumps();
        } catch (Throwable t) {
            return arr.toString();
        }
        for (CrashStore.Info d : dumps) {
            JsonObject o = new JsonObject();
            o.addProperty("name", d.name);
            o.addProperty("kind", d.kind);
            o.addProperty("epochMillis", d.epochMillis);
            o.addProperty("versionCode", d.versionCode);
            o.addProperty("exception", d.exception);
            o.addProperty("size", d.sizeBytes);
            o.addProperty("lastModified", d.lastModified);
            arr.add(o);
        }
        return arr.toString();
    }

    private String renderFileListJson() {
        UploadedMedia.FileInfo[] files = controller.listUploadedFiles();
        JsonArray arr = new JsonArray();
        for (UploadedMedia.FileInfo f : files) {
            JsonObject o = new JsonObject();
            o.addProperty("name", f.name);
            o.addProperty("size", f.size);
            o.addProperty("lastModified", f.lastModified);
            arr.add(o);
        }
        return arr.toString();
    }

    // --- helpers ---

    private String decodePathSegment(String path) {
        return segmentAfter(path, "/files/", null);
    }

    private String decodePathSegment(String path, String suffix) {
        return segmentAfter(path, "/files/", suffix);
    }

    /** The one path segment after {@code prefix}, minus an optional trailing {@code suffix}. */
    private static String segmentAfter(String path, String prefix, String suffix) {
        String rest = path.substring(prefix.length());
        if (suffix != null && rest.endsWith(suffix)) {
            rest = rest.substring(0, rest.length() - suffix.length());
        }
        return rest;
    }

    private static int intParam(Map<String, String> params, String key, int dflt) {
        String v = params.get(key);
        if (v == null) {
            return dflt;
        }
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return dflt;
        }
    }

    private static String urlDecode(String s) {
        if (s == null) {
            return "";
        }
        try {
            return java.net.URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static String urlEncode(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static String escapeHtml(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&':
                    sb.append("&amp;");
                    break;
                case '<':
                    sb.append("&lt;");
                    break;
                case '>':
                    sb.append("&gt;");
                    break;
                case '"':
                    sb.append("&quot;");
                    break;
                default:
                    sb.append(c);
            }
        }
        return sb.toString();
    }


    private static Map<String, String> parseQuery(String query) {
        Map<String, String> m = new HashMap<String, String>();
        if (query == null || query.isEmpty()) {
            return m;
        }
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String k;
            String v;
            if (eq >= 0) {
                k = pair.substring(0, eq);
                v = pair.substring(eq + 1);
            } else {
                k = pair;
                v = "";
            }
            m.put(urlDecode(k), urlDecode(v));
        }
        return m;
    }

    static String contentTypeFor(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0) {
            return "application/octet-stream";
        }
        String e = name.substring(dot + 1).toLowerCase(Locale.US);
        if (e.equals("txt")) {
            return "text/plain; charset=utf-8";
        }
        if (e.equals("jpg") || e.equals("jpeg")) {
            return "image/jpeg";
        }
        if (e.equals("png")) {
            return "image/png";
        }
        if (e.equals("gif")) {
            return "image/gif";
        }
        if (e.equals("webp")) {
            return "image/webp";
        }
        if (e.equals("mp4") || e.equals("m4v")) {
            return "video/mp4";
        }
        if (e.equals("mov")) {
            return "video/quicktime";
        }
        if (e.equals("mkv")) {
            return "video/x-matroska";
        }
        if (e.equals("ts")) {
            return "video/mp2ts";
        }
        if (e.equals("webm")) {
            return "video/webm";
        }
        return "application/octet-stream";
    }

    private static JsonObject okJson(String msg) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", true);
        o.addProperty("msg", msg);
        return o;
    }

    private static JsonObject errorJson(String msg) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", false);
        o.addProperty("msg", msg);
        return o;
    }

    private void send(OutputStream os, int status, String contentType, String body) throws IOException {
        byte[] bytes = body == null ? new byte[0] : body.getBytes(UTF_8);
        writeHead(os, status, contentType, bytes.length);
        if (bytes.length > 0) {
            os.write(bytes);
        }
        os.flush();
    }

    private void sendJson(OutputStream os, int status, JsonObject body) throws IOException {
        send(os, status, "application/json", body.toString());
    }

    /**
     * Streams a media file for the page — the shared rule behind {@code /files/<name>} and
     * {@code /cache/<name>}, so the inline decision cannot be made differently in two places.
     *
     * <p>Inline by default, because an {@code <img>} cannot render an attachment and both a preview of the
     * last upload and a preview of what is on the wall depend on that.
     *
     * <p>Inline is granted ONLY to the types a browser cannot turn into a document. That restriction is not
     * decoration: {@code POST /upload} is ungated by design (a form POST from any page the frame's kiosk
     * WebView ever renders can put bytes here), the stored name is whatever the uploader typed, and an
     * unmapped or absent extension maps to {@code application/octet-stream} — the one type browsers
     * MIME-sniff into something executable. Attaching those keeps the bytes unrenderable at the frame's own
     * origin, which is the origin holding the configuration token in localStorage and passing the
     * same-origin check on every write. Anything the page cannot preview stays a download, and {@code ?dl=1}
     * forces the attachment form for the rest. ({@code X-Content-Type-Options: nosniff} in
     * {@link #writeHead} is the second gate, not this one.)
     */
    private void serveMedia(OutputStream os, File f, Map<String, String> params) throws IOException {
        String type = contentTypeFor(f.getName());
        boolean previewable = type.startsWith("image/") || type.startsWith("video/")
                || type.startsWith("text/");
        streamFile(os, f, type,
                ("1".equals(params.get("dl")) || !previewable) ? f.getName() : null);
    }

    /** Streams a file as a download — the crash and report bodies, which nobody previews inline. */
    private void streamFile(OutputStream os, File f, String contentType) throws IOException {
        streamFile(os, f, contentType, f.getName());
    }

    /**
     * @param attachmentName the name to offer as a download, or {@code null} to let the browser render
     *        the bytes itself. An upload served inline is what makes a preview of the last photo
     *        possible; {@code ?dl=1} on the page's Save buttons asks for the attachment form back.
     */
    private void streamFile(OutputStream os, File f, String contentType, String attachmentName)
            throws IOException {
        // Open before sending headers so a concurrently-deleted file yields a clean 500
        // instead of a 200 head followed by a failed body.
        FileInputStream in = new FileInputStream(f);
        long len = f.length();
        writeHead(os, 200, contentType, len, attachmentName);
        try {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                os.write(buf, 0, n);
            }
        } finally {
            in.close();
        }
        os.flush();
    }

    private void writeHead(OutputStream os, int status, String contentType, long contentLength)
            throws IOException {
        writeHead(os, status, contentType, contentLength, null, null);
    }

    private void writeHead(OutputStream os, int status, String contentType, long contentLength,
            String attachmentName) throws IOException {
        writeHead(os, status, contentType, contentLength, attachmentName, null);
    }

    /**
     * @param etag sets the validator and, with it, {@code Cache-Control: no-cache} — the bundled UI is
     *        revalidated on every load rather than trusted for a TTL, because this server has no way to
     *        invalidate a URL it never versioned, and a page cached for an hour would survive the update
     *        that changed it. Revalidation costs an empty {@code 304}.
     */
    private void writeHead(OutputStream os, int status, String contentType, long contentLength,
            String attachmentName, String etag) throws IOException {
        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 ").append(status).append(' ').append(statusText(status)).append("\r\n");
        head.append("Content-Type: ").append(contentType).append("\r\n");
        head.append("Content-Length: ").append(contentLength).append("\r\n");
        // Every response, not just the file routes. This server hands out bytes it did not produce —
        // uploaded media, crash bodies, a configuration document — on the same origin as the page that
        // keeps the configuration token, and an unmapped extension arrives as application/octet-stream,
        // which is the type a browser will guess at. Refusing to guess is the cheaper guarantee than
        // proving every content-type mapping stays un-sniffable forever.
        head.append("X-Content-Type-Options: nosniff\r\n");
        if (attachmentName != null) {
            head.append("Content-Disposition: attachment; filename=\"").append(escapeHtml(attachmentName))
                    .append("\"\r\n");
        }
        if (etag != null) {
            head.append("ETag: ").append(etag).append("\r\n");
            head.append("Cache-Control: no-cache\r\n");
        }
        head.append("Connection: close\r\n");
        head.append("\r\n");
        os.write(head.toString().getBytes(UTF_8));
    }

    /**
     * A {@code 304} carries no body and — unlike every other response here — no {@code Content-Type} or
     * {@code Content-Length}: a zero length on a 200 is a fact about an empty document, and on a 304 it
     * would read as one.
     */
    private void writeNotModified(OutputStream os, String etag) throws IOException {
        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 304 ").append(statusText(304)).append("\r\n");
        head.append("ETag: ").append(etag).append("\r\n");
        head.append("Cache-Control: no-cache\r\n");
        head.append("Connection: close\r\n");
        head.append("\r\n");
        os.write(head.toString().getBytes(UTF_8));
        os.flush();
    }

    private static String statusText(int status) {
        switch (status) {
            case 200:
                return "OK";
            case 304:
                return "Not Modified";
            case 400:
                return "Bad Request";
            case 403:
                return "Forbidden";
            case 404:
                return "Not Found";
            case 405:
                return "Method Not Allowed";
            case 413:
                return "Payload Too Large";
            case 500:
                return "Internal Server Error";
            default:
                return "OK";
        }
    }

    private static String readLine(InputStream is) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int c;
        while ((c = is.read()) != -1) {
            if (c == '\n') {
                break;
            }
            out.write(c);
            if (out.size() > 8192) {
                return null;
            }
        }
        if (c == -1 && out.size() == 0) {
            return null;
        }
        byte[] b = out.toByteArray();
        int len = b.length;
        if (len > 0 && b[len - 1] == '\r') {
            len--;
        }
        return new String(b, 0, len, UTF_8);
    }

    private static Map<String, String> readHeaders(InputStream is) throws IOException {
        Map<String, String> m = new HashMap<String, String>();
        String line;
        int total = 0;
        while ((line = readLine(is)) != null && !line.isEmpty()) {
            total += line.length() + 1;
            if (total > MAX_HEADER_BYTES) {
                throw new IOException("header size limit exceeded");
            }
            int colon = line.indexOf(':');
            if (colon > 0) {
                m.put(line.substring(0, colon).trim().toLowerCase(Locale.US),
                        line.substring(colon + 1).trim());
            }
        }
        return m;
    }

    private static void cleanFile(File f) {
        if (f != null && f.exists() && !f.delete()) {
            // best effort
        }
    }

    private static void cleanDir(File dir) {
        if (dir == null || !dir.exists()) {
            return;
        }
        File[] children = dir.listFiles();
        if (children != null) {
            for (File c : children) {
                if (c.isFile()) {
                    c.delete();
                }
            }
        }
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }
}
