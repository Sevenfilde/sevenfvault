package com.muse.sevenfvault;

import android.app.*;
import android.content.*;
import android.os.*;

/** Background cloud upload: foreground service (dataSync) that keeps the
 *  process — and the in-memory unlocked session — alive after the user
 *  leaves the app, until the pending-upload queue drains.
 *
 *  Security boundary: the master password never leaves memory and is never
 *  persisted for this. If the vault is locked or the process was killed,
 *  the service cannot upload; it records that status and stops, and the
 *  on-disk pending queue uploads after the next unlock. Failures retry
 *  with backoff (30s, 2min, 5min) while the session stays unlocked. */
public class UploadService extends Service {
    private static final String CHANNEL = "bg_upload";
    private static final int NOTIF_ID = 71;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private int attempts = 0;
    private boolean running = false;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(NOTIF_ID, notification("正在后台上传到云端…"));
        if (!running) { running = true; attempt(); }
        return START_NOT_STICKY;
    }

    private void attempt() {
        Runnable runner = MainActivity.backgroundUploadRunner;
        if (runner == null) {
            setStatus("后台上传待解锁后继续");
            stopSelf();
            return;
        }
        attempts++;
        MainActivity.backgroundUploadDone = () -> handler.postDelayed(this::checkDone, 500);
        setStatus("后台上传中");
        runner.run();
        // Safety net if the sync callback never fires.
        handler.postDelayed(this::checkDone, 120_000);
    }

    private void checkDone() {
        if (!running) return;
        String json = getSharedPreferences("sevenfvault", MODE_PRIVATE)
            .getString("syncStateJson", "");
        boolean pending = hasPending(json, "pendingUploads")
            || hasPending(json, "pendingDeletions")
            || hasPending(json, "pendingTotpUploads")
            || hasPending(json, "pendingTotpDeletions");
        if (!pending) {
            setStatus("");
            running = false;
            stopForeground(true);
            stopSelf();
            return;
        }
        if (attempts >= 4) {
            setStatus("后台上传未完成，待下次解锁补传");
            running = false;
            stopForeground(true);
            stopSelf();
            return;
        }
        long delay = attempts == 1 ? 30_000 : attempts == 2 ? 120_000 : 300_000;
        setStatus("后台上传重试中");
        handler.postDelayed(this::attempt, delay);
    }

    /** True when the persisted sync-state JSON holds a non-empty queue
     *  map under {@code key} (entry and TOTP queues alike). */
    static boolean hasPending(String json, String key) {
        return json != null && json.contains("\"" + key + "\"")
            && !json.contains("\"" + key + "\":{}")
            && !json.contains("\"" + key + "\": {}");
    }

    private void setStatus(String s) {
        getSharedPreferences("sevenfvault", MODE_PRIVATE).edit()
            .putString("bgUploadStatus", s).apply();
    }

    private Notification notification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            nm.createNotificationChannel(new NotificationChannel(
                CHANNEL, "后台上传", NotificationManager.IMPORTANCE_LOW));
        }
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(this, CHANNEL)
            : new Notification.Builder(this);
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return b.setContentTitle("SevenfVault")
            .setContentText(text)
            .setSmallIcon(getResources().getIdentifier("ic_cloud", "drawable", getPackageName()))
            .setContentIntent(pi)
            .setOngoing(true)
            .build();
    }

    @Override public void onDestroy() {
        running = false;
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
