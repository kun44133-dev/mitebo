package cn.mitebo.iot;

import android.content.Context;
import android.content.pm.PackageInfo;

import java.util.Calendar;

final class AppExpiryPolicy {
    private static final int VALID_YEARS_AFTER_UPDATE = 2;

    private AppExpiryPolicy() {
    }

    static boolean isExpired(Context context) {
        long expiresAt = expiresAt(context);
        return expiresAt > 0L && System.currentTimeMillis() > expiresAt;
    }

    static long expiresAt(Context context) {
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            long updatedAt = info.lastUpdateTime > 0L ? info.lastUpdateTime : info.firstInstallTime;
            if (updatedAt <= 0L) {
                return 0L;
            }
            Calendar expiry = Calendar.getInstance();
            expiry.setTimeInMillis(updatedAt);
            expiry.add(Calendar.YEAR, VALID_YEARS_AFTER_UPDATE);
            return expiry.getTimeInMillis();
        } catch (Exception ignored) {
            return 0L;
        }
    }
}
