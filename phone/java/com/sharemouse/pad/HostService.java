package com.sharemouse.pad;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/**
 * 被控模式的前台服务：切到游戏后进程仍要活着，否则 WebSocket 一断，
 * 手柄就没法注入了。通知栏点一下回到控制面板。
 */
public class HostService extends Service {

    private static final String CHANNEL = "smhost";
    private static final int NOTIFY_ID = 1;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        HostEngine.get(this).start();
        foreground();
    }

    @Override public int onStartCommand(Intent i, int flags, int startId) {
        HostEngine.get(this).start();
        return START_STICKY;
    }

    @Override public void onDestroy() {
        HostEngine.get(this).stop();
        super.onDestroy();
    }

    private void foreground() {
        try {
            NotificationManager nm =
                    (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26 && nm != null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL, "被控模式", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("手机控制手机的服务正在运行");
                nm.createNotificationChannel(ch);
            }
            Intent open = new Intent(this, HostActivity.class);
            int flag = Build.VERSION.SDK_INT >= 23
                    ? PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
                    : PendingIntent.FLAG_UPDATE_CURRENT;
            PendingIntent pi = PendingIntent.getActivity(this, 0, open, flag);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, CHANNEL)
                    : new Notification.Builder(this);
            Notification n = b.setSmallIcon(android.R.drawable.stat_sys_upload_done)
                    .setContentTitle("ShareMouse 被控模式")
                    .setContentText("手柄手机扫码即可控制本机 · 点此打开控制面板")
                    .setContentIntent(pi)
                    .setOngoing(true)
                    .build();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFY_ID, n,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFY_ID, n);
            }
        } catch (Throwable ignored) {
            // 某些 ROM 对前台服务类型管得严：退化为普通服务，至少进程还活着
        }
    }
}
