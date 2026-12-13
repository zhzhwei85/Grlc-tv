package cn.grlctv.yn;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import java.io.InputStream;
import java.net.InetAddress;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.json.JSONArray;
import org.json.JSONObject;

final class LanBackend implements UploadServer.Listener, UploadServer.ControlApi, UploadServer.DlnaApi {
    private static final String HOUSE_CONTROL = "dev.housecontrol.tv";
    private final Context context;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final DlnaRenderer dlna;
    private final Map<String, ArrayDeque<Long>> rate = new HashMap<>();
    private final Map<String, ArrayDeque<Long>> configureRate = new HashMap<>();
    private ExecutorService transfers = Executors.newSingleThreadExecutor();
    private final Map<String, TransferJob> transferJobs = new HashMap<>();
    private LanSettings lanSettings;
    private UploadServer server;
    private ArrayList<JSONObject> appCache = new ArrayList<>();
    private long appsAt;
    private long inputsAt;
    private int inputsCount = -1;

    LanBackend(Context context) {
        this.context = context.getApplicationContext();
        this.prefs = LanPreferences.prefs(this.context);
        this.dlna = new DlnaRenderer(this.context, 8089);
    }

    boolean startServer() {
        if (server != null) return true;
        if (transfers.isShutdown()) transfers = Executors.newSingleThreadExecutor();
        if (lanSettings == null) lanSettings = new LanSettings(context, prefs, this);
        UploadServer candidate = new UploadServer(context, 8089, this, lanSettings, this, this);
        if (!candidate.start()) return false;
        server = candidate;
        syncDlna();
        return true;
    }

    void stopServer() {
        if (dlna != null) dlna.stop();
        if (server != null) server.stop();
        server = null;
        // 只拒绝新任务，不中断已经在复制的文件：SafStore.transfer 遇中断会抛错并留下半截文件。
        // 队列里的任务跑完后线程自然退出；下一次 startServer() 会重建线程池。
        transfers.shutdown();
        SafStore.abortAllUploads();
    }

    boolean serverRunning() { return server != null; }

    void syncDlna() {
        if (dlna == null) return;
        if (LanPreferences.dlna(context) && server != null) dlna.start();
        else dlna.stop();
    }

    @Override public void onSaved(MediaLibrary.Item item) {
        MediaLibrary.recordTaken(context, item);
        context.sendBroadcast(send(LanService.ACTION_MEDIA));
    }

    @Override public void onError(String message) {
        if (message != null) context.sendBroadcast(send(LanService.ACTION_MEDIA_ERROR).putExtra(LanService.EXTRA_MESSAGE, message));
    }

    @Override public void onSettingsSaved(HashSet<String> keys) {
        context.sendBroadcast(send(LanService.ACTION_SETTINGS).putExtra(LanService.EXTRA_KEYS, keys.toArray(new String[0])));
    }

    private Intent send(String action) {
        return new Intent(action).setPackage(context.getPackageName());
    }


    @Override public byte[] qr(String name) {
        if (!name.equals("qr_wx_pay") && !name.equals("qr_ali_pay") && !name.equals("qr_wx_tip")) return null;
        int id = context.getResources().getIdentifier(name, "drawable", context.getPackageName());
        if (id == 0) return null;
        try (InputStream in = context.getResources().openRawResource(id); java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) >= 0) out.write(buffer, 0, n);
            return out.toByteArray();
        } catch (Exception ignored) { return null; }
    }

    @Override public boolean houseAvailable() {
        try { return context.getPackageManager().getApplicationInfo(HOUSE_CONTROL, 0).enabled; }
        catch (PackageManager.NameNotFoundException ignored) { return false; }
    }

    @Override public boolean inputsAvailable() {
        long now = System.currentTimeMillis();
        if (inputsCount < 0 || now - inputsAt > 30000) {
            inputsAt = now;
            inputsCount = InputsWidget.list(context).size();
        }
        return inputsCount > 0;
    }

    @Override public boolean appInstalled(String packageName) {
        if (packageName == null || packageName.isEmpty()) return false;
        try { context.getPackageManager().getApplicationInfo(packageName, 0); return true; }
        catch (PackageManager.NameNotFoundException ignored) { return false; }
    }

    @Override public boolean sceneValid(String scene) {
        if (scene == null || scene.isEmpty() || scene.length() > 64) return false;
        try {
            JSONObject home = new JSONObject(HouseWidgets.lastSnapshot);
            JSONObject plan = home.optJSONObject("plan");
            JSONArray scenes = plan == null ? null : plan.optJSONArray("scenes");
            if (scenes != null) for (int i = 0; i < scenes.length(); i++)
                if (scene.equals(scenes.optJSONObject(i).optString("id"))) return true;
        } catch (Exception ignored) {}
        return false;
    }

    @Override public JSONObject options(String kind, String query) {
        JSONObject out = new JSONObject();
        JSONArray items = new JSONArray();
        try {
            if (kind.equals("city") || kind.equals("city2")) {
                for (Cities.City city : Cities.search(context, query, 0))
                    items.put(new JSONObject().put("id", city.id).put("label", city.name + " · " + city.subtitle()));
                out.put("items", items);
            } else if (kind.equals("app")) {
                String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
                for (JSONObject app : apps()) {
                    String label = app.optString("label").toLowerCase(Locale.ROOT);
                    String pkg = app.optString("id").toLowerCase(Locale.ROOT);
                    if (q.isEmpty() || label.contains(q) || pkg.contains(q)) {
                        items.put(app);
                        if (items.length() >= 120) break;
                    }
                }
                out.put("items", items);
            } else if (kind.equals("scenes")) {
                JSONArray all = new JSONArray();
                for (JSONObject app : apps()) all.put(app);
                out.put("scenes", scenes()).put("apps", all);
            } else if (kind.equals("holidays")) {
                java.util.Calendar now = java.util.Calendar.getInstance();
                java.util.Calendar end = (java.util.Calendar) now.clone();
                end.add(java.util.Calendar.MONTH, 3);
                int span = 0;
                for (java.util.Calendar c = (java.util.Calendar) now.clone(); c.before(end); c.add(java.util.Calendar.DAY_OF_MONTH, 1)) span++;
                for (String[] day : MainActivity.upcomingHolidays(span))
                    if (!day[2].isEmpty()) items.put(new JSONObject().put("date", day[0]).put("weekday", day[1]).put("name", day[2]));
                out.put("items", items).put("note", "未来三个日历月 · 农历与伊斯兰历按本机系统日历换算，可能相差一天");
            }
        } catch (Exception ignored) {}
        return out;
    }

    private ArrayList<JSONObject> apps() {
        long now = System.currentTimeMillis();
        if (!appCache.isEmpty() && now - appsAt < 30000) return new ArrayList<>(appCache);
        ArrayList<JSONObject> found = new ArrayList<>();
        PackageManager pm = context.getPackageManager();
        HashSet<String> seen = new HashSet<>();
        for (String category : new String[]{android.content.Intent.CATEGORY_LEANBACK_LAUNCHER, android.content.Intent.CATEGORY_LAUNCHER}) {
            android.content.Intent query = new android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(category);
            for (android.content.pm.ResolveInfo info : pm.queryIntentActivities(query, 0)) {
                String pkg = info.activityInfo.packageName;
                if (pkg.equals(context.getPackageName()) || java.util.Arrays.asList(MainActivity.STOCK_HOMES).contains(pkg) || !seen.add(pkg)) continue;
                if (pm.getLaunchIntentForPackage(pkg) == null && pm.getLeanbackLaunchIntentForPackage(pkg) == null) continue;
                try { found.add(new JSONObject().put("id", pkg).put("label", info.loadLabel(pm).toString())); }
                catch (Exception ignored) {}
            }
        }
        Collections.sort(found, (a, b) -> a.optString("label").compareToIgnoreCase(b.optString("label")));
        appCache = found;
        appsAt = now;
        return new ArrayList<>(found);
    }

    private JSONArray scenes() {
        JSONArray out = new JSONArray();
        if (!houseAvailable()) return out;
        try {
            JSONObject home = new JSONObject(HouseWidgets.lastSnapshot);
            JSONObject plan = home.optJSONObject("plan");
            JSONArray list = plan == null ? null : plan.optJSONArray("scenes");
            if (list != null) for (int i = 0; i < list.length(); i++) {
                JSONObject scene = list.optJSONObject(i);
                if (scene != null && !scene.optString("id").isEmpty())
                    out.put(new JSONObject().put("id", scene.optString("id")).put("label", scene.optString("name")));
            }
        } catch (Exception ignored) {}
        return out;
    }

    @Override public JSONObject status() {
        JSONObject out = new JSONObject();
        try {
            JSONObject wallpapers = new JSONObject().put("builtin", MainActivity.WALLPAPERS.length)
                .put("mine", MediaLibrary.items(context).size()).put("online", WallSource.bingCount(context))
                .put("video", WallSource.cachedAerials(context).size());
            JSONArray downloaded = new JSONArray(), hidden = new JSONArray();
            for (String[] clip : WallSource.cachedAerials(context)) downloaded.put(clip(clip));
            for (String[] clip : WallSource.hiddenAerials(context)) hidden.put(clip(clip));
            int count = WallSource.cachedAerials(context).size();
            JSONObject cache = new JSONObject().put("downloaded", downloaded).put("hidden", hidden)
                .put("bytes", WallSource.cachedBytes(context)).put("cap", WallSource.capText(context))
                .put("summary", count == 0 ? "无缓存" : count + " 条 · " + space(WallSource.cachedBytes(context)))
                .put("off", WallSource.videoOff(context));
            long free = WallSource.freeBytes(context), total = WallSource.totalBytes(context);
            JSONObject storage = new JSONObject().put("free", free).put("total", total)
                .put("small", WallSource.smallFlash(context)).put("summary", "剩余 " + space(free) + " / " + space(total));
            JSONObject about = new JSONObject().put("version", version()).put("author", about("author"))
                .put("description", "脱岗TV是为Android TV设计的简洁电视桌面应用，没有广告，隐私保护，所有设置都留在这台电视机上。");
            out.put("wallpapers", wallpapers).put("cache", cache).put("storage", storage).put("about", about);
        } catch (Exception ignored) {}
        return out;
    }

    private JSONObject clip(String[] value) {
        JSONObject out = new JSONObject();
        try { out.put("id", value[1]).put("title", value[0]).put("bytes", WallSource.aerialFile(context, value).length()); }
        catch (Exception ignored) {}
        return out;
    }

    private String[] clipById(String id) {
        if (id == null) return null;
        for (String[] clip : WallSource.AERIALS) if (id.equals(clip[1])) return clip;
        return null;
    }

    @Override public LanSettings.ActionResult perform(String action, String id, boolean permanent) {
        LanSettings.ActionResult result = new LanSettings.ActionResult();
        result.ok = true;
        try {
            if (action.equals("clear_cache")) {
                long freed = WallSource.clearAerials(context);
                SettingSchema.edit(prefs).putLong("vid_try", System.currentTimeMillis()).apply();
                result.message = freed <= 0 ? "本来就没有缓存文件。" : "已清空 " + space(freed) + "。网络视频开启时，五分钟后的下一轮会重新补一条。";
            } else {
                String[] selected = clipById(id);
                if (selected == null) { result.ok = false; result.error = "没有找到这个视频。"; return result; }
                if (action.equals("restore_video")) {
                    WallSource.showAerial(context, selected);
                    result.message = "已恢复「" + selected[0] + "」，之后会按正常规则下载。";
                } else {
                    if (permanent) WallSource.hideAerial(context, selected);
                    boolean gone = WallSource.deleteAerial(context, selected);
                    if (!gone && !permanent) { result.ok = false; result.error = "没能删掉「" + selected[0] + "」，文件可能正被占用，请稍后再试。"; return result; }
                    result.message = permanent ? "已永久移除「" + selected[0] + "」。" : "已删除「" + selected[0] + "」，之后可能再次下载。";
                }
            }
            context.sendBroadcast(send(LanService.ACTION_CACHE).putExtra("action",action).putExtra("id",id));
        } catch (Exception ignored) { result.ok = false; result.error = "操作没有完成，请稍后重试。"; }
        return result;
    }

    private String version() {
        try { return context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName; }
        catch (PackageManager.NameNotFoundException ignored) { return ""; }
    }

    private String about(String key) {
        try (java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(
                context.getResources().openRawResource(R.raw.about), java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (!line.isEmpty() && !line.startsWith("#") && line.startsWith(key + "=")) return line.substring(key.length() + 1);
            }
        } catch (Exception ignored) {}
        return "";
    }

    private static String space(long bytes) {
        if (bytes >= (1L << 30)) return String.format(Locale.US, "%.1f GB", bytes / 1073741824f);
        return Math.max(0, bytes / (1L << 20)) + " MB";
    }

    @Override public JSONObject state() {
        JSONObject out = new JSONObject();
        try {
            String ip = Net.localIp(context);
            JSONObject file = SafStore.status(context);
            JSONObject cast = dlna == null ? new JSONObject() : dlna.state();
            cast.put("requests", UploadServer.dlnaTrace());
            out.put("ok", true).put("service", LanService.isRunning()).put("background", LanPreferences.background(context))
                .put("controlEnabled", LanPreferences.control(context)).put("appReady", ControlBus.ready())
                .put("accessibility", TvAccessibilityService.available())
                .put("accessibilitySettingsAvailable", TvAccessibilityService.settingsAvailable(context))
                .put("screenMirror", ScreenMirrorService.running())
                .put("screenMirrorSupported", ScreenMirrorService.supported(context))
                .put("file", file)
                .put("dlnaEnabled", LanPreferences.dlna(context)).put("dlna", cast)
                .put("address", ip == null ? "" : "http://" + ip + ":8089").put("port", 8089);
        } catch (Exception ignored) {}
        return out;
    }

    @Override public JSONObject action(JSONObject request, InetAddress client) {
        JSONObject out = new JSONObject();
        try {
            String action = request.optString("action");
            String scope = request.optString("scope", "app");
            if (scope.equals("configure")) {
                if (!allowConfig(client == null ? "unknown" : client.getHostAddress())) return fail(out, "授权操作太频繁，请稍候。");
                if (action.equals("background")) {
                    boolean enabled = request.optBoolean("enabled");
                    LanPreferences.set(context, LanPreferences.BACKGROUND, enabled);
                    if (enabled) LanService.start(context); else if (!ControlBus.ready()) main.postDelayed(() -> LanService.pause(context), 500);
                } else if (action.equals("control")) {
                    LanPreferences.set(context, LanPreferences.CONTROL, request.optBoolean("enabled"));
                } else if (action.equals("dlna")) {
                    LanPreferences.set(context, LanPreferences.DLNA, request.optBoolean("enabled"));
                    syncDlna();
                } else if (action.equals("file_write")) {
                    boolean enabled=request.optBoolean("enabled");
                    if(enabled){
                        JSONObject file=SafStore.status(context);
                        if(!file.optBoolean("authorized")||!file.optBoolean("writable"))
                            return fail(out,"请先选择接收目录并允许写入。");
                    }
                    LanPreferences.set(context, LanPreferences.FILE_WRITE, enabled);
                } else if (action.equals("choose_tree") || action.equals("accessibility")
                        || action.equals("screen_mirror_start") || action.equals("screen_mirror_stop")) {
                    return ControlBus.execute(context, request);
                } else return fail(out, "不支持的配置操作。");
                context.sendBroadcast(send(LanService.ACTION_STATE));
                return new JSONObject().put("ok", true);
            }
            if (!LanPreferences.control(context)) return fail(out, "网页遥控未在电视端开启。");
            if (!allow(client == null ? "unknown" : client.getHostAddress())) return fail(out, "操作太频繁，请稍候。");
            if (scope.equals("global")) {
                if (!TvAccessibilityService.available()) return fail(out, "请先在电视端启用脱岗TV的无障碍服务。");
                return TvAccessibilityService.perform(request);
            }
            if (scope.equals("dlna")) {
                if (!LanPreferences.dlna(context)) return fail(out, "DLNA 媒体接收未在电视端开启。");
                if (action.equals("play")) DlnaPlayback.play();
                else if (action.equals("pause")) DlnaPlayback.pause();
                else if (action.equals("stop")) dlna.stopPlayback();
                else if (action.equals("seek")) DlnaPlayback.seek(request.optLong("position", 0));
                else if (action.equals("volume")) DlnaPlayback.setVolume((int) request.optDouble("volume", 50));
                else if (action.equals("mute")) DlnaPlayback.setMute(request.optBoolean("muted", false));
                else return fail(out, "不支持的操作。");
                return new JSONObject().put("ok", true);
            }
            if (!scope.equals("app")) return fail(out, "控制范围不正确。");
            boolean allowed = action.equals("page.home") || action.equals("page.apps") || action.equals("page.settings")
                || action.equals("page.media") || action.equals("nav.up") || action.equals("nav.down")
                || action.equals("nav.left") || action.equals("nav.right") || action.equals("nav.select")
                || action.equals("nav.back") || action.equals("nav.menu") || action.equals("touch.tap")
                || action.equals("touch.swipe");
            if (!allowed) return fail(out, "不支持的操作。");
            return ControlBus.execute(context, request);
        } catch (Exception ignored) { return fail(out, "操作格式不正确。"); }
    }

    private boolean allowConfig(String address) {
        long now = System.currentTimeMillis();
        synchronized (configureRate) {
            if (configureRate.size() > 64) configureRate.clear();
            ArrayDeque<Long> times = configureRate.get(address);
            if (times == null) { times = new ArrayDeque<>(); configureRate.put(address, times); }
            while (!times.isEmpty() && now - times.peekFirst() > 10000) times.removeFirst();
            if (times.size() >= 3) return false;
            times.addLast(now);
            return true;
        }
    }

    private boolean allow(String address) {
        long now = System.currentTimeMillis();
        synchronized (rate) {
            if (rate.size() > 64) rate.clear();
            ArrayDeque<Long> times = rate.get(address);
            if (times == null) { times = new ArrayDeque<>(); rate.put(address, times); }
            while (!times.isEmpty() && now - times.peekFirst() > 10000) times.removeFirst();
            if (times.size() >= 120) return false;
            times.addLast(now);
            return true;
        }
    }

    private static JSONObject fail(JSONObject out, String message) {
        try { out.put("ok", false).put("error", message); } catch (Exception ignored) {}
        return out;
    }

    @Override public byte[] frame() { return ScreenMirrorService.frame(); }

    @Override public JSONObject roots() { return SafStore.roots(context); }

    @Override public JSONObject receiveTree(String handle) { return SafStore.receiveTree(context, handle); }

    @Override public SafStore.ContentResult content(String handle) { return SafStore.openContent(context, handle); }

    @Override public JSONObject transfer(JSONArray sources, String destination, String mode) {
        return transfer(sources,destination,mode,null);
    }

    public JSONObject transfer(JSONArray sources,String destination,String mode,JSONObject choices) {
        if (!LanPreferences.fileWrite(context)) return fail(new JSONObject(), "denied: 文件写入未在电视端开启。");
        return SafStore.transfer(context,sources,destination,mode,choices,null);
    }

    @Override public JSONObject conflicts(JSONArray sources,String destination) {
        if (!LanPreferences.fileWrite(context)) return fail(new JSONObject(),"denied: 文件写入未在电视端开启。");
        return SafStore.checkConflicts(context,sources,destination);
    }

    @Override public JSONObject transferStart(final JSONArray sources,final String destination,final String mode,
                                               final JSONObject choices) {
        if (!LanPreferences.fileWrite(context)) return fail(new JSONObject(),"denied: 文件写入未在电视端开启。");
        if (sources==null||sources.length()==0||sources.length()>100
                ||(!mode.equals("copy")&&!mode.equals("move")))return fail(new JSONObject(),"invalid");
        final String id=UUID.randomUUID().toString();
        final TransferJob job=new TransferJob();
        synchronized(transferJobs){
            while(transferJobs.size()>=32){
                String oldest=null;
                for(Map.Entry<String,TransferJob> entry:transferJobs.entrySet())
                    if(entry.getValue().future!=null&&entry.getValue().future.isDone()
                            &&(oldest==null||entry.getValue().created<transferJobs.get(oldest).created))oldest=entry.getKey();
                if(oldest==null)return fail(new JSONObject(),"busy: 已有传输任务正在进行。");
                transferJobs.remove(oldest);
            }
            transferJobs.put(id,job);
        }
        job.future=transfers.submit(new Runnable(){
            @Override public void run(){
                try{
                    JSONObject result=SafStore.transfer(context,sources,destination,mode,choices,new SafStore.TransferProgress(){
                        @Override public void onFile(String handle,int index,int count){
                            synchronized(job){job.fileIndex=index;job.fileCount=count;job.copied=0;job.total=0;}
                        }
                        @Override public void onProgress(long copied,long total){
                            synchronized(job){job.copied=copied;job.total=total;}
                        }
                    });
                    synchronized(job){job.done=true;job.result=result;}
                }catch(RuntimeException e){
                    synchronized(job){job.done=true;job.result=fail(new JSONObject(),"io");}
                }
            }
        });
        return result(id,"running");
    }

    JSONObject transferNotification() {
        TransferJob active=null;
        synchronized(transferJobs){
            for(TransferJob job:transferJobs.values())
                if(!job.done&&(active==null||job.created<active.created))active=job;
        }
        if(active==null)return null;
        synchronized(active){
            try{return new JSONObject().put("fileIndex",active.fileIndex).put("fileCount",active.fileCount)
                    .put("copied",active.copied).put("total",active.total);}
            catch(Exception ignored){return null;}
        }
    }

    private static JSONObject result(String id,String state){
        try{return new JSONObject().put("ok",true).put("id",id).put("state",state);}
        catch(Exception ignored){return fail(new JSONObject(),"io");}
    }

    @Override public JSONObject transferStatus(String id) {
        TransferJob job;
        synchronized(transferJobs){job=transferJobs.get(id);}
        if(job==null)return fail(new JSONObject(),"not found");
        synchronized(job){
            JSONObject out=new JSONObject();
            try{
                if(job.result!=null)out=new JSONObject(job.result.toString());
                out.put("ok",true).put("id",id).put("state",job.done?"done":"running")
                        .put("fileIndex",job.fileIndex).put("fileCount",job.fileCount)
                        .put("copied",job.copied).put("total",job.total);
            }catch(Exception ignored){}
            return out;
        }
    }

    @Override public JSONObject play(final String handle) {
        final SafStore.PlaybackTarget target=SafStore.playback(context,handle);
        if(target==null)return fail(new JSONObject(),"invalid: 无法打开该文件。");
        if(!main.post(new Runnable(){@Override public void run(){
            try{
                Intent intent=new Intent(context,PlayFileActivity.class);
                if(target.file!=null)intent.putExtra("path",target.file.getAbsolutePath());
                else intent.putExtra("uri",target.uri.toString());
                intent.putExtra("name",target.name).putExtra("mime",target.mime);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TOP);
                context.startActivity(intent);
            }catch(RuntimeException ignored){}
        }}))return fail(new JSONObject(),"io: 无法启动播放器。");
        try{return new JSONObject().put("ok",true).put("name",target.name);}catch(Exception ignored){return fail(new JSONObject(),"io");}
    }

    private static final class TransferJob {
        boolean done;
        int fileIndex,fileCount;
        long copied,total,created=System.currentTimeMillis();
        Future<?> future;
        JSONObject result;
    }

    @Override public JSONObject list(String dir) { return SafStore.list(context, dir); }

    @Override public JSONObject mkdir(String dir, String name) {
        if (!LanPreferences.fileWrite(context)) return fail(new JSONObject(), "文件写入未在电视端开启。");
        return SafStore.mkdir(context, dir, name);
    }

    @Override public JSONObject delete(String handle) {
        if (!LanPreferences.fileWrite(context)) return fail(new JSONObject(), "denied: 文件写入未在电视端开启。");
        return SafStore.delete(context, handle);
    }

    @Override public JSONObject upload(String dir, String name, InputStream input, long length) {
        if (!LanPreferences.fileWrite(context)) return fail(new JSONObject(), "denied: 文件写入未在电视端开启。");
        try { return SafStore.upload(context, dir, name, input, length); }
        catch (RuntimeException ignored) { return fail(new JSONObject(), "io: 文件写入失败。"); }
    }

    @Override public JSONObject uploadStart(String id, String dir, String name, long length) {
        if (!LanPreferences.fileWrite(context)) return fail(new JSONObject(), "denied: 文件写入未在电视端开启。");
        return SafStore.startUpload(context, id, dir, name, length);
    }

    @Override public JSONObject uploadChunk(String id, long offset, InputStream input, long length) {
        if (!LanPreferences.fileWrite(context)) return fail(new JSONObject(), "denied: 文件写入未在电视端开启。");
        return SafStore.appendUpload(context, id, offset, input, length);
    }

    @Override public JSONObject uploadStatus(String id) { return SafStore.uploadStatus(id); }

    @Override public JSONObject uploadFinish(String id) {
        if (!LanPreferences.fileWrite(context)) return fail(new JSONObject(), "denied: 文件写入未在电视端开启。");
        return SafStore.finishUpload(context, id);
    }

    @Override public JSONObject uploadAbort(String id) { return SafStore.abortUpload(id); }

    @Override public boolean active() { return dlna != null && dlna.active(); }
    @Override public String description(String host) { return dlna == null ? null : dlna.description(host); }
    @Override public byte[] icon() { return dlna == null ? null : dlna.icon(); }
    @Override public String scpd(String service) { return dlna == null ? null : dlna.scpd(service); }
    @Override public UploadServer.DlnaResponse control(String service, String soapAction, String body) {
        return dlna == null ? new UploadServer.DlnaResponse() : dlna.control(service, soapAction, body);
    }
    @Override public String subscribe(String service, String callback, String timeout) { return dlna == null ? null : dlna.subscribe(service, callback, timeout); }
    @Override public void unsubscribe(String sid) { if (dlna != null) dlna.unsubscribe(sid); }
}
