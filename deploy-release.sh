#!/bin/bash
# Deploy the RELEASE variant to a frame: the same flow as ./deploy-debug.sh — a connected physical
# EO1/EO2 when one is attached, otherwise the API 19 EO1 AVD — built with `assembleRelease`.
#
# The flow itself lives in deploy-debug.sh, which is the variant engine; setting VARIANT=release
# selects the Gradle task, the APK path and the release-specific install rules there. One copy of
# the logcat filter, the AVD constraint patching and the adb timeout policy is deliberate: each of
# those is a lesson, and two copies of a lesson drift until one of them lies.
#
# Read this before the first run, because release fails in ways debug does not:
#   * Signing. `assembleRelease` signs only when local.properties carries eo1.signing.store.file /
#     .store.password / .key.alias / .key.password (app/build.gradle). A git worktree has no
#     local.properties of its own — copy it from the main checkout, or the script stops before
#     building rather than handing you an unsigned APK no device will take.
#   * Target. release is armeabi-v7a only and app/src/release/AndroidManifest.xml sets maxSdk 19, so
#     it installs on real EO hardware or an API 19 AVD — never on the arm64 API 21 fallback AVD that
#     debug uses on Apple Silicon. With no frame attached on Apple Silicon this script stops.
#   * It will not replace the debug build already on the frame — this ROM answers
#     INSTALL_PARSE_FAILED_INCONSISTENT_CERTIFICATES, and the only way past that is an uninstall,
#     which discards configuration.json (the frame's credentials), its SharedPreferences, uploaded
#     media, the media cache, files/eo1-app.log and the crash/report stores. The script removes the
#     old build and installs the new one in one pass — nothing to answer, and the failure it replaces
#     was easy to misread as a broken APK. configuration.json and the SharedPreferences are copied to
#     deploy-backups/ on the host first; uploads, the cache and the logs are not, so if the frame's
#     library matters, take the long way: /config/download from the web page, then --no-uninstall.
#   * versionCode. It defaults to 1 (app/build.gradle) unless VERSION_CODE=… is passed, so against a
#     frame running a published build the install is a refused downgrade; the script retries it with
#     `install -d`, but pass VERSION_CODE=<above the published code> instead, for the next reason:
#     UpdateManager stages any manifest build with a strictly greater versionCode than the installed
#     app, so a deploy below what the frame's manifest publishes is undone by the frame itself on its
#     next update cycle.
#   * Gates. Before anything is installed, the release variant is asked two questions about its own
#     binary (both live with the build step in deploy-debug.sh, which is the engine this only
#     configures). ./check-release-reflection.sh asks whether the types Gson builds by reflection
#     survived R8; ./check-web-ui.sh syntax-checks assets/web/app.js — a <script> is parsed whole
#     before any of it runs, so one stray token is a page that renders, looks usable and has no
#     working handlers — asserts the shell still loads exactly /app.css and /app.js, and asserts all
#     three assets are present and non-empty in the APK (release sets shrinkResources=true, and the
#     frame's entire control plane is those three files). Each is refused by default;
#     EO1_SKIP_REFLECTION_CHECK=1 and EO1_SKIP_WEBUI_CHECK=1 step past them on purpose.
#   * Observability. Release is R8-minified: the on-screen debug board is off, /state omits its
#     debug-gated fields, the panel shows no version overlay (and quiet hours make it black), and a
#     crash trace names obfuscated classes until retraced. This script therefore archives the build's
#     mapping as app/build/outputs/apk/release/mapping-<versionCode>-<gitSha>.txt.gz — a deployed
#     build that was never published has no entry in publish-update.sh's ledger, and
#     app/build/outputs/mapping/release/mapping.txt is overwritten by the next assembleRelease. The
#     durable record is still files/eo1-app.log; /state's app block is how you confirm the deploy
#     landed at all.
#
# This deploys to a device; it does not publish. Publishing — manifest, versionCode ledger, archived
# mapping, the roots gate — is ./publish-update.sh, and an APK installed from here is not what a
# frame would ever download.
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
VARIANT=release
export VARIANT
exec "${HERE}/deploy-debug.sh" "$@"
