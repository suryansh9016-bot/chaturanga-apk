package com.chaturanga.app;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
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

import androidx.webkit.WebViewAssetLoader;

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

        setContentView(R.layout.activity_main);

        webView = findViewById(R.id.webview);

        // v28.59: the bundle lives in app/src/main/assets/web/ and
        // the one-arg AssetsPathHandler serves from the assets root —
        // so the page is /assets/web/index.html and every relative
        // reference inside it resolves under /assets/web/.
        assetLoader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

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
                // the network untouched.
                return assetLoader.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = true;
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request,
                                        android.webkit.WebResourceError error) {
                // The bundled page itself failed to load — should never
                // happen (the files ship inside the APK). One fallback
                // to the live site when online, so a broken bundle
                // still opens instead of a dead screen. Offline, the
                // page's own error state is all there is; do not loop.
                if (request.isForMainFrame() && !triedLiveFallback
                        && bridge != null && bridge.isOnline()) {
                    triedLiveFallback = true;
                    view.loadUrl(SITE_URL);
                }
            }
        });

        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState);
        } else {
            webView.loadUrl(ASSET_URL);
        }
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
        if (webView != null && webView.canGoBack()) {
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
