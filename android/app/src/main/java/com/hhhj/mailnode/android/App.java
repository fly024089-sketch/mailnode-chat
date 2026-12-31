package com.hhhj.mailnode.android;

import android.app.Application;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Build;

import android.app.Notification;

import com.hhhj.mailnode.core.MailNodeEngine;
import com.hhhj.mailnode.core.Models;

import java.io.File;

/** Holds the shared engine; routes new-message events to UI or notifications. */
public class App extends Application {
    public static final String CHANNEL_MESSAGES = "mailnode_messages";
    public static final String CHANNEL_NODE = "mailnode_node";

    private MailNodeEngine engine;
    private WifiManager.MulticastLock multicastLock;
    volatile boolean activityVisible = false;
    volatile Runnable uiRefresh;

    @Override
    public void onCreate() {
        super.onCreate();
        createChannels();
        engine = new MailNodeEngine(new File(getFilesDir(), "mailnode.json"));
        engine.setPlatform("Android", Build.MODEL);
        engine.setListener(new MailNodeEngine.Listener() {
            public void onMessagesChanged() { notifyUi(); }
            public void onPeersChanged() { notifyUi(); }
            public void onNewIncoming(Models.Message message) {
                notifyUi();
                if (!activityVisible && engine.store().backgroundNotify) {
                    showMessageNotification(message);
                }
            }
            public void onStatus(String status) { notifyUi(); }
        });
        if (engine.isLoggedIn()) {
            acquireMulticastLock();
            engine.startNodeServices();
        }
    }

    public MailNodeEngine engine() { return engine; }

    private void notifyUi() {
        Runnable r = uiRefresh;
        if (r != null) r.run();
    }

    void acquireMulticastLock() {
        try {
            if (multicastLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    multicastLock = wm.createMulticastLock("mailnode-discovery");
                    multicastLock.setReferenceCounted(false);
                }
            }
            if (multicastLock != null && !multicastLock.isHeld()) {
                multicastLock.acquire();
            }
        } catch (Exception ignored) {
        }
    }

    private void createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL_MESSAGES, "新消息", NotificationManager.IMPORTANCE_HIGH));
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL_NODE, "节点运行", NotificationManager.IMPORTANCE_LOW));
    }

    private void showMessageNotification(Models.Message message) {
        try {
            Models.Contact c = engine.store().contacts.get(message.peerEmail);
            String title = c == null ? message.peerEmail : c.displayName();
            Intent intent = new Intent(this, MainActivity.class);
            intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pi = PendingIntent.getActivity(this, 0, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder builder =
                    new Notification.Builder(this, CHANNEL_MESSAGES)
                            .setSmallIcon(android.R.drawable.sym_action_email)
                            .setContentTitle(title)
                            .setContentText(message.body)
                            .setStyle(new Notification.BigTextStyle()
                                    .bigText(message.body))
                            .setAutoCancel(true)
                            .setContentIntent(pi);
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify((int) (System.currentTimeMillis() % 100000), builder.build());
            }
        } catch (Exception ignored) {
        }
    }
}
