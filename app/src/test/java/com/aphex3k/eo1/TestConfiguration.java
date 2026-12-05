package com.aphex3k.eo1;

public class TestConfiguration {

    /**
     * The manual off switch for {@code ImmichApiServiceTest}, the one test class that talks to a
     * live Immich server ({@code https://demo.immich.app}) instead of a fixture.
     *
     * <p>Left {@code true} on purpose even though that server currently refuses every password
     * login ({@code 401 "Password login has been disabled"}, measured 2026-12-05): turning this off
     * would silence the live check everywhere, including on the day the demo instance re-enables
     * password logins. {@code ImmichApiServiceTest} skips itself while the upstream is closed and
     * says why — see that class's comment for what makes it run again.
     */
    public static boolean RunImmichTests = true;
}
