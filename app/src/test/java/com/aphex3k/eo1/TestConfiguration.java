package com.aphex3k.eo1;

public class TestConfiguration {

    /**
     * The manual off switch for {@code ImmichApiServiceTest}, the one test class that talks to a
     * live Immich server ({@code https://demo.immich.app}) instead of a fixture.
     *
     * <p>Left {@code true} on purpose: that is what makes the live routes get checked whenever they
     * can be. The instance is not dependable in either direction — measured on 2026-12-05 answering
     * {@code 401 "Password login has been disabled"} at one point in the day and {@code 201} with a
     * token hours later — and the class handles both: it runs its assertions when the login is
     * accepted and skips, with the server's own words, when the server declines. Turning this off
     * would take the live check out of {@code ./gradlew test} regardless of which state the upstream
     * is in, so it is a knob for a developer who cannot reach the network, not a fix. See
     * {@code ImmichApiServiceTest}'s comment for what each answer means.
     */
    public static boolean RunImmichTests = true;
}
