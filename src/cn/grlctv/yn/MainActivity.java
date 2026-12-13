package cn.grlctv.yn;

import android.app.*;
import android.animation.*;
import android.content.*;
import android.content.pm.*;
import android.graphics.*;
import android.graphics.drawable.*;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.projection.MediaProjectionManager;
import android.net.*;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import android.view.animation.*;
import android.widget.*;
import java.text.SimpleDateFormat;
import java.io.File;
import java.io.FileDescriptor;
import java.io.InputStream;
import java.io.PrintWriter;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

/** An offline, remote-first home screen with optional user-authorized LAN control. */
public final class MainActivity extends Activity {
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    /** 天气与图片解码不能排在有大量包名查询的 loader 后面。 */
    private final ExecutorService weatherLoader = Executors.newFixedThreadPool(2);
    private final ExecutorService wallpaperLoader = Executors.newSingleThreadExecutor();
    private final ExecutorService saverLoader = Executors.newSingleThreadExecutor();
    /** 导入（我的壁纸 / U 盘拷贝）专用线程：一次可以拷几百 MB，不能和应用发现、天气、壁纸解码
     *  共用 loader——一次大导入会把屏保翻页和首页刷新全卡住。 */
    private final ExecutorService importer = Executors.newSingleThreadExecutor();
    /** 网络壁纸与网络视频的下载走自己的线程：一条视频几百兆，占住了不能拖累解码与页面。
     *  两条线程，图片清单不必等一条视频下完。 */
    private final ExecutorService puller = Executors.newFixedThreadPool(2);
    private volatile boolean pullingBing,pullingVideo;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ArrayList<App> apps = new ArrayList<>();
    /** Icons and banners already decoded: a resume re-reads the package list but does not decode them again. */
    private final Map<String,App> appCache = new ConcurrentHashMap<>();
    /** App-page banners are the expensive part (320×180 ARGB); keep a small LRU instead of one per installed app. */
    private final LinkedHashMap<String,Bitmap> bannerCache = new LinkedHashMap<String,Bitmap>(16,.75f,true){
        @Override protected boolean removeEldestEntry(java.util.Map.Entry<String,Bitmap> eldest){return size()>48;}
    };
    private final Set<String> bannerPending=Collections.newSetFromMap(new ConcurrentHashMap<String,Boolean>());
    private volatile boolean appsDirty,loading;
    private volatile int appDiscoveryGeneration;
    private final ArrayList<View> tabs = new ArrayList<>();
    private final ArrayList<Tile> tiles = new ArrayList<>();
    private final Set<Art> appArts = Collections.newSetFromMap(new WeakHashMap<Art,Boolean>());
    /** Package picked up from the app menu: direction keys move it until OK. */
    private String movingApp;
    private static final int REQ_UNINSTALL = 901;
    /** Asking to read the photo/video index for 我的壁纸 → 从本机或 U 盘添加. */
    private static final int REQ_MEDIA = 902;
    /** The system's own file picker, for drives the folder browser cannot list. */
    private static final int REQ_OPEN = 903;
    private static final int REQ_SCREEN_MIRROR = 906;
    /** LAN HTTP, SSDP and background lifetime are owned by LanService. */
    private boolean uploading;
    /** 上传面板的防抖重建（600 ms 内收到的多个文件合并成一次 mediaScreen()）。 */
    private final Runnable[] uploadRefresh=new Runnable[1];
    /** Idle screen saver (脱岗TV's own, not the system's): any key closes it. */
    private FrameLayout screenSaver;
    /** While the saver is up, the Home clock row is parked inside it (设置 → 外观 → 屏保时钟). */
    private boolean saverClock;
    private MediaPlayer saverPlayer;
    private int saverFailures;
    private Bitmap saverReady;
    private String saverReadyKey,saverDecodingKey,saverFirstChecked;
    private WallItem saverDecodingItem;
    private FrameLayout saverDecodingSaver;
    private List<WallItem> saverDecodingItems;
    private int saverDecodingIndex=-2,saverDecodeToken;
    private View saverPhotoView;
    private Bitmap saverPhotoBitmap;
    private TextView saverCaption;
    private SurfaceView saverVideoView;
    /** 网络切换监听：视频只在私网下载，所以切回内网那一下要立刻补一轮，而不是等下一次节流。 */
    private ConnectivityManager.NetworkCallback netWatcher;
    private boolean wasLan=true;
    private static final long CHROME_IDLE_MS=10000L;
    private static final long CLOCK_IDLE_MS=180000L;
    private static final long PAGE_IDLE_MS=180000L;
    private long lastInput = SystemClock.uptimeMillis();
    private boolean homeChromeIdleHidden,clockIdleHidden;
    private SharedPreferences prefs;
    private SonicFeedback sonic;
    private HouseWidgets houseWidgets;
    private FrameLayout root, content, hero;
    private final ArrayList<Animator> pageAnimations=new ArrayList<>();
    private View sceneryShade;
    private Wallpaper wallpaper;
    private TextView heroTitle, heroDescription, clock, clockDate, clockHoliday;
    private Verse heroPoem;
    /** Connection state beside the clock: Wi-Fi, Ethernet or offline. */
    private Glyph networkGlyph, settingsGlyph;
    private String heroKey="";
    private boolean heroAppRow;
    private boolean holdGreeting;
    private ScrollView scroll;
    private int gridHeight;
    private LinearLayout rows;
    private String page = "home", selectedPackage = "com.google.android.youtube.tv";
    /** Set when 脱岗TV is opened; cleared by the first key press. Focus starts on the 首页 tab, not on an app tile. */
    private boolean landingHome = true;
    private volatile JSONObject lastHome;
    private View sceneVeil;
    private TextView brand;
    private boolean sceneTransition;
    /** A bright photo is the wallpaper: text and glyphs turn dark and glass turns white. */
    private boolean light;
    private FrameLayout tabBar;
    /** The clock block, three rows top left: date and weekday, the time, then the festival (festival days only).
     *  The tab bar floats through the middle, so the date is squeezed to stay clear of it. */
    private LinearLayout clockRow;
    /** 时钟里的两行天气：第一城市（主城市）和第二城市（weather2_city），各一个开关。 */
    private TextView clockWeather1, clockWeather2;
    /** 城市选择器被“第二城市 · 手动”打开时为真：选中后写入 weather2_city 而非 weather_city_id。 */
    private boolean pickSecondCity;
    private long lastNetworkCheck;
    private float fittedWidth=-1;
    private long dayCached=Long.MIN_VALUE;
    private String dayLine="",dayFestival="";
    /** House Control TV is installed and enabled: only then does Home show the scenes and the 3D home. */
    private boolean house;
    /** Home pages of widgets chosen in Settings (WidgetBoard); homePage is the page shown, kept across rebuilds. */
    private WidgetBoard board;
    private int homePage;
    /** Home's app row shows six at a time; Up/Down turns these pages and homeRowPage is the one showing. */
    private int homeRowPage;
    private final ArrayList<LinearLayout> homePages=new ArrayList<>();
    private TextView homePager;
    /** Installed apps by package, replaced as a whole on each discovery: widgets read it from their own threads. */
    private volatile Map<String,App> appIndex=Collections.emptyMap();
    private static final String HOUSE_CONTROL="dev.housecontrol.tv";
    private final BroadcastReceiver packages=new BroadcastReceiver(){
        @Override public void onReceive(Context context,Intent intent){
            Uri data=intent.getData();if(data==null)return;
            String pkg=data.getSchemeSpecificPart();
            // An update removes and re-adds the package, so its decoded icon must not be reused.
            if(!HOUSE_CONTROL.equals(pkg)){
                appDiscoveryGeneration++;appCache.remove(pkg);bannerCache.remove(pkg);appsDirty=true;
                if(started)handler.post(MainActivity.this::discover);
                return;
            }
            // Only the final state of House Control matters.
            if(Intent.ACTION_PACKAGE_REMOVED.equals(intent.getAction())&&intent.getBooleanExtra(Intent.EXTRA_REPLACING,false))return;
            syncHouse();
        }
    };
    private final BroadcastReceiver lanReceiver=new BroadcastReceiver(){
        @Override public void onReceive(Context context,Intent intent){
            String action=intent==null?null:intent.getAction();
            if(LanService.ACTION_MEDIA.equals(action)){
                received++;
                if(uploadRefresh[0]!=null)handler.removeCallbacks(uploadRefresh[0]);
                uploadRefresh[0]=()->{uploadRefresh[0]=null;refreshMediaPanel();};
                handler.postDelayed(uploadRefresh[0],600);
            }else if(LanService.ACTION_MEDIA_ERROR.equals(action)){
                String text=intent.getStringExtra(LanService.EXTRA_MESSAGE);
                if(text!=null&&!text.isEmpty())Toast.makeText(MainActivity.this,text,Toast.LENGTH_LONG).show();
            }else if(LanService.ACTION_SETTINGS.equals(action)){
                String[] raw=intent.getStringArrayExtra(LanService.EXTRA_KEYS);
                if(raw!=null)applyLanSettings(new HashSet<>(Arrays.asList(raw)));
            }else if(LanService.ACTION_CACHE.equals(action)){
                String operation=intent.getStringExtra("action"),id=intent.getStringExtra("id");
                String[] clip=lanClipById(id);
                if(clip!=null&&wallpaper!=null&&wallpaper.videoFile!=null&&wallpaper.videoFile.equals(WallSource.aerialFile(MainActivity.this,clip))){wallpaper.closeVideo();wallpaper.frame=null;}
                if("clear_cache".equals(operation)&&wallpaper!=null){wallpaper.closeVideo();wallpaper.frame=null;}
                if(clip!=null)badClips.remove(WallSource.aerialFile(MainActivity.this,clip).getPath());
                wpPool=null;if(wallpaper!=null)wallpaper.syncFrame();
                if(page.equals("settings")&&overlay==null)showPage("settings",false);
            }else if(LanService.ACTION_STATE.equals(action)){
                uploading=intent.getBooleanExtra("running",false)&&LanPreferences.service(MainActivity.this);
                if(overlay==mediaPanel)refreshMediaPanel();
                if(overlay!=null&&"grlc.control".equals(overlay.getTag()))controlScreen();
            }
        }
    };
    private boolean loaded, started, homeGreeting=true;
    private float unit = 1f;
    private int lastDirectionX=1, lastDirectionY=0;
    private String heroPackage="";
    private final android.view.animation.Interpolator ease = new PathInterpolator(.22f,1f,.36f,1f);
    private final android.view.animation.Interpolator drift = new PathInterpolator(.2f,.72f,.25f,1f);
    private final android.view.animation.Interpolator spring = t -> {
        if(t>=1)return 1;
        double time=t*.42,frequency=25,damping=.72;
        double damped=frequency*Math.sqrt(1-damping*damping);
        return (float)(1-Math.exp(-damping*frequency*time)*(Math.cos(damped*time)+damping*frequency/damped*Math.sin(damped*time)));
    };
    private final SimpleDateFormat clockFormat = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());
    private final SimpleDateFormat dateFormat = new SimpleDateFormat("M/d EEE", Locale.CHINA);
    private final Runnable clockTick = new Runnable() {
        public void run() {
            if (!started) return;
            if (clock != null) clock.setText(clockFormat.format(new Date()));
            String day = today();
            if (clockDate != null && !day.contentEquals(clockDate.getText())) {
                clockDate.setText(day);
                String festival = festivalToday();
                if (clockHoliday != null) {
                    clockHoliday.setText(festival);
                    clockHoliday.setVisibility(festival.isEmpty() || clock == null || clock.getVisibility() != View.VISIBLE ? View.GONE : View.VISIBLE);
                }
                fittedWidth = -1;   // 跨天：日期和节日行都可能变宽变窄，下一次可见时重排一遍
            }
            // 秒针的字串每秒都变，但数字等宽，量出来的宽度不变；宽度没变就不必重量重排。
            if (clock != null && clock.getVisibility() == View.VISIBLE) {
                float width = clock.getPaint().measureText(clock.getText().toString());
                if (width != fittedWidth) { fittedWidth = width; fitClockRows(); }
            }
            // 连接图标仍按墙钟每 15 秒刷新一次：时钟降频后不能让它跟着变成几分钟一次，
            // 因为应用页也看得见这个小图标。
            long now=SystemClock.uptimeMillis();
            if(now-lastNetworkCheck>=15000){lastNetworkCheck=now;updateNetwork();}
            // 秒针只在字真的在屏上时每秒走。应用页、设置页和没开时钟的屏保都把它藏起来，
            // 那时每秒唤醒主线程只是白烧电；时钟重新可见时会由 tickClockNow 立刻对齐。
            handler.postDelayed(this, clock == null || clock.getVisibility() != View.VISIBLE ? 15000 : 1000);
        }
    };
    /** 让时钟立刻走到当前秒并回到 1 秒节奏；从 15 秒档切回可见时用，避免秒数停在上一次刷新。 */
    private void tickClockNow(){ handler.removeCallbacks(clockTick); clockTick.run(); }
    private static final String[] FIRST = {"com.google.android.youtube.tv", "com.netflix.ninja", "com.amazon.amazonvideo.livingroom", "com.disney.disneyplus", "com.spotify.tv.android", "com.google.android.youtube.tvmusic"};

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("grlc", MODE_PRIVATE);
        // QA preview only: shows a photo without saving it, so the render path can be checked from a screenshot.
        String preview=getIntent().getStringExtra("grlc.preview_photo");
        if(preview!=null){File photo=new File(preview);if(photo.isFile())qaPhoto=photo;}
        // The layout is drawn on a 960×540 canvas. Scaling by width alone made anything wider than 16:9
        // (21:9 boxes, short viewports) taller than the screen, so the bottom rows fell off it; the min keeps
        // 16:9 and narrower screens exactly the size they have always been.
        android.util.DisplayMetrics dm=getResources().getDisplayMetrics();
        unit = Math.min(dm.widthPixels/960f, dm.heightPixels/540f);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        sonic=new SonicFeedback(this);
        // One-time default, kept under its original key so existing installs migrate once to the first photo.
        if(!prefs.getBoolean("silver_default",false))SettingSchema.edit(prefs).putInt("wallpaper",0).putBoolean("silver_default",true).apply();
        light=themeLight();
        house=houseInstalled();
        IntentFilter filter=new IntentFilter();filter.addAction(Intent.ACTION_PACKAGE_ADDED);filter.addAction(Intent.ACTION_PACKAGE_REMOVED);filter.addAction(Intent.ACTION_PACKAGE_CHANGED);filter.addDataScheme("package");
        registerReceiver(packages,filter);
        IntentFilter lanFilter=new IntentFilter();lanFilter.addAction(LanService.ACTION_MEDIA);lanFilter.addAction(LanService.ACTION_MEDIA_ERROR);lanFilter.addAction(LanService.ACTION_SETTINGS);lanFilter.addAction(LanService.ACTION_CACHE);lanFilter.addAction(LanService.ACTION_STATE);registerReceiver(lanReceiver,lanFilter);
        createShell();
        discover();
        qaPage(getIntent());
    }

    /** QA: am start -n cn.grlctv.yn/.MainActivity --es grlc.page support|wallpaper|holidays opens that page for a
     *  screenshot, so the TV (or an emulator) is never driven with key events. */
    private void qaPage(Intent intent){
        if(intent==null)return;
        String want=intent.getStringExtra("grlc.page");
        if("support".equals(want))root.postDelayed(this::supportScreen,900);
        else if("wallpaper".equals(want))root.postDelayed(this::mediaScreen,900);
        else if("holidays".equals(want))root.postDelayed(this::holidayPreview,900);
    }

    @Override protected void onResume() {
        super.onResume();
        ControlBus.attach(this);
        started = true;
        wakeIdleUi();
        resetSceneTransition();
        handler.removeCallbacks(clockTick);
        handler.post(clockTick);
        scheduleIdleTick();   // 后台时停表，回前台重新按首页空闲粒度计
        if(loaded && page.equals("home")){selectedPackage="com.google.android.youtube.tv";showGreeting();landingHome=true;root.post(()->{holdGreeting=true;tabs.get(0).requestFocus();});}
        if (loaded && appsDirty) discover();
        followLocation();
        syncHouse();
        wallpaper.syncAmbient();
        if(page.equals("home"))wallpaper.syncFrame();else wallpaper.closeVideo();
        // 每天第一次进到桌面才补缓存；开机自启只决定是否打开应用，缓存仍由这里统一补。
        // 不能等 loaded（应用列表还没读完的那次 onResume 也是第一次进桌面）。
        if(page.equals("home")){dailyWallpaperPull();pullVideos();}
        watchNetwork();
        startUploadServer();
        if(overlay!=null&&"grlc.control".equals(overlay.getTag()))controlScreen();
        handler.post(()->{JSONObject remote=ControlBus.takePending(MainActivity.this);if(remote!=null)handleRemote(remote);});
        if(mediaPanel!=null&&overlay==mediaPanel){
            View focused=getCurrentFocus();Object tag=focused==null?null:focused.getTag();
            mediaScreen(tag==null?null:tag.toString());
        }
        refreshClockWeather();
        if(houseWidgets!=null)houseWidgets.setActive(board==null||board.onHouse());
        if(board!=null){board.setActive(true);board.refresh();}
        handler.removeCallbacks(nightCheck);nightCheck.run();   // 夜间模式：回前台先对一次时刻表
    }
    @Override protected void onPause() {
        super.onPause(); ControlBus.detach(this); if(!LanPreferences.background(this))LanService.pause(this); movingApp=null; hideSaver(); if(houseWidgets!=null)houseWidgets.setActive(false); if(board!=null)board.setActive(false); started = false; handler.removeCallbacks(clockTick); handler.removeCallbacks(idleTick); handler.removeCallbacks(nightCheck);
        if(!sceneTransition){content.animate().cancel();content.setAlpha(1);}
        for(Tile tile:tiles) tile.movement.snap();
        wallpaper.pauseAmbient();wallpaper.closeVideo();wallpaper.rest();
    }
    @Override public void onWindowFocusChanged(boolean focused) { super.onWindowFocusChanged(focused);if(wallpaper!=null){wallpaper.syncAmbient();wallpaper.syncFrame();} }
    @Override protected void onDestroy() {
        // 先收自己的回调与线程，再走 super：销毁瞬间排队的回调不能再跑。
        handler.removeCallbacksAndMessages(null); loader.shutdownNow(); weatherLoader.shutdownNow(); wallpaperLoader.shutdownNow(); saverLoader.shutdownNow(); importer.shutdownNow(); puller.shutdownNow(); thumbs.shutdownNow(); counts.shutdownNow();
        try{unregisterReceiver(packages);}catch(IllegalArgumentException ignored){} try{unregisterReceiver(lanReceiver);}catch(IllegalArgumentException ignored){} unwatchNetwork();
        if(wallpaper!=null){wallpaper.pauseAmbient();wallpaper.closeVideo();wallpaper.surfaceThread.quitSafely();}
        HouseWidgets.clearCache();appCache.clear();bannerCache.clear();apps.clear();
        if(sonic!=null)sonic.release();
        super.onDestroy();
    }
    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if(intent.hasExtra("grlc.preview_photo")){
            String preview=intent.getStringExtra("grlc.preview_photo");File photo=preview==null?null:new File(preview);
            if(photo!=null&&photo.isFile()){qaPhoto=photo;light=themeLight();paintChrome();wallpaper.update();}
        }else if(qaPhoto!=null){qaPhoto=null;light=themeLight();paintChrome();wallpaper.update();}
        String demo=intent.getStringExtra("grlc.demo");if(demo!=null){Promo.on=demo.equals("promo");if(Promo.on)Promo.start();board=null;homePage=0;showPage("home",true);} // board=null: start on the first page
        qaPage(intent); // a screenshot pass: no key events needed
        String inputs=intent.getStringExtra("grlc.inputs");if(inputs!=null){InputsWidget.demo=inputs.equals("demo");showPage(page,true);} // arrives while paused
        if (intent.hasCategory(Intent.CATEGORY_HOME)){selectedPackage="com.google.android.youtube.tv";if(started)homePage=0;showPage("home", true);} // Home pressed on Home: back to the first page
        // Tapping 脱岗TV's icon (or the TV bringing it back) must land on Home, not on whatever page was left open.
        boolean relaunch=intent.hasCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)||intent.hasCategory(Intent.CATEGORY_LAUNCHER);
        if(relaunch&&demo==null&&inputs==null)landOnHome();
    }

    /** Opening the launcher always shows Home on its first widget page, with the 首页 tab focused. */
    private void landOnHome(){
        if(overlay!=null)closeOverlay(false);
        wakeIdleUi();
        landingHome=true;
        if(page!=null&&page.equals("home")){
            if(board!=null)board.showPage(0);
        }else{
            homePage=0;
            showPage("home",false);
        }
        root.post(()->tabs.get(0).requestFocus());
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event){
        // The first key the viewer presses leaves the launch state: later page rebuilds focus their content normally.
        if(event.getAction()==KeyEvent.ACTION_DOWN){landingHome=false;wakeIdleUi();}
        return super.dispatchKeyEvent(event);
    }
    @Override public boolean dispatchTouchEvent(MotionEvent event){
        wakeIdleUi();
        return super.dispatchTouchEvent(event);
    }
    private void wakeIdleUi(){
        lastInput=SystemClock.uptimeMillis();
        if(homeChromeIdleHidden){homeChromeIdleHidden=false;applyHomeChromeIdle();}
        if(clockIdleHidden){clockIdleHidden=false;clockRow.setVisibility(View.VISIBLE);applyClockVisibility();}
        scheduleIdleTick();
    }
    private void scheduleIdleTick(){
        handler.removeCallbacks(idleTick);
        if(!started)return;
        if(screenSaver!=null||movingApp!=null||!hasWindowFocus()||(overlay!=null&&!page.equals("settings"))){
            handler.postDelayed(idleTick,15000L);return;
        }
        long idle=SystemClock.uptimeMillis()-lastInput;
        long next=Long.MAX_VALUE;
        int saverMinutes=prefs.getInt("ss_minutes",0);
        if(saverMinutes>0)next=saverMinutes*60000L;
        if(page.equals("home")){
            long chromeDelay=homeChromeIdleHidden?CHROME_IDLE_MS:Math.max(1000L,CHROME_IDLE_MS-idle);
            next=Math.min(next,chromeDelay);
            if(prefs.getBoolean("clock_idle_hide",true)&&!clockIdleHidden)next=Math.min(next,Math.max(1000L,CLOCK_IDLE_MS-idle));
            if(homeGlyphHasFocus())next=Math.min(next,PAGE_IDLE_MS);
        }else if(page.equals("settings")||page.equals("apps")){
            next=Math.min(next,PAGE_IDLE_MS);
        }
        long delay=next==Long.MAX_VALUE?15000L:Math.max(1000L,next-idle);
        handler.postDelayed(idleTick,delay);
        if(saverMinutes>0&&screenSaver==null&&saverMinutes*60000L-idle<=15000L)prepareSaverFirst();
    }
    private void applyHomeChromeIdle(){
        if(tabBar==null)return;
        boolean hidden=homeChromeIdleHidden&&page.equals("home")&&overlay==null&&screenSaver==null&&!chromeHidden;
        int visibility=hidden?View.INVISIBLE:View.VISIBLE;
        tabBar.setVisibility(visibility);networkGlyph.setVisibility(visibility);settingsGlyph.setVisibility(visibility);
        if(hero!=null)hero.setVisibility(visibility);
    }
    private boolean homeGlyphHasFocus(){
        View focused=getCurrentFocus();
        return networkGlyph!=null&&(focused==networkGlyph||focused==settingsGlyph);
    }
    @Override public void dump(String prefix,FileDescriptor fd,PrintWriter writer,String[] args) {
        super.dump(prefix,fd,writer,args);
        if(wallpaper!=null){
            writer.println(prefix+"Grlc ambient: running="+wallpaper.ambientRunning+" ticks="+wallpaper.ambientTicks+" seconds="+wallpaper.ambientSeconds+" style="+wallpaper.requestedStyle+" page="+page);
            writer.println(prefix+"Grlc wallpaper: file="+prefs.getString("wall_file","")+" light="+prefs.getBoolean("wall_light",false)
                +" customFile="+wallpaper.customFile
                +" photo="+(wallpaper.customScene==null?"null":wallpaper.customScene.getWidth()+"x"+wallpaper.customScene.getHeight())
                +" scene="+(wallpaper.sky.scene==null?"null":"set")
                +" ext="+wallExt()+" q="+WallSource.qualityLabel(this)+"/"+prefs.getString("vid_quality",WallSource.Q_AUTO)
                +" cap4k="+WallSource.hasHardwareHevc4K()+" video="+(wallpaper.videoName==null?"-":wallpaper.videoName)
                +" pulling="+(pullingBing||pullingVideo)+" bing="+WallSource.bingCount(this)+" cached="+WallSource.cachedAerials(this).size()
                +" bytes="+WallSource.cachedBytes(this)+" cap="+WallSource.capBytes(this)+" capRaw="+WallSource.capSetting(this)+" slots="+WallSource.slotCap(this)+" off="+WallSource.videoOff(this)
                +" src="+prefs.getString("wp_src","-")+" frame="+(wallpaper.frame==null?"null":wallpaper.frame.label)
                +" lan="+WallSource.onLan(this)+" rot="+WallSource.rotating(this));
        }
        writer.println(prefix+"Grlc clock weather: w1="+(clockWeather1==null?"null":clockWeather1.getText())
                +" w2="+(clockWeather2==null?"null":clockWeather2.getText())
                +" on1="+prefs.getBoolean("clock_w1",true)+" on2="+prefs.getBoolean("clock_w2",false)
                +" holHome="+prefs.getBoolean("clock_holiday",true)+" holSaver="+prefs.getBoolean("ss_holiday",true)
                +" city2="+prefs.getString("weather2_city","-"));
        View focused=getCurrentFocus();
        writer.println(prefix+"Grlc idle: page="+page+" idleMs="+(SystemClock.uptimeMillis()-lastInput)
                +" started="+started+" windowFocus="+hasWindowFocus()+" chromeHidden="+homeChromeIdleHidden
                +" clockHidden="+clockIdleHidden+" clockIdleSetting="+prefs.getBoolean("clock_idle_hide",true)
                +" saverMinutes="+prefs.getInt("ss_minutes",0)+" overlay="+(overlay!=null)+" saver="+(screenSaver!=null)
                +" movingApp="+movingApp+" manualChrome="+chromeHidden
                +" tabVis="+(tabBar==null?"null":tabBar.getVisibility())
                +" wifiVis="+(networkGlyph==null?"null":networkGlyph.getVisibility())
                +" gearVis="+(settingsGlyph==null?"null":settingsGlyph.getVisibility())
                +" heroVis="+(hero==null?"null":hero.getVisibility())
                +" clockRowVis="+(clockRow==null?"null":clockRow.getVisibility())
                +" clockVis="+(clock==null?"null":clock.getVisibility())
                +" focus="+(focused==null?"null":focused.getClass().getSimpleName()+"#"+focused.getId()));
    }
    private boolean houseInstalled(){try{return getPackageManager().getApplicationInfo(HOUSE_CONTROL,0).enabled;}catch(PackageManager.NameNotFoundException e){return false;}}
    /** Rebuilds Home when House Control TV is installed, removed, switched on or off. */
    private void syncHouse(){
        boolean now=houseInstalled();if(now==house)return;house=now;
        if(!now)lastHome=null;
        if(page.equals("home"))showPage("home",started);
    }
    private int px(float value) { return Math.round(value * unit); }
    private boolean motion() { return prefs.getBoolean("motion", true) && (Build.VERSION.SDK_INT<26||ValueAnimator.areAnimatorsEnabled()); }
    /** 设置 → 外观 → 诗歌: whether an app row's line is set as a vertical poem in the hero. */
    private boolean verseOn() { return prefs.getBoolean("verse", true); }
    private void sound() { if (prefs.getBoolean("sound", true)) sonic.open(); }
    private void navigationSound(int index) { if(prefs.getBoolean("sound",true))sonic.step((index%6)/5f,lastDirectionX+lastDirectionY); }
    private TextView text(String value, float size, int color, String family) {
        TextView view = new TextView(this);
        view.setText(value); view.setTextColor(color);
        view.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, px(size));
        view.setTypeface(Typeface.create(family, Typeface.NORMAL));
        view.setIncludeFontPadding(false);
        return view;
    }
    private FrameLayout.LayoutParams pos(float w, float h, float x, float y) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w < 0 ? (int)w : px(w), h < 0 ? (int)h : px(h));
        lp.leftMargin = px(x); lp.topMargin = px(y); return lp;
    }
    /** A TV list scroll that keeps the focused row fully visible, including while a key is held down. */
    private final class FocusScrollView extends ScrollView {
        private ViewTreeObserver.OnGlobalFocusChangeListener focusWatch;
        private ViewTreeObserver focusObserver;
        FocusScrollView(){super(MainActivity.this);setVerticalScrollBarEnabled(false);setOverScrollMode(View.OVER_SCROLL_NEVER);}
        @Override protected void onAttachedToWindow(){
            super.onAttachedToWindow();
            focusWatch=(oldFocus,newFocus)->{if(contains(newFocus))revealFocused();};
            focusObserver=getViewTreeObserver();focusObserver.addOnGlobalFocusChangeListener(focusWatch);
        }
        @Override protected void onDetachedFromWindow(){
            if(focusWatch!=null&&focusObserver!=null)focusObserver.removeOnGlobalFocusChangeListener(focusWatch);
            focusWatch=null;focusObserver=null;super.onDetachedFromWindow();
        }
        @Override protected int computeScrollDeltaToGetChildRectOnScreen(Rect rect){return 0;}
        @Override public boolean dispatchKeyEvent(KeyEvent event){
            if(event.getAction()==KeyEvent.ACTION_DOWN&&getChildCount()>0){
                View row=null,focus=getCurrentFocus();
                for(View view=focus;view!=null&&view.getParent()!=this;view=view.getParent() instanceof View?(View)view.getParent():null)
                    if(view.getParent()==getChildAt(0)){row=view;break;}
                if(row!=null){
                    ViewGroup list=(ViewGroup)getChildAt(0);
                    int index=list.indexOfChild(row);
                    if(event.getKeyCode()==KeyEvent.KEYCODE_DPAD_UP&&index==0)return true;
                    if(event.getKeyCode()==KeyEvent.KEYCODE_DPAD_DOWN&&index==list.getChildCount()-1)return true;
                }
            }
            return super.dispatchKeyEvent(event);
        }
        @Override public void requestChildFocus(View child,View focused){super.requestChildFocus(child,focused);reveal(focused);}
        void revealFocused(){reveal(getCurrentFocus());}
        private boolean contains(View target){
            for(View view=target;view!=null;view=view.getParent() instanceof View?(View)view.getParent():null)
                if(view==this)return true;
            return false;
        }
        private void reveal(View target){
            if(target==null||!contains(target))return;
            target.post(()->{
                if(!target.hasFocus()||target.getParent()==null||getChildCount()==0)return;
                int top=0;View view=target;
                while(view.getParent()!=this&&view.getParent() instanceof View){
                    top+=view.getTop()+(int)view.getTranslationY();view=(View)view.getParent();
                }
                if(view.getParent()!=this)return;
                int bottom=top+target.getHeight(),pad=px(10),y=getScrollY(),want=y;
                if(top-pad<y)want=top-pad;else if(bottom+pad>y+getHeight())want=bottom+pad-getHeight();
                int max=Math.max(0,getChildAt(0).getHeight()-getHeight());want=Math.max(0,Math.min(max,want));
                if(want!=y)scrollTo(0,want);
            });
        }
    }
    private LinearLayout scrollList(FrameLayout host,float w,float h,float x,float y){
        FrameLayout frame=new FrameLayout(this);frame.setClipChildren(true);frame.setClipToPadding(true);
        frame.setOutlineProvider(new ViewOutlineProvider(){@Override public void getOutline(View view,Outline outline){outline.setRoundRect(0,0,view.getWidth(),view.getHeight(),px(20));}});
        frame.setClipToOutline(true);
        FocusScrollView sv=new FocusScrollView();sv.setClipChildren(true);sv.setClipToPadding(true);
        sv.setVerticalFadingEdgeEnabled(true);sv.setFadingEdgeLength(px(36));
        LinearLayout list=new LinearLayout(this);list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(px(10),px(12),px(10),px(36));list.setClipChildren(false);list.setClipToPadding(false);
        sv.addView(list,new FrameLayout.LayoutParams(-1,-2));
        frame.addView(sv,new FrameLayout.LayoutParams(-1,-1));host.addView(frame,pos(w,h,x,y));return list;
    }
    private GradientDrawable shape(int color, float radius) {
        GradientDrawable gd = new GradientDrawable(); gd.setColor(color); gd.setCornerRadius(px(radius)); return gd;
    }
    /** 浮层后面那层遮罩：45% 而不是 65%，面板外的壁纸仍然看得见，菜单像是浮在桌面上而不是盖住桌面。 */
    private static final int SCRIM=0x73000000;
    /** 浮层面板：冷调深色渐变加一道极细亮边。面板保持 94% 以上不透明，避免背后设置文字透上来形成重影。 */
    private FrameLayout panel(float radius){
        FrameLayout panel=new FrameLayout(this);
        GradientDrawable bg=new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,new int[]{0xF21B2230,0xF00F131A});
        bg.setCornerRadius(px(radius));bg.setStroke(Math.max(1,px(.8f)),light?0x2E1D1D1F:0x33FFFFFF);
        panel.setBackground(bg);panel.setElevation(px(24));return panel;
    }
    /** Text and glyph colour with the given alpha: near-black on a pale wallpaper, white elsewhere. */
    private int ink(int alpha){return (alpha<<24)|(light?0x1D1D1F:0xFFFFFF);}
    /** Unfocused glass: frosted white on a pale wallpaper, a faint white veil on dark ones. */
    private int glass(){return light?0x8CFFFFFF:0x1FFFFFFF;}
    private void shadow(TextView t,float radius){if(light)t.setShadowLayer(0,0,0,0);else t.setShadowLayer(px(radius),0,px(1),0x55000000);}
    private int wallpaperStyle(){
        WallItem frame=wallpaper==null?null:wallpaper.frame;
        if(frame!=null&&frame.style>=0)return frame.style;
        return Math.max(0,Math.min(WALLPAPERS.length-1,prefs.getInt("wallpaper",0)));
    }
    /** QA: am start -n cn.grlctv.yn/.MainActivity --es grlc.preview_photo /path shows that photo without saving it. */
    private File qaPhoto;
    /** 壁纸来源的第三种选择："" 内置或手机照片，"online" 网络壁纸，"video" 网络视频。 */
    private String wallExt(){return prefs.getString("wall_ext","");}
    /** 当天那张必应图；离线或还没拉到时用缓存里最新的，拉取失败也用得上旧的一张。 */
    private File onlineWallpaper(){
        File today=new File(WallSource.bingDir(this),bingToday()+".jpg");
        if(today.isFile()&&today.length()>0)return today;
        return WallSource.bingLatest(this);
    }
    /** 必应清单里的日期就是本地日期的 yyyyMMdd。 */
    private String bingToday(){return new SimpleDateFormat("yyyyMMdd",Locale.US).format(new Date());}
    /** 缓存文件名 → 「11月11日」。 */
    private String bingDateLabel(String name){
        String day=name.replace(".jpg","");
        return day.length()==8?Integer.parseInt(day.substring(4,6))+"月"+Integer.parseInt(day.substring(6,8))+"日":day;
    }
    /** 设置 → 壁纸 那一行和菜单标题写的当前壁纸。 */
    private String wallpaperSummary(){
        String ext=wallExt();
        if(ext.equals("online")){File f=onlineWallpaper();return "网络壁纸"+(f==null?" · 未拉取":" · "+bingDateLabel(f.getName()));}
        if(ext.equals("video")){String label=wallpaper==null?null:wallpaper.videoName;return "网络视频"+(label==null?" · 等待缓存":" · "+label);}
        return photoWallpaper()?"手机照片":WALLPAPERS[wallpaperStyle()];
    }
    /** A photo sent from a phone and chosen as the wallpaper, or null for the built-in scenes. */
    private File customWallpaper(){
        if(qaPhoto!=null)return qaPhoto;
        // 组合轮播时当前这一帧说了算：内置帧和视频帧都不走照片管线。
        WallItem frame=wallpaper==null?null:wallpaper.frame;
        if(frame!=null)return frame.video||frame.style>=0?null:frame.file;
        String ext=wallExt();
        // 网络壁纸与网络视频都走照片那条管线：视频层挂在它上面，视频没到位时露出的就是当天那张图。
        if(ext.equals("online")||ext.equals("video"))return onlineWallpaper();
        String path=prefs.getString("wall_file","");
        if(path.isEmpty())return null;
        File file=new File(path);
        return file.isFile()&&file.length()>0?file:null;
    }
    /** True while the background is a photo from the phone (the settings row says so). */
    private boolean photoWallpaper(){return customWallpaper()!=null;}
    /** True only for a photo from 我的壁纸 — the online wallpaper is a different source and must not claim it. */
    private boolean phonePhotoWallpaper(){return wallExt().isEmpty()&&!prefs.getString("wall_file","").isEmpty();}
    /** Dark text on a bright phone photo; the built-in wallpapers always write in white. */
    private boolean themeLight(){
        if(frameLight!=null)return frameLight;
        return customWallpaper()!=null&&prefs.getBoolean("wall_light",false);
    }
    /** 轮播换到一张照片后按它的明暗重取页面用色；单张模式仍用选中那张时记下的光标。 */
    private Boolean frameLight;
    private void applyFrameLight(File photo){
        if(wallpaper==null||wallpaper.frame==null||photo==null)return;
        loader.execute(()->{
            final boolean bright=brightPhoto(photo);
            runOnUiThread(()->{
                if(isDestroyed()||wallpaper.frame==null)return;
                frameLight=bright;light=bright;paintChrome();
            });
        });
    }
    /** Average brightness of a photo, sampled small: decides whether the page writes in black or white. */
    private boolean brightPhoto(File file){
        try{
            BitmapFactory.Options probe=new BitmapFactory.Options();probe.inJustDecodeBounds=true;BitmapFactory.decodeFile(file.getPath(),probe);
            BitmapFactory.Options small=new BitmapFactory.Options();
            small.inSampleSize=Math.max(1,Math.min(probe.outWidth,probe.outHeight)/64);
            small.inPreferredConfig=Bitmap.Config.RGB_565;
            Bitmap bitmap=BitmapFactory.decodeFile(file.getPath(),small);
            if(bitmap==null)return false;
            long sum=0;int count=0;
            for(int y=0;y<bitmap.getHeight();y+=2)for(int x=0;x<bitmap.getWidth();x+=2){
                int color=bitmap.getPixel(x,y);
                sum+=(int)(0.2126*((color>>16)&0xFF)+0.7152*((color>>8)&0xFF)+0.0722*(color&0xFF));count++;
            }
            bitmap.recycle();
            return count>0&&sum/(double)count>150;
        }catch(RuntimeException e){return false;}
    }
    /** 每天第一次进应用桌面时补一次必应缓存；一张都没落盘就不算补过，半小时后再试。 */
    private void dailyWallpaperPull(){
        if(pullingBing)return;
        String today=bingToday();
        // 今天补过且缓存已攒够（必应接口去重后最多 BING_KEEP 张）才跳过；
        // 只补到 7 张就停会让机器永远停在 7 张，所以不足目标张数时要继续补，不受"今天已补"阻挡。
        int have=WallSource.bingCount(this);
        if(today.equals(prefs.getString("bing_day",""))&&have>=WallSource.BING_KEEP)return;
        if(System.currentTimeMillis()-prefs.getLong("bing_try",0)<1800000L)return;
        pullingBing=true;
        SettingSchema.edit(prefs).putLong("bing_try",System.currentTimeMillis()).apply();
        puller.execute(()->{
            String latest=null;
            try{latest=WallSource.syncBing(this);}finally{pullingBing=false;}
            if(latest==null||WallSource.bingCount(this)==0)return;
            SettingSchema.edit(prefs).putString("bing_day",today).apply();
            File shown=onlineWallpaper();
            boolean bright=shown!=null&&brightPhoto(shown);
            runOnUiThread(()->{
                if(isDestroyed())return;
                SettingSchema.edit(prefs).putBoolean("wall_light",bright).apply();
                wpPool=null; // 缓存多了，轮播那批要重拼
                light=themeLight();paintChrome();
                if(wallExt().equals("online")||wallExt().equals("video"))wallpaper.applyCustom();
                else wallpaper.syncFrame();
                if(page.equals("settings"))showPage("settings",false);
            });
        });
    }
    /**
     * 监听网络变化。视频只在内网下载，靠这个回调在「切回内网」的那一下立刻补一轮：
     * 这不算重试，不该再等五分钟半小时。拿不到回调的机器（旧 ROM 拒绝注册）就退回原有的定时拉取。
     */
    private void watchNetwork(){
        if(netWatcher!=null)return;
        try{
            ConnectivityManager cm=(ConnectivityManager)getSystemService(CONNECTIVITY_SERVICE);
            if(cm==null)return;
            wasLan=WallSource.onLan(this);
            netWatcher=new ConnectivityManager.NetworkCallback(){
                @Override public void onAvailable(Network n){networkFlipped();}
                @Override public void onLost(Network n){networkFlipped();}
            };
            cm.registerNetworkCallback(new NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),netWatcher);
        }catch(RuntimeException e){netWatcher=null;}
    }
    private void unwatchNetwork(){
        if(netWatcher==null)return;
        try{((ConnectivityManager)getSystemService(CONNECTIVITY_SERVICE)).unregisterNetworkCallback(netWatcher);}catch(RuntimeException ignored){}
        netWatcher=null;
    }
    /** 网卡换了不等于内网换了：只在私网/非私网这个状态翻动时打扰一次。 */
    private void networkFlipped(){
        handler.post(()->{
            if(!started||isDestroyed())return;
            boolean lan=WallSource.onLan(this);
            if(lan==wasLan)return;
            wasLan=lan;
            if(lan)pullVideos(true);
        });
    }

    /**
     * 视频缓存交给 WallSource 按剩余空间自己定条数：满了也要进来，好换片和腾空间。
     * 空间告急时不等节流，立刻清；没开视频又告急，就只清不下。
     * urgent 是给「刚切回内网」「刚放完一条要补」这类事件用的：它们不是重试，不该再等一轮间隔。
     */
    private void pullVideos(){pullVideos(false);}
    private void pullVideos(boolean urgent){
        if(pullingVideo)return;
        long now=System.currentTimeMillis();
        boolean want=wallExt().equals("video")||wpSourceOn("video")||saverSourceOn("video");
        // 主线程只看上一次后台探测写下的结论（vid_tight / vid_over / vid_count / vid_small），
        // StatFs 和列目录不在这里做：换帧每 60 秒就来问一次，磁盘探测不便宜。
        // 结论超过 5 分钟就算过期：别的应用把盘写满时，最多迟到 5 分钟而不是一个节流周期。
        boolean tight=prefs.getBoolean("vid_tight",false);
        boolean over=prefs.getBoolean("vid_over",false);
        boolean fresh=now-prefs.getLong("vid_probe_at",0)<=300000L;
        if(!want&&!tight&&!over&&fresh)return;
        // 空间告急的"只删不下"清理走独立节流：换帧每 60 秒就查一次空间，若贴着预留线反复横跳就会
        // 每帧删一条，太频繁、伤 flash。大 flash（>8G）6 小时一次，小 flash（<=8G）空间紧张 30 分钟一次。
        // 超上限(over)或手动紧急(urgent)不受此限。
        boolean relieveOnly=!want&&tight&&!over;
        long relieveGap=prefs.getBoolean("vid_small",false)?30*60000L:6*3600000L;
        if(relieveOnly&&!urgent&&now-prefs.getLong("vid_relieve_at",0)<relieveGap)return;
        long gap=WallSource.pullGap(this,prefs.getInt("vid_count",0));
        if(!urgent&&!tight&&!over&&now-prefs.getLong("vid_try",0)<gap)return;
        pullingVideo=true;
        SettingSchema.edit(prefs).putLong("vid_try",now).apply();
        if(relieveOnly)SettingSchema.edit(prefs).putLong("vid_relieve_at",now).apply();
        puller.execute(()->{
            // 真实的空间探测在后台重算一遍，再写回 prefs 给下一轮主线程闸门用。
            boolean tightNow=WallSource.underPressure(this);
            boolean overNow=WallSource.cachedBytes(this)>WallSource.capBytes(this);
            SettingSchema.edit(prefs).putBoolean("vid_tight",tightNow).putBoolean("vid_over",overNow)
                .putBoolean("vid_small",WallSource.totalBytes(this)<=(8L<<30))
                .putInt("vid_count",WallSource.cachedAerials(this).size())
                .putLong("vid_probe_at",System.currentTimeMillis()).apply();
            if(!want&&!tightNow&&!overNow){pullingVideo=false;return;} // 闸门凭旧结论放行，真探过了才知道没事
            int before=WallSource.cachedAerials(this).size();
            String qBefore=WallSource.quality(this);
            String tip=null;
            int done=0;
            try{
                File playing=wallpaper==null?null:wallpaper.videoFile;
                if(want){
                    tip=WallSource.refreshSpaceCap(this);
                    done=WallSource.syncAerials(this,playing);
                }else WallSource.relieve(this,playing);
            }finally{pullingVideo=false;}
            // 换片会删一条再下一条，净增可能是 0；换档会把旧档缓存全清掉，所以这两种都要看一眼。
            final boolean added=done>0;
            final boolean switched=!WallSource.quality(this).equals(qBefore);
            final boolean changed=added||switched||WallSource.cachedAerials(this).size()!=before;
            final String msg=tip;
            runOnUiThread(()->{
                if(isDestroyed())return;
                if(changed){
                    // 只是删掉了缓存就不重拼：正在放的那条不该被打断，缺文件由换帧那一步自己跳过去。
                    if(added||switched){wpPool=null;wallpaper.syncFrame();}
                    if(page.equals("settings"))showPage("settings",false);
                }
                // 降档是软件替用户做的决定，必须说一声；屏保里或已经有弹框时不打断。
                if(msg!=null&&overlay==null&&screenSaver==null&&hasWindowFocus())notice("视频清晰度",msg);
            });
        });
    }
    /** Colours of the parts that stay across pages: clock and the settings scrim. The tab bar paints nothing. */
    private void paintChrome(){
        if(clock!=null){clock.setTextColor(ink(0xF2));shadow(clock,6);}
        if(clockDate!=null){clockDate.setTextColor(ink(0xD9));shadow(clockDate,6);}
        if(clockHoliday!=null){clockHoliday.setTextColor(ink(0xD9));shadow(clockHoliday,6);}
        if(clockWeather1!=null){clockWeather1.setTextColor(ink(0xD9));shadow(clockWeather1,6);}
        if(clockWeather2!=null){clockWeather2.setTextColor(ink(0xD9));shadow(clockWeather2,6);}
        if(sceneryShade!=null)sceneryShade.setBackgroundColor(light?0x73F2F2F5:0x80000000);
        if(settingsGlyph!=null)settingsGlyph.color(ink(settingsGlyph.hasFocus()?0xFF:0xD9));
        updateNetwork();
        moveTabIndicator(false);   // the words carry the theme now that no pill backs them
    }

    /** The small connection glyph at the right of the clock. Never touches the TV's Wi-Fi state; it only reads it. */
    private void updateNetwork(){
        if(networkGlyph==null)return;
        String kind="offline",description="网络未连接";
        try{
            ConnectivityManager cm=(ConnectivityManager)getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkCapabilities caps=cm==null?null:cm.getNetworkCapabilities(cm.getActiveNetwork());
            if(caps!=null&&caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)){
                kind="ethernet";description="有线网络已连接";
            }else if(caps!=null&&caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)){
                kind="wifi";description="Wi-Fi 已连接";
                WifiManager wm=(WifiManager)getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                WifiInfo info=wm==null?null:wm.getConnectionInfo();
                if(info!=null){
                    int level=WifiManager.calculateSignalLevel(info.getRssi(),4);
                    description="Wi-Fi 已连接，信号"+new String[]{"较弱","一般","良好","极佳"}[Math.max(0,Math.min(3,level))];
                    String ssid=info.getSSID();
                    if(ssid!=null){ssid=ssid.replace("\"","");if(!ssid.isEmpty()&&!ssid.startsWith("<"))description=ssid+"，"+description;}
                }
            }
        }catch(RuntimeException ignored){}
        networkGlyph.kind(kind).color(ink(networkGlyph.hasFocus()?0xFF:0xD9));
        networkGlyph.setContentDescription(description);
    }

    private void createShell() {
        root = new FrameLayout(this); root.setClipChildren(false); root.setClipToPadding(false);
        wallpaper = new Wallpaper(); root.addView(wallpaper, new FrameLayout.LayoutParams(-1, -1));
        sceneryShade=new View(this);sceneryShade.setBackgroundColor(0x80000000);sceneryShade.setAlpha(0);
        root.addView(sceneryShade,new FrameLayout.LayoutParams(-1,-1));
        // 夜间模式的暗幕：和 sceneryShade 并排在壁纸之上、页面之下，只压暗壁纸，文字卡片照常亮。
        // 弹层、屏保都在它之后才加进 root，天然在暗幕之上。
        nightVeil=new View(this);nightVeil.setBackgroundColor(Color.BLACK);nightVeil.setAlpha(0);nightVeil.setClickable(false);nightVeil.setFocusable(false);
        root.addView(nightVeil,new FrameLayout.LayoutParams(-1,-1));
        content = new FrameLayout(this); content.setClipChildren(false); root.addView(content, new FrameLayout.LayoutParams(-1, -1));
        // No wordmark: the page opens with the greeting, as on tvOS.
        brand = text("grlc", 23, Color.WHITE, "sans-serif-medium"); brand.setVisibility(View.GONE);
        root.addView(brand, pos(120, 32, 48, 29));
        LinearLayout navigation = new LinearLayout(this); navigation.setGravity(Gravity.CENTER);
        String[] titles = {"首页", "应用", "设置"};
        String[] pages = {"home", "apps", "settings"};
        for (int i=0;i<titles.length;i++) {
            final int index=i;
            TextView tab = text(titles[i], 14, 0xB3FFFFFF, "sans-serif-medium");
            tab.setPadding(px(5), px(9), px(5), px(9)); tab.setGravity(Gravity.CENTER);
            tab.setFocusable(true); tab.setFocusableInTouchMode(true); tab.setSoundEffectsEnabled(false);
            tab.setOnClickListener(v -> { sound(); showPage(pages[index], true); });
            // No bar and no pill: focus only brightens and lifts the word itself (moveTabIndicator).
            tab.setOnFocusChangeListener((v, focus) -> { if(focus) moveTabIndicator(true); else tab.post(()->{ if(focusedTab()<0) moveTabIndicator(true); }); });
            tab.setOnKeyListener((v,key,e) -> {
                // Left and right walk the tabs and open the page they land on, so one press is enough.
                if (e.getAction()==KeyEvent.ACTION_DOWN && (key==KeyEvent.KEYCODE_DPAD_LEFT || key==KeyEvent.KEYCODE_DPAD_RIGHT)) {
                    int next=index+(key==KeyEvent.KEYCODE_DPAD_RIGHT?1:-1);
                    if (next>=0 && next<titles.length) {
                        if(!tabs.get(next).hasFocus()) tabs.get(next).requestFocus();
                        if(!page.equals(pages[next])) { sound(); showPage(pages[next], false); }
                    } else if (next>=titles.length && networkGlyph!=null) {
                        // Past 设置 the row keeps going: Wi-Fi, then the gear — no OK in between.
                        networkGlyph.requestFocus();
                    }
                    return true;
                }
                if (e.getAction()==KeyEvent.ACTION_DOWN && (key==KeyEvent.KEYCODE_DPAD_DOWN || key==KeyEvent.KEYCODE_DPAD_UP)) {
                    if (!page.equals(pages[index])) showPage(pages[index], true); else focusPageContent(index);
                    return true;
                }
                return false;
            });
            tabs.add(tab); navigation.addView(tab, new LinearLayout.LayoutParams(-2, px(36)));
        }
        FrameLayout bar = new FrameLayout(this); bar.setClipChildren(false); tabBar=bar;
        bar.addView(navigation, new FrameLayout.LayoutParams(-2, -1));
        bar.setPadding(px(2),px(2),px(2),px(2));
        root.addView(bar, pos(-2, 40, 0, 16));
        // The bar runs to the right and stops just short of the connection glyph, sharing its centre line; the
        // 16 keeps it clear of the app name and poem column that start at y=54. The clock reads this position.
        bar.post(()->{ bar.setTranslationX(px(856)-bar.getWidth()); moveTabIndicator(false); });
        // The clock sits above the greeting, top left, and stops short of the tab bar that runs through the middle.
        clock = text("", 44, 0xF2FFFFFF, "sans-serif-medium"); clock.setGravity(Gravity.LEFT | Gravity.BOTTOM); clock.setLetterSpacing(-.01f);
        clockDate = text("", 24, 0xE6FFFFFF, "sans-serif-medium"); clockDate.setGravity(Gravity.LEFT | Gravity.BOTTOM); clockDate.setLetterSpacing(.01f);
        clockHoliday = text("", 24, 0xE6FFFFFF, "sans-serif-medium"); clockHoliday.setGravity(Gravity.LEFT | Gravity.BOTTOM); clockHoliday.setLetterSpacing(.01f);
        // 行序：日期、时间、两行天气、节日。节日总在天气之后：都不开天气时是第三行，开一个天气第四行，两个都开第五行。
        clockRow = new LinearLayout(this); clockRow.setOrientation(LinearLayout.VERTICAL); clockRow.setBaselineAligned(false);
        clockRow.addView(clockDate, new LinearLayout.LayoutParams(-2, -2));
        LinearLayout.LayoutParams clockLp = new LinearLayout.LayoutParams(-2, -2); clockLp.topMargin = px(3); clockRow.addView(clock, clockLp);
        // The date and weekday keep their old 60% squeeze so a long line still fits before the tab bar at the right;
        // the festival matches the date, as it did when both shared one line. Both are centred over the time
        // row afterwards; a festival wider than the time stays flush left instead.
        clockDate.setPivotX(0); clockDate.setScaleX(.6f);
        clockHoliday.setPivotX(0); clockHoliday.setScaleX(.6f);
        // 两行天气：城市 条件 当前° 高°/低°，字号按时钟日期行比例，带暗阴影，默认都藏起来。
        clockWeather1 = text("", CLOCK_DATE[0], 0xE6FFFFFF, "sans-serif-medium");
        clockWeather1.setSingleLine(true); clockWeather1.setEllipsize(android.text.TextUtils.TruncateAt.END);
        clockWeather1.setVisibility(View.GONE); clockWeather1.setPivotX(0);
        LinearLayout.LayoutParams w1lp = new LinearLayout.LayoutParams(-2, -2); w1lp.topMargin = px(2);
        clockRow.addView(clockWeather1, w1lp);
        clockWeather2 = text("", CLOCK_DATE[0], 0xE6FFFFFF, "sans-serif-medium");
        clockWeather2.setSingleLine(true); clockWeather2.setEllipsize(android.text.TextUtils.TruncateAt.END);
        clockWeather2.setVisibility(View.GONE); clockWeather2.setPivotX(0);
        LinearLayout.LayoutParams w2lp = new LinearLayout.LayoutParams(-2, -2); w2lp.topMargin = px(2);
        clockRow.addView(clockWeather2, w2lp);
        // 节日放最后：GONE 时自动折叠，所以节日始终紧跟在已显示内容的下一行。
        LinearLayout.LayoutParams holidayLp = new LinearLayout.LayoutParams(-2, -2); holidayLp.topMargin = px(2);
        clockRow.addView(clockHoliday, holidayLp);
        root.addView(clockRow, clockParams(CLOCK_PLACES[clockPos()],true));
        applyClockSize(clockSize());
        clockRow.post(() -> fitClockRows());
        // The two glyphs at the right are shortcuts to the television's own pages: the connection one opens its
        // Wi-Fi panel, the gear its settings. They only hand over — 脱岗TV never writes a system setting. Both
        // join the tab row's focus order, so pressing right walks 设置 → Wi-Fi → 齿轮 and OK leaves for the page.
        networkGlyph = new Glyph(this); networkGlyph.setFocusable(true); networkGlyph.setClickable(true);
        networkGlyph.setSoundEffectsEnabled(false); networkGlyph.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        networkGlyph.setPivotX(px(12)); networkGlyph.setPivotY(px(12));
        networkGlyph.setOnClickListener(v->{sound();openSettings("wifi");});
        networkGlyph.setOnFocusChangeListener((v,f)->{networkGlyph.color(ink(f?0xFF:0xD9));
            if(motion())networkGlyph.animate().scaleX(f?1.18f:1).scaleY(f?1.18f:1).setDuration(300).setInterpolator(ease).start();
            else{networkGlyph.setScaleX(f?1.18f:1);networkGlyph.setScaleY(f?1.18f:1);}});
        networkGlyph.setOnKeyListener((v,key,e)->{
            if(e.getAction()!=KeyEvent.ACTION_DOWN)return false;
            if(key==KeyEvent.KEYCODE_DPAD_RIGHT){settingsGlyph.requestFocus();return true;}
            if(key==KeyEvent.KEYCODE_DPAD_LEFT){tabs.get(2).requestFocus();return true;}
            return false;});
        root.addView(networkGlyph, pos(24, 24, 864, 24));
        settingsGlyph = new Glyph(this).kind("gear"); settingsGlyph.setFocusable(true); settingsGlyph.setClickable(true);
        settingsGlyph.setSoundEffectsEnabled(false); settingsGlyph.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        settingsGlyph.setPivotX(px(12)); settingsGlyph.setPivotY(px(12));
        settingsGlyph.setContentDescription("打开电视系统设置");
        settingsGlyph.setOnClickListener(v->{sound();openSettings("root");});
        settingsGlyph.setOnFocusChangeListener((v,f)->{settingsGlyph.color(ink(f?0xFF:0xD9));
            if(motion())settingsGlyph.animate().scaleX(f?1.18f:1).scaleY(f?1.18f:1).setDuration(300).setInterpolator(ease).start();
            else{settingsGlyph.setScaleX(f?1.18f:1);settingsGlyph.setScaleY(f?1.18f:1);}});
        settingsGlyph.setOnKeyListener((v,key,e)->{
            if(e.getAction()!=KeyEvent.ACTION_DOWN)return false;
            if(key==KeyEvent.KEYCODE_DPAD_LEFT){networkGlyph.requestFocus();return true;}
            if(key==KeyEvent.KEYCODE_DPAD_RIGHT)return true;   // the row ends at the gear
            return false;});
        root.addView(settingsGlyph, pos(24, 24, 896, 24));
        paintChrome();
        setContentView(root);
        showPage("home", false);
        scheduleIdleTick();
    }

    private void discover() {
        if (loading) return;
        loading=true;appsDirty=false;final int generation=appDiscoveryGeneration;
        loader.execute(() -> {
            ArrayList<App> found = new ArrayList<>();
            HashMap<String,ResolveInfo> freshInfo = new HashMap<>();
            HashSet<String> seen = new HashSet<>();
            PackageManager pm = getPackageManager();
            for (String category : new String[]{Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER}) {
                Intent query = new Intent(Intent.ACTION_MAIN).addCategory(category);
                for (ResolveInfo info : pm.queryIntentActivities(query, 0)) {
                    String pkg=info.activityInfo.packageName;
                    if (pkg.equals(getPackageName()) || Arrays.asList(STOCK_HOMES).contains(pkg) || !seen.add(pkg)) continue;
                    if (pm.getLaunchIntentForPackage(pkg)==null && pm.getLeanbackLaunchIntentForPackage(pkg)==null) continue;
                    try {
                        App app=appCache.get(pkg);
                        if(app==null){
                            app=new App(); app.pkg=pkg;
                            app.label=info.loadLabel(pm).toString();
                            app.color=colorFor(pkg);
                            app.description=descriptionFor(pkg);
                            app.tag=tagFor(pkg);
                            appCache.put(pkg, app);
                            freshInfo.put(pkg,info);
                        }
                        found.add(app);
                    } catch (RuntimeException ignored) { /* A package can disappear during an update. */ }
                }
            }
            Collections.sort(found, (a,b)->a.label.compareToIgnoreCase(b.label));
            // 卸载的应用不能在缓存里无限累积：只保留这次还找得到的。
            HashSet<String> live=new HashSet<>();
            for(App app:found)live.add(app.pkg);
            appCache.keySet().retainAll(live);
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                boolean changed = !loaded || found.size()!=apps.size();
                if (!changed) for (int i=0;i<found.size();i++) if (found.get(i)!=apps.get(i)) { changed=true; break; }
                if (changed) { apps.clear(); apps.addAll(found); HashMap<String,App> index=new HashMap<>(); for(App a:found) index.put(a.pkg,a); appIndex=index; loaded=true; showPage(page, true); }
            });
            for(int i=0;i<found.size()&&!isDestroyed();i++){
                App app=found.get(i);if(app.icon!=null)continue;
                ResolveInfo info=freshInfo.get(app.pkg);
                try{
                    ApplicationInfo application=info==null?pm.getApplicationInfo(app.pkg,0):info.activityInfo.applicationInfo;
                    Drawable icon=info==null?pm.getApplicationIcon(application):info.loadIcon(pm);
                    app.icon=bitmap(icon,120,120);
                    root.post(()->{if(isDestroyed())return;for(Art art:appArts)if(art.app==app)art.invalidate();});
                }catch(RuntimeException|PackageManager.NameNotFoundException ignored){}
            }
            loading=false;
            if(!isDestroyed()&&(appsDirty||generation!=appDiscoveryGeneration))handler.post(this::discover);
        });
    }

    private Bitmap banner(App app){
        Bitmap cached=bannerCache.get(app.pkg);if(cached!=null)return cached;
        if(bannerPending.add(app.pkg)){final int generation=appDiscoveryGeneration;loader.execute(()->{
            Bitmap decoded=null;
            try{ApplicationInfo info=getPackageManager().getApplicationInfo(app.pkg,0);Drawable drawable=info.loadBanner(getPackageManager());if(drawable!=null)decoded=bitmap(drawable,320,180);}
            catch(RuntimeException|PackageManager.NameNotFoundException ignored){}
            final Bitmap result=decoded;
            handler.post(()->{
                bannerPending.remove(app.pkg);
                if(isDestroyed()||result==null||generation!=appDiscoveryGeneration){if(result!=null)result.recycle();return;}
                bannerCache.put(app.pkg,result);
                for(Art art:appArts)if(art.app==app)art.invalidate();
            });
        });
        }
        return null;
    }

    private Bitmap bitmap(Drawable drawable, int w, int h) {
        Bitmap bitmap=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);
        Canvas c=new Canvas(bitmap); drawable.setBounds(0,0,w,h); drawable.draw(c); return bitmap;
    }
    private ArrayList<String> order() {
        ArrayList<String> ids=new ArrayList<>();
        String saved=prefs.getString("order", "");
        if (!saved.isEmpty()) ids.addAll(Arrays.asList(saved.split(",")));
        for (String pkg:FIRST) if (!ids.contains(pkg)) ids.add(pkg);
        for (App app:apps) if (!ids.contains(app.pkg)) ids.add(app.pkg);
        return ids;
    }
    private ArrayList<App> visibleApps(boolean all) {
        ArrayList<App> result=new ArrayList<>();
        Set<String> hidden=prefs.getStringSet("hidden", Collections.emptySet());
        for (String id:order()) for (App app:apps) if (app.pkg.equals(id) && (all || !hidden.contains(id))) result.add(app);
        return result;
    }

    private void showPage(String next, boolean focus) {
        lanSettingsRefreshPending=false;
        String previous=page;
        boolean transition=loaded && !previous.equals(next) && motion();
        for(Animator animation:pageAnimations)animation.cancel();pageAnimations.clear();
        movingApp=null;
        for(Tile tile:tiles) tile.movement.stop();
        content.animate().cancel();content.setAlpha(1);content.setTranslationX(0);
        if(houseWidgets!=null&&houseWidgets.current!=null)lastHome=houseWidgets.current;
        if(board!=null)homePage=board.index;
        content.removeAllViews();houseWidgets=null;board=null;content.setTag(null);
        page=next;homeGreeting=page.equals("home");heroPackage=homeGreeting?"@greeting":"";tiles.clear();homePages.clear();homePager=null;
        homeChromeIdleHidden=false;clockIdleHidden=false;clockRow.setVisibility(View.VISIBLE);
        light=themeLight();paintChrome();
        // The apps page is a full-screen drawer: the tab bar stays, the clock and greeting go, and the grid
        // sits in a clipped frame under a big title, so a scrolled row disappears beneath the header.
        boolean bareApps=page.equals("apps");
        if(tabBar!=null)tabBar.setVisibility(View.VISIBLE);
        if(networkGlyph!=null)networkGlyph.setVisibility(View.VISIBLE);
        if(settingsGlyph!=null)settingsGlyph.setVisibility(View.VISIBLE);
        boolean showClock=showClock();
        clock.setVisibility(showClock?View.VISIBLE:View.GONE);
        clockDate.setVisibility(showClock?View.VISIBLE:View.GONE);
        clockHoliday.setVisibility(View.GONE);
        boolean w1 = switchOn("clock_w1"), w2 = switchOn("clock_w2");
        clockWeather1.setVisibility((showClock&&w1)?View.VISIBLE:View.GONE);
        clockWeather2.setVisibility((showClock&&w2)?View.VISIBLE:View.GONE);
        if(showClock){
            clock.setText(clockFormat.format(new Date()));
            clockDate.setText(today());
            String festival=festivalToday();
            clockHoliday.setText(festival);
            clockHoliday.setVisibility(festival.isEmpty()||!festivalOn(false)?View.GONE:View.VISIBLE);
            clockRow.post(()->fitClockRows());
            tickClockNow();   // 从 15 秒档回到首页时立刻恢复秒针，而不是等下一次慢刷新
        }
        moveTabIndicator(transition);
        wallpaper.update();wallpaper.rest();
        if(page.equals("home")){wallpaper.syncAmbient();wallpaper.syncFrame();}else{wallpaper.pauseAmbient();wallpaper.closeVideo();handler.removeCallbacks(wallpaper.cycleTick);}
        sceneryShade.animate().cancel();
        sceneryShade.setAlpha(page.equals("settings")?1:0);
        if (page.equals("settings")) { settings(focus); animatePage(previous,transition); return; }
        boolean home=page.equals("home");
        hero=new FrameLayout(this){@Override public boolean hasOverlappingRendering(){return false;}};
        heroTitle=text(home ? welcome() : "全部应用", 26, ink(0xFF), "sans-serif-medium");
        heroTitle.setLetterSpacing(-.035f); heroTitle.setSingleLine(true); heroTitle.setEllipsize(android.text.TextUtils.TruncateAt.END); shadow(heroTitle,10);
        // Title and verse sit in the top-right corner, flush with the right 3%, so the left half stays open for the clock.
        heroTitle.setGravity(Gravity.RIGHT);
        LinearLayout heroText=new LinearLayout(this); heroText.setOrientation(LinearLayout.VERTICAL); heroText.setClipChildren(false); heroText.setGravity(Gravity.RIGHT);
        heroText.addView(heroTitle,new LinearLayout.LayoutParams(px(864),-2));
        heroDescription=text(home ? greetingLine() : "", 16, ink(0xE6), "sans-serif");
        heroDescription.setSingleLine(true); heroDescription.setEllipsize(android.text.TextUtils.TruncateAt.END); heroDescription.setGravity(Gravity.RIGHT); shadow(heroDescription,8);
        // The gap under the app name is a half of its size (26 → 13).
        LinearLayout.LayoutParams heroLine=new LinearLayout.LayoutParams(px(864),-2); heroLine.topMargin=px(13); heroText.addView(heroDescription,heroLine);
        // A poem is set the Chinese way: characters down the column, columns from right to left.
        heroPoem=new Verse();heroPoem.setVisibility(View.GONE);
        LinearLayout.LayoutParams poemLine=new LinearLayout.LayoutParams(-2,-2);poemLine.topMargin=px(12);heroText.addView(heroPoem,poemLine);
        hero.addView(heroText,pos(864,-2,0,0));
        // Without widgets, the greeting moves down to sit just above the favourites and the wallpaper stays open above it.
        ArrayList<ArrayList<String>> layout=home?WidgetBoard.pages(prefs,house,!InputsWidget.list(this).isEmpty()):new ArrayList<>();
        boolean housePage=false;for(ArrayList<String> p:layout)housePage|=p.contains("house");
        if(!bareApps) content.addView(hero,pos(864,300,67.2f,54));
        heroKey=home?"@greeting":"";
        if(home&&housePage){
            houseWidgets=new HouseWidgets(this,unit,new HouseWidgets.Callbacks(){
                public void up(){tabs.get(0).requestFocus();}
                public void down(float x){focusNearestTile(x);}
                public void open(){try{startActivity(new Intent().setComponent(new ComponentName("dev.housecontrol.tv","dev.housecontrol.tv.MainActivity")));overridePendingTransition(0,0);}catch(Exception e){Toast.makeText(MainActivity.this,"安装 House Control 以连接你的家。",Toast.LENGTH_SHORT).show();}}
                public void focusHome(String title,String detail){holdGreeting=false;homeGreeting=false;setHero("@home:"+title,title,detail);navigationSound(2);}
                public void activate(){sound();}
                public boolean sceneApplied(String id){return MainActivity.this.sceneApplied(id);}
                public boolean motion(){return MainActivity.this.motion();}
                public String sceneDetail(String id,String name){return MainActivity.this.sceneDetail(id);}
                public boolean light(){return light;}
                public void edge(int direction){if(board==null)return;View from=getCurrentFocus(),to=board.flip(direction,from);if(to!=null&&to!=from)to.requestFocus();}
            });
            content.addView(houseWidgets,pos(HouseWidgets.W,HouseWidgets.PAGE_H,0,0));
        }
        if(home&&!layout.isEmpty()){
            board=new WidgetBoard(this,boardHost,layout,homePage);homePage=board.index;
            content.addView(board,pos(WidgetBoard.W,WidgetBoard.H,0,0));
            if(houseWidgets!=null&&!board.onHouse()){houseWidgets.setVisibility(View.INVISIBLE);houseWidgets.setActive(false);}
            board.setActive(started);
        }
        // Home's row pages through the apps, so it keeps a scroll container for the focused card to lift in.
        // The apps page gives the grid its full natural height inside a self-clipping frame: the frame hides
        // rows above or below, and gridReveal moves the grid by hand, stopping just above the bottom edge.
        scroll=null;gridHeight=0;
        rows=new LinearLayout(this); rows.setOrientation(LinearLayout.VERTICAL); rows.setClipChildren(false); rows.setClipToPadding(false);
        if(home){
            scroll=new ScrollView(this);
            scroll.setClipChildren(false); scroll.setClipToPadding(false);
            scroll.setVerticalScrollBarEnabled(false); scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
            rows.setPadding(px(48),0,px(48),0);
            scroll.addView(rows,new ScrollView.LayoutParams(-1,-2));
            content.addView(scroll,pos(960,99,0,448));
        }else{
            // Same header and range as Settings: title at (48,84), grid box at (26,138) 908×402.
            TextView title=text("全部应用",42,ink(0xFF),"sans-serif-medium");title.setLetterSpacing(-.035f);shadow(title,10);
            content.addView(title,pos(450,52,48,84));
            // The grid scrolls by moving itself inside its own clipped frame. A stock ScrollView lost the
            // rows below its first screenful on this set, so the frame clips the canvas itself instead.
            rows.setPadding(px(22),px(6),px(22),0);
            gridHeight=px(402);
            FrameLayout frame=new GridClip();frame.setTag("scroll-frame");
            frame.addView(rows,new FrameLayout.LayoutParams(-1,-2));
            content.addView(frame,pos(908,402,26,138));
        }
        ArrayList<App> list=visibleApps(!home);
        if (!loaded) {
            rows.addView(text("正在查找应用…",15,ink(0xBB),"sans-serif"));
        } else if (list.isEmpty()) {
            rows.addView(text("首页还是空的。请在“应用”标签中找到你的应用。",15,ink(0xBB),"sans-serif"));
        } else {
            float cardH=home?64:96;
            for (int start=0;start<list.size();start+=6) {
                LinearLayout row=new LinearLayout(this); row.setOrientation(LinearLayout.HORIZONTAL);
                row.setClipChildren(false); row.setClipToPadding(false); row.setGravity(Gravity.TOP|Gravity.CENTER_HORIZONTAL);
                for (int i=start;i<Math.min(start+6,list.size());i++) {
                    App app=list.get(i); Tile tile=new Tile(app,i);
                    LinearLayout.LayoutParams tp=new LinearLayout.LayoutParams(px(home?114:130.667f),px(cardH));
                    if (i>start) tp.leftMargin=px(home?28.8f:16);
                    row.addView(tile,tp); tiles.add(tile);
                }
                LinearLayout.LayoutParams rowLp=new LinearLayout.LayoutParams(-1,px(cardH));
                if(!home&&start>0)rowLp.topMargin=px(8);
                rows.addView(row,rowLp);
                if(home)homePages.add(row);
            }
            if(!home){
                // A wrap_content grid gets clamped to the frame, and children past those bounds are never
                // drawn however far the grid moves. Give it its real height and let the frame clip instead.
                rows.getLayoutParams().height=rows.getPaddingTop()+rows.getChildCount()*px(cardH)+Math.max(0,rows.getChildCount()-1)*px(8);
                rows.requestLayout();
            }
            if(home&&!homePages.isEmpty()){
                // Open on the page holding the selected app, so a rebuild (hide, move to first) does not jump away.
                for(Tile tile:tiles)if(tile.app.pkg.equals(selectedPackage)){homeRowPage=tile.index/6;break;}
                showHomePage(false);
            }
        }
        String shown=next;
        // Entering the apps page leaves focus on its tab: Down then moves into the grid, so the first card is not
        // selected behind the user's back (and a rebuild while browsing does not steal focus from a tile).
        if (focus||shown.equals("apps")) root.post(()->{
            if(!page.equals(shown))return;
            holdGreeting=shown.equals("home");
            if(shown.equals("apps")){
                View focused=getCurrentFocus();
                if(!previous.equals("apps")||focused==null||focused==tabs.get(1))tabs.get(1).requestFocus();
            }
            else if(shown.equals("home")&&landingHome)tabs.get(0).requestFocus();
            else focusFirst();
        });
        animatePage(previous,transition);
        if(home&&started)applyIdleDeadlines(SystemClock.uptimeMillis()-lastInput);
        scheduleIdleTick();
        if(home&&started){
            if(houseWidgets!=null)houseWidgets.setActive(board==null||board.onHouse());
            if(!previous.equals("home")){dailyWallpaperPull();pullVideos();}
        }
    }

    private void applyIdleDeadlines(long idle){
        if(!page.equals("home")||overlay!=null||screenSaver!=null)return;
        homeChromeIdleHidden=idle>=CHROME_IDLE_MS;
        clockIdleHidden=prefs.getBoolean("clock_idle_hide",true)&&idle>=CLOCK_IDLE_MS;
        applyHomeChromeIdle();
        clockRow.setVisibility(clockIdleHidden?View.INVISIBLE:View.VISIBLE);
        applyClockVisibility();
    }

    private void animatePage(String previous,boolean transition) {
        if(!transition)return;
        int before=previous.equals("home")?0:previous.equals("apps")?1:2;
        int after=page.equals("home")?0:page.equals("apps")?1:2;
        float direction=after>=before?1:-1;
        // The app drawer is one clipped surface; animating every tile multiplies the first-open cost by the app count.
        if(page.equals("apps")){
            content.setAlpha(0);content.setTranslationX(px(16)*direction);
            content.animate().alpha(1).translationX(0).setDuration(300).setInterpolator(ease).start();
            return;
        }
        // Animate real element bounds rather than blending two full-screen textures.
        // This preserves the soft page entrance within a small TV chip's fill-rate budget.
        ArrayList<View> entering=new ArrayList<>();
        for(int i=0;i<content.getChildCount();i++)if(!(content.getChildAt(i) instanceof ScrollView)&&!"scroll-frame".equals(content.getChildAt(i).getTag()))entering.add(content.getChildAt(i));
        if(page.equals("settings")) {
            Object tag=content.getTag();if(tag instanceof ArrayList)for(Object row:(ArrayList<?>)tag)if(row instanceof View)entering.add((View)row);
        } else {
            for(int i=0;i<rows.getChildCount();i++)if(rows.getChildAt(i) instanceof TextView)entering.add(rows.getChildAt(i));
            entering.addAll(tiles);
        }
        for(int i=0;i<entering.size();i++) {
            View view=entering.get(i);float offset=px(16)*direction;
            view.setAlpha(0);view.setTranslationX(offset);
            ObjectAnimator fade=ObjectAnimator.ofFloat(view,View.ALPHA,0,1);fade.setDuration(270);
            ObjectAnimator slide=ObjectAnimator.ofFloat(view,View.TRANSLATION_X,offset,0);slide.setDuration(340);
            AnimatorSet set=new AnimatorSet();set.playTogether(fade,slide);set.setInterpolator(ease);set.setStartDelay(Math.min(i,5)*10);
            pageAnimations.add(set);set.start();
        }
    }

    /** Home's app row: one page of six visible, the other pages collapsed so they cannot take focus. */
    private void showHomePage(boolean animate) {
        if (homePages.isEmpty()) return;
        homeRowPage=Math.max(0,Math.min(homeRowPage,homePages.size()-1));
        for (int p=0;p<homePages.size();p++) {
            LinearLayout row=homePages.get(p);
            row.animate().cancel();row.setAlpha(1);row.setTranslationY(0);
            row.setVisibility(p==homeRowPage?View.VISIBLE:View.GONE);
        }
        if (homePager==null&&homePages.size()>1) {
            // Right margin beside the row: the widget cards end just above the row, so this is the only free spot.
            homePager=text("",10,ink(0x59),"sans-serif-medium");
            homePager.setGravity(Gravity.RIGHT);
            content.addView(homePager,pos(52,16,902,470));
        }
        if (homePager!=null) homePager.setText((homeRowPage+1)+" / "+homePages.size());
        if (animate&&motion()) {
            LinearLayout row=homePages.get(homeRowPage);
            row.setAlpha(0);row.setTranslationY(px(8));
            row.animate().alpha(1).translationY(0).setDuration(240).setInterpolator(ease).start();
        }
    }
    /** Slides the apps grid so the focused row sits inside the clipped frame. The row stops 8 short of the
     *  frame's bottom edge instead of flush with it: flush put the last row against the screen edge, where an
     *  overscanning TV trims it. */
    private void gridReveal(int index) {
        if (rows==null || gridHeight<=0 || rows.getChildCount()==0 || rows.getHeight()<=0) return;
        View row=rows.getChildAt(Math.min(index/6,rows.getChildCount()-1));
        int room=gridHeight-px(8);
        int max=Math.max(0,rows.getHeight()-room);
        int target=Math.max(0,Math.min(max,row.getBottom()-room));
        rows.animate().cancel();
        if(motion()) rows.animate().translationY(-target).setDuration(240).setInterpolator(ease).start();
        else rows.setTranslationY(-target);
    }
    /** Up/Down on Home's app row turns a page and lands on the same column. */
    private boolean turnHomeRow(int direction,int column,KeyEvent event) {
        if (event.getRepeatCount()>0) return true;
        int target=homeRowPage+direction;
        if (target<0||target>=homePages.size()) return true;
        int lastOnPage=Math.min(6,tiles.size()-target*6)-1;
        int index=target*6+Math.max(0,Math.min(column,lastOnPage));
        if (index<0||index>=tiles.size()) return true;
        LinearLayout from=homePages.get(homeRowPage),to=homePages.get(target);
        homeRowPage=target;
        // Reveal the next page before collapsing the old one, so focus never has to leave the row mid-switch.
        to.animate().cancel();to.setAlpha(1);to.setTranslationY(0);to.setVisibility(View.VISIBLE);
        lastDirectionX=0;lastDirectionY=direction;
        final Tile want=tiles.get(index);
        want.requestFocus();
        from.setVisibility(View.GONE);
        if (homePager!=null) homePager.setText((target+1)+" / "+homePages.size());
        if (motion()) {
            to.setAlpha(0);to.setTranslationY(px(direction>0?8:-8));
            to.animate().alpha(1).translationY(0).setDuration(240).setInterpolator(ease).start();
        }
        // A freshly shown row has no layout yet; if focus did not stick, ask once more on the next frame.
        want.post(()->{if(homeRowPage==target&&!want.hasFocus())want.requestFocus();});
        navigationSound(index);
        return true;
    }
    private void focusFirst() {
        if (page.equals("home")&&!homePages.isEmpty()) {
            int target=-1;
            for (Tile tile:tiles) if (tile.app.pkg.equals(selectedPackage)) { target=tile.index; break; }
            if (target<0) target=Math.min(homeRowPage*6,tiles.size()-1);
            homeRowPage=target/6;
            showHomePage(false);
            tiles.get(target).requestFocus();
            return;
        }
        for (Tile tile:tiles) if (tile.app.pkg.equals(selectedPackage)) { tile.requestFocus(); return; }
        if (!tiles.isEmpty()) tiles.get(0).requestFocus();
    }
    /** Up or Down from the tab bar steps into the page: the settings rows have no tiles, so they need their own
     *  entry point, otherwise the first press only closed the dialog-less void and OK was needed. */
    @SuppressWarnings("unchecked") private void focusPageContent(int tabIndex){
        // Down from the apps tab always lands on the first card, like a fresh list.
        if (tabIndex==1) { if(!tiles.isEmpty()) tiles.get(0).requestFocus(); return; }
        if (page.equals("settings")) {
            Object tag=content.getTag();
            if (tag instanceof ArrayList && !((ArrayList<View>)tag).isEmpty()) { ((ArrayList<View>)tag).get(0).requestFocus(); return; }
        }
        View widget=tabIndex==0&&board!=null?board.first():null;
        if (widget!=null) widget.requestFocus(); else focusFirst();
    }
    /** Under the greeting: empty — the date sits beside the clock, under the greeting. */
    private String greetingLine(){return "";}
    /** "Hello, <name>" with the name saved in Settings, else the build's greeting: "你好", or GRLC_GREETING /
     *  .local/greeting.txt (see build.sh). */
    private String welcome(){String name=prefs.getString("name","").trim();return name.isEmpty()?getString(R.string.greeting):"你好，"+name;}
    /** Settings → Your name: typed with the TV keyboard and kept only in this app's storage on the TV. */
    private void nameEditor(){
        LinearLayout body=new LinearLayout(this);body.setOrientation(LinearLayout.VERTICAL);
        TextView note=text("首页会用“你好”加上你的名字问候你。留空则只显示“你好”。",13,0xB3FFFFFF,"sans-serif");
        note.setMaxLines(2);note.setLineSpacing(px(3),1);body.addView(note,new LinearLayout.LayoutParams(-1,px(40)));
        EditText field=new EditText(this);field.setSingleLine(true);field.setText(prefs.getString("name",""));field.setSelection(field.getText().length());
        field.setHint("名字");field.setHintTextColor(0x66FFFFFF);field.setTextColor(Color.WHITE);field.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,px(17));
        field.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(24)});field.setPadding(px(16),0,px(16),0);
        field.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE|android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        field.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        Runnable ring=()->{GradientDrawable bg=shape(0x1FFFFFFF,12);if(field.hasFocus())bg.setStroke(px(1.5f),Color.WHITE);field.setBackground(bg);};ring.run();
        field.setOnFocusChangeListener((v,f)->{ring.run();if(f)navigationSound(0);});
        LinearLayout.LayoutParams fieldLp=new LinearLayout.LayoutParams(-1,px(46));fieldLp.topMargin=px(14);body.addView(field,fieldLp);
        Runnable save=()->{SettingSchema.edit(prefs).putString("name",field.getText().toString().trim()).apply();
            ((android.view.inputmethod.InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(field.getWindowToken(),0);
            closeOverlay(false);showPage("settings",false);controlsFocus(nameRow);};
        field.setOnEditorActionListener((v,action,e)->{if(action==android.view.inputmethod.EditorInfo.IME_ACTION_DONE){save.run();return true;}return false;});
        LinearLayout buttons=new LinearLayout(this);buttons.setOrientation(LinearLayout.HORIZONTAL);buttons.setGravity(Gravity.CENTER);
        LinearLayout a=new LinearLayout(this),b=new LinearLayout(this);a.setOrientation(LinearLayout.VERTICAL);b.setOrientation(LinearLayout.VERTICAL);
        buttons.addView(a,new LinearLayout.LayoutParams(px(120),px(rowHeight(42)+4)));
        LinearLayout.LayoutParams gap=new LinearLayout.LayoutParams(px(120),px(rowHeight(42)+4));gap.leftMargin=px(10);buttons.addView(b,gap);
        TextView done=(TextView)menuRow(a,"保存",false,save);done.setGravity(Gravity.CENTER);
        TextView clear=(TextView)menuRow(b,"清除",false,()->{field.setText("");field.requestFocus();});clear.setGravity(Gravity.CENTER);
        showDialog("贵姓芳名",body,buttons,false);
        root.post(()->{field.requestFocus();((android.view.inputmethod.InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).showSoftInput(field,0);});
    }
    private String greeting(){int h=Calendar.getInstance().get(Calendar.HOUR_OF_DAY);return h<5?"夜深了":h<12?"早上好":h<18?"下午好":"晚上好";}
    /** 第一行和当天的节日一天只算一次：农历、伊斯兰历、节气都是重活，秒针不该每秒重推一遍。
     *  键是本地日，所以跨天、改时区、夏令时都会自己失效。 */
    private void rollDay(Date now){
        long t=now.getTime();
        long key=Math.floorDiv(t+java.util.TimeZone.getDefault().getOffset(t),86400000L);
        if(key==dayCached)return;
        dayCached=key;
        String lunar=lunarDay(now),solar=dateFormat.format(now);
        dayLine=lunar.isEmpty()?solar:solar+" "+lunar;
        dayFestival=holiday(now);
    }
    private String today(){Date now=new Date();rollDay(now);return dayLine;}
    private String festivalToday(){Date now=new Date();rollDay(now);return dayFestival;}
    /** 首页与屏保各有独立的节日开关，默认都开。天气两行由各自的开关折叠，节日永远排在最后。 */
    private boolean festivalOn(boolean saver){return prefs.getBoolean(saver?"ss_holiday":"clock_holiday",true);}
    static final String[] LUNAR_MONTHS={"正月","二月","三月","四月","五月","六月","七月","八月","九月","十月","冬月","腊月"};
    static final String[] LUNAR_DAYS={"初一","初二","初三","初四","初五","初六","初七","初八","初九","初十",
            "十一","十二","十三","十四","十五","十六","十七","十八","十九","二十",
            "廿一","廿二","廿三","廿四","廿五","廿六","廿七","廿八","廿九","三十"};
    /** 农历月日，闰月冠「闰」，与节日同用本机系统日历。换算不出来时返回空串，第一行就只剩公历。 */
    private String lunarDay(Date now){
        try{
            android.icu.util.ChineseCalendar l=new android.icu.util.ChineseCalendar();l.setTime(now);
            int m=l.get(android.icu.util.ChineseCalendar.MONTH),d=l.get(android.icu.util.ChineseCalendar.DAY_OF_MONTH);
            if(m<0||m>=LUNAR_MONTHS.length||d<1||d>LUNAR_DAYS.length)return "";
            return (l.get(android.icu.util.ChineseCalendar.IS_LEAP_MONTH)!=0?"闰":"")+LUNAR_MONTHS[m]+LUNAR_DAYS[d-1];
        }catch(RuntimeException ignored){return "";}
    }
    static final String[] CLOCK_PLACES={"左上","中上","左中","正中"};
    static final String[] SAVER_PLACES={"左上","左中","左下","中上","正中","中下","右上","右中","右下"};
    static final String[] CLOCK_SIZES={"小","中","大"};
    static final float[] CLOCK_TIME={32,44,56},CLOCK_DATE={18,24,30};
    private int clockPos(){int v=prefs.getInt("clock_pos",0);return Math.max(0,Math.min(CLOCK_PLACES.length-1,v));}
    private int clockSize(){int v=prefs.getInt("clock_size",1);return Math.max(0,Math.min(CLOCK_SIZES.length-1,v));}
    private int saverClockPos(){int v=prefs.getInt("ss_clock_pos",0);return Math.max(0,Math.min(SAVER_PLACES.length-1,v));}
    private int saverClockSize(){int v=prefs.getInt("ss_clock_size",1);return Math.max(0,Math.min(CLOCK_SIZES.length-1,v));}
    /** Where a clock sits. 左上 is the corner the shell was built around, and the margins are the ones it has
     *  always used. On Home the middle row is lifted 20 units so 大 with a festival still stops above the
     *  widget row at y=344; the saver owns the whole screen and goes exactly where it is told. */
    private FrameLayout.LayoutParams clockParams(String place,boolean lift){
        int edge=px(28.8f),band=px(27),liftMargin=lift?px(40):0;
        FrameLayout.LayoutParams lp;
        switch (place) {
            case "中上": lp=new FrameLayout.LayoutParams(-2,-2,Gravity.CENTER_HORIZONTAL|Gravity.TOP);lp.topMargin=band;break;
            case "左中": lp=new FrameLayout.LayoutParams(-2,-2,Gravity.LEFT|Gravity.CENTER_VERTICAL);lp.leftMargin=edge;lp.bottomMargin=liftMargin;break;
            case "左下": lp=new FrameLayout.LayoutParams(-2,-2,Gravity.LEFT|Gravity.BOTTOM);lp.leftMargin=edge;lp.bottomMargin=band;break;
            case "正中": lp=new FrameLayout.LayoutParams(-2,-2,Gravity.CENTER);lp.bottomMargin=liftMargin;break;
            case "中下": lp=new FrameLayout.LayoutParams(-2,-2,Gravity.CENTER_HORIZONTAL|Gravity.BOTTOM);lp.bottomMargin=band;break;
            case "右上": lp=new FrameLayout.LayoutParams(-2,-2,Gravity.RIGHT|Gravity.TOP);lp.rightMargin=edge;lp.topMargin=band;break;
            case "右中": lp=new FrameLayout.LayoutParams(-2,-2,Gravity.RIGHT|Gravity.CENTER_VERTICAL);lp.rightMargin=edge;lp.bottomMargin=liftMargin;break;
            case "右下": lp=new FrameLayout.LayoutParams(-2,-2,Gravity.RIGHT|Gravity.BOTTOM);lp.rightMargin=edge;lp.bottomMargin=band;break;
            default: return pos(-2,-2,28.8f,27);
        }
        return lp;
    }
    private void placeClock(){
        if(clockRow==null)return;
        clockRow.setLayoutParams(clockParams(CLOCK_PLACES[clockPos()],true));
        clockRow.post(()->fitClockRows());
    }
    /** The clock is a Home thing: 设置 and 应用 never show it, so the switch on the settings page cannot put it
     *  over the settings page. The saver parks the row elsewhere and decides its own visibility. */
    private boolean showClock(){
        return prefs.getBoolean("clock",true)&&!clockIdleHidden&&!page.equals("settings")&&!page.equals("apps");
    }
    private void applyClockVisibility(){
        if(saverClock||clock==null)return;
        boolean show=showClock();
        String festival=festivalToday();
        boolean holidayVisible=show&&festivalOn(false)&&!festival.isEmpty();
        clock.setVisibility(show?View.VISIBLE:View.GONE);
        clockDate.setVisibility(show?View.VISIBLE:View.GONE);
        clockHoliday.setVisibility(holidayVisible?View.VISIBLE:View.GONE);
        // 时钟天气两行：各受各自开关控制，天气卡片不受影响。
        boolean w1 = switchOn("clock_w1"), w2 = switchOn("clock_w2");
        clockWeather1.setVisibility((show&&w1)?View.VISIBLE:View.GONE);
        clockWeather2.setVisibility((show&&w2)?View.VISIBLE:View.GONE);
        clockRow.post(()->fitClockRows());   // 节日行显隐会改变行框宽度，秒针不再每秒替它重排
        if(show&&started)tickClockNow();
    }
    /** 设置 → 首页 → 首页时钟 → 时钟大小 and 屏保 → 屏保时钟大小: 中 is the size the clock has always been
     *  (time 44 units, date 24). The saver keeps its own size, so the caller passes the one it wants. */
    private void applyClockSize(int i){
        if(clock==null)return;
        clock.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,px(CLOCK_TIME[i]));
        clockDate.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,px(CLOCK_DATE[i]));
        clockHoliday.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,px(CLOCK_DATE[i]));
        if(clockWeather1!=null)clockWeather1.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,px(CLOCK_DATE[i]*0.9f));
        if(clockWeather2!=null)clockWeather2.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,px(CLOCK_DATE[i]*0.9f));
        clockRow.post(()->fitClockRows());
    }
    /** Squeeze the date to 60% of its width, and further when it would run under the tab bar; then centre
     *  the date and the festival on the time row. A festival wider than the time is left-aligned instead,
     *  so a long name starts at the same left edge as the time rather than growing both ways.
     *  In the saver there is no tab bar to dodge — the row is measured against its own frame instead,
     *  which is the whole screen and lets the right-hand places use all of it. */
    private void fitClockRows(){
        if(clockDate==null||clockRow==null||tabBar==null||clock==null)return;
        String time=clock.getText().toString();
        if(time.isEmpty())return;
        float timeWidth=clock.getPaint().measureText(time);
        float visible=timeWidth;
        String value=clockDate.getText().toString();
        if(!value.isEmpty()){
            clockDate.setPivotX(0);
            float textWidth=clockDate.getPaint().measureText(value);
            if(textWidth>0){
                float start=clockRow.getLeft()+clockDate.getLeft();
                float limit=saverClock?saverRight()-px(28.8f):tabBar.getLeft()+tabBar.getTranslationX()-px(12);
                float available=limit-start;
                float scale=available>0?Math.min(.6f,available/textWidth):.6f;
                scale=Math.max(.3f,scale);
                clockDate.setScaleX(scale);
                // Centre inside the time row, but never shift the date past the tab bar.
                float shown=textWidth*scale;
                float shift=Math.max(0f,(timeWidth-shown)/2f);
                float room=Math.max(0f,available-shown);
                clockDate.setTranslationX(Math.min(shift,room));
                visible=Math.max(visible,clockDate.getTranslationX()+shown);
            }
        }
        if(clockHoliday!=null&&clockHoliday.getVisibility()==View.VISIBLE){
            String festival=clockHoliday.getText().toString();
            float shown=clockHoliday.getPaint().measureText(festival)*clockHoliday.getScaleX();
            clockHoliday.setTranslationX(shown>timeWidth?0f:Math.max(0f,(timeWidth-shown)/2f));
            visible=Math.max(visible,clockHoliday.getTranslationX()+shown);
        }
        // 天气两行：按原始宽度计入，不压缩，保证清晰可读。
        if(clockWeather1!=null&&clockWeather1.getVisibility()==View.VISIBLE){
            visible=Math.max(visible,clockWeather1.getPaint().measureText(clockWeather1.getText().toString()));
        }
        if(clockWeather2!=null&&clockWeather2.getVisibility()==View.VISIBLE){
            visible=Math.max(visible,clockWeather2.getPaint().measureText(clockWeather2.getText().toString()));
        }
        alignClockRow(visible);
    }
    /** 行框按未缩放的文字量宽，比看得见的字宽出一截，而 gravity 居中/靠右对齐的是行框，不是墨迹。
     *  把这一截空位平移补回来：居中补一半，靠右补全部，左边距写死的位置补 0（左上 一直是原样）。
     *  量的是三行合起来的可见宽度，所以长节日名撑宽行框时也不会把整块推歪。 */
    private void alignClockRow(float visible){
        if(!(clockRow.getLayoutParams() instanceof FrameLayout.LayoutParams))return;
        if(!clockRow.isLaidOut()){clockRow.post(()->fitClockRows());return;}   // 行框还没量出来，等布局走完再补
        int gravity=((FrameLayout.LayoutParams)clockRow.getLayoutParams()).gravity&Gravity.HORIZONTAL_GRAVITY_MASK;
        float slack=Math.max(0f,clockRow.getWidth()-visible);
        clockRow.setTranslationX(gravity==Gravity.CENTER_HORIZONTAL?slack/2f:gravity==Gravity.RIGHT?slack:0f);
    }
    /** The saver frame the clock is parked in spans the screen, so its right edge is the room the date has. */
    private float saverRight(){
        android.view.ViewParent p=clockRow.getParent();
        return p instanceof View ? ((View)p).getWidth() : px(960f);
    }
    /** Every festival that falls on this day, joined with a slash: two rules on the same date both show,
     *  the Chinese ones first. An ordinary day is "". */
    static String holiday(Date now){
        ArrayList<String> hits=new ArrayList<>();
        java.util.Calendar s=java.util.Calendar.getInstance();s.setTime(now);
        int y=s.get(java.util.Calendar.YEAR),m=s.get(java.util.Calendar.MONTH)+1,d=s.get(java.util.Calendar.DAY_OF_MONTH);
        if(m==1&&d==1)hits.add("元旦");
        if(m==1&&d==10)hits.add("警察节");
        if(m==3&&d==12)hits.add("植树节");
        if(m==4&&d==qingming(y))hits.add("清明节");
        if(m==5&&d==1)hits.add("劳动节");
        if(m==5&&d==4)hits.add("青年节");
        if(m==5&&d==12)hits.add("护士节");
        if(m==6&&d==1)hits.add("儿童节");
        if(m==7&&d==1)hits.add("建党节");
        if(m==7&&d==11)hits.add("那达慕大会");
        if(m==8&&d==1)hits.add("建军节");
        if(m==9&&d==10)hits.add("教师节");
        if(m==10&&d==1)hits.add("国庆节");
        if(m==11&&d==8)hits.add("记者节");
        if(m==11&&d==11)hits.add("单身节");
        // 西安事变（双十二事变），1936 年 12 月 12 日；时钟行只放简称。
        if(m==12&&d==12)hits.add("西安事变");
        // 南京大屠杀死难者国家公祭日，2014 年起每年 12 月 13 日；时钟行只放简称。
        if(m==12&&d==13)hits.add("国家公祭日");
        try{
            android.icu.util.IslamicCalendar islamic=new android.icu.util.IslamicCalendar();islamic.setTime(now);
            int im=islamic.get(android.icu.util.Calendar.MONTH)+1,id=islamic.get(android.icu.util.Calendar.DAY_OF_MONTH);
            if(im==10&&id==1)hits.add("开斋节");
            if(im==12&&id==10)hits.add("古尔邦节");
        }catch(RuntimeException ignored){}
        try{
            android.icu.util.ChineseCalendar l=new android.icu.util.ChineseCalendar();l.setTime(now);
            if(l.get(android.icu.util.ChineseCalendar.IS_LEAP_MONTH)==0){
                int lm=l.get(android.icu.util.ChineseCalendar.MONTH)+1,ld=l.get(android.icu.util.ChineseCalendar.DAY_OF_MONTH);
                if(lm==1&&ld==1)hits.add("春节");
                if(lm==1&&ld==15)hits.add("元宵节");
                if(lm==3&&ld==3)hits.add("三月三");
                if(lm==3&&ld==15)hits.add("三月街（大理）");
                if(lm==5&&ld==5)hits.add("端午节");
                if(lm==6&&ld==24)hits.add("火把节");
                // 雪顿节是藏历六月三十；系统没有藏历，用农历六月三十近似，并限定在八月，避免七月误报。
                if(lm==6&&ld==30&&m==8)hits.add("雪顿节");
                if(lm==7&&ld==7)hits.add("七夕");
                if(lm==7&&ld==15)hits.add("中元节");
                if(lm==8&&ld==14)hits.add("佤族新米节");
                if(lm==8&&ld==15)hits.add("中秋节");
                if(lm==9&&ld==9)hits.add("重阳节");
                if(lm==12&&ld==8)hits.add("腊八节");
                // 农历生日：三月十九、四月十七、五月初七、八月初八。
                if(lm==3&&ld==19||lm==4&&ld==17||lm==5&&ld==7||lm==8&&ld==8)hits.add("生日");
                // 除夕: the day before the first day of the next lunar year.
                android.icu.util.ChineseCalendar next=(android.icu.util.ChineseCalendar)l.clone();
                next.add(android.icu.util.Calendar.DATE,1);
                if(lm==12&&next.get(android.icu.util.ChineseCalendar.MONTH)==0&&next.get(android.icu.util.ChineseCalendar.DAY_OF_MONTH)==1)hits.add("除夕");
            }
        }catch(RuntimeException ignored){}
        // 24 节气：太阳黄经走到 285°+15°k 的那一天，每年现算，不查表。
        // 清明让给上面的「清明节」，这里跳过，免得相邻两天各报一个名字。
        int doy=s.get(java.util.Calendar.DAY_OF_YEAR),terms[]=solarTermDays(y);
        // 泼水节按天文日子报：太阳进入白羊宫那天（傣语「比迈」，恒星黄历的新年），每年在 4月13–15 之间浮动。
        // 州府的放假安排年年不同，德宏用的还是另一套大傣历（新年在 11 月），这里只认天象。
        if(terms[SPLASH]==doy)hits.add("泼水节");
        // 摸你黑：沧源佤族自治县自 2005 年起把公历 5 月 1—4 日定为「司岗里摸你黑狂欢节」，
        // 是县里定死的日子，不由历法推算；州府逐年公告的具体场次可能在这四天里挪动。
        if(m==5&&d>=1&&d<=4)hits.add("摸你黑（沧源）");
        for(int k=0;k<SOLAR_TERMS.length;k++)if(k!=6&&terms[k]==doy)hits.add(SOLAR_TERMS[k]);
        // 欧美常见节假日：固定日子在先，复活节一族和「第几个星期几」在后。
        if(m==2&&d==14)hits.add("情人节");
        if(m==3&&d==17)hits.add("圣帕特里克节");
        if(m==4&&d==1)hits.add("愚人节");
        if(m==7&&d==4)hits.add("美国独立日");
        if(m==10&&d==31)hits.add("万圣夜");
        if(m==11&&d==1)hits.add("诸圣节");
        if(m==12&&d==24)hits.add("平安夜");
        if(m==12&&d==25)hits.add("圣诞节");
        java.util.Calendar easter=easter(y);
        if(sameDay(s,easter))hits.add("复活节");
        if(sameDay(s,shift(easter,-2)))hits.add("耶稣受难日");
        if(sameDay(s,shift(easter,1)))hits.add("复活节星期一");
        if(sameDay(s,shift(easter,-46)))hits.add("圣灰星期三");
        // 母亲节 5 月第二个周日、父亲节 6 月第三个周日、美国感恩节 11 月第四个周四：用日期范围判第几周，
        // 时钟每分钟都要问一次，不必每次都造一个日历。
        int wd=s.get(java.util.Calendar.DAY_OF_WEEK);
        if(m==5&&wd==java.util.Calendar.SUNDAY&&d>=8&&d<=14)hits.add("母亲节");
        if(m==6&&wd==java.util.Calendar.SUNDAY&&d>=15&&d<=21)hits.add("父亲节");
        if(m==11&&wd==java.util.Calendar.THURSDAY&&d>=22&&d<=28)hits.add("感恩节");
        if(hits.isEmpty())return "";
        StringBuilder joined=new StringBuilder();
        for(String name:hits)joined.append(joined.length()==0?"":"/").append(name);
        return joined.toString();
    }
    /** 太阳到 285° 起算的 24 个黄经位置，正好是一年里的节气顺序：小寒在 1 月，冬至在 12 月。 */
    static final String[] SOLAR_TERMS={"小寒","大寒","立春","雨水","惊蛰","春分","清明","谷雨","立夏","小满","芒种","夏至",
        "小暑","大暑","立秋","处暑","白露","秋分","寒露","霜降","立冬","小雪","大雪","冬至"};
    /** 表里多出的一格：太阳进入白羊宫那天，即恒星黄历的新年，泼水节就锚在它上面。 */
    private static final int SPLASH=24;
    private static final java.util.HashMap<Integer,int[]> solarTermCache=new java.util.HashMap<>();
    /** Lahiri 岁差改正：回归黄道比恒星黄道超前的度数。恒星黄经 0° = 回归黄经减去它。 */
    private static double ayanamsa(int year){return 23.85+1.39697*((year-2000)/100.0);}
    /** Each year's 24 terms plus the Aries ingress as day-of-year numbers, computed once and kept;
     *  the clock asks every minute. */
    private static synchronized int[] solarTermDays(int year){
        int[] days=solarTermCache.get(year); if(days!=null)return days;
        days=new int[SOLAR_TERMS.length+1];
        double[] targets=new double[days.length];
        for(int k=0;k<SOLAR_TERMS.length;k++)targets[k]=285+15*k;
        targets[SPLASH]=ayanamsa(year)+360;
        final double DAY=86400000.0;
        java.util.Calendar c=java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"));
        c.clear(); c.set(year,java.util.Calendar.JANUARY,1,0,0,0);
        long t=c.getTimeInMillis();
        double prev=sunLongitude(t/DAY+2440587.5),acc=prev;
        int found=0;
        for(int guard=0;found<days.length&&guard<400;guard++){
            t+=(long)DAY;
            double cur=sunLongitude(t/DAY+2440587.5);
            double delta=(cur-prev+540)%360-180;   // the sun moves about a degree a day; undo the 360° jump
            prev=cur;
            double from=acc,to=acc+delta; acc=to;
            for(int j=0;j<days.length;j++)if(days[j]==0&&from<targets[j]&&to>=targets[j]){
                long cross=t-(long)DAY+Math.round((targets[j]-from)/(to-from)*DAY);
                java.util.Calendar at=java.util.Calendar.getInstance(); at.setTimeInMillis(cross);
                days[j]=at.get(java.util.Calendar.DAY_OF_YEAR);found++;
            }
        }
        solarTermCache.put(year,days);
        return days;
    }
    /** 太阳视黄经（度）。Meeus 的低精度式，误差几分钟，排节气够用。 */
    private static double sunLongitude(double jd){
        double T=(jd-2451545.0)/36525.0;
        double L=mod(280.4664567+36000.7698274*T+0.03032222*T*T,360);
        double M=mod(357.52911+35999.05029*T-0.0001537*T*T,360),r=Math.toRadians(M);
        double om=Math.toRadians(125.04-1934.136*T);
        return mod(L+1.914602*Math.sin(r)+0.019993*Math.sin(2*r)+0.000289*Math.sin(3*r)-0.00569-0.00478*Math.sin(om),360);
    }
    private static double mod(double v,double m){double r=v%m;return r<0?r+m:r;}
    /** 复活节：格里历的教会算法，3 月 22 日至 4 月 25 日之间。受难日、复活节次日、圣灰星期三都由它推。 */
    private static java.util.Calendar easter(int year){
        int a=year%19,b=year/100,cc=year%100,d=b/4,e=b%4,f=(b+8)/25,g=(b-f+1)/3,h=(19*a+b-d-g+15)%30,
            i=cc/4,k=cc%4,l=(32+2*e+2*i-h-k)%7,m=(a+11*h+22*l)/451,month=(h+l-7*m+114)/31,
            day=((h+l-7*m+114)%31)+1;
        java.util.Calendar out=java.util.Calendar.getInstance(); out.clear();
        out.set(year,month-1,day,12,0,0); out.set(java.util.Calendar.MILLISECOND,0);
        return out;
    }
    private static java.util.Calendar shift(java.util.Calendar from,int days){
        java.util.Calendar to=(java.util.Calendar)from.clone(); to.add(java.util.Calendar.DAY_OF_MONTH,days); return to;
    }
    private static boolean sameDay(java.util.Calendar a,java.util.Calendar b){
        return a.get(java.util.Calendar.YEAR)==b.get(java.util.Calendar.YEAR)
            &&a.get(java.util.Calendar.MONTH)==b.get(java.util.Calendar.MONTH)
            &&a.get(java.util.Calendar.DAY_OF_MONTH)==b.get(java.util.Calendar.DAY_OF_MONTH);
    }
    /** Qingming falls on 4 or 5 April; the usual century formula is exact enough for a date line. */
    private static int qingming(int year){int y=year%100;return (int)(y*.2422+4.81)-y/4;}
    private static final String[] WEEKDAYS={"周日","周一","周二","周三","周四","周五","周六"};
    /** The dates the clock's festival line will answer for, for the next `days` days: 月日, 星期 and festival
     *  (empty for an ordinary day). The clock itself only ever shows today, so without this the lunar and
     *  Islamic rules could only be checked by waiting for the date. */
    static ArrayList<String[]> upcomingHolidays(int days){
        ArrayList<String[]> out=new ArrayList<>();
        java.util.Calendar day=java.util.Calendar.getInstance();
        // Midday: a daylight-saving switch must not make one calendar day appear twice or be skipped.
        day.set(java.util.Calendar.HOUR_OF_DAY,12);day.set(java.util.Calendar.MINUTE,0);day.set(java.util.Calendar.SECOND,0);day.set(java.util.Calendar.MILLISECOND,0);
        for(int i=0;i<days;i++){
            Date at=day.getTime();
            out.add(new String[]{(day.get(java.util.Calendar.MONTH)+1)+"月"+day.get(java.util.Calendar.DAY_OF_MONTH)+"日",
                    WEEKDAYS[day.get(java.util.Calendar.DAY_OF_WEEK)-1],holiday(at)});
            day.add(java.util.Calendar.DAY_OF_MONTH,1);
        }
        return out;
    }
    /** 节日预览三列的横坐标：日期 / 星期 / 节假日，表头和各行共用同一份。 */
    private static final float DATE_X=22,WEEK_X=176,NAME_X=280;
    /** 设置 → 系统 → 节日预览: a date / weekday / festival table of the next three calendar months.
     *  历法换算（农历/伊斯兰历）一天要建多个 ICU 日历，三个月在主线程算是上百毫秒的卡顿：骨架先画，
     *  表格在 loader 里算完再填。 */
    private void holidayPreview(){
        FrameLayout o=openPageOverlay(0xE6000000);
        TextView title=text("节日预览",30,Color.WHITE,"sans-serif-medium");title.setLetterSpacing(-.02f);o.addView(title,pos(300,40,48,32));
        // 三个月，按日历月算而不是 90 天：跨年的那一段也跟着月份走。
        java.util.Calendar now=java.util.Calendar.getInstance();
        final String today=(now.get(java.util.Calendar.MONTH)+1)+"月"+now.get(java.util.Calendar.DAY_OF_MONTH)+"日";
        TextView note=text("未来三个月的节日  ·  农历与伊斯兰历按本机系统日历换算，可能相差一天  ·  按返回键关闭",16,0xC7FFFFFF,"sans-serif");
        o.addView(note,pos(864,24,48,76));
        // One table, not a stack of pills: three aligned columns, header on top, hairline under each row.
        // The header and the rule sit 10 further in than the box they are drawn beside: the list has its own
        // 10 of padding inside, and without the offset the columns land 20 px left of the values below them.
        FrameLayout head=new FrameLayout(this);o.addView(head,pos(844,26,58,102));
        head.addView(text("日期",15,0xB3FFFFFF,"sans-serif-medium"),pos(150,22,DATE_X,3));
        head.addView(text("星期",15,0xB3FFFFFF,"sans-serif-medium"),pos(96,22,WEEK_X,3));
        head.addView(text("节假日",15,0xB3FFFFFF,"sans-serif-medium"),pos(300,22,NAME_X,3));
        TextView count=text("正在计算…",14,0xB3FFFFFF,"sans-serif");count.setGravity(Gravity.RIGHT|Gravity.CENTER_VERTICAL);
        head.addView(count,pos(200,22,644,3));
        View rule=new View(this);rule.setBackgroundColor(0x33FFFFFF);o.addView(rule,pos(844,1.5f,58,130));
        LinearLayout list=scrollList(o,864,378,48,134);
        java.util.Calendar end=(java.util.Calendar)now.clone();end.add(java.util.Calendar.MONTH,3);
        int span=0;for(java.util.Calendar c=(java.util.Calendar)now.clone();c.before(end);c.add(java.util.Calendar.DAY_OF_MONTH,1))span++;
        final int days=span;
        loader.execute(()->{
            ArrayList<String[]> lines=new ArrayList<>();
            for(String[] day:upcomingHolidays(days))if(!day[2].isEmpty())lines.add(day);   // 只列有节日的日子：空白行比表格本身更显眼
            runOnUiThread(()->{
                if(overlay!=o)return;   // 页面已经关掉：不填了
                count.setText(lines.isEmpty()?"":"共 "+lines.size()+" 天 · 上下键滚动");
                if(lines.isEmpty()){
                    TextView none=text("这三个月里没有查到节日。",18,0xC7FFFFFF,"sans-serif");o.addView(none,pos(400,28,58,168));
                    return;
                }
                fillHolidayRows(list,lines,today);
            });
        });
    }
    /** The rows of 节日预览: a month label per section, today highlighted, hairline under each row. */
    private void fillHolidayRows(LinearLayout list,ArrayList<String[]> lines,String today){
        String month=null;boolean firstMonth=true;
        for(String[] line:lines){
            // A month label breaks the run, so the year change reads as a section instead of a jump in the dates.
            String m=line[0].substring(0,line[0].indexOf('月')+1);
            if(!m.equals(month)){
                month=m;
                TextView mh=text(m,16,0xB3FFFFFF,"sans-serif-medium");mh.setGravity(Gravity.CENTER_VERTICAL);
                LinearLayout.LayoutParams mp=new LinearLayout.LayoutParams(-1,px(34));mp.topMargin=px(firstMonth?0:12);
                list.addView(mh,mp);firstMonth=false;
            }
            final boolean isToday=line[0].equals(today);
            FrameLayout row=new FrameLayout(this);
            row.setFocusable(true);row.setFocusableInTouchMode(true);row.setSoundEffectsEnabled(false);
            if(isToday){View stub=new View(this);stub.setBackground(shape(0xFFFFD08A,2));row.addView(stub,pos(3,18,3,22));}
            TextView d=text(line[0],20,isToday?Color.WHITE:0xE6FFFFFF,"sans-serif-medium");d.setSingleLine(true);row.addView(d,pos(150,28,DATE_X,13));
            TextView w=text(line[1],18,isToday?0xFFFFD08A:0xC7FFFFFF,"sans-serif");w.setSingleLine(true);row.addView(w,pos(96,28,WEEK_X,14));
            TextView f=text(line[2],20,0xFFFFD08A,"sans-serif-medium");f.setSingleLine(true);f.setEllipsize(android.text.TextUtils.TruncateAt.END);row.addView(f,pos(560,28,NAME_X,13));
            View line1=new View(this);line1.setBackgroundColor(0x14FFFFFF);row.addView(line1,pos(844,1,12,55));
            Runnable paint=()->{boolean focused=row.hasFocus();row.setBackground(shape(focused?0x1FFFFFFF:Color.TRANSPARENT,10));row.setElevation(px(focused?4:0));};
            paint.run();
            row.setOnFocusChangeListener((v,focused)->{paint.run();if(focused)navigationSound(list.indexOfChild(row));});
            row.setOnClickListener(v->{});
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,px(56));row.setLayoutParams(lp);
            list.addView(row);
        }
        for(int i=0;i<list.getChildCount();i++)if(list.getChildAt(i).isFocusable()){root.post(list.getChildAt(i)::requestFocus);break;}
    }
    private void focusNearestTile(float x){Tile best=nearestTile(x);if(best!=null)best.requestFocus();}
    private Tile nearestTile(float x){
        Tile best=null;float d=Float.MAX_VALUE;int[] l=new int[2];
        boolean home=page.equals("home");
        for(Tile t:tiles){
            if(home){if(t.index/6!=homeRowPage)continue;}
            else if(t.index>=6)break;
            t.getLocationOnScreen(l);float e=Math.abs(l[0]+t.getWidth()/2f-x);if(e<d){d=e;best=t;}
        }
        if(best!=null){lastDirectionY=1;lastDirectionX=0;}
        return best;
    }
    /** The tile under this one. A last row with fewer than six items still catches the whole row above it:
     *  the column is clamped to the last item, so the D-pad never falls through on a short row. */
    private int tileBelow(int index){
        int size=tiles.size();
        if(size==0)return -1;
        if(index+6<size)return index+6;
        int rows=(size+5)/6;
        if(index/6<rows-1)return Math.min((rows-1)*6+index%6,size-1);
        return -1;
    }
    /** What the Home widgets need from the launcher: sizes, colours, sounds, the hero line and app details. */
    private final WidgetBoard.Host boardHost=new WidgetBoard.Host(){
        public float unit(){return unit;}
        public boolean light(){return light;}
        public boolean motion(){return MainActivity.this.motion();}
        public void step(int index){navigationSound(index);}
        public void open(){sound();}
        public void hero(String key,String title,String detail){holdGreeting=false;homeGreeting=false;setHero(key,title,detail);}
        public View up(){return tabs.get(0);}
        public View down(float x){return nearestTile(x);}
        public void pageChanged(boolean onHouse,int direction){if(board!=null)homePage=board.index;showHouse(onHouse,direction);}
        public View houseEntry(int direction){if(houseWidgets==null)return null;return direction<0||houseWidgets.scenes.isEmpty()?houseWidgets.cover:houseWidgets.scenes.get(0);}
        public void nudgeHouse(int direction){
            if(houseWidgets==null||!motion())return;final HouseWidgets h=houseWidgets;h.animate().cancel();
            h.animate().translationX(direction*px(10)).setDuration(110).setInterpolator(ease).withEndAction(()->h.animate().translationX(0).setDuration(380).setInterpolator(new OvershootInterpolator(1.4f)).start()).start();
        }
        public App app(String pkg){return appIndex.get(pkg);}
        public View art(String pkg){App a=appIndex.get(pkg);return a==null?null:new Art(a);}
        public void launch(String pkg){App a=appIndex.get(pkg);if(a!=null)MainActivity.this.launch(a);else Toast.makeText(MainActivity.this,"这个应用没有安装。",Toast.LENGTH_SHORT).show();}
        public void start(Intent intent){try{startActivity(intent);overridePendingTransition(0,0);}catch(RuntimeException e){Toast.makeText(MainActivity.this,"这台电视无法打开它。",Toast.LENGTH_SHORT).show();}}
        public void settings(String page){openSettings(page);}
        public void weatherDetail(JSONObject data,String city,int slot){weatherScreen(data,city,slot);}
        public SharedPreferences prefs(){return prefs;}
        public Activity activity(){return MainActivity.this;}
    };
    /** Opens the TV's own settings. Every launch is checked, so a TV without a page can never take 脱岗TV down. */
    private void openSettings(String page){
        if("notification".equals(page)){
            if(TvSettings.notificationAccess(this))return;
            if(TvSettings.open(this,"root")){
                Toast.makeText(this,"请在电视设置的「应用」中找到「通知访问」，允许 脱岗TV。",Toast.LENGTH_LONG).show();
            }else notice("通知访问","这台电视没有通知访问设置页。请在电脑上运行：adb shell cmd notification allow_listener cn.grlctv.yn/cn.grlctv.yn.MediaListener");
            return;
        }
        if(!TvSettings.open(this,page))notice("系统设置","这台电视没有可打开的系统设置页面。");
    }
    /** 首页时钟 → 第一城市 · 自动定位：打开立刻重查一次（不等第二天的校正），关闭立刻换回手动选的城市。 */
    private void cityAutoSwitched(boolean on){
        if(on)SettingSchema.edit(prefs).remove("weather_city_at").apply();
        followLocation();
        if(board!=null)board.refresh();
    }
    /** 城市默认跟着电视的网络位置：在后台查一次，查到就把天气卡换成那个城市。
     *  查不到什么都不做 — Cities.fallback() 已经按电视时区给默认城市，中国大陆正是昆明。 */
    private void followLocation(){
        if(!Cities.dueForLocation(prefs))return;
        weatherLoader.execute(()->{
            Cities.City found=Cities.locate(this);
            if(found==null){SettingSchema.edit(prefs).putLong("weather_city_at",System.currentTimeMillis()).apply();return;}
            boolean changed=!found.id.equals(Cities.selected(this,prefs).id);
            Cities.saveLocated(prefs,found);
            if(changed)root.post(()->{if(board!=null)board.refresh();});
        });
    }
    /** 时钟天气是否用华氏：跟随「温度单位」，自动则按美洲时区判断（跟天气卡片一致）。 */
    private boolean clockFahrenheit(){
        String u=prefs.getString("temp_unit","auto");
        if(!u.equals("auto"))return u.equals("f");
        return TimeZone.getDefault().getID().startsWith("America/");
    }
    /** 第二城市：weather2_city 存的 id，查不到就返回 null。 */
    private Cities.City clockW2City(){return Cities.byId(this,prefs.getString("weather2_city",""));}
    /** 第二城市设置行右侧显示的城市名。 */
    private String labelClockWeather2(){Cities.City c=clockW2City();return c==null?"未选择":c.name;}
    /** 把两行时钟天气都对齐到当前城市和单位：缓存超过 30 分钟或没有缓存时重新取。 */
    private void refreshClockWeather(){
        if(clockWeather1==null)return;
        boolean f=clockFahrenheit();
        if(switchOn("clock_w1")||prefs.getBoolean("ss_w1",true))fetchClockWeather(Cities.selected(this,prefs),f,"w1");
        if(switchOn("clock_w2")||prefs.getBoolean("ss_w2",false))fetchClockWeather(clockW2City(),f,"w2");
    }
    /** 把一座城市的时钟天气取回来并缓存 30 分钟；有新鲜缓存就直接用，不用再联网。 */
    private void fetchClockWeather(final Cities.City city,final boolean fahrenheit,final String which){
        if(city==null){root.post(()->{TextView v=which.equals("w1")?clockWeather1:clockWeather2;if(v!=null)v.setText("");});return;}
        String key="clock_"+which,identity=city.id+"|"+(fahrenheit?"F":"C");
        long at=prefs.getLong(key+"_at",0);String cached=prefs.getString(key+"_json","");
        if(!identity.equals(prefs.getString(key+"_key","")))cached="";
        final String saved=cached;
        if(!saved.isEmpty())root.post(()->{if(clockWeatherMatches(city,fahrenheit,which))applyClockWeather(saved,which);});
        if(!saved.isEmpty()&&System.currentTimeMillis()-at<30*60000L)return;
        weatherLoader.execute(()->{
            JSONObject result=null;
            try{result=WeatherData.load(city,fahrenheit);}catch(Exception e){
                android.util.Log.w("GrlcWeather","clock weather "+which+" failed",e);
            }
            final JSONObject done=result;
            root.post(()->{
                if(!clockWeatherMatches(city,fahrenheit,which))return;
                if(done!=null){
                    SettingSchema.edit(prefs).putString(key+"_json",done.toString()).putLong(key+"_at",System.currentTimeMillis()).putString(key+"_key",identity).apply();
                    applyClockWeather(done.toString(),which);
                }else if(!saved.isEmpty())applyClockWeather(saved,which);
            });
        });
    }
    private boolean clockWeatherMatches(Cities.City city,boolean fahrenheit,String which){
        Cities.City current=which.equals("w1")?Cities.selected(this,prefs):clockW2City();
        return current!=null&&current.id.equals(city.id)&&clockFahrenheit()==fahrenheit;
    }
    /** 把取回来的 JSON 填进对应的天气行：「城市 多云 26° 28°/18°」。 */
    private void applyClockWeather(String json,String which){
        try{
            JSONObject d=new JSONObject(json);
            JSONObject cur=d.optJSONObject("current");
            JSONArray days=d.optJSONArray("daily");
            String text=cur==null?"":cur.optString("text","");
            double temp=cur==null?Double.NaN:cur.optDouble("temp",Double.NaN);
            double high=Double.NaN,low=Double.NaN;
            if(days!=null&&days.length()>0){JSONObject day=days.optJSONObject(0);if(day!=null){high=day.optDouble("high",Double.NaN);low=day.optDouble("low",Double.NaN);}}
            String cityName;
            if(which.equals("w1"))cityName=Cities.selected(this,prefs).name;
            else{Cities.City c=clockW2City();cityName=c==null?"第二城市":c.name;}
            StringBuilder s=new StringBuilder(cityName);
            if(!text.isEmpty()){s.append(' ').append(text);s.append(' ');}
            if(!Double.isNaN(temp))s.append(Math.round(temp)).append('°');
            if(!Double.isNaN(high)&&!Double.isNaN(low))s.append(' ').append(Math.round(high)).append('°').append('/').append(Math.round(low)).append('°');
            TextView v=which.equals("w1")?clockWeather1:clockWeather2;
            if(v!=null)v.setText(s.toString());
        }catch(Exception ignored){}
    }
    /** Full seven-day and three-hourly forecast, opened from the Home weather card. 可在两座城市间上下切换。 */
    private void weatherScreen(JSONObject data,String city,int slot){
        if(data==null)return;
        FrameLayout o=openPageOverlay(0xF20B0B0D);
        // 另一座城市的缓存也一起带进详细页，供上下键切换。
        JSONObject other=null;String otherCity=null;
        Cities.City c2=Cities.byId(this,prefs.getString("weather2_city",""));
        if(c2!=null){
            try{
                int otherSlot=slot==1?0:1;
                String ck=otherSlot==1?"weather2_json":"weather_json";
                String key="v5|"+(otherSlot==1?c2.id:Cities.selected(this,prefs).id)+"|"+(WeatherWidget.fahrenheit(prefs)?"F":"C");
                String raw=prefs.getString(ck,"");
                if(!raw.isEmpty()&&key.equals(prefs.getString(ck+"_key","")))other=new JSONObject(raw);
                otherCity=otherSlot==1?c2.name:Cities.selected(this,prefs).name;
            }catch(Exception ignored){}
        }
        WeatherScreen.show(this,o,data,city,other,otherCity,unit);
    }
    /** The Smart Home page slides in or out with the widget pages; it polls House Control only while shown. */
    private void showHouse(boolean show,int direction){
        if(houseWidgets==null)return;final HouseWidgets h=houseWidgets;h.animate().cancel();
        if(show){
            // The 3D renderer wakes once the page has landed: resuming WebGL mid-slide cost frames on this stick.
            h.setVisibility(View.VISIBLE);if(!motion())h.setActive(started);else h.postDelayed(()->{if(houseWidgets==h&&board!=null&&board.onHouse())h.setActive(started);},480);
            if(motion()){h.setTranslationX(direction*px(72));h.setAlpha(0);h.animate().translationX(0).alpha(1).setDuration(460).setStartDelay(40).setInterpolator(ease).withLayer().start();}
            else{h.setTranslationX(0);h.setAlpha(1);}
        } else {
            h.setActive(false);
            Runnable hide=()->{if(houseWidgets==h&&board!=null&&!board.onHouse()){h.setVisibility(View.INVISIBLE);h.setTranslationX(0);h.setAlpha(1);}};
            if(motion())h.animate().translationX(-direction*px(56)).alpha(0).setDuration(240).setInterpolator(ease).withLayer().withEndAction(hide).start();else hide.run();
        }
    }
    /** Apps opened from 脱岗TV, newest first: Up Next falls back to them without usage access. */
    private void remember(String pkg){
        ArrayList<String> list=new ArrayList<>();list.add(pkg+":"+System.currentTimeMillis());
        for(String e:prefs.getString("recent","").split(","))if(!e.isEmpty()&&!e.startsWith(pkg+":")&&list.size()<12)list.add(e);
        SettingSchema.edit(prefs).putString("recent",android.text.TextUtils.join(",",list)).apply();
    }
    private String sceneDetail(String id){
        String app=sceneApp(id),opens=app.isEmpty()?"":" · 打开 "+appLabel(app);
        switch(id){
            case "bright":return "所有灯全亮"+opens;
            case "cozy":return "傍晚的温暖低光"+opens;
            case "movie":return "灯光调暗，电视后方透出暖光"+opens;
            case "night":return "只留床头灯"+opens;
            case "away":return "离家时全部关闭"+opens;
            default:return "一键切换氛围"+opens;
        }
    }
    private void showGreeting() {
        homeGreeting=true;
        if(heroTitle==null || !page.equals("home"))return;
        setHero("@greeting",welcome(),greetingLine());
    }
    /** Cross-fades the hero to a new title and line. */
    private void setHero(String key,String title,String detail){
        if(heroTitle==null||key.equals(heroKey))return;heroKey=key;
        final TextView t=heroTitle,d=heroDescription;
        t.animate().cancel();d.animate().cancel();
        // An app's line is a poem, set vertically in the right margin; everything else stays a plain horizontal caption.
        // 设置 → 外观 → 诗歌 off keeps an app row to its name, with the app's own description as a horizontal line.
        final boolean appKey=!key.startsWith("@")&&!key.contains(":")&&key.contains(".");
        final String line=detail==null?"":detail;
        final boolean poemMode=appKey&&verseOn();
        heroAppRow=appKey;
        final Verse poem=heroPoem;
        if(poem!=null){poem.animate().cancel();poem.setText(poemMode?line:"");poem.setVisibility(poemMode?View.VISIBLE:View.GONE);}
        boolean showLine=poemMode?false:(appKey?!line.isEmpty():true);
        d.setVisibility(showLine?View.VISIBLE:View.GONE);
        // 天气那一条最长（天气现象 + 风 + 湿度 + 高/低），整条横铺会扫过屏幕正中，压在 中上/正中 的时钟上。
        // 它锁在右半区：宽度 331，从 x=600 起，最多三行小字；剩下的信息（空气质量、逐小时）按 OK 在天气页里看。
        final boolean capped=key.equals("weather")&&showLine;
        LinearLayout.LayoutParams dlp=(LinearLayout.LayoutParams)d.getLayoutParams();
        dlp.width=capped?px(331):px(864);
        d.setLayoutParams(dlp);
        d.setSingleLine(!capped);
        d.setMaxLines(capped?3:1);
        d.setEllipsize(android.text.TextUtils.TruncateAt.END);
        if(!poemMode)d.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,px(capped?13:16));
        // The weather line falls on the sky and the water of the wallpaper, where 13-unit white disappears. A soft
        // wide shadow only glows there, so it gets a tight, dark one instead; the other hero lines keep the soft one.
        if(capped&&!light)d.setShadowLayer(px(6),0,px(1),0xB3000000);else shadow(d,8);
        if(!motion()){t.setText(title);if(!poemMode)d.setText(line);t.setAlpha(1);d.setAlpha(1);t.setTranslationY(0);d.setTranslationY(0);if(poem!=null){poem.setAlpha(1);poem.setTranslationY(0);}return;}
        t.animate().alpha(0).translationY(-px(4)).setDuration(90).withEndAction(()->{
            if(heroTitle!=t||!heroKey.equals(key))return;
            t.setText(title);t.setTranslationY(px(8));
            t.animate().alpha(1).translationY(0).setDuration(300).setInterpolator(ease).start();
            if(poemMode){
                if(poem!=null){
                    poem.setTranslationY(px(8));poem.setAlpha(0);
                    poem.animate().alpha(1).translationY(0).setDuration(360).setStartDelay(40).setInterpolator(ease).start();
                }
            }else if(showLine){
                d.setText(line);d.setTranslationY(px(5));d.setAlpha(0);
                d.animate().alpha(1).translationY(0).setDuration(360).setStartDelay(30).setInterpolator(ease).start();
            }
        }).start();
        if(!poemMode)d.animate().alpha(0).setDuration(90).start();
    }
    /** The hero line for an app row: the app's own description, else a fresh poem while 诗歌 is on. */
    private String appLine(App app){return app.description!=null?app.description:(verseOn()?Poems.next():"");}
    private App appByPackage(String pkg){for(App a:apps)if(a.pkg.equals(pkg))return a;return null;}
    /** Pressing 诗歌 in 设置 re-draws the hero at once, the way 时钟 does. Only app rows carry a poem. */
    private void verseChanged(){
        if(heroTitle==null||heroKey.isEmpty()||!heroAppRow)return;
        App app=appByPackage(heroKey);if(app==null)return;
        heroKey="";setHero(app.pkg,app.label,appLine(app));
    }
    private void selectApp(App app) {
        selectedPackage=app.pkg;
        if(holdGreeting){holdGreeting=false;return;}
        if(heroTitle==null || !page.equals("home")) return;
        homeGreeting=false;
        // No bespoke caption for this app: a fresh poem each time it takes focus, so moving along the row keeps changing the line.
        setHero(app.pkg,app.label,appLine(app));
    }

    private void launch(App app) {
        try {
            Intent intent=getPackageManager().getLeanbackLaunchIntentForPackage(app.pkg);
            if (intent==null) intent=getPackageManager().getLaunchIntentForPackage(app.pkg);
            if (intent==null) throw new ActivityNotFoundException();
            sound(); startActivity(intent);overridePendingTransition(0,0);remember(app.pkg);
            if(board!=null)board.refresh();
        } catch (RuntimeException error) { Toast.makeText(this,"无法打开这个应用，它可能正在更新。",Toast.LENGTH_SHORT).show(); discover(); }
    }

    private String sceneApp(String scene){try{JSONObject saved=new JSONObject(prefs.getString("scene_app_packages","{}"));if(saved.has(scene))return saved.optString(scene);}catch(Exception ignored){}return scene.equals("movie")?"com.netflix.ninja":"";}
    private String appLabel(String pkg){if(pkg.isEmpty())return "无";for(App app:apps)if(app.pkg.equals(pkg))return app.label;return pkg;}
    /* ---------- overlays: menus, notices and the wallpaper picker (no stock dialogs) ---------- */
    /** 三级菜单关闭后要回到的父菜单（返回键和 OK 选择两条路径共用）。 */
    private Runnable menuBackTarget;
    /** 三级菜单按返回键时退回父菜单，而不是跳回设置页一级。 */
    private void backToMenu(Runnable parent){
        menuBackTarget=parent;
        overlayCancel=()->{ if(page.equals("settings")) root.post(parent); };
    }
    /** 三级菜单选择一项后：先关菜单、重建设置页，再退回父菜单（而不是停在设置页一级）。
     *  延迟重开，避开 closeOverlay 收尾时把焦点还给旧行。 */
    private void finishToParent(){
        Runnable parent=menuBackTarget;
        menuBackTarget=null;
        overlayCancel=null;
        closeOverlay(false);
        if(page.equals("settings"))showPage("settings",false);
        if(parent!=null)root.post(parent);else if(page.equals("settings"))controlsFocus(wallpaperRow);
    }
    /** notice 弹窗按「完成」时退回父菜单；没有父菜单就按普通关闭处理。 */
    private void noticeDone(Runnable onDone){
        closeOverlay(false);
        if(onDone!=null&&page.equals("settings"))root.post(onDone);
    }
    private View nav(){return (View)tabs.get(0).getParent().getParent();}
    private ValueAnimator tabMove;
    private int focusedTab(){for(int i=0;i<tabs.size();i++)if(tabs.get(i).hasFocus())return i;return -1;}
    private int pageTab(){return page.equals("apps")?1:page.equals("settings")?2:0;}
    /** The three words carry their own state, the way the Wi-Fi glyph does: no bar, no pill. The focused word
     *  brightens and lifts; the current page's word stays brighter than the other two. */
    private void moveTabIndicator(boolean animate){
        if(tabs.isEmpty())return;
        int focused=focusedTab();
        final float[] fromScale=new float[tabs.size()];final int[] fromText=new int[tabs.size()];
        for(int i=0;i<tabs.size();i++){TextView t=(TextView)tabs.get(i);fromScale[i]=t.getScaleX();fromText[i]=t.getCurrentTextColor();}
        if(tabMove!=null)tabMove.cancel();
        ArgbEvaluator argb=new ArgbEvaluator();
        tabMove=ValueAnimator.ofFloat(0,1);
        tabMove.addUpdateListener(a->{float f=(float)a.getAnimatedValue();
            for(int i=0;i<tabs.size();i++){TextView t=(TextView)tabs.get(i);
                t.setTextColor((int)argb.evaluate(f,fromText[i],i==focused?ink(0xFF):ink(i==pageTab()?0xFF:0xA6)));
                float to=i==focused?1.14f:1f,s=fromScale[i]+(to-fromScale[i])*f;t.setScaleX(s);t.setScaleY(s);}});
        if(!animate||!motion()){tabMove.setDuration(0);}else{tabMove.setDuration(280);tabMove.setInterpolator(ease);}
        tabMove.start();
    }
    private FrameLayout overlay;private View overlayReturn;private Runnable overlayCancel;
    private boolean chromeHidden;
    private void closeOverlay(boolean cancelled){
        if(overlay==null)return;final FrameLayout o=overlay;overlay=null;Runnable c=overlayCancel;overlayCancel=null;if(cancelled&&c!=null)c.run();
        trapFocus(false);
        // A fade's end action is skipped when the animation is cancelled, which left the picker stuck over Home:
        // the closing overlay takes no focus, and is removed on a timer, not by the animation.
        o.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);o.animate().cancel();
        final boolean restore=chromeHidden;chromeHidden=false;
        Runnable done=()->{root.removeView(o);if(restore)showChrome();};
        if(motion()){o.animate().alpha(0).setDuration(180).start();root.postDelayed(done,200);}else done.run();
        if(overlayReturn!=null){View r=overlayReturn;overlayReturn=null;root.post(r::requestFocus);}
        // 关掉的就是「从本机或 U 盘添加」面板：已拆下的行的选中记录和重绘回调一并放掉，不再多持一份引用。
        if(o==devicePanel){deviceVisible.clear();deviceCheckPainters.clear();deviceImportButton=null;}
        if(lanSettingsRefreshPending)root.post(this::refreshLanSettingsPage);
    }
    private void showChrome(){
        homeChromeIdleHidden=false;clockIdleHidden=false;
        content.setVisibility(View.VISIBLE);tabBar.setVisibility(View.VISIBLE);
        clockRow.setVisibility(View.VISIBLE);networkGlyph.setVisibility(View.VISIBLE);settingsGlyph.setVisibility(View.VISIBLE);
        if(hero!=null)hero.setVisibility(View.VISIBLE);
        applyClockVisibility();
    }
    /** A page-sized overlay (天气, 关于, 支持) hides the clock, the tab bar and the page under its scrim;
     *  at 95% opacity their white text still showed through as ghost lettering. The wallpaper stays. */
    private FrameLayout openPageOverlay(int scrim){
        FrameLayout o=openOverlay(scrim);
        chromeHidden=true;
        content.setVisibility(View.INVISIBLE);tabBar.setVisibility(View.INVISIBLE);
        clockRow.setVisibility(View.INVISIBLE);networkGlyph.setVisibility(View.INVISIBLE);settingsGlyph.setVisibility(View.INVISIBLE);
        return o;
    }
    private void trapFocus(boolean on){int mode=on?ViewGroup.FOCUS_BLOCK_DESCENDANTS:ViewGroup.FOCUS_BEFORE_DESCENDANTS;content.setDescendantFocusability(mode);((ViewGroup)nav()).setDescendantFocusability(mode);if(networkGlyph!=null)networkGlyph.setFocusable(!on);if(settingsGlyph!=null)settingsGlyph.setFocusable(!on);}
    private FrameLayout openOverlay(int scrim){
        // One overlay replacing another (About → Support) keeps the original place to return to.
        View back=overlay!=null?overlayReturn:getCurrentFocus();overlayReturn=null;closeOverlay(false);overlayReturn=back;
        trapFocus(true); // the page and tabs behind a dialog take no focus while it is open
        overlay=new FrameLayout(this);overlay.setBackgroundColor(scrim);overlay.setClipChildren(false);overlay.setTranslationZ(px(120));
        root.addView(overlay,new FrameLayout.LayoutParams(-1,-1));
        if(motion()){overlay.setAlpha(0);overlay.animate().alpha(1).setDuration(220).setInterpolator(ease).start();}
        return overlay;
    }
    private static final float DIALOG_WIDTH=520f,DIALOG_HEIGHT=455f,DIALOG_MODULE=5f;
    private FrameLayout showDialog(String title,View body,LinearLayout actions,boolean pageOverlay){
        float dialogW=DIALOG_WIDTH,dialogH=DIALOG_HEIGHT;
        int anchorX=0,anchorY=0;boolean anchored=false;
        if(!pageOverlay&&page.equals("settings")&&settingsTitle!=null&&settingsFrame!=null
                &&settingsFrame.getWidth()>0&&settingsFrame.getHeight()>0){
            int[] titlePos=new int[2],framePos=new int[2];
            settingsTitle.getLocationInWindow(titlePos);settingsFrame.getLocationInWindow(framePos);
            int top=titlePos[1],bottom=framePos[1]+settingsFrame.getHeight();
            int right=framePos[0]+settingsFrame.getWidth();
            android.text.Layout titleLayout=settingsTitle.getLayout();
            float textWidth=titleLayout!=null&&titleLayout.getLineCount()>0
                    ?titleLayout.getLineWidth(0):settingsTitle.getPaint().measureText("设置");
            int left=titlePos[0]+settingsTitle.getCompoundPaddingLeft()+settingsTitle.getScrollX()+Math.round(textWidth);
            float rawW=(right-left)/unit,rawH=(bottom-top)/unit;
            dialogW=Math.max(DIALOG_MODULE,Math.round(rawW/DIALOG_MODULE)*DIALOG_MODULE);
            dialogH=Math.max(DIALOG_MODULE,Math.round(rawH/DIALOG_MODULE)*DIALOG_MODULE);
            anchorX=right-px(dialogW);anchorY=bottom-px(dialogH);anchored=true;
        }
        float inner=dialogW-48;
        body.measure(View.MeasureSpec.makeMeasureSpec(px(inner),View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED));
        float bodyH=Math.max(rowHeight(42),body.getMeasuredHeight()/unit);
        float actionsH=0;
        if(actions!=null){
            actions.measure(View.MeasureSpec.makeMeasureSpec(px(inner),View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED));
            actionsH=Math.max(rowHeight(42)+4,actions.getMeasuredHeight()/unit);
        }
        float contentH=dialogH-74f-18f-actionsH;
        float visibleBody=Math.min(bodyH,contentH);
        float bodyY=74f;
        FrameLayout o=pageOverlay?openPageOverlay(SCRIM):openOverlay(SCRIM);
        FrameLayout panel=panel(24);panel.setClipChildren(true);
        FrameLayout.LayoutParams lp=new FrameLayout.LayoutParams(px(dialogW),px(dialogH));
        if(pageOverlay||!page.equals("settings"))lp.gravity=Gravity.CENTER;
        else if(anchored){lp.gravity=Gravity.LEFT|Gravity.TOP;lp.leftMargin=anchorX;lp.topMargin=anchorY;}
        else{lp.gravity=Gravity.LEFT|Gravity.TOP;lp.leftMargin=px(26);lp.topMargin=px(84);}
        o.addView(panel,lp);
        TextView heading=text(title,20,Color.WHITE,"sans-serif-medium");
        heading.setSingleLine(true);heading.setEllipsize(android.text.TextUtils.TruncateAt.END);
        panel.addView(heading,pos(inner,28,24,23));
        if(bodyH>contentH+.5f){
            FocusScrollView scroll=new FocusScrollView();scroll.setClipChildren(true);scroll.setClipToPadding(true);
            scroll.setVerticalFadingEdgeEnabled(true);scroll.setFadingEdgeLength(px(24));
            scroll.addView(body,new FrameLayout.LayoutParams(-1,-2));
            panel.addView(scroll,pos(inner,contentH,24,74));
        }else panel.addView(body,pos(inner,visibleBody,24,bodyY));
        if(actions!=null)panel.addView(actions,pos(inner,actionsH,24,dialogH-18-actionsH));
        if(motion()){panel.setAlpha(0);panel.setScaleX(.97f);panel.setScaleY(.97f);panel.setTranslationY(px(8));
            panel.animate().alpha(1).scaleX(1).scaleY(1).translationY(0).setDuration(220).setInterpolator(ease).start();}
        return o;
    }
    /** 设置 → 外观 → 大字号：设置行、菜单行的文字放大一档（行高只长一点点，防 1.25 倍字挤行）。
     *  只动这两类长文本；应用名、小组件、时钟的盒子是写死的，放大了会互相压盖——时钟有自己的「时钟大小」。 */
    static final String[] TEXT_SIZES={"标准","大"};
    private boolean bigText(){return prefs.getInt("text_size",0)==1;}
    private float rowText(float size){return bigText()?size*1.25f:size;}
    private float rowHeight(float height){return bigText()?height*1.07f:height;}
    private TextView menuRow(LinearLayout list,String label,boolean checked,Runnable action){
        return menuRow(list,label,checked,15f,action);
    }
    private TextView menuRow(LinearLayout list,String label,boolean checked,float size,Runnable action){
        boolean fitWidth=page.equals("settings");
        TextView row=text(label,rowText(size),Color.WHITE,"sans-serif-medium");row.setGravity(Gravity.CENTER_VERTICAL);row.setPadding(px(fitWidth?12:18),0,px(fitWidth?12:18),0);
        row.setSingleLine(true);row.setEllipsize(android.text.TextUtils.TruncateAt.END);row.setFocusable(true);row.setFocusableInTouchMode(true);row.setSoundEffectsEnabled(false);
        if(checked)row.setCompoundDrawablePadding(px(8));
        Runnable paint=()->{
            boolean f=row.hasFocus();String value=(checked?"✓  ":"")+label;float base=rowText(size);
            row.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,px(base));row.setText(value);
            if(fitWidth)row.post(()->{
                float available=row.getWidth()-row.getPaddingLeft()-row.getPaddingRight()-px(4);
                float measured=row.getPaint().measureText(value);
                if(available>0&&measured>available){
                    float fitted=base*available/measured;row.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,px(Math.max(base*.72f,fitted)));
                }
            });
            row.setBackground(f?shape(0xF7FFFFFF,12):null);row.setTextColor(f?0xFF111827:Color.WHITE);
        };
        paint.run();
        row.setOnFocusChangeListener((v,f)->{paint.run();row.animate().cancel();if(motion())row.animate().scaleX(f?1.02f:1).scaleY(f?1.02f:1).setDuration(240).setInterpolator(ease).start();if(f)navigationSound(list.indexOfChild(row));});
        row.setOnClickListener(v->{sound();action.run();});
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,px(rowHeight(42)));lp.bottomMargin=px(4);list.addView(row,lp);return row;
    }
    /** A centred glass menu. pick receives the chosen index. */
    private void menu(String title,String[] items,int checked,java.util.function.IntConsumer pick){
        menu(title,items,checked,15f,pick);
    }
    private void menu(String title,String[] items,int checked,float size,java.util.function.IntConsumer pick){
        LinearLayout list=new LinearLayout(this);list.setOrientation(LinearLayout.VERTICAL);list.setPadding(px(4),px(4),px(4),px(4));list.setClipToPadding(false);list.setClipChildren(false);
        View first=null;
        for(int i=0;i<items.length;i++){
            final int index=i;
            View r=menuRow(list,items[i],i==checked,size,()->{closeOverlay(false);pick.accept(index);});
            // 上下键到边界时留在菜单内：第一行按上、最后一行按下不再往外跳，避免"第一行上面还有一行"的错觉。
            r.setOnKeyListener((v,key,event)->{
                if(event.getAction()!=KeyEvent.ACTION_DOWN)return false;
                if(key==KeyEvent.KEYCODE_DPAD_UP||key==KeyEvent.KEYCODE_DPAD_DOWN){
                    int next=index+(key==KeyEvent.KEYCODE_DPAD_UP?-1:1);
                    if(next<0||next>=items.length)return true;
                    View target=list.getChildAt(next);
                    if(target!=null)target.requestFocus();
                    return true;
                }
                return false;
            });
            if(i==Math.max(0,checked)||first==null&&i==0)first=r;
        }
        showDialog(title,list,null,false);
        final View focus=first;root.post(()->{if(focus!=null)focus.requestFocus();});
    }
    /** 脱岗TV's own yes/no dialog; the safe answer keeps the focus so a stray OK never removes anything. */
    private void confirm(String title,String message,String action,Runnable onYes){
        TextView body=text(message,14,0xC7FFFFFF,"sans-serif");body.setLineSpacing(px(5),1);
        LinearLayout list=new LinearLayout(this);list.setOrientation(LinearLayout.VERTICAL);
        menuRow(list,"取消",false,()->closeOverlay(false));
        menuRow(list,action,false,()->{closeOverlay(false);onYes.run();});
        showDialog(title,body,list,false);
        root.post(()->{View f=list.getChildAt(0);if(f!=null)f.requestFocus();});
    }
    private void notice(String title,String message){
        notice(title,message,14f);
    }
    private void notice(String title,String message,float size){
        TextView body=text(message,size,0xC7FFFFFF,"sans-serif");body.setLineSpacing(px(5),1);
        LinearLayout list=new LinearLayout(this);list.setOrientation(LinearLayout.VERTICAL);
        View done=menuRow(list,"完成",false,()->closeOverlay(true));((TextView)done).setGravity(Gravity.CENTER);
        showDialog(title,body,list,false);root.post(done::requestFocus);
    }
    /** Full-screen wallpaper picker: moving between thumbnails previews each wallpaper live. */
    private void wallpaperPicker(){
        final int saved=wallpaperStyle();
        FrameLayout o=openOverlay(Color.TRANSPARENT);
        wallpaper.restoreBuiltin(); // a photo wallpaper steps aside while the built-in scenes are previewed
        // 视频层排在场景面之上，不摘掉的话这里的预览全被它盖住；返回时再挂回去。
        wallpaper.closeVideo();
        overlayCancel=()->{wallpaper.show(saved);if(customWallpaper()!=null)wallpaper.applyCustom();wallpaper.applied=null;wallpaper.syncFrame();content.animate().alpha(1).setDuration(260).start();nav().animate().alpha(1).setDuration(260).start();sceneryShade.animate().alpha(1).setDuration(260).start();if(page.equals("settings"))root.post(this::wallpaperMenu);};
        content.animate().alpha(0).setDuration(240).start();nav().animate().alpha(0).setDuration(240).start();sceneryShade.animate().alpha(0).setDuration(300).start();
        View fade=new View(this);fade.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,new int[]{0x00000000,0x99000000,0xE6000000}));o.addView(fade,pos(960,260,0,280));
        TextView name=text(WALLPAPERS[saved],34,Color.WHITE,"sans-serif-medium");name.setLetterSpacing(-.02f);name.setShadowLayer(px(10),0,px(1),0x66000000);o.addView(name,pos(600,44,48,338));
        TextView hint=text(photoWallpaper()&&wallExt().isEmpty()?"按 OK 换成内置壁纸  ·  按返回继续使用手机照片":"按 OK 选择  ·  按返回保留当前壁纸",18,0xC7FFFFFF,"sans-serif");o.addView(hint,pos(700,26,49,384));
        LinearLayout row=new LinearLayout(this);row.setClipChildren(false);row.setClipToPadding(false);o.addView(row,pos(864,80,48,430));
        ArrayList<View> cells=new ArrayList<>();
        for(int i=0;i<WALLPAPERS.length;i++){
            final int index=i;
            FrameLayout cell=new FrameLayout(this);cell.setFocusable(true);cell.setFocusableInTouchMode(true);cell.setSoundEffectsEnabled(false);cell.setClipToOutline(true);
            cell.setBackground(shape(0xFF101521,12));
            ImageView img=new ImageView(this);img.setScaleType(ImageView.ScaleType.CENTER_CROP);img.setImageResource(PHOTOS[i]);cell.addView(img,new FrameLayout.LayoutParams(-1,-1));
            GradientDrawable ring=shape(Color.TRANSPARENT,12);ring.setStroke(px(1.5f),i==saved?0xCCFFFFFF:0x33FFFFFF);cell.setForeground(ring);
            cell.setOnFocusChangeListener((v,f)->{
                GradientDrawable r=shape(Color.TRANSPARENT,12);r.setStroke(px(f?2:1.5f),f?Color.WHITE:index==saved?0xCCFFFFFF:0x33FFFFFF);cell.setForeground(r);cell.setElevation(px(f?18:2));
                cell.animate().cancel();float s=f?1.16f:1;if(motion())cell.animate().scaleX(s).scaleY(s).translationY(f?-px(4):0).setDuration(420).setInterpolator(spring).start();else{cell.setScaleX(s);cell.setScaleY(s);}
                if(f){name.setText(WALLPAPERS[index]);wallpaper.show(index);navigationSound(index);}
            });
            cell.setOnClickListener(v->{sound();SettingSchema.edit(prefs).putInt("wallpaper",index).remove("wall_file").putString("wall_ext","").putString("wp_src","").apply();
                wpPool=null;wallpaper.frame=null;wallpaper.applied=null;wallpaper.cycleIndex=0;
                light=themeLight();overlayCancel=null;closeOverlay(false);
                content.animate().alpha(1).setDuration(260).start();nav().animate().alpha(1).setDuration(260).start();sceneryShade.animate().alpha(1).setDuration(260).start();wallpaper.update();showPage("settings",false);controlsFocus(0);});
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(px(100),px(56));if(i>0)lp.leftMargin=px(9);row.addView(cell,lp);cells.add(cell);
        }
        root.post(()->cells.get(saved).requestFocus());
    }

    /** Non-comment lines of a res/raw text file, split on "|". */
    private ArrayList<String[]> rawLines(int id){
        ArrayList<String[]> out=new ArrayList<>();
        try(java.io.BufferedReader r=new java.io.BufferedReader(new java.io.InputStreamReader(getResources().openRawResource(id),java.nio.charset.StandardCharsets.UTF_8))){
            String line;while((line=r.readLine())!=null){line=line.trim();if(!line.isEmpty()&&!line.startsWith("#"))out.add(line.split("\\s*\\|\\s*",-1));}
        }catch(java.io.IOException ignored){}
        return out;
    }
    private String about(String key){for(String[] l:rawLines(R.raw.about))if(l[0].startsWith(key+"="))return l[0].substring(key.length()+1);return "";}
    private String version(){try{return getPackageManager().getPackageInfo(getPackageName(),0).versionName;}catch(PackageManager.NameNotFoundException e){return "";}}
    private ImageView qr(String name){ImageView img=new ImageView(this);img.setScaleType(ImageView.ScaleType.FIT_CENTER);img.setBackground(shape(Color.WHITE,12));img.setPadding(px(5),px(5),px(5),px(5));
        int id=getResources().getIdentifier(name,"drawable",getPackageName());if(id!=0)img.setImageResource(id);return img;}
    /** Credits, links and a QR code to the source. */
    private void aboutScreen(){
        LinearLayout body=new LinearLayout(this);body.setOrientation(LinearLayout.VERTICAL);
        body.addView(text("版本："+version(),17,0xB3FFFFFF,"sans-serif"),new LinearLayout.LayoutParams(-1,px(24)));
        LinearLayout.LayoutParams authorLp=new LinearLayout.LayoutParams(-1,px(30));authorLp.topMargin=px(6);body.addView(text("作者："+about("author"),20,Color.WHITE,"sans-serif-medium"),authorLp);
        TextView desc=text("脱岗TV是为Android TV设计的简洁电视桌面应用，没有广告，隐私保护，所有设置都留在这台电视机上。",18,0xC7FFFFFF,"sans-serif");desc.setLineSpacing(px(5),1);
        LinearLayout.LayoutParams descLp=new LinearLayout.LayoutParams(-1,-2);descLp.topMargin=px(10);body.addView(desc,descLp);
        String[] handles={about("x"),about("github")};StringBuilder joined=new StringBuilder();
        for(String h:handles)if(!h.isEmpty()){if(joined.length()>0)joined.append('\n');joined.append(h.replaceFirst("^https?://",""));}
        if(joined.length()>0){TextView link=text(joined.toString(),15,0xB3FFFFFF,"sans-serif");link.setLineSpacing(px(4),1);
            LinearLayout.LayoutParams linkLp=new LinearLayout.LayoutParams(-1,-2);linkLp.topMargin=px(10);body.addView(link,linkLp);}
        LinearLayout actions=new LinearLayout(this);actions.setOrientation(LinearLayout.HORIZONTAL);actions.setGravity(Gravity.CENTER);
        LinearLayout wrap=new LinearLayout(this);wrap.setOrientation(LinearLayout.VERTICAL);actions.addView(wrap,new LinearLayout.LayoutParams(px(200),px(rowHeight(42)+4)));
        View done=menuRow(wrap,"完成",false,18f,()->closeOverlay(false));((TextView)done).setGravity(Gravity.CENTER);
        showDialog("脱岗TV",body,actions,true);root.post(done::requestFocus);
    }
    /** Three codes: WeChat pay, Alipay pay in the middle, WeChat reward — cut out of the posters the author supplied. */
    private void supportScreen(){
        FrameLayout o=openPageOverlay(0xF20B0B0D);
        TextView title=text("支持作者",30,Color.WHITE,"sans-serif-medium");title.setLetterSpacing(-.02f);o.addView(title,pos(700,40,48,36));
        TextView body=text("请支持作者（自愿）\n脱岗TV 是免费没有广告的电视应用，如果你喜欢，请赞助支持作者。",19,0xC7FFFFFF,"sans-serif");
        body.setLineSpacing(px(5),1);o.addView(body,pos(800,60,48,80));
        String[][] tips={
            {"微信收款码","扫码后输入金额即可","qr_wx_pay","打开微信 → 扫一扫"},
            {"支付宝收款码","扫码后输入金额即可","qr_ali_pay","打开支付宝 → 扫一扫"},
            {"微信赞赏码","金额随意，都是一份心意","qr_wx_tip","打开微信 → 扫一扫"},
        };
        float w=(864-2*16)/3f;
        for(int i=0;i<tips.length;i++){
            float x=48+i*(w+16);
            FrameLayout card=new FrameLayout(this);card.setBackground(shape(0x1AFFFFFF,18));o.addView(card,pos(w,340,x,142));
            TextView name=text(tips[i][0],20,Color.WHITE,"sans-serif-medium");name.setSingleLine(true);card.addView(name,pos(w-28,26,14,13));
            TextView note=text(tips[i][1],16,0xB3FFFFFF,"sans-serif");note.setSingleLine(true);note.setEllipsize(android.text.TextUtils.TruncateAt.END);card.addView(note,pos(w-28,24,14,43));
            float side=200;card.addView(qr(tips[i][2]),pos(side,side,(w-side)/2,72));
            TextView hint=text(tips[i][3],15,0xB3FFFFFF,"sans-serif");hint.setGravity(Gravity.CENTER);card.addView(hint,pos(w-28,24,14,308));
        }
        LinearLayout list=new LinearLayout(this);list.setOrientation(LinearLayout.VERTICAL);o.addView(list,pos(140,rowHeight(42),410,486));
        View done=menuRow(list,"完成",false,18f,()->closeOverlay(false));((TextView)done).setGravity(Gravity.CENTER);root.post(done::requestFocus);
    }
    // Stock launchers that grlc.sh may have switched off to let 脱岗TV be the home screen.
    static final String[] STOCK_HOMES={"com.google.android.tvlauncher","com.google.android.apps.tv.launcherx","com.google.android.leanbacklauncher"};
    private Intent homeIntent(){return new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);}
    private boolean grlcIsHome(){ResolveInfo r=getPackageManager().resolveActivity(homeIntent(),PackageManager.MATCH_DEFAULT_ONLY);return r!=null&&r.activityInfo!=null&&getPackageName().equals(r.activityInfo.packageName);}
    private void homeScreen(){
        if(!grlcIsHome()){notice("主屏幕","要把 脱岗TV 设为主屏幕，请在一台与本电视连接同一 Wi-Fi 的电脑上运行  ./grlc.sh home。部分电视也可以在 设置 → 应用 → 默认应用 中选择。",18f);return;}
        menu("主屏幕",new String[]{"保留 脱岗TV","返回电视自带的主屏幕"},0,18f,choice->{if(choice==1)restoreHome();});
    }
    /** Hands Home back to the TV's own launcher. A launcher switched off over ADB can only be switched on over ADB. */
    private void restoreHome(){
        PackageManager pm=getPackageManager();boolean off=false;
        for(String pkg:STOCK_HOMES)try{int state=pm.getApplicationEnabledSetting(pkg);off|=state==PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER||state==PackageManager.COMPONENT_ENABLED_STATE_DISABLED;}catch(IllegalArgumentException notInstalled){}
        ResolveInfo other=null;
        for(ResolveInfo r:pm.queryIntentActivities(homeIntent(),0)){String pkg=r.activityInfo.packageName;if(pkg.equals(getPackageName())||pkg.equals("com.android.tv.settings")||pkg.contains("setupwraith")||pkg.contains("provision"))continue;if(other==null||r.priority>other.priority)other=r;}
        if(off||other==null){notice("返回电视自带的主屏幕","电视自带的主屏幕当前处于关闭状态，脱岗TV 不能自己把它打开。要恢复，需要在电脑上用 ADB 手动重新启用电视自带桌面（这会改动系统设置，需要你自己确认后再做）。",18f);return;}
        pm.clearPackagePreferredActivities(getPackageName());
        startActivity(homeIntent().setComponent(new ComponentName(other.activityInfo.packageName,other.activityInfo.name)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }
    private void sceneApps(){
        if(!house){notice("场景应用","场景来自 House Control TV。安装后即可在首页控制灯光。");return;}
        JSONObject plan=lastHome==null?null:lastHome.optJSONObject("plan");
        JSONArray scenes=plan==null?null:plan.optJSONArray("scenes");
        if(scenes==null||scenes.length()==0){notice("场景应用","请先打开一次首页，让 脱岗TV 从 House Control 读取你的场景。");return;}
        ArrayList<String> ids=new ArrayList<>(),names=new ArrayList<>(),titles=new ArrayList<>();
        for(int i=0;i<scenes.length();i++){JSONObject scene=scenes.optJSONObject(i);if(scene==null)continue;ids.add(scene.optString("id"));titles.add(scene.optString("name"));names.add(scene.optString("name")+"   →   "+appLabel(sceneApp(scene.optString("id"))));}
        menu("场景结束后打开应用",names.toArray(new String[0]),-1,index->{
            ArrayList<String> labels=new ArrayList<>();labels.add("无 — 留在首页");int current=0;String chosen=sceneApp(ids.get(index));
            for(int i=0;i<apps.size();i++){labels.add(apps.get(i).label);if(apps.get(i).pkg.equals(chosen))current=i+1;}
            menu("场景："+titles.get(index),labels.toArray(new String[0]),current,choice->{
                try{JSONObject saved=new JSONObject(prefs.getString("scene_app_packages","{}"));saved.put(ids.get(index),choice==0?"":apps.get(choice-1).pkg);SettingSchema.edit(prefs).putString("scene_app_packages",saved.toString()).apply();}catch(Exception ignored){}
                root.post(this::sceneApps);
            });
        });
    }
    /** true when the scene opens an app: the 3D card becomes the screen and flies into the modelled TV. */
    private boolean sceneApplied(String id){
        String pkg=sceneApp(id);if(pkg.isEmpty()||sceneTransition)return false;App target=null;for(App app:apps)if(app.pkg.equals(pkg))target=app;
        if(target==null){Toast.makeText(this,"场景应用没有安装。",Toast.LENGTH_SHORT).show();return false;}
        final App selected=target;if(!motion()||houseWidgets==null){launch(selected);return false;}
        sceneTransition=true;content.setTranslationZ(px(40));
        sceneVeil=new View(this);sceneVeil.setBackgroundColor(Color.BLACK);sceneVeil.setAlpha(0);sceneVeil.setFocusable(true);sceneVeil.setFocusableInTouchMode(true);sceneVeil.setOnKeyListener((v,k,e)->true);sceneVeil.setTranslationZ(px(200));root.addView(sceneVeil,new FrameLayout.LayoutParams(-1,-1));sceneVeil.requestFocus();
        final int flight=1500;
        wallpaper.pauseAmbient();
        hero.animate().alpha(0).translationY(-px(6)).setDuration(360).setInterpolator(ease).withLayer().start();
        for(Tile t:tiles)t.animate().alpha(0).translationY(px(14)).setDuration(420).setInterpolator(ease).withLayer().start();
        nav().animate().alpha(0).setDuration(320).withLayer().start();
        if(clock!=null)clock.animate().alpha(0).setDuration(320).start();
        brand.animate().alpha(0).setDuration(320).start();
        if(board!=null)board.dots.animate().alpha(0).setDuration(260).start();
        houseWidgets.fadeControls(260);houseWidgets.portalToTV(flight);
        sceneVeil.animate().alpha(1).setStartDelay(flight-420).setDuration(420).setInterpolator(new PathInterpolator(.5f,0f,1f,1f)).start();
        // Delays follow the system animation scale, like the animations themselves.
        handler.postDelayed(()->{if(sceneTransition&&started)launch(selected);},Math.round((flight+40)*Math.max(.01f,Build.VERSION.SDK_INT>=33?ValueAnimator.getDurationScale():1f)));
        return true;
    }
    private void resetSceneTransition(){
        sceneTransition=false;if(sceneVeil!=null){sceneVeil.animate().cancel();root.removeView(sceneVeil);sceneVeil=null;}if(content!=null)content.setTranslationZ(0);if(hero!=null){hero.animate().cancel();hero.setAlpha(1);hero.setTranslationY(0);}nav().animate().cancel();nav().setAlpha(1);if(clock!=null){clock.animate().cancel();clock.setAlpha(1);}if(brand!=null){brand.animate().cancel();brand.setAlpha(1);}if(sceneryShade!=null){sceneryShade.animate().cancel();sceneryShade.setAlpha(page.equals("settings")?1:0);}for(Tile t:tiles){t.animate().cancel();t.setAlpha(1);t.setTranslationY(0);}if(board!=null){board.dots.animate().cancel();board.dots.setAlpha(1);}if(houseWidgets!=null)houseWidgets.resetPortal();
    }

    private void appMenu(App app) {
        movingApp=null;
        Set<String> hidden=new HashSet<>(prefs.getStringSet("hidden",Collections.emptySet()));
        boolean canRemove=canUninstall(app.pkg);
        String[] all={"打开","移动","移动到第一位",hidden.contains(app.pkg)?"在首页显示":"从首页隐藏","应用信息","卸载应用"};
        String[] choices=Arrays.copyOf(all,canRemove?6:5);
        menu(app.label,choices,-1,index-> {
            if (index==0) { launch(app); return; }
            if (index==1) { startMove(app); return; }
            if (index==4) { if(!TvSettings.appInfo(MainActivity.this,app.pkg))appInfo(app); return; }
            if (index==5) { uninstall(app); return; }
            ArrayList<String> ids=order();
            if (index==2) { ids.remove(app.pkg); ids.add(0,app.pkg); hidden.remove(app.pkg); }
            if (index==3) { if (hidden.contains(app.pkg)) hidden.remove(app.pkg); else hidden.add(app.pkg); }
            SettingSchema.edit(prefs).putString("order",android.text.TextUtils.join(",",ids)).putStringSet("hidden",hidden).apply();
            selectedPackage=app.pkg;showPage(page,true);
        });
    }

    /** Picks an app up: the direction keys slide it past its neighbours, OK or Back puts it down. */
    private void startMove(App app){
        movingApp=app.pkg;
        for(Tile tile:tiles) if(tile.app.pkg.equals(app.pkg)){
            if(page.equals("home")){homeRowPage=tile.index/6;showHomePage(false);}
            tile.requestFocus();break;
        }
        Toast.makeText(this,"按方向键移动，按 OK 放下。",Toast.LENGTH_SHORT).show();
    }
    private void endMove(){
        if(movingApp==null)return;
        movingApp=null;
        Toast.makeText(this,"位置已保存。",Toast.LENGTH_SHORT).show();
    }

    /** Swaps the moving tile with its neighbour in both the views and the saved order.
     *  A left/right step only moves the neighbour, so the picked-up tile keeps focus and keeps gliding. */
    private void moveTile(int from,int to){
        if(from==to||from<0||to<0||from>=tiles.size()||to>=tiles.size())return;
        Tile a=tiles.get(from),b=tiles.get(to);
        ViewGroup ra=(ViewGroup)a.getParent(),rb=(ViewGroup)b.getParent();
        if(ra==null||rb==null)return;
        String pa=a.app.pkg,pb=b.app.pkg;
        int ca=ra.indexOfChild(a),cb=rb.indexOfChild(b);
        if(ra==rb && Math.abs(ca-cb)==1){
            ra.removeView(b);
            ra.addView(b,ca<cb?ca:cb+1);
        }else{
            ra.removeView(a);rb.removeView(b);
            ra.addView(b,Math.min(ca,ra.getChildCount()));
            rb.addView(a,Math.min(cb,rb.getChildCount()));
        }
        tiles.set(from,b);tiles.set(to,a);
        a.index=to;b.index=from;
        fixRow(ra);if(rb!=ra)fixRow(rb);
        ArrayList<String> ids=order();
        int ia=ids.indexOf(pa),ib=ids.indexOf(pb);
        if(ia>=0&&ib>=0){Collections.swap(ids,ia,ib);SettingSchema.edit(prefs).putString("order",android.text.TextUtils.join(",",ids)).apply();}
        navigationSound(to);
        a.post(a::requestFocus);
    }
    /** Six tiles per row: the first sits flush, the others keep their gutter after a swap. */
    private void fixRow(ViewGroup row){
        for(int i=0;i<row.getChildCount();i++){
            View child=row.getChildAt(i);
            LinearLayout.LayoutParams lp=(LinearLayout.LayoutParams)child.getLayoutParams();
            lp.width=px(page.equals("home")?114f:130.667f);lp.height=px(page.equals("home")?64:96);lp.leftMargin=i==0?0:px(page.equals("home")?28.8f:16);
            child.setLayoutParams(lp);
        }
    }
    /** The box exposes no app-info page, so gather what that page would show into one panel. */
    private void appInfo(App app){
        String details="名称："+app.label+"\n包名："+app.pkg;
        try{
            PackageInfo info=getPackageManager().getPackageInfo(app.pkg,0);
            ApplicationInfo ai=info.applicationInfo;
            SimpleDateFormat day=new SimpleDateFormat("yyyy-MM-dd",Locale.US);
            details="名称："+app.label+"\n版本："+info.versionName+"（"+info.versionCode+"）\n包名："+app.pkg
                    +"\n安装："+day.format(new Date(info.firstInstallTime))
                    +"\n更新："+day.format(new Date(info.lastUpdateTime));
            if(ai!=null){
                long bytes=new File(ai.sourceDir).length();
                details+="\n大小："+String.format(Locale.US,"%.1f MB",bytes/1048576f)
                        +"\n来源："+((ai.flags&ApplicationInfo.FLAG_SYSTEM)!=0?"系统应用":"已安装应用");
            }
        }catch(PackageManager.NameNotFoundException gone){
            details="名称："+app.label+"\n包名："+app.pkg+"\n这个应用已经不在这台电视上了。";
        }
        TextView body=text(details,14,0xC7FFFFFF,"sans-serif");body.setLineSpacing(px(4),1);
        LinearLayout list=new LinearLayout(this);list.setOrientation(LinearLayout.VERTICAL);
        View done=menuRow(list,"完成",false,()->closeOverlay(false));((TextView)done).setGravity(Gravity.CENTER);
        showDialog("应用信息",body,list,false);root.post(done::requestFocus);
    }
    private boolean canUninstall(String pkg){
        if(pkg.equals(getPackageName()))return false;
        try{
            ApplicationInfo info=getPackageManager().getApplicationInfo(pkg,0);
            return (info.flags&ApplicationInfo.FLAG_SYSTEM)==0||(info.flags&ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)!=0;
        }catch(PackageManager.NameNotFoundException e){return false;}
    }
    /** Asks first inside 脱岗TV, then hands the package to the system's own uninstall dialog. 脱岗TV never removes
     *  another app by itself: cancel on either screen changes nothing. */
    private void uninstall(App app){
        confirm("卸载应用","要从这台电视上卸载“"+app.label+"”吗？\n它保存的数据也会一起删除。","卸载",()->systemUninstall(app));
    }
    private void systemUninstall(App app){
        Uri uri=Uri.parse("package:"+app.pkg);
        Intent uninstall=new Intent(Intent.ACTION_UNINSTALL_PACKAGE,uri).putExtra(Intent.EXTRA_RETURN_RESULT,true);
        Intent delete=new Intent(Intent.ACTION_DELETE,uri).putExtra(Intent.EXTRA_RETURN_RESULT,true);
        for(Intent intent:new Intent[]{uninstall,delete}){
            if(getPackageManager().resolveActivity(intent,0)==null)continue;
            try{
                startActivityForResult(intent,REQ_UNINSTALL);
                overridePendingTransition(0,0);
                return;
            }catch(RuntimeException ignored){ /* try the other action, then the app details page */ }
        }
        notice("无法卸载","这台电视没有提供卸载界面。可以在系统的“设置 → 应用”里卸载“"+app.label+"”。");
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        if(request==REQ_UNINSTALL){
            // The list still shows the removed app until the packages are read again.
            handler.postDelayed(this::discover,600);
        }else if(request==REQ_OPEN){
            if(result==RESULT_OK&&data!=null&&data.getData()!=null) importPicked(data.getData());
        }else if(request==REQ_SCREEN_MIRROR){
            if(result==RESULT_OK&&data!=null){
                ScreenMirrorService.start(this,result,data);
                if(overlay!=null&&"grlc.control".equals(overlay.getTag()))controlScreen();
            }else notice("同屏触控","未允许屏幕共享，同屏触控没有开启。");
        }else if(request==SafStore.REQUEST_TREE||request==SafStore.REQUEST_FILE_TREE){
            if(SafStore.takeResult(this,request,result,data)&&overlay!=null)controlScreen();
        }
    }

    /* ---------- Photos and videos from a phone: library, upload page, screen saver ---------- */
    private TextView uploadStatus;
    private int received;

    private String mediaSummary(){ int n=MediaLibrary.items(this).size(); boolean photo=phonePhotoWallpaper(); return n==0?(photo?"使用中":"添加"):(photo?n+" 个 · 使用中":n+" 个"); }
    private String saverSummary(){ int m=prefs.getInt("ss_minutes",0); return m<=0?"关闭":m+" 分钟"; }
    /** Seconds each photo stays on screen in the saver. Videos always play to their end. */
    private int slideSeconds(){return Math.max(5,prefs.getInt("ss_interval",60));}
    private String intervalSummary(){int s=slideSeconds();return s<60?s+" 秒":s%60==0?s/60+" 分钟":s/60+" 分 "+s%60+" 秒";}

    /** 设置 → 外观 → 屏保: the saver's own submenu — what it cycles, how long before it starts, and whether the
     *  clock rides on it, with the saver clock's own position and size. Picking an entry comes back here. */
    private void saverMenu(){
        String[] items={
            "屏保内容 · "+saverSourceSummary(),
            "屏保时长 · "+saverSummary(),
            "屏保时钟 · "+(saverClockOn()?"打开":"关闭"),
            "屏保时钟位置 · "+SAVER_PLACES[saverClockPos()],
            "屏保时钟大小 · "+CLOCK_SIZES[saverClockSize()],
            "屏保天气 · 第一城市 · "+(prefs.getBoolean("ss_w1",true)?"打开":"关闭"),
            "屏保天气 · 第二城市 · "+(prefs.getBoolean("ss_w2",false)?"打开":"关闭"),
            "屏保节日 · "+(prefs.getBoolean("ss_holiday",true)?"打开":"关闭"),
            "屏保视频声音 · "+(prefs.getBoolean("ss_vid_sound",true)?"有声":"静音")};
        menu("屏保",items,-1,index->{
            if(index==0)saverSourceMenu();
            else if(index==1)saverDurationMenu();
            else if(index==2){SettingSchema.edit(prefs).putBoolean("ss_clock",!saverClockOn()).apply();saverMenu();}
            else if(index==3)saverPlaceMenu();
            else if(index==4)saverSizeMenu();
            else if(index==5){SettingSchema.edit(prefs).putBoolean("ss_w1",!prefs.getBoolean("ss_w1",true)).apply();refreshClockWeather();saverMenu();}
            else if(index==6){SettingSchema.edit(prefs).putBoolean("ss_w2",!prefs.getBoolean("ss_w2",false)).apply();refreshClockWeather();saverMenu();}
            else if(index==7){
                SettingSchema.edit(prefs).putBoolean("ss_holiday",!prefs.getBoolean("ss_holiday",true)).apply();
                if(screenSaver!=null&&saverClock)applySaverHolidayVisibility();
                saverMenu();
            }
            else {SettingSchema.edit(prefs).putBoolean("ss_vid_sound",!prefs.getBoolean("ss_vid_sound",true)).apply();saverMenu();}
        });
        overlayCancel=()->{ if(page.equals("settings"))controlsFocus(saverRow); };
    }
    /** 屏保内容的五种来源，ss_src 里逗号分隔存着；默认只有「我的壁纸」，和以前的行为一致。
     *  一个都不选时存的是空串，split 会带出一个空元素，这里丢掉，别让它算成一项。 */
    private static final String[] SS_KEYS={"sync","builtin","mine","online","video"};
    private static final String[] SS_LABELS={"与桌面壁纸同步","内置壁纸","我的壁纸","网络壁纸","网络视频"};
    private HashSet<String> saverSources(){
        HashSet<String> on=new HashSet<>();
        for(String k:prefs.getString("ss_src","mine").split(","))if(!k.isEmpty())on.add(k);
        return on;
    }
    private boolean saverSourceOn(String key){return saverSources().contains(key);}
    private void saverSourceSet(HashSet<String> on){
        ArrayList<String> order=new ArrayList<>();
        for(String k:SS_KEYS)if(on.contains(k))order.add(k);
        SettingSchema.edit(prefs).putString("ss_src",android.text.TextUtils.join(",",order)).apply();
    }
    private String saverSourceSummary(){
        HashSet<String> on=saverSources();
        ArrayList<String> names=new ArrayList<>();
        for(int i=0;i<SS_KEYS.length;i++)if(on.contains(SS_KEYS[i]))names.add(SS_LABELS[i]);
        if(names.isEmpty())return "不轮播";
        if(names.size()==1)return names.get(0);
        if(on.containsAll(Arrays.asList("builtin","mine","online","video")))return "全部";
        return names.size()+" 种来源";
    }
    /**
     * 屏保放什么：勾几个来源就在几批里轮着放（同一张被两处选中只留一次）。
     * 「与桌面壁纸同步」只放桌面当前这一张，四批全勾就是全部。
     */
    private void saverSourceMenu(){
        String[] items=new String[SS_KEYS.length+1];
        for(int i=0;i<SS_KEYS.length;i++)items[i]=SS_LABELS[i]+(saverSourceOn(SS_KEYS[i])?"  ✓ 已选":"  未选");
        items[SS_KEYS.length]="全部（内置、我的、网络壁纸、网络视频）";
        menu("屏保内容",items,-1,index->{
            HashSet<String> on=saverSources();
            if(index==SS_KEYS.length){
                on=new HashSet<>(Arrays.asList(SS_KEYS));on.remove("sync");
            }else{if(!on.remove(SS_KEYS[index]))on.add(SS_KEYS[index]);}
            saverSourceSet(on);
            saverSourceMenu(); // 就地再开一次，看得见哪个勾上了；返回即结束
        });
        backToMenu(this::saverMenu);
    }
    /** 壁纸与屏保轮播的一项：图片（内置资源、库里的文件或必应缓存）或一段视频。 */
    private static final class WallItem{
        final String label;final File file;final int resId;final int style;final boolean video;
        WallItem(String label,File file,int resId,boolean video){this(label,file,resId,-1,video);}
        WallItem(String label,File file,int resId,int style,boolean video){this.label=label;this.file=file;this.resId=resId;this.style=style;this.video=video;}
        /** 同一张图/片在两个来源里都出现时按这个键去掉重复。 */
        String key(){return resId!=0?"res:"+resId:file.getAbsolutePath();}
    }
    private static WallItem builtinItem(int index){return new WallItem(WALLPAPERS[index],null,PHOTOS[index],index,false);}
    /**
     * 按勾中的来源拼出要轮播的那一批：同步 → 内置 → 我的 → 网络壁纸 → 网络视频，同图只留一次。
     * 没勾的来源一组都不进场：勾了视频之外的任何组，等下一条片子时就用这些已勾的图顶着，图片那批放完再回头放手里这条。
     * 只勾了网络视频这一个来源时才有预留回退：按 内置 → 网络 → 我的 的顺序挑一组，桌面和屏保都不空着。
     * 两条都没有的可挑（比如只勾了视频和我壁纸，而我壁纸是空的）才循环手里这一条；盘上有两条就片子接片子，新片子落地时重拼。
     */
    private List<WallItem> poolFrom(HashSet<String> on){
        ArrayList<WallItem> out=new ArrayList<>();
        HashSet<String> seen=new HashSet<>();
        for(String key:new String[]{"sync","builtin","mine","online"})if(on.contains(key))addSource(out,seen,key);
        boolean video=on.contains("video")&&!(wallpaper!=null&&wallpaper.videoBroken);
        if(video)addSource(out,seen,"video");
        boolean other=on.contains("sync")||on.contains("builtin")||on.contains("mine")||on.contains("online");
        if(video&&!other&&WallSource.cachedAerials(this).size()<2)
            for(String key:new String[]{"builtin","online","mine"}){if(out.isEmpty())addSource(out,seen,key);else break;}
        return out;
    }
    /** 单个来源往这批里追加，同图只留一次；视频这一类放的是这台机器当前缓存的那几条。 */
    private void addSource(List<WallItem> out,HashSet<String> seen,String key){
        if(key.equals("sync")){WallItem now=currentWallpaperItem();if(now!=null&&seen.add(now.key()))out.add(now);return;}
        if(key.equals("builtin")){
            for(int i=0;i<PHOTOS.length;i++){WallItem b=builtinItem(i);if(seen.add(b.key()))out.add(b);}
            return;
        }
        if(key.equals("mine")){
            for(MediaLibrary.Item x:MediaLibrary.items(this)){WallItem w=new WallItem(x.name,x.file,0,x.video);if(seen.add(w.key()))out.add(w);}
            return;
        }
        if(key.equals("online")){
            File[] files=WallSource.bingDir(this).listFiles((d,n)->n.endsWith(".jpg"));
            if(files!=null){
                Arrays.sort(files,(a,b)->b.getName().compareTo(a.getName()));
                for(File x:files){WallItem w=new WallItem("网络壁纸 · "+bingDateLabel(x.getName()),x,0,false);if(seen.add(w.key()))out.add(w);}
            }
            return;
        }
        // 这台解不了码时视频类直接不进场，轮播退回图片，不会卡在一条放不出来的片子上。
        for(String[] a:WallSource.cachedAerials(this)){
            File file=WallSource.aerialFile(this,a);
            if(badClips.contains(file.getPath()))continue; // 这一条连挂三次了，这次运行里不再碰它
            WallItem w=new WallItem(a[0],file,0,true);
            if(seen.add(w.key()))out.add(w);
        }
    }
    /** 屏保要轮播的那一批；一个来源都没勾时屏保不进（设置里那行写「不轮播」）。 */
    private List<WallItem> saverPool(){return poolFrom(saverSources());}
    /** 桌面当前这一张：内置、手机照片、网络壁纸或正在放的网络视频；桌面在组合轮播时就是它当前这一帧。 */
    private WallItem currentWallpaperItem(){
        WallItem frame=wallpaper==null?null:wallpaper.frame;
        if(frame!=null)return frame;
        String ext=wallExt();
        if(ext.equals("video")&&wallpaper!=null&&wallpaper.videoFile!=null)
            return new WallItem(wallpaper.videoName==null?"网络视频":wallpaper.videoName,wallpaper.videoFile,0,true);
        File photo=customWallpaper();
        if(photo!=null)return new WallItem(photo.getName(),photo,0,false);
        return builtinItem(wallpaperStyle());
    }
    private void saverDurationMenu(){
        int[] minutes={0,1,3,5,10,30};
        String[] labels={"关闭","1 分钟","3 分钟","5 分钟","10 分钟","30 分钟"};
        int checked=0;
        for(int i=0;i<minutes.length;i++) if(minutes[i]==prefs.getInt("ss_minutes",0)) checked=i;
        menu("屏保时长",labels,checked,index->{
            SettingSchema.edit(prefs).putInt("ss_minutes",minutes[index]).apply();
            lastInput=SystemClock.uptimeMillis();
            saverMenu();
        });
        backToMenu(this::saverMenu);
    }
    /** The saver owns the whole screen, so the clock can go to any of the nine places; the 首页 lift does not apply. */
    private void saverPlaceMenu(){
        menu("屏保时钟位置",SAVER_PLACES,saverClockPos(),choice->{
            SettingSchema.edit(prefs).putInt("ss_clock_pos",choice).apply();saverMenu();});
        backToMenu(this::saverMenu);
    }
    private void saverSizeMenu(){
        menu("屏保时钟大小",CLOCK_SIZES,saverClockSize(),choice->{
            SettingSchema.edit(prefs).putInt("ss_clock_size",choice).apply();saverMenu();});
        backToMenu(this::saverMenu);
    }
    /** 桌面与屏保每张图片的停留时间（视频都放到结束）；改完立刻按新间隔重排桌面的下一帧。 */
    private void intervalMenu(){
        int[] seconds={10,30,60,180,300};
        String[] labels={"10 秒","30 秒","1 分钟","3 分钟","5 分钟"};
        int checked=2;
        for(int i=0;i<seconds.length;i++) if(seconds[i]==slideSeconds()) checked=i;
        menu("壁纸轮播时间",labels,checked,index->{
            SettingSchema.edit(prefs).putInt("ss_interval",seconds[index]).apply();
            lastInput=SystemClock.uptimeMillis();
            wallpaper.scheduleCycle();
            finishToParent();
        });
        backToMenu(this::wallpaperMenu);
    }
    /** 设置 → 外观 → 壁纸: the content mix, the built-in picker, the phone library, the two network sources, the interval and the disk. */
    private void wallpaperMenu(){
        String[] items={
            "壁纸内容 · "+wpSourceSummary(),
            "内置壁纸 · "+WALLPAPERS.length+" 张（"+WALLPAPERS[wallpaperStyle()]+"）",
            "我的壁纸 · "+mediaSummary(),
            "网络壁纸 · "+onlineSummary(),
            "网络视频 · "+videoSummary(),
            "视频清晰度 · "+WallSource.qualityModeLabel(this),
            "视频缓存 · "+videoCacheSummary(),
            "壁纸轮播时间 · "+intervalSummary(),
            "存储空间 · "+storageSummary()};
        menu("壁纸",items,-1,index->{
            if(index==0)wallpaperSourceMenu();
            else if(index==1)wallpaperPicker();
            else if(index==2)mediaScreen();
            else if(index==3)selectOnlineWallpaper();
            else if(index==4)selectVideoWallpaper();
            else if(index==5)videoQualityMenu();
            else if(index==6)videoCacheMenu();
            else if(index==7)intervalMenu();
            else storageInfo();
        });
        overlayCancel=()->{ if(page.equals("settings"))controlsFocus(wallpaperRow); }; // 壁纸菜单是二级，返回设置页
    }
    /** 视频缓存的几件事：上限、逐条删除、整批清空、已移除清单、占用说明。单开一层，免得壁纸菜单超过九行。 */
    private void videoCacheMenu(){
        String[] items={
            "缓存上限 · "+WallSource.capText(this),
            "删除已下载视频 · "+WallSource.cachedAerials(this).size()+" 条",
            "清空缓存 · "+videoCacheSummary(),
            "已移除的视频 · "+WallSource.hiddenAerials(this).size()+" 条",
            "占用明细"};
        menu("视频缓存",items,-1,index->{
            if(index==0)videoCapMenu();
            else if(index==1)deleteVideoMenu();
            else if(index==2)clearVideoCache();
            else if(index==3)hiddenVideoMenu(0);
            else storageInfo();
        });
        backToMenu(this::wallpaperMenu);
    }
    /**
     * 逐条删除已下载的短片：全部放进同一个滚动列表，上下键直接浏览。
     * 点一条先问删法：仅本次腾空间，或者永久移出清单；两种都只动选中的这一个文件。
     */
    private void deleteVideoMenu(){
        final List<String[]> all=WallSource.cachedAerials(this);
        if(all.isEmpty()){
            notice("已下载视频","现在没有缓存下来的短片。");
            overlayCancel=()->{ if(page.equals("settings"))root.post(this::videoCacheMenu); };
            return;
        }
        ArrayList<String> rows=new ArrayList<>();
        for(String[] a:all)rows.add(a[0]+" · "+space(WallSource.aerialFile(this,a).length()));
        menu("删除已下载视频",rows.toArray(new String[0]),-1,index->deleteVideoChoice(all.get(index)));
        backToMenu(this::videoCacheMenu);
    }
    /**
     * 删除的两种效果：仅本次——文件删掉腾空间，之后轮播补片时还可能下回来；
     * 永久移除——同时从下载清单里记一笔，重启、换档、清缓存都不会再下也不会再出现，可在「已移除的视频」里恢复。
     */
    private void deleteVideoChoice(final String[] clip){
        final long bytes=WallSource.aerialFile(this,clip).length();
        String[] items={
            "仅本次 · 腾出空间，之后可能再下回来",
            "永久移除 · 不再下载「"+clip[0]+"」",
            "取消"};
        menu("删除「"+clip[0]+"」 · "+space(bytes),items,-1,index->{
            if(index==2){deleteVideoMenu();return;}
            boolean playing=wallpaper!=null&&wallpaper.videoFile!=null&&wallpaper.videoFile.equals(WallSource.aerialFile(this,clip));
            if(playing){wallpaper.closeVideo();wallpaper.frame=null;}
            if(index==1)WallSource.hideAerial(this,clip); // 先记账，下一轮清理也会把残留文件删掉
            boolean gone=WallSource.deleteAerial(this,clip);
            if(!gone&&index==0){
                notice("删除视频","没能删掉「"+clip[0]+"」，文件可能正被别的程序占用，稍后再试。");
                overlayCancel=()->{ if(page.equals("settings"))root.post(this::videoCacheMenu); };
                return;
            }
            badClips.remove(WallSource.aerialFile(this,clip).getPath());
            wpPool=null;
            if(wallpaper!=null)wallpaper.syncFrame();
            deleteVideoMenu(); // 列表重新照着删完的缓存算，接着删下一条不用再进菜单
        });
        backToMenu(this::videoCacheMenu);
    }
    /** 已永久移除的条目：点一条就恢复回下载候选（文件已删，之后按正常规则补下）。一页六条，留翻页和返回。 */
    private void hiddenVideoMenu(final int sheet){
        final List<String[]> hidden=WallSource.hiddenAerials(this);
        if(hidden.isEmpty()){
            notice("已移除的视频","没有永久移除的短片。\n删除时选「永久移除」的条目会记在这里，随时可以恢复。",18f);
            overlayCancel=()->{ if(page.equals("settings"))root.post(this::videoCacheMenu); };
            return;
        }
        final int perPage=6;
        final int pages=(hidden.size()+perPage-1)/perPage;
        final int at=Math.max(0,Math.min(sheet,pages-1));
        final int from=at*perPage,to=Math.min(hidden.size(),from+perPage);
        final int count=to-from;
        ArrayList<String> rows=new ArrayList<>();
        for(int i=from;i<to;i++)rows.add("恢复 · "+hidden.get(i)[0]);
        final boolean prev=from>0,next=to<hidden.size();
        if(prev)rows.add("上一页");
        if(next)rows.add("下一页");
        rows.add("返回");
        menu("已移除的视频",rows.toArray(new String[0]),-1,18f,index->{
            if(index<count){
                WallSource.showAerial(this,hidden.get(from+index));
                hiddenVideoMenu(at);
            }else if(prev&&index==count)hiddenVideoMenu(at-1);
            else if(next&&index==count+(prev?1:0))hiddenVideoMenu(at+1);
            else videoCacheMenu();
        });
        backToMenu(this::videoCacheMenu);
    }
    /** 桌面壁纸可组合的四种来源。wp_src 为空就是单张模式：只用 内置/我的/网络 里选中的那一张。 */
    private static final String[] WP_KEYS={"builtin","mine","online","video"};
    private HashSet<String> wpSources(){
        HashSet<String> on=new HashSet<>();
        for(String k:prefs.getString("wp_src","").split(","))if(!k.isEmpty())on.add(k);
        return on;
    }
    private boolean wpSourceOn(String key){return wpSources().contains(key);}
    private void wpSourceSet(HashSet<String> on){
        ArrayList<String> order=new ArrayList<>();
        for(String k:WP_KEYS)if(on.contains(k))order.add(k);
        SettingSchema.edit(prefs).putString("wp_src",android.text.TextUtils.join(",",order)).apply();
        wpPool=null;
    }
    private String wpSourceSummary(){
        HashSet<String> on=wpSources();
        ArrayList<String> names=new ArrayList<>();
        for(int i=0;i<WP_KEYS.length;i++)if(on.contains(WP_KEYS[i]))names.add(SS_LABELS[i+1]);
        if(names.isEmpty())return "只用当前这张";
        if(names.size()==1)return names.get(0)+"整批";
        if(names.size()==WP_KEYS.length)return "四类全轮";
        return names.size()+" 类整批";
    }
    /** 桌面轮播的那一批，换来源、拉到新缓存或解码降级时才重建。 */
    private List<WallItem> wpPool;
    /** 这次运行里连挂三次、已经放弃的短片（按档位化后的文件路径记）。只把这一条剔出去：别的片子照放，档位不动。 */
    private final HashSet<String> badClips=new HashSet<>();
    private List<WallItem> wallpaperPool(){
        if(wpPool==null)wpPool=poolFrom(wpSources());
        return wpPool;
    }
    /** 桌面当前这一帧；没勾来源或这一批空了就是单张模式，返回 null。
     *  Wallpaper 构造时这个字段还没赋回去，那时候一律算单张。 */
    private WallItem wallpaperFrame(){
        Wallpaper self=wallpaper;
        if(self==null||wpSources().isEmpty())return null;
        List<WallItem> items=wallpaperPool();
        if(items.isEmpty())return null;
        return items.get(Math.floorMod(self.cycleIndex,items.size()));
    }
    /**
     * 桌面壁纸轮哪些：勾中的类整批轮（内置三张、我的全部、必应缓存十五天、缓存里的短片），
     * 一个都不勾就只用当前这一张。选完就地重开，看得见勾了哪几样。
     */
    private void wallpaperSourceMenu(){
        String[] items=new String[WP_KEYS.length+2];
        for(int i=0;i<WP_KEYS.length;i++)items[i]=SS_LABELS[i+1]+(wpSourceOn(WP_KEYS[i])?"  ✓ 已选":"  未选");
        items[WP_KEYS.length]="全部（内置、我的、网络壁纸、网络视频）";
        items[WP_KEYS.length+1]="不轮播 · 只用当前这张";
        menu("壁纸内容",items,-1,index->{
            HashSet<String> on=wpSources();
            if(index==WP_KEYS.length)on=new HashSet<>(Arrays.asList(WP_KEYS));
            else if(index==WP_KEYS.length+1)on=new HashSet<>();
            else{if(!on.remove(WP_KEYS[index]))on.add(WP_KEYS[index]);}
            wpSourceSet(on);
            wallpaper.frame=null;wallpaper.cycleIndex=0;
            wallpaper.syncFrame();
            pullVideos();
            wallpaperSourceMenu();
        });
        backToMenu(this::wallpaperMenu);
    }
    /** 网络壁纸那一行右侧：先报缓存了几张，再说明整批轮播还是单张使用中。 */
    private String onlineSummary(){
        int n=WallSource.bingCount(this);
        String count=n==0?"未拉取":n+" 张";
        if(wpSourceOn("online"))return count+" · 整批轮播";
        if(wallExt().equals("online"))return count+" · 使用中";
        return n==0?"未拉取":n+" 张缓存";
    }
    /** 网络视频那一行右侧：缓存了几条就写几条，和 网络壁纸 那一行同一个格式；每次进这个菜单现算。 */
    private String videoSummary(){
        if(WallSource.videoOff(this))return "已关闭";
        if(wallpaper!=null&&wallpaper.videoBroken)return "解码失败，已改用图片";
        int n=WallSource.cachedAerials(this).size();
        return n==0?"未拉取":n+" 个视频缓存";
    }
    /**
     * 视频清晰度：菜单里保留选择权，自动那一档问硬件解码器能吃哪一档。
     * 空间装不下时软件会自己降档并弹框说明，钉住的档位不被改写；换档后把别的档缓存清掉，免得一起占存储。
     */
    private void videoQualityMenu(){
        String[] items={"自动 · 按屏幕、解码器和空间","1080p · 优先 HEVC","4K · HEVC"};
        String pinned=prefs.getString("vid_quality",WallSource.Q_AUTO);
        int checked=pinned.equals(WallSource.Q_1080)?1:pinned.equals(WallSource.Q_4K)?2:0;
        menu("视频清晰度",items,checked,index->{
            SettingSchema.edit(prefs).putString("vid_quality",index==0?WallSource.Q_AUTO:index==1?WallSource.Q_1080:WallSource.Q_4K).apply();
            WallSource.clearForce();
            badClips.clear();
            wallpaper.videoBroken=false;
            wallpaper.closeVideo();
            WallSource.pruneForeign(this);
            wpPool=null;wallpaper.frame=null;wallpaper.cycleIndex=0;
            wallpaper.syncFrame();
            pullVideos();
            finishToParent();
        });
        backToMenu(this::wallpaperMenu);
    }
    /** 选「网络壁纸」这一类：整批缓存轮着来；不轮播时退回当天那张，拉不到用缓存里最新的。 */
    private void selectOnlineWallpaper(){
        SettingSchema.edit(prefs).putString("wall_ext","online").remove("wall_file").putString("wp_src","online").apply();
        wpPool=null;wallpaper.frame=null;wallpaper.cycleIndex=0;
        light=themeLight();paintChrome();wallpaper.update();
        dailyWallpaperPull();
        if(onlineWallpaper()==null)notice("网络壁纸","这一类整批轮播，最多留十五天缓存：电视联网后每天进桌面自动补上当天的一张。现在还没有缓存，先用内置壁纸。");
        if(page.equals("settings"))showPage("settings",false);
        controlsFocus(wallpaperRow);
    }
    /** 选「网络视频」这一类：自动拉取精选短片，存几条由这台机器的剩余空间定。 */
    private void selectVideoWallpaper(){
        SettingSchema.edit(prefs).putString("wall_ext","video").remove("wall_file").putString("wp_src","video").apply();
        wpPool=null;wallpaper.frame=null;wallpaper.cycleIndex=0;
        // 手动选过一次就重新清掉降级与失败标记，再给一次解码机会。
        WallSource.clearForce();
        badClips.clear();
        wallpaper.videoBroken=false;
        light=themeLight();paintChrome();wallpaper.update();
        pullVideos();
        if(WallSource.cachedAerials(this).isEmpty())
            notice("网络视频","清晰度 "+WallSource.qualityLabel(this)+" · 缓存上限 "+WallSource.capText(this)+"\n"
                +"当前可缓存 "+WallSource.slotCap(this)+" 条。仅在内网下载，空间不足时自动清理最久未播放的视频。\n"
                +"缓存就绪前显示网络壁纸。");
        if(page.equals("settings"))showPage("settings",false);
        controlsFocus(wallpaperRow);
    }
    /** 存储行用的容量：上 GB 就写 GB，一位小数。 */
    private String space(long bytes){
        if(bytes>=(1L<<30))return String.format(Locale.US,"%.1f GB",bytes/1073741824f);
        return Math.max(0,bytes/(1L<<20))+" MB";
    }
    /** 清空缓存那一行右侧：几条、多少 MB。 */
    private String videoCacheSummary(){
        int n=WallSource.cachedAerials(this).size();
        return n==0?"无缓存":n+" 条 · "+space(WallSource.cachedBytes(this));
    }
    /**
     * 视频缓存上限：自动按 /data 分区容量给绝对上限，也可以选固定档、自己填一个数，或整个关掉。
     * 当前剩余空间仍然另有一条安全线，两者取小；改完立刻按新上限收拾一遍。
     */
    private void videoCapMenu(){
        final String cur=WallSource.capSetting(this);
        final int choose=WallSource.CAP_CHOICES.length;
        final int custom=choose+1;
        String[] items=new String[choose+3];
        items[0]="自动 · 按分区容量（"+space(WallSource.autoCapBytes(this))+"）";
        int checked=0;
        for(int i=0;i<choose;i++){
            int mb=WallSource.CAP_CHOICES[i];
            items[i+1]=space((long)mb<<20);
            if(cur.equals(String.valueOf(mb)))checked=i+1;
        }
        boolean isCustom=!cur.equals(WallSource.CAP_AUTO)&&!cur.equals(WallSource.CAP_OFF)&&checked==0;
        String customLabel="自定义…";
        if(isCustom){
            try{customLabel="自定义 · "+space(Long.parseLong(cur)<<20);}catch(Exception ignored){}
            checked=custom;
        }
        items[custom]=customLabel;
        items[items.length-1]="关闭 · 不缓存网络视频";
        if(cur.equals(WallSource.CAP_OFF))checked=items.length-1;
        menu("视频缓存上限",items,checked,index->{
            if(index==custom){capEditor();return;}
            applyCap(index==0?WallSource.CAP_AUTO
                :index==items.length-1?WallSource.CAP_OFF
                :String.valueOf(WallSource.CAP_CHOICES[index-1]));
        });
        backToMenu(this::videoCacheMenu);
    }
    /** 上限落到 prefs 后立刻重算：调小或关掉时当场清理，不等下一轮。 */
    private void applyCap(String value){
        SettingSchema.edit(prefs).putString("vid_cap",value).apply();
        WallSource.clearForce();
        badClips.clear();
        pullVideos(true);
        wpPool=null;
        if(wallpaper!=null)wallpaper.syncFrame();
        finishToParent();
    }
    /** 自定义上限：数字键盘输入 MB，范围 64–8192，超出按边界收。 */
    private void capEditor(){
        long initial=WallSource.autoCapBytes(this)>>20;
        String cur=WallSource.capSetting(this);
        try{if(!cur.equals(WallSource.CAP_AUTO)&&!cur.equals(WallSource.CAP_OFF))initial=Long.parseLong(cur);}catch(Exception ignored){}
        final long fallback=initial;
        LinearLayout body=new LinearLayout(this);body.setOrientation(LinearLayout.VERTICAL);
        TextView note=text("单位 MB，范围 64–8192。",17,0xB3FFFFFF,"sans-serif");note.setSingleLine(true);body.addView(note,new LinearLayout.LayoutParams(-1,px(24)));
        EditText field=new EditText(this);field.setSingleLine(true);field.setText(String.valueOf(fallback));field.setSelection(field.getText().length());
        field.setHint("如 1500");field.setHintTextColor(0x99FFFFFF);field.setTextColor(Color.WHITE);field.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,px(22));
        field.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(4)});field.setPadding(px(16),0,px(16),0);
        field.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE|android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        field.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        Runnable ring=()->{GradientDrawable bg=shape(0x1FFFFFFF,12);if(field.hasFocus())bg.setStroke(px(1.5f),Color.WHITE);field.setBackground(bg);};ring.run();
        field.setOnFocusChangeListener((v,f)->{ring.run();if(f)navigationSound(0);});
        LinearLayout.LayoutParams fieldLp=new LinearLayout.LayoutParams(-1,px(46));fieldLp.topMargin=px(14);body.addView(field,fieldLp);
        Runnable save=()->{
            String raw=field.getText().toString().trim();
            hideKeyboard(field);
            if(raw.isEmpty()){finishToParent();return;}
            closeOverlay(false);
            long value;
            try{value=Long.parseLong(raw);}catch(NumberFormatException e){value=fallback;}
            value=Math.max(64,Math.min(8192,value));
            applyCap(String.valueOf(value));
        };
        field.setOnEditorActionListener((v,action,e)->{if(action==android.view.inputmethod.EditorInfo.IME_ACTION_DONE){save.run();return true;}return false;});
        LinearLayout buttons=new LinearLayout(this);buttons.setOrientation(LinearLayout.HORIZONTAL);buttons.setGravity(Gravity.CENTER);
        LinearLayout a=new LinearLayout(this),b=new LinearLayout(this);a.setOrientation(LinearLayout.VERTICAL);b.setOrientation(LinearLayout.VERTICAL);
        buttons.addView(a,new LinearLayout.LayoutParams(px(120),px(rowHeight(42)+4)));
        LinearLayout.LayoutParams gap=new LinearLayout.LayoutParams(px(120),px(rowHeight(42)+4));gap.leftMargin=px(10);buttons.addView(b,gap);
        TextView done=(TextView)menuRow(a,"保存",false,18f,save);done.setGravity(Gravity.CENTER);
        TextView cancel=(TextView)menuRow(b,"取消",false,18f,()->{hideKeyboard(field);finishToParent();});cancel.setGravity(Gravity.CENTER);
        showDialog("视频缓存上限",body,buttons,false);
        backToMenu(this::videoCapMenu);
        root.post(()->{field.requestFocus();((android.view.inputmethod.InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).showSoftInput(field,0);});
    }
    /** 清空网络视频缓存：菜单里点一下就好，不用去系统设置里找「清除缓存」。 */
    private void clearVideoCache(){
        final String size=videoCacheSummary();
        menu("清空视频缓存",new String[]{size+" · 清空","不清理"},1,index->{
            if(index!=0){finishToParent();return;}
            // 先放掉播放器再删文件：虽然 Linux 允许删正在打开的文件，但那会让「已清空」之后还在放旧片。
            if(wallpaper!=null){wallpaper.closeVideo();wallpaper.frame=null;}
            long freed=WallSource.clearAerials(this);
            // 手动清空后给五分钟安静期，别让下一帧轮播立刻把文件又补回来。
            SettingSchema.edit(prefs).putLong("vid_try",System.currentTimeMillis()).apply();
            wpPool=null;
            if(wallpaper!=null)wallpaper.syncFrame();
            notice("视频缓存",freed<=0?"本来就没有缓存文件。":("已清空 "+space(freed)+"。网络视频开着的话，五分钟后的下一轮会重新补一条。"));
            // 清空完成的提示按 OK 后回视频缓存菜单（noticeDone 用当前 menuBackTarget）。
            Runnable parent=menuBackTarget;menuBackTarget=null;
            overlayCancel=()->{ if(page.equals("settings"))root.post(parent); };
        });
        backToMenu(this::videoCacheMenu);
    }
    /** 设置里那一行存储空间：剩余多少、视频缓存占了多少，点开写清楚这台机器是怎么算的。 */
    private String storageSummary(){
        return "剩余 "+space(WallSource.freeBytes(this))+" / "+space(WallSource.totalBytes(this));
    }
    private void storageInfo(){
        int n=WallSource.cachedAerials(this).size();
        String body="视频缓存："+n+" 条 · "+space(WallSource.cachedBytes(this))+"\n"
            +"缓存上限："+WallSource.capText(this)+"\n"
            +"磁盘剩余："+space(WallSource.freeBytes(this))+" / "+space(WallSource.totalBytes(this))+"\n"
            +"超出上限或空间不足时，自动删除最久未播放的视频。";
        if(WallSource.videoOff(this))body+="\n网络视频缓存已关闭。";
        else if(WallSource.smallFlash(this))body+="\n8G 及以下分区自动使用 1080p。";
        notice("存储空间",body,18f);
        backToMenu(this::wallpaperMenu);
    }

    /** The library screen: the phone page (QR on the right) and the received files. */
    private void mediaScreen(){ mediaScreen(null); }
    private boolean mediaPhotoAtOpen;
    private FrameLayout mediaPanel;
    /** The 从本机或 U 盘添加 browser: the panel on screen, the folder being shown and the way back up. */
    private FrameLayout devicePanel;
    private LinearLayout deviceList;
    private TextView deviceWhere,deviceStats;
    private File deviceDir;
    private String deviceVolume="";
    /** True while the system media index, rather than a folder, is being shown. */
    private boolean deviceIndexed;
    /** True while the results of "search all sub-folders" are shown. */
    private boolean deviceScan;
    private boolean[] scanCancel;
    private int scanToken;
    /** Pixels and length read for picker rows, by absolute path, and the reads still in flight. */
    private final HashMap<String,String> mediaInfo=new HashMap<>();
    private final HashSet<String> mediaInfoPending=new HashSet<>();
    private final ArrayList<File> deviceTrail=new ArrayList<>();
    /** 从本机或 U 盘添加：当前勾选的待导入项（按 key 去重），跨目录保留，导入或关闭面板时清空。 */
    private final LinkedHashMap<String,Object> deviceSelected=new LinkedHashMap<>();
    /** 当前这一屏列出的可选项，供「全选」使用；勾选状态刷新的回调集合。 */
    private final LinkedHashMap<String,Object> deviceVisible=new LinkedHashMap<>();
    private final ArrayList<Runnable> deviceCheckPainters=new ArrayList<>();
    private TextView deviceSelectedCount,deviceImportButton;
    /** Thumbnails have their own worker: decoding a folder's worth of pictures must never hold up opening
     *  the next folder or the place list. A row also only asks for its picture once it has the focus. */
    private final ExecutorService thumbs=Executors.newSingleThreadExecutor();
    /** "38 个文件夹 · 0 个图片/视频" for a place, and "文件夹 · 12 项" for a sub-folder, counted only when
     *  the row is seen. Counting every folder before drawing the screen is what froze it on big drives.
     *  Counts run on their own worker, so moving the focus along a long list never delays opening a folder. */
    private final HashMap<String,String> lazyCounts=new HashMap<>();
    private final HashSet<String> lazyPending=new HashSet<>();
    private final ExecutorService counts=Executors.newSingleThreadExecutor();
    private volatile String wantedCount="";
    private void mediaScreen(final String focusPath){
        List<MediaLibrary.Item> items=MediaLibrary.items(this);
        final String current=prefs.getString("wall_file","");
        mediaPhotoAtOpen=phonePhotoWallpaper();
        // The phone page is live from the moment the library opens: the QR code is already on screen,
        // no extra “upload” row to press first.
        if(!uploading)startUploadServer();
        FrameLayout o=openOverlay(Color.TRANSPARENT);mediaPanel=o;
        // Translucent towards the right, so the wallpaper (or the photo just chosen) stays visible behind the panel.
        o.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,new int[]{0xF2000000,0xE6000000,0xAD000000}));
        // Show the wallpaper at full strength behind the panel, so a newly chosen photo is judged on what it looks like.
        if(sceneryShade!=null){sceneryShade.animate().cancel();sceneryShade.animate().alpha(0).setDuration(220).start();}
        overlayCancel=()->{
            wpPool=null; // 库里可能多了、少了条目，轮播那批重拼
            if(sceneryShade!=null){sceneryShade.animate().cancel();sceneryShade.animate().alpha(page.equals("settings")?1:0).setDuration(220).start();}
            // The settings row says which wallpaper is in use; rebuild it only if that changed while the panel was open.
            if(page.equals("settings")&&phonePhotoWallpaper()!=mediaPhotoAtOpen)showPage("settings",false);
            // 退回上一级：壁纸菜单。showPage 可能已重建设置页，这里再延迟重开壁纸菜单。
            if(page.equals("settings")) root.post(this::wallpaperMenu);
        };
        o.addView(text("我的壁纸",34,Color.WHITE,"sans-serif-medium"),pos(560,44,48,58));
        o.addView(text("手机传来的，或从本机、U 盘添加的图片和视频，只保存在这台电视上。",17,0xC7FFFFFF,"sans-serif"),pos(760,26,49,104));
        LinearLayout list=scrollList(o,540,330,48,138);
        ArrayList<View> rows=new ArrayList<>();        View add=mediaRow(null,"从本机或 U 盘添加","图片和视频会复制到这台电视",this::pickFromDevice,false);
        list.addView(add);rows.add(add);
        for(MediaLibrary.Item item:items){
            boolean active=item.file.getAbsolutePath().equals(current);
            View row=mediaRow(item,item.name,(item.video?"视频":"图片")+" · "+size(item.file.length()),()->mediaMenu(item),active);
            list.addView(row);rows.add(row);
        }
        if(items.isEmpty()){
            TextView empty=text("还没有图片或视频。用手机扫右侧二维码上传，或用上面的“从本机或 U 盘添加”。",16,0xB3FFFFFF,"sans-serif");
            empty.setPadding(px(14),px(8),0,0);
            // Focusable even though it does nothing: the panel must own the focus, never the page behind it.
            empty.setFocusable(true);empty.setFocusableInTouchMode(true);empty.setSoundEffectsEnabled(false);
            empty.setOnClickListener(v->{});
            list.addView(empty);rows.add(empty);
        }
        // With files already saved, the first one still takes the focus as before; the add row sits above it.
        final View firstRow=items.isEmpty()?rows.get(0):rows.get(1);
        // Right card: the address to type on the phone, or how to use the files.
        FrameLayout card=new FrameLayout(this);card.setBackground(shape(0x1FFFFFFF,20));o.addView(card,pos(276,332,640,150));
        String ip=uploading?localIp():null;
        if(ip!=null){
            card.addView(text("手机扫二维码，或输入地址",15,0xB3FFFFFF,"sans-serif"),pos(240,22,18,10));
            String url="http://"+ip+":8089";
            Qr code=new Qr(url);
            if(code.ready()){
                code.setBackground(shape(Color.WHITE,12));
                code.setPadding(px(4),px(4),px(4),px(4));
                card.addView(code,pos(134,134,71,34));
            }
            TextView address=text(url,17,0xFFFFFFFF,"sans-serif-medium");address.setSingleLine(true);address.setEllipsize(android.text.TextUtils.TruncateAt.END);
            card.addView(address,pos(244,24,18,170));
            card.addView(text("手机和电视连同一个 Wi-Fi，选好图片或视频后点“开始上传”。",14,0xB3FFFFFF,"sans-serif"),pos(240,52,18,198));
            uploadStatus=text("已收到 "+received+" 个文件",15,0xE6FFFFFF,"sans-serif");
            card.addView(uploadStatus,pos(240,24,18,252));
            card.addView(text("按返回结束上传",14,0xB3FFFFFF,"sans-serif"),pos(240,22,18,282));
        }else if(uploading){
            // The server is up but the TV has no address a phone could reach: showing a made-up one only
            // sends people to a dead page.
            card.addView(text("没有找到局域网地址",15,0xB3FFFFFF,"sans-serif"),pos(240,22,18,14));
            card.addView(text("电视没有连上 Wi-Fi 或网线。接好网络后返回，再打开一次“我的壁纸”。",15,0xC7FFFFFF,"sans-serif"),pos(240,82,18,44));
        }else{
            card.addView(text("上传未启动",15,0xB3FFFFFF,"sans-serif"),pos(240,22,18,14));
            card.addView(text("上传端口被占用。返回后重新打开“我的壁纸”再试一次。",15,0xC7FFFFFF,"sans-serif"),pos(240,82,18,44));
            card.addView(text("已收到的文件仍然可以设为壁纸，也会在屏保里播放。",14,0xB3FFFFFF,"sans-serif"),pos(240,58,18,136));
        }
        root.post(()->{
            View target=null;
            if(focusPath!=null)for(int i=0;i<list.getChildCount();i++){
                Object tag=list.getChildAt(i).getTag();
                if(focusPath.equals(tag)){target=list.getChildAt(i);break;}
            }
            (target!=null?target:firstRow).requestFocus();
        });
    }
    private String size(long bytes){ return bytes<1024*1024?Math.max(1,bytes/1024)+" KB":(bytes/(1024*1024))+" MB"; }

    private View mediaRow(MediaLibrary.Item item,String title,String meta,Runnable action,boolean active){
        FrameLayout row=new FrameLayout(this);
        row.setFocusable(true);row.setFocusableInTouchMode(true);row.setSoundEffectsEnabled(false);
        row.setBackground(shape(active?0x2EFFFFFF:0x14FFFFFF,14));
        if(item!=null)row.setTag(item.file.getAbsolutePath());
        final ImageView thumbView;
        if(item!=null){
            thumbView=new ImageView(this);thumbView.setScaleType(ImageView.ScaleType.CENTER_CROP);
            thumbView.setBackgroundColor(0xFF101521);
            row.addView(thumbView,pos(82,46,10,9));
        }else{
            thumbView=null;
            TextView up=text("＋",20,0xE6FFFFFF,"sans-serif-medium");up.setGravity(Gravity.CENTER);
            up.setBackground(shape(0x26FFFFFF,10));row.addView(up,pos(82,46,10,9));
        }
        TextView name=text(title,18,Color.WHITE,"sans-serif-medium");name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row.addView(name,pos(390,26,104,5));
        TextView sub=text(active?meta+"  ·  壁纸使用中":meta,14.5f,active?0xE6FFFFFF:0xB3FFFFFF,"sans-serif");sub.setSingleLine(true);
        sub.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row.addView(sub,pos(390,22,104,31));
        final boolean[] thumbLoaded={false};
        row.setOnFocusChangeListener((v,f)->{
            row.setBackground(shape(f?0xF7FFFFFF:(active?0x2EFFFFFF:0x14FFFFFF),14));
            name.setTextColor(f?0xFF111827:Color.WHITE);sub.setTextColor(f?0xFF5B6472:0x99FFFFFF);
            row.setElevation(px(f?8:0));
            if(f){
                navigationSound(0);
                // Pictures are decoded for the row under the focus only, so a long library opens at once.
                if(item!=null&&!thumbLoaded[0]){thumbLoaded[0]=true;loadThumb(thumbView,item.file,item.video);}
            }
        });
        row.setOnClickListener(v->{sound();action.run();});
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,px(62));lp.bottomMargin=px(6);row.setLayoutParams(lp);
        return row;
    }
    private Bitmap scaled(Bitmap source,int width,int height){
        if(source==null||source.getWidth()<=width&&source.getHeight()<=height)return source;
        Bitmap result=Bitmap.createScaledBitmap(source,width,height,true);if(result!=source)source.recycle();return result;
    }
    private void loadThumb(ImageView target,File file,boolean video){
        thumbs.execute(()->{
            Bitmap bitmap=null;
            if(video){
                android.media.MediaMetadataRetriever retriever=new android.media.MediaMetadataRetriever();
                try{ retriever.setDataSource(file.getPath());bitmap=scaled(retriever.getFrameAtTime(0),360,200); }
                catch(RuntimeException ignored){}
                finally{ try{retriever.release();}catch(Exception ignored){} }
            }else{
                BitmapFactory.Options probe=new BitmapFactory.Options();probe.inJustDecodeBounds=true;BitmapFactory.decodeFile(file.getPath(),probe);
                int sample=1;while(probe.outWidth/sample>360||probe.outHeight/sample>200)sample*=2;
                BitmapFactory.Options options=new BitmapFactory.Options();options.inSampleSize=sample;
                bitmap=BitmapFactory.decodeFile(file.getPath(),options);
            }
            final Bitmap result=bitmap;
            if(result!=null) handler.post(()->{ if(target.getParent()!=null) target.setImageBitmap(result); });
        });
    }

    private void mediaMenu(MediaLibrary.Item item){
        // LAN service stays up in the foreground, or in the background when explicitly enabled.
        // The panel had lifted the settings shade; put it back for the menu (and for the page if the menu is cancelled).
        if(sceneryShade!=null){sceneryShade.animate().cancel();sceneryShade.setAlpha(page.equals("settings")?1:0);}
        if(item.video){
            menu(item.name,new String[]{"在屏保里播放","删除"},-1,18f,index->{
                if(index==0)notice("屏保","视频会在屏保里播放。可在设置 → 外观 → 屏保里把等待时间改为 1 分钟，马上看到效果。");
                else removeMedia(item);
            });
            backToMenu(this::mediaScreen);
            return;
        }
        menu(item.name,new String[]{"设为壁纸","删除"},-1,18f,index->{
            if(index==0)applyPhoto(item);else removeMedia(item);
        });
        backToMenu(this::mediaScreen);
    }
    private void applyPhoto(MediaLibrary.Item item){
        boolean bright=brightPhoto(item.file);
        String path=item.file.getAbsolutePath();
        SettingSchema.edit(prefs).putString("wall_file",path).putBoolean("wall_light",bright).putString("wall_ext","").putString("wp_src","").apply();
        wpPool=null;wallpaper.frame=null;wallpaper.applied=null;wallpaper.cycleIndex=0;
        light=themeLight();paintChrome();wallpaper.update();
        // Rebuild the settings page that sits behind the panel, so its 壁纸 row already reads 手机照片.
        if(page.equals("settings"))showPage("settings",false);
        Toast.makeText(this,bright?"壁纸已换成这张照片，文字转为深色。":"壁纸已换成这张照片。",Toast.LENGTH_SHORT).show();
        // Stay in the library: the panel is translucent, so the new wallpaper shows behind it at once.
        mediaScreen(path);
    }
    private void removeMedia(MediaLibrary.Item item){
        confirm("删除文件","从 脱岗TV 删除“"+item.name+"”吗？","删除",()->{
            String path=item.file.getAbsolutePath();
            boolean wasWallpaper=path.equals(prefs.getString("wall_file",""));
            MediaLibrary.delete(item);
            if(wasWallpaper){
                SettingSchema.edit(prefs).remove("wall_file").apply();light=themeLight();paintChrome();wallpaper.update();
                if(page.equals("settings"))showPage("settings",false);
            }
            mediaScreen();
        });
    }

    /* ---------- 我的壁纸 → 从本机或 U 盘添加 ---------- */

    /** The photo/video read permission is asked for only when this screen is opened, never at startup.
     *  The build targets API 29 (see AndroidManifest), so even on Android 13+ the grant in use is the
     *  legacy READ_EXTERNAL_STORAGE one, which is also what the folder browser needs. */
    private String[] mediaPermissions(){
        return new String[]{"android.permission.READ_EXTERNAL_STORAGE"};
    }
    private boolean mediaPermission(){
        for(String p:mediaPermissions()) if(checkSelfPermission(p)!=PackageManager.PERMISSION_GRANTED)return false;
        return true;
    }
    private void pickFromDevice(){
        if(mediaPermission()){devicePicker();return;}
        // Stripped TV firmware (this TCL build has no such screen at all) leaves no activity for the runtime
        // permission prompt; requestPermissions() then throws ActivityNotFoundException straight out of the
        // click callback, which used to take the whole app down on the first tap of this row.
        try{ requestPermissions(mediaPermissions(),REQ_MEDIA); }
        catch(ActivityNotFoundException nowhereToAsk){
            notice("这台电视没有权限弹窗",
                "电视系统缺少「允许读取存储」的确认界面，权限申请不过来，本机和 U 盘的文件列不出。手机扫码上传不需要权限；或在电视设置 → 应用 → 脱岗TV → 权限里手动打开。");
        }
    }
    @Override public void onRequestPermissionsResult(int request,String[] permissions,int[] results){
        super.onRequestPermissionsResult(request,permissions,results);
        if(request!=REQ_MEDIA)return;
        // One of the two media grants is enough to list what that grant covers; the scan skips the rest.
        boolean any=false;
        for(int result:results)any|=result==PackageManager.PERMISSION_GRANTED;
        if(any)devicePicker();
        else Toast.makeText(this,"需要允许读取图片和视频，才能从本机和 U 盘添加壁纸。",Toast.LENGTH_LONG).show();
    }

    /** 从本机或 U 盘添加: browses the device's storage and every mounted drive, copying chosen files in. */
    private void devicePicker(){
        if(sceneryShade!=null){sceneryShade.animate().cancel();sceneryShade.setAlpha(page.equals("settings")?1:0);}
        final FrameLayout o=openOverlay(Color.TRANSPARENT);
        devicePanel=o;
        // Nearly opaque: this panel is a file browser, so the settings list behind it must not read as part of it.
        o.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,new int[]{0xFB000000,0xF6000000,0xE6000000}));
        overlayCancel=()->{
            devicePanel=null;deviceDir=null;deviceIndexed=false;deviceScan=false;deviceTrail.clear();cancelScan();
            // 退回上一级：我的壁纸列表；局域网服务在前台期间继续可用。
            if(page.equals("settings")) root.post(this::mediaScreen);
        };
        o.addView(text("从本机或 U 盘添加",34,Color.WHITE,"sans-serif-medium"),pos(660,44,48,58));
        deviceWhere=text("",14,0xB3FFFFFF,"sans-serif");
        deviceWhere.setSingleLine(true);deviceWhere.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        o.addView(deviceWhere,pos(700,22,49,106));
        deviceList=scrollList(o,540,330,48,138);        FrameLayout card=new FrameLayout(this);card.setBackground(shape(0x1FFFFFFF,20));o.addView(card,pos(276,332,640,150));
        card.addView(text("点文件行勾选，可跨文件夹多选",12,0x99FFFFFF,"sans-serif"),pos(240,16,18,8));
        card.addView(text("只读取图片和视频，原文件不会被改动。",11,0x80FFFFFF,"sans-serif"),pos(240,28,18,26));
        deviceStats=text("",11,0xCCFFFFFF,"sans-serif");
        deviceStats.setMaxLines(2);deviceStats.setEllipsize(android.text.TextUtils.TruncateAt.END);
        card.addView(deviceStats,pos(240,30,18,54));
        card.addView(deviceButton("全选",18,100,()->selectAllVisible()),pos(240,40,18,100));
        card.addView(deviceButton("取消全选",18,150,()->clearDeviceSelection()),pos(240,40,18,150));
        deviceImportButton=deviceButton("导入所选（0）",18,200,()->importSelected());
        card.addView(deviceImportButton,pos(240,40,18,200));
        card.addView(text("返回键回到上一层文件夹。",11,0x99FFFFFF,"sans-serif"),pos(240,16,18,252));
        card.addView(text("U 盘要在电视上挂载好，这里才会出现。",11,0x80FFFFFF,"sans-serif"),pos(240,16,18,276));
        deviceSelected.clear();deviceVisible.clear();deviceCheckPainters.clear();updateDeviceSelectedCount();
        showDeviceRoots();
    }
    /** Top level: the device's own storage and any mounted drive. */
    private void showDeviceRoots(){
        cancelScan();deviceScan=false;
        deviceDir=null;deviceVolume="";deviceIndexed=false;deviceTrail.clear();
        deviceVisible.clear();deviceCheckPainters.clear();
        deviceWhere.setText("选择要浏览的位置。");
        deviceList.removeAllViews();
        final TextView loading=pickerMessage("正在查找存储位置…");
        root.post(loading::requestFocus);
        loader.execute(()->{
            final List<MediaLibrary.Root> places=MediaLibrary.roots(this);
            handler.post(()->{
                if(overlay!=devicePanel||deviceDir!=null||deviceIndexed)return;
                deviceList.removeAllViews();
                View first=null;
                for(int i=0;i<places.size();i++){
                    final MediaLibrary.Root place=places.get(i);
                    // The count is filled in once the row has the focus, so a slow drive never delays the list.
                    String path=place.dir.getAbsolutePath();
                    View row=pickerRow(place.label,path,"▸",null,false,()->browse(place.dir,place.label),
                            new LazyInfo("root:"+path,place.dir,true));
                    deviceList.addView(row);
                    if(first==null)first=row;
                }
                // Newer systems forbid listing folders; their media index is the remaining way in.
                View indexed=pickerRow("系统媒体库","图片和视频 · 按系统索引列出","◎",null,false,this::showIndexed);
                deviceList.addView(indexed);
                // Last resort for a drive the app may only see folders in: the system file manager sees more.
                // Only offered when it exists — on many TV boxes nothing answers and the row is a dead end.
                if(systemPickerIntent()!=null){
                    View picker=pickerRow("系统文件选择器","由电视自带的文件管理挑选图片或视频","▣",null,false,this::openSystemPicker);
                    deviceList.addView(picker);
                }
                if(first==null)first=indexed;
                deviceStats.setText("找到 "+places.size()+" 个可浏览的位置");
                final View focus=first;
                root.post(focus::requestFocus);
            });
        });
    }
    /** What a place holds, read once its row has the focus: folder and media counts. When the top level
     *  holds no media but has folders, one level deeper is counted too, so the screen tells which location
     *  actually has the pictures without walking the whole drive. */
    private static String rootSummary(File dir){
        File[] children=dir.listFiles();
        if(children==null)return "无法读取";
        int folders=0,media=0;
        for(File child:children){
            String name=child.getName();
            if(name.startsWith("."))continue;
            if(MediaLibrary.isDir(child))folders++;
            else if(MediaLibrary.isMedia(child))media++;
        }
        String line=folders+" 个文件夹 · "+media+" 个图片/视频";
        if(media>0||folders==0)return line;
        int nested=0,scanned=0;
        for(File child:children){
            if(!child.isDirectory()||child.getName().startsWith("."))continue;
            if(++scanned>40||nested>300)break;
            File[] inner=child.listFiles();
            if(inner==null)continue;
            for(File file:inner)if(MediaLibrary.isMedia(file))nested++;
        }
        return line+(nested>0?"（子文件夹里 "+nested+" 个）":"");
    }
    /** Lists one folder: 返回上一级, its sub-folders, then its pictures and videos, newest first. */
    private void browse(final File dir,final String volume){
        cancelScan();deviceScan=false;
        deviceDir=dir;deviceVolume=volume;deviceIndexed=false;
        deviceVisible.clear();deviceCheckPainters.clear();
        deviceWhere.setText(volume+" · "+dir.getAbsolutePath());
        deviceList.removeAllViews();
        final TextView loading=pickerMessage("正在读取文件夹…");
        root.post(loading::requestFocus);
        loader.execute(()->{
            // Splitting and measuring thousands of entries is the expensive part; it happens here, never on
            // the UI thread, so the panel stays responsive and the wait is only for this one folder.
            final FolderListing listing=readFolder(dir);
            handler.post(()->{ if(overlay==devicePanel&&dir.equals(deviceDir))fillFolder(listing); });
        });
    }
    /** One folder read on the loader thread: entries already split, measured and trimmed, so the UI thread
     *  only has to build rows. */
    private static final class FolderListing {
        final File[] children;
        int folderTotal,media,otherTotal,hidden,unreadable;
        ArrayList<File> folders=new ArrayList<>(),files=new ArrayList<>(),others=new ArrayList<>();
        long[] sizes,otherSizes;
        boolean foldersCut,filesCut,othersCut;
        FolderListing(File[] children){ this.children=children; }
    }
    private static FolderListing readFolder(File dir){
        File[] children=dir.listFiles();
        if(children==null)return null;
        FolderListing out=new FolderListing(children);
        for(File child:children){
            String name=child.getName();
            if(name.startsWith(".")){out.hidden++;continue;}
            if(MediaLibrary.isDir(child)){ if(!name.equals("Android"))out.folders.add(child); }
            else if(MediaLibrary.isMedia(child))out.files.add(child);
            else{
                out.others.add(child);
                // Neither a folder nor a readable file: what a mount the app cannot stat looks like.
                if(!child.isFile())out.unreadable++;
            }
        }
        out.folderTotal=out.folders.size();out.media=out.files.size();out.otherTotal=out.others.size();
        // Name order, not newest first: comparing last-modified costs a stat per comparison, which on a drive
        // with thousands of files is what made reading a big folder take so long.
        out.files.sort(Comparator.comparing(File::getName,String.CASE_INSENSITIVE_ORDER));
        out.folders.sort(Comparator.comparing(File::getName,String.CASE_INSENSITIVE_ORDER));
        out.others.sort(Comparator.comparing(File::getName,String.CASE_INSENSITIVE_ORDER));
        out.filesCut=out.files.size()>300;if(out.filesCut)out.files=new ArrayList<>(out.files.subList(0,300));
        out.foldersCut=out.folders.size()>300;if(out.foldersCut)out.folders=new ArrayList<>(out.folders.subList(0,300));
        out.othersCut=out.others.size()>300;if(out.othersCut)out.others=new ArrayList<>(out.others.subList(0,300));
        out.sizes=new long[out.files.size()];
        for(int i=0;i<out.sizes.length;i++)out.sizes[i]=out.files.get(i).length();
        out.otherSizes=new long[out.others.size()];
        for(int i=0;i<out.otherSizes.length;i++)out.otherSizes[i]=out.others.get(i).length();
        return out;
    }
    private void fillFolder(FolderListing listing){
        deviceList.removeAllViews();
        if(listing==null){
            // listFiles() returns null for a folder the system will not let the app read.
            deviceStats.setText("这个位置读取失败");
            View stuck=pickerMessage("无法读取这个位置。请确认已允许读取存储；较新的系统不允许直接浏览文件夹，请返回上一层试试“系统媒体库”。");
            root.post(stuck::requestFocus);
            return;
        }
        ArrayList<File> folders=listing.folders,files=listing.files,others=listing.others;
        // The raw count comes first: if the folder really holds more than the list below shows, the system
        // is hiding entries from the app, which the other numbers alone would not reveal.
        deviceStats.setText("此文件夹读取到 "+listing.children.length+" 项："
                +listing.folderTotal+" 个文件夹 · "+listing.media+" 个图片/视频"
                +(listing.otherTotal>0?" · "+listing.otherTotal+" 个其他文件":"")
                +(listing.hidden>0?" · "+listing.hidden+" 个隐藏":"")
                +(listing.unreadable>0?" · "+listing.unreadable+" 个无法读取":""));
        View up=null;
        if(!deviceTrail.isEmpty())
            up=pickerRow("返回上一级",deviceTrail.get(deviceTrail.size()-1).getAbsolutePath(),"↩",null,false,this::deviceUp);
        if(up!=null)deviceList.addView(up);
        View first=null;
        // Some IPTV firmware hands the app a folder's sub-folders but none of its files. That is not a format
        // problem; the system file manager keeps its own access, so offer it right where the files are missing.
        if(!folders.isEmpty()&&files.isEmpty()&&others.isEmpty()){
            String perm=mediaPermission()?"存储权限已允许":"存储权限未允许";
            if(systemPickerIntent()!=null){
                View hint=pickerRow("没读到任何文件",perm+" · 点这里用电视自带的文件管理器选","!",null,false,this::openSystemPicker);
                deviceList.addView(hint);
                if(first==null)first=hint;
            }else{
                pickerMessage(perm+"，这里只读到文件夹：先用下面的「搜索所有子文件夹」，或返回上一层用「系统媒体库」。");
            }
        }
        // The files may be any number of folders down; one press searches the whole place.
        if(!folders.isEmpty()){
            View search=pickerRow("搜索所有子文件夹","把这里及其下面每个文件夹里的图片和视频都找出来","≡",null,false,this::startScan);
            deviceList.addView(search);
            if(first==null)first=search;
        }
        for(final File folder:folders){
            String path=folder.getAbsolutePath();
            View row=pickerRow(folder.getName(),"文件夹","▸",null,false,()->enterFolder(folder),
                    new LazyInfo("folder:"+path,folder,false));
            deviceList.addView(row);
            if(first==null)first=row;
        }
        for(int i=0;i<files.size();i++){
            final File file=files.get(i);
            boolean video=MediaLibrary.isVideoFile(file);
            View row=selectablePickerRow(file.getName(),(video?"视频":"图片")+" · "+size(listing.sizes[i]),null,file,video,file);
            deviceList.addView(row);
            if(first==null)first=row;
        }
        // Files the library refuses are still shown, so a picture that stays out is visibly out rather than
        // silently missing.
        for(int i=0;i<others.size();i++){
            final File file=others.get(i);
            View row=pickerRow(file.getName(),"其他文件 · "+size(listing.otherSizes[i])+" · 不能作为壁纸","×",null,false,
                    ()->Toast.makeText(this,"这个文件不是图片或视频，不能作为壁纸。",Toast.LENGTH_SHORT).show());
            deviceList.addView(row);
            if(first==null)first=row;
        }
        if(listing.foldersCut||listing.filesCut||listing.othersCut)
            pickerMessage("列表只列出前 300 项；其余用「搜索所有子文件夹」查找，或点进子文件夹查看。");
        if(first==null)first=pickerMessage("这个文件夹是空的。");
        final View focus=first;
        root.post(focus::requestFocus);
    }
    /** "文件夹 · 12 项" under a sub-folder row, so a folder that hides the pictures one level down says so. */
    private static String folderMeta(File folder){
        String[] names=folder.list();
        if(names==null)return "文件夹 · 无法读取";
        return names.length==0?"文件夹 · 空":"文件夹 · "+names.length+" 项";
    }
    /** A row's second line that is worth reading only once the row is seen: what a place or a folder holds. */
    private static final class LazyInfo {
        final String key; final File dir; final boolean root;
        LazyInfo(String key,File dir,boolean root){this.key=key;this.dir=dir;this.root=root;}
        String read(){ return root?rootSummary(dir):folderMeta(dir); }
    }
    private void showLazyCount(final TextView sub,final String base,final LazyInfo info){
        String known=lazyCounts.get(info.key);
        if(known!=null){ sub.setText(base+" · "+known); return; }
        if(!lazyPending.add(info.key))return;
        wantedCount=info.key;
        counts.execute(()->{
            // The focus has moved on: this count is no longer on screen, so do not read a slow folder for it.
            if(!info.key.equals(wantedCount)){
                handler.post(()->lazyPending.remove(info.key));
                return;
            }
            String value=null;
            try{ value=info.read(); }catch(RuntimeException ignored){}
            final String result=value;
            handler.post(()->{
                lazyPending.remove(info.key);
                if(result==null||sub.getParent()==null)return;
                lazyCounts.put(info.key,result);
                sub.setText(base+" · "+result);
            });
        });
    }
    /** Walks the folder shown and everything under it, then lists every picture and video as one flat list. */
    private void startScan(){
        if(deviceDir==null)return;
        final File folder=deviceDir;
        cancelScan();
        final boolean[] cancel={false};
        scanCancel=cancel;
        final int token=scanToken;
        deviceScan=true;
        deviceVisible.clear();deviceCheckPainters.clear();
        deviceList.removeAllViews();
        deviceWhere.setText(deviceVolume+" · 搜索 "+folder.getAbsolutePath());
        final TextView loading=pickerMessage("正在搜索所有子文件夹…");
        root.post(loading::requestFocus);
        loader.execute(()->{
            final List<MediaLibrary.Found> found=MediaLibrary.scan(folder,8,500,cancel);
            handler.post(()->{
                if(overlay!=devicePanel||token!=scanToken||!deviceScan)return;
                fillScan(folder,found);
            });
        });
    }
    private void fillScan(File folder,List<MediaLibrary.Found> found){
        deviceList.removeAllViews();
        View back=pickerRow("返回文件夹列表",folder.getAbsolutePath(),"↩",null,false,this::endScan);
        deviceList.addView(back);
        for(int i=0;i<found.size()&&i<300;i++){
            final MediaLibrary.Found item=found.get(i);
            View row=selectablePickerRow(item.file.getName(),(item.video?"视频":"图片")+" · "+size(item.size)+" · "+item.path,
                    null,item.file,item.video,item.file);
            deviceList.addView(row);
        }
        deviceStats.setText("搜索到 "+found.size()+" 个图片/视频"+(found.size()>300?"（只列出前 300 个）":""));
        root.post(back::requestFocus);
    }
    private void endScan(){
        cancelScan();
        deviceScan=false;
        if(deviceDir!=null)browse(deviceDir,deviceVolume);
    }
    /** Stops a running search: its result is dropped, and the walk itself stops at the next folder. */
    private void cancelScan(){
        if(scanCancel!=null)scanCancel[0]=true;
        scanCancel=null;
        scanToken++;
    }
    /** The fallback for Android 10+: what the system has indexed, newest first, flat. */
    private void showIndexed(){
        cancelScan();deviceScan=false;
        deviceIndexed=true;deviceDir=null;
        deviceVisible.clear();deviceCheckPainters.clear();
        deviceWhere.setText("系统媒体库 · 图片和视频");
        deviceList.removeAllViews();
        final TextView loading=pickerMessage("正在读取系统媒体库…");
        root.post(loading::requestFocus);
        loader.execute(()->{
            final List<MediaLibrary.Indexed> found=MediaLibrary.indexed(this,300);
            handler.post(()->{
                if(overlay!=devicePanel||!deviceIndexed)return;
                deviceList.removeAllViews();
                View first=null;
                for(MediaLibrary.Indexed item:found){
                    View row=selectableIndexedRow(item);
                    deviceList.addView(row);
                    if(first==null)first=row;
                }
                if(first==null)first=pickerMessage("系统媒体库里没有图片或视频。有的电视不索引 U 盘，请返回用文件夹浏览。");
                deviceStats.setText("系统索引：共 "+found.size()+" 个图片/视频");
                final View focus=first;
                root.post(focus::requestFocus);
            });
        });
    }
    private View pickerIndexedRow(final MediaLibrary.Indexed item,Runnable action){
        FrameLayout row=new FrameLayout(this);
        row.setFocusable(true);row.setFocusableInTouchMode(true);row.setSoundEffectsEnabled(false);
        row.setBackground(shape(0x14FFFFFF,14));
        ImageView image=new ImageView(this);image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        image.setBackgroundColor(0xFF101521);
        row.addView(image,pos(82,46,10,9));
        TextView name=text(item.name,15,Color.WHITE,"sans-serif-medium");name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row.addView(name,pos(390,22,104,8));
        TextView sub=text((item.video?"视频":"图片")+" · "+size(item.size)+" · "+item.where,11,0x99FFFFFF,"sans-serif");
        sub.setSingleLine(true);sub.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        row.addView(sub,pos(390,16,104,34));
        final boolean[] thumbLoaded={false};
        row.setOnFocusChangeListener((v,focused)->{
            row.setBackground(shape(focused?0xF7FFFFFF:0x14FFFFFF,14));
            name.setTextColor(focused?0xFF111827:Color.WHITE);sub.setTextColor(focused?0xFF5B6472:0x99FFFFFF);
            row.setElevation(px(focused?8:0));
            if(focused){
                navigationSound(0);
                // The index can hold hundreds of pictures; only the one under the focus is decoded.
                if(!thumbLoaded[0]){thumbLoaded[0]=true;loadThumb(image,item.uri,item.video);}
            }
        });
        row.setOnClickListener(v->{sound();action.run();});
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,px(62));lp.bottomMargin=px(6);row.setLayoutParams(lp);
        return row;
    }
    private void importIndexed(final MediaLibrary.Indexed item){
        Toast.makeText(this,"正在导入…",Toast.LENGTH_SHORT).show();
        final FrameLayout panel=overlay;
        importer.execute(()->{
            String error=null,path=null;
            try(InputStream in=getContentResolver().openInputStream(item.uri)){
                if(in==null)throw new java.io.IOException("open");
                MediaLibrary.Item saved=MediaLibrary.save(this,in,item.name,item.size);
                MediaLibrary.recordTaken(this,saved);
                path=saved.file.getAbsolutePath();
            }catch(java.io.IOException|SecurityException e){ error=e.getMessage(); }
            final String message=error,savedPath=path;
            handler.post(()->{
                if(message!=null){Toast.makeText(this,importError(message),Toast.LENGTH_LONG).show();return;}
                if(overlay==panel){
                    devicePanel=null;deviceDir=null;deviceIndexed=false;deviceScan=false;deviceTrail.clear();cancelScan();
                    mediaScreen(savedPath);
                }else Toast.makeText(this,"已添加到我的壁纸。",Toast.LENGTH_SHORT).show();
            });
        });
    }
    private void loadThumb(ImageView target,final android.net.Uri uri,final boolean video){
        thumbs.execute(()->{
            Bitmap bitmap=null;
            try{
                if(video){
                    android.media.MediaMetadataRetriever retriever=new android.media.MediaMetadataRetriever();
                    try{ retriever.setDataSource(this,uri);bitmap=scaled(retriever.getFrameAtTime(0),360,200); }
                    catch(RuntimeException ignored){}
                    finally{ try{retriever.release();}catch(Exception ignored){} }
                }else{
                    BitmapFactory.Options probe=new BitmapFactory.Options();probe.inJustDecodeBounds=true;
                    try(InputStream in=getContentResolver().openInputStream(uri)){ if(in!=null)BitmapFactory.decodeStream(in,null,probe); }
                    int sample=1;while(probe.outWidth>0&&(probe.outWidth/sample>360||probe.outHeight/sample>200))sample*=2;
                    BitmapFactory.Options options=new BitmapFactory.Options();options.inSampleSize=sample;
                    try(InputStream in=getContentResolver().openInputStream(uri)){ if(in!=null)bitmap=BitmapFactory.decodeStream(in,null,options); }
                }
            }catch(java.io.IOException|SecurityException ignored){}
            final Bitmap result=bitmap;
            if(result!=null) handler.post(()->{ if(target.getParent()!=null) target.setImageBitmap(result); });
        });
    }
    private void enterFolder(File folder){
        if(deviceDir!=null)deviceTrail.add(deviceDir);
        browse(folder,deviceVolume);
    }
    private void deviceUp(){
        if(deviceDir==null)return;
        if(deviceTrail.isEmpty()){showDeviceRoots();return;}
        File parent=deviceTrail.remove(deviceTrail.size()-1);
        browse(parent,deviceVolume);
    }
    /** Adds pixels (and a video's length) to a row's second line once they have been read, on demand. */
    private void showMediaInfo(final TextView sub,final File file,final String base){
        final String key=file.getAbsolutePath();
        String known=mediaInfo.get(key);
        if(known!=null){ sub.setText(base+" · "+known); return; }
        if(!mediaInfoPending.add(key))return;
        loader.execute(()->{
            final String info=MediaLibrary.info(file);
            handler.post(()->{
                mediaInfoPending.remove(key);
                if(info==null)return;
                mediaInfo.put(key,info);
                if(sub.getParent()!=null)sub.setText(base+" · "+info);
            });
        });
    }
    /** 多选面板里的一个按钮：聚焦变亮，按 OK 执行。 */
    private TextView deviceButton(String label,float x,float y,Runnable action){
        TextView b=text(label,14,Color.WHITE,"sans-serif-medium");b.setGravity(Gravity.CENTER);
        b.setBackground(shape(0x2EFFFFFF,12));b.setFocusable(true);b.setFocusableInTouchMode(true);b.setSoundEffectsEnabled(false);
        b.setOnFocusChangeListener((v,f)->{b.setBackground(shape(f?0xF7FFFFFF:0x2EFFFFFF,12));b.setTextColor(f?0xFF111827:Color.WHITE);if(f)navigationSound(0);});
        b.setOnClickListener(v->{sound();action.run();});
        return b;
    }
    private void updateDeviceSelectedCount(){
        if(deviceImportButton!=null)deviceImportButton.setText("导入所选（"+deviceSelected.size()+"）");
    }
    /** 全选：把当前这一屏列出的所有图片/视频加入勾选。 */
    private void selectAllVisible(){
        deviceSelected.putAll(deviceVisible);
        for(Runnable paint:deviceCheckPainters)paint.run();
        updateDeviceSelectedCount();
        Toast.makeText(this,"已全选当前列表的 "+deviceVisible.size()+" 个",Toast.LENGTH_SHORT).show();
    }
    private void clearDeviceSelection(){
        deviceSelected.clear();
        for(Runnable paint:deviceCheckPainters)paint.run();
        updateDeviceSelectedCount();
    }
    /** 批量导入勾选的所有项：图片/视频（File 或系统媒体库 Indexed）逐个复制，最后一次性统计。 */
    private void importSelected(){
        if(deviceSelected.isEmpty()){Toast.makeText(this,"请先勾选要添加的图片或视频。",Toast.LENGTH_SHORT).show();return;}
        final ArrayList<Object> chosen=new ArrayList<>(deviceSelected.values());
        final FrameLayout panel=overlay;
        Toast.makeText(this,"正在导入 "+chosen.size()+" 个…",Toast.LENGTH_SHORT).show();
        importer.execute(()->{
            int ok=0,fail=0;String lastPath=null;
            for(Object item:chosen){
                String path=null;
                try{
                    MediaLibrary.Item saved;
                    if(item instanceof File){
                        File f=(File)item;
                        try(InputStream in=new java.io.FileInputStream(f)){saved=MediaLibrary.save(this,in,f.getName(),f.length());}
                    }else if(item instanceof MediaLibrary.Indexed){
                        MediaLibrary.Indexed it=(MediaLibrary.Indexed)item;
                        try(InputStream in=getContentResolver().openInputStream(it.uri)){
                            if(in==null)throw new java.io.IOException("open");
                            saved=MediaLibrary.save(this,in,it.name,it.size);
                        }
                    }else continue;
                    MediaLibrary.recordTaken(this,saved);
                    path=saved.file.getAbsolutePath();ok++;
                }catch(Exception e){fail++;}
                if(path!=null)lastPath=path;
            }
            final int good=ok,bad=fail;
            final String savedPath=lastPath;
            handler.post(()->{
                deviceSelected.clear();deviceVisible.clear();deviceCheckPainters.clear();
                updateDeviceSelectedCount();
                Toast.makeText(this,"已添加 "+good+" 个到我的壁纸"+(bad>0?"，失败 "+bad+" 个":"")+"。",Toast.LENGTH_LONG).show();
                if(overlay==panel&&savedPath!=null){
                    devicePanel=null;deviceDir=null;deviceIndexed=false;deviceScan=false;deviceTrail.clear();cancelScan();
                    mediaScreen(savedPath);
                }
            });
        });
    }
    /** 可勾选的文件行：左侧复选框，选中行整体高亮；点一下切换勾选（不立即导入）。 */
    private View selectablePickerRow(String title,String meta,String glyph,File thumb,boolean video,final File item){
        final String key=item.getAbsolutePath();
        FrameLayout row=new FrameLayout(this);
        row.setFocusable(true);row.setFocusableInTouchMode(true);row.setSoundEffectsEnabled(false);
        final TextView box=checkBox();row.addView(box,pos(32,32,12,15));
        final ImageView thumbView;
        if(thumb!=null){
            thumbView=new ImageView(this);thumbView.setScaleType(ImageView.ScaleType.CENTER_CROP);
            thumbView.setBackgroundColor(0xFF101521);row.addView(thumbView,pos(80,46,52,8));
        }else thumbView=null;
        final TextView name=text(title,15,Color.WHITE,"sans-serif-medium");name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);row.addView(name,pos(372,22,142,8));
        final TextView sub=text(meta,11,0x99FFFFFF,"sans-serif");sub.setSingleLine(true);
        sub.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);row.addView(sub,pos(372,16,142,34));
        final boolean[] focused={false},thumbLoaded={false};
        final Runnable paint=()->{boolean sel=deviceSelected.containsKey(key);
            paintCheck(box,sel);
            row.setBackground(shape(focused[0]?0xF7FFFFFF:sel?0x2A1E3239:0x14FFFFFF,14));
            name.setTextColor(focused[0]?0xFF111827:Color.WHITE);sub.setTextColor(focused[0]?0xFF5B6472:0x99FFFFFF);
            row.setElevation(px(focused[0]?8:0));};
        paint.run();deviceVisible.put(key,item);deviceCheckPainters.add(paint);
        row.setOnFocusChangeListener((v,f)->{focused[0]=f;paint.run();
            if(f){navigationSound(0);
                if(thumbView!=null&&!thumbLoaded[0]){thumbLoaded[0]=true;loadThumb(thumbView,thumb,video);}
                if(thumb!=null)showMediaInfo(sub,thumb,meta);}});
        row.setOnClickListener(v->{sound();
            if(deviceSelected.containsKey(key))deviceSelected.remove(key);else deviceSelected.put(key,item);
            paint.run();updateDeviceSelectedCount();});
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,px(62));lp.bottomMargin=px(6);row.setLayoutParams(lp);
        return row;
    }
    /** 左侧复选框：未选是空心方框，选中是实心绿底带白色对勾。 */
    private TextView checkBox(){
        TextView box=text("",15,Color.WHITE,"sans-serif-medium");box.setGravity(Gravity.CENTER);
        GradientDrawable bg=new GradientDrawable();bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(px(7));bg.setColor(0x00000000);bg.setStroke(px(2),0xB3FFFFFF);box.setBackground(bg);
        return box;
    }
    private void paintCheck(TextView box,boolean sel){
        GradientDrawable bg=(GradientDrawable)box.getBackground();
        if(sel){bg.setColor(0xFF34C759);bg.setStroke(0,0);box.setText("✓");}
        else{bg.setColor(0x00000000);bg.setStroke(px(2),0xB3FFFFFF);box.setText("");}
    }
    /** 系统媒体库行的可勾选版本：左侧复选框，选中行高亮。 */
    private View selectableIndexedRow(final MediaLibrary.Indexed item){
        final String key="idx:"+item.uri.toString();
        FrameLayout row=new FrameLayout(this);
        row.setFocusable(true);row.setFocusableInTouchMode(true);row.setSoundEffectsEnabled(false);
        final TextView box=checkBox();row.addView(box,pos(32,32,12,15));
        ImageView image=new ImageView(this);image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        image.setBackgroundColor(0xFF101521);row.addView(image,pos(80,46,52,8));
        final TextView name=text(item.name,15,Color.WHITE,"sans-serif-medium");name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);row.addView(name,pos(372,22,142,8));
        final TextView sub=text((item.video?"视频":"图片")+" · "+size(item.size)+" · "+item.where,11,0x99FFFFFF,"sans-serif");
        sub.setSingleLine(true);sub.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);row.addView(sub,pos(372,16,142,34));
        final boolean[] focused={false},thumbLoaded={false};
        final Runnable paint=()->{boolean sel=deviceSelected.containsKey(key);
            paintCheck(box,sel);
            row.setBackground(shape(focused[0]?0xF7FFFFFF:sel?0x2A1E3239:0x14FFFFFF,14));
            name.setTextColor(focused[0]?0xFF111827:Color.WHITE);sub.setTextColor(focused[0]?0xFF5B6472:0x99FFFFFF);
            row.setElevation(px(focused[0]?8:0));};
        paint.run();deviceVisible.put(key,item);deviceCheckPainters.add(paint);
        row.setOnFocusChangeListener((v,f)->{focused[0]=f;paint.run();
            if(f){navigationSound(0);if(!thumbLoaded[0]){thumbLoaded[0]=true;loadThumb(image,item.uri,item.video);}}});
        row.setOnClickListener(v->{sound();
            if(deviceSelected.containsKey(key))deviceSelected.remove(key);else deviceSelected.put(key,item);
            paint.run();updateDeviceSelectedCount();});
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,px(62));lp.bottomMargin=px(6);row.setLayoutParams(lp);
        return row;
    }
    private View pickerRow(String title,String meta,String glyph,File thumb,boolean video,Runnable action){
        return pickerRow(title,meta,glyph,thumb,video,action,null);
    }
    private View pickerRow(String title,String meta,String glyph,File thumb,boolean video,Runnable action,LazyInfo lazy){
        FrameLayout row=new FrameLayout(this);
        row.setFocusable(true);row.setFocusableInTouchMode(true);row.setSoundEffectsEnabled(false);
        row.setBackground(shape(0x14FFFFFF,14));
        final ImageView thumbView;
        if(thumb!=null){
            thumbView=new ImageView(this);thumbView.setScaleType(ImageView.ScaleType.CENTER_CROP);
            thumbView.setBackgroundColor(0xFF101521);
            row.addView(thumbView,pos(82,46,10,9));
        }else{
            thumbView=null;
            TextView mark=text(glyph,18,0xE6FFFFFF,"sans-serif-medium");mark.setGravity(Gravity.CENTER);
            mark.setBackground(shape(0x26FFFFFF,10));row.addView(mark,pos(82,46,10,9));
        }
        TextView name=text(title,15,Color.WHITE,"sans-serif-medium");name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row.addView(name,pos(390,22,104,8));
        TextView sub=text(meta,11,0x99FFFFFF,"sans-serif");sub.setSingleLine(true);
        sub.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        row.addView(sub,pos(390,16,104,34));
        final boolean[] thumbLoaded={false};
        row.setOnFocusChangeListener((v,focused)->{
            row.setBackground(shape(focused?0xF7FFFFFF:0x14FFFFFF,14));
            name.setTextColor(focused?0xFF111827:Color.WHITE);sub.setTextColor(focused?0xFF5B6472:0x99FFFFFF);
            row.setElevation(px(focused?8:0));
            if(focused){
                navigationSound(0);
                // Pixels and length are read only for the file under the focus, so a big folder stays quick;
                // the same goes for the picture itself, which is decoded the first time the row is seen.
                if(thumb!=null&&!thumbLoaded[0]){thumbLoaded[0]=true;loadThumb(thumbView,thumb,video);}
                if(thumb!=null)showMediaInfo(sub,thumb,meta);
                if(lazy!=null)showLazyCount(sub,meta,lazy);
            }
        });
        row.setOnClickListener(v->{sound();action.run();});
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,px(62));lp.bottomMargin=px(6);row.setLayoutParams(lp);
        return row;
    }
    private TextView pickerMessage(String value){
        TextView row=text(value,13,0x99FFFFFF,"sans-serif");
        row.setPadding(px(14),px(8),0,0);
        // Focusable even though it does nothing: the panel must own the focus, never the page behind it.
        row.setFocusable(true);row.setFocusableInTouchMode(true);row.setSoundEffectsEnabled(false);
        row.setOnClickListener(v->{});
        deviceList.addView(row);
        return row;
    }
    /** Copies one file from the device or a U 盘 into the library, then shows it in 我的壁纸. */
    private void importFile(final File file){
        Toast.makeText(this,"正在导入…",Toast.LENGTH_SHORT).show();
        final FrameLayout panel=overlay;
        importer.execute(()->{
            String error=null,path=null;
            try(InputStream in=new java.io.FileInputStream(file)){
                MediaLibrary.Item saved=MediaLibrary.save(this,in,file.getName(),file.length());
                MediaLibrary.recordTaken(this,saved);
                path=saved.file.getAbsolutePath();
            }catch(java.io.IOException|SecurityException e){ error=e.getMessage(); }
            final String message=error,savedPath=path;
            handler.post(()->{
                if(message!=null){Toast.makeText(this,importError(message),Toast.LENGTH_LONG).show();return;}
                // The panel may have been closed while a large video was copying; then only the toast confirms it.
                if(overlay==panel){
                    devicePanel=null;deviceDir=null;deviceIndexed=false;deviceScan=false;deviceTrail.clear();cancelScan();
                    mediaScreen(savedPath);
                }else Toast.makeText(this,"已添加到我的壁纸。",Toast.LENGTH_SHORT).show();
            });
        });
    }
    private String importError(String code){
        if(code==null)code="";
        // A full partition also shows up as the system's own ENOSPC from halfway through a copy.
        if("no space".equals(code)||code.contains("No space")||code.contains("ENOSPC"))
            return "电视剩余空间不够，放不下这个文件。清掉一些应用或「我的壁纸」里的旧文件再试。";
        if("quota".equals(code))return "电视空间不足：「我的壁纸」最多用 1 GB，先删掉一些文件再导入。";
        if("too large".equals(code))return "这个文件超过 400 MB，不能导入。";
        if("unsupported".equals(code))return "这个文件不是图片或视频。";
        return "这个文件读不出来，换一个试试。";
    }
    /** Hands the job to the system's file manager. On a few boxes an app can list a drive's folders but not
     *  its files; the picker runs with the system's own access, so the file can still be chosen there.
     *  Returns null when the firmware has no document picker: some IPTV boxes ship file managers that never
     *  register for OPEN_DOCUMENT or GET_CONTENT, and the entry would only open an empty chooser. */
    private Intent systemPickerIntent(){
        Intent open=new Intent(Intent.ACTION_OPEN_DOCUMENT);
        open.addCategory(Intent.CATEGORY_OPENABLE);
        open.setType("*/*");
        open.putExtra(Intent.EXTRA_MIME_TYPES,new String[]{"image/*","video/*"});
        if(open.resolveActivity(getPackageManager())!=null)return open;
        Intent get=new Intent(Intent.ACTION_GET_CONTENT);
        get.addCategory(Intent.CATEGORY_OPENABLE);
        get.setType("*/*");
        get.putExtra(Intent.EXTRA_MIME_TYPES,new String[]{"image/*","video/*"});
        if(get.resolveActivity(getPackageManager())!=null)return get;
        return null;
    }
    private void openSystemPicker(){
        Intent intent=systemPickerIntent();
        if(intent==null){
            Toast.makeText(this,"这台电视没有系统文件选择器，请在列表里浏览文件夹。",Toast.LENGTH_LONG).show();
            return;
        }
        try{ startActivityForResult(intent,REQ_OPEN); }
        catch(RuntimeException ignored){ Toast.makeText(this,"这台电视的系统文件选择器打不开。",Toast.LENGTH_LONG).show(); }
    }
    /** Copies a file chosen in the system picker into the library. */
    private void importPicked(final android.net.Uri uri){
        Toast.makeText(this,"正在导入…",Toast.LENGTH_SHORT).show();
        final FrameLayout panel=overlay;
        importer.execute(()->{
            String name=null,error=null,path=null;
            long length=0;
            try(android.database.Cursor cur=getContentResolver().query(uri,
                    new String[]{android.provider.MediaStore.MediaColumns.DISPLAY_NAME,
                            android.provider.MediaStore.MediaColumns.SIZE},null,null,null)){
                if(cur!=null&&cur.moveToFirst()){ name=cur.getString(0); length=cur.getLong(1); }
            }catch(RuntimeException ignored){}
            if(name==null||name.isEmpty())name=uri.getLastPathSegment();
            if(name==null||MediaLibrary.extension(name).isEmpty()){
                String mime=getContentResolver().getType(uri);
                String ext=mime==null||!mime.contains("/")?"":mime.substring(mime.indexOf('/')+1).toLowerCase(java.util.Locale.US);
                if(ext.equals("jpeg"))ext="jpg";
                name=(name==null?"选择":name)+(ext.isEmpty()?"":"."+ext);
            }
            try(InputStream in=getContentResolver().openInputStream(uri)){
                if(in==null)throw new java.io.IOException("open");
                MediaLibrary.Item saved=MediaLibrary.save(this,in,name,length);
                MediaLibrary.recordTaken(this,saved);
                path=saved.file.getAbsolutePath();
            }catch(java.io.IOException|SecurityException e){ error=e.getMessage(); }
            final String message=error,savedPath=path;
            handler.post(()->{
                if(message!=null){Toast.makeText(this,importError(message),Toast.LENGTH_LONG).show();return;}
                if(overlay==panel){
                    devicePanel=null;deviceDir=null;deviceIndexed=false;deviceScan=false;deviceTrail.clear();cancelScan();
                    mediaScreen(savedPath);
                }else Toast.makeText(this,"已添加到我的壁纸。",Toast.LENGTH_SHORT).show();
            });
        });
    }
    /** Fixed 8089 keeps the printed address stable; a conflict is reported instead of silently changing ports. */
    private boolean startUploadServer(){
        received=0;
        if(!LanPreferences.service(this)){uploading=false;return false;}
        uploading=LanService.start(this);
        if(!uploading)Toast.makeText(this,"局域网服务没有启动，请稍后再试。",Toast.LENGTH_LONG).show();
        else handler.postDelayed(()->{uploading=LanService.isRunning();if(overlay==mediaPanel)refreshMediaPanel();},350);
        return uploading;
    }
    private void refreshMediaPanel(){
        if(!started||isDestroyed()||overlay==null||overlay!=mediaPanel)return;
        View focus=getCurrentFocus();Object tag=focus==null?null:focus.getTag();
        mediaScreen(tag==null?null:tag.toString());
    }
    boolean remoteReady(){return started&&!isDestroyed();}
    JSONObject handleRemote(JSONObject request){
        JSONObject out=new JSONObject();
        try{
            String action=request.optString("action");
            if(action.startsWith("configure."))action=action.substring(10);
            if(action.equals("choose_tree")){SafStore.choose(this);}
            else if(action.equals("accessibility")){return openAccessibilitySettings();}
            else if(action.equals("screen_mirror_start")){startScreenMirror();}
            else if(action.equals("screen_mirror_stop")){ScreenMirrorService.stop(this);}
            else if(action.equals("page.home"))landOnHome();
            else if(action.equals("page.apps"))showPage("apps",true);
            else if(action.equals("page.settings"))showPage("settings",true);
            else if(action.equals("page.media"))mediaScreen(null);
            else if(action.equals("nav.up"))remoteKey(KeyEvent.KEYCODE_DPAD_UP);
            else if(action.equals("nav.down"))remoteKey(KeyEvent.KEYCODE_DPAD_DOWN);
            else if(action.equals("nav.left"))remoteKey(KeyEvent.KEYCODE_DPAD_LEFT);
            else if(action.equals("nav.right"))remoteKey(KeyEvent.KEYCODE_DPAD_RIGHT);
            else if(action.equals("nav.select"))remoteKey(KeyEvent.KEYCODE_DPAD_CENTER);
            else if(action.equals("nav.back"))remoteKey(KeyEvent.KEYCODE_BACK);
            else if(action.equals("nav.menu"))remoteKey(KeyEvent.KEYCODE_MENU);
            else if(action.equals("touch.tap")||action.equals("touch.swipe"))remoteTouch(request,action.equals("touch.swipe"));
            else return ControlBus.error("不支持的操作。");
            out.put("ok",true);
        }catch(Exception ignored){out=ControlBus.error("操作格式不正确。");}
        return out;
    }
    private void startScreenMirror(){
        if(ScreenMirrorService.running()){ScreenMirrorService.stop(this);return;}
        if(!ScreenMirrorService.supported(this)){notice("同屏触控","这台电视的系统没有屏幕捕获授权入口，无法开启实时同屏。");return;}
        try{
            MediaProjectionManager manager=(MediaProjectionManager)getSystemService(MEDIA_PROJECTION_SERVICE);
            if(manager==null){notice("同屏触控","这台设备不支持屏幕共享。");return;}
            startActivityForResult(manager.createScreenCaptureIntent(),REQ_SCREEN_MIRROR);
        }catch(RuntimeException ignored){notice("同屏触控","无法打开屏幕共享授权，请检查系统是否提供该功能。");}
    }
    private void remoteKey(int code){
        long now=SystemClock.uptimeMillis();
        dispatchKeyEvent(new KeyEvent(now,now,KeyEvent.ACTION_DOWN,code,0));
        dispatchKeyEvent(new KeyEvent(now,now+30,KeyEvent.ACTION_UP,code,0));
    }
    private void remoteTouch(JSONObject request,boolean swipe){
        double x=request.optDouble("x",Double.NaN),y=request.optDouble("y",Double.NaN);
        double x2=request.optDouble("x2",x),y2=request.optDouble("y2",y);
        if(!validUnit(x)||!validUnit(y)||!validUnit(x2)||!validUnit(y2))throw new IllegalArgumentException();
        android.util.DisplayMetrics dm=getResources().getDisplayMetrics();
        float sx=dm.widthPixels,sy=dm.heightPixels;
        long now=SystemClock.uptimeMillis();
        MotionEvent down=MotionEvent.obtain(now,now,MotionEvent.ACTION_DOWN,(float)(x*sx),(float)(y*sy),0);
        dispatchTouchEvent(down);down.recycle();
        if(swipe){
            MotionEvent move=MotionEvent.obtain(now,now+80,MotionEvent.ACTION_MOVE,(float)(x2*sx),(float)(y2*sy),0);
            dispatchTouchEvent(move);move.recycle();
        }
        MotionEvent up=MotionEvent.obtain(now,now+(swipe?220:60),MotionEvent.ACTION_UP,(float)((swipe?x2:x)*sx),(float)((swipe?y2:y)*sy),0);
        dispatchTouchEvent(up);up.recycle();
    }
    private static boolean validUnit(double value){return !Double.isNaN(value)&&!Double.isInfinite(value)&&value>=0&&value<=1;}
    private String[] lanClipById(String id){
        if(id==null)return null;for(String[] clip:WallSource.AERIALS)if(id.equals(clip[1]))return clip;return null;
    }
    private boolean lanSettingsRefreshPending;
    private void applyLanSettings(Set<String> keys){
        if(!started||isDestroyed()||keys==null||keys.isEmpty())return;
        if(page.equals("settings"))lanSettingsRefreshPending=true;
        boolean saverWasActive=screenSaver!=null;
        boolean wallpaperChanged=keys.contains("wallpaper")||keys.contains("wall_ext")||keys.contains("wp_src");
        boolean videoChanged=keys.contains("vid_quality")||keys.contains("vid_cap")
            ||keys.contains("wall_ext")&&"video".equals(prefs.getString("wall_ext",""))
            ||keys.contains("wp_src")&&wpSources().contains("video");
        boolean structural=keys.contains("text_size")||keys.contains("verse")||keys.contains("name")||keys.contains("widget_order")||keys.contains("widget_off");
        if(wallpaperChanged){
            wpPool=null;wallpaper.frame=null;wallpaper.applied=null;wallpaper.cycleIndex=0;
            if(videoChanged){WallSource.clearForce();badClips.clear();wallpaper.videoBroken=false;wallpaper.closeVideo();}
            light=themeLight();paintChrome();wallpaper.update();
            if(videoChanged)pullVideos(true);else dailyWallpaperPull();
        }
        if(keys.contains("ambient"))wallpaper.syncAmbient();
        if(keys.contains("motion")){for(Animator animation:pageAnimations)animation.cancel();content.animate().cancel();}
        if(keys.contains("night_mode"))nightCheck.run();
        if(keys.contains("ss_interval"))wallpaper.scheduleCycle();
        if(keys.contains("ss_minutes"))lastInput=SystemClock.uptimeMillis();
        if(keys.contains("clock_idle_hide")){long idle=SystemClock.uptimeMillis()-lastInput;if(page.equals("home"))applyIdleDeadlines(idle);}
        if(structural){
            if(screenSaver!=null)hideSaver();
            if(overlay!=null){closeOverlay(false);mediaPanel=null;devicePanel=null;if(sceneryShade!=null)sceneryShade.setAlpha(page.equals("settings")?1:0);}
            showPage(page,false);
        }
        if(saverWasActive&&(keys.contains("ss_src")||keys.contains("ss_interval")||keys.contains("ss_clock"))){hideSaver();showSaver();}
        if(!saverClock){
            if(keys.contains("clock_pos"))placeClock();
            if(keys.contains("clock_size"))applyClockSize(clockSize());
            if(keys.contains("clock")||keys.contains("clock_w1")||keys.contains("clock_w2")||keys.contains("clock_holiday"))applyClockVisibility();
        }
        if(screenSaver!=null){
            if(saverClock&&(keys.contains("ss_clock_pos")||keys.contains("ss_clock_size")))moveClock(screenSaver,SAVER_PLACES[saverClockPos()],false,saverClockSize());
            if(keys.contains("ss_w1"))clockWeather1.setVisibility(prefs.getBoolean("ss_w1",true)?View.VISIBLE:View.GONE);
            if(keys.contains("ss_w2"))clockWeather2.setVisibility(prefs.getBoolean("ss_w2",false)?View.VISIBLE:View.GONE);
            if(keys.contains("ss_holiday"))applySaverHolidayVisibility();
            if(keys.contains("ss_vid_sound")&&saverPlayer!=null){float volume=prefs.getBoolean("ss_vid_sound",true)?1f:0f;saverPlayer.setVolume(volume,volume);}
        }
        if(keys.contains("weather_city_auto")&&prefs.getBoolean("weather_city_auto",true))cityAutoSwitched(true);
        if(keys.contains("weather_city_auto")||keys.contains("weather_city_id")||keys.contains("weather2_city")||keys.contains("temp_unit")||keys.contains("clock_w1")||keys.contains("clock_w2")||keys.contains("ss_w1")||keys.contains("ss_w2")){
            refreshClockWeather();if(board!=null)board.refresh();
        }
        scheduleIdleTick();
        refreshLanSettingsPage();
    }
    @SuppressWarnings("unchecked") private void refreshLanSettingsPage(){
        if(!lanSettingsRefreshPending||!page.equals("settings")||overlay!=null)return;
        int index=-1,y=settingsScroll==null?0:settingsScroll.getScrollY();Object tag=content.getTag();View focused=getCurrentFocus();
        if(tag instanceof ArrayList&&focused!=null)index=((ArrayList<View>)tag).indexOf(focused);
        showPage("settings",false);
        if(index>=0)controlsFocus(index);
        if(settingsScroll!=null)settingsScroll.post(()->settingsScroll.scrollTo(0,y));
    }
    /** The TV's LAN address: the network it is actually using (Wi-Fi or Ethernet). Walking the interface
     *  list used to hand out p2p0 / tun0 / a stale wlan0 on a box that is on Ethernet, so the phone scanned a
     *  code for an address nothing could answer. Null when the TV has no address a phone could reach. */
    private String localIp(){
        try{
            ConnectivityManager cm=(ConnectivityManager)getSystemService(CONNECTIVITY_SERVICE);
            Network active=cm==null?null:cm.getActiveNetwork();
            LinkProperties lp=active==null?null:cm.getLinkProperties(active);
            if(lp!=null){
                String other=null;
                for(LinkAddress la:lp.getLinkAddresses()){
                    java.net.InetAddress a=la.getAddress();
                    if(!(a instanceof java.net.Inet4Address)||a.isLoopbackAddress())continue;
                    String ip=a.getHostAddress();
                    if(Net.lanIp(ip))return ip;
                    if(other==null)other=ip;
                }
                if(other!=null)return other;
            }
        }catch(RuntimeException ignored){}
        try{
            for(java.net.NetworkInterface network:Collections.list(java.net.NetworkInterface.getNetworkInterfaces())){
                if(!network.isUp()||network.isLoopback())continue;
                String name=network.getName();
                if(name.startsWith("p2p")||name.startsWith("tun")||name.startsWith("rmnet")||name.startsWith("dummy"))continue;
                for(java.net.InetAddress address:Collections.list(network.getInetAddresses()))
                    if(address instanceof java.net.Inet4Address&&!address.isLoopbackAddress()&&Net.lanIp(address.getHostAddress()))return address.getHostAddress();
            }
        }catch(Exception ignored){}
        return null;
    }

    /* ---------- Screen saver: 脱岗TV's own, no system settings involved ---------- */
    private final Runnable idleTick=new Runnable(){public void run(){
        if(!started)return;
        if(screenSaver!=null||movingApp!=null||!hasWindowFocus()||(overlay!=null&&!page.equals("settings"))){
            scheduleIdleTick();return;
        }
        long idle=SystemClock.uptimeMillis()-lastInput;
        int saverMinutes=prefs.getInt("ss_minutes",0);
        if(saverMinutes>0&&idle>=saverMinutes*60000L){
            showSaver();scheduleIdleTick();return;
        }
        if((page.equals("settings")||page.equals("apps"))&&idle>=PAGE_IDLE_MS){
            if(overlay!=null)closeOverlay(false);
            showPage("home",false);wakeIdleUi();return;
        }
        if(page.equals("home")&&idle>=PAGE_IDLE_MS&&homeGlyphHasFocus()){
            focusPageContent(0);applyIdleDeadlines(idle);scheduleIdleTick();return;
        }
        if(page.equals("home"))applyIdleDeadlines(idle);
        scheduleIdleTick();
    }};

    private void showSaver(){
        final List<WallItem> items=saverPool();
        if(items.isEmpty())return;
        clockIdleHidden=false;clockRow.setVisibility(View.VISIBLE);
        final FrameLayout saver=new FrameLayout(this);saver.setBackgroundColor(0xFF080C14);
        saverFailures=0;
        if(houseWidgets!=null)houseWidgets.setActive(false);
        saver.setFocusable(true);saver.setFocusableInTouchMode(true);saver.setSoundEffectsEnabled(false);
        saver.setOnKeyListener((v,key,event)->{ if(event.getAction()==KeyEvent.ACTION_DOWN){ hideSaver(); } return true; });
        saver.setOnClickListener(v->hideSaver());
        screenSaver=saver;
        root.addView(saver,new FrameLayout.LayoutParams(-1,-1));
        saverClock=saverClockOn();
        if(saverClock)parkClock(saver);
        saver.requestFocus();
        lastInput=SystemClock.uptimeMillis();
        if(wallpaper!=null)wallpaper.closeVideo(); // 屏保放视频要用硬解，背景那条不能只暂停占着解码器；退出屏保再挂回来
        saver.post(()->playSlide(saver,items,0));
    }
    /** 屏保时钟 is the Home clock moved into the saver, so it keeps its own position and size rather than
     *  borrowing the 首页 ones; it does not need the 首页 时钟 switch to be on. */
    private boolean saverClockOn(){return prefs.getBoolean("ss_clock",false);}
    /** 屏保节日行随 ss_holiday 即时显隐；天气行仍按 ss_w1/ss_w2 折叠，所以节日始终紧随其后。 */
    private void applySaverHolidayVisibility(){
        String festival=festivalToday();
        clockHoliday.setVisibility(festival.isEmpty()||!festivalOn(true)?View.GONE:View.VISIBLE);
        clockRow.post(()->fitClockRows());
    }
    private void parkClock(FrameLayout saver){
        String festival=festivalToday();
        clock.setText(clockFormat.format(new Date()));clockDate.setText(today());clockHoliday.setText(festival);
        clock.setVisibility(View.VISIBLE);clockDate.setVisibility(View.VISIBLE);
        applySaverHolidayVisibility();
        // 屏保的天气行用自己的一组开关，和首页那两行互不影响；天气文字由 refreshClockWeather 填好。
        if(clockWeather1!=null)clockWeather1.setVisibility(prefs.getBoolean("ss_w1",true)?View.VISIBLE:View.GONE);
        if(clockWeather2!=null)clockWeather2.setVisibility(prefs.getBoolean("ss_w2",false)?View.VISIBLE:View.GONE);
        moveClock(saver,SAVER_PLACES[saverClockPos()],false,saverClockSize());
        tickClockNow();   // 屏保可以从应用页进入，这时秒针还在 15 秒档
    }
    /** addView refuses a child that still has a parent, so the clock is detached before it changes homes. */
    private void moveClock(ViewGroup parent,String place,boolean lift,int size){
        if(clockRow.getParent()!=null)((ViewGroup)clockRow.getParent()).removeView(clockRow);
        applyClockSize(size);
        parent.addView(clockRow,clockParams(place,lift));
    }
    /** 先摘引用再 release：stop() 打在 prepareAsync 途中会回 -38，而正在销毁的播放器回调不许再推进轮播。 */
    private void releaseSaverPlayer(){
        MediaPlayer old=saverPlayer;saverPlayer=null;
        if(old!=null)old.release();
    }
    private void hideSaver(){
        FrameLayout saver=screenSaver;screenSaver=null;
        saverDecodeToken++;saverDecodingKey=null;saverDecodingItem=null;saverDecodingSaver=null;saverDecodingItems=null;saverFirstChecked=null;
        if(saverReady!=null){saverReady.recycle();saverReady=null;saverReadyKey=null;}
        Bitmap oldPhoto=saverPhotoBitmap;saverPhotoBitmap=null;saverPhotoView=null;saverCaption=null;saverVideoView=null;
        releaseSaverPlayer();
        if(saver!=null){saver.removeAllViews();root.removeView(saver);}
        if(oldPhoto!=null)handler.postDelayed(oldPhoto::recycle,500);
        if(saverClock){
            saverClock=false;moveClock(root,CLOCK_PLACES[clockPos()],true,clockSize());
            applyClockVisibility();
        }
        homeChromeIdleHidden=false;clockIdleHidden=false;clockRow.setVisibility(View.VISIBLE);applyHomeChromeIdle();applyClockVisibility();
        lastInput=SystemClock.uptimeMillis();
        if(content!=null)content.setAlpha(1);
        // The wallpaper stopped drifting while the saver was up; pick the clouds back up now.
        if(wallpaper!=null){wallpaper.syncAmbient();wallpaper.syncFrame();}
        if(started&&houseWidgets!=null)houseWidgets.setActive(board==null||board.onHouse());
    }
    /** 夜间模式（设置 → 外观）：日落—日出把壁纸压暗一层，只动壁纸层，文字照常亮。
     *  时刻表来自 Daylight（免定位免联网），跨过日出/日落那一秒由 nightCheck 自己重新排下一个点。 */
    private View nightVeil;
    private Daylight daylight;
    private final Runnable nightCheck=new Runnable(){public void run(){
        if(!started)return;
        if(daylight==null)daylight=new Daylight(MainActivity.this);
        applyNight();
        long delay=Math.max(30000L,daylight.nextChange(System.currentTimeMillis())+1000L-System.currentTimeMillis());
        handler.removeCallbacks(nightCheck);handler.postDelayed(nightCheck,delay);
    }};
    private void applyNight(){
        boolean dark="auto".equals(prefs.getString("night_mode","off"))&&daylight!=null&&!daylight.isDay(System.currentTimeMillis());
        float target=dark?.38f:0f;
        if(nightVeil!=null&&Math.abs(nightVeil.getAlpha()-target)>.01f){
            if(motion())nightVeil.animate().alpha(target).setDuration(1200).setStartDelay(200).start();else nightVeil.setAlpha(target);
        }
    }
    /** 内置场景资源按目标尺寸取样、解成 RGB_565：全尺寸 ARGB_8888 一张要 9 MB，2048×1152 的资源用不着那么贵。
     *  色带在两米外看不出（手机照片那条管线同款规矩）。 */
    private Bitmap decodeResSampled(int resId,int targetW,int targetH){
        BitmapFactory.Options probe=new BitmapFactory.Options();probe.inJustDecodeBounds=true;
        BitmapFactory.decodeResource(getResources(),resId,probe);
        BitmapFactory.Options options=new BitmapFactory.Options();
        int sample=1;while(probe.outWidth/(sample*2)>=targetW&&probe.outHeight/(sample*2)>=targetH)sample*=2;
        options.inSampleSize=Math.max(1,sample);
        options.inPreferredConfig=Bitmap.Config.RGB_565;
        return BitmapFactory.decodeResource(getResources(),resId,options);
    }
    /** 屏保图片的字幕：库里的照片看是不是「那年今天」，必应缓存图看当天的图说，内置壁纸没有字幕。 */
    private String slideCaption(WallItem item){
        if(item==null||item.file==null)return null;
        File parent=item.file.getParentFile();
        if(parent!=null&&parent.equals(MediaLibrary.dir(this)))return MediaLibrary.thatDayLabel(this,item.file);
        return WallSource.bingCaption(this,item.file.getName());
    }
    /** A corrupt photo or unplayable video must not leave the saver black; try each remaining item once. */
    private void saverFailed(FrameLayout saver,List<WallItem> items,int index){
        saverFailures++;
        if(screenSaver!=saver||saverFailures>=items.size())return;
        handler.postDelayed(()->{if(screenSaver==saver)playSlide(saver,items,index+1);},250);
    }
    /** Each photo stays for the chosen interval (设置 → 外观 → 轮播间隔); videos play once, then hand back. */
    private void playSlide(final FrameLayout saver,final List<WallItem> items,final int index){
        if(screenSaver!=saver)return;
        final WallItem item=items.get(index%items.size());
        if(item.video){
            releaseSaverPlayer();
            if(saverVideoView!=null){saver.removeView(saverVideoView);saverVideoView=null;}
            playVideo(saver,items,index,item);
            return;
        }
        if(saverVideoView!=null){
            releaseSaverPlayer();saver.removeView(saverVideoView);saverVideoView=null;
        }
        String key=item.key();
        if(key.equals(saverReadyKey)&&saverReady!=null){
            Bitmap ready=saverReady;saverReady=null;saverReadyKey=null;
            showSaverPhoto(saver,items,index,item,ready);
            return;
        }
        requestSaverPhoto(saver,items,index,item,true);
    }
    /** Decode the opening image before the saver opens, then decode each following image while its predecessor is shown. */
    private void prepareSaverFirst(){
        List<WallItem> items=saverPool();
        if(items.isEmpty()){if(saverReady!=null){saverReady.recycle();saverReady=null;saverReadyKey=null;}return;}
        WallItem first=items.get(0);String key=first.key();
        if(saverReady!=null&&!key.equals(saverReadyKey)){saverReady.recycle();saverReady=null;saverReadyKey=null;}
        if(key.equals(saverReadyKey)||saverDecodingKey!=null)return;
        if(key.equals(saverFirstChecked))return;
        saverFirstChecked=key;
        if(!first.video)requestSaverPhoto(screenSaver,items,0,first,false);
    }
    private void requestSaverPhoto(final FrameLayout saver,final List<WallItem> items,final int index,final WallItem item,final boolean play){
        String key=item.key();
        if(key.equals(saverDecodingKey)){
            if(play){saverDecodingIndex=index;saverDecodingSaver=saver;saverDecodingItems=items;}
            return;
        }
        final int token=++saverDecodeToken;
        saverDecodingKey=key;saverDecodingItem=item;saverDecodingSaver=saver;saverDecodingItems=items;saverDecodingIndex=play?index:-1;
        saverLoader.execute(()->{
            final Bitmap bitmap=decodeSaverPhoto(item);
            handler.post(()->{
                if(token!=saverDecodeToken){if(bitmap!=null)bitmap.recycle();return;}
                FrameLayout waitingSaver=saverDecodingSaver;List<WallItem> waitingItems=saverDecodingItems;int waitingIndex=saverDecodingIndex;
                saverDecodingKey=null;saverDecodingItem=null;saverDecodingSaver=null;saverDecodingItems=null;saverDecodingIndex=-2;
                if(bitmap==null){
                    if(waitingIndex>=0&&screenSaver==waitingSaver)saverFailed(waitingSaver,waitingItems,waitingIndex);
                    return;
                }
                if(waitingIndex>=0&&screenSaver==waitingSaver){
                    showSaverPhoto(waitingSaver,waitingItems,waitingIndex,item,bitmap);
                }else if(waitingIndex<0&&(screenSaver==null||screenSaver==waitingSaver)){
                    if(saverReady!=null)saverReady.recycle();saverReady=bitmap;saverReadyKey=key;
                }else bitmap.recycle();
            });
        });
    }
    private Bitmap decodeSaverPhoto(WallItem item){
        if(item.resId!=0)return decodeResSampled(item.resId,1920,1080);
        try{
            BitmapFactory.Options probe=new BitmapFactory.Options();probe.inJustDecodeBounds=true;BitmapFactory.decodeFile(item.file.getPath(),probe);
            int sample=1;while(probe.outWidth/(sample*2)>=1920&&probe.outHeight/(sample*2)>=1080)sample*=2;
            BitmapFactory.Options options=new BitmapFactory.Options();options.inSampleSize=Math.max(1,sample);options.inPreferredConfig=Bitmap.Config.RGB_565;
            return BitmapFactory.decodeFile(item.file.getPath(),options);
        }catch(RuntimeException e){return null;}
    }
    private void showSaverPhoto(final FrameLayout saver,final List<WallItem> items,final int index,final WallItem item,final Bitmap bitmap){
        if(screenSaver!=saver)return;
        saverFailures=0;
        final View oldView=saverPhotoView;final Bitmap oldBitmap=saverPhotoBitmap;
        // Draw directly: ImageView bitmap layers came out empty on this TCL firmware.
        View view=new View(this){
            final Paint brush=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
            @Override protected void onDraw(Canvas canvas){
                float scale=Math.max(getWidth()/(float)bitmap.getWidth(),getHeight()/(float)bitmap.getHeight());
                float w=bitmap.getWidth()*scale,h=bitmap.getHeight()*scale;
                canvas.drawBitmap(bitmap,null,new RectF((getWidth()-w)/2f,(getHeight()-h)/2f,(getWidth()+w)/2f,(getHeight()+h)/2f),brush);
            }
        };
        int at=oldView==null?0:saver.indexOfChild(oldView)+1;
        saver.addView(view,at,new FrameLayout.LayoutParams(-1,-1));
        if(saverCaption!=null)saver.removeView(saverCaption);
        saverCaption=text("",12.5f,0xE6FFFFFF,"sans-serif");saverCaption.setSingleLine(true);saverCaption.setEllipsize(android.text.TextUtils.TruncateAt.END);
        saverCaption.setShadowLayer(px(4),0,px(1),0x55000000);
        String captionLine=slideCaption(item);saverCaption.setText(captionLine==null?"":captionLine);
        saverCaption.setVisibility(captionLine==null||captionLine.isEmpty()?View.GONE:View.VISIBLE);
        saver.addView(saverCaption,pos(600,22,48,502));
        if(saverClock)parkClock(saver);
        saverPhotoView=view;saverPhotoBitmap=bitmap;
        if(oldView!=null){
            if(motion()){
                view.setAlpha(0);view.animate().alpha(1).setDuration(420).setInterpolator(ease).withEndAction(()->{
                    saver.removeView(oldView);
                    if(oldBitmap!=null&&!oldBitmap.isRecycled())oldBitmap.recycle();
                }).start();
            }else{saver.removeView(oldView);if(oldBitmap!=null)oldBitmap.recycle();}
        }
        WallItem next=items.get((index+1)%items.size());
        if(!next.video)requestSaverPhoto(saver,items,index+1,next,false);
        handler.postDelayed(()->{if(screenSaver==saver)playSlide(saver,items,index+1);},slideSeconds()*1000L);
    }
    private void clearSaverPhoto(){
        View old=saverPhotoView;Bitmap bitmap=saverPhotoBitmap;saverPhotoView=null;saverPhotoBitmap=null;
        if(old!=null&&old.getParent()==screenSaver)((ViewGroup)old.getParent()).removeView(old);
        if(saverCaption!=null&&saverCaption.getParent()==screenSaver)((ViewGroup)saverCaption.getParent()).removeView(saverCaption);
        saverCaption=null;if(bitmap!=null)handler.postDelayed(bitmap::recycle,500);
    }
    /** Videos render on their own surface — the same path the scene wallpapers use. A TextureView stayed black
     *  on this TCL firmware (as did an ImageView over the scene), so the saver draws video into a SurfaceView. */
    private void playVideo(final FrameLayout saver,final List<WallItem> items,final int index,final WallItem item){
        final SurfaceView view=new SurfaceView(this);
        // The saver is the only thing on screen, so the video surface goes above the window: the wallpaper's own
        // surfaces can no longer show through it. It stays opaque too — with an alpha channel the decoder's frames
        // composited as invisible on this firmware, which left the saver looking like a plain wallpaper.
        view.setZOrderOnTop(true);
        view.getHolder().setFormat(PixelFormat.OPAQUE);
        saverVideoView=view;
        saver.addView(view,new FrameLayout.LayoutParams(-1,-1));
        view.getHolder().addCallback(new SurfaceHolder.Callback(){
            @Override public void surfaceCreated(SurfaceHolder holder){
                try{
                    releaseSaverPlayer(); // 表面重建时别把上一个解码器漏在那儿占着硬解
                    saverPlayer=new MediaPlayer();
                    saverPlayer.setAudioStreamType(AudioManager.STREAM_MUSIC);
                    saverPlayer.setDataSource(item.file.getPath());
                    saverPlayer.setDisplay(holder);
                    // 设置 → 屏保 → 视频声音：静音时不打扰客厅；桌面那条背景视频一直是无声的。
                    if(!prefs.getBoolean("ss_vid_sound",true))saverPlayer.setVolume(0,0);
                    saverPlayer.setOnPreparedListener(player->{
                        if(saverPlayer!=player)return;
                        try{player.start();saverFailures=0;clearSaverPhoto();WallItem next=items.get((index+1)%items.size());if(!next.video)requestSaverPhoto(saver,items,index+1,next,false);}catch(IllegalStateException e){saverFailed(saver,items,index);}
                    });
                    saverPlayer.setOnErrorListener((player,what,extra)->{
                        if(saverPlayer!=player)return true;
                        android.util.Log.w("GrlcVid","error what="+what+" extra="+extra);
                        saverFailed(saver,items,index);
                        return true;
                    });
                    saverPlayer.setOnCompletionListener(player->{
                        if(saverPlayer!=player)return;
                        saverFailures=0;
                        if(screenSaver==saver)playSlide(saver,items,index+1);
                    });
                    saverPlayer.prepareAsync();
                }catch(Exception e){
                    android.util.Log.w("GrlcVid","start failed",e);
                    saverFailed(saver,items,index);
                }
            }
            @Override public void surfaceChanged(SurfaceHolder holder,int format,int w,int h){}
            @Override public void surfaceDestroyed(SurfaceHolder holder){releaseSaverPlayer();}
        });
    }


    /* ---------- Settings ---------- */
    private ImageView previewImage;private TextView previewTitle,previewBody;
    private TextView settingsTitle;private View settingsFrame;private int nameRow;
    private void preview(int thumb,String title,String body){
        if(previewImage==null)return;
        if(thumb!=0){previewImage.setImageResource(thumb);previewImage.setAlpha(1f);}else previewImage.setImageDrawable(null);
        previewTitle.setText(title);previewBody.setText(body);
    }
    private void settings(boolean focus) {
        TextView title=text("设置",42,ink(0xFF),"sans-serif-medium"); title.setLetterSpacing(-.035f); shadow(title,10);
        settingsTitle=title;content.addView(title,pos(450,52,48,84));
        // The list scrolls itself (reveal): the stock ScrollView stops a focused row flush with its edge, where the
        // row's lift and shadow were cut off. Rows scroll away under a soft edge, not over the title.
        ScrollView sv=new ScrollView(this){@Override protected int computeScrollDeltaToGetChildRectOnScreen(Rect rect){return 0;}};
        sv.setVerticalScrollBarEnabled(false); sv.setClipToPadding(false); sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        sv.setVerticalFadingEdgeEnabled(true); sv.setFadingEdgeLength(px(40));
        // No padding on the ScrollView itself: Android fades only the area inside a view's padding, which left the
        // shadow outside it unfaded, as a visible rectangle. The room for the focus lift is the list's padding.
        LinearLayout list=new LinearLayout(this); list.setOrientation(LinearLayout.VERTICAL); list.setPadding(px(22),px(12),px(22),px(48)); list.setClipChildren(false); list.setClipToPadding(false);
        sv.addView(list);settingsScroll=sv;
        FrameLayout frame=new FrameLayout(this); frame.setTag("scroll-frame"); frame.addView(sv,new FrameLayout.LayoutParams(-1,-1)); settingsFrame=frame;content.addView(frame,pos(520,400,26,138));
        // live preview on the right
        FrameLayout card=new FrameLayout(this);card.setBackground(shape(glass(),22));card.setClipToOutline(true);
        previewImage=new ImageView(this);previewImage.setScaleType(ImageView.ScaleType.CENTER_CROP);card.addView(previewImage,pos(352,172,0,0));
        previewTitle=text("",19,ink(0xFF),"sans-serif-medium");card.addView(previewTitle,pos(320,28,18,182));
        previewBody=text("",18,ink(0xE6),"sans-serif");previewBody.setLineSpacing(px(3),1);card.addView(previewBody,pos(316,108,18,216));
        content.addView(card,pos(352,330,560,150));
        int wp=wallpaperStyle();
        ArrayList<View> controls=new ArrayList<>();
        caption(list,"外观",true);
        wallpaperRow=controls.size();
        controls.add(option(list,"壁纸",this::wallpaperSummary,null,this::wallpaperMenu,
            ()->preview(wallExt().isEmpty()&&!photoWallpaper()?PHOTOS[wallpaperStyle()]:0,wallpaperSummary(),
                "内置壁纸、我的壁纸、网络壁纸、网络视频和壁纸轮播时间设置。")));
        saverRow=controls.size();
        controls.add(option(list,"屏保",this::saverSummary,null,this::saverMenu,
            ()->preview(wallExt().isEmpty()&&!photoWallpaper()?PHOTOS[wallpaperStyle()]:0,"屏保","一段时间无操作后全屏轮播。可同步桌面壁纸，也可选内置壁纸、我的壁纸、网络壁纸或网络视频；屏保时钟的天气与节日单独控制，自由组合。")));
        controls.add(option(list,"大字号",()->TEXT_SIZES[prefs.getInt("text_size",0)],null,()->{
                SettingSchema.edit(prefs).putInt("text_size",(prefs.getInt("text_size",0)+1)%TEXT_SIZES.length).apply();showPage("settings",false);},
            ()->preview(0,"大字号","设置行和菜单里的文字放大一档，隔着客厅也看得清。首页时钟的大小在首页时钟里单独调。")));
        controls.add(option(list,"夜间模式",()->"auto".equals(prefs.getString("night_mode","off"))?"日落—日出":"关闭",null,()->{
                boolean on="auto".equals(prefs.getString("night_mode","off"));
                SettingSchema.edit(prefs).putString("night_mode",on?"off":"auto").apply();nightCheck.run();},
            ()->preview(0,"夜间模式","日落之后把壁纸压暗一层，日出自动恢复。只调暗壁纸，文字照常；不动系统亮度。")));
        controls.add(option(list,"诗歌",null,"verse",()->{},()->preview(0,"诗歌","在首页最下面应用选中时，显示诗歌。")));
        nameRow=controls.size();
        controls.add(option(list,"贵姓芳名",()->{String n=prefs.getString("name","").trim();return n.isEmpty()?"添加":n;},null,this::nameEditor,
            ()->preview(0,"贵姓芳名","本地显示你设置的问候名。")));
        caption(list,"动态与声音",false);
        controls.add(option(list,"流畅动画",null,"motion",()->{},()->preview(0,"流畅动画","有弹性的焦点、景深，以及飞入电视的 3D 动画。关闭后画面更安静、更简单。")));
        controls.add(option(list,"动态壁纸",null,"ambient",()->wallpaper.syncAmbient(),()->preview(wallExt().isEmpty()&&!photoWallpaper()?PHOTOS[wallpaperStyle()]:0,"动态壁纸","背景画面会极缓慢地漂移，几乎察觉不到。打开应用时自动暂停。")));
        controls.add(option(list,"导航音效",null,"sound",()->{},()->preview(0,"导航音效","移动和打开应用时轻柔的反馈声。")));
        caption(list,"首页",false);
        widgetsRow=controls.size();
        controls.add(option(list,"首页小组件",this::widgetSummary,null,this::widgetEditor,
            ()->preview(0,"首页小组件","选择首页在应用上方显示的内容 — "+(house?"智能家居、":"")+"历史应用、天气、"+(InputsWidget.count>0?"输入源、":"")+"正在播放和控制中心 — 以及它们的顺序。按左右键翻页。")));
        homeClockRow=controls.size();
        controls.add(option(list,"首页时钟",this::homeClockSummary,null,this::homeClockMenu,
            ()->preview(0,"首页时钟","首页时间、日期、位置、大小、时钟天气和节日。第一城市同时用于首页天气卡片。")));
        temperatureRow=controls.size();
        controls.add(option(list,"温度单位",()->new String[]{"自动","摄氏度","华氏度"}[unitIndex()],null,this::temperatureMenu,
            ()->preview(0,"温度单位","以摄氏度或华氏度显示天气。自动跟随电视所在地区。")));
        if(house)controls.add(option(list,"场景应用",()->"选择",null,this::sceneApps,()->preview(0,"场景应用","场景结束后打开一个应用 — 例如“影院”在灯光变暗时启动 Netflix。")));
        controls.add(option(list,"主屏幕",()->grlcIsHome()?"脱岗TV":"电视默认",null,this::homeScreen,
            ()->preview(0,"主屏幕",grlcIsHome()?"按主页键会打开 脱岗TV。也可以选择返回电视自带的主屏幕。":"按主页键会打开电视自带的主屏幕。")));
        caption(list,"系统",false);
        controls.add(option(list,"开机自启",null,"boot_start",()->{},
            ()->preview(0,"开机自启","电视开机后自动打开 脱岗TV。默认关闭，只影响本应用，不改系统设置。")));
        controlRow=controls.size();
        controls.add(option(list,"手机与局域网",this::controlSummary,null,this::controlScreen,
            ()->preview(0,"手机与局域网","用手机或电脑控制电视、接收文件和 DLNA 投屏。原有设置不受影响。")));
        controls.add(option(list,"节日预览",()->"未来三个月",null,this::holidayPreview,
            ()->preview(0,"节日预览","节假日预告，如有错误请贡献你的纠错。")));
        controls.add(option(list,"设备设置",()->"",null,()->openSettings("root"),()->preview(0,"设备设置","网络、画面、声音与账户。")));
        controls.add(option(list,"支持作者",()->"",null,this::supportScreen,()->preview(0,"支持作者","感谢您的喜欢，希望得到您经济上的赞助。")));
        controls.add(option(list,"关于脱岗",()->"",null,this::aboutScreen,()->preview(0,"关于脱岗","版本："+version()+"\n作者：贡如拉姆\n恰拉脱岗雪山下的古如拉措")));
        content.setTag(controls);
        preview(PHOTOS[wp],WALLPAPERS[wp],"三款壁纸：滇池王家堆湿地、银河、沙溪。");
        if (focus) root.post(()->controls.get(0).requestFocus());
    }
    private String controlSummary(){
        int on=0;if(LanPreferences.background(this))on++;if(LanPreferences.control(this))on++;if(SafStore.status(this).optBoolean("writeEnabled"))on++;if(LanPreferences.dlna(this))on++;if(TvAccessibilityService.available())on++;if(ScreenMirrorService.running())on++;
        return on==0?"未开启":on+" 项开启";
    }
    private void controlScreen(){
        JSONObject tree=SafStore.status(this);
        boolean write=tree.optBoolean("writeEnabled");
        String folder=tree.optBoolean("authorized")?tree.optString("label"):"未选择";
        String ip=Net.localIp(this);
        String host=ip==null?null:ip.replaceFirst(":\\d+$","");
        String address=host==null?"没有找到局域网地址":"http://"+host+":8089";
        String hostPort=host==null?"不可用":host+":8089";
        String accessibility=TvAccessibilityService.available()?"已授权":(TvAccessibilityService.settingsAvailable(this)?"未授权":"未找到授权入口");
        String mirror=ScreenMirrorService.running()?"已开启":(ScreenMirrorService.supported(this)?"关闭":"固件不支持");
        String[] items={
            "后台保持 · "+(LanPreferences.background(this)?"打开":"关闭"),
            "手机电脑控制 · "+(LanPreferences.control(this)?"打开":"关闭"),
            "接收文件 · "+(write?"打开":"关闭"),
            "接收目录 · "+folder,
            "DLNA 媒体接收 · "+(LanPreferences.dlna(this)?"打开":"关闭"),
            "全电视控制 · "+accessibility,
            "同屏触控 · "+mirror,
            "访问地址 · "+hostPort};
        menu("手机与局域网",items,-1,index->{
            if(index==0){boolean enabled=!LanPreferences.background(this);LanPreferences.set(this,LanPreferences.BACKGROUND,enabled);if(enabled)LanService.start(this);}
            else if(index==1)LanPreferences.set(this,LanPreferences.CONTROL,!LanPreferences.control(this));
            else if(index==2){if(write)LanPreferences.set(this,LanPreferences.FILE_WRITE,false);else if(tree.optBoolean("authorized")&&tree.optBoolean("writable"))LanPreferences.set(this,LanPreferences.FILE_WRITE,true);else{SafStore.choose(this);return;}}
            else if(index==3){SafStore.choose(this);return;}
            else if(index==4){LanPreferences.set(this,LanPreferences.DLNA,!LanPreferences.dlna(this));LanService.sync(this);}
            else if(index==5){try{openAccessibilitySettings();}catch(Exception ignored){}return;}
            else if(index==6){startScreenMirror();return;}
            else{notice("访问地址",address+"\n手机或电脑浏览器打开此地址，选择「控制」。\n仅同一局域网可用，不需要账号。");return;}
            controlScreen();
        });
        if(overlay!=null)overlay.setTag("grlc.control");
        overlayCancel=()->{if(page.equals("settings")&&controlRow>=0)controlsFocus(controlRow);};
    }
    private JSONObject openAccessibilitySettings(){
        try{
            Intent accessibility=new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            if(accessibility.resolveActivity(getPackageManager())!=null){
                try{startActivity(accessibility);return new JSONObject().put("ok",true);}
                catch(RuntimeException ignored){}
            }
            String message="未找到系统无障碍设置页。已打开电视设置，请查找“无障碍”或“辅助功能”；如果仍然没有，这台固件无法启用全电视控制。";
            Intent settings=new Intent(Settings.ACTION_SETTINGS);
            if(settings.resolveActivity(getPackageManager())==null){
                for(String pkg:new String[]{"com.android.settings","com.tcl.settings","com.tcl.cyberui"}){
                    Intent launch=getPackageManager().getLaunchIntentForPackage(pkg);
                    if(launch!=null){settings=launch;break;}
                }
            }
            try{
                if(settings.resolveActivity(getPackageManager())!=null){
                    startActivity(settings);
                    notice("全电视控制",message);
                    return new JSONObject().put("ok",true).put("message",message);
                }
            }catch(RuntimeException ignored){}
            notice("全电视控制",message);
            return ControlBus.error(message);
        }catch(Exception ignored){return ControlBus.error("无法打开电视设置，请手动查找无障碍或辅助功能。");}
    }
    private void caption(LinearLayout list,String label,boolean first){
        TextView c=text(label,13,ink(0x99),"sans-serif-medium");c.setPadding(px(10),0,0,0);
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,px(20));lp.topMargin=px(first?0:12);lp.bottomMargin=px(6);list.addView(c,lp);
    }
    private ScrollView settingsScroll;private int widgetsRow,homeClockRow,temperatureRow,wallpaperRow,saverRow,controlRow;
    /** Scrolls the settings list so the focused row, with room for its lift and shadow (and its group's caption
     *  above the first row of a group), clears the faded edges. */
    private void reveal(View row){
        ScrollView sv=settingsScroll;if(sv==null||row.getParent()==null||row.getParent().getParent()!=sv)return;
        ViewGroup list=(ViewGroup)row.getParent();int i=list.indexOfChild(row),top=row.getTop(),bottom=row.getBottom();
        if(i>0&&!list.getChildAt(i-1).isFocusable())top=list.getChildAt(i-1).getTop();
        if(i<=1)top=0;
        int margin=px(54),h=sv.getHeight(),y=sv.getScrollY(),max=Math.max(0,list.getHeight()-h),target=y;
        if(top-margin<y)target=top-margin;else if(bottom+margin>y+h)target=bottom+margin-h;
        target=Math.max(0,Math.min(max,target));
        if(target!=y)sv.scrollTo(0,target);
    }
    private String widgetSummary(){boolean inputs=!InputsWidget.list(this).isEmpty();int n=0;for(String id:WidgetBoard.IDS)if(WidgetBoard.on(prefs,id)&&(house||!id.equals("house"))&&(inputs||!id.equals("inputs")))n++;return n==0?"关闭":n+" 个开启";}
    private int unitIndex(){String u=prefs.getString("temp_unit","auto");return u.equals("c")?1:u.equals("f")?2:0;}
    private String homeClockSummary(){return prefs.getBoolean("clock",true)?"打开":"关闭";}
    private void homeClockMenu(){
        String[] items={
            "首页时钟 · "+homeClockSummary(),
            "时钟位置 · "+CLOCK_PLACES[clockPos()],
            "时钟大小 · "+CLOCK_SIZES[clockSize()],
            "第一城市 · 手动 · "+Cities.manualLabel(this,prefs),
            "第一城市 · 自动定位 · "+(Cities.autoLocated(prefs)?"打开":"关闭"),
            "时钟天气 · 第一城市 · "+(prefs.getBoolean("clock_w1",true)?"打开":"关闭"),
            "时钟天气 · 第二城市 · "+(prefs.getBoolean("clock_w2",false)?"打开":"关闭"),
            "时钟节日 · "+(prefs.getBoolean("clock_holiday",true)?"打开":"关闭"),
            "第二城市 · 手动 · "+labelClockWeather2(),
            "空闲隐藏时钟 · "+(prefs.getBoolean("clock_idle_hide",true)?"打开":"关闭")};
        menu("首页时钟",items,-1,index->{
            if(index==0){
                SettingSchema.edit(prefs).putBoolean("clock",!prefs.getBoolean("clock",true)).apply();
                applyClockVisibility();homeClockMenu();
            }else if(index==1){backToMenu(this::homeClockMenu);clockPlaceMenu();}
            else if(index==2){backToMenu(this::homeClockMenu);clockSizeMenu();}
            else if(index==3){pickSecondCity=false;backToMenu(this::homeClockMenu);cityPicker();}
            else if(index==4){
                boolean on=Cities.autoLocated(prefs);
                SettingSchema.edit(prefs).putBoolean("weather_city_auto",!on).apply();cityAutoSwitched(!on);homeClockMenu();
            }else if(index==5){
                SettingSchema.edit(prefs).putBoolean("clock_w1",!prefs.getBoolean("clock_w1",true)).apply();refreshClockWeather();homeClockMenu();
            }else if(index==6){
                SettingSchema.edit(prefs).putBoolean("clock_w2",!prefs.getBoolean("clock_w2",false)).apply();refreshClockWeather();homeClockMenu();
            }else if(index==7){
                SettingSchema.edit(prefs).putBoolean("clock_holiday",!prefs.getBoolean("clock_holiday",true)).apply();
                applyClockVisibility();homeClockMenu();
            }else if(index==8){pickSecondCity=true;backToMenu(this::homeClockMenu);cityPicker();}
            else{SettingSchema.edit(prefs).putBoolean("clock_idle_hide",!prefs.getBoolean("clock_idle_hide",true)).apply();homeClockMenu();}
        });
        overlayCancel=()->{if(page.equals("settings")){showPage("settings",false);controlsFocus(homeClockRow);}};
    }
    private void temperatureMenu(){
        menu("温度单位",new String[]{"自动","摄氏度","华氏度"},unitIndex(),choice->{
            SettingSchema.edit(prefs).putString("temp_unit",new String[]{"auto","c","f"}[choice]).apply();refreshClockWeather();showPage("settings",false);controlsFocus(temperatureRow);});
    }
    /** 设置 → 首页 → 首页时钟 → 时钟位置: the clock moves on Home as soon as a place is chosen. */
    private void clockPlaceMenu(){
        backToMenu(this::homeClockMenu);
        menu("时钟位置",CLOCK_PLACES,clockPos(),choice->{
            SettingSchema.edit(prefs).putInt("clock_pos",choice).apply();placeClock();finishToParent();});
    }
    /** 设置 → 首页 → 首页时钟 → 时钟大小: the row re-sizes the clock on Home straight away. */
    private void clockSizeMenu(){
        backToMenu(this::homeClockMenu);
        menu("时钟大小",CLOCK_SIZES,clockSize(),choice->{
            SettingSchema.edit(prefs).putInt("clock_size",choice).apply();applyClockSize(clockSize());finishToParent();});
    }
    /** Settings → 城市: search every China Weather Network channel and the major cities of the world. */
    private void cityPicker(){
        final Cities.City current=pickSecondCity?clockW2City():Cities.selected(this,prefs);
        FrameLayout o=openOverlay(0xE6000000);
        final FrameLayout panel=panel(26);panel.setClipChildren(true);panel.setClipToPadding(true);
        final FrameLayout.LayoutParams lp=new FrameLayout.LayoutParams(px(820),px(520));lp.gravity=Gravity.TOP|Gravity.CENTER_HORIZONTAL;lp.topMargin=px(12);o.addView(panel,lp);
        final TextView pickerTitle=text(pickSecondCity?"选择第二城市":"选择天气城市",26,Color.WHITE,"sans-serif-medium");
        panel.addView(pickerTitle,pos(420,34,30,20));
        final TextView pickerNote=text("当前："+(current==null?"未选择":current.name)+"  ·  中国天气网 3221 个市/区/县  ·  世界 126 个主要城市",12.5f,0x99FFFFFF,"sans-serif");
        panel.addView(pickerNote,pos(700,18,31,56));
        final Runnable[] compact=new Runnable[1],full=new Runnable[1];

        EditText field=new EditText(this);field.setSingleLine(true);field.setText("");field.setSelection(0);
        field.setHint("搜索城市、拼音或首字母，例如：杭州 / hangzhou / hz");field.setHintTextColor(0x66FFFFFF);
        field.setTextColor(Color.WHITE);field.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,px(16));
        field.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(30)});
        field.setPadding(px(16),0,px(16),0);
        field.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH|android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        field.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
        Runnable ring=()->{GradientDrawable bg=shape(0x1FFFFFFF,12);if(field.hasFocus())bg.setStroke(px(1.5f),Color.WHITE);field.setBackground(bg);};ring.run();
        field.setOnFocusChangeListener((v,f)->{ring.run();if(f)navigationSound(0);});
        field.setOnClickListener(v->{field.requestFocus();compact[0].run();showKeyboard(field);});
        panel.addView(field,pos(740,44,30,82));

        final int[] mode={0};
        String[] labels={"全部","国内","世界"};int[] modes={0,1,2};
        LinearLayout chips=new LinearLayout(this);chips.setOrientation(LinearLayout.HORIZONTAL);chips.setClipChildren(false);panel.addView(chips,pos(740,30,30,138));
        final ArrayList<TextView> chipViews=new ArrayList<>();
        for(int i=0;i<labels.length;i++){
            final int index=i;TextView chip=text(labels[i],13,0xD9FFFFFF,"sans-serif-medium");
            chip.setGravity(Gravity.CENTER);chip.setFocusable(true);chip.setFocusableInTouchMode(true);chip.setSoundEffectsEnabled(false);chip.setContentDescription(labels[i]);
            LinearLayout.LayoutParams cp=new LinearLayout.LayoutParams(px(86),px(30));if(i>0)cp.leftMargin=px(8);chips.addView(chip,cp);chipViews.add(chip);
            chip.setOnClickListener(v->{mode[0]=modes[index];sound();}); // refresh is bound below
            chip.setOnFocusChangeListener((v,f)->{if(f){navigationSound(index);hideKeyboard(field);full[0].run();}paintChips(chipViews,mode[0]);});
        }

        // The list scrolls with focus: the old picker overrode computeScrollDeltaToGetChildRectOnScreen to 0, so
        // rows below the fold could take focus but never scroll into view. That also made browsing by remote look
        // broken. The result list still never draws over the title or the search field (clipping stays on).
        FocusScrollView sv=new FocusScrollView();
        sv.setClipChildren(true);sv.setClipToPadding(true);
        sv.setVerticalScrollBarEnabled(false);sv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        sv.setVerticalFadingEdgeEnabled(true);sv.setFadingEdgeLength(px(20));
        LinearLayout list=new LinearLayout(this);list.setOrientation(LinearLayout.VERTICAL);list.setClipChildren(false);list.setClipToPadding(false);list.setPadding(px(4),px(4),px(4),px(16));
        sv.addView(list);panel.addView(sv,pos(740,320,30,178));
        final TextView hint=text("不输入也能选：方向键选「省份」→「城市」，按 OK 确认。要打字请按上键到搜索框，再按 OK 弹出键盘。",11.5f,0x80FFFFFF,"sans-serif");panel.addView(hint,pos(740,18,31,498));
        compact[0]=()->layoutPicker(panel,pickerTitle,pickerNote,field,chips,sv,hint,true);
        full[0]=()->layoutPicker(panel,pickerTitle,pickerNote,field,chips,sv,hint,false);

        // Which province is open, or null for the province list. Typing always searches everywhere and clears it.
        final String[] province={null};
        final Runnable[] refresh=new Runnable[1];
        refresh[0]=()->{
            String query=field.getText().toString().trim();
            if(!query.isEmpty())province[0]=null;
            list.removeAllViews();
            if(query.isEmpty()&&province[0]==null&&mode[0]!=2){
                // Provinces first: the picker opens on 北京 and the remote can walk 省份 → 城市 straight away.
                pickerSection(list,"按省份选择 · 不输入也能选");
                LinkedHashMap<String,Integer> counts=Cities.provinceCounts(MainActivity.this);
                for(java.util.Map.Entry<String,Integer> entry:counts.entrySet()){
                    final String name=entry.getKey();
                    pickerProvince(list,name,entry.getValue(),()->{
                        province[0]=name;refresh[0].run();sv.scrollTo(0,0);
                        // Focus at once so the EditText does not grab focus (and the IME) when the clicked row goes.
                        focusRow(list,2);focusRowLater(list,2);
                    });
                }
                ArrayList<Cities.City> hot=Cities.search(MainActivity.this,"",mode[0]);
                if(!hot.isEmpty()){
                    pickerSection(list,"热门城市");
                    for(int i=0;i<hot.size();i++)pickerCity(list,field,full[0],hot.get(i));
                }
                paintChips(chipViews,mode[0]);
                return;
            }
            if(query.isEmpty()&&province[0]!=null){
                pickerBack(list,()->{
                    String back=province[0];province[0]=null;refresh[0].run();sv.scrollTo(0,0);
                    focusProvince(list,back);list.postDelayed(()->focusProvince(list,back),40);
                });
                ArrayList<Cities.City> cities=Cities.inProvince(MainActivity.this,province[0]);
                pickerSection(list,province[0]+" · 共 "+cities.size()+" 个市/区/县");
                for(int i=0;i<cities.size();i++)pickerCity(list,field,full[0],cities.get(i));
                paintChips(chipViews,mode[0]);
                return;
            }
            ArrayList<Cities.City> result;
            if(query.isEmpty()&&mode[0]==2){
                result=Cities.world(MainActivity.this);
                pickerSection(list,"世界城市 · 共 "+result.size()+" 个");
            }else{
                result=Cities.search(MainActivity.this,query,mode[0]);
                if(query.isEmpty())pickerSection(list,result.isEmpty()?"城市":"热门城市");
            }
            if(result.isEmpty()){
                TextView empty=text("没有找到这座城市。试试省份名或拼音首字母。",13,0x99FFFFFF,"sans-serif");empty.setPadding(px(10),px(12),0,0);list.addView(empty);
            }
            int limit=query.isEmpty()?result.size():Math.min(80,result.size());
            for(int idx=0;idx<limit;idx++)pickerCity(list,field,full[0],result.get(idx));
            if(result.size()>limit){
                TextView more=text("还有 "+(result.size()-limit)+" 个结果，请输入更多文字缩小范围。",12,0x80FFFFFF,"sans-serif");
                more.setPadding(px(10),px(10),0,0);list.addView(more);
            }
            paintChips(chipViews,mode[0]);
        };
        field.addTextChangedListener(new android.text.TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){}
            public void afterTextChanged(android.text.Editable s){refresh[0].run();sv.scrollTo(0,0);}
        });
        field.setOnKeyListener((v,key,e)->{
            if(e.getAction()==KeyEvent.ACTION_DOWN&&key==KeyEvent.KEYCODE_DPAD_DOWN){
                hideKeyboard(field);full[0].run();focusRowLater(list,0);return true;
            }
            if(e.getAction()==KeyEvent.ACTION_DOWN&&key==KeyEvent.KEYCODE_DPAD_UP){hideKeyboard(field);full[0].run();chipViews.get(0).requestFocus();return true;}
            // OK is left to the EditText itself: it asks for the IME, and intercepting it here stopped the keyboard
            // from ever opening on this TV.
            if(e.getAction()==KeyEvent.ACTION_UP&&key==KeyEvent.KEYCODE_BACK&&keyboardVisible()){hideKeyboard(field);full[0].run();return true;}
            return false;
        });
        for(int i=0;i<chipViews.size();i++){
            final int index=i;chipViews.get(i).setOnClickListener(v->{
                mode[0]=modes[index];province[0]=null;sound();refresh[0].run();paintChips(chipViews,mode[0]);
            });
            chipViews.get(i).setOnKeyListener((v,key,e)->{
                if(e.getAction()==KeyEvent.ACTION_DOWN&&key==KeyEvent.KEYCODE_DPAD_UP){field.requestFocus();return true;}
                if(e.getAction()==KeyEvent.ACTION_DOWN&&key==KeyEvent.KEYCODE_DPAD_DOWN){focusRowLater(list,0);return true;}
                return false;
            });
        }
        refresh[0].run();
        // Browse first, type later: the picker opens with the first city row focused and the keyboard closed, so the
        // remote alone can walk 热门城市 → 省份 → 城市. Pressing Up (or OK) on the search field still opens the IME.
        root.post(()->{full[0].run();focusRowLater(list,0);});
    }
    /** A small heading inside the picker list. */
    private void pickerSection(LinearLayout list,String label){
        TextView head=text(label,12,0x99FFFFFF,"sans-serif-medium");
        head.setPadding(px(10),0,0,0);
        LinearLayout.LayoutParams hp=new LinearLayout.LayoutParams(-1,px(22));
        hp.topMargin=px(6);hp.bottomMargin=px(2);
        list.addView(head,hp);
    }
    /** One city row: name, its province/city path, and the data source. OK picks it as the weather city. */
    private void pickerCity(LinearLayout list,EditText field,Runnable full,Cities.City city){
        final FrameLayout row=new FrameLayout(this);row.setFocusable(true);row.setFocusableInTouchMode(true);row.setSoundEffectsEnabled(false);
        row.setContentDescription(city.name+"，"+city.subtitle());
        TextView name=text(city.name,15,Color.WHITE,"sans-serif-medium");row.addView(name,pos(180,20,14,11));
        TextView sub=text(city.subtitle(),12,0x99FFFFFF,"sans-serif");sub.setSingleLine(true);sub.setEllipsize(android.text.TextUtils.TruncateAt.END);row.addView(sub,pos(330,18,202,12));
        TextView source=text(city.source(),10.5f,0x80FFFFFF,"sans-serif");source.setGravity(Gravity.RIGHT);row.addView(source,pos(160,18,548,12));
        Runnable paint=()->{
            boolean f=row.hasFocus();
            row.setBackground(shape(f?0xF7FFFFFF:0x0FFFFFFF,12));
            name.setTextColor(f?0xFF111827:Color.WHITE);
            sub.setTextColor(f?0xFF5B6472:0x99FFFFFF);
            source.setTextColor(f?0xFF7A8494:0x80FFFFFF);
        };
        paint.run();
        row.setOnFocusChangeListener((v,f)->{
            paint.run();row.animate().cancel();
            if(motion())row.animate().scaleX(f?1.015f:1).scaleY(f?1.015f:1).setDuration(220).setInterpolator(ease).start();
            if(f){hideKeyboard(field);if(full!=null)full.run();}
        });
        row.setOnClickListener(v->{
            sound();
            if(pickSecondCity){SettingSchema.edit(prefs).putString("weather2_city", city.id).putBoolean("clock_w2", true).apply();pickSecondCity=false;refreshClockWeather();}
            else{Cities.save(prefs,city);refreshClockWeather();}
            finishToParent();
            Toast.makeText(MainActivity.this,"天气城市："+city.name,Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams rp=new LinearLayout.LayoutParams(-1,px(42));rp.bottomMargin=px(4);list.addView(row,rp);
    }
    /** One province row: opens that province's city list, no typing needed. */
    private void pickerProvince(LinearLayout list,String name,int count,Runnable open){
        final FrameLayout row=new FrameLayout(this);row.setFocusable(true);row.setFocusableInTouchMode(true);row.setSoundEffectsEnabled(false);
        row.setTag("province:"+name);
        row.setContentDescription(name+"，共 "+count+" 个市/区/县");
        TextView title=text(name,15,Color.WHITE,"sans-serif-medium");row.addView(title,pos(260,20,14,11));
        TextView sub=text("共 "+count+" 个市/区/县",12,0x99FFFFFF,"sans-serif");sub.setSingleLine(true);sub.setEllipsize(android.text.TextUtils.TruncateAt.END);row.addView(sub,pos(320,18,202,12));
        TextView more=text("选择 ›",11,0x80FFFFFF,"sans-serif");more.setGravity(Gravity.RIGHT);row.addView(more,pos(160,18,548,12));
        Runnable paint=()->{
            boolean f=row.hasFocus();
            row.setBackground(shape(f?0xF7FFFFFF:0x0FFFFFFF,12));
            title.setTextColor(f?0xFF111827:Color.WHITE);
            sub.setTextColor(f?0xFF5B6472:0x99FFFFFF);
            more.setTextColor(f?0xFF7A8494:0x80FFFFFF);
        };
        paint.run();
        row.setOnFocusChangeListener((v,f)->{
            paint.run();row.animate().cancel();
            if(motion())row.animate().scaleX(f?1.015f:1).scaleY(f?1.015f:1).setDuration(220).setInterpolator(ease).start();
        });
        row.setOnClickListener(v->{sound();open.run();});
        LinearLayout.LayoutParams rp=new LinearLayout.LayoutParams(-1,px(42));rp.bottomMargin=px(4);list.addView(row,rp);
    }
    /** The first row inside a province: returns to the province list. */
    private void pickerBack(LinearLayout list,Runnable back){
        final FrameLayout row=new FrameLayout(this);row.setFocusable(true);row.setFocusableInTouchMode(true);row.setSoundEffectsEnabled(false);
        row.setContentDescription("返回省份列表");
        TextView title=text("← 返回省份",15,Color.WHITE,"sans-serif-medium");row.addView(title,pos(300,20,14,11));
        TextView sub=text("按 OK 回到全部省份",12,0x99FFFFFF,"sans-serif");row.addView(sub,pos(360,18,202,12));
        Runnable paint=()->{
            boolean f=row.hasFocus();
            row.setBackground(shape(f?0xF7FFFFFF:0x0FFFFFFF,12));
            title.setTextColor(f?0xFF111827:Color.WHITE);
            sub.setTextColor(f?0xFF5B6472:0x99FFFFFF);
        };
        paint.run();
        row.setOnFocusChangeListener((v,f)->{
            paint.run();row.animate().cancel();
            if(motion())row.animate().scaleX(f?1.015f:1).scaleY(f?1.015f:1).setDuration(220).setInterpolator(ease).start();
        });
        row.setOnClickListener(v->{sound();back.run();});
        LinearLayout.LayoutParams rp=new LinearLayout.LayoutParams(-1,px(42));rp.bottomMargin=px(4);list.addView(row,rp);
    }
    /** Focus the first focusable row, skipping headings. */
    private void focusRow(LinearLayout list,int from){
        for(int i=Math.max(0,from);i<list.getChildCount();i++){
            View view=list.getChildAt(i);
            if(view.isFocusable()){view.requestFocus();return;}
        }
    }
    /** Focus after the new rows have been laid out, so the ScrollView can scroll to them. */
    private void focusRowLater(LinearLayout list,int from){list.post(()->focusRow(list,from));}
    private void focusProvince(LinearLayout list,String name){
        for(int i=0;i<list.getChildCount();i++){
            View view=list.getChildAt(i);
            Object tag=view.getTag();
            if(("province:"+name).equals(tag)){view.requestFocus();return;}
        }
        focusRow(list,0);
    }
    /** The picker is compact while the keyboard is up, so the results stay above it; full while browsing. */
    private void layoutPicker(FrameLayout panel,View title,View note,View field,View chips,View list,View hint,boolean compact){
        FrameLayout.LayoutParams p=(FrameLayout.LayoutParams)panel.getLayoutParams();
        p.height=px(compact?326:520);panel.setLayoutParams(p);
        course(title,compact?8:20);
        course(field,compact?46:82);
        course(chips,compact?94:138);
        course(list,compact?128:178);
        FrameLayout.LayoutParams lp=(FrameLayout.LayoutParams)list.getLayoutParams();
        lp.height=px(compact?190:320);list.setLayoutParams(lp);
        note.setVisibility(compact?View.GONE:View.VISIBLE);
        hint.setVisibility(compact?View.GONE:View.VISIBLE);
    }
    private void course(View view,float top){
        FrameLayout.LayoutParams lp=(FrameLayout.LayoutParams)view.getLayoutParams();
        lp.topMargin=px(top);view.setLayoutParams(lp);
    }
    private boolean keyboardVisible(){
        if(root==null)return false;
        Rect r=new Rect();root.getWindowVisibleDisplayFrame(r);
        return root.getHeight()-r.bottom>px(80);
    }
    private void showKeyboard(View view){
        try{((android.view.inputmethod.InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).showSoftInput(view,0);}catch(RuntimeException ignored){}
    }
    private void hideKeyboard(View view){
        try{((android.view.inputmethod.InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(view.getWindowToken(),0);}catch(RuntimeException ignored){}
    }
    private void paintChips(ArrayList<TextView> chips,int mode){
        for(int i=0;i<chips.size();i++){
            TextView chip=chips.get(i);boolean on=i==mode,f=chip.hasFocus();
            chip.setBackground(shape(on?0xF2FFFFFF:f?0x33FFFFFF:0x14FFFFFF,15));
            chip.setTextColor(on?0xFF111827:f?Color.WHITE:0xB3FFFFFF);
        }
    }
    private void widgetEditor(){new WidgetEditor();}
    /** Settings → Home widgets. OK turns a widget on or off; Hold OK picks it up, Up and Down move it, OK or Back
     *  puts it down. On the right, miniature pages show how the widgets fill Home, updated with every change. */
    private final class WidgetEditor {
        final ArrayList<String> order=WidgetBoard.order(prefs);
        final HashSet<String> off=new HashSet<>();
        final HashMap<String,Runnable> paints=new HashMap<>();
        final LinearLayout list=new LinearLayout(MainActivity.this);
        final FocusScrollView scroll=new FocusScrollView();
        final FrameLayout pages=new FrameLayout(MainActivity.this);
        final TextView hint;
        String moving;boolean ignoreUp;
        WidgetEditor(){
            for(String id:prefs.getString("widget_off","").split(","))if(!id.isEmpty())off.add(id);
            FrameLayout o=openOverlay(0xB3000000);
            overlayCancel=()->root.post(()->{showPage("settings",false);controlsFocus(widgetsRow);});
            FrameLayout panel=panel(26);panel.setClipChildren(true);
            FrameLayout.LayoutParams lp=new FrameLayout.LayoutParams(px(760),px(520));lp.gravity=Gravity.CENTER;o.addView(panel,lp);
            panel.addView(text("首页小组件",28,Color.WHITE,"sans-serif-medium"),pos(420,38,28,22));
            hint=text("",16,0xC7FFFFFF,"sans-serif");hint.setSingleLine(true);panel.addView(hint,pos(440,24,29,62));setHint();
            list.setOrientation(LinearLayout.VERTICAL);list.setClipChildren(false);list.setClipToPadding(false);list.setPadding(px(8),0,px(8),0);
            scroll.setClipChildren(true);scroll.setClipToPadding(true);
            scroll.addView(list,new FrameLayout.LayoutParams(-1,-2));panel.addView(scroll,pos(436,404,20,98));
            pages.setClipChildren(false);panel.addView(pages,pos(262,370,472,34));
            for(String id:order)list.addView(row(id),rowParams());
            drawPages();
            if(motion()){panel.setScaleX(.96f);panel.setScaleY(.96f);panel.animate().scaleX(1).scaleY(1).setDuration(360).setInterpolator(spring).start();}
            root.post(()->list.getChildAt(0).requestFocus());
        }
        LinearLayout.LayoutParams rowParams(){LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,px(64));p.bottomMargin=px(7);return p;}
        final boolean inputs=!InputsWidget.list(MainActivity.this).isEmpty();
        boolean available(String id){return id.equals("house")?house:id.equals("inputs")?inputs:true;}
        void setHint(){hint.setText(moving!=null?"按上下键移动，按 OK 放下。":"按 OK 开启或关闭小组件，长按 OK 移动。");}
        GradientDrawable oval(int color){GradientDrawable d=new GradientDrawable();d.setShape(GradientDrawable.OVAL);d.setColor(color);return d;}
        View row(String id){
            FrameLayout row=new FrameLayout(MainActivity.this);row.setFocusable(true);row.setFocusableInTouchMode(true);row.setSoundEffectsEnabled(false);row.setClipChildren(false);
            row.setContentDescription(WidgetBoard.title(id));
            View disc=new View(MainActivity.this);row.addView(disc,pos(32,32,12,16));
            Glyph glyph=new Glyph(MainActivity.this).kind(WidgetBoard.glyph(id));row.addView(glyph,pos(18,18,19,23));
            TextView name=text(WidgetBoard.title(id),18,Color.WHITE,"sans-serif-medium");name.setSingleLine(true);name.setEllipsize(android.text.TextUtils.TruncateAt.END);row.addView(name,pos(280,24,56,5));
            TextView about=text(available(id)?WidgetBoard.about(id):id.equals("inputs")?"仅电视支持：电视棒没有 HDMI 输入。":"安装 House Control TV 即可添加你的家。",14,0xB3FFFFFF,"sans-serif");
            about.setMaxLines(2);about.setEllipsize(android.text.TextUtils.TruncateAt.END);about.setLineSpacing(px(1),1);row.addView(about,pos(288,34,56,29));
            View track=new View(MainActivity.this),knob=new View(MainActivity.this);row.addView(track,pos(40,24,368,20));row.addView(knob,pos(20,20,370,22));
            TextView grip=text("≡",22,0xFF111827,"sans-serif-medium");grip.setGravity(Gravity.CENTER);grip.setAlpha(0);row.addView(grip,pos(40,24,368,18));
            Runnable paint=()->{
                boolean f=row.hasFocus(),m=id.equals(moving),lit=f||m,on=!off.contains(id)&&available(id);
                row.setBackground(shape(lit?0xFAFFFFFF:0x14FFFFFF,14));
                name.setTextColor(lit?0xFF111827:Color.WHITE);about.setTextColor(lit?0xFF5B6472:0x99FFFFFF);
                disc.setBackground(oval(on?0xFF0A84FF:lit?0x1A000000:0x26FFFFFF));glyph.color(on?Color.WHITE:lit?0xFF111827:0xCCFFFFFF);
                track.setBackground(shape(on?0xFF34C759:lit?0x2E111827:0x33FFFFFF,12));knob.setBackground(shape(Color.WHITE,10));knob.setElevation(px(1.5f));
                float x=on?px(16):0;knob.animate().cancel();if(motion())knob.animate().translationX(x).setDuration(260).setInterpolator(spring).start();else knob.setTranslationX(x);
                track.setAlpha(m?0:1);knob.setAlpha(m?0:1);grip.setAlpha(m?1:0);
                row.setAlpha(available(id)?1:.5f);
            };
            paints.put(id,paint);paint.run();
            row.setOnFocusChangeListener((v,f)->{paint.run();lift(row,f);if(f)navigationSound(list.indexOfChild(row));});
            row.setOnClickListener(v->{
                if(moving!=null)return;sound();
                if(!available(id)){row.animate().cancel();row.setTranslationX(0);if(motion())row.animate().translationX(px(6)).setDuration(70).withEndAction(()->row.animate().translationX(0).setDuration(320).setInterpolator(new OvershootInterpolator(3f)).start()).start();return;}
                if(!off.remove(id))off.add(id);save();paint.run();drawPages();
            });
            row.setOnLongClickListener(v->{sound();moving=id;ignoreUp=true;setHint();paint.run();lift(row,true);return true;});
            row.setOnKeyListener((v,key,e)->{
                if(!id.equals(moving))return false;
                boolean down=e.getAction()==KeyEvent.ACTION_DOWN;
                if(key==KeyEvent.KEYCODE_DPAD_CENTER||key==KeyEvent.KEYCODE_ENTER||key==KeyEvent.KEYCODE_BACK){if(!down){if(ignoreUp&&key!=KeyEvent.KEYCODE_BACK)ignoreUp=false;else drop(row);}return true;}
                if(key==KeyEvent.KEYCODE_DPAD_UP||key==KeyEvent.KEYCODE_DPAD_DOWN){if(down)move(row,id,key==KeyEvent.KEYCODE_DPAD_UP?-1:1);return true;}
                return key==KeyEvent.KEYCODE_DPAD_LEFT||key==KeyEvent.KEYCODE_DPAD_RIGHT;
            });
            return row;
        }
        void lift(View row,boolean f){
            boolean m=moving!=null&&row.hasFocus();float s=m?1.045f:f?1.02f:1;row.animate().cancel();
            if(motion())row.animate().scaleX(s).scaleY(s).setDuration(300).setInterpolator(spring).start();else{row.setScaleX(s);row.setScaleY(s);}
            row.setElevation(px(m?22:f?10:0));row.setTranslationZ(px(m?10:0));
        }
        /** Swaps the picked-up row with its neighbour. The neighbour moves in the list (the focused row stays
         *  attached, so it keeps focus) and both glide from their old places. */
        void move(View row,String id,int d){
            int i=order.indexOf(id),j=i+d;if(j<0||j>=order.size())return;
            View other=list.getChildAt(j);int rowTop=row.getTop(),otherTop=other.getTop();
            Collections.swap(order,i,j);list.removeView(other);list.addView(other,i,rowParams());
            for(View v:new View[]{row,other}){float from=v==row?rowTop-otherTop:otherTop-rowTop;v.animate().cancel();v.setTranslationY(from);
                if(motion())v.animate().translationY(0).setDuration(300).setInterpolator(ease).start();else v.setTranslationY(0);}
            row.animate().scaleX(1.045f).scaleY(1.045f).setDuration(300).start();
            scroll.postDelayed(()->scroll.revealFocused(),motion()?320:0);
            navigationSound(j);save();drawPages();
        }
        void drop(View row){moving=null;sound();setHint();for(Runnable r:paints.values())r.run();lift(row,true);save();scroll.revealFocused();}
        void save(){WidgetBoard.save(prefs,order,off);}
        /** Miniature Home pages: the greeting, the widgets of each page, and the apps that stay underneath. */
        void drawPages(){
            pages.removeAllViews();
            pages.addView(text("你的首页",18,0xC7FFFFFF,"sans-serif-medium"),pos(240,24,2,0));
            ArrayList<ArrayList<String>> layout=WidgetBoard.pages(prefs,house,inputs);
            if(layout.isEmpty()){TextView t=text("只有问候语和你的应用。",17,0xC7FFFFFF,"sans-serif");pages.addView(t,pos(250,26,2,30));return;}
            float mw=122,mh=64,k=(mw-16)/WidgetBoard.ROW_W;
            for(int p=0;p<Math.min(6,layout.size());p++){
                float x=(p%2)*(mw+14),y=28+(p/2)*(mh+42);
                FrameLayout mini=new FrameLayout(MainActivity.this);GradientDrawable bg=shape(0x14FFFFFF,8);bg.setStroke(Math.max(1,px(.8f)),0x26FFFFFF);mini.setBackground(bg);
                pages.addView(mini,pos(mw,mh,x,y));
                View g1=new View(MainActivity.this);g1.setBackground(shape(0x66FFFFFF,1.5f));mini.addView(g1,pos(30,3.5f,8,8));
                View g2=new View(MainActivity.this);g2.setBackground(shape(0x33FFFFFF,1.5f));mini.addView(g2,pos(20,2.5f,8,14));
                ArrayList<String> ids=layout.get(p);
                if(ids.contains("house")){
                    for(int s=0;s<5;s++){View dot=new View(MainActivity.this);dot.setBackground(oval(0x4DFFFFFF));mini.addView(dot,pos(6,6,8+s*8.5f,34));}
                    Glyph g=new Glyph(MainActivity.this).kind("home").color(0xCCFFFFFF);mini.addView(g,pos(26,26,mw-40,14));
                } else {
                    float bx=8;
                    for(String id:ids){float bw=WidgetBoard.width(id)*k;View b=new View(MainActivity.this);b.setBackground(shape(0x33FFFFFF,3));mini.addView(b,pos(bw,24,bx,24));
                        Glyph g=new Glyph(MainActivity.this).kind(WidgetBoard.glyph(id)).color(0xD9FFFFFF);mini.addView(g,pos(12,12,bx+bw/2-6,30));bx+=bw+WidgetBoard.GAP*k;}
                }
                float aw=(mw-16-5*3)/6f;for(int a=0;a<6;a++){View app=new View(MainActivity.this);app.setBackground(shape(0x26FFFFFF,2));mini.addView(app,pos(aw,9,8+a*(aw+3),mh-15));}
                ArrayList<String> names=new ArrayList<>();for(String id:ids)names.add(WidgetBoard.title(id));
                TextView label=text(android.text.TextUtils.join(" · ",names),15,0xE6FFFFFF,"sans-serif");
                label.setMaxLines(2);label.setEllipsize(android.text.TextUtils.TruncateAt.END);label.setLineSpacing(px(1),1);pages.addView(label,pos(mw,36,x+1,y+mh+4));
            }
        }
    }
    @SuppressWarnings("unchecked") private void controlsFocus(int i) { root.post(()-> { Object tag=content.getTag(); if(tag instanceof ArrayList) ((ArrayList<View>)tag).get(i).requestFocus(); }); }
    /** Settings switches read as on until told otherwise; 屏保时钟 is not a row here any more, it lives in the
     *  屏保 submenu and keeps its own off-by-default preference. */
    private boolean switchOn(String key){
        if(key.equals("motion"))return motion();
        if(key.equals("clock_w2")||key.equals("boot_start"))return prefs.getBoolean(key,false);
        return prefs.getBoolean(key,true);
    }
    /** A settings row: either a value with a chevron, or an Apple-style switch bound to a preference. */
    private View option(LinearLayout parent,String title,java.util.function.Supplier<String> value,String toggle,Runnable action,Runnable onFocus) {
        FrameLayout row=new FrameLayout(this);row.setFocusable(true);row.setFocusableInTouchMode(true);row.setSoundEffectsEnabled(false);
        // 标题盒宽 300、值盒从 258 起：标准字号下两盒重叠 60 也碰不到；大字号时标题盒收到 232、值盒收窄到
        // 206（右边缘仍是 458，与标准档对齐）：行内宽只有 476，值盒再宽就冲出玻璃圆角了。
        float text=rowText(15),detailSize=rowText(14);
        TextView name=text(title,text,Color.WHITE,"sans-serif-medium");name.setSingleLine(true);name.setEllipsize(android.text.TextUtils.TruncateAt.END);row.addView(name,pos(bigText()?232:300,22,18,11));
        TextView detail=value==null?null:text(value.get()+(value.get().equals("")?"›":"   ›"),detailSize,0x99FFFFFF,"sans-serif");
        // 值只占一行，放不下头部省略：城市名、壁纸名长短不一，换行会撑破行高压到下一行。
        if(detail!=null){detail.setGravity(Gravity.RIGHT);detail.setSingleLine(true);detail.setEllipsize(android.text.TextUtils.TruncateAt.START);row.addView(detail,pos(bigText()?206:200,22,252,11));}
        final View track=new View(this),knob=new View(this);
        if(toggle!=null){row.addView(track,pos(40,24,418,9));row.addView(knob,pos(20,20,420,11));}
        Runnable paint=()->{boolean f=row.hasFocus();row.setBackground(shape(f?0xFAFFFFFF:light?0x8CFFFFFF:0x14FFFFFF,14));name.setTextColor(f?0xFF111827:ink(0xFF));
            if(detail!=null)detail.setTextColor(f?0xFF5B6472:ink(0x99));
            if(toggle!=null){boolean on=switchOn(toggle);track.setBackground(shape(on?0xFF34C759:f||light?0x2E111827:0x33FFFFFF,12));knob.setBackground(shape(Color.WHITE,10));knob.setElevation(px(1.5f));
                float x=on?px(16):0;knob.animate().cancel();if(motion())knob.animate().translationX(x).setDuration(260).setInterpolator(spring).start();else knob.setTranslationX(x);}};
        paint.run();
        row.setOnFocusChangeListener((v,f)->{paint.run();row.animate().cancel();if(motion())row.animate().scaleX(f?1.02f:1).scaleY(f?1.02f:1).setDuration(300).setInterpolator(spring).start();else{row.setScaleX(1);row.setScaleY(1);}row.setElevation(px(f?10:0));if(f){onFocus.run();navigationSound(parent.indexOfChild(row));reveal(row);}});
        row.setOnClickListener(v->{sound();
            if(toggle!=null){boolean on=switchOn(toggle);SettingSchema.edit(prefs).putBoolean(toggle,!on).apply();
                if(toggle.equals("verse"))verseChanged();
                paint.run();}
            action.run();});
        row.setContentDescription(title);
        row.setOnKeyListener((v,key,e)-> {if(e.getAction()==KeyEvent.ACTION_DOWN && key==KeyEvent.KEYCODE_DPAD_UP && parent.getChildAt(1)==row) {tabs.get(2).requestFocus();return true;}return false;});
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,px(rowHeight(44)));lp.bottomMargin=px(6);parent.addView(row,lp);return row;
    }
    @Override public void onBackPressed() {
        if (movingApp!=null) { endMove(); return; }
        // Inside the 从本机或 U 盘添加 browser, Back steps out of the folder (or the media index) first.
        if (overlay!=null && overlay==devicePanel && (deviceDir!=null||deviceIndexed||deviceScan)) {
            if (deviceIndexed) showDeviceRoots();
            else if (deviceScan) endScan();
            else deviceUp();
            return;
        }
        if (overlay!=null) { closeOverlay(true); return; }
        // Leaving a page returns to the tab bar with that page's tab focused, so the neighbouring
        // settings stay one key away; a second Back then steps from that tab to 首页.
        if (!page.equals("home")) {
            int tab=page.equals("apps")?1:2;
            showPage("home",false);
            root.post(()->tabs.get(tab).requestFocus());
        }
        else if (focusedTab()>0) {
            // Back again from that tab: Home takes over at the first app of the bottom row.
            homeRowPage=0;showHomePage(true);
            if(!tiles.isEmpty())tiles.get(0).requestFocus(); else tabs.get(0).requestFocus();
        }
        else if (board!=null && board.index>0) {board.showPage(0);tabs.get(0).requestFocus();}
        else if (homeRowPage>0) {homeRowPage=0;showHomePage(true);if(!tiles.isEmpty())tiles.get(0).requestFocus();}
        else if (scroll!=null && scroll.getScrollY()>0) {scroll.smoothScrollTo(0,0);if(!tiles.isEmpty())tiles.get(0).requestFocus();}
        // Nothing left to unwind: the first Back parks the focus on 首页, the next one asks about leaving.
        else if (getCurrentFocus()!=tabs.get(0)) tabs.get(0).requestFocus();
        else exitDialog();
    }
    /** The way out. 脱岗TV is an ordinary app here, not the TV's home screen, so Back at the very top of 首页
     *  asks first; the safe answer is the one that keeps the focus. */
    private void exitDialog(){
        confirm("退出 脱岗TV","已经回到首页最上面了。再按返回就是退出 脱岗TV，回到电视自带的主屏幕；之后按主页键或从应用列表还能再进来。","退出应用",this::finish);
    }

    /** A frame that clips its own canvas: under an ancestor with clipChildren off this set stops drawing a
     *  ScrollView past its first screenful, so the grid frame does the clipping itself. */
    private final class GridClip extends FrameLayout {
        GridClip(){super(MainActivity.this);}
        @Override protected void dispatchDraw(Canvas canvas){
            int save=canvas.save();
            canvas.clipRect(0,0,getWidth(),getHeight());
            super.dispatchDraw(canvas);
            canvas.restoreToCount(save);
        }
    }

    private final class Tile extends FrameLayout {
        final App app;
        final Art art;
        final FrameLayout face;
        final Shine light;
        final TextView label;
        int index;
        final TileMotion movement;
        Tile(App item,int number) {
            super(MainActivity.this);app=item;index=number;
            setClipChildren(false);setClipToPadding(false);setFocusable(true);setFocusableInTouchMode(true);setSoundEffectsEnabled(false);
            setContentDescription(app.label+"。按 OK 打开，长按 OK 整理应用。");
            face=new FrameLayout(MainActivity.this);
            boolean bare=page.equals("home");
            // On Home the app row is bare: no coloured card, only the icon sits on the wallpaper.
            // Elsewhere the card is the artwork itself — no white hairline, no resting shadow, so it has no outline of its own.
            GradientDrawable faceBg=shape(bare?Color.TRANSPARENT:app.color,16);
            face.setBackground(faceBg);face.setClipToOutline(!bare);face.setCameraDistance(px(900));
            art=new Art(app);face.addView(art,new FrameLayout.LayoutParams(-1,-1));
            light=new Shine();light.setAlpha(0);face.addView(light,new FrameLayout.LayoutParams(-1,-1));
            // The app grid is a little taller than the Home row: the same six columns, 16:9-ish cards.
            float fw=page.equals("home")?114f:130.667f, fh=page.equals("home")?64:74;
            addView(face,pos(fw,fh,0,0));
            label=text(app.label,12,ink(0xFF),"sans-serif-medium");label.setGravity(Gravity.CENTER);label.setSingleLine(true);label.setEllipsize(android.text.TextUtils.TruncateAt.END);label.setAlpha(0);shadow(label,6);
            addView(label,pos(160,18,(fw-160)/2,fh+4));
            movement=new TileMotion(this);
            setOnFocusChangeListener((v,f)-> {
                movement.focus(f);
                face.setElevation(px(f&&!page.equals("home")?14:0));art.setRing(f);
                label.animate().cancel();if(motion())label.animate().alpha(f?1:0).translationY(f?0:-px(3)).setDuration(f?260:140).setInterpolator(ease).start();else label.setAlpha(f?1:0);
                setTranslationZ(px(f?20:0));
                if(f) {
                    selectApp(app);wallpaper.follow(index);
                    // The apps grid scrolls itself; Home's row is a fixed-height pager.
                    if(!page.equals("home")) gridReveal(index);
                }
            });
            setOnClickListener(v->launch(app));
            setOnLongClickListener(v->{sound();appMenu(app);return true;});
            setOnKeyListener((v,key,e)-> {
                if(movingApp!=null && movingApp.equals(app.pkg)){
                    boolean down=e.getAction()==KeyEvent.ACTION_DOWN;
                    if(key==KeyEvent.KEYCODE_DPAD_CENTER||key==KeyEvent.KEYCODE_ENTER||key==KeyEvent.KEYCODE_BACK){
                        if(down && key==KeyEvent.KEYCODE_BACK) endMove();
                        if(!down && key!=KeyEvent.KEYCODE_BACK) endMove();
                        return true;
                    }
                    if(down){
                        int next=-1;
                        if(key==KeyEvent.KEYCODE_DPAD_LEFT && index%6>0) next=index-1;
                        if(key==KeyEvent.KEYCODE_DPAD_RIGHT && index%6<5 && index+1<tiles.size()) next=index+1;
                        // Up/Down carries the app to the same column of the next page (Home) or row (apps grid).
                        if(key==KeyEvent.KEYCODE_DPAD_UP && index>=6) next=index-6;
                        if(key==KeyEvent.KEYCODE_DPAD_DOWN){int below=tileBelow(index);if(below>=0)next=below;}
                        if(next>=0){
                            moveTile(index,next);
                            if(page.equals("home")){homeRowPage=next/6;showHomePage(false);}
                        }
                    }
                    return key==KeyEvent.KEYCODE_DPAD_LEFT||key==KeyEvent.KEYCODE_DPAD_RIGHT||key==KeyEvent.KEYCODE_DPAD_UP||key==KeyEvent.KEYCODE_DPAD_DOWN;
                }
                if(key==KeyEvent.KEYCODE_MENU){ if(e.getAction()==KeyEvent.ACTION_DOWN)appMenu(app); return true; }
                if(key==KeyEvent.KEYCODE_DPAD_CENTER || key==KeyEvent.KEYCODE_ENTER) {
                    movement.press(e.getAction()==KeyEvent.ACTION_DOWN);return false;
                }
                if(e.getAction()!=KeyEvent.ACTION_DOWN) return false;
                // Home's app row pages through every visible app, six at a time.
                if(page.equals("home")){
                    if(key==KeyEvent.KEYCODE_DPAD_DOWN) return turnHomeRow(1,index%6,e);
                    if(key==KeyEvent.KEYCODE_DPAD_UP && homeRowPage>0) return turnHomeRow(-1,index%6,e);
                }
                if(key==KeyEvent.KEYCODE_DPAD_UP && index<6){
                    int[] l=new int[2];getLocationOnScreen(l);float x=l[0]+getWidth()/2f;
                    View above=!page.equals("home")||board==null?null:board.onHouse()?null:board.nearest(x);
                    if(page.equals("home")&&board!=null&&board.onHouse()&&houseWidgets!=null)houseWidgets.focusNearest(x);
                    else if(above!=null)above.requestFocus();else tabs.get(pageTab()).requestFocus();
                    return true;}
                int next=-1;
                if(key==KeyEvent.KEYCODE_DPAD_LEFT && index%6>0) next=index-1;
                if(key==KeyEvent.KEYCODE_DPAD_RIGHT && index%6<5 && index+1<tiles.size()) next=index+1;
                if(key==KeyEvent.KEYCODE_DPAD_DOWN){int below=tileBelow(index);if(below>=0)next=below;}
                if(key==KeyEvent.KEYCODE_DPAD_UP && index>=6) next=index-6;
                if(next>=0){if(e.getRepeatCount()==0 || e.getRepeatCount()%2==0){homeGreeting=false;lastDirectionX=Integer.compare(next%6,index%6);lastDirectionY=Integer.compare(next/6,index/6);navigationSound(next);tiles.get(next).requestFocus();}return true;}
                return key==KeyEvent.KEYCODE_DPAD_LEFT || key==KeyEvent.KEYCODE_DPAD_RIGHT || key==KeyEvent.KEYCODE_DPAD_DOWN;
            });
        }
        @Override protected void onDetachedFromWindow(){movement.stop();super.onDetachedFromWindow();}
    }

    /** Native property animations keep the static card artwork cached on the GPU. */
    private final class TileMotion {
        final Tile tile;
        boolean focused,pressed;
        TileMotion(Tile tile){this.tile=tile;}
        void focus(boolean value) {
            focused=value;pressed=false;
            if(value && motion()) {
                tile.face.animate().cancel();
                tile.face.setRotationY(-lastDirectionX*4.5f);tile.face.setRotationX(lastDirectionY*3f);
            }
            start();
            if(motion()) {
                tile.art.animate().cancel();
                float depthX=focused?px((tile.index%6-2.5f)*.7f):0;
                float depthY=focused?-px(1):0;
                if(focused){tile.art.setTranslationX(depthX-px(lastDirectionX*4.5f));tile.art.setTranslationY(depthY+px(lastDirectionY*3));tile.light.setTranslationX(px(lastDirectionX*12));}
                tile.art.animate().translationX(depthX).translationY(depthY).setDuration(520).setInterpolator(drift).start();
                tile.light.animate().translationX(focused?-depthX*2:0).alpha(focused?.6f:0).setDuration(580).setInterpolator(drift).start();
            }
        }
        void press(boolean down){pressed=down;start();}
        void start(){
            if(!motion()){snap();return;}
            tile.face.animate().cancel();tile.label.animate().cancel();tile.light.animate().cancel();
            // The Home row sits right under the widget cards, so it grows less and lifts less than the app grid.
            boolean row=page.equals("home");
            float grow=row?1.08f:1.11f,lift=px(row?2:3);
            float scale=(focused?grow:1)-(pressed?.03f:0);
            tile.face.animate().scaleX(scale).scaleY(scale).translationY(focused?-lift:0).rotationX(0).rotationY(0).setDuration(pressed?65:420).setInterpolator(pressed?ease:spring).withLayer().start();
            tile.label.animate().scaleX(focused?1.025f:1).scaleY(focused?1.025f:1).setDuration(260).setInterpolator(ease).start();
            tile.light.animate().alpha(focused?.6f:0).setDuration(200).setInterpolator(ease).start();
        }
        void stop(){tile.face.animate().cancel();tile.art.animate().cancel();tile.label.animate().cancel();tile.light.animate().cancel();}
        void snap(){
            stop();pressed=false;
            boolean row=page.equals("home");
            float scale=focused?(row?1.08f:1.11f):1;
            tile.face.setScaleX(scale);tile.face.setScaleY(scale);tile.face.setTranslationY(focused?-px(row?2:3):0);tile.face.setRotationX(0);tile.face.setRotationY(0);
            tile.art.setTranslationX(0);tile.art.setTranslationY(0);tile.light.setTranslationX(0);tile.light.setAlpha(focused?.6f:0);
            tile.label.setScaleX(focused?1.025f:1);tile.label.setScaleY(focused?1.025f:1);
        }
    }

    /** A QR code drawn straight onto the canvas, one rectangle per module, with anti-aliasing off. Rasterising it
     *  here instead of scaling a small bitmap keeps every module the same width and every edge on a whole pixel,
     *  so it stays crisp instead of looking smeared. */
    private final class Qr extends View {
        final boolean[][] modules;
        final Paint ink=new Paint();
        Qr(String text){super(MainActivity.this);modules=QrMatrix.encode(text);ink.setColor(Color.BLACK);ink.setAntiAlias(false);}
        boolean ready(){return modules!=null;}
        @Override protected void onDraw(Canvas c){
            if(modules==null)return;
            int n=modules.length,quiet=4,total=n+quiet*2;
            float w=getWidth(),h=getHeight(),side=Math.min(w,h),module=side/total;
            float left=(w-side)/2+quiet*module,top=(h-side)/2+quiet*module;
            for(int y=0;y<n;y++)for(int x=0;x<n;x++)if(modules[y][x])
                c.drawRect(left+x*module,top+y*module,left+(x+1)*module,top+(y+1)*module,ink);
        }
    }

    /** A poem set the Chinese way: characters run down each column, columns start on the right and grow leftwards.
     *  Columns stop just above the widget row, so a verse never sits on the weather card.
     *
     *  The text is cut at its punctuation and every 句 gets its own column: a sentence is never broken
     *  halfway down a column. A 句 taller than the box shrinks the type instead of being split. */
    private final class Verse extends View {
        static final float SIZE=15,GAP=4,MAX_H=226;
        /** Punctuation that ends a 句: a column may only break right after one of these. */
        static final String BREAKS="，。！？；：、…·」』”’）—";
        final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        final ArrayList<String> columns=new ArrayList<>();
        String text="";
        /** Current type size: SIZE, reduced only when a single 句 would otherwise be taller than the box. */
        float size=SIZE;
        Verse(){
            super(MainActivity.this);
            paint.setTypeface(Typeface.create("sans-serif",Typeface.NORMAL));
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setColor(ink(0xCC));
            paint.setShadowLayer(px(6),0,px(1),0x66000000);
        }
        void setText(String value){text=value==null?"":value;split();requestLayout();invalidate();}

        private void split(){
            columns.clear();
            size=SIZE;
            if(text.isEmpty())return;
            int start=0,longest=0;
            for(int i=0;i<text.length();i++){
                if(BREAKS.indexOf(text.charAt(i))<0)continue;
                String clause=text.substring(start,i+1);
                columns.add(clause);longest=Math.max(longest,clause.length());
                start=i+1;
            }
            if(start<text.length()){
                String clause=text.substring(start);
                columns.add(clause);longest=Math.max(longest,clause.length());
            }
            while(longest>0&&size>1&&longest*px(size*1.08f)>px(MAX_H))size-=.05f;
        }

        @Override protected void onMeasure(int widthSpec,int heightSpec){
            int cols=columns.size(),tallest=0;
            for(String column:columns)tallest=Math.max(tallest,column.length());
            int width=cols==0?0:Math.round(cols*px(size)+Math.max(0,cols-1)*px(GAP));
            int height=Math.round(tallest*px(size*1.08f));
            setMeasuredDimension(resolveSize(width,widthSpec),resolveSize(height,heightSpec));
        }
        @Override protected void onDraw(Canvas c){
            if(columns.isEmpty())return;
            float size=px(this.size),cell=px(this.size*1.08f),gap=px(GAP);
            paint.setTextSize(size);
            Paint.FontMetrics fm=paint.getFontMetrics();
            float width=getWidth();
            for(int col=0;col<columns.size();col++){
                String line=columns.get(col);
                float cx=width-size/2-col*(size+gap);
                for(int row=0;row<line.length();row++){
                    float cy=row*cell+cell/2-(fm.ascent+fm.descent)/2;
                    c.drawText(line,row,row+1,cx,cy,paint);
                }
            }
        }
    }

    private final class Art extends View {
        final App app; final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
        final RectF bounds=new RectF();boolean ring;
        Art(App app) {super(MainActivity.this);this.app=app;}
        @Override protected void onAttachedToWindow(){super.onAttachedToWindow();appArts.add(this);}
        @Override protected void onDetachedFromWindow(){appArts.remove(this);super.onDetachedFromWindow();}
        void setRing(boolean value){if(ring==value)return;ring=value;invalidate();}
        @Override protected void onDraw(Canvas c) {
            float w=getWidth(),h=getHeight();
            boolean bare=page.equals("home");
            if(!bare)banner(app);
            boolean hug=false;
            bounds.set(0,0,w,h);
            if(!bare){p.setColor(app.color);p.setShader(null);c.drawRoundRect(bounds,px(16),px(16),p);}
            c.save();
            // Everything is drawn full-bleed inside the card's rounded silhouette: any inset left a sliver of the
            // card colour around a banner, which read as a black or white rim around the picture.
            if(!bare){Path clip=new Path();clip.addRoundRect(bounds,px(16),px(16),Path.Direction.CW);c.clipPath(clip);}
            String pkg=app.pkg;
            if(pkg.equals("com.google.android.youtube.tv")) {
                float cx=w/2,cy=h/2;
                p.setColor(0xFFFF0033);bounds.set(cx-px(25),cy-px(17),cx+px(25),cy+px(17));c.drawRoundRect(bounds,px(10),px(10),p);
                p.setColor(Color.WHITE);Path path=new Path();path.moveTo(cx-px(5),cy-px(9));path.lineTo(cx+px(10),cy);path.lineTo(cx-px(5),cy+px(9));path.close();c.drawPath(path,p);
            } else if(pkg.equals("com.netflix.ninja")) {
                p.setTypeface(Typeface.create("sans-serif-black",Typeface.BOLD));p.setTextSize(px(54));p.setColor(0xFFE50914);p.setTextAlign(Paint.Align.CENTER);c.drawText("N",w/2,h/2+px(19),p);
            } else if(pkg.equals("com.soundcloud.android")) {
                drawIcon(c,app.icon,48);
            } else if(pkg.equals("com.ted.android.tv")) {
                p.setTypeface(Typeface.create("sans-serif-black",Typeface.BOLD));p.setTextSize(px(33));p.setTextAlign(Paint.Align.CENTER);p.setColor(0xFFFF302B);c.drawText("TED",w/2,h/2+px(12),p);
            } else if(pkg.equals("stream.tv.online")) {
                float cx=w/2,cy=h/2-px(2);
                p.setColor(Color.WHITE);p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(px(2.5f));
                bounds.set(cx-px(27),cy-px(18),cx+px(27),cy+px(18));c.drawRoundRect(bounds,px(6),px(6),p);
                c.drawLine(cx,cy+px(18),cx,cy+px(25),p);c.drawLine(cx-px(10),cy+px(25),cx+px(10),cy+px(25),p);
                p.setStyle(Paint.Style.FILL);Path play=new Path();play.moveTo(cx-px(5),cy-px(9));play.lineTo(cx+px(10),cy);play.lineTo(cx-px(5),cy+px(9));play.close();c.drawPath(play,p);
            } else if(pkg.equals("com.phlox.tvwebbrowser")) {
                float cx=w/2,cy=h/2,r=px(26);
                p.setColor(0xF4FFFFFF);c.drawCircle(cx,cy,r,p);
                p.setColor(0xFFB4C6D6);p.setStrokeWidth(px(1));
                for(int tick=0;tick<24;tick++) {
                    double a=tick*Math.PI/12;float inner=r-px(tick%3==0?6:3);
                    c.drawLine(cx+(float)Math.cos(a)*inner,cy+(float)Math.sin(a)*inner,cx+(float)Math.cos(a)*(r-px(2)),cy+(float)Math.sin(a)*(r-px(2)),p);
                }
                c.save();c.rotate(38,cx,cy);
                Path needle=new Path();needle.moveTo(cx,cy-px(21));needle.lineTo(cx+px(5),cy);needle.lineTo(cx-px(5),cy);needle.close();p.setColor(0xFFE65E62);c.drawPath(needle,p);
                needle.reset();needle.moveTo(cx,cy+px(21));needle.lineTo(cx+px(5),cy);needle.lineTo(cx-px(5),cy);needle.close();p.setColor(0xFF42677F);c.drawPath(needle,p);c.restore();
            } else if(pkg.equals("com.google.android.vending") || pkg.equals("com.android.vending")) {
                drawIcon(c,app.icon,47);
            } else {
                Bitmap banner=banner(app);
                if(banner!=null) {
                    float ratio=Math.max(w/banner.getWidth(),h/banner.getHeight());
                    float bw=banner.getWidth()*ratio,bh=banner.getHeight()*ratio;
                    bounds.set((w-bw)/2,(h-bh)/2,(w+bw)/2,(h+bh)/2);p.setAlpha(255);c.drawBitmap(banner,null,bounds,p);
                } else {drawIcon(c,app.icon,bare?58:56);hug=true;}
            }
            c.restore();
            if(ring) drawRing(c,w,h,bare,hug);
        }
        /** The focus outline. On Home it wraps the artwork itself — a square around a lone icon, the whole tile
         *  around a banner — so it never sits as a loose frame in the wallpaper. */
        private void drawRing(Canvas c,float w,float h,boolean bare,boolean hug){
            float i=px(.9f),radius;
            if(hug){
                float s=px(64)/2f,cx=w/2,cy=h/2;
                bounds.set(cx-s+i,cy-s+i,cx+s-i,cy+s-i);radius=px(11);
            } else {
                bounds.set(i,i,w-i,h-i);radius=px(bare?12:15);
            }
            p.setShader(null);p.setAlpha(255);p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(px(1.5f));p.setColor(0xF2FFFFFF);
            c.drawRoundRect(bounds,radius,radius,p);
            p.setStyle(Paint.Style.FILL);
        }
        private void drawIcon(Canvas c,Bitmap icon,float size) {
            float s=px(size);bounds.set((getWidth()-s)/2,(getHeight()-s)/2,(getWidth()+s)/2,(getHeight()+s)/2);p.setAlpha(255);
            if(icon!=null){c.drawBitmap(icon,null,bounds,p);return;}
            p.setColor(Color.WHITE);p.setTypeface(Typeface.create("sans-serif-medium",Typeface.BOLD));p.setTextSize(s*.46f);p.setTextAlign(Paint.Align.CENTER);
            String label=app.label.trim();String initial=label.isEmpty()?"·":label.substring(0,1).toUpperCase(Locale.ENGLISH);
            c.drawText(initial,getWidth()/2f,getHeight()/2f+s*.16f,p);
        }
    }

    /** A separate compositor layer keeps the icon display list static during focus. */
    private final class Shine extends View {
        final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        Shine(){super(MainActivity.this);}
        @Override public boolean hasOverlappingRendering(){return false;}
        @Override protected void onSizeChanged(int w,int h,int ow,int oh){
            paint.setShader(new LinearGradient(-w*.4f,0,w*.95f,h,new int[]{0x00FFFFFF,0x40FFFFFF,0x00FFFFFF},new float[]{0,.5f,1},Shader.TileMode.CLAMP));
        }
        @Override protected void onDraw(Canvas canvas){canvas.drawRect(0,0,getWidth(),getHeight(),paint);}
    }

    /** One compositor surface: the built-in photo or the phone photo, drifting a few pixels. */
    private final class Wallpaper extends FrameLayout {
        final HandlerThread surfaceThread=new HandlerThread("脱岗TV 场景",android.os.Process.THREAD_PRIORITY_BACKGROUND);
        final Handler surfaceHandler;
        final SceneLayer sky;
        final FrameLayout skyTrack;
        volatile boolean ambientRunning;
        volatile float ambientSeconds,cloudX,cloudY;
        volatile float drawnX=Float.NaN,drawnY=Float.NaN;
        long lastAmbientTick,ambientTicks;
        private final Runnable ambientTick=new Runnable(){public void run(){
            if(!ambientEligible()){syncAmbient();return;}
            long now=SystemClock.uptimeMillis();
            ambientSeconds+=Math.min(.6f,(now-lastAmbientTick)/1000f);lastAmbientTick=now;
            // 整像素步进：漂移最快约 1.6 px/s，亚像素重画肉眼看不出，却每秒白烧五次全屏 blit。
            cloudX=Math.round(px(14)*(float)Math.sin(ambientSeconds*Math.PI*2/112));
            cloudY=Math.round(px(.65f)*(float)Math.sin(ambientSeconds*Math.PI*2/83));
            if(blend>=1&&(cloudX!=drawnX||cloudY!=drawnY)){sky.drawSurface();ambientTicks++;}
            // 云影 112 s 走完一个来回，重绘又只在整数像素变化时发生（约每 3–4 s 一次），
            // 400 ms 的采样看不出差别，却把每秒 5 次的主线程唤醒减半。
            handler.postDelayed(this,400);
        }};
        /** The phone photo composed into a full-scene bitmap, drawn by the same surface. */
        Bitmap customScene;
        File customFile;
        int requestedStyle=-1;
        volatile float blend=1;
        ValueAnimator sceneTransition;
        /** 网络视频：一层压在场景面之上、窗口之下的表面，加它自己的播放器。 */
        SurfaceView videoView;
        MediaPlayer videoPlayer;
        volatile String videoName;
        /** 正在放的那条缓存文件，屏保要拿它当"与桌面壁纸同步"的内容。 */
        volatile File videoFile;
        /** 组合轮播的帧号、当前该显示的一帧，以及场景面上已经画好的那一帧。 */
        int cycleIndex;
        WallItem frame;
        WallItem applied;
        /** 这台电视解不了码时置上，一次运行里不再反复试。 */
        boolean videoBroken;
        /** prepareAsync 还没回来：这段时间 start()/pause()/stop() 都是非法操作，框架会回 -38。 */
        private boolean videoPrepared;
        /** 状态类错误重挂了几次；起播成功就清零。 */
        private int videoRetries;
        /** 同一条片连着解码失败了几次（-38 不算）；够三次才降档，换一条或起播成功就重新数。 */
        private int videoFailures;
        private File lastFailed;
        Wallpaper() {
            super(MainActivity.this);
            surfaceThread.start();surfaceHandler=new Handler(surfaceThread.getLooper());
            setClipChildren(false);setClipToPadding(false);
            sky=new SceneLayer();
            skyTrack=new FrameLayout(MainActivity.this);skyTrack.setClipChildren(false);skyTrack.setClipToPadding(false);
            skyTrack.addView(sky,new FrameLayout.LayoutParams(-1,-1));
            int margin=px(30);
            int width=getResources().getDisplayMetrics().widthPixels+margin*2;
            int height=getResources().getDisplayMetrics().heightPixels+margin*2;
            // The geometry never changes after this point. Resizing a surface while the TV is drawing it makes
            // this TCL firmware abort hwui (EGL_BAD_ACCESS in damageFrame), which is what made cold starts
            // crash: the first frame arrived with a shallow surface, then the wallpaper finished loading and
            // grew it under the render thread. It therefore keeps the full height a photo needs from the start.
            FrameLayout.LayoutParams back=new FrameLayout.LayoutParams(width,height);
            back.leftMargin=-margin;back.topMargin=-margin;addView(skyTrack,back);
            // A photo from a phone is composed into the same scene bitmap the built-in wallpapers use and drawn
            // by this surface. An ImageView stacked on top of it drew nothing on this TCL firmware (bitmap set,
            // alpha 1, still black), while the surface itself paints correctly.
            update();
        }
        void follow(int index) {
            skyTrack.animate().cancel();
            float position=(index%6-2.5f)/2.5f;
            float arc=1-position*position;
            if(motion()) {
                skyTrack.animate().translationX(-position*px(11)).translationY(px(arc*2.2f)).setDuration(1000).setInterpolator(drift).start();
            } else rest();
        }
        void rest(){
            skyTrack.animate().cancel();
            skyTrack.setTranslationX(0);skyTrack.setTranslationY(0);
        }
        private boolean ambientEligible() {
            return started && hasWindowFocus() && screenSaver==null && page.equals("home") && customFile==null
                && videoPlayer==null && motion() && prefs.getBoolean("ambient",true) && sky.scene!=null;
        }
        void syncAmbient() {
            if(ambientEligible()) {
                if(!ambientRunning){ambientRunning=true;lastAmbientTick=SystemClock.uptimeMillis();handler.postDelayed(ambientTick,400);}
            } else {
                pauseAmbient();
                if(!motion() || !prefs.getBoolean("ambient",true)) {
                    cloudX=0;cloudY=0;sky.drawSurface();
                }
            }
        }
        void pauseAmbient(){ambientRunning=false;handler.removeCallbacks(ambientTick);}
        /**
         * 桌面当前该显示哪一帧：视频帧挂上解码层，图片帧把那层拆干净再画场景面；
         * 一类都没勾（单张模式）就画 pref 里选中的那一张。前台没起来、屏保在放时不动解码器，
         * 也不留一个每秒吃掉 CPU 的播放器。
         */
        void syncFrame(){
            handler.removeCallbacks(focusRetry);
            WallItem item=wallpaperFrame();
            frame=item;
            if(item==null){focusTries=0;applied=null;frameLight=null;closeVideo();show(wallpaperStyle());applyCustom();scheduleCycle();return;}
            if(!item.video){
                focusTries=0;
                closeVideo();
                if(applied==null||!applied.key().equals(item.key())){applied=item;applyFramePhoto(item);}
                skips=0;scheduleCycle();
                return;
            }
            // 清晰度换档把这一条的缓存清掉了：直接跳下一帧，别抱着一个不存在的文件不放。
            if(item.file==null||!item.file.isFile()){advanceFrame();return;}
            if(videoBroken){advanceFrame();return;}
            frameLight=null; // 视频帧压在场景面之上，页面用色回到白字
            if(videoView==null){mountVideo();retryFrame();return;} // 表面建好的回调里再回来一次
            if(!videoView.getHolder().getSurface().isValid()){retryFrame();return;}
            boolean held=!started||isDestroyed()||screenSaver!=null||!hasWindowFocus()||!page.equals("home");
            if(held){
                pauseVideo();
                // 窗口焦点常比 onResume 晚到：这一次只会空跑，之后没人再叫 syncFrame，视频帧就干晾着。
                // 补几次短重试（只在回到前台时，屏保里不排），焦点一到就接上。
                if(started&&!isDestroyed()&&screenSaver==null&&page.equals("home")&&focusTries<20){focusTries++;handler.postDelayed(focusRetry,500L);}
                return;
            }
            focusTries=0;
            if(videoPlayer==null||!item.file.equals(videoFile)){skips=0;playVideoFile(item);return;}
            if(videoPrepared)try{if(!videoPlayer.isPlaying())videoPlayer.start();}catch(IllegalStateException ignored){}
        }
        /** held 分支的短重试：焦点晚到时不至于把视频帧晾到下一次有人碰桌面。 */
        private int focusTries;
        private final Runnable focusRetry=this::syncFrame;
        /** 图片帧：内置的重新画那一张场景，文件走照片那条管线（页面用色跟着明暗换）。 */
        private void applyFramePhoto(WallItem item){
            if(item.style<0){applyCustom();return;}
            frameLight=null;
            customFile=null;customScene=null;requestedStyle=-1; // 强制重建：requestedStyle 还等于上一张
            show(wallpaperStyle());
            light=themeLight();paintChrome();
        }
        /** 换帧的计时：图片按「壁纸轮播时间」排下一次，视频放完自己接下一帧，不排这条。 */
        void scheduleCycle(){
            handler.removeCallbacks(cycleTick);
            WallItem item=frame;
            if(item==null||item.video)return;
            if(!started||isDestroyed()||screenSaver!=null||!hasWindowFocus())return;
            handler.postDelayed(cycleTick,slideSeconds()*1000L);
        }
        /** 连着跳过几帧了：整批都放不出来就重拼（多半是文件被删了），免得绕圈把栈绕穿。 */
        private int skips;
        void advanceFrame(){
            if(++skips>=Math.max(1,wallpaperPool().size())){wpPool=null;skips=0;}
            cycleIndex++;syncFrame();
            pullVideos(); // 每换一帧看一眼剩余空间：告急就当场腾，不等半小时的节流
        }
        private final Runnable cycleTick=this::advanceFrame;
        /**
         * 视频帧挂不上时的重试和看门狗：表面没建好或还没有效时，这条路径上再没有别人会来叫 syncFrame，
         * 桌面就冻在这个既没画面也没计时器的帧上——几分钟后看着像"视频一条都不播"。
         * 每两秒再挂一次，三十秒还挂不上就跳帧重拼，让轮播先走别的帧。
         */
        private boolean videoWaiting;
        private final Runnable videoRetry=this::syncFrame;
        private final Runnable videoGiveUp=new Runnable(){public void run(){
            if(frame!=null&&frame.video&&videoPlayer==null){videoWaiting=false;wpPool=null;advanceFrame();}
        }};
        private void retryFrame(){
            handler.removeCallbacks(videoRetry);
            handler.postDelayed(videoRetry,2000L);
            if(videoWaiting)return;
            videoWaiting=true;
            handler.postDelayed(videoGiveUp,30000L);
        }
        private void stopFrameRetry(){
            videoWaiting=false;
            handler.removeCallbacks(videoRetry);
            handler.removeCallbacks(videoGiveUp);
        }
        void pauseVideo(){
            if(videoPlayer==null||!videoPrepared)return;
            try{if(videoPlayer.isPlaying())videoPlayer.pause();}catch(IllegalStateException ignored){}
        }
        /** 拆掉视频层和播放器：换到图片帧、解不了码、进屏保、或者应用要销毁时都走这里。 */
        void closeVideo(){
            stopFrameRetry();
            releasePlayer();
            if(videoView!=null){removeView(videoView);videoView=null;}
            videoName=null;videoFile=null;
        }
        private void mountVideo(){
            SurfaceView v=new SurfaceView(MainActivity.this);
            // 媒体覆盖层排在场景面之上、窗口之下，所以首页的字照常压在画面上；
            // 屏保那条 zOrderOnTop 的表面仍然盖过它。视频只在这层出现，尺寸从头到尾不变。
            v.setZOrderMediaOverlay(true);v.getHolder().setFormat(PixelFormat.OPAQUE);
            addView(v,new FrameLayout.LayoutParams(-1,-1));
            v.getHolder().addCallback(new SurfaceHolder.Callback(){
                @Override public void surfaceCreated(SurfaceHolder holder){if(videoView==v)syncFrame();}
                @Override public void surfaceChanged(SurfaceHolder holder,int format,int w,int h){}
                @Override public void surfaceDestroyed(SurfaceHolder holder){if(videoView==v)releasePlayer();}
            });
            videoView=v;
        }
        private void releasePlayer(){
            videoPrepared=false;
            if(videoPlayer==null)return;
            // 先摘引用再 release：正在销毁的播放器回调不许再影响新的一条。
            // release() 任何状态都合法；stop() 打在 prepareAsync 途中会回 -38 并触发 onError。
            MediaPlayer old=videoPlayer;videoPlayer=null;
            old.release();
            videoName=null;videoFile=null;
        }
        /** 放轮播里的这一条：壁纸不出声（屏保那条才有原声），放完把画面交回下一帧。 */
        private void playVideoFile(WallItem item){
            releasePlayer();
            try{
                final MediaPlayer player=new MediaPlayer();
                player.setAudioStreamType(AudioManager.STREAM_MUSIC);
                player.setVolume(0,0);
                player.setDataSource(item.file.getPath());
                player.setDisplay(videoView.getHolder());
                player.setOnPreparedListener(m->{
                    if(videoPlayer!=m)return;
                    videoPrepared=true;videoRetries=0;videoFailures=0;lastFailed=null;stopFrameRetry();
                    // 准备期间可能已经退到后台或进了屏保：那就先不起播，等回前台 syncFrame 再放。
                    if(!started||isDestroyed()||screenSaver!=null||!hasWindowFocus()||!page.equals("home"))return;
                    try{m.start();}catch(IllegalStateException ignored){}
                });
                player.setOnCompletionListener(m->{
                    if(videoPlayer!=m)return;
                    if(started&&screenSaver==null&&page.equals("home")&&hasWindowFocus()){
                        File done=videoFile;
                        advanceFrame();
                        // 切到备着的那条以后才删刚放完的：小空间机器靠这个循环换片，任何时刻盘上都有一条能放的。
                        // 换帧又选回这一条（库里只有两条时轮得回来）就不删，正在放的那条永远留着。
                        if(done!=null&&!done.equals(videoFile)&&WallSource.retirePlayed(MainActivity.this,done))pullVideos(true);
                    }else releasePlayer();
                });
                player.setOnErrorListener((m,what,extra)->{
                    if(videoPlayer!=m)return true;
                    android.util.Log.w("GrlcWall","video error what="+what+" extra="+extra);
                    onVideoError(what);
                    return true;
                });
                videoPlayer=player;videoName=item.label;videoFile=item.file;
                WallSource.notePlayed(MainActivity.this,item.file);
                player.prepareAsync();
            }catch(Exception e){
                android.util.Log.w("GrlcWall","video open failed",e);
                onVideoError(0);
            }
            syncAmbient();
        }
        /**
         * 报错分两种：-38 是状态错误（准备途中被 start/stop 打断），重挂这一条就好，不算解不了码；
         * 其余同一条连着失败三次，就只把这一条剔出这批——别的片子照放、清晰度不动，接着轮下一个；
         * 整批都放不出来才降一档（4K → 1080p HEVC → 1080p H.264，用户钉死 4K 时不降），
         * 降到底还不行才放弃视频这一类，重拼这批接着轮图片，并把原因写到设置那一行。
         */
        private void onVideoError(int what){
            File failed=videoFile; // releasePlayer 会清掉它，判「是不是同一条」得先留住
            closeVideo();
            wpPool=null; // 缓存文件名带着档位，换档之后这批得重拼
            if(what==-38&&videoRetries<2){videoRetries++;syncFrame();return;}
            videoFailures=failed!=null&&failed.equals(lastFailed)?videoFailures+1:1;
            lastFailed=failed;
            if(videoFailures<3){syncFrame();return;} // 先原样再挂两次，别为一次偶发错误换档
            videoFailures=0;lastFailed=null;
            // 只剔这一条：这条路没人放得出来时，别的片子照常轮，不因为一条坏片把整档降下去。
            if(failed!=null)badClips.add(failed.getPath());
            wpPool=null;
            if(anyPlayableClip()){syncFrame();return;}
            if(WallSource.stepDown(MainActivity.this)){
                syncFrame();
                pullVideos();
                if(page.equals("settings"))showPage("settings",false);
                return;
            }
            videoBroken=true;
            syncFrame();
            syncAmbient();
            if(page.equals("settings")&&overlay==null)showPage("settings",false);
        }
        /** 当前档位下还有没有没被放弃的片子：整批都放不出来，才轮到降档。 */
        private boolean anyPlayableClip(){
            for(String[] a:WallSource.cachedAerials(MainActivity.this))
                if(!badClips.contains(WallSource.aerialFile(MainActivity.this,a).getPath()))return true;
            return false;
        }
        /** The photo with the dark gradients that keep white text readable over it.
         *  RGB_565：整屏不透明底图，8888 要 9 MB、交叉淡入时新旧并存 18 MB；565 减半，渐变开抖动补色带。 */
        private Bitmap composePhoto(Bitmap source,int width,int height) {
            Bitmap result=Bitmap.createBitmap(width,height,Bitmap.Config.RGB_565);
            Canvas c=new Canvas(result);Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG|Paint.DITHER_FLAG);
            c.drawColor(0xFF080C14);
            if(source!=null)c.drawBitmap(source,null,new RectF(0,0,width,height),paint);
            int tint=0x080D18;
            paint.setShader(new LinearGradient(0,0,width*.88f,0,new int[]{0xA0000000|tint,0x30000000|tint,tint},new float[]{0,.5f,1},Shader.TileMode.CLAMP));c.drawRect(0,0,width,height,paint);
            paint.setShader(new LinearGradient(0,0,0,height,new int[]{0x40000000|tint,0x08000000|tint,0x88000000|tint,0xE8000000|tint},new float[]{0,.3f,.68f,1},Shader.TileMode.CLAMP));c.drawRect(0,0,width,height,paint);
            paint.setShader(null);
            return result;
        }
        /** 桌面重画一遍：轮播中就回到当前这一帧，单张模式就画 pref 里那一张。 */
        void update(){syncFrame();}
        /** Paints the phone photo into the surface, or puts the chosen built-in wallpaper back. */
        void applyCustom(){
            final File photo=customWallpaper();
            if(photo==null){
                if(customFile==null&&customScene==null)return;
                customFile=null;customScene=null;
                // The surfaces still hold the photo, so rebuild the chosen scene from its resources.
                requestedStyle=-1;show(wallpaperStyle());
                return;
            }
            if(photo.equals(customFile))return;
            customFile=photo;
            final int width=getResources().getDisplayMetrics().widthPixels+px(60);
            final int height=getResources().getDisplayMetrics().heightPixels+px(60);
            wallpaperLoader.execute(()->{
                final Bitmap decoded=decodePhoto(photo,1920,1080);
                final Bitmap scene=decoded==null?null:cropPhoto(decoded,width,height);
                if(decoded!=null)decoded.recycle();
                runOnUiThread(()->{
                    if(scene==null){
                        // Undecodable (the library row still shows it; the wallpaper just stays built-in).
                        if(!isDestroyed()&&photo.equals(customFile)){customFile=null;customScene=null;requestedStyle=-1;show(wallpaperStyle());}
                        return;
                    }
                    if(isDestroyed()||!photo.equals(customFile)){scene.recycle();return;}
                    customScene=scene;
                    drawCustom();
                    applyFrameLight(photo); // 轮播里每张的明暗不同，页面用色跟着这一张走
                });
            });
        }
        /** CENTER_CROP the photo onto a scene-sized bitmap (exactly the size the surfaces draw). RGB_565 同 composePhoto。 */
        private Bitmap cropPhoto(Bitmap source,int width,int height){
            Bitmap result=Bitmap.createBitmap(width,height,Bitmap.Config.RGB_565);
            Canvas c=new Canvas(result);c.drawColor(0xFF0B0B0D);
            Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
            float scale=Math.max(width/(float)source.getWidth(),height/(float)source.getHeight());
            float w=source.getWidth()*scale,h=source.getHeight()*scale;
            c.drawBitmap(source,null,new RectF((width-w)/2f,(height-h)/2f,(width+w)/2f,(height+h)/2f),paint);
            return result;
        }
        /** Drops the photo into the surface at once; nothing here resizes or hides it. */
        private void drawCustom(){
            if(sceneTransition!=null){sceneTransition.cancel();sceneTransition=null;}
            sky.previous=null;blend=1;
            // The built-in wallpaper's drift must not shift the photo that replaces it.
            cloudX=0;cloudY=0;
            sky.scene=customScene;
            sky.drawSurface();
            syncAmbient();
        }
        /** Decodes no smaller than maxWidth×maxHeight where the picture allows, so a 4000×3000 photo is
         *  decoded at 2000×1500 rather than 1000×750 and then blown back up to the panel size. */
        private Bitmap decodePhoto(File file,int maxWidth,int maxHeight){
            for(int attempt=0;attempt<2;attempt++){
                try{
                    BitmapFactory.Options probe=new BitmapFactory.Options();probe.inJustDecodeBounds=true;BitmapFactory.decodeFile(file.getPath(),probe);
                    int sample=1;
                    // Stop before the next halving would drop either side below the target: at most ~2× the
                    // panel on the long edge, never under it. Phones' 4000×3000 shots land at 2000×1500.
                    while(probe.outWidth/(sample*2)>=maxWidth&&probe.outHeight/(sample*2)>=maxHeight)sample*=2;
                    if(attempt>0)sample*=2;
                    BitmapFactory.Options options=new BitmapFactory.Options();
                    options.inSampleSize=Math.max(1,sample);
                    // A photo is opaque; RGB_565 halves the decode peak and the banding is invisible at panel size.
                    options.inPreferredConfig=Bitmap.Config.RGB_565;
                    Bitmap bitmap=BitmapFactory.decodeFile(file.getPath(),options);
                    if(bitmap!=null)return bitmap;
                }catch(RuntimeException ignored){}
            }
            return null;
        }
        /** The picker previews the built-in wallpapers on top, so the photo steps aside until it closes. */
        void restoreBuiltin(){
            if(customFile==null&&customScene==null)return;
            customFile=null;customScene=null;
            // Force the rebuild: requestedStyle already equals the saved one, and show() would early-out.
            requestedStyle=-1;show(wallpaperStyle());
        }
        /** Shows a wallpaper without saving it (the picker previews live). */
        void show(final int choice) {
            if(requestedStyle==choice)return;
            requestedStyle=choice;
            // 与 Surface 同尺寸（构造时的 ±px(30) 边距）：每帧 1:1 blit，不再带过滤放大。
            final int width=getResources().getDisplayMetrics().widthPixels+px(60);
            final int height=getResources().getDisplayMetrics().heightPixels+px(60);
            wallpaperLoader.execute(()-> {
                // 源图按合成目标取样、解成 RGB_565：合成完就丢，用不着全尺寸 ARGB_8888 的 9 MB。
                Bitmap photo=decodeResSampled(PHOTOS[Math.max(0,Math.min(PHOTOS.length-1,choice))],width,height);
                Bitmap back=composePhoto(photo,width,height);
                if(photo!=null)photo.recycle();
                runOnUiThread(()->{
                    if(isDestroyed() || requestedStyle!=choice || customFile!=null){back.recycle();return;}
                    if(sceneTransition!=null)sceneTransition.cancel();
                    sky.previous=sky.scene;sky.scene=back;
                    if(sky.previous!=null && motion()) {
                        sceneTransition=ValueAnimator.ofFloat(0,1);sceneTransition.setDuration(420);sceneTransition.setInterpolator(ease);
                        sceneTransition.addUpdateListener(a->{blend=(float)a.getAnimatedValue();sky.drawSurface();});
                        sceneTransition.addListener(new AnimatorListenerAdapter(){@Override public void onAnimationEnd(Animator a){sky.previous=null;blend=1;sky.drawSurface();}});
                        sceneTransition.start();
                    } else {sky.previous=null;blend=1;sky.drawSurface();}
                    syncAmbient();
                });
            });
        }
        private final class SceneLayer extends SurfaceView implements SurfaceHolder.Callback {
            volatile Bitmap scene,previous;
            final java.util.concurrent.atomic.AtomicBoolean drawPending=new java.util.concurrent.atomic.AtomicBoolean();
            final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
            final RectF bounds=new RectF();
            SceneLayer() {
                super(MainActivity.this);
                getHolder().addCallback(this);
            }
            @Override public void surfaceCreated(SurfaceHolder holder){drawSurface();}
            @Override public void surfaceChanged(SurfaceHolder holder,int format,int w,int h){drawSurface();}
            @Override public void surfaceDestroyed(SurfaceHolder holder){animate().cancel();}
            void drawSurface() {
                if(!drawPending.compareAndSet(false,true))return;
                surfaceHandler.post(()->{try{drawSurfaceNow();}finally{drawPending.set(false);}});
            }
            void drawSurfaceNow() {
                if(!getHolder().getSurface().isValid())return;
                Canvas c=null;
                try {
                    c=Build.VERSION.SDK_INT>=26?getHolder().lockHardwareCanvas():getHolder().lockCanvas();if(c==null)return;
                    c.drawColor(0xFF080C14,PorterDuff.Mode.SRC);
                    c.translate(cloudX,cloudY);
                    // The surface is larger than the screen by the drift margin, so the same crop always fits.
                    bounds.set(0,0,c.getWidth(),getResources().getDisplayMetrics().heightPixels+px(60));
                    if(previous!=null && blend<1) {
                        paint.setAlpha(Math.round(255*(1-blend)));c.drawBitmap(previous,null,bounds,paint);
                        paint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.ADD));paint.setAlpha(Math.round(255*blend));
                    }
                    if(scene!=null)c.drawBitmap(scene,null,bounds,paint);
                    paint.setXfermode(null);paint.setAlpha(255);
                    drawnX=cloudX;drawnY=cloudY;
                } catch(IllegalStateException|IllegalArgumentException ignored){/* Surface may disappear while the TV sleeps. */}
                finally{if(c!=null)try{getHolder().unlockCanvasAndPost(c);}catch(RuntimeException ignored){}}
            }
        }
    }
    static final String[] WALLPAPERS={"滇池王家堆湿地","银河","沙溪"};
    static final int[] PHOTOS={R.drawable.dc_wjdsd,R.drawable.wp_milkyway,R.drawable.wp_shaxi};
    static final class App {String pkg,label,description,tag;Bitmap icon;int color;}
    private int colorFor(String pkg) {
        if(pkg.contains("youtube.tv"))return 0xFFF6F5F5;
        if(pkg.contains("netflix"))return 0xFF141414;
        if(pkg.contains("soundcloud"))return 0xFFFF6900;
        if(pkg.contains("ted.android"))return 0xFFF5F5F5;
        if(pkg.contains("phlox"))return 0xFF304B6C;
        if(pkg.contains("stream.tv"))return 0xFF265EAF;
        if(pkg.contains("tvmusic"))return 0xFF26131B;
        if(pkg.contains("amazon"))return 0xFF142C3E;
        return 0xFF293341;
    }
    private String tagFor(String pkg) {
        if(pkg.contains("youtube.tv"))return "按你的方式观看";
        if(pkg.contains("netflix"))return "好故事时间";
        if(pkg.contains("soundcloud")||pkg.contains("tvmusic"))return "今晚的声音";
        if(pkg.contains("ted.android"))return "值得探索的想法";
        if(pkg.contains("phlox"))return "通往世界的窗口";
        return "你的空间";
    }
    private String descriptionFor(String pkg) {
        if(pkg.contains("youtube.tv"))return "喜欢的创作者，新的发现，更大的屏幕。";
        if(pkg.contains("netflix"))return "精彩故事，更美好的夜晚。";
        if(pkg.contains("soundcloud"))return "找到你的声音，设定此刻的氛围。";
        if(pkg.contains("tvmusic"))return "你喜爱的艺术家，你此刻的心情。";
        if(pkg.contains("ted.android"))return "新的视角可以改变一切。";
        if(pkg.contains("phlox"))return "窝在沙发里浏览网络。";
        if(pkg.contains("disney"))return "适合每个年龄的故事，都在这里。";
        if(pkg.contains("spotify"))return "用大音箱听你的音乐和播客。";
        if(pkg.contains("amazon"))return "为下一个美好夜晚准备的电影和剧集。";
        return null;
    }
}
