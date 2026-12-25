package com.nexa.messenger;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.SharedPreferences;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.view.View;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.core.content.ContextCompat;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import android.app.KeyguardManager;
import java.util.concurrent.Executor;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.GeolocationPermissions;
import android.webkit.PermissionRequest;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.JavascriptInterface;
import android.animation.ObjectAnimator;
import android.graphics.drawable.ColorDrawable;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Toast;

import com.google.firebase.FirebaseApp;
import com.google.firebase.messaging.FirebaseMessaging;

import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends AppCompatActivity {

    public static final String APP_URL = "https://nexa-qydr.onrender.com";
    /** Host whose App Links are verified (see AndroidManifest + assetlinks.json). */
    public static final String APP_HOST = "nexa-qydr.onrender.com";
    /** True while this activity is visible; the FCM service reads it to avoid double-displaying. */
    public static boolean isForeground = false;
    private static final String BACKEND_URL = "https://nexa-backend-e6pq.onrender.com";
    private static final String PREFS = "nexa_prefs";
    private static final String KEY_UID = "uid";
    private static final String KEY_FCM_TOKEN = "fcm_token";
    private static final String KEY_ID_TOKEN = "id_token";
    private static final int PERMISSION_REQUEST_CODE = 1001;
    // Direct download of the latest signed build. Same keystore every build, so
    // a new version installs OVER the old one - the user never uninstalls.
    private static final String LATEST_APK_URL =
            "https://github.com/SFWebSolution/nexa-andriod/releases/download/latest/Nexa-Messenger.apk";
    private static final int INSTALL_PERMISSION_REQUEST_CODE = 1003;
    private static final int FILE_CHOOSER_REQUEST_CODE = 1002;
    private static final int LOCATION_PERMISSION_REQUEST_CODE = 1004;

    // A geolocation prompt that arrived before the runtime grant resolved.
    // Chromium waits for callback.invoke, so it has to be held and answered.
    private String pendingGeoOrigin;
    private GeolocationPermissions.Callback pendingGeoCallback;
    // Set once the user denies location, so a retry does not re-raise the OS
    // dialog on every single attempt.
    private boolean locationPromptDenied = false;

    private WebView webView;
    private ProgressBar progressBar;
    private LinearLayout layoutOffline;
    private Button btnRetry;
    private View nativeSplash;
    /** Set once the WebView has painted its first frame, so the splash is only
     *  ever dismissed once per Activity (onPageCommitVisible can fire again on
     *  in-app navigation and must not re-run the fade). */
    private boolean splashDismissed = false;
    private final java.util.List<ObjectAnimator> splashBarAnimators = new java.util.ArrayList<>();
    /** Guards centreSplashOrbOnWindow() — it measures, so re-running would
     *  compound the offset. Reset whenever the splash is re-armed. */
    private boolean splashOrbCentred = false;
    /** Stage 2 of the splash (the text block fading up under the mark). Held so
     *  a re-arm can cancel a pending reveal, and so it only runs once. */
    private final android.os.Handler splashHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private boolean splashTextRevealed = false;
    private static final long SPLASH_MARK_DWELL_MS = 550L;
    /** Bounded retries while the splash has no layout yet. */
    private int splashCentreAttempts = 0;

    private ValueCallback<Uri[]> filePathCallback;
    private PermissionRequest pendingPermissionRequest;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        initViews();
        handleNotificationIntent(getIntent());
        // Remember any invite link that launched us so the initial load goes
        // straight to it instead of the plain app URL (setupWebView() runs
        // after this and would otherwise win).
        String deepLinkUrl = deepLinkTarget(getIntent());
        // Paint the window background in the LAST-KNOWN theme before the page
        // loads, so a returning dark-theme user sees no light flash (and light
        // stays light). Overridden by setTheme once the page has loaded.
        updateNativeTheme(getSharedPreferences(PREFS, MODE_PRIVATE).getString("theme", "light"));
        setupWebView();
        setupBackNavigation();
        checkAndRequestAppPermissions();
        initFirebase();

        // Load the Nexa Messenger App (or the invite link that launched us).
        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState);
            // A restored WebView already holds a painted page, so it will not
            // fire onPageCommitVisible again — dismiss the splash straight away
            // rather than stranding the user on the logo.
            hideNativeSplash();
        } else {
            webView.loadUrl(deepLinkUrl != null ? deepLinkUrl : APP_URL);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        isForeground = true;
        NexaMessagingService.ensureChannels(this);
        // The user is looking at the app, so the home-screen unread badge and
        // its notifications are done. Without this the count would keep
        // climbing and never clear.
        NexaMessagingService.clearBadge(this);
    }

    @Override
    protected void onPause() {
        // The app is still visible unless onStop follows. FCM gives us a very
        // short window before it would fall back to a system notification, so
        // the call notification is posted here while we are still "foreground"
        // (see NexaMessagingService.onMessageReceived).
        isForeground = false;
        super.onPause();
    }

    private void initViews() {
        nativeSplash = findViewById(R.id.nativeSplash);
        webView = findViewById(R.id.webView);
        progressBar = findViewById(R.id.progressBar);
        layoutOffline = findViewById(R.id.layoutOffline);
        btnRetry = findViewById(R.id.btnRetry);

        btnRetry.setOnClickListener(v -> {
            layoutOffline.setVisibility(View.GONE);
            // Re-arm the splash so the retry has the same first-paint hand-off
            // as a cold start instead of showing a blank window.
            if (nativeSplash != null) {
                nativeSplash.setAlpha(1f);
                nativeSplash.setVisibility(View.VISIBLE);
            }
            splashDismissed = false;
            splashOrbCentred = false;
            splashCentreAttempts = 0;
            rearmSplashText();
            webView.setVisibility(View.INVISIBLE);
            webView.reload();
            centreSplashOrbOnWindow();
            scheduleSplashTextReveal();
        });

        centreSplashOrbOnWindow();
        scheduleSplashTextReveal();
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void setupWebView() {
        // Enable smooth scrolling and disable accidental overscroll refresh
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.setVerticalScrollBarEnabled(false);
        webView.setHorizontalScrollBarEnabled(false);
        // Keep the WebView on the hardware layer for crisp, low-latency painting.
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);
        // Render at the site's real scale regardless of the user's system font
        // size. Without this Android can scale text up, so the app never quite
        // matches the browser site (and layout/spacing drifts). Pin it to 100%.
        settings.setTextZoom(100);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        /* Geolocation is OFF by default in a WebView, and a disabled provider
           fails navigator.geolocation IMMEDIATELY with PERMISSION_DENIED -
           there is no OS prompt at all. That is why "Around You" never asked
           for location inside the app while the browser asked normally.
           Enabling the provider is only half of it: the WebChromeClient also
           has to answer onGeolocationPermissionsShowPrompt (see below). */
        settings.setGeolocationEnabled(true);
        try {
            settings.setGeolocationDatabasePath(getFilesDir().getPath());
        } catch (Throwable ignored) {}

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
            CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true);
        }

        // Custom User Agent identifying native app
        String defaultUA = settings.getUserAgentString();
        // Report the REAL installed version so the web layer can tell whether
        // this device is actually behind before prompting for an update.
        settings.setUserAgentString(defaultUA + " NexaMobileNative/" + BuildConfig.VERSION_NAME);

        // Let the web app tell us its theme so the native window background
        // always matches (prevents the dark->light flash on the first frame).
        webView.addJavascriptInterface(new NexaAndroidBridge(), "NexaAndroid");
        // Do NOT set a fixed colour here. updateNativeTheme() already painted
        // the LAST-KNOWN theme before this method runs, and a hardcoded light
        // value here overwrote it — that is what made a dark-theme device flash
        // light on every cold start. Re-apply the stored theme instead.
        applyStoredThemeToWebView();

        // Never let Chromium auto-darken our light theme.
        try {
            if (Build.VERSION.SDK_INT >= 33) settings.setAlgorithmicDarkeningAllowed(false);
            else if (Build.VERSION.SDK_INT >= 29) settings.setForceDark(WebSettings.FORCE_DARK_OFF);
        } catch (Throwable ignored) {}

        webView.setWebViewClient(new NexaWebViewClient());
        webView.setWebChromeClient(new NexaWebChromeClient());

        // File Download Handler
        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition, String mimetype, long contentLength) {
                String fileName = URLUtil.guessFileName(url, contentDisposition, mimetype);
                // Shared helper: same DownloadManager job the media viewer uses.
                if (!enqueueDownload(url, fileName)) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    } catch (Exception ignored) {}
                }
            }
        });
    }

    private void setupBackNavigation() {
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack();
                } else {
                    finish();
                }
            }
        });
    }

    /** True when the OS has already granted a usable location permission. */
    private boolean hasLocationPermission() {
        return ContextCompat.checkSelfPermission(this,
                Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || ContextCompat.checkSelfPermission(this,
                Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void checkAndRequestAppPermissions() {
        List<String> permissionsNeeded = new ArrayList<>();
        
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            permissionsNeeded.add(Manifest.permission.CAMERA);
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permissionsNeeded.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                permissionsNeeded.add(Manifest.permission.POST_NOTIFICATIONS);
            }
        }
        // API 23-28 write saved clips through the legacy FileOutputStream path,
        // which needs this granted at runtime. The manifest caps it at maxSdk 28,
        // so Q+ never asks and uses MediaStore instead.
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                permissionsNeeded.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
            }
        }

        if (!permissionsNeeded.isEmpty()) {
            ActivityCompat.requestPermissions(this, permissionsNeeded.toArray(new String[0]), PERMISSION_REQUEST_CODE);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);

        if (requestCode == LOCATION_PERMISSION_REQUEST_CODE) {
            /* ANY grant is enough. Android 12+ offers "approximate location",
               which denies FINE and grants COARSE - and approximate is exactly
               what this feature needs (it only publishes a ~1km cell). Checking
               grantResults[0] alone read that as a denial. */
            boolean granted = false;
            for (int result : grantResults) {
                if (result == PackageManager.PERMISSION_GRANTED) { granted = true; break; }
            }
            locationPromptDenied = !granted;
            if (pendingGeoCallback != null) {
                // Always answer - a callback left hanging keeps Chromium's
                // provider waiting and the page's request never settles.
                pendingGeoCallback.invoke(pendingGeoOrigin, granted, false);
                pendingGeoCallback = null;
                pendingGeoOrigin = null;
            }
            return;
        }

        if (requestCode == PERMISSION_REQUEST_CODE) {
            if (pendingPermissionRequest != null) {
                pendingPermissionRequest.grant(pendingPermissionRequest.getResources());
                pendingPermissionRequest = null;
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == FILE_CHOOSER_REQUEST_CODE) {
            if (filePathCallback != null) {
                Uri[] results = null;
                if (resultCode == Activity.RESULT_OK && data != null) {
                    if (data.getData() != null) {
                        results = new Uri[]{data.getData()};
                    } else if (data.getClipData() != null) {
                        int count = data.getClipData().getItemCount();
                        results = new Uri[count];
                        for (int i = 0; i < count; i++) {
                            results[i] = data.getClipData().getItemAt(i).getUri();
                        }
                    }
                }
                filePathCallback.onReceiveValue(results);
                filePathCallback = null;
            }
        }
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        webView.saveState(outState);
    }

    // Custom WebChromeClient for Permissions, File Chooser, Progress
    private class NexaWebChromeClient extends WebChromeClient {
        @Override
        public void onProgressChanged(WebView view, int newProgress) {
            // Stay hidden behind the splash: a loading line across the logo
            // looks like a glitch. It only starts reporting once the page has
            // painted and the splash has handed over.
            if (splashDismissed && newProgress < 100) {
                progressBar.setVisibility(View.VISIBLE);
                progressBar.setProgress(newProgress);
            } else {
                progressBar.setVisibility(View.GONE);
            }
        }

        @Override
        public void onPermissionRequest(final PermissionRequest request) {
            runOnUiThread(() -> {
                pendingPermissionRequest = request;
                request.grant(request.getResources());
            });
        }

        /**
         * Chromium asks here before it will hand a position to the page.
         *
         * Without an override the default implementation calls callback.invoke
         * with (origin, false, false), i.e. "denied, don't remember" - so
         * navigator.geolocation failed instantly with no prompt ever shown. The
         * runtime grant has to be checked first because a WebView will not show
         * the OS dialog on its own.
         */
        @Override
        public void onGeolocationPermissionsShowPrompt(final String origin,
                                                       final GeolocationPermissions.Callback callback) {
            runOnUiThread(() -> {
                if (hasLocationPermission()) {
                    callback.invoke(origin, true, false);
                    return;
                }
                if (locationPromptDenied) {
                    // The user already said no this session. Answer immediately
                    // instead of re-prompting on every retry, so the web layer
                    // can show its own "blocked" state.
                    callback.invoke(origin, false, false);
                    return;
                }
                // Hold the request until the OS dialog resolves. A WebView will
                // not raise that dialog itself, so ask here.
                pendingGeoOrigin = origin;
                pendingGeoCallback = callback;
                ActivityCompat.requestPermissions(MainActivity.this,
                        new String[]{
                                Manifest.permission.ACCESS_FINE_LOCATION,
                                Manifest.permission.ACCESS_COARSE_LOCATION
                        }, LOCATION_PERMISSION_REQUEST_CODE);
            });
        }

        @Override
        public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> filePathCallback, FileChooserParams fileChooserParams) {
            if (MainActivity.this.filePathCallback != null) {
                MainActivity.this.filePathCallback.onReceiveValue(null);
            }
            MainActivity.this.filePathCallback = filePathCallback;

            Intent intent = fileChooserParams.createIntent();
            try {
                startActivityForResult(intent, FILE_CHOOSER_REQUEST_CODE);
            } catch (ActivityNotFoundException e) {
                MainActivity.this.filePathCallback = null;
                Toast.makeText(MainActivity.this, "Cannot open file chooser", Toast.LENGTH_SHORT).show();
                return false;
            }
            return true;
        }
    }

    // Custom WebViewClient for Navigation & Error Handling
    private class NexaWebViewClient extends WebViewClient {
        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            super.onPageStarted(view, url, favicon);
            layoutOffline.setVisibility(View.GONE);
            // Deliberately does NOT show the WebView. onPageStarted fires before
            // any pixels exist, so revealing here exposed the bare window
            // background — the grey band. The WebView is revealed in
            // onPageCommitVisible, when there is a frame to show.
        }

        /**
         * The page has painted its first frame. This is the earliest moment the
         * WebView has real pixels, so it is where the native splash hands over.
         * onPageStarted is too early and onPageFinished too late (the page is
         * fully loaded but the user would stare at the splash the whole time).
         */
        @Override
        public void onPageCommitVisible(WebView view, String url) {
            super.onPageCommitVisible(view, url);
            hideNativeSplash();
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            super.onPageFinished(view, url);
            progressBar.setVisibility(View.GONE);
            // Fallback: onPageCommitVisible needs API 23+ and is skipped when a
            // load is served entirely from cache in some Chromium builds. If the
            // page is finished, it has certainly painted.
            hideNativeSplash();
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            String url = request.getUrl().toString();
            
            // A nexa:// URL fired from inside the page (invite hand-off) means
            // "go to this Nexa page" — load the https form in place instead of
            // bouncing out to the system chooser.
            if (url.startsWith("nexa://")) {
                webView.loadUrl(url.replaceFirst("^nexa://", "https://"));
                return true;
            }

            // intent:// only exists to launch this app; we're already here.
            if (url.startsWith("intent://")) {
                return true;
            }

            // Keep app within Nexa domain
            if (url.startsWith(APP_URL) || url.contains("onrender.com")) {
                return false;
            }

            // Handle external schemes (tel:, mailto:, sms:, whatsapp:)
            if (url.startsWith("tel:") || url.startsWith("mailto:") || url.startsWith("sms:") || url.startsWith("whatsapp:")) {
                try {
                    Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                    startActivity(intent);
                    return true;
                } catch (Exception ignored) {}
            }

            // Media/files from Cloudinary and friends: download them IN the app
            // rather than handing the user off to a browser. Only actual
            // assets qualify — a plain web page (a shared link) must still open
            // in the browser, so the check is an extension allowlist, not "any
            // external URL".
            if (looksLikeDownloadable(url) && enqueueDownload(url, null)) {
                return true;
            }
            try {
                Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                startActivity(intent);
            } catch (Exception ignored) {}
            return true;
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            if (request.isForMainFrame()) {
                // Clear the splash first: otherwise a failed load leaves the
                // logo on screen forever and the Retry button is unreachable
                // underneath it.
                hideNativeSplash();
                webView.setVisibility(View.GONE);
                layoutOffline.setVisibility(View.VISIBLE);
            }
        }
    }

    // JS -> native: keep the window/status/nav bars in sync with the web theme.
    public class NexaAndroidBridge {
        @JavascriptInterface
        public void setTheme(String theme) {
            updateNativeTheme(theme);
        }

        /**
         * Once the user denies location, Android will not show the dialog again
         * from code - the app has to send them to its own settings page. The
         * web layer cannot do that itself, so it calls this.
         */
        @JavascriptInterface
        public void openAppSettings() {
            runOnUiThread(() -> {
                try {
                    Intent intent = new Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + getPackageName()));
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(intent);
                } catch (Throwable ignored) {}
            });
        }

        /** Whether the OS currently allows this app to read the position. */
        @JavascriptInterface
        public boolean hasLocationPermissionNow() {
            return hasLocationPermission();
        }

        // The installed app version. The web layer calls this to gate the update
        // prompt on the device's real build, so an up-to-date device is never
        // prompted again (and never sees a duplicate prompt).
        @JavascriptInterface
        public String getAppVersion() {
            return BuildConfig.VERSION_NAME;
        }

        // Biometric app-lock support. WebView does NOT implement WebAuthn, so
        // the web layer's platform-authenticator path can never work inside
        // the APK - the fingerprint prompt has to come from native code.
        // canUseBiometrics() is async, so it reports back through a JS callback.
        @JavascriptInterface
        public void canUseBiometrics() {
            runOnUiThread(() -> {
                boolean ok = false;
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        KeyguardManager kg = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
                        ok = kg != null && kg.isDeviceSecure()
                                && getPackageManager().hasSystemFeature(PackageManager.FEATURE_FINGERPRINT);
                    }
                } catch (Throwable ignored) {}
                final boolean result = ok;
                webView.post(() -> webView.evaluateJavascript(
                        "window.__nexaBioCapability && window.__nexaBioCapability(" + result + ")", null));
            });
        }

        // Show the OS biometric prompt. Resolves true/false into the same
        // callback channel; the web layer treats a false as "use the PIN".
        @JavascriptInterface
        public void verifyBiometric() {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                    resolveBiometric(false);
                    return;
                }
                try {
                    Executor executor = ContextCompat.getMainExecutor(MainActivity.this);
                    BiometricPrompt prompt = new BiometricPrompt(MainActivity.this,
                            executor, new BiometricPrompt.AuthenticationCallback() {
                        @Override
                        public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult r) {
                            resolveBiometric(true);
                        }
                        @Override
                        public void onAuthenticationError(int code, CharSequence msg) {
                            resolveBiometric(false);
                        }
                        @Override
                        public void onAuthenticationFailed() {
                            // Leave the prompt up: one bad scan is not a failure.
                        }
                    });
                    BiometricPrompt.PromptInfo info = new BiometricPrompt.PromptInfo.Builder()
                            .setTitle("Unlock Nexa")
                            .setSubtitle("Confirm your fingerprint or Face")
                            .setNegativeButtonText("Use PIN")
                            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK)
                            .build();
                    prompt.authenticate(info);
                } catch (Throwable t) {
                    android.util.Log.w("NexaBio", "prompt failed: " + t.getMessage());
                    resolveBiometric(false);
                }
            });
        }

        private void resolveBiometric(boolean ok) {
            webView.post(() -> webView.evaluateJavascript(
                    "window.__nexaBioResult && window.__nexaBioResult(" + ok + ")", null));
        }

        // The web app reports the signed-in uid so we can tie the FCM token to it.
        @JavascriptInterface
        public void setUser(String uid, String name) {
            if (uid == null || uid.trim().isEmpty()) return;
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_UID, uid).apply();
            registerFcmToken();
        }

        // The web app hands us a Firebase ID token so /api/save-token can prove
        // this device is registering for the account it claims. Without it the
        // registration was unauthenticated, which let anyone attach their own
        // device to a victim's account and receive that person's pushes.
        @JavascriptInterface
        public void setIdToken(String token) {
            if (token == null || token.trim().isEmpty()) return;
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_ID_TOKEN, token).apply();
            registerFcmToken();
        }

        // Hand the pending notification deep link to the web app exactly once.
        // Returns "" (empty string) when there is nothing to open, which is
        // unambiguous across the JS bridge.
        @JavascriptInterface
        public String getPendingOpenUid() {
            String uid = consumePendingOpenUid();
            return uid == null ? "" : uid;
        }

        // Local badge self-test. Posts a real notification with a count WITHOUT
        // waiting for an FCM push, so "is my launcher showing badges?" can be
        // answered from Settings instead of guessing. Returns a human-readable
        // report the web layer shows in a toast.
        private boolean isVivo() {
            String b = android.os.Build.BRAND == null ? "" : android.os.Build.BRAND.toLowerCase();
            String m = android.os.Build.MANUFACTURER == null ? "" : android.os.Build.MANUFACTURER.toLowerCase();
            return b.contains("vivo") || m.contains("vivo") || b.contains("iqoo") || m.contains("iqoo");
        }

        @JavascriptInterface
        public String testBadge() {
            try {
                android.app.NotificationManager nm =
                        (android.app.NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                NexaMessagingService.ensureChannels(MainActivity.this);
                // Channels only exist on API 26+; below that there is no channel
                // to inspect and badging is purely launcher-driven.
                boolean badgeOk = true;
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    android.app.NotificationChannel ch =
                            nm.getNotificationChannel(NexaMessagingService.DEFAULT_CHANNEL_ID);
                    badgeOk = ch != null && ch.canShowBadge();
                }
                // NotificationManager.areNotificationsEnabled() is API 24+ and
                // minSdk is 23, so go through the compat helper.
                boolean notifOn =
                        androidx.core.app.NotificationManagerCompat.from(MainActivity.this)
                                .areNotificationsEnabled();

                android.app.Notification n =
                        new androidx.core.app.NotificationCompat.Builder(
                                MainActivity.this, NexaMessagingService.DEFAULT_CHANNEL_ID)
                                .setSmallIcon(R.drawable.ic_notification)
                                .setContentTitle("Nexa badge test")
                                .setContentText("If your launcher supports badges, a dot or number should appear on the Nexa icon.")
                                .setAutoCancel(true)
                                .setNumber(3)
                                .build();
                nm.notify(987654, n);
                // Exercise the Vivo/OriginOS provider too - that is the path
                // that actually draws a number on a Vivo launcher, so testing
                // only the notification would prove nothing there.
                NexaMessagingService.applyLauncherBadge(MainActivity.this, 3);
                boolean vivo = isVivo();
                String msg = (badgeOk ? "channel badge ON" : "channel badge OFF")
                        + ", notifications " + (notifOn ? "allowed" : "BLOCKED")
                        + (vivo ? ", Vivo badge sent" : ", not a Vivo device");
                android.util.Log.i("NexaFCM", "testBadge: " + msg);
                return msg;
            } catch (Throwable t) {
                return "badge test failed: " + t.getMessage();
            }
        }

        // In-app update: download the latest APK and hand it to the system
        // installer. Called from the web "Update now" button.
        @JavascriptInterface
        public void installUpdate() {
            runOnUiThread(() -> downloadAndInstallUpdate());
        }

        // Media save from the media viewer. The web layer cannot use a blob: URL
        // here (the WebView has no Blob store for DownloadManager to read, so
        // <a download> silently no-ops), so it hands us the https URL and we run
        // a real DownloadManager job. The user stays in the app; the file lands
        // in Downloads with a completion notification.
        @JavascriptInterface
        public void downloadFile(String url, String filename) {
            runOnUiThread(() -> enqueueDownload(url, filename));
        }

        /**
         * Saves bytes the WEB LAYER produced in memory - currently the
         * animated-watermark download, which is re-encoded on a canvas and
         * therefore exists only as a Blob. A blob: URL is useless to
         * DownloadManager (separate process, no Blob store), so the page hands
         * us base64 and we write the file ourselves.
         *
         * Runs off the UI thread: a 20 MB clip is ~27 MB of base64 and must not
         * block the WebView's JS bridge.
         */
        @JavascriptInterface
        public void saveBlobFile(String base64, String filename, String mimeType) {
            final String data = base64;
            final String name = filename;
            final String mime = mimeType;
            new Thread(() -> writeBlobFile(data, name, mime)).start();
        }
    }

    /**
     * Writes a base64 payload into the shared media collection. Mirrors
     * enqueueDownload's directory routing so a saved clip lands in the Gallery
     * exactly as a DownloadManager job would.
     *
     * MediaStore is used on Q+ because scoped storage forbids writing straight
     * into Movies/ without it; older releases fall back to the legacy path.
     */
    private void writeBlobFile(String base64, String filename, String mimeType) {
        if (base64 == null || base64.isEmpty()) return;
        String name = (filename == null || filename.trim().isEmpty())
                ? "nexa-video.mp4" : filename.trim();
        String mime = (mimeType == null || mimeType.trim().isEmpty())
                ? "video/mp4" : mimeType.trim();
        if (mime.startsWith("video/webm")) {
            // Gallery/MediaStore cannot thumbnail these; the web layer already
            // refuses to send one, so this is belt-and-braces.
            runOnUiThread(() -> Toast.makeText(MainActivity.this,
                    "This device cannot save WebM", Toast.LENGTH_SHORT).show());
            return;
        }

        byte[] bytes;
        try {
            bytes = android.util.Base64.decode(base64, android.util.Base64.DEFAULT);
        } catch (Exception e) {
            runOnUiThread(() -> Toast.makeText(MainActivity.this,
                    "Could not save the video", Toast.LENGTH_SHORT).show());
            return;
        }

        try {
            String dir = publicDirFor(name);
            Uri out;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                android.content.ContentValues cv = new android.content.ContentValues();
                cv.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name);
                cv.put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mime);
                cv.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, dir);
                cv.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1);
                android.content.ContentResolver cr = getContentResolver();
                out = cr.insert(android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
                if (out == null) throw new java.io.IOException("insert failed");
                try (java.io.OutputStream os = cr.openOutputStream(out)) {
                    if (os == null) throw new java.io.IOException("open failed");
                    os.write(bytes);
                    os.flush();
                }
                cv.clear();
                cv.put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0);
                cr.update(out, cv, null, null);
            } else {
                File target = new File(
                        Environment.getExternalStoragePublicDirectory(dir), name);
                File parent = target.getParentFile();
                if (parent != null && !parent.exists()) parent.mkdirs();
                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(target)) {
                    fos.write(bytes);
                    fos.flush();
                }
                android.media.MediaScannerConnection.scanFile(
                        this, new String[]{target.getAbsolutePath()},
                        new String[]{mime}, null);
            }
            runOnUiThread(() -> Toast.makeText(MainActivity.this,
                    "Saved " + name, Toast.LENGTH_SHORT).show());
        } catch (Exception e) {
            runOnUiThread(() -> Toast.makeText(MainActivity.this,
                    "Could not save the video", Toast.LENGTH_SHORT).show());
        }
    }

    /**
     * True when the URL points at a media/document asset rather than a page.
     * Cloudinary asset URLs keep their extension before any query string
     * (?v=123), so the query is stripped first. Used to decide between
     * downloading in-app and opening a link in the browser.
     */
    private boolean looksLikeDownloadable(String url) {
        if (url == null) return false;
        String path = url;
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        int hash = path.indexOf('#');
        if (hash >= 0) path = path.substring(0, hash);
        String lower = path.toLowerCase(java.util.Locale.US);
        String[] exts = {".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp", ".heic",
                ".mp4", ".webm", ".mov", ".m4v", ".mkv", ".3gp",
                ".mp3", ".m4a", ".aac", ".ogg", ".opus", ".wav", ".amr",
                ".pdf", ".zip", ".apk", ".doc", ".docx", ".xls", ".xlsx",
                ".ppt", ".pptx", ".txt", ".csv", ".vcf"};
        for (String ext : exts) {
            if (lower.endsWith(ext)) return true;
        }
        return false;
    }

    /**
     * The public directory a downloaded file belongs in, chosen from its
     * extension. Movies/Pictures/Music are MediaStore-indexed, so a gallery or
     * music app picks the file up automatically; anything else stays in
     * Downloads where a "where did my file go" search starts.
     */
    private String publicDirFor(String filename) {
        String lower = filename == null ? "" : filename.toLowerCase(java.util.Locale.US);
        if (lower.endsWith(".mp4") || lower.endsWith(".webm") || lower.endsWith(".mov")
                || lower.endsWith(".m4v") || lower.endsWith(".mkv") || lower.endsWith(".3gp")) {
            return Environment.DIRECTORY_MOVIES;
        }
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png")
                || lower.endsWith(".gif") || lower.endsWith(".webp") || lower.endsWith(".bmp")
                || lower.endsWith(".heic")) {
            return Environment.DIRECTORY_PICTURES;
        }
        if (lower.endsWith(".mp3") || lower.endsWith(".m4a") || lower.endsWith(".aac")
                || lower.endsWith(".ogg") || lower.endsWith(".opus") || lower.endsWith(".wav")
                || lower.endsWith(".amr")) {
            return Environment.DIRECTORY_MUSIC;
        }
        return Environment.DIRECTORY_DOWNLOADS;
    }

    /**
     * Enqueues a DownloadManager job for {@code url}. Returns true when the job
     * was accepted. Never throws: callers fall back to the browser on failure.
     */
    private boolean enqueueDownload(String url, String filename) {
        if (url == null || url.trim().isEmpty()) return false;
        // Only real network URLs — blob:/data: have no fetchable source here.
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false;
        try {
            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
            String cookies = CookieManager.getInstance().getCookie(url);
            if (cookies != null) request.addRequestHeader("cookie", cookies);
            request.addRequestHeader("User-Agent", webView != null
                    ? webView.getSettings().getUserAgentString() : "NexaMessenger");
            request.setDescription("Downloading file from Nexa...");
            String name = (filename == null || filename.trim().isEmpty())
                    ? URLUtil.guessFileName(url, null, null) : filename.trim();
            request.setTitle(name);
            request.allowScanningByMediaScanner();
            request.setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            // Route by media type so the file lands where the user expects to find
            // it: a saved video should appear in the Gallery, not buried in a
            // Downloads folder. MediaStore-indexed dirs (Movies/Pictures/Music)
            // are scanned by gallery apps; DIRECTORY_DOWNLOADS is not, which is
            // why saved clips never showed up in the phone's gallery.
            request.setDestinationInExternalPublicDir(publicDirFor(name), name);

            DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) return false;
            dm.enqueue(request);
            Toast.makeText(MainActivity.this, "Downloading " + name, Toast.LENGTH_SHORT).show();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Downloads the latest APK to cache and launches the system installer. */
    private void downloadAndInstallUpdate() {
        Toast.makeText(this, "Downloading update\u2026", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            File apk = null;
            try {
                File dir = new File(getCacheDir(), "updates");
                if (!dir.exists()) dir.mkdirs();
                apk = new File(dir, "nexa-update.apk");
                if (apk.exists()) apk.delete();

                URL url = new URL(LATEST_APK_URL);
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(20000);
                conn.setReadTimeout(60000);
                conn.connect();
                if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) {
                    throw new Exception("HTTP " + conn.getResponseCode());
                }
                try (InputStream in = conn.getInputStream();
                     OutputStream out = new java.io.FileOutputStream(apk)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                conn.disconnect();
            } catch (Exception e) {
                final String msg = e.getMessage();
                runOnUiThread(() -> Toast.makeText(MainActivity.this,
                        "Update download failed: " + msg, Toast.LENGTH_LONG).show());
                return;
            }

            final File f = apk;
            runOnUiThread(() -> launchInstaller(f));
        }).start();
    }

    private void launchInstaller(File apk) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    && !getPackageManager().canRequestPackageInstalls()) {
                Toast.makeText(this, "Allow Nexa to install this update, then tap Update again.",
                        Toast.LENGTH_LONG).show();
                Intent settings = new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName()));
                startActivityForResult(settings, INSTALL_PERMISSION_REQUEST_CODE);
                return;
            }
            Uri apkUri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", apk);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(apkUri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "Could not start installer: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /** Centre the splash ORB on the window, not the whole column.
     *
     *  Android 12+'s system splash always draws its icon dead centre, and
     *  nexa_window_bg.xml does the same, so those two stages agree. The native
     *  splash is a vertically centred COLUMN (orb + wordmark + tagline +
     *  equaliser + "loading"), which leaves its orb about half the text block's
     *  height ABOVE the window centre — ~79dp on an 844dp phone. The mark
     *  therefore jumped at hand-off, and that jump is the "shaking" on open.
     *
     *  Setting the leading spacer's height to the text block's height makes the
     *  column spacer + orb + text, whose orb centre is exactly H/2 + (S-T)/2,
     *  i.e. dead centre when S == T. A spacer rather than root padding because
     *  the root uses fitsSystemWindows, whose insets live in that padding, and
     *  overwriting it would drop the status-bar inset.
     *
     *  Measured, not assumed: the text block's height depends on resolved font
     *  metrics and the user's font-size setting. */
    private void centreSplashOrbOnWindow() {
        if (nativeSplash == null) return;
        View text = nativeSplash.findViewWithTag("splashText");
        View spacer = nativeSplash.findViewById(R.id.splashSpacer);
        if (text == null || spacer == null) return;
        nativeSplash.post(() -> {
            try {
                if (splashOrbCentred) return;
                if (text.getHeight() == 0) {
                    // No layout pass yet (the splash may still be GONE at boot).
                    // Retry shortly instead of silently skipping the correction.
                    if (splashCentreAttempts++ < 8) {
                        nativeSplash.postDelayed(this::centreSplashOrbOnWindow, 50);
                    }
                    return;
                }
                int textH = text.getHeight();
                int orbH = nativeSplash.findViewWithTag("splashOrb") != null
                        ? nativeSplash.findViewWithTag("splashOrb").getHeight() : 0;
                // Keep the column inside the window: spacer + orb + text must
                // fit, so cap the spacer at whatever is left over. On a short
                // (landscape) splash that means a partial correction instead of
                // the "loading" line sliding off the bottom.
                int room = nativeSplash.getHeight() - orbH - textH
                        - nativeSplash.getPaddingTop() - nativeSplash.getPaddingBottom();
                int spacerH = Math.max(0, Math.min(textH, room));
                android.view.ViewGroup.LayoutParams lp = spacer.getLayoutParams();
                lp.height = spacerH;
                spacer.setLayoutParams(lp);
                splashOrbCentred = true;
            } catch (Throwable ignored) {}
        });
    }

    /** Stage 2: fade the wordmark / tagline / equaliser / loading line up under
     *  the mark, mirroring the web splash's `.nexa-splash-stage2`.
     *
     *  The splash opens on the Nexa mark ALONE. The text block starts at
     *  alpha 0 and arrives SPLASH_MARK_DWELL_MS later. It is a floor, not a
     *  delay on the hand-off: hideNativeSplash() can fire first and this simply
     *  never runs. Same timing and easing as the web so the two stages read as
     *  one arrival. */
    private void scheduleSplashTextReveal() {
        if (splashTextRevealed) return;
        splashTextRevealed = true;
        splashHandler.postDelayed(this::revealSplashText, SPLASH_MARK_DWELL_MS);
    }

    private void revealSplashText() {
        try {
            if (nativeSplash == null || splashDismissed) return;
            View block = nativeSplash.findViewById(R.id.splashTextBlock);
            if (block == null) return;
            block.animate().alpha(1f).setDuration(450)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator())
                    .start();
            // The bars have no height until the block is laid out, so their
            // pivot is only readable now — this is also the first moment they
            // are visible, so the row is never animated unseen.
            startSplashEqualiser();
        } catch (Throwable ignored) {}
    }

    /** Put the text block back to invisible so a reload replays stage 1. */
    private void rearmSplashText() {
        splashHandler.removeCallbacks(this::revealSplashText);
        splashTextRevealed = false;
        try {
            if (nativeSplash == null) return;
            View block = nativeSplash.findViewById(R.id.splashTextBlock);
            if (block != null) {
                block.animate().cancel();
                block.setAlpha(0f);
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Cross-fade the native splash away and reveal the WebView.
     *
     * Called when the page has painted (onPageCommitVisible, with onPageFinished
     * as the fallback). Both happen on the UI thread, but this is idempotent and
     * safe to call from anywhere: the flag makes every call after the first a
     * no-op, so in-app navigation cannot re-hide a WebView the user is using.
     */
    /**
     * Run the splash equaliser, mirroring the web splash's nexaSplashEq.
     *
     * The five bars are all full height in the layout (that is the CSS default
     * too — the animation's scaleY is what makes them read as an equaliser). The
     * web version staggers them by 120ms; a shared 1.15s period with a per-bar
     * offset reproduces that, and scaling from the bottom keeps them anchored to
     * the baseline the way transform-origin: bottom center does on the web.
     */
    private void startSplashEqualiser() {
        int[] ids = {R.id.splashBar1, R.id.splashBar2, R.id.splashBar3, R.id.splashBar4, R.id.splashBar5};
        for (int i = 0; i < ids.length; i++) {
            View bar = findViewById(ids[i]);
            if (bar == null) continue;
            bar.setPivotY(bar.getHeight());
            ObjectAnimator anim = ObjectAnimator.ofFloat(bar, "scaleY", 0.26f, 1f, 0.26f);
            anim.setDuration(1150);
            anim.setStartDelay(i * 120L);
            anim.setRepeatCount(ObjectAnimator.INFINITE);
            anim.setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator());
            anim.start();
            splashBarAnimators.add(anim);
        }
    }

    /** Stop and release the equaliser so it cannot outlive the splash. */
    private void stopSplashEqualiser() {
        for (ObjectAnimator a : splashBarAnimators) {
            try { a.cancel(); } catch (Throwable ignored) {}
        }
        splashBarAnimators.clear();
    }

    private void hideNativeSplash() {
        if (splashDismissed) return;
        splashDismissed = true;
        runOnUiThread(() -> {
            try {
                stopSplashEqualiser();
                if (webView != null) webView.setVisibility(View.VISIBLE);
                if (nativeSplash == null) return;
                // 260ms matches the web splash's own .3s opacity transition, so
                // the native and web stages fade at the same rate.
                nativeSplash.animate()
                        .alpha(0f)
                        .setDuration(260)
                        .withEndAction(() -> {
                            if (nativeSplash != null) nativeSplash.setVisibility(View.GONE);
                        })
                        .start();
            } catch (Throwable ignored) {}
        });
    }

    /**
     * Recolour the native splash for the stored theme. The web app's dark mode
     * is a user preference, not the system night mode, so the drawable cannot be
     * chosen by resource qualifiers alone — it has to be swapped at runtime,
     * before the page paints, or a dark-theme user gets a light splash.
     */
    private void applyThemeToNativeSplash(boolean dark) {
        if (nativeSplash == null) return;
        try {
            nativeSplash.setBackgroundResource(dark
                    ? R.drawable.nexa_splash_bg_dark
                    : R.drawable.nexa_splash_bg_light);
        } catch (Throwable ignored) {}
    }

    /** Paint the WebView with the last-known theme's background colour. */
    private void applyStoredThemeToWebView() {
        String theme = getSharedPreferences(PREFS, MODE_PRIVATE).getString("theme", "light");
        boolean dark = "nexa".equals(theme) || "dark".equals(theme);
        try {
            webView.setBackgroundColor(dark ? 0xFF060C1E : 0xFFEDF1F7);
        } catch (Throwable ignored) {}
    }

    private void updateNativeTheme(String theme) {
        final boolean dark = "nexa".equals(theme) || "dark".equals(theme);
        final int bg = dark ? 0xFF060C1E : 0xFFEDF1F7;
        // Remember for the next cold start so the native window background is
        // already correct before the page paints (no flash on either theme).
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("theme", dark ? "nexa" : "light").apply();
        runOnUiThread(() -> {
            try {
                applyThemeToNativeSplash(dark);
                getWindow().setBackgroundDrawable(new ColorDrawable(bg));
                webView.setBackgroundColor(bg);
                getWindow().setStatusBarColor(bg);
                getWindow().setNavigationBarColor(bg);
                WindowInsetsControllerCompat c = new WindowInsetsControllerCompat(getWindow(), getWindow().getDecorView());
                c.setAppearanceLightStatusBars(!dark);
                c.setAppearanceLightNavigationBars(!dark);
            } catch (Throwable ignored) {}
        });
    }

    // ── Native FCM ──────────────────────────────────────────────────────
    private void initFirebase() {
        try {
            if (FirebaseApp.getApps(this).isEmpty()) {
                FirebaseApp.initializeApp(this); // config comes from google-services.json
            }
            // Ask for the FCM token up-front. Whether it can be saved depends on
            // having a uid (we get that from the web app via NexaAndroid.setUser).
            registerFcmToken();
        } catch (Throwable t) {
            // No google-services.json / Firebase not configured — push is simply off.
            android.util.Log.w("NexaFCM", "Firebase init skipped: " + t.getMessage());
        }
    }

    private void registerFcmToken() {
        if (FirebaseApp.getApps(this).isEmpty()) return;
        final String uid = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_UID, null);
        if (uid == null || uid.isEmpty()) return;
        try {
            FirebaseMessaging.getInstance().getToken().addOnCompleteListener(task -> {
                if (!task.isSuccessful() || task.getResult() == null) return;
                String token = task.getResult();
                // Always (re)register with the backend. FCM tokens can be
                // rotated or invalidated server-side (the backend prunes
                // "not-registered" tokens on every send), and the app can be
                // reinstalled or have its Firestore user doc replaced — in all
                // of those cases the device keeps the SAME token value while
                // the server no longer has it. The old `token.equals(saved)`
                // guard then skipped the POST forever and the device silently
                // stopped receiving pushes. /api/save-token is idempotent
                // (arrayUnion), so re-posting on every launch is safe.
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_FCM_TOKEN, token).apply();
                postFcmToken(uid, token);
            });
        } catch (Throwable t) {
            android.util.Log.w("NexaFCM", "getToken failed: " + t.getMessage());
        }
    }

    // POST the token to the shared backend, identical to the web /api/save-token.
    private void postFcmToken(final String uid, final String token) {
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(BACKEND_URL + "/api/save-token");
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(15000);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                // Prove we are registering for our own account. The backend
                // rejects a uid that does not match this token's uid.
                String idToken = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_ID_TOKEN, null);
                if (idToken != null && !idToken.isEmpty()) {
                    conn.setRequestProperty("Authorization", "Bearer " + idToken);
                }
                JSONObject body = new JSONObject();
                body.put("uid", uid);
                body.put("token", token);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
                int code = conn.getResponseCode();
                android.util.Log.i("NexaFCM", "save-token HTTP " + code);
            } catch (Throwable t) {
                android.util.Log.w("NexaFCM", "save-token failed: " + t.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }).start();
    }

    // ── Notification deep link ──────────────────────────────────────────
    // NativeMessagingService stores data.chatUid in prefs before launching us.
    private String consumePendingOpenUid() {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        String uid = sp.getString("pending_open_uid", null);
        if (uid != null) sp.edit().remove("pending_open_uid").apply();
        return uid;
    }

    /**
     * Resolves a Nexa deep-link intent to an https URL the WebView can load,
     * or null when the intent is not one. Accepts the verified App Link
     * (https://<APP_HOST>/join.html?...) and the nexa:// custom scheme.
     */
    private String deepLinkTarget(Intent intent) {
        if (intent == null || intent.getData() == null) return null;
        Uri data = intent.getData();
        String scheme = data.getScheme();
        String host = data.getHost();
        boolean isAppLink = "https".equalsIgnoreCase(scheme) && APP_HOST.equalsIgnoreCase(host);
        boolean isCustomScheme = "nexa".equalsIgnoreCase(scheme);
        if (!isAppLink && !isCustomScheme) return null;

        // nexa://join.html?x puts the file name in the authority, not the path.
        String path;
        String authority = data.getAuthority();
        String rawPath = data.getPath();
        if (isCustomScheme && authority != null && !authority.isEmpty()
                && (rawPath == null || rawPath.isEmpty())) {
            path = "/" + authority;
        } else {
            path = (rawPath == null || rawPath.isEmpty()) ? "/join.html" : rawPath;
        }
        String query = data.getQuery() == null ? "" : "?" + data.getQuery();
        return "https://" + APP_HOST + path + query;
    }

    /** Loads a deep-link URL into the (already created) WebView. */
    private boolean handleDeepLink(Intent intent) {
        String target = deepLinkTarget(intent);
        if (target == null) return false;
        if (webView != null) webView.loadUrl(target);
        return true;
    }

    private void handleNotificationIntent(Intent intent) {
        if (intent == null) return;
        String chatUid = intent.getStringExtra("chatUid");
        if (chatUid != null && !chatUid.isEmpty()) {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("pending_open_uid", chatUid).apply();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        // Bring the pending chat into the already-running web app.
        handleNotificationIntent(intent);
        if (handleDeepLink(intent)) return;
        try {
            String uid = consumePendingOpenUid();
            if (uid != null) {
                webView.evaluateJavascript(
                    "window.__nexaOpenChatFromNative && window.__nexaOpenChatFromNative(" + JSONObject.quote(uid) + ");",
                    null);
            }
        } catch (Throwable ignored) {}
    }
}
