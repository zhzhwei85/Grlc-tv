package cn.grlctv.yn;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;
import java.io.ByteArrayOutputStream;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;

public final class ScreenMirrorService extends Service {
    private static final String ACTION_STOP="cn.grlctv.yn.SCREEN_MIRROR_STOP";
    private static final String EXTRA_RESULT_CODE="cn.grlctv.yn.SCREEN_MIRROR_RESULT_CODE";
    private static final String EXTRA_RESULT_DATA="cn.grlctv.yn.SCREEN_MIRROR_RESULT_DATA";
    private static final String CHANNEL="screen_mirror";
    private static final int NOTIFICATION=8090;
    private static final int MAX_WIDTH=960;
    private static final int MAX_HEIGHT=540;
    // 网页每 700ms 取一帧；等待上限低于该间隔，避免连续请求在 worker 线程里堆叠阻塞。
    private static final long FRAME_WAIT_MS=300L;
    private static WeakReference<ScreenMirrorService> instance=new WeakReference<>(null);

    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private HandlerThread imageThread;
    private Handler imageHandler;
    private final Object frameLock=new Object();
    private volatile byte[] latestFrame;
    private volatile boolean running;
    private long lastEncoded;
    // 复用编码缓冲：同屏期间每 100ms 一帧，避免每帧分配约 2MB 像素数组和位图。
    private int[] framePixels;
    private Bitmap frameBitmap;
    private ByteArrayOutputStream frameOutput;

    @Override public IBinder onBind(Intent intent){return null;}

    @Override public void onCreate(){
        super.onCreate();
        instance=new WeakReference<>(this);
        startForeground(NOTIFICATION,notification());
    }

    @Override public int onStartCommand(Intent intent,int flags,int startId){
        if(intent!=null&&ACTION_STOP.equals(intent.getAction())){stopSelf();return START_NOT_STICKY;}
        if(projection!=null){broadcastState();return START_NOT_STICKY;}
        int resultCode=intent==null?-1:intent.getIntExtra(EXTRA_RESULT_CODE,-1);
        Intent data=intent==null?null:intent.getParcelableExtra(EXTRA_RESULT_DATA);
        if(resultCode!=android.app.Activity.RESULT_OK||data==null){stopSelf();return START_NOT_STICKY;}
        try{
            MediaProjectionManager manager=(MediaProjectionManager)getSystemService(MEDIA_PROJECTION_SERVICE);
            projection=manager.getMediaProjection(resultCode,data);
            if(projection==null)throw new IllegalStateException("projection");
            projection.registerCallback(new MediaProjection.Callback(){
                @Override public void onStop(){stopSelf();}
            },imageHandler());
            createDisplay();
            running=true;
            broadcastState();
            return START_NOT_STICKY;
        }catch(RuntimeException ignored){
            stopSelf();
            return START_NOT_STICKY;
        }
    }

    private void createDisplay(){
        Point size=screenSize();
        int sourceWidth=size.x,sourceHeight=size.y;
        double scale=Math.min(1d,Math.min((double)MAX_WIDTH/sourceWidth,(double)MAX_HEIGHT/sourceHeight));
        int width=Math.max(2,((int)Math.round(sourceWidth*scale))&~1);
        int height=Math.max(2,((int)Math.round(sourceHeight*scale))&~1);
        reader=ImageReader.newInstance(width,height,android.graphics.PixelFormat.RGBA_8888,2);
        reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener(){
            @Override public void onImageAvailable(ImageReader source){encodeLatest(source);}
        },imageHandler());
        DisplayManager manager=(DisplayManager)getSystemService(DISPLAY_SERVICE);
        int density=Math.max(1,Math.round(getResources().getDisplayMetrics().densityDpi*(float)scale));
        Surface surface=reader.getSurface();
        try{
            display=(VirtualDisplay)DisplayManager.class.getMethod("createVirtualDisplay",
                    String.class,int.class,int.class,int.class,int.class,Surface.class,
                    VirtualDisplay.Callback.class,Handler.class).invoke(manager,"脱岗TV 同屏",width,height,
                    density,DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,surface,null,imageHandler());
        }catch(NoSuchMethodException ignored){
            display=manager.createVirtualDisplay("脱岗TV 同屏",width,height,density,surface,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,null,imageHandler());
        }catch(java.lang.reflect.InvocationTargetException e){
            Throwable cause=e.getCause();if(cause instanceof RuntimeException)throw (RuntimeException)cause;
            throw new IllegalStateException(cause);
        }catch(IllegalAccessException e){throw new IllegalStateException(e);}
        if(display==null)throw new IllegalStateException("display");
    }

    private Point screenSize(){
        WindowManager windows=(WindowManager)getSystemService(WINDOW_SERVICE);
        Display display=windows==null?null:windows.getDefaultDisplay();
        Point size=new Point();
        if(display!=null){
            try{display.getRealSize(size);}catch(RuntimeException ignored){}
        }
        if(size.x<=0||size.y<=0){
            size.x=getResources().getDisplayMetrics().widthPixels;
            size.y=getResources().getDisplayMetrics().heightPixels;
        }
        if(size.x<=0)size.x=1920;
        if(size.y<=0)size.y=1080;
        return size;
    }

    private Handler imageHandler(){
        if(imageThread==null||!imageThread.isAlive()){
            imageThread=new HandlerThread("脱岗TV 同屏画面");
            imageThread.start();
            imageHandler=new Handler(imageThread.getLooper());
        }
        return imageHandler;
    }

    private void encodeLatest(ImageReader source){
        Image image=null;
        try{
            image=source.acquireLatestImage();
            if(image==null)return;
            long now=SystemClock.uptimeMillis();
            if(now-lastEncoded<100)return;
            lastEncoded=now;
            int width=image.getWidth(),height=image.getHeight();
            Image.Plane plane=image.getPlanes()[0];
            ByteBuffer buffer=plane.getBuffer();
            int pixelStride=plane.getPixelStride(),rowStride=plane.getRowStride();
            if(pixelStride!=4)return;
            // 画布尺寸变化时重建缓冲；否则整帧复用同一块像素数组、位图和字节流。
            if(framePixels==null||framePixels.length!=width*height||frameBitmap==null||frameBitmap.isRecycled()){
                if(frameBitmap!=null&&!frameBitmap.isRecycled())frameBitmap.recycle();
                framePixels=new int[width*height];
                frameBitmap=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888);
                frameOutput=new ByteArrayOutputStream();
            }
            // 整帧只用局部引用：onDestroy 在另一线程清空字段时不会打断正在编码的这一帧。
            int[] pixels=framePixels;Bitmap bitmap=frameBitmap;ByteArrayOutputStream output=frameOutput;
            for(int y=0;y<height;y++){
                int row=y*rowStride;
                for(int x=0;x<width;x++)pixels[y*width+x]=buffer.getInt(row+x*pixelStride);
            }
            bitmap.setPixels(pixels,0,width,0,0,width,height);
            output.reset();
            if(!bitmap.compress(Bitmap.CompressFormat.JPEG,55,output))return;
            byte[] frame=output.toByteArray();   // 复制成独立字节数组，读取方拿到的帧不会被下一帧覆盖
            synchronized(frameLock){latestFrame=frame;frameLock.notifyAll();}
        }catch(RuntimeException ignored){
        }finally{
            if(image!=null)image.close();
        }
    }

    static byte[] frame(){
        ScreenMirrorService service=instance.get();
        if(service==null)return null;
        long end=SystemClock.uptimeMillis()+FRAME_WAIT_MS;
        synchronized(service.frameLock){
            while(service.latestFrame==null&&service.running){
                long left=end-SystemClock.uptimeMillis();
                if(left<=0)break;
                try{service.frameLock.wait(left);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();break;}
            }
            return service.latestFrame;
        }
    }

    static boolean running(){ScreenMirrorService service=instance.get();return service!=null&&service.running;}

    static boolean supported(Context context){
        try{
            MediaProjectionManager manager=(MediaProjectionManager)context.getSystemService(MEDIA_PROJECTION_SERVICE);
            if(manager==null)return false;
            android.content.ComponentName component=manager.createScreenCaptureIntent().resolveActivity(context.getPackageManager());
            if(component==null)return false;
            android.content.pm.ActivityInfo activity=context.getPackageManager().getActivityInfo(component,0);
            if(activity.packageName==null)return false;
            context.getPackageManager().getPackageInfo(activity.packageName,0);
            return true;
        }catch(Exception ignored){return false;}
    }

    static void start(Context context,int resultCode,Intent data){
        Intent intent=new Intent(context,ScreenMirrorService.class)
                .putExtra(EXTRA_RESULT_CODE,resultCode)
                .putExtra(EXTRA_RESULT_DATA,data);
        if(Build.VERSION.SDK_INT>=26)context.startForegroundService(intent);
        else context.startService(intent);
    }

    static void stop(Context context){try{context.stopService(new Intent(context,ScreenMirrorService.class));}catch(RuntimeException ignored){}}

    @Override public void onTaskRemoved(Intent rootIntent){stopSelf();}

    @Override public void onDestroy(){
        running=false;
        if(display!=null){display.release();display=null;}
        if(reader!=null){reader.close();reader=null;}
        if(projection!=null){projection.stop();projection=null;}
        if(imageHandler!=null)imageHandler.removeCallbacksAndMessages(null);
        if(imageThread!=null){imageThread.quitSafely();imageThread=null;imageHandler=null;}
        synchronized(frameLock){latestFrame=null;frameLock.notifyAll();}
        // 线程已退出，缓冲不再被写入；位图与字节流交给 GC，正在编码的最后一帧仍可安全完成。
        framePixels=null;frameBitmap=null;frameOutput=null;
        broadcastState();
        if(instance.get()==this)instance.clear();
        super.onDestroy();
    }

    private Notification notification(){
        NotificationManager manager=(NotificationManager)getSystemService(NOTIFICATION_SERVICE);
        if(Build.VERSION.SDK_INT>=26&&manager.getNotificationChannel(CHANNEL)==null){
            NotificationChannel channel=new NotificationChannel(CHANNEL,"同屏触控",NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("把当前电视画面发送到同一局域网内的手机或电脑。");
            channel.setShowBadge(false);
            manager.createNotificationChannel(channel);
        }
        Intent open=new Intent(this,MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent content=PendingIntent.getActivity(this,0,open,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
        Intent stop=new Intent(this,ScreenMirrorService.class).setAction(ACTION_STOP);
        PendingIntent action=PendingIntent.getService(this,1,stop,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder=Build.VERSION.SDK_INT>=26?new Notification.Builder(this,CHANNEL):new Notification.Builder(this);
        return builder.setSmallIcon(R.drawable.app_icon).setContentTitle("脱岗TV 同屏触控")
                .setContentText("画面仅发送到当前局域网。点击可停止。")
                .setContentIntent(content).addAction(0,"停止同屏",action).setOngoing(true).setOnlyAlertOnce(true).build();
    }

    private static void broadcastState(){
        Context context=instance.get();
        if(context==null)return;
        context.sendBroadcast(new Intent(LanService.ACTION_STATE).setPackage(context.getPackageName())
                .putExtra("running",LanService.isRunning()));
    }
}
