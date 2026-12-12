#!/usr/bin/env node
/**
 * Native launch-splash invariants (nexa-andriod).
 *
 * The APK used to show a flat grey window until the WebView painted. The fix is
 * a native splash that mirrors the web splash, so the two stages are one
 * continuous screen. That only works while a handful of numbers and orderings
 * stay in sync across two repositories, and none of them fail loudly when they
 * drift — they just make the launch look slightly wrong.
 *
 * Run: node tests/native-splash.test.js
 */
const fs = require("fs");
const path = require("path");

const ROOT = path.resolve(__dirname, "..");
const RES = path.join(ROOT, "app/src/main/res");
const MAIN = fs.readFileSync(
  path.join(ROOT, "app/src/main/java/com/nexa/messenger/MainActivity.java"),
  "utf8"
);
const DASHBOARD = fs.readFileSync(
  "/workspace/project/Nexa/dashboard.html",
  "utf8"
);
const APP_JS = fs.readFileSync(
  "/workspace/project/Nexa/app-main.js",
  "utf8"
);

const read = (p) => fs.readFileSync(path.join(ROOT, p), "utf8");

let passed = 0;
const failures = [];
function t(name, fn) {
  try {
    fn();
    passed++;
    console.log("  \u2713 " + name);
  } catch (e) {
    failures.push(name + " \u2014 " + e.message);
    console.log("  \u2717 " + name + "\n      " + e.message);
  }
}
function ok(cond, msg) {
  if (!cond) throw new Error(msg);
}
function eq(actual, expected, msg) {
  if (actual !== expected) throw new Error(`${msg} (got ${actual}, want ${expected})`);
}

console.log("\nnative launch splash\n");

/* ── The splash exists and is wired up ─────────────────────────────────────── */

t("the splash layout exists with the expected root id", () => {
  const xml = read("app/src/main/res/layout/activity_splash.xml");
  ok(xml.includes('android:id="@+id/nativeSplash"'), "root must carry @+id/nativeSplash");
});

t("activity_main includes the splash over the WebView", () => {
  const xml = read("app/src/main/res/layout/activity_main.xml");
  ok(xml.includes('layout="@layout/activity_splash"'), "splash layout must be included");
  const webView = xml.indexOf('android:id="@+id/webView"');
  const splash = xml.indexOf('layout="@layout/activity_splash"');
  ok(webView !== -1 && splash !== -1, "both children must be present");
  ok(splash > webView, "splash must be declared AFTER the WebView so it draws on top");
});

t("the WebView starts invisible", () => {
  const xml = read("app/src/main/res/layout/activity_main.xml");
  const block = xml.slice(xml.indexOf('android:id="@+id/webView"'));
  const end = block.indexOf("/>");
  ok(
    block.slice(0, end).includes('android:visibility="invisible"'),
    "WebView must start invisible or the bare window background shows through"
  );
});

/* ── The hand-off ──────────────────────────────────────────────────────────── */

t("onPageStarted does NOT reveal the WebView", () => {
  const start = MAIN.indexOf("public void onPageStarted");
  ok(start !== -1, "onPageStarted missing");
  const body = MAIN.slice(start, MAIN.indexOf("onPageCommitVisible"));
  ok(
    !/webView\.setVisibility\(View\.VISIBLE\)/.test(body),
    "onPageStarted fires before any pixels exist — revealing there is the grey band"
  );
});

t("onPageCommitVisible dismisses the splash", () => {
  const i = MAIN.indexOf("public void onPageCommitVisible");
  ok(i !== -1, "onPageCommitVisible missing");
  ok(
    MAIN.slice(i, i + 400).includes("hideNativeSplash()"),
    "the hand-off must happen when the page has painted"
  );
});

t("onPageFinished also dismisses (cache-served loads)", () => {
  const i = MAIN.indexOf("public void onPageFinished");
  ok(i !== -1, "onPageFinished missing");
  ok(
    MAIN.slice(i, i + 500).includes("hideNativeSplash()"),
    "onPageCommitVisible is skipped for some cache-only loads"
  );
});

t("hideNativeSplash is idempotent", () => {
  const i = MAIN.indexOf("private void hideNativeSplash()");
  ok(i !== -1, "method missing");
  const body = MAIN.slice(i, i + 700);
  ok(/if \(splashDismissed\) return;/.test(body), "must early-return once dismissed");
  ok(/splashDismissed = true;/.test(body), "must set the flag");
});

t("hideNativeSplash reveals the WebView and fades the splash", () => {
  const i = MAIN.indexOf("private void hideNativeSplash()");
  const body = MAIN.slice(i, i + 900);
  ok(/webView\.setVisibility\(View\.VISIBLE\)/.test(body), "must reveal the WebView");
  ok(/alpha\(0f\)/.test(body), "must fade the splash out");
  ok(/setVisibility\(View\.GONE\)/.test(body), "must remove the splash at the end");
});

t("the error path clears the splash", () => {
  const i = MAIN.indexOf("public void onReceivedError");
  ok(i !== -1, "onReceivedError missing");
  ok(
    MAIN.slice(i, i + 500).includes("hideNativeSplash()"),
    "a failed load would otherwise leave the logo up forever, hiding Retry"
  );
});

t("the retry path re-arms the splash", () => {
  const i = MAIN.indexOf("btnRetry.setOnClickListener");
  ok(i !== -1, "retry listener missing");
  const body = MAIN.slice(i, i + 600);
  ok(/splashDismissed = false/.test(body), "must re-arm the dismissed flag");
  ok(/setVisibility\(View\.VISIBLE\)/.test(body), "must show the splash again");
});

t("a restored WebView dismisses the splash immediately", () => {
  const i = MAIN.indexOf("webView.restoreState(savedInstanceState)");
  ok(i !== -1, "restoreState missing");
  ok(
    MAIN.slice(i, i + 400).includes("hideNativeSplash()"),
    "a restored WebView never re-fires onPageCommitVisible"
  );
});

t("the progress bar stays hidden behind the splash", () => {
  const i = MAIN.indexOf("public void onProgressChanged");
  ok(i !== -1, "onProgressChanged missing");
  ok(
    MAIN.slice(i, i + 400).includes("splashDismissed &&"),
    "a loading line drawn across the logo reads as a glitch"
  );
});

/* ── Theme handling ────────────────────────────────────────────────────────── */

t("the splash is recoloured for the stored theme", () => {
  ok(/applyThemeToNativeSplash/.test(MAIN), "helper missing");
  const i = MAIN.indexOf("private void applyThemeToNativeSplash");
  const body = MAIN.slice(i, i + 500);
  ok(/nexa_splash_bg_dark/.test(body) && /nexa_splash_bg_light/.test(body),
     "must switch between the dark and light washes");
});

t("updateNativeTheme repaints the splash too", () => {
  const i = MAIN.indexOf("private void updateNativeTheme");
  ok(i !== -1, "updateNativeTheme missing");
  ok(
    MAIN.slice(i, i + 900).includes("applyThemeToNativeSplash(dark)"),
    "a theme switch must not leave the splash on the old wash"
  );
});

t("the window background is a branded drawable, not a flat colour", () => {
  const xml = read("app/src/main/res/values/themes.xml");
  ok(
    !/android:windowBackground">@color\/window_background/.test(xml),
    "a flat colour is the grey band this whole change removes"
  );
  ok(/android:windowBackground">@drawable\/nexa_window_bg/.test(xml),
     "must point at the branded layer-list");
});

t("the window background is night-aware via drawable-night", () => {
  // A values-v31 theme outranks values-night, so the drawable itself has to
  // carry the night variant or dark-mode Android 12+ users get the light wash.
  ok(fs.existsSync(path.join(RES, "drawable/nexa_window_bg.xml")), "light variant missing");
  ok(fs.existsSync(path.join(RES, "drawable-night/nexa_window_bg.xml")), "dark variant missing");
  const dark = read("app/src/main/res/drawable-night/nexa_window_bg.xml");
  ok(dark.includes("nexa_splash_bg_dark"), "night variant must use the dark wash");
});

t("Android 12+ system splash uses our own mark", () => {
  const xml = read("app/src/main/res/values-v31/themes.xml");
  ok(/windowSplashScreenBackground/.test(xml), "system splash background not set");
  ok(/windowSplashScreenAnimatedIcon/.test(xml), "system splash icon not set");
  ok(!/postSplashScreenTheme/.test(xml),
     "postSplashScreenTheme is androidx core-splashscreen, not a platform attribute");
});

/* ── Metrics must match the web splash ─────────────────────────────────────── */

/** Pull a numeric `prop: Npx` for a selector out of the web splash's phone block. */
function webMetric(selector, prop) {
  const block = DASHBOARD.slice(DASHBOARD.indexOf("@media (max-width: 480px)"));
  const scoped = block.slice(block.indexOf(selector));
  const line = scoped.slice(0, scoped.indexOf("}"));
  const m = line.match(new RegExp(prop + ":\\s*([\\d.]+)px"));
  return m ? parseFloat(m[1]) : null;
}

t("the splash logo matches the web splash's phone size", () => {
  const webLogo = webMetric(".nexa-splash-logo", "width");
  ok(webLogo !== null, "could not read the web logo width");
  const xml = read("app/src/main/res/drawable/nexa_splash_logo.xml");
  const m = xml.match(/android:width="([\d.]+)dp"/);
  ok(m, "vector has no intrinsic width");
  eq(parseFloat(m[1]), webLogo, "logo width");
});

t("the logo box matches the web orb (its padding positions the column)", () => {
  const webOrb = webMetric(".nexa-splash-orb", "width");
  ok(webOrb !== null, "could not read the web orb width");
  const xml = read("app/src/main/res/layout/activity_splash.xml");
  const m = xml.match(/android:layout_width="([\d.]+)dp"\s*\n\s*android:layout_height="([\d.]+)dp">/);
  ok(m, "no fixed-size box found in the splash layout");
  eq(parseFloat(m[1]), webOrb, "orb stand-in width");
  eq(parseFloat(m[2]), webOrb, "orb stand-in height");
});

t("the wordmark and tagline sizes match the web splash", () => {
  const xml = read("app/src/main/res/layout/activity_splash.xml");
  const nameM = xml.match(/android:textSize="([\d.]+)sp"[\s\S]{0,140}?sans-serif-black/);
  ok(nameM, "wordmark textSize not found");
  eq(parseFloat(nameM[1]), webMetric(".nexa-splash-name", "font-size"), "wordmark size");

  const tagM = xml.match(/android:textSize="([\d.]+)sp"[\s\S]{0,180}?sans-serif-medium/);
  ok(tagM, "tagline textSize not found");
  eq(parseFloat(tagM[1]), webMetric(".nexa-splash-tag", "font-size"), "tagline size");
});

t("the column spacing matches the web splash's 20px gap", () => {
  const xml = read("app/src/main/res/layout/activity_splash.xml");
  const gaps = [...xml.matchAll(/android:layout_marginTop="([\d.]+)dp"/g)].map((m) => parseFloat(m[1]));
  ok(gaps.length >= 3, "expected a margin between each row of the column");
  ok(gaps.every((g) => g === 20), `every gap must be 20dp, got ${gaps.join(", ")}`);
});

t("the splash is centred in the same box as the web page", () => {
  const xml = read("app/src/main/res/layout/activity_splash.xml");
  ok(/android:fitsSystemWindows="true"/.test(xml),
     "without it the native column centres ~12dp higher than the web one");
  ok(/android:gravity="center"/.test(xml), "column must be centred");
});

/* ── The equaliser ─────────────────────────────────────────────────────────── */

t("the equaliser bars have ids so they can be animated", () => {
  const xml = read("app/src/main/res/layout/activity_splash.xml");
  for (let i = 1; i <= 5; i++) {
    ok(xml.includes(`@+id/splashBar${i}`), `bar ${i} has no id`);
  }
});

t("the equaliser animates scaleY like the web keyframes", () => {
  const i = MAIN.indexOf("private void startSplashEqualiser");
  ok(i !== -1, "startSplashEqualiser missing");
  const body = MAIN.slice(i, i + 900);
  ok(/"scaleY"/.test(body), "must animate scaleY (the bars are full height otherwise)");
  ok(/0\.26f, 1f, 0\.26f/.test(body), "must match the web keyframes' 0.26 -> 1 -> 0.26");
  ok(/setPivotY/.test(body), "must pivot at the bottom or the bars grow upward from the middle");
});

t("the equaliser is staggered and repeating", () => {
  const i = MAIN.indexOf("private void startSplashEqualiser");
  const body = MAIN.slice(i, i + 900);
  ok(/setRepeatCount\(ObjectAnimator\.INFINITE\)/.test(body), "must loop while the splash is up");
  ok(/setStartDelay\(i \* 120/.test(body), "must stagger the bars like the web's 120ms delays");
});

t("the equaliser starts after layout, not in onCreate", () => {
  // The bars have zero height before the first layout pass, so setPivotY would
  // read 0 and the whole row would collapse.
  ok(/nativeSplash\.post\(this::startSplashEqualiser\)/.test(MAIN),
     "must post so the pivot is read after a layout pass");
});

t("the equaliser is cancelled when the splash is dismissed", () => {
  const i = MAIN.indexOf("private void hideNativeSplash()");
  const body = MAIN.slice(i, i + 900);
  ok(/stopSplashEqualiser\(\)/.test(body), "an infinite animation must not outlive the splash");
  const s = MAIN.indexOf("private void stopSplashEqualiser");
  ok(s !== -1, "stopSplashEqualiser missing");
  ok(/cancel\(\)/.test(MAIN.slice(s, s + 300)), "must cancel the animators");
  ok(/splashBarAnimators\.clear\(\)/.test(MAIN.slice(s, s + 300)), "must drop the references");
});

/* ── Version invariant ─────────────────────────────────────────────────────── */

t("the APK version matches the web's latest-version constant", () => {
  const gradle = read("app/build.gradle");
  const apk = gradle.match(/versionName\s+"([\d.]+)"/);
  ok(apk, "versionName missing");
  const web = APP_JS.match(/NEXA_LATEST_APP_VERSION\s*=\s*'([\d.]+)'/);
  ok(web, "NEXA_LATEST_APP_VERSION missing from app-main.js");
  eq(apk[1], web[1],
     "APK versionName and NEXA_LATEST_APP_VERSION must move together, or the " +
     "update prompt never clears (or never fires)");
});

console.log(
  `\n${failures.length === 0 ? "\u2713 PASSED" : "\u2717 FAILED"} \u2014 ` +
  `${passed} passed, ${failures.length} failed\n`
);
process.exit(failures.length === 0 ? 0 : 1);
