package cn.mitebo.iot;

import android.app.AlarmManager;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Build;

import org.json.JSONObject;

import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

public class MonthlyUpdateReceiver extends BroadcastReceiver {
    static final String ACTION_MONTHLY_CHECK = "cn.mitebo.iot.action.MONTHLY_UPDATE_CHECK";
    static final String ACTION_UPDATE_AVAILABLE = "cn.mitebo.iot.action.UPDATE_AVAILABLE";
    static final String EXTRA_OPEN_UPDATE = "open_monthly_update";

    private static final String PREFS = "mitebo_iot";
    private static final String PREF_LAST_CHECK_MONTH = "monthly_update_last_check_month";
    private static final String PREF_AVAILABLE_VERSION = "monthly_update_available_version";
    private static final String RELEASE_API =
            "https://api.github.com/repos/kun44133-dev/mitebo/releases/latest";
    private static final String[] RELEASE_METADATA_URLS = {
            "https://ghfast.top/" + RELEASE_API,
            "https://gh.llkk.cc/" + RELEASE_API,
            "https://gh-proxy.com/" + RELEASE_API,
            RELEASE_API
    };
    private static final String UPDATE_CHANNEL_ID = "app_updates";
    private static final int UPDATE_NOTIFICATION_ID = 1101;
    private static final int UPDATE_JOB_ID = 1102;
    private static final int MAX_RELEASE_RESPONSE_BYTES = 1024 * 1024;

    @Override
    public void onReceive(Context context, Intent intent) {
        scheduleNext(context);
        if (intent == null || !ACTION_MONTHLY_CHECK.equals(intent.getAction())) {
            return;
        }
        scheduleBackgroundCheck(context);
    }

    static void scheduleNext(Context context) {
        AlarmManager manager = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (manager == null) {
            return;
        }
        Calendar now = Calendar.getInstance();
        Calendar next = Calendar.getInstance();
        next.set(Calendar.DAY_OF_MONTH, 1);
        next.set(Calendar.HOUR_OF_DAY, 9);
        next.set(Calendar.MINUTE, 0);
        next.set(Calendar.SECOND, 0);
        next.set(Calendar.MILLISECOND, 0);
        if (!next.after(now)) {
            next.add(Calendar.MONTH, 1);
        }
        PendingIntent operation = PendingIntent.getBroadcast(
                context,
                0,
                new Intent(context, MonthlyUpdateReceiver.class).setAction(ACTION_MONTHLY_CHECK),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
        manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.getTimeInMillis(), operation);
    }

    static boolean shouldCheckInForeground(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return availableVersion(context).length() > 0
                || !currentMonthKey().equals(prefs.getString(PREF_LAST_CHECK_MONTH, ""));
    }

    private static void scheduleBackgroundCheck(Context context) {
        JobScheduler scheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (scheduler == null) {
            return;
        }
        JobInfo job = new JobInfo.Builder(
                UPDATE_JOB_ID,
                new ComponentName(context, MonthlyUpdateJobService.class)
        ).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).build();
        scheduler.schedule(job);
    }

    static void markChecked(Context context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(PREF_LAST_CHECK_MONTH, currentMonthKey())
                .remove(PREF_AVAILABLE_VERSION)
                .apply();
    }

    private static String availableVersion(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(PREF_AVAILABLE_VERSION, "");
    }

    static void checkInBackground(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (currentMonthKey().equals(prefs.getString(PREF_LAST_CHECK_MONTH, ""))) {
            return;
        }
        String latestVersion = fetchLatestVersion();
        if (latestVersion.length() == 0) {
            return;
        }
        prefs.edit().putString(PREF_LAST_CHECK_MONTH, currentMonthKey()).apply();
        if (compareVersions(latestVersion, installedVersion(context)) <= 0) {
            prefs.edit().remove(PREF_AVAILABLE_VERSION).apply();
            return;
        }
        prefs.edit().putString(PREF_AVAILABLE_VERSION, latestVersion).apply();
        context.sendBroadcast(new Intent(ACTION_UPDATE_AVAILABLE).setPackage(context.getPackageName()));
        showUpdateNotification(context, latestVersion);
    }

    private static String fetchLatestVersion() {
        for (String metadataUrl : RELEASE_METADATA_URLS) {
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) new URL(metadataUrl).openConnection();
                connection.setConnectTimeout(12000);
                connection.setReadTimeout(12000);
                connection.setRequestProperty("Accept", "application/vnd.github+json");
                connection.setRequestProperty("User-Agent", "Mitebo-Android-Updater");
                int responseCode = connection.getResponseCode();
                if (responseCode < 200 || responseCode >= 300) {
                    continue;
                }
                String body = ResponseSizeLimiter.readUtf8(
                        connection,
                        connection.getInputStream(),
                        MAX_RELEASE_RESPONSE_BYTES
                );
                String version = new JSONObject(body).optString("tag_name").replaceFirst("^[vV]", "");
                if (version.length() > 0) {
                    return version;
                }
            } catch (Exception ignored) {
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }
        }
        return "";
    }

    private static void showUpdateNotification(Context context, String version) {
        NotificationManager manager =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(
                    UPDATE_CHANNEL_ID,
                    "应用更新",
                    NotificationManager.IMPORTANCE_HIGH
            );
            channel.setDescription("发现新版应用时提醒");
            manager.createNotificationChannel(channel);
        }
        Intent openIntent = new Intent(context, MainActivity.class)
                .putExtra(EXTRA_OPEN_UPDATE, true)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(
                context,
                1,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
        android.app.Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new android.app.Notification.Builder(context, UPDATE_CHANNEL_ID)
                : new android.app.Notification.Builder(context);
        builder.setSmallIcon(R.drawable.ic_settings)
                .setContentTitle("发现新版本 " + version)
                .setContentText("点击查看更新内容并安装")
                .setContentIntent(contentIntent)
                .setAutoCancel(true);
        manager.notify(UPDATE_NOTIFICATION_ID, builder.build());
    }

    private static String installedVersion(Context context) {
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return info.versionName == null ? "" : info.versionName;
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String currentMonthKey() {
        return new SimpleDateFormat("yyyy-MM", Locale.ROOT).format(new Date());
    }

    private static int compareVersions(String left, String right) {
        String[] leftParts = left == null ? new String[0] : left.split("\\.");
        String[] rightParts = right == null ? new String[0] : right.split("\\.");
        int count = Math.max(leftParts.length, rightParts.length);
        for (int i = 0; i < count; i++) {
            int leftValue = i < leftParts.length ? integerPrefix(leftParts[i]) : 0;
            int rightValue = i < rightParts.length ? integerPrefix(rightParts[i]) : 0;
            if (leftValue != rightValue) {
                return leftValue < rightValue ? -1 : 1;
            }
        }
        return 0;
    }

    private static int integerPrefix(String value) {
        if (value == null) {
            return 0;
        }
        String digits = value.replaceFirst("^(\\d+).*$", "$1");
        if (!digits.matches("\\d+")) {
            return 0;
        }
        try {
            return Integer.parseInt(digits);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }
}
