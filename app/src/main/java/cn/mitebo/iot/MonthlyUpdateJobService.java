package cn.mitebo.iot;

import android.app.job.JobParameters;
import android.app.job.JobService;

public class MonthlyUpdateJobService extends JobService {
    private volatile boolean stopped;

    @Override
    public boolean onStartJob(JobParameters params) {
        stopped = false;
        new Thread(() -> {
            try {
                MonthlyUpdateReceiver.checkInBackground(getApplicationContext());
            } finally {
                if (!stopped) {
                    jobFinished(params, false);
                }
            }
        }, "monthly-update-job").start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        stopped = true;
        return true;
    }
}
