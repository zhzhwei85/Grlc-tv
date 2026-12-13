package cn.grlctv.yn;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import java.text.DecimalFormat;
import org.json.JSONObject;
import java.lang.ref.WeakReference;

public final class LanService extends Service {
    public static final String ACTION_MEDIA = "cn.grlctv.yn.LAN_MEDIA";
    public static final String ACTION_MEDIA_ERROR = "cn.grlctv.yn.LAN_MEDIA_ERROR";
    public static final String ACTION_SETTINGS = "cn.grlctv.yn.LAN_SETTINGS";
    public static final String ACTION_CACHE = "cn.grlctv.yn.LAN_CACHE";
    public static final String ACTION_STATE = "cn.grlctv.yn.LAN_STATE";
    public static final String EXTRA_KEYS = "keys";
    public static final String EXTRA_MESSAGE = "message";
    private static final String CHANNEL = "lan_service";
    private static final int NOTIFICATION = 8089;
    private static WeakReference<LanService> instance = new WeakReference<>(null);
    private LanBackend backend;
    private WifiManager.MulticastLock multicastLock;

    private final Handler progressHandler = new Handler(Looper.getMainLooper());
    private boolean transferNotificationVisible;
    private final Runnable progressTick = new Runnable() {
        @Override public void run() {
            JSONObject progress = backend == null ? null : backend.transferNotification();
            if (progress != null) {
                transferNotificationVisible = true;
                ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(NOTIFICATION, notification(progress));
            } else if (transferNotificationVisible) {
                transferNotificationVisible = false;
                ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(NOTIFICATION, notification(null));
            }
            progressHandler.postDelayed(this, 700);
        }
    };

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        instance = new WeakReference<>(this);
        acquireMulticast();
        startForeground(NOTIFICATION, notification());
        backend = new LanBackend(this);
        if (!backend.startServer()) {
            backend = null;
            android.widget.Toast.makeText(this, "局域网端口 8089 被占用，服务未启动。", android.widget.Toast.LENGTH_LONG).show();
            broadcastState(false);
            stopSelf();
        } else broadcastState(true);
        progressHandler.post(progressTick);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "stop".equals(intent.getAction())) {
            LanPreferences.set(this, LanPreferences.SERVICE, false);
            shutdown();
            return START_NOT_STICKY;
        }
        if (!LanPreferences.service(this)) { shutdown(); return START_NOT_STICKY; }
        if (backend == null) backend = new LanBackend(this);
        if (!backend.serverRunning() && !backend.startServer()) {
            backend = null;
            android.widget.Toast.makeText(this, "局域网端口 8089 被占用，服务未启动。", android.widget.Toast.LENGTH_LONG).show();
            broadcastState(false);
            stopSelf();
            return START_NOT_STICKY;
        }
        backend.syncDlna();
        startForeground(NOTIFICATION, notification());
        broadcastState(true);
        return START_NOT_STICKY;
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        if (!LanPreferences.background(this)) stopSelf();
    }

    @Override public void onDestroy() {
        progressHandler.removeCallbacks(progressTick);
        if (backend != null) backend.stopServer();
        backend = null;
        releaseMulticast();
        broadcastState(false);   // 先发停止状态：广播函数依赖 instance 作为 context，清空后就发不出去了
        if (instance.get() == this) instance.clear();
        super.onDestroy();
    }

    private void shutdown() {
        if (backend != null) backend.stopServer();
        backend = null;
        releaseMulticast();
        stopForeground(true);
        stopSelf();
    }

    /** Wi-Fi drops multicast datagrams for apps without a held MulticastLock, which hides the
     *  renderer from M-SEARCH discovery. Best effort: firmware without Wi-Fi still gets Ethernet. */
    private void acquireMulticast() {
        if (multicastLock != null) return;
        try {
            WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wifi == null) return;
            WifiManager.MulticastLock lock = wifi.createMulticastLock("grlc-dlna");
            lock.setReferenceCounted(false);
            lock.acquire();
            multicastLock = lock;
        } catch (RuntimeException ignored) {}
    }

    private void releaseMulticast() {
        WifiManager.MulticastLock lock = multicastLock;
        multicastLock = null;
        if (lock == null) return;
        try { if (lock.isHeld()) lock.release(); } catch (RuntimeException ignored) {}
    }

    static boolean start(Context context) {
        if (!LanPreferences.service(context)) return false;
        try {
            Intent intent = new Intent(context, LanService.class);
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent);
            else context.startService(intent);
            return true;
        } catch (RuntimeException ignored) { return false; }
    }

    static void pause(Context context) {
        try { context.stopService(new Intent(context, LanService.class)); }
        catch (RuntimeException ignored) {}
    }

    static void stop(Context context) {
        LanPreferences.set(context, LanPreferences.SERVICE, false);
        try { context.stopService(new Intent(context, LanService.class)); }
        catch (RuntimeException ignored) {}
    }

    static void restart(Context context) {
        LanPreferences.set(context, LanPreferences.SERVICE, true);
        start(context);
    }

    static void sync(Context context) {
        LanService service = instance.get();
        if (service != null && service.backend != null) service.backend.syncDlna();
        else if (LanPreferences.service(context)) start(context);
    }

    static boolean isRunning() {
        LanService service = instance.get();
        return service != null && service.backend != null && service.backend.serverRunning();
    }

    static void broadcastState(boolean running) {
        Context context = instance.get();
        if (context == null) return;
        context.sendBroadcast(new Intent(ACTION_STATE).setPackage(context.getPackageName()).putExtra("running", running));
    }

    private Notification notification() { return notification(null); }

    private Notification notification(JSONObject progress) {
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && manager.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, "局域网控制", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("固定 8089，保持局域网设置、控制和文件传送。");
            channel.setShowBadge(false);
            manager.createNotificationChannel(channel);
        }
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        builder.setSmallIcon(R.drawable.app_icon).setContentTitle("脱岗TV 局域网服务")
            .setContentIntent(content).setOngoing(true).setOnlyAlertOnce(true);
        if (progress != null) {
            long copied=progress.optLong("copied"),total=progress.optLong("total");
            int percent=total>0?(int)Math.min(100,copied*100/total):0;
            String file=decimal(copied)+(total>0?" / "+decimal(total):"");
            builder.setContentTitle("局域网文件传输 · "+percent+"%")
                .setContentText("第 "+(progress.optInt("fileIndex")+1)+" / "+Math.max(1,progress.optInt("fileCount"))+" 项 · "+file)
                .setProgress(100,percent,total<=0);
        } else builder.setContentText("8089 · " + (LanPreferences.background(this) ? "后台保持" : "前台保持"));
        return builder.build();
    }

    private static String decimal(long bytes) {
        if(bytes<1024)return bytes+" B";
        String[] units={"KB","MB","GB","TB"};
        double value=bytes;int unit=0;
        while(value>=1024&&unit<units.length-1){value/=1024;unit++;}
        return new DecimalFormat(value>=10?"0":"0.0").format(value)+" "+units[unit-1];
    }
}
