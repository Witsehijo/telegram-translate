package org.telegram.messenger;

import android.app.Activity;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.LaunchActivity;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;

/**
 * TransGram's own updates, from the repo's "latest" release. The build workflow puts update.json next to the APK:
 * its build number is compared with the one compiled into this app. State is only touched on the UI thread.
 */
public class WitseUpdate {

    private static final String RELEASE = "https://github.com/Witsehijo/telegram-translate/releases/download/latest/";
    /** The workflow's run number; 0 in builds made elsewhere, which never offer updates. */
    public static final int BUILD = BuildConfig.WITSE_BUILD;

    public static final int UP_TO_DATE = 0, AVAILABLE = 1, FAILED = 2;

    private static final long CHECK_INTERVAL = 30 * 60 * 1000L;
    private static final int JOB_ID = 74210, NOTIFICATION_ID = 74210;
    private static final int MAX_JSON = 256 * 1024;

    private static class Info {
        final int build;
        final long size;
        final String sha256, changes;
        final String telegram; // the Telegram version the build is based on; empty in older releases

        Info(String json) throws Exception {
            JSONObject o = new JSONObject(json);
            build = o.getInt("build");
            size = o.getLong("size");
            sha256 = o.getString("sha256");
            telegram = o.optString("telegram");
            StringBuilder sb = new StringBuilder();
            JSONArray list = o.optJSONArray("changes");
            for (int i = 0; list != null && i < list.length(); i++) sb.append(i == 0 ? "" : "\n").append("• ").append(list.getString(i));
            changes = sb.toString();
        }
    }

    private static class Download {
        volatile boolean cancelled;
    }

    private static boolean loaded;
    private static Info latest;
    private static long lastCheck;
    private static Download download; // null when nothing is downloading
    private static float progress;
    private static boolean installOnResume;

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("witse_update", Context.MODE_PRIVATE);
    }

    private static void load() {
        if (loaded) return;
        loaded = true;
        String saved = prefs().getString("latest", null);
        if (saved != null) {
            try {
                latest = new Info(saved);
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
        if (!isAvailable()) deleteFiles(); // the APK this build was installed from
    }

    // ---- state, for the bar and the settings ----

    public static boolean isAvailable() {
        load();
        return BUILD > 0 && latest != null && latest.build > BUILD;
    }

    public static int availableBuild() {
        return isAvailable() ? latest.build : 0;
    }

    public static boolean isDownloading() {
        return download != null;
    }

    public static float getProgress() {
        return progress;
    }

    /** The downloaded and verified APK of the available build, or null. */
    public static File getFile() {
        if (!isAvailable()) return null;
        File f = new File(dir(), "TransGram-" + latest.build + ".apk");
        return f.exists() ? f : null;
    }

    private static File dir() {
        File d = new File(ApplicationLoader.applicationContext.getFilesDir(), "cache/update"); // served by provider_paths.xml
        d.mkdirs();
        return d;
    }

    private static void deleteFiles() {
        File[] files = dir().listFiles();
        if (files != null) for (File f : files) f.delete();
    }

    private static void changed() {
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateAvailable);
    }

    // ---- checking ----

    /** Called each time the app comes to the front. */
    public static void onResume() {
        if (BUILD <= 0) return;
        load();
        schedule();
        final Activity activity = LaunchActivity.instance;
        if (installOnResume && getFile() != null && canInstall()) {
            install(activity);
            return;
        }
        if (Math.abs(System.currentTimeMillis() - lastCheck) >= CHECK_INTERVAL) {
            check(result -> announce());
        } else {
            announce();
        }
    }

    /** The popup, once for every new build. After "Later" the bar under the chat list stays. */
    private static void announce() {
        if (!isAvailable() || isDownloading() || ApplicationLoader.mainInterfacePaused) return;
        NotificationManagerCompat.from(ApplicationLoader.applicationContext).cancel(NOTIFICATION_ID);
        if (prefs().getInt("announced", 0) >= latest.build) return;
        showPopup(LaunchActivity.instance);
    }

    public static void check(Utilities.Callback<Integer> done) {
        load();
        new Thread(() -> {
            String json = null;
            Info info = null;
            try {
                json = fetchInfo();
                info = new Info(json);
            } catch (Exception e) {
                FileLog.e(e);
            }
            final String finalJson = json;
            final Info finalInfo = info;
            AndroidUtilities.runOnUIThread(() -> {
                if (finalInfo != null) {
                    lastCheck = System.currentTimeMillis();
                    setLatest(finalJson, finalInfo);
                }
                if (done != null) done.run(finalInfo == null ? FAILED : isAvailable() ? AVAILABLE : UP_TO_DATE);
            });
        }, "witse-update-check").start();
    }

    private static void setLatest(String json, Info info) {
        final boolean same = latest != null && latest.build == info.build;
        latest = info;
        prefs().edit().putString("latest", json).apply();
        if (!same) changed();
    }

    private static HttpURLConnection open(String file) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(RELEASE + file).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setUseCaches(false);
        final int code = c.getResponseCode();
        if (code != 200) {
            c.disconnect();
            throw new IOException("HTTP " + code + " for " + file);
        }
        return c;
    }

    private static String fetchInfo() throws IOException {
        HttpURLConnection c = open("update.json");
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) != -1; ) {
                out.write(buf, 0, n);
                if (out.size() > MAX_JSON) throw new IOException("update.json is too big");
            }
            return out.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    /** "Update" on a message this version can't show. False in builds made elsewhere: Telegram's own button goes on. */
    public static boolean checkFromCard() {
        if (BUILD <= 0) return false;
        if (isDownloading()) {
            message("The update is being downloaded.");
            return true;
        }
        check(result -> {
            if (result == AVAILABLE) {
                showPopup(LaunchActivity.instance);
            } else if (result == UP_TO_DATE) {
                message("You have the newest TransGram (Telegram " + BuildVars.BUILD_VERSION_STRING + "). This message needs a newer Telegram version. You'll get a notification when TransGram has it.");
            } else {
                message("Couldn't check for updates. Check your connection and try again.");
            }
        });
        return true;
    }

    /** The Telegram version the update brings, or null when it's the same as this build's. */
    private static String newTelegram() {
        return latest == null || latest.telegram.isEmpty() || latest.telegram.equals(BuildVars.BUILD_VERSION_STRING) ? null : latest.telegram;
    }

    // ---- downloading ----

    public static void startDownload() {
        if (isDownloading() || !isAvailable()) return;
        if (getFile() != null) {
            install(LaunchActivity.instance);
            return;
        }
        final Download d = download = new Download();
        progress = 0;
        changed();
        new Thread(() -> {
            String error = null;
            try {
                // read again: the release may have been replaced since the last check
                final String json = fetchInfo();
                final Info info = new Info(json);
                final File dir = dir();
                deleteFiles(); // older builds and cancelled downloads
                final File tmp = File.createTempFile("download", ".tmp", dir);
                try {
                    fetchApk(d, info, tmp);
                    if (!d.cancelled) {
                        if (!tmp.renameTo(new File(dir, "TransGram-" + info.build + ".apk"))) throw new IOException("Can't save the APK");
                        AndroidUtilities.runOnUIThread(() -> setLatest(json, info));
                    }
                } finally {
                    tmp.delete();
                }
            } catch (Exception e) {
                FileLog.e(e);
                error = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            }
            final String finalError = error;
            AndroidUtilities.runOnUIThread(() -> {
                if (download != d) return; // cancelled
                download = null;
                changed();
                if (finalError != null) {
                    message("The update couldn't be downloaded. Check your connection and try again.\n\n" + finalError);
                } else if (ApplicationLoader.mainInterfacePaused) {
                    installOnResume = true;
                } else {
                    install(LaunchActivity.instance);
                }
            });
        }, "witse-update-download").start();
    }

    private static void fetchApk(Download d, Info info, File to) throws Exception {
        final MessageDigest sha = MessageDigest.getInstance("SHA-256");
        final HttpURLConnection c = open("TransGram.apk");
        try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            int shown = 0;
            for (int n; !d.cancelled && (n = in.read(buf)) != -1; ) {
                out.write(buf, 0, n);
                sha.update(buf, 0, n);
                total += n;
                if (total > info.size) break; // a different file; the checksum below refuses it
                final int percent = (int) (total * 100 / info.size);
                if (percent != shown) {
                    shown = percent;
                    AndroidUtilities.runOnUIThread(() -> {
                        if (download != d) return;
                        progress = percent / 100f;
                        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.appUpdateLoading);
                    });
                }
            }
        } finally {
            c.disconnect();
        }
        if (!d.cancelled && !Utilities.bytesToHex(sha.digest()).equalsIgnoreCase(info.sha256)) {
            throw new IOException("The file doesn't match the release.");
        }
    }

    public static void cancelDownload() {
        if (download == null) return;
        download.cancelled = true;
        download = null;
        changed();
    }

    // ---- installing ----

    private static boolean canInstall() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O || ApplicationLoader.applicationContext.getPackageManager().canRequestPackageInstalls();
    }

    /** Opens Android's installer, or first asks for the "install unknown apps" permission and goes on when the user comes back. */
    public static void install(Activity activity) {
        final File file = getFile();
        if (file == null || activity == null || activity.isFinishing()) return;
        installOnResume = !canInstall();
        try {
            AndroidUtilities.openForView(file, "TransGram.apk", "application/vnd.android.package-archive", activity, null, false);
        } catch (Exception e) {
            FileLog.e(e);
            message("Android's installer couldn't be opened.");
        }
    }

    // ---- popup and notification ----

    public static void showPopup(Activity activity) {
        if (activity == null || activity.isFinishing() || !isAvailable()) return;
        prefs().edit().putInt("announced", latest.build).apply();
        final boolean ready = getFile() != null;
        AlertDialog.Builder b = new AlertDialog.Builder(activity);
        b.setTitle(newTelegram() != null ? "New Telegram version: " + newTelegram() : "TransGram update");
        b.setMessage("Build " + latest.build + " is available (" + AndroidUtilities.formatFileSize(latest.size) + "). You have build " + BUILD + "."
            + (latest.changes.isEmpty() ? "" : "\n\nWhat's new:\n" + latest.changes));
        b.setPositiveButton(ready ? "Install" : "Update now", (d, w) -> startDownload());
        b.setNegativeButton("Later", null);
        try {
            b.show();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static void message(String text) {
        final Activity activity = LaunchActivity.instance;
        if (activity == null || activity.isFinishing() || ApplicationLoader.mainInterfacePaused) return;
        try {
            new AlertDialog.Builder(activity).setTitle("TransGram update").setMessage(text).setPositiveButton("OK", null).show();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static void schedule() {
        try {
            final Context context = ApplicationLoader.applicationContext;
            final JobScheduler scheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            for (JobInfo job : scheduler.getAllPendingJobs()) if (job.getId() == JOB_ID) return;
            scheduler.schedule(new JobInfo.Builder(JOB_ID, new ComponentName(context, CheckJob.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(6 * 60 * 60 * 1000L)
                .setPersisted(true)
                .build());
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /** Looks for an update a few times a day while the app is closed, and notifies once for every new build. */
    public static class CheckJob extends JobService {
        @Override
        public boolean onStartJob(JobParameters params) {
            check(result -> {
                if (result == AVAILABLE && ApplicationLoader.mainInterfacePaused) showNotification();
                jobFinished(params, false);
            });
            return true;
        }

        @Override
        public boolean onStopJob(JobParameters params) {
            return false; // the next period tries again
        }
    }

    private static void showNotification() {
        if (prefs().getInt("notified", 0) >= latest.build || prefs().getInt("announced", 0) >= latest.build) return;
        try {
            final Context context = ApplicationLoader.applicationContext;
            NotificationsController.checkOtherNotificationsChannel();
            final Intent open = new Intent(context, LaunchActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, new NotificationCompat.Builder(context, NotificationsController.OTHER_NOTIFICATIONS_CHANNEL)
                .setSmallIcon(R.drawable.notification)
                .setContentTitle(newTelegram() != null ? "TransGram now has Telegram " + newTelegram() : "TransGram update available")
                .setContentText("Build " + latest.build + ". Tap to update.")
                .setContentIntent(PendingIntent.getActivity(context, NOTIFICATION_ID, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                .setAutoCancel(true)
                .build());
            prefs().edit().putInt("notified", latest.build).apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }
}
