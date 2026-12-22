package com.chaturanga.app;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.view.View;
import android.view.WindowManager;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import androidx.webkit.ServiceWorkerClientCompat;
import androidx.webkit.ServiceWorkerControllerCompat;
import androidx.webkit.WebViewAssetLoader;
import androidx.webkit.WebViewFeature;

/**
 * Chaturanga v28.59 — OFFLINE-FIRST.
 *
 * The old APK was a thin shell: it loaded
 * https://suryansh9016-bot.github.io/chaturanga/ and was dead with no
 * network. This version bundles the whole web build inside the APK
 * (app/src/main/assets/web/ — copied in by the GitHub Actions workflow
 * from the chaturanga web repo at build time) and serves it through
 * WebViewAssetLoader, so the app opens and plays with no network at
 * all. Only Lichess / Firebase calls still need the network, and those
 * are the web app's own fetches — they fail soft, exactly as they do
 * in a browser with no connection.
 *
 * Why WebViewAssetLoader instead of file:///android_asset/... ?
 * A file:// page is a "null" origin: Web Workers (Stockfish) are
 * blocked, fetch() of file:// subresources needs
 * setAllowUniversalAccessFromFileURLs(true), and WASM streaming
 * compile is unreliable. WebViewAssetLoader serves the same files
 * from the real https origin https://appassets.android.com, so
 * Workers, WASM, fetch, localStorage and normal CORS all behave
 * exactly like the hosted site — the bundled index.html needs NO
 * code changes to run offline, as long as every asset it loads is a
 * relative URL (the page has no root-absolute refs). The loader
 * maps /assets/ to the APK assets root, so the page lives at
 * /assets/web/index.html and its relative refs resolve under
 * /assets/web/ (== app/src/main/assets/web/).
 *
 * NOTE (run #16 lesson): androidx.webkit 1.9.0 has NO
 * AssetsPathHandler(Context, String) constructor — only the
 * one-arg (Context) form, which serves from the assets root.
 * Do NOT pass "web/" as a second argument; it does not compile.
 * The /web/ part lives in ASSET_URL instead.
 *
 * The live site is kept only as a one-time fallback: if the bundled
 * page itself fails to load (a broken bundle — should never happen),
 * and the phone is online, the live site loads instead. The app
 * never silently falls back to the live site on a normal launch:
 * bundled == the app, and a new web build reaches APK users only
 * through a new APK (see ChaturangaBridge / version.json).
 *
 * Push notifications: web FCM does NOT work inside a WebView, so the
 * bundled page must not try to register Firebase Messaging here
 * (the web side skips FCM registration when window.ChaturangaNative
 * exists). Notifications are still commanded from chat; native FCM
 * is a later job, not this one.
 */
public class MainActivity extends Activity {

    /** Live site — fallback only (see class comment). */
    private static final String SITE_URL = "https://suryansh9016-bot.github.io/chaturanga/";

    /** WebViewAssetLoader origin. /assets/ maps to the APK assets
     *  root; the bundled page is at /assets/web/index.html. */
    private static final String ASSET_URL = "https://appassets.android.com/assets/web/index.html";

    private static final String WEB_PREFS = "chaturanga_web";
    private static final String KEY_LAST_VERSION_CODE = "last_version_code";

    private static final int REQUEST_FILE_CHOOSER = 1001;

    private WebView webView;
    private ChaturangaBridge bridge;
    private WebViewAssetLoader assetLoader;
    private boolean pageReady = false;
    private boolean triedLiveFallback = false;
    // v28.61 offline fix (Flute pattern): never show the raw Android
    // "Web page not available" page. Any main-frame load failure shows
    // a Chaturanga-styled offline screen with Retry + "Open offline
    // app" (the bundled build), and auto-retries when connectivity
    // returns. Root cause of the raw page: onReceivedError did
    // nothing when offline, so a restored/external main-frame URL
    // (live-site fallback, Lichess OAuth, process-death restore)
    // failing with ERR_INTERNET_DISCONNECTED fell through to the
    // WebView's built-in error page.
    private boolean offlineScreenShowing = false;
    private String offlineRetryUrl = null;
    private boolean triedBundledRetry = false;
    private ConnectivityManager.NetworkCallback networkCallback = null;
    private ValueCallback<Uri[]> pendingFileChooserCallback = null;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Full screen: hide the status bar.
        getWindow().setFlags(
                WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);

        // Transparent system navigation bar: the page draws edge-to-edge
        // behind it, so the bar shows the page's own themed tab-bar colour
        // instead of a plain white strip (like Chess.com).
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            getWindow().setNavigationBarContrastEnforced(false);
        }

        // v28.63: kill any service worker an older APK registered,
        // BEFORE the WebView exists. v28.62 relied on the SW client
        // intercept + web-side unregister, but on Suryansh's phone the
        // old worker still controlled the first navigation, its fetch
        // escaped to the real network, appassets.android.com
        // DNS-failed (ERR_NAME_NOT_RESOLVED), onReceivedError never
        // fired for the SW-handled navigation, and the raw Android
        // error page showed on open. Deleting the SW registration +
        // CacheStorage dirs once per versionCode removes the worker
        // itself; localStorage (profile, saved games) is a different
        // directory and is NOT touched.
        purgeServiceWorkerStorageOnce();

        setContentView(R.layout.activity_main);

        webView = findViewById(R.id.webview);

        // v28.59: the bundle lives in app/src/main/assets/web/ and
        // the one-arg AssetsPathHandler serves from the assets root —
        // so the page is /assets/web/index.html and every relative
        // reference inside it resolves under /assets/web/.
        assetLoader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        // v28.62 ROOT-CAUSE FIX (raw "Web page not available /
        // ERR_NAME_NOT_RESOLVED" on open): service-worker fetches do
        // NOT go through WebViewClient.shouldInterceptRequest. The
        // bundled page used to register sw.js inside the APK; its
        // precache + navigation fetches for appassets.android.com
        // escaped to the real network, DNS-failed, the cache stayed
        // empty, and the SW navigation fallback resolved undefined
        // -> raw Android error page, with onReceivedError never
        // firing for the SW-handled navigation. Two fixes: (1) web
        // side no longer registers a SW when ChaturangaNative exists
        // and unregisters any older one; (2) here, route any SW
        // request (e.g. a worker installed by an older APK, still
        // controlling the first load after update) through the same
        // asset loader, so it is served from the bundle and can
        // never DNS-fail.
        if (WebViewFeature.isFeatureSupported(
                WebViewFeature.SERVICE_WORKER_BASIC_USAGE)) {
            ServiceWorkerControllerCompat.getInstance()
                    .setServiceWorkerClient(new ServiceWorkerClientCompat() {
                        @Override
                        public WebResourceResponse shouldInterceptRequest(
                                WebResourceRequest request) {
                            return interceptAppAsset(request.getUrl());
                        }
                    });
        }

        // v28.59: a new APK carries a new web build. The WebView HTTP
        // cache can hold stale https responses (version.json, Lichess
        // puzzle fetches) from the previous install, so clear it once
        // per versionCode — before the page loads, like Flute.
        clearCacheOnUpdate();

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setSupportZoom(false);
        // Let the page play audio (the Green Wind track) on open, without needing a first tap — the site already tries to start it at boot.
        settings.setMediaPlaybackRequiresUserGesture(false);
        // The bundled page is an https origin, so its https fetches
        // (Lichess, Firebase) are same-scheme and need no mixed-content
        // exception. Leave the default (never allow mixed content).

        webView.setWebChromeClient(new WebChromeClient() {
            @SuppressWarnings("deprecation") // startActivityForResult:
            // the Activity Result API would need a launcher registered
            // before onCreate; the classic call still works on API 34.
            // Copied from Flute 1.8.16: without this override the base
            // implementation returns false and the WebView never shows
            // a file chooser for ANY <input type=file> (PGN import and
            // any future file input would silently do nothing).
            @Override
            public boolean onShowFileChooser(WebView webView,
                                             ValueCallback<Uri[]> filePathCallback,
                                             FileChooserParams fileChooserParams) {
                if (pendingFileChooserCallback != null) {
                    pendingFileChooserCallback.onReceiveValue(null);
                    pendingFileChooserCallback = null;
                }
                pendingFileChooserCallback = filePathCallback;

                String type = "*/*";
                if (fileChooserParams != null) {
                    String[] acceptTypes = fileChooserParams.getAcceptTypes();
                    if (acceptTypes != null) {
                        for (String a : acceptTypes) {
                            if (a != null && !a.isEmpty()) {
                                type = a;
                                break;
                            }
                        }
                    }
                }
                if (type.startsWith(".")) {
                    type = ".pgn".equalsIgnoreCase(type) ? "text/plain" : "*/*";
                }
                boolean multiple = fileChooserParams != null
                        && fileChooserParams.getMode()
                                == FileChooserParams.MODE_OPEN_MULTIPLE;

                Intent intent;
                if (type.startsWith("image/")
                        && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent = new Intent(MediaStore.ACTION_PICK_IMAGES);
                    intent.setType("image/*");
                    if (multiple) {
                        intent.putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, 10);
                    }
                } else {
                    intent = new Intent(Intent.ACTION_GET_CONTENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType(type);
                    if (multiple) {
                        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    }
                    intent = Intent.createChooser(intent, "Choose a file");
                }
                try {
                    startActivityForResult(intent, REQUEST_FILE_CHOOSER);
                } catch (ActivityNotFoundException e) {
                    pendingFileChooserCallback = null;
                    filePathCallback.onReceiveValue(null);
                    return false;
                }
                return true;
            }
        });

        // The bridge the web app talks to: window.ChaturangaNative.
        // Only exists inside this APK — in a browser the same site
        // just runs without it (every call is guarded web-side).
        bridge = new ChaturangaBridge(this);
        webView.addJavascriptInterface(bridge, "ChaturangaNative");

        // Every link stays inside the app (lichess.org/oauth included:
        // the redirect back lands in the WebView too).
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view,
                                                              WebResourceRequest request) {
                // Serve bundled files from the APK; anything else
                // (Lichess, Firebase, version.json) passes through to
                // the network untouched. appassets.android.com is a
                // fake domain: NEVER return null for it, null means
                // "load from network" and DNS fails with the raw
                // Android error page (v28.62 phone bug).
                WebResourceResponse r = interceptAppAsset(request.getUrl());
                if (r != null) return r;
                return assetLoader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (url != null && !url.startsWith("data:")
                        && !url.startsWith("about:")) {
                    pageReady = true;
                    offlineScreenShowing = false;
                    if (url.startsWith(ASSET_URL)) {
                        triedBundledRetry = false;
                    }
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request,
                                        android.webkit.WebResourceError error) {
                if (!request.isForMainFrame()) return;
                String url = request.getUrl() != null
                        ? request.getUrl().toString() : "";
                if (url.startsWith("data:") || url.startsWith("about:")) return;
                if (url.startsWith("https://appassets.android.com/")) {
                    // Bundled page failed — retry it once (transient
                    // asset-loader hiccup), then live site if online,
                    // else the styled offline screen. Never the raw
                    // Android error page.
                    if (!triedBundledRetry) {
                        triedBundledRetry = true;
                        view.loadUrl(ASSET_URL);
                    } else if (!triedLiveFallback && bridge != null
                            && bridge.isOnline()) {
                        triedLiveFallback = true;
                        view.loadUrl(SITE_URL);
                    } else {
                        showOfflineScreen(view, ASSET_URL);
                    }
                } else {
                    // External main frame (live fallback, Lichess
                    // OAuth, restored URL) failed — styled offline
                    // screen immediately, with Retry for this URL and
                    // a button into the bundled offline app.
                    showOfflineScreen(view, url.isEmpty() ? ASSET_URL : url);
                }
            }

            // Pre-API-23 overload (minSdk 24, belt-and-braces): same
            // rule — never the raw Android error page.
            @SuppressWarnings("deprecation")
            @Override
            public void onReceivedError(WebView view, int errorCode,
                                        String description, String failingUrl) {
                if (failingUrl == null || failingUrl.startsWith("data:")
                        || failingUrl.startsWith("about:")) return;
                if (failingUrl.startsWith("https://appassets.android.com/")) {
                    if (!triedBundledRetry) {
                        triedBundledRetry = true;
                        view.loadUrl(ASSET_URL);
                    } else {
                        showOfflineScreen(view, ASSET_URL);
                    }
                } else {
                    showOfflineScreen(view, failingUrl);
                }
            }

            @Override
            public void onReceivedHttpError(WebView view,
                                            WebResourceRequest request,
                                            android.webkit.WebResourceResponse response) {
                if (!request.isForMainFrame()) return;
                String url = request.getUrl() != null
                        ? request.getUrl().toString() : "";
                if (response.getStatusCode() >= 400
                        && url.startsWith("https://appassets.android.com/")) {
                    showOfflineScreen(view, ASSET_URL);
                }
            }
        });

        registerNetworkCallback();

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState);
        } else {
            webView.loadUrl(ASSET_URL);
        }
    }



    /** v28.63 manual appassets serving. Returns a response for EVERY
     *  appassets.android.com request (file from APK assets, or 404),
     *  null only for real external hosts. This bypasses both the
     *  asset loader's null-on-miss and any service worker. */
    private WebResourceResponse interceptAppAsset(Uri uri) {
        if (uri == null || !"appassets.android.com".equals(uri.getHost())) {
            return null;
        }
        String path = uri.getPath() == null ? "" : uri.getPath();
        // /assets/web/index.html -> web/index.html in APK assets.
        String assetPath = path.startsWith("/assets/")
                ? path.substring("/assets/".length()) : path;
        if (assetPath.isEmpty() || assetPath.endsWith("/")) {
            assetPath += "index.html";
        }
        try {
            InputStream in = getAssets().open(assetPath);
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "no-store");
            return new WebResourceResponse(mimeFor(assetPath), "UTF-8",
                    200, "OK", headers, in);
        } catch (Exception e) {
            // Missing bundled file: a clean 404 the page can handle,
            // never a DNS escape to the raw Android error page.
            return new WebResourceResponse("text/plain", "UTF-8",
                    404, "Not Found", new HashMap<>(),
                    new ByteArrayInputStream(new byte[0]));
        }
    }

    private static String mimeFor(String path) {
        String p = path.toLowerCase(Locale.US);
        if (p.endsWith(".html")) return "text/html";
        if (p.endsWith(".js")) return "text/javascript";
        if (p.endsWith(".css")) return "text/css";
        if (p.endsWith(".json")) return "application/json";
        if (p.endsWith(".wasm")) return "application/wasm";
        if (p.endsWith(".webp")) return "image/webp";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".jpg") || p.endsWith(".jpeg")) return "image/jpeg";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".ico")) return "image/x-icon";
        if (p.endsWith(".mp3")) return "audio/mpeg";
        if (p.endsWith(".ogg")) return "audio/ogg";
        if (p.endsWith(".woff2")) return "font/woff2";
        if (p.endsWith(".woff")) return "font/woff";
        if (p.endsWith(".txt") || p.endsWith(".md")) return "text/plain";
        return "application/octet-stream";
    }

    /** Delete service-worker registration + CacheStorage dirs once
     *  per versionCode, before the WebView is created. Only dirs
     *  literally named "Service Worker" / "CacheStorage" under
     *  app_webview are removed; Local Storage, IndexedDB and
     *  databases (profile, saved games, settings) stay. */
    private void purgeServiceWorkerStorageOnce() {
        try {
            SharedPreferences prefs = getSharedPreferences(WEB_PREFS, Context.MODE_PRIVATE);
            int current = BuildConfig.VERSION_CODE;
            if (prefs.getInt("sw_purged_for", -1) == current) return;
            File root = new File(getApplicationInfo().dataDir, "app_webview");
            deleteNamedDirs(root, 0);
            prefs.edit().putInt("sw_purged_for", current).apply();
        } catch (Exception ignored) {
            // A failed purge must never block launch; the manual
            // intercept still serves every appassets request.
        }
    }

    private void deleteNamedDirs(File dir, int depth) {
        if (dir == null || depth > 4 || !dir.isDirectory()) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (!k.isDirectory()) continue;
            String n = k.getName();
            if ("Service Worker".equals(n) || "CacheStorage".equals(n)) {
                deleteRecursively(k);
            } else {
                deleteNamedDirs(k, depth + 1);
            }
        }
    }

    private void deleteRecursively(File f) {
        try {
            if (f.isDirectory()) {
                File[] kids = f.listFiles();
                if (kids != null) for (File k : kids) deleteRecursively(k);
            }
            f.delete();
        } catch (Exception ignored) {
        }
    }

    /** Chaturanga-styled offline screen (Winter colours) shown
     *  instead of the raw Android error page. Retry reloads the
     *  failed URL; the second button opens the bundled app, which
     *  works fully offline. Auto-retry fires from the network
     *  callback when connectivity returns. */
    private void showOfflineScreen(WebView view, String retryUrl) {
        offlineScreenShowing = true;
        offlineRetryUrl = retryUrl;
        String retry = retryUrl.replace("\\", "\\\\").replace("'", "\\'");
        String openAppButton = ASSET_URL.equals(retryUrl) ? ""
                : "<button class=\"ghost\" onclick=\"location.href='"
                        + ASSET_URL + "'\">Open Chaturanga offline</button>";
        String html = "<!doctype html><html><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<style>body{margin:0;min-height:100vh;display:flex;align-items:center;"
                + "justify-content:center;background:#1E2D3D;color:#fff;"
                + "font-family:sans-serif;padding:24px;box-sizing:border-box}"
                + ".card{background:rgba(49,85,138,.57);border:1.5px solid rgba(160,200,240,.55);"
                + "border-radius:16px;padding:28px 24px;text-align:center;max-width:340px;width:100%}"
                + "h1{font-size:22px;margin:0 0 8px}p{color:#cfe3f5;font-size:15px;line-height:1.45;margin:0 0 20px}"
                + "button{display:block;width:100%;padding:14px;border:0;border-radius:12px;"
                + "font-size:16px;font-weight:700;margin-top:10px;background:#75B9F5;color:#0d2138}"
                + "button.ghost{background:transparent;color:#fff;border:1.5px solid rgba(160,200,240,.7)}"
                + "</style></head><body><div class=\"card\"><h1>You're offline</h1>"
                + "<p>Chaturanga couldn't reach the internet. Bot, coach and "
                + "puzzles work offline in the app.</p>"
                + "<button onclick=\"location.href='" + retry + "'\">Retry</button>"
                + openAppButton
                + "</div></body></html>";
        view.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
    }

    /** Auto-retry the failed page when connectivity returns while
     *  the offline screen is showing (Flute pattern). */
    private void registerNetworkCallback() {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    runOnUiThread(() -> {
                        if (offlineScreenShowing && webView != null
                                && offlineRetryUrl != null) {
                            offlineScreenShowing = false;
                            webView.loadUrl(offlineRetryUrl);
                        }
                    });
                }
            };
            NetworkRequest req = new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
            cm.registerNetworkCallback(req, networkCallback);
        } catch (Exception ignored) {
            // Auto-retry is best-effort; the Retry button still works.
        }
    }

    @Override
    protected void onDestroy() {
        try {
            if (networkCallback != null) {
                ConnectivityManager cm = (ConnectivityManager)
                        getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) cm.unregisterNetworkCallback(networkCallback);
            }
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }

    /** One WebView-cache clear per installed versionCode, before the
     *  first load. The bundled assets bypass the HTTP cache entirely;
     *  this is only for stale https responses from the old install. */
    private void clearCacheOnUpdate() {
        try {
            SharedPreferences prefs = getSharedPreferences(WEB_PREFS, Context.MODE_PRIVATE);
            int last = prefs.getInt(KEY_LAST_VERSION_CODE, -1);
            int current = BuildConfig.VERSION_CODE;
            if (last != current) {
                webView.clearCache(true);
                prefs.edit().putInt(KEY_LAST_VERSION_CODE, current).apply();
            }
        } catch (Exception ignored) {
            // A failed cache clear must never block launch.
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        // Returning from the installer (cancelled) or from a
        // backgrounded download — offer Install again instead of
        // leaving the update card stuck on "Opening installer…".
        // (Flute 1.8.15 pattern.)
        try {
            if (pageReady && bridge != null) {
                bridge.notifyDownloadedUpdateIfReady();
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        webView.saveState(outState);
    }

    @SuppressWarnings("deprecation")
    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_FILE_CHOOSER) {
            if (pendingFileChooserCallback == null) return;
            Uri[] results = null;
            if (resultCode == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int n = data.getClipData().getItemCount();
                    results = new Uri[n];
                    for (int i = 0; i < n; i++) {
                        results[i] = data.getClipData().getItemAt(i).getUri();
                    }
                } else if (data.getData() != null) {
                    results = new Uri[]{data.getData()};
                }
            }
            pendingFileChooserCallback.onReceiveValue(results);
            pendingFileChooserCallback = null;
        }
    }

    /** Bridge callbacks back into the page. Called from JS bridge
     *  threads — always posts to the UI thread and never throws
     *  (evaluateJavascript on a destroyed WebView kills the process). */
    void callJs(String script) {
        try {
            runOnUiThread(() -> {
                try {
                    if (webView != null) {
                        webView.evaluateJavascript(script, null);
                    }
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        if (offlineScreenShowing && webView != null) {
            // Back from the offline screen goes to the bundled app,
            // not back into the failed external page.
            offlineScreenShowing = false;
            webView.loadUrl(ASSET_URL);
        } else if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @SuppressWarnings("deprecation")
    @Override
    protected void onResume() {
        super.onResume();
        // Keep the status bar hidden while the app is in front, and let the
        // page draw behind the navigation bar too.
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }
}
