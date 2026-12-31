package com.hhhj.mailnode.android;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import com.hhhj.mailnode.core.MailNodeEngine;

/**
 * Foreground service: keeps the node server reachable and polls the
 * mailbox in the background, notifying on new messages. Can be turned
 * off in Settings (backgroundNotify).
 */
public class PollService extends Service {
    private Thread worker;
    private volatile boolean running = false;

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        App app = (App) getApplication();
        MailNodeEngine engine = app.engine();
        if (!engine.isLoggedIn() || !engine.store().backgroundNotify) {
            stopSelf();
            return START_NOT_STICKY;
        }
        app.acquireMulticastLock();
        engine.startNodeServices();

        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 1, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(this, App.CHANNEL_NODE)
                .setSmallIcon(android.R.drawable.sym_action_email)
                .setContentTitle("邮聊 MailNode 节点运行中")
                .setContentText("公网节点+邮箱接收中 · " + engine.mqttStatus())
                .setOngoing(true)
                .setContentIntent(pi)
                .build();
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(1001, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(1001, notification);
            }
        } catch (Exception e) {
            stopSelf();
            return START_NOT_STICKY;
        }

        if (!running) {
            running = true;
            worker = new Thread(new Runnable() {
                public void run() { loop(); }
            }, "mailnode-poll-service");
            worker.setDaemon(true);
            worker.start();
        }
        return START_STICKY;
    }

    private void loop() {
        App app = (App) getApplication();
        MailNodeEngine engine = app.engine();
        while (running) {
            try {
                if (engine.isLoggedIn()) {
                    engine.pollInbox();
                }
            } catch (Exception ignored) {
                // Transient network/mail errors retry next cycle.
            }
            int seconds = Math.max(20, engine.store().pollSeconds);
            try {
                Thread.sleep(seconds * 1000L);
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    @Override
    public void onDestroy() {
        running = false;
        if (worker != null) worker.interrupt();
        super.onDestroy();
    }
}
