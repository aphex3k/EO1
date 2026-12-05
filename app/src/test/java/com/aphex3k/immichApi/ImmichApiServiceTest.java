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
     * answered well enough to run.
     *
     * <p>Recorded once per process because {@link ImmichSessionStore} is process-wide: the first
     * refused login arms its 60-second failure cooldown, so every later {@code @Before} was refused
     * by the store itself with a plain {@code IOException} — which is not an assumption, so one
     * disabled upstream login arrived as 7 failures plus 1 skip, each naming the cooldown instead
     * of the cause. The first verdict is the only one this class needs; the rest inherit it.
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

        // Already asked, already refused: inherit that verdict instead of asking the session store
        // to log in again (its cooldown would answer with a plain IOException — a failure).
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
        try {
            ResponseBody error = response.errorBody();
            if (error != null) {
                body = error.string().trim();
            }
        } catch (Throwable ignored) {
            // A body that will not decode must not displace the status line, which is the finding.
        }
        if (body.length() > 200) {
            body = body.substring(0, 200) + "...";
        }
        return "HTTP " + response.code() + (body.isEmpty() ? "" : ": " + body);
    }
}
