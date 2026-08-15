package com.oai.frameloopcaster;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;

/**
 * Small foreground-service shell which keeps the in-process FFmpeg/HTTP pipeline alive when the
 * activity opens the folder picker or goes to the background. StreamController remains the owner
 * of the actual pipeline and explicitly stops this service with the cast.
 */
public final class CastingKeepAliveService extends Service {
    private static final String CHANNEL_ID = "frame_loop_casting";
    private static final int NOTIFICATION_ID = 7103;
    private static final String ACTION_UPDATE = "com.oai.frameloopcaster.UPDATE_CAST_STATUS";
    private static final String ACTION_STOP = "com.oai.frameloopcaster.STOP_CAST";
    private static final String EXTRA_STATUS = "status";
    private static volatile boolean running;

    static void startOrUpdate(Context context, String status) {
        Intent intent = new Intent(context, CastingKeepAliveService.class)
                .setAction(ACTION_UPDATE)
                .putExtra(EXTRA_STATUS, status);
        if (running) context.startService(intent);
        else context.startForegroundService(intent);
    }

    static void stopService(Context context) {
        context.stopService(new Intent(context, CastingKeepAliveService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        running = true;
        NotificationManager manager = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "Frame Loop casting", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Keeps the current TV cast running");
        manager.createNotificationChannel(channel);
    }

    @Override
    public void onDestroy() {
        running = false;
        super.onDestroy();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            FrameLoopApplication app = (FrameLoopApplication) getApplication();
            app.streamController().stop();
            return START_NOT_STICKY;
        }
        String status = intent == null ? null : intent.getStringExtra(EXTRA_STATUS);
        startForeground(NOTIFICATION_ID, notification(
                status == null || status.isBlank() ? "Casting to TV" : status));
        return START_NOT_STICKY;
    }

    private Notification notification(String status) {
        Intent openIntent = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent open = PendingIntent.getActivity(this, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stopIntent = new Intent(this, CastingKeepAliveService.class).setAction(ACTION_STOP);
        PendingIntent stop = PendingIntent.getService(this, 1, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("Frame Loop Caster")
                .setContentText(status)
                .setContentIntent(open)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_pause, "Stop casting", stop).build())
                .build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
