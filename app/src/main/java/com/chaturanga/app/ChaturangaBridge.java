package com.chaturanga.app;

import android.app.ActivityManager;
import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.webkit.JavascriptInterface;

import androidx.core.content.FileProvider;

import org.json.JSONObject;

import java.io.File;
import java.lang.ref.WeakReference;
import java.util.List;
import java.util.Locale;

/**
 * The "ChaturangaNative" object the web app sees as
 * window.ChaturangaNative. The web side only calls these when the
 * object exists — in a normal browser it does not, and the site runs
 * exactly as before.
 *
 * This is a direct mirror of Flute's FluteBridge updater section
 * (Flute v1.9.17 / APK 1.8.15–1.8.16, proven on the user's phone):
 * same method names, same DownloadManager + unknown-sources gate,
 * same "download that outlived the process" recovery, same
 * foreground-only installer rule. Only the names changed
 * (FluteNative -> ChaturangaNative, __fluteApkUpdateResult ->
 * __chaturangaApkUpdateResult, flute-latest.apk ->
 * chaturanga-latest.apk).
 *
 * NOTE: @JavascriptInterface methods are called on a background
 * thread, never the main thread, so every method posts its work to
 * the activity. Keep the signatures to types the JS bridge supports
 * (String / int).
 */
public class ChaturangaBridge {

    private final WeakReference<MainActivity> activityRef;

    ChaturangaBridge(MainActivity activity) {
        this.activityRef = new WeakReference<>(activity);
        // Flute 1.8.15 (BUG 3): a download that outlived the process
        // left no receiver behind — recover it (see
        // recoverPendingUpdateDownload).
        recoverPendingUpdateDownload(activity);
    }

    private static String jsString(String s) {
        if (s == null) return "''";
        return "'" + s.replace("\\", "\\\\").replace("'", "\\'").replace("\n", " ") + "'";
    }

    private void callJs(String script) {
        try {
            MainActivity a = activityRef.get();
            if (a != null) a.callJs(script);
        } catch (Exception ignored) {
            // A bridge callback must never kill the process.
        }
    }

    // ------------------------------------------------------------------
    // Online state. The bundled page is offline-first: bot / coach /
    // puzzles run from the APK, but Lichess puzzle fetches, Lichess
    // online play and Firebase sync still need the network. The web
    // side asks isOnline() before those calls (and to drive its
    // Online indicator) instead of guessing from a failed fetch.
    // ------------------------------------------------------------------

    /** True when the phone currently has a validated network path. */
    @JavascriptInterface
    public boolean isOnline() {
        try {
            MainActivity a = activityRef.get();
            if (a == null) return false;
            ConnectivityManager cm = (ConnectivityManager)
                    a.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Network n = cm.getActiveNetwork();
                if (n == null) return false;
                NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                return caps != null
                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            } else {
                @SuppressWarnings("deprecation")
                android.net.NetworkInfo info = cm.getActiveNetworkInfo();
                return info != null && info.isConnected();
            }
        } catch (Exception ignored) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // In-app updates (Flute v1.9.17 pattern). The bundled site cannot
    // update itself — a new web build reaches APK users only inside a
    // new APK. version.json on the live site is the source of truth;
    // the web side only calls downloadAndInstallApk after verifying
    // the file is reachable (HEAD 200 / ranged GET) and stays silent
    // when it is not (the APK-reachability gate). DownloadManager
    // does the download (system-managed, survives the app being
    // backgrounded); the system installer does the install, which
    // refuses a mismatched signature by itself — no own signature
    // check needed. HTTPS only. The web side never blocks boot on
    // this: every call here is async and every failure reports back
    // through __chaturangaApkUpdateResult instead of throwing.
    //
    // version.json (lives at the web repo root, next to index.html):
    //   {"versionCode":2859,"versionName":"28.59",
    //    "apkUrl":"https://suryansh9016-bot.github.io/chaturanga/chaturanga-latest.apk",
    //    "notes":"..."}
    // ------------------------------------------------------------------

    private static final String UPDATE_PREFS = "chaturanga_update";
    private static final String KEY_DOWNLOADED_VERSION = "downloaded_version_code";
    /** Flute 1.8.15 (BUG 3): the DownloadManager id + version of a
     *  download still in flight, persisted at enqueue time. A dynamic
     *  receiver dies with the process, so without this record a
     *  download that finished while the app was dead could never be
     *  offered for install (see recoverPendingUpdateDownload).
     *  Cleared once the download reaches a terminal state in
     *  handleDownloadComplete. */
    private static final String KEY_PENDING_DOWNLOAD_ID = "pending_download_id";
    private static final String KEY_PENDING_VERSION = "pending_version_code";
    private static final String APK_FILE_NAME = "chaturanga-latest.apk";
    private static final String FILE_PROVIDER_AUTHORITY = "com.chaturanga.app.fileprovider";

    private long updateDownloadId = -1;
    private int pendingUpdateVersionCode = 0;
    private BroadcastReceiver updateDownloadReceiver = null;

    /** Installed APK version, from BuildConfig (buildConfig = true
     *  in app/build.gradle). The web compares it with version.json. */
    @JavascriptInterface
    public int getVersionCode() {
        return BuildConfig.VERSION_CODE;
    }

    @JavascriptInterface
    public String getVersionName() {
        return BuildConfig.VERSION_NAME;
    }

    /** versionCode of an already-downloaded update APK, or 0 when
     *  none is downloaded (or the file is gone). The web offers
     *  "Install" instead of "Download & install" when this matches
     *  the latest versionCode. */
    @JavascriptInterface
    public int getDownloadedApkVersionCode() {
        try {
            MainActivity a = activityRef.get();
            if (a == null) return 0;
            int code = a.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE)
                    .getInt(KEY_DOWNLOADED_VERSION, 0);
            File f = downloadedApkFile(a);
            // v28.67: trust the file, not the pref. A stale/wrong
            // download (Pages lag served the previous APK while
            // version.json already said the new code) was recorded
            // as the new version; Install then handed the installer
            // a same/older APK, which just kicked the user back out
            // with no update and no explanation.
            int actual = archiveVersionCode(a, f);
            return (code > 0 && actual == code) ? code : 0;
        } catch (Exception ignored) {
            return 0;
        }
    }

    private File downloadedApkFile(Context ctx) {
        File dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        return dir == null ? null : new File(dir, APK_FILE_NAME);
    }

    /** versionCode inside an APK file, or 0 when it is missing,
     *  unreadable, or not Chaturanga at all. */
    private int archiveVersionCode(Context ctx, File apk) {
        try {
            if (apk == null || !apk.exists() || apk.length() == 0) return 0;
            PackageInfo info = ctx.getPackageManager()
                    .getPackageArchiveInfo(apk.getAbsolutePath(), 0);
            if (info == null || !"com.chaturanga.app".equals(info.packageName)) return 0;
            return info.versionCode;
        } catch (Exception ignored) {
            return 0;
        }
    }

    private boolean canInstall(Context ctx) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O
                || ctx.getPackageManager().canRequestPackageInstalls();
    }

    private void openInstallPermissionSettings(Context ctx) {
        try {
            Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + ctx.getPackageName()));
            settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(settings);
        } catch (Exception ignored) {
        }
    }

    /** Download the update APK and install it. Progress comes back
     *  through window.__chaturangaApkUpdateResult(json {stage,
     *  error?}). Stages: "downloading" | "downloaded" | "installing"
     *  | "failed" | "needs-permission". The unknown-sources gate is
     *  checked BEFORE downloading: on Android 8+ the install is
     *  refused without it, so downloading first would just waste
     *  the user's data. */
    @JavascriptInterface
    public void downloadAndInstallApk(final String url, final int versionCode) {
        if (url == null || !url.toLowerCase(Locale.US).startsWith("https://")) {
            sendUpdateResult("failed", "Only HTTPS downloads are allowed.");
            return;
        }
        MainActivity a = activityRef.get();
        if (a == null) {
            sendUpdateResult("failed", "Chaturanga is not running.");
            return;
        }
        pendingUpdateVersionCode = versionCode;
        a.runOnUiThread(() -> startApkDownload(a, url));
    }

    private void startApkDownload(MainActivity a, String url) {
        try {
            // v28.67: already-downloaded valid file = Install it,
            // never re-download over it. Re-enqueueing onto the same
            // destination made DownloadManager write a renamed copy
            // while Install kept opening the old file.
            File existing = downloadedApkFile(a);
            if (pendingUpdateVersionCode > 0
                    && archiveVersionCode(a, existing) == pendingUpdateVersionCode) {
                a.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE).edit()
                        .putInt(KEY_DOWNLOADED_VERSION, pendingUpdateVersionCode).apply();
                if (!canInstall(a)) {
                    sendUpdateResult("needs-permission", null);
                    openInstallPermissionSettings(a);
                    return;
                }
                if (fireInstallIntent(a)) sendUpdateResult("installing", null);
                else sendUpdateResult("downloaded", null);
                return;
            }
            // Wrong/stale file: remove it so the fresh download lands
            // at the exact path Install opens.
            if (existing != null && existing.exists()) {
                //noinspection ResultOfMethodCallIgnored
                existing.delete();
            }
            DownloadManager dm = (DownloadManager) a.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) {
                sendUpdateResult("failed", "Downloads are unavailable on this device.");
                return;
            }
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
            req.setTitle("Chaturanga update");
            req.setDescription("Downloading the latest Chaturanga");
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setDestinationInExternalFilesDir(a, Environment.DIRECTORY_DOWNLOADS, APK_FILE_NAME);
            req.setMimeType("application/vnd.android.package-archive");
            updateDownloadId = dm.enqueue(req);
            a.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE).edit()
                    .putLong(KEY_PENDING_DOWNLOAD_ID, updateDownloadId)
                    .putInt(KEY_PENDING_VERSION, pendingUpdateVersionCode).apply();
            registerUpdateReceiver(a.getApplicationContext());
            sendUpdateResult("downloading", null);
        } catch (Exception e) {
            sendUpdateResult("failed", e.getMessage() == null ? "Download failed." : e.getMessage());
        }
    }

    private void registerUpdateReceiver(final Context appCtx) {
        if (updateDownloadReceiver != null) return;
        updateDownloadReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                long id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1);
                if (id != updateDownloadId) return;
                unregisterUpdateReceiver(appCtx);
                handleDownloadComplete(appCtx, id);
            }
        };
        IntentFilter filter = new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE);
        try {
            // API 33+: dynamic receivers must declare an export flag.
            // The DownloadManager broadcast is a system broadcast, so
            // RECEIVER_NOT_EXPORTED is correct — it can still receive
            // broadcasts from the system and from this app.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appCtx.registerReceiver(updateDownloadReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                appCtx.registerReceiver(updateDownloadReceiver, filter);
            }
        } catch (Exception ignored) {
            updateDownloadReceiver = null;
        }
    }

    private void unregisterUpdateReceiver(Context ctx) {
        if (updateDownloadReceiver == null) return;
        try {
            ctx.unregisterReceiver(updateDownloadReceiver);
        } catch (Exception ignored) {
        }
        updateDownloadReceiver = null;
    }

    private void handleDownloadComplete(Context ctx, long id) {
        try {
            DownloadManager dm = (DownloadManager) ctx.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) {
                sendUpdateResult("failed", "Downloads are unavailable on this device.");
                return;
            }
            DownloadManager.Query query = new DownloadManager.Query().setFilterById(id);
            Cursor cursor = dm.query(query);
            int status = DownloadManager.STATUS_FAILED;
            if (cursor != null) {
                try {
                    if (cursor.moveToFirst()) {
                        status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                    }
                } finally {
                    cursor.close();
                }
            }
            if (status != DownloadManager.STATUS_SUCCESSFUL) {
                // Terminal state (failed / cancelled) — drop the
                // pending record so a later launch does not try to
                // recover a download that will never finish.
                ctx.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE).edit()
                        .remove(KEY_PENDING_DOWNLOAD_ID)
                        .remove(KEY_PENDING_VERSION).apply();
                sendUpdateResult("failed", "The download did not finish. Check your connection and try again.");
                return;
            }
            // Remember which version this file is, so a later boot can
            // offer "Install" without re-downloading. Via ctx (not the
            // activity): the activity may be gone by the time a
            // backgrounded download completes, and the prefs file is
            // the same either way. Clear the pending record too — this
            // download is done.
            // v28.67: verify the bytes that actually arrived. If the
            // server handed us a previous APK, say so in the app and
            // drop the file instead of letting the installer kick
            // the user out on a downgrade/same-version install.
            int actualCode = archiveVersionCode(ctx, downloadedApkFile(ctx));
            if (pendingUpdateVersionCode > 0 && actualCode != pendingUpdateVersionCode) {
                ctx.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE).edit()
                        .remove(KEY_PENDING_DOWNLOAD_ID)
                        .remove(KEY_PENDING_VERSION)
                        .remove(KEY_DOWNLOADED_VERSION).apply();
                File bad = downloadedApkFile(ctx);
                if (bad != null && bad.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    bad.delete();
                }
                sendUpdateResult("failed", "The downloaded file was not the new version yet. Wait a minute and tap update again.");
                return;
            }
            SharedPreferences prefs = ctx.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE);
            SharedPreferences.Editor ed = prefs.edit();
            if (pendingUpdateVersionCode > 0) {
                ed.putInt(KEY_DOWNLOADED_VERSION, pendingUpdateVersionCode);
            }
            ed.remove(KEY_PENDING_DOWNLOAD_ID).remove(KEY_PENDING_VERSION).apply();
            // Fire the installer only when the app is in the
            // foreground. From the background Android 10+ SILENTLY
            // drops startActivity() — no exception — so the old Flute
            // code reported "installing" while nothing opened, and
            // the web sat on "Opening installer…" with the button
            // disabled and no way back. Report "downloaded" instead:
            // the card then offers Install, which is a foreground
            // gesture and always works.
            if (!isAppInForeground(ctx)) {
                sendUpdateResult("downloaded", null);
                return;
            }
            if (!canInstall(ctx)) {
                sendUpdateResult("needs-permission", null);
                openInstallPermissionSettings(ctx);
            } else if (!fireInstallIntent(ctx)) {
                sendUpdateResult("downloaded", null);
            } else {
                sendUpdateResult("installing", null);
            }
        } catch (Exception e) {
            sendUpdateResult("failed", e.getMessage() == null ? "Download failed." : e.getMessage());
        }
    }

    /** Fire the system installer for an already-downloaded update
     *  (the "Install" button — a foreground user gesture). */
    @JavascriptInterface
    public void installDownloadedApk() {
        MainActivity a = activityRef.get();
        if (a == null) {
            sendUpdateResult("failed", "Chaturanga is not running.");
            return;
        }
        a.runOnUiThread(() -> {
            File apk = downloadedApkFile(a);
            int actual = archiveVersionCode(a, apk);
            if (actual <= BuildConfig.VERSION_CODE) {
                if (apk != null && apk.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    apk.delete();
                }
                a.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE).edit()
                        .remove(KEY_DOWNLOADED_VERSION).apply();
                sendUpdateResult("failed", "That downloaded file was not a newer version. Tap update to download it again.");
                return;
            }
            if (!canInstall(a)) {
                sendUpdateResult("needs-permission", null);
                openInstallPermissionSettings(a);
                return;
            }
            if (!fireInstallIntent(a)) {
                sendUpdateResult("failed", "Could not open the installer. The update is still downloaded — tap Install again.");
            } else {
                sendUpdateResult("installing", null);
            }
        });
    }

    /** ACTION_VIEW + FileProvider URI: the system installer opens
     *  and verifies the APK itself — a build signed with a different
     *  key is refused by Android, not by us. Returns false when the
     *  file is missing or the launch was refused. */
    @SuppressWarnings("deprecation")
    private boolean fireInstallIntent(Context ctx) {
        try {
            File apk = downloadedApkFile(ctx);
            if (apk == null || !apk.exists()) return false;
            Uri uri = FileProvider.getUriForFile(ctx, FILE_PROVIDER_AUTHORITY, apk);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            // Flute 1.8.15 (BUG 3): Android 11+ package visibility —
            // without the <queries> entry for this intent in the
            // manifest the system installer is invisible to the app,
            // so startActivity throws ActivityNotFoundException on
            // API 30+ (the user's phone). Check resolution first and
            // fail as "not fired": the caller then reports
            // "downloaded" and the card offers Install, instead of
            // the old silent loss. With the <queries> entry this
            // resolves on every installer.
            if (intent.resolveActivity(ctx.getPackageManager()) == null) return false;
            ctx.startActivity(intent);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    /** True only while our process has a resumed, visible activity.
     *  A foreground service alone does NOT count — Android 10+
     *  blocks activity launches from that state just the same. */
    private static boolean isAppInForeground(Context ctx) {
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return false;
            List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
            if (procs == null) return false;
            int pid = android.os.Process.myPid();
            for (ActivityManager.RunningAppProcessInfo p : procs) {
                if (p.pid == pid) {
                    return p.importance
                            == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /** Flute 1.8.15 (BUG 3): recover a download that outlived the
     *  process. Runs from the constructor (every cold start). If the
     *  persisted download finished while we were dead, record its
     *  version so the web offers Install; if it failed, drop the
     *  record; if it is still running, re-arm the completion receiver
     *  for that id — the old receiver died with the process and the
     *  broadcast would otherwise go nowhere. */
    private void recoverPendingUpdateDownload(MainActivity a) {
        try {
            SharedPreferences prefs = a.getSharedPreferences(UPDATE_PREFS, Context.MODE_PRIVATE);
            long id = prefs.getLong(KEY_PENDING_DOWNLOAD_ID, -1);
            int version = prefs.getInt(KEY_PENDING_VERSION, 0);
            if (id < 0) return;
            DownloadManager dm = (DownloadManager) a.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) return;
            Cursor cursor = dm.query(new DownloadManager.Query().setFilterById(id));
            int status = DownloadManager.STATUS_FAILED;
            if (cursor != null) {
                try {
                    if (cursor.moveToFirst()) {
                        status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                    }
                } finally {
                    cursor.close();
                }
            }
            SharedPreferences.Editor ed = prefs.edit();
            if (status == DownloadManager.STATUS_SUCCESSFUL) {
                if (version > 0) ed.putInt(KEY_DOWNLOADED_VERSION, version);
                ed.remove(KEY_PENDING_DOWNLOAD_ID).remove(KEY_PENDING_VERSION).apply();
            } else if (status == DownloadManager.STATUS_FAILED) {
                ed.remove(KEY_PENDING_DOWNLOAD_ID).remove(KEY_PENDING_VERSION).apply();
            } else {
                // Still running / pending / paused — re-arm the
                // receiver for this id (the old one died with the
                // process) so completion still fires the installer.
                updateDownloadId = id;
                pendingUpdateVersionCode = version;
                registerUpdateReceiver(a.getApplicationContext());
            }
        } catch (Exception ignored) {
            // A failed recovery must never block launch; the user can
            // just tap Download again.
        }
    }

    /** MainActivity.onStart nudge: if an update APK is downloaded but
     *  the install never fired (backgrounded completion, or the user
     *  cancelled the installer and came back), tell the web the file
     *  is ready so the card offers Install again instead of sitting
     *  on "Opening installer…" with a disabled button. No-op unless a
     *  downloaded version newer than the installed one is on disk. */
    void notifyDownloadedUpdateIfReady() {
        try {
            MainActivity a = activityRef.get();
            if (a == null) return;
            if (getDownloadedApkVersionCode() <= BuildConfig.VERSION_CODE) return;
            sendUpdateResult("downloaded", null);
        } catch (Exception ignored) {
        }
    }

    private void sendUpdateResult(String stage, String error) {
        try {
            JSONObject out = new JSONObject();
            out.put("stage", stage);
            if (error != null) out.put("error", error);
            callJs("window.__chaturangaApkUpdateResult && window.__chaturangaApkUpdateResult("
                    + jsString(out.toString()) + ")");
        } catch (Exception ignored) {
        }
    }
}
