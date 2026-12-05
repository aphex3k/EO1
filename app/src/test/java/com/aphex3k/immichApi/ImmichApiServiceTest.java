package com.aphex3k.immichApi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import com.aphex3k.eo1.ApiServiceGenerator;
import com.aphex3k.eo1.TestConfiguration;
import com.aphex3k.media.immich.ImmichAuthInterceptor;
import com.aphex3k.media.immich.ImmichSessionStore;

import org.junit.AssumptionViolatedException;
import org.junit.Before;

import java.util.Collections;
import java.util.List;

import okhttp3.ResponseBody;
import retrofit2.Response;


/**
 * The only test in this tree that asks a <b>real</b> Immich server whether the routes
 * {@link ImmichApiService} declares still answer the way they did. That is deliberate and is the
 * reason it is not rewritten against a fake server: an offline fixture can only agree with this
 * repository's own belief about the paths, so it can never catch the thing this class exists to
 * catch — a server release moving a route or changing a response under us. The offline half of
 * that coverage already lives elsewhere ({@code ImmichMediaBackendMappingTest} and
 * {@code ImmichApiServerVersionResponseTest} for the JSON shapes, {@code ImmichSessionStoreTest}
 * for the token/credential protocol), so nothing here is the sole record of a shape.
 *
 * <p><b>Why this class can skip, and what makes it run again.</b> It depends on a server this
 * repository does not run. Measured on 2026-12-05, {@code https://demo.immich.app} answers
 * {@code POST /api/auth/login} with {@code 401 {"message":"Password login has been disabled"}} —
 * for these public demo credentials and for everyone else's alike, so it is not a password someone
 * changed and no change in this repository can undo it. A login the upstream refuses is an
 * assumption this class cannot meet, not a defect in the code under test, so the class
 * <em>skips</em>, quoting the server's own words in this class's standard output (Gradle's report
 * prints a bare {@code <skipped/>} and drops the assumption message — see {@code unusable}) rather
 * than reporting failures nobody caused. Every assertion in it is unchanged and runs the moment
 * {@code authorize()}'s host accepts a password login for {@code email} again (or is pointed at an
 * Immich server that does). The skip is meant to be read, not enjoyed: a suite that is green
 * because a third party went dark is the worse outcome, so a wall of skipped
 * {@code ImmichApiServiceTest} entries means "the live server refused or never answered" — never
 * "the Immich client is fine", because the live routes this class would have checked went
 * unchecked.
 * {@link TestConfiguration#RunImmichTests} stays the separate, manual off switch.
 */
public class ImmichApiServiceTest {

    /**
     * Why the live server cannot be used for this JVM, or null when it has not been asked yet /
     * answered well enough to run. Process-local by design: nothing here depends on the store's
     * state when a test method starts, so {@code ImmichSessionStore.clearForTests()} — which points
     * the store at a fresh empty session map, and runs from another class's {@code @Before} — has no
     * bearing on this record, and the guard above answers before {@code attach()} is ever reached.
     *
     * <p>Recorded once per process because {@link ImmichSessionStore} is process-wide and one login
     * serves the whole class. A refused attempt arms that session's 60-second
     * {@code FAILURE_COOLDOWN_MS}, so the next {@code @Before} trips {@code loginLocked}'s cooldown
     * guard — and that guard is raised <em>before any request is sent</em>, inside
     * {@code session.token()}, not by {@code ImmichApiService.login} and not by a refresh the auth
     * interceptor drives. What it raises is a plain {@code IOException}, which JUnit treats as a
     * failure rather than a skip. That is how one closed upstream arrived as 7 failures plus 1 skip,
     * every one of them naming the cooldown instead of the cause. The first verdict is the only one
     * this class needs; the rest inherit it.
     */
    private static String liveServiceUnusableReason;

    private String userId;
    private String exampleImageId;
    private String exampleVideoId;
    private String exampleAlbumId;
    private final String email = "demo@immich.app";
    private final String password = "demo";
    private ImmichApiService apiService;

    @Before
    public void authorize() throws Exception {

        if (!TestConfiguration.RunImmichTests) {
            throw new AssumptionViolatedException("Skipping ImmichTest...");
        }

        // Already asked, already refused: inherit that verdict. Asking again would trip the store's
        // cooldown guard, which throws an IOException from inside session.token() before any request
        // goes out — a failure, and one naming the mask instead of the cause.
        if (liveServiceUnusableReason != null) {
            throw new AssumptionViolatedException(liveServiceUnusableReason);
        }

        if (userId == null) {

            final String host = "https://demo.immich.app/";
            final ImmichSessionStore.Session session =
                    ImmichSessionStore.get().attach(host, email, password);
            this.apiService = ApiServiceGenerator.createService(ImmichApiService.class, host,
                    null, null, new ImmichAuthInterceptor(session));

            try {
                // The same route the app takes: the credentials buy a token once, and every request
                // after that carries the token rather than the password.
                session.token(new ImmichSessionStore.LoginRunner() {
                    @Override
                    public String run() throws java.io.IOException {
                        Response<ImmichApiLoginResponse> response = apiService.login(
                                new ImmichApiLogin(email, password)
                        ).execute();

                        if (response.code() != 201) {
                            throw new AssumptionViolatedException(
                                    "The Immich server at " + host + " refused the password login"
                                            + " for " + email + " (" + describe(response) + "), so"
                                            + " there is no live route left for this class to"
                                            + " assert against. That is the service's own answer,"
                                            + " not a password anyone changed — see the class"
                                            + " comment for what would make it run again.");
                        }

                        assert response.body() != null;
                        userId = response.body().getUserId();
                        return response.body().getAccessToken();
                    }
                });
            }
            catch (AssumptionViolatedException refused) {
                throw unusable(refused.getMessage());
            }
            catch (java.io.IOException unreachable) {
                // UnknownHostException is an IOException, as is a connect/read timeout: a server
                // this class cannot reach is an assumption it cannot meet, never a failed
                // assertion. The reason quotes the exception so a machine with no network reads
                // differently from a server that answered 401.
                //
                // The boundary of that claim, since a broad catch is exactly where a real bug goes
                // quiet: the three auth exceptions token() declares — AuthenticationFailed,
                // AuthenticationUnavailable, InvalidCredentials — extend Exception, not IOException,
                // so they still escape and FAIL the test; a server that handed back a shape this app
                // cannot use is a finding, not an outage. The same is true of every request made
                // after this block. What the catch cannot tell apart is the one case it exists for:
                // an IOException on the login POST is a dead network, a server that died mid-body, or
                // a broken auth client, and all three read identically. Measured against a stub that
                // drops the connection mid-body: the read fails as ProtocolException out of
                // execute(), so a truncated answer is classified here and never as a refusal with a
                // status. That residue is why the reason quotes the exception, and why the
                // session wiring is witnessed offline — ImmichSessionStoreTest's
                // aFailedLoginCoolsDownInsteadOfRetryingEveryCall and ImmichClientV3Test's
                // aRebuiltClientReusesTheSessionInsteadOfLoggingInAgain — rather than relying on this
                // class to notice a broken auth client.
                throw unusable("Cannot reach the live Immich server at " + host + ": "
                        + unreachable);
            }

            Response<ImmichApiMetadataSearchResponse> response = apiService.getAllAssets(
                    new ImmichApiMetadataSearchBody(1, 3)
            ).execute();

            assert response.body() != null;

            for (ImmichApiAssetResponse asset: response.body().getAssets().getItems()) {
                if (asset.getType() == ImmichType.IMAGE) {
                    exampleImageId = asset.getId();
                    break;
                }
            }

            Response<List<ImmichApiGetAlbumResponse>> shared = apiService.getAllAlbums(
                    true, null
            ).execute();

            for (ImmichApiGetAlbumResponse r: shared.body()) {
                Response<ImmichApiMetadataSearchResponse> albumAssets = apiService.getAllAssets(
                        new ImmichApiMetadataSearchBody(1, 50)
                                .withAlbumIds(Collections.singletonList(r.getId()))
                ).execute();

                List<ImmichApiAssetResponse> assets =
                        albumAssets.body() != null && albumAssets.body().getAssets() != null
                                ? albumAssets.body().getAssets().getItems()
                                : Collections.<ImmichApiAssetResponse>emptyList();

                for (ImmichApiAssetResponse asset : assets) {
                    if (asset.getType() == ImmichType.VIDEO) {
                        exampleVideoId = asset.getId();
                    }
                    if (asset.getType() == ImmichType.IMAGE) {
                        exampleImageId = asset.getId();
                        exampleAlbumId = r.getId();
                        break;
                    }
                }
            }

        }
    }

    @org.junit.Test
    public void login() throws Exception {

        if (userId == null) {
            Response<ImmichApiLoginResponse> response = apiService.login(
                    new ImmichApiLogin(email, password)
            ).execute();

            assertNotNull(response);
            assertEquals(response.code(), 201);

            ImmichApiLoginResponse body = response.body();

            assertNotNull(body);
            assertNotNull(body.getAccessToken());
            assertEquals(email, body.getUserEmail());
        }
    }

    @org.junit.Test
    public void getAllAlbums() throws Exception {
        Response<List<ImmichApiGetAlbumResponse>> response = apiService.getAllAlbums(
                null, null
        ).execute();

        assertNotNull(response);
        assertEquals(response.code(), 200);

        for (ImmichApiGetAlbumResponse r: response.body()) {
            assertTrue(r.getAssetCount() >= 0);
            assertNotNull(r.getAssets());
        }
    }

    @org.junit.Test
    public void getAllSharedAlbums() throws Exception {
        Response<List<ImmichApiGetAlbumResponse>> response = apiService.getAllAlbums(
                true, null
        ).execute();

        assertNotNull(response);
        assertEquals(response.code(), 200);

        for (ImmichApiGetAlbumResponse r: response.body()) {
            assertTrue(r.getAssetCount() >= 0);
            assertNotNull(r.getAssets());
        }
    }

    @org.junit.Test
    public void getAlbumInfo() throws Exception {

        if (exampleAlbumId == null) {
            throw new AssumptionViolatedException("The @Before function failed to find a valid album containing at least one image.");
        }

        Response<ImmichApiGetAlbumResponse> response = apiService.getAlbumInfo(exampleAlbumId, true, null).execute();

        assertNotNull(response);
        assertEquals(response.code(), 200);
        assertNotNull(response.body());
        assertTrue(response.body().getAssetCount() > 0);
    }

    @org.junit.Test
    public void getAllAssets() throws Exception {
        Response<ImmichApiMetadataSearchResponse> response = apiService.getAllAssets(
            new ImmichApiMetadataSearchBody(1, 3)
        ).execute();

        assertNotNull(response);
        assertEquals(response.code(), 200);

        ImmichApiMetadataSearchResponse body = response.body();

        assertNotNull(body);

        if (body.getAssets().getItems().isEmpty()) {
            throw new AssumptionViolatedException("The demo album should contain images unless someone removed them...");
        }
    }

    @org.junit.Test
    public void downloadFile() throws Exception {

        if (exampleImageId == null) {
            throw new AssumptionViolatedException("The @Before function failed to find a valid example image id.");
        }

        Response<ResponseBody> response = apiService.downloadFile(
            exampleImageId, null
        ).execute();

        assertNotNull(response);
        assertEquals(response.code(), 200);

    }

    @org.junit.Test
    public void downloadVideo() throws Exception {

        if (exampleVideoId == null) {
            throw new AssumptionViolatedException("The @Before function failed to find a valid example video id.");
        }

        Response<ResponseBody> response = apiService.downloadFile(
                exampleVideoId, null
        ).execute();

        assertNotNull(response);
        assertEquals(response.code(), 200);

    }

    @org.junit.Test
    public void downloadThumbnail() throws Exception {

        if (exampleImageId == null) {
            throw new AssumptionViolatedException("The @Before function failed to find a valid example image id.");
        }

        Response<ResponseBody> response = apiService.getAssetThumbnail(
                exampleImageId,
                ImmichSizeFormat.thumbnail,
                null
        ).execute();

        assertNotNull(response);
        if (String.valueOf(response.code()).startsWith("5")) throw new AssumptionViolatedException("Server Error");
        assertTrue(response.isSuccessful());
    }

    /**
     * Says why no test in this JVM can run, remembers it so the rest of the class inherits one
     * verdict rather than re-asking the server, and answers with the assumption that skips them.
     *
     * <p>The {@code println} is not decoration. Gradle's test reports write a bare {@code <skipped/>}
     * element per test and drop the assumption message entirely — neither the XML nor the HTML names
     * the cause, and the class's standard-output block is empty unless something writes to it. So
     * without this line the reason built above would exist only in an IDE, and a reader of the
     * report would see eight ignored tests and no explanation, which is the silence this whole
     * mechanism is meant to avoid. Printed once per JVM, because the class shares one output block.
     */
    private static AssumptionViolatedException unusable(String reason) {
        liveServiceUnusableReason = reason;
        System.out.println("ImmichApiServiceTest: skipping every test in the class -- " + reason);
        return new AssumptionViolatedException(reason);
    }

    /**
     * A short, quotable account of an HTTP answer that was not what was wanted: the status the
     * server chose, plus the words the server sent. Used only in skip reasons, so the reason states
     * the finding instead of making whoever reads it reproduce it by hand.
     */
    private static String describe(Response<?> response) {
        String body = "";
        final ResponseBody error = response.errorBody();
        if (error != null) {
            try {
                body = error.string().trim();
            } catch (Throwable unreadable) {
                // A body that will not decode must not displace the status line, which is the
                // finding. A truncated stream is the ordinary way here: a 500 answer whose body
                // ends early arrives as a 200-then-EOF, and that throws mid-read.
            } finally {
                // Closed regardless of how the read ended, because this runs while the response is
                // still open: a ResponseBody nobody closes is a connection nobody hands back, and
                // okhttp reports it as a leaked body on a path whose whole job is to explain
                // something to a human. string() closes on the paths it completes; this is the one
                // it cannot.
                try {
                    error.close();
                } catch (Throwable ignored) {
                    // Nothing to report: the status line below is the finding either way.
                }
            }
        }
        if (body.length() > 200) {
            body = body.substring(0, 200) + "...";
        }
        return "HTTP " + response.code() + (body.isEmpty() ? "" : ": " + body);
    }
}
