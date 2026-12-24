#!/usr/bin/env node
/**
 * WebView geolocation invariants (nexa-andriod).
 *
 * "Around You" needs navigator.geolocation, and inside the APK it failed
 * instantly with PERMISSION_DENIED and no prompt at all, while the same page in
 * a browser asked normally. Three separate things have to be true, and none of
 * them fails loudly when it drifts — the feature just silently never works:
 *
 *   1. the manifest declares the location permissions;
 *   2. WebSettings has geolocation ENABLED (it is off by default in a WebView);
 *   3. WebChromeClient answers onGeolocationPermissionsShowPrompt.
 *
 * (3) is the subtle one: the default implementation invokes the callback with
 * "denied" immediately, so the page sees a denial without any dialog. And a
 * WebView never raises the OS permission dialog on its own, so the runtime
 * grant has to be requested from inside that callback.
 *
 * Run: node tests/native-geolocation.test.js
 */
const fs = require("fs");
const path = require("path");

const ROOT = path.resolve(__dirname, "..");
const MANIFEST = fs.readFileSync(
  path.join(ROOT, "app/src/main/AndroidManifest.xml"),
  "utf8"
);
const MAIN = fs.readFileSync(
  path.join(ROOT, "app/src/main/java/com/nexa/messenger/MainActivity.java"),
  "utf8"
);

let pass = 0;
let fail = 0;
function ok(name, cond, detail) {
  if (cond) {
    pass++;
    console.log("  \u2713 " + name);
  } else {
    fail++;
    console.log("  \u2717 " + name + (detail !== undefined ? "   >> " + detail : ""));
  }
}
const section = (t) => console.log("\n" + t);

// ── 1. manifest ────────────────────────────────────────────────────────────
section("1. The manifest declares location");
ok(
  "ACCESS_COARSE_LOCATION is declared",
  /<uses-permission android:name="android\.permission\.ACCESS_COARSE_LOCATION"\s*\/>/.test(MANIFEST)
);
ok(
  "ACCESS_FINE_LOCATION is declared",
  /<uses-permission android:name="android\.permission\.ACCESS_FINE_LOCATION"\s*\/>/.test(MANIFEST)
);
ok(
  "location is not declared as a required feature (would hide the app from tablets)",
  !/<uses-feature android:name="android\.hardware\.location"[^>]*required="true"/.test(MANIFEST)
);

// ── 2. WebSettings ─────────────────────────────────────────────────────────
section("2. The WebView has geolocation enabled");
ok(
  "setGeolocationEnabled(true) is called",
  /settings\.setGeolocationEnabled\(\s*true\s*\)/.test(MAIN),
  "a WebView defaults to DISABLED and fails the request instantly"
);
ok(
  "a geolocation database path is provided",
  /setGeolocationDatabasePath/.test(MAIN)
);

// ── 3. the prompt handler ──────────────────────────────────────────────────
section("3. The chrome client answers the geolocation prompt");
ok(
  "onGeolocationPermissionsShowPrompt is overridden",
  /public void onGeolocationPermissionsShowPrompt\s*\(/.test(MAIN),
  "without this the default implementation denies every request with no dialog"
);
ok(
  "it invokes the callback with an explicit boolean",
  /callback\.invoke\(\s*\w+\s*,\s*(true|false|granted)/.test(MAIN),
  "leaving the callback unanswered leaves the page's request pending forever"
);
ok(
  "it requests the runtime permission when not already granted",
  /ActivityCompat\.requestPermissions\([\s\S]{0,400}ACCESS_FINE_LOCATION/.test(MAIN),
  "a WebView never raises the OS dialog by itself"
);
ok(
  "it grants immediately when the permission is already held",
  /hasLocationPermission\(\)[\s\S]{0,200}callback\.invoke\(\s*\w+\s*,\s*true/.test(MAIN)
);

// ── 4. the runtime result ──────────────────────────────────────────────────
section("4. The runtime result is honoured correctly");
ok(
  "there is a dedicated request code",
  /LOCATION_PERMISSION_REQUEST_CODE\s*=\s*\d+/.test(MAIN)
);
ok(
  "the result handler answers the pending callback",
  /requestCode\s*==\s*LOCATION_PERMISSION_REQUEST_CODE[\s\S]{0,900}pendingGeoCallback\.invoke/.test(MAIN),
  "a callback left unanswered keeps the page's location request pending"
);
/* Android 12+ offers "approximate location", which denies FINE and grants
   COARSE. Around You only publishes a ~1km cell, so approximate is fine — but
   checking grantResults[0] alone reads that grant as a denial. */
ok(
  "ANY grant counts (approximate location on Android 12+)",
  /for\s*\(\s*int\s+\w+\s*:\s*grantResults\s*\)/.test(MAIN),
  "checking grantResults[0] only treats 'approximate' as a denial"
);
ok(
  "a denial is remembered so the dialog is not re-raised every retry",
  /locationPromptDenied\s*=\s*!granted/.test(MAIN)
);

// ── 5. recovery path ───────────────────────────────────────────────────────
section("5. A blocked user can recover");
ok(
  "the JS bridge exposes openAppSettings()",
  /@JavascriptInterface[\s\S]{0,200}public void openAppSettings\(\)/.test(MAIN),
  "Android will not re-show a denied permission dialog; app settings is the only fix"
);
ok(
  "it opens the app's own settings page",
  /ACTION_APPLICATION_DETAILS_SETTINGS/.test(MAIN)
);
ok(
  "the JS bridge exposes the current permission state",
  /@JavascriptInterface[\s\S]{0,200}public boolean hasLocationPermissionNow\(\)/.test(MAIN)
);

// ── 6. the web side agrees ─────────────────────────────────────────────────
section("6. The web layer uses the bridge it is offered");
const WEB = "/workspace/project/Nexa/nexa-around.js";
if (fs.existsSync(WEB)) {
  const web = fs.readFileSync(WEB, "utf8");
  ok("the web calls NexaAndroid.openAppSettings()",
    /NexaAndroid[\s\S]{0,120}openAppSettings/.test(web));
  ok("the web treats a native shell as a permanent block",
    /permanentlyDenied\s*\|\|\s*isNativeShell\(\)/.test(web));
} else {
  console.log("  (web repo not present - skipped)");
}

// ── 7. nothing else regressed ──────────────────────────────────────────────
section("7. The existing native surface still compiles cleanly");
const opens = (MAIN.match(/\{/g) || []).length;
const closes = (MAIN.match(/\}/g) || []).length;
ok("braces balance", opens === closes, opens + " open vs " + closes + " close");
ok("the camera/mic prompt handler is still there",
  /public void onPermissionRequest\(final PermissionRequest request\)/.test(MAIN));
ok("the app version is still exposed",
  /getAppVersion\(\)/.test(MAIN));

console.log(
  "\n" + (fail ? "\u2717 FAILED \u2014 " : "\u2713 PASSED \u2014 ") + pass + " passed, " + fail + " failed"
);
process.exit(fail ? 1 : 0);
