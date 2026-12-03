package cn.grlctv.yn;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.StatFs;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.List;
import java.util.Set;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.json.JSONArray;
import org.json.JSONObject;

/** 网上壁纸（必应每日）与网络视频（慢风景短片）的拉取与缓存。 */
public class WallSource {

    /** 每页最多八张（必应接口对 n 的支持上限），翻页取到接口能给的全部历史。 */
    private static final String BING_API="https://www.bing.com/HPImageArchive.aspx?format=js&idx=%d&n=8&mkt=zh-CN";
    public static final String BING_BASE="https://www.bing.com";
    /** 盘上最多留几张必应图：接口去重后最多就 15 天，按真实上限设，显示与缓存一致。 */
    public static final int BING_KEEP=15;

    /**
     * 精选慢风景 18 条。地址逐字抄自 Apple 官方清单 resources-16.tar，八列依次是
     * 名字 / id / 1080p H.264 / 4K HEVC / 前两者体积 / 1080p HEVC / 它的体积。
     * 体积是 2026-11-11 逐条 HEAD 量的 MB 数（向上取整），只做预筛，真正把关的是下载时的响应头。
     * 末尾两条是清单里最小的，给只剩几十 MB 的盒子留一张能打的牌。
     * 名字对齐官方 zh_CN 描述；夏威夷按作者要求去掉。手拼词干会拼出 404，所以只抄清单。
     */
    public static final String[][] AERIALS={
        {"纽约","n003","https://sylvan.apple.com/Videos/comp_N003_C006_PS_v01_SDR_PS_20180925_SDR_2K_AVC.mov","https://sylvan.apple.com/Aerials/2x/Videos/comp_N003_C006_PS_v01_SDR_PS_20180925_SDR_4K_HEVC.mov","178","239","https://sylvan.apple.com/Aerials/2x/Videos/comp_N003_C006_PS_v01_SDR_PS_20180925_SDR_2K_HEVC.mov","119"},
        {"伦敦","l004","https://sylvan.apple.com/Videos/comp_L004_C011_PS_v01_SDR_PS_20180925_SDR_2K_AVC.mov","https://sylvan.apple.com/Aerials/2x/Videos/comp_L004_C011_PS_v01_SDR_PS_20180925_SDR_4K_HEVC.mov","247","333","https://sylvan.apple.com/Aerials/2x/Videos/comp_L004_C011_PS_v01_SDR_PS_20180925_SDR_2K_HEVC.mov","167"},
        {"冰岛冰川","i003","https://sylvan.apple.com/Videos/I003_C004_SDR_2K_AVC.mov","https://sylvan.apple.com/Aerials/2x/Videos/I003_C004_SDR_4K_HEVC.mov","1111","1322","https://sylvan.apple.com/Aerials/2x/Videos/I003_C004_SDR_2K_HEVC.mov","668"},
        {"旧金山","a013","https://sylvan.apple.com/Videos/comp_A013_C012_0122D6_CC_v01_SDR_PS_FINAL_20180709_SDR_2K_AVC.mov","https://sylvan.apple.com/Aerials/2x/Videos/comp_A013_C012_0122D6_CC_v01_SDR_PS_FINAL_20180709_SDR_4K_HEVC.mov","227","300","https://sylvan.apple.com/Aerials/2x/Videos/comp_A013_C012_0122D6_CC_v01_SDR_PS_FINAL_20180709_SDR_2K_HEVC.mov","154"},
        {"洛杉矶","la008","https://sylvan.apple.com/Videos/comp_LA_A008_C004_ALTB_ED_FROM_FLAME_RETIME_v46_SDR_PS_20180917_SDR_2K_AVC.mov","https://sylvan.apple.com/Aerials/2x/Videos/comp_LA_A008_C004_ALTB_ED_FROM_FLAME_RETIME_v46_SDR_PS_20180917_SDR_4K_HEVC.mov","591","786","https://sylvan.apple.com/Aerials/2x/Videos/comp_LA_A008_C004_ALTB_ED_FROM_FLAME_RETIME_v46_SDR_PS_20180917_SDR_2K_HEVC.mov","392"},
        {"迪拜","db011","https://sylvan.apple.com/Videos/comp_DB_D011_C010_PSNK_DENOISE_v19_SDR_PS_20180914_SDR_2K_AVC.mov","https://sylvan.apple.com/Aerials/2x/Videos/comp_DB_D011_C010_PSNK_DENOISE_v19_SDR_PS_20180914_SDR_4K_HEVC.mov","265","355","https://sylvan.apple.com/Aerials/2x/Videos/comp_DB_D011_C010_PSNK_DENOISE_v19_SDR_PS_20180914_SDR_2K_HEVC.mov","180"},
        {"香港","hk005","https://sylvan.apple.com/Videos/comp_HK_B005_C011_PSNK_v16_SDR_PS_20180914_SDR_2K_AVC.mov","https://sylvan.apple.com/Aerials/2x/Videos/comp_HK_B005_C011_PSNK_v16_SDR_PS_20180914_SDR_4K_HEVC.mov","238","319","https://sylvan.apple.com/Aerials/2x/Videos/comp_HK_B005_C011_PSNK_v16_SDR_PS_20180914_SDR_2K_HEVC.mov","160"},
        {"大峡谷","g007","https://sylvan.apple.com/Videos/G007_C004_UHD_SDR_2K_AVC.mov","https://sylvan.apple.com/Aerials/2x/Videos/G007_C004_UHD_SDR_4K_HEVC.mov","575","701","https://sylvan.apple.com/Aerials/2x/Videos/G007_C004_UHD_SDR_2K_HEVC.mov","342"},
        {"优胜美地","y004","https://sylvan.apple.com/Videos/Y004_C015_SDR_2K_AVC.mov","https://sylvan.apple.com/Aerials/2x/Videos/Y004_C015_SDR_4K_HEVC.mov","276","339","https://sylvan.apple.com/Aerials/2x/Videos/Y004_C015_SDR_2K_HEVC.mov","165"},
        {"巴塔哥尼亚","p001","https://sylvan.apple.com/Videos/P001_C005_UHD_SDR_2K_AVC.mov","https://sylvan.apple.com/Aerials/2x/Videos/P001_C005_UHD_SDR_4K_HEVC.mov","586","718","https://sylvan.apple.com/Aerials/2x/Videos/P001_C005_UHD_SDR_2K_HEVC.mov","357"},
        {"苏格兰","s003","https://sylvan.apple.com/Videos/S003_C020_SDR_2K_AVC.mov","https://sylvan.apple.com/Aerials/2x/Videos/S003_C020_SDR_4K_HEVC.mov","577","703","https://sylvan.apple.com/Aerials/2x/Videos/S003_C020_SDR_2K_HEVC.mov","349"},
        {"格陵兰","gl002","https://sylvan.apple.com/Videos/comp_GL_G002_C002_PSNK_v03_SDR_PS_20180925_SDR_2K_AVC.mov","https://sylvan.apple.com/Aerials/2x/Videos/comp_GL_G002_C002_PSNK_v03_SDR_PS_20180925_SDR_4K_HEVC.mov","439","588","https://sylvan.apple.com/Aerials/2x/Videos/comp_GL_G002_C002_PSNK_v03_SDR_PS_20180925_SDR_2K_HEVC.mov","294"},
        {"龙脊梯田","ch002","https://sylvan.apple.com/Videos/comp_CH_C002_C005_PSNK_v05_SDR_PS_FINAL_20180709_SDR_2K_AVC.mov","https://sylvan.apple.com/Aerials/2x/Videos/comp_CH_C002_C005_PSNK_v05_SDR_PS_FINAL_20180709_SDR_4K_HEVC.mov","152","205","https://sylvan.apple.com/Aerials/2x/Videos/comp_CH_C002_C005_PSNK_v05_SDR_PS_FINAL_20180709_SDR_2K_HEVC.mov","101"},
        {"利瓦绿洲","lw001","https://sylvan.apple.com/Videos/comp_LW_L001_C003__PSNK_DENOISE_v04_SDR_PS_FINAL_20180803_SDR_2K_AVC.mov","https://sylvan.apple.com/Aerials/2x/Videos/comp_LW_L001_C003__PSNK_DENOISE_v04_SDR_PS_FINAL_20180803_SDR_4K_HEVC.mov","134","180","https://sylvan.apple.com/Aerials/2x/Videos/comp_LW_L001_C003__PSNK_DENOISE_v04_SDR_PS_FINAL_20180803_SDR_2K_HEVC.mov","90"},
        {"海豹群","seals","https://sylvan.apple.com/Videos/SE_A016_C009_SDR_20190717_SDR_2K_AVC.mov","https://sylvan.apple.com/Aerials/2x/Videos/SE_A016_C009_SDR_20190717_SDR_4K_HEVC.mov","275","331","https://sylvan.apple.com/Aerials/2x/Videos/SE_A016_C009_SDR_20190717_SDR_2K_HEVC.mov","165"},
        {"加州飞越赌城","vegas","https://sylvan.apple.com/Videos/comp_GMT306_139NC_139J_3066_CALI_TO_VEGAS_v08_SDR_PS_20180824_SDR_2K_AVC.mov","https://sylvan.apple.com/Aerials/2x/Videos/comp_GMT306_139NC_139J_3066_CALI_TO_VEGAS_v08_SDR_PS_20180824_SDR_4K_HEVC.mov","138","177","https://sylvan.apple.com/Aerials/2x/Videos/comp_GMT306_139NC_139J_3066_CALI_TO_VEGAS_v08_SDR_PS_20180824_SDR_2K_HEVC.mov","91"},
        {"上海","china","https://sylvan.apple.com/Videos/comp_GMT329_113NC_396B_1105_CHINA_v04_SDR_FINAL_20180706_F900F2700_SDR_2K_AVC.mov","https://sylvan.apple.com/Aerials/2x/Videos/comp_GMT329_113NC_396B_1105_CHINA_v04_SDR_FINAL_20180706_F900F2700_SDR_4K_HEVC.mov","45","60","https://sylvan.apple.com/Aerials/2x/Videos/comp_GMT329_113NC_396B_1105_CHINA_v04_SDR_FINAL_20180706_F900F2700_SDR_2K_HEVC.mov","30"},
        {"伊朗海岸","a083","https://sylvan.apple.com/Videos/comp_A083_C002_1130KZ_v04_SDR_PS_FINAL_20180725_SDR_2K_AVC.mov","https://sylvan.apple.com/Aerials/2x/Videos/comp_A083_C002_1130KZ_v04_SDR_PS_FINAL_20180725_SDR_4K_HEVC.mov","65","88","https://sylvan.apple.com/Aerials/2x/Videos/comp_A083_C002_1130KZ_v04_SDR_PS_FINAL_20180725_SDR_2K_HEVC.mov","44"}};
    /**
     * 优先常驻：大 flash 上默认先把这几条攒齐，其余的随机补。顺序就是下载顺序，龙脊梯田打头。
     * 冰岛那条 4K 有 1.3GB，会让一台 16G 电视的缓存一直贴着上限，已从常驻名单里去掉，想放仍可在清单里轮到。
     * 小盒子只保纽约与伦敦。
     */
    private static final String[] PRIORITY={"ch002","n003","l004","a013","db011","hk005"};
    private static final String[] PRIORITY_SMALL={"n003","l004"};
    /** 量不到分区时的兜底警告线，以及安全下限的封顶。 */
    private static final long FLOOR_MIN=500L<<20, FLOOR_MAX=8L<<30;
    /** 小 flash 的判据（分区总容量）和给它预留的封顶。 */
    private static final long SMALL_FLASH=8L<<30, SMALL_RESERVE=300L<<20;

    /* ---------- 缓存上限：一条与剩余空间无关的绝对预算 ---------- */
    /**
     * 只看剩余空间会让缓存一路长到把盘吃满（Aerial 早期版本正是这样，缓存到过 33–42GB）。
     * 这里按 /data 总容量给一条硬上限，再和「剩余 − 安全线」取小，两边任何一边紧都不会越线。
     */
    public static final String CAP_AUTO="auto", CAP_OFF="off";
    private static final long CAP_450=450L<<20, CAP_700=700L<<20, CAP_1G=1024L<<20, CAP_2G=2048L<<20, CAP_3G5=3584L<<20;
    /** 菜单里能选的固定档（MB），auto 与 off 单独处理。 */
    public static final int[] CAP_CHOICES={450,700,1024,2048,3584};
    public static String capSetting(Context c){
        String v=prefs(c).getString("vid_cap",CAP_AUTO);
        return v==null?CAP_AUTO:v;
    }
    /** 关掉网络视频：缓存清到只剩正在放的那条，之后不再下载。 */
    public static boolean videoOff(Context c){return CAP_OFF.equals(capSetting(c));}
    /** 自动档按分区总容量给上限：≤8G 450MB、8–16G 1GB、16–32G 2GB、≥32G 3.5GB。 */
    public static long autoCapBytes(Context c){
        long total=totalBytes(c);
        if(total<=(8L<<30))return CAP_450;
        if(total<=(16L<<30))return CAP_1G;
        if(total<(32L<<30))return CAP_2G;
        return CAP_3G5;
    }
    /** 0 表示这一轮不许下新的（关闭或已满），其余是字节上限。 */
    public static long capBytes(Context c){
        String v=capSetting(c);
        if(CAP_OFF.equals(v))return 0;
        if(CAP_AUTO.equals(v))return autoCapBytes(c);
        try{return Math.max(64,Long.parseLong(v))<<20;}catch(Exception e){return autoCapBytes(c);}
    }
    /** 设置里那一行写的上限：「自动 · 700 MB」或「1.0 GB」。 */
    public static String capText(Context c){
        String v=capSetting(c);
        if(CAP_OFF.equals(v))return "关闭 · 只用图片";
        if(CAP_AUTO.equals(v))return "自动 · "+sizeText(autoCapBytes(c));
        try{return sizeText(Long.parseLong(v)<<20);}catch(Exception e){return "自动 · "+sizeText(autoCapBytes(c));}
    }
    private static String sizeText(long bytes){
        if(bytes>=(1L<<30))return String.format(Locale.US,"%.1f GB",bytes/1073741824f);
        return Math.max(0,bytes>>20)+" MB";
    }
    /** 这一轮能动用的空间：磁盘剩余扣掉安全线，再被绝对上限截断。 */
    private static long room(Context c){
        if(videoOff(c))return 0;
        long disk=freeBytes(c)-reserveBytes(c);
        long cap=capBytes(c);
        return cap<=0?disk:Math.min(disk,cap-cachedBytes(c));
    }
    /** 给一条片子用的预算：再打九折，留一点给别人写盘。 */
    public static long spareBytes(Context c){return headroom(room(c));}

    /**
     * 图片和视频都放 cacheDir：系统空间告急时能直接回收，设置里的「清除缓存」也清得掉；
     * 旧版本放在 files/ 里，首次访问时原地搬过来，升级不白丢已经下好的缓存。
     */
    private static File dir(Context c,String name){
        File d=new File(c.getCacheDir(),name);
        if(!d.isDirectory()){
            File old=new File(c.getFilesDir(),name);
            if(old.isDirectory()&&!old.renameTo(d)){
                d.mkdirs();
                File[] kids=old.listFiles();
                if(kids!=null)for(File f:kids){
                    File to=new File(d,f.getName());
                    if(!f.renameTo(to))f.delete();
                }
                old.delete();
            }
        }
        d.mkdirs();
        return d;
    }
    public static File bingDir(Context c){return dir(c,"bing");}
    public static File aerialDir(Context c){return dir(c,"aerial");}

    /** 缓存里最新的必应图（文件名即日期，倒序自然成立）。 */
    public static File bingLatest(Context c){
        File[] f=bingDir(c).listFiles((d,n)->n.endsWith(".jpg"));
        if(f==null||f.length==0)return null;
        Arrays.sort(f,(a,b)->b.getName().compareTo(a.getName()));
        return f[0];
    }

    public static int bingCount(Context c){
        String[] f=bingDir(c).list((d,n)->n.endsWith(".jpg"));
        return f==null?0:f.length;
    }

    /** 必应图说（copyright 去掉版权尾巴），按日期 yyyyMMdd 存在 prefs；壁纸行和屏保字幕用它。
     *  传文件名或纯日期串都行；那天没拉到图说就返回 null。 */
    public static String bingCaption(Context c,String fileName){
        if(fileName==null)return null;
        String day=fileName.endsWith(".jpg")?fileName.substring(0,fileName.length()-4):fileName;
        try{
            String text=new JSONObject(prefs(c).getString("bing_cap","{}")).optString(day,"");
            return text.isEmpty()?null:text;
        }catch(Exception e){return null;}
    }
    /** 图说只留最近 20 条：接口历史就约 15 天，更多的键没有意义。 */
    private static void saveCaptions(Context c,JSONObject caps){
        ArrayList<String> days=new ArrayList<>();
        for(java.util.Iterator<String> it=caps.keys();it.hasNext();)days.add(it.next());
        java.util.Collections.sort(days);
        JSONObject keep=new JSONObject();
        for(int i=Math.max(0,days.size()-20);i<days.size();i++)try{keep.put(days.get(i),caps.getString(days.get(i)));}catch(Exception ignored){}
        prefs(c).edit().putString("bing_cap",keep.toString()).apply();
    }

    /** 翻页（idx=0/8）取到接口能给的全部历史，只补缓存里没有的张，并把超出 BING_KEEP 的最旧几张删掉。
     *  必应中国区 n 最多 8、历史最多约 15 天，idx≥8 全是重复，所以两页就够；单页失败不影响另一页。 */
    public static String syncBing(Context c){
        try{
            // 图片十五张也才几 MB，闸门和视频分开：只要求不跌破系统自己的警告线，不用视频那份保守余量。
            long floor=systemThreshold(c);
            ArrayList<String> wanted=new ArrayList<>();
            String today=null;boolean todayReady=false;
            JSONObject captions;
            try{captions=new JSONObject(prefs(c).getString("bing_cap","{}"));}catch(Exception e){captions=new JSONObject();}
            // 每页八张，翻两页覆盖全部约十五天历史（idx≥8 是重复）；逐页独立解析，坏的一页跳过。
            for(int idx=0;idx<16;idx+=8){
                String page;
                try{page=read(c,String.format(java.util.Locale.US,BING_API,idx));}catch(Exception e){continue;}
                try{
                    JSONObject root=new JSONObject(page);
                    JSONArray images=root.optJSONArray("images");
                    if(images==null)continue;
                    for(int i=0;i<images.length();i++){
                        JSONObject img=images.optJSONObject(i);if(img==null)continue;
                        String day=img.optString("startdate","");
                        String path=img.optString("url","");
                        if(day.isEmpty()||path.isEmpty()||wanted.contains(day))continue;
                        wanted.add(day);
                        if(today==null)today=day;
                        // 图说：copyright 形如「沙溪古镇的清晨 (© X)」，去掉版权尾巴只留描述。
                        String cap=img.optString("copyright","");
                        if(!cap.isEmpty()){
                            int at=cap.indexOf(" (©");if(at<0)at=cap.indexOf("(©");
                            if(at>0)cap=cap.substring(0,at).trim();
                            try{captions.put(day,cap);}catch(Exception ignored){}
                        }
                        File dest=new File(bingDir(c),day+".jpg");
                        boolean ready=dest.isFile()||download(c,BING_BASE+path,dest,floor,freeBytes(c)-floor);
                        if(ready&&day.equals(today))todayReady=true;
                    }
                }catch(Exception ignored){}
            }
            saveCaptions(c,captions);
            File[] cached=bingDir(c).listFiles((d,n)->n.endsWith(".jpg"));
            if(cached!=null){
                Arrays.sort(cached,(a,b)->b.getName().compareTo(a.getName()));
                for(int i=BING_KEEP;i<cached.length;i++)if(!wanted.contains(stem(cached[i].getName())))cached[i].delete();
            }
            return todayReady?today:null;
        }catch(Exception e){return null;}
    }

    /**
     * 三档从高到低：4K HEVC → 1080p HEVC → 1080p H.264。自动档同时看屏幕、硬件解码器和空间：
     * 面板不到 2560 宽、分区不到 8G、或最便宜的一条装不下时都退到 1080p；用户钉住 4K 时不因屏幕拦。
     * 硬件解不动、或空间不够时软件自己往下降，并弹框告知；钉住的档位不改，空间回来自动升回去。
     */
    public static final String Q_AUTO="auto", Q_1080="1080", Q_4K="4k";
    /** 1080p HEVC 不单独占一个菜单项：它只是 1080p 的省体积版本，同分辨率同画质。 */
    private static final String Q_1080HEVC="1080hevc";
    private static final String[] RUNGS={Q_4K,Q_1080HEVC,Q_1080};
    /** 解码器报错后的降级，本次运行内粘住，免得每半小时重试一个放不出来的档。 */
    private static volatile String forced;
    /** 空间帽：每轮同步按当前预算重算，所以腾出空间以后会自己升回去。 */
    private static volatile String spaceCap;
    private static volatile Boolean hevc4k,hevc1080;
    public static String pinned(Context c){return prefs(c).getString("vid_quality",Q_AUTO);}
    private static int rank(String q){for(int i=0;i<RUNGS.length;i++)if(RUNGS[i].equals(q))return i;return RUNGS.length-1;}
    private static boolean supported(String q){
        return q.equals(Q_4K)?hasHardwareHevc4K():q.equals(Q_1080HEVC)?hasHardwareHevc1080():true;
    }
    /** 用户意愿与硬件共同决定的上限档。 */
    private static String ceiling(Context c){
        String best1080=hasHardwareHevc1080()?Q_1080HEVC:Q_1080;
        // 小 flash 一律封顶在 1080p：自动档选不到 4K，钉住 4K 也照样回到 1080p。
        if(smallFlash(c))return best1080;
        String p=pinned(c);
        if(p.equals(Q_4K))return Q_4K;
        if(p.equals(Q_1080))return best1080;
        // 面板不到 2560 宽时自动档不必下 4K：硬件能解也只是多占三四倍空间，眼睛看不出差别。
        // 用户明确钉住 4K 时不拦，那是他自己的选择。
        if(narrowPanel(c))return best1080;
        return hasHardwareHevc4K()?Q_4K:best1080;
    }
    /** 屏幕实际宽度（真实像素，不受显示密度缩放影响）。量不到时按宽屏处理，不因异常改档。
     *  有些 4K 电视把界面跑在 1080p 模式下，realSize 只报 1920；Display.Mode 的 physicalWidth
     *  才写面板本身的宽度，两者取大，免得把 4K 面板当成 1080p。 */
    private static boolean narrowPanel(Context c){
        Boolean known=panelNarrow;if(known!=null)return known;
        boolean narrow=false;
        try{
            android.view.WindowManager wm=(android.view.WindowManager)c.getSystemService(Context.WINDOW_SERVICE);
            if(wm==null)return false;
            android.view.Display display=wm.getDefaultDisplay();
            android.graphics.Point p=new android.graphics.Point();
            display.getRealSize(p);
            int width=p.x;
            android.view.Display.Mode mode=display.getMode();
            if(mode!=null)width=Math.max(width,mode.getPhysicalWidth());
            narrow=width>0&&width<2560;
        }catch(Exception ignored){}
        finally{panelNarrow=narrow;}
        return narrow;
    }
    /**
     * 分区总容量不足 8G 就当作小 flash：这一档最小的 4K 片子也要 60MB，装完一条就没有第二条的位置，
     * 清晰度换不来任何变化。看的是 flash 总容量而不是当前剩余，所以腾出空间也不会升回 4K——
     * 这条会在设置的存储空间那一栏写清楚。量不到分区（StatFs 抛异常）时不动，按原来的规则走。
     */
    public static boolean smallFlash(Context c){
        long total=totalBytes(c);
        return total>0&&total<SMALL_FLASH;
    }
    public static String quality(Context c){
        String q=ceiling(c);
        // RUNGS 从好到差排，下标越大档位越低：降档值（forced / spaceCap）只在「更差」时才盖过上限。
        String f=forced;if(f!=null&&rank(f)>rank(q))q=f;
        String s=spaceCap;if(s!=null&&rank(s)>rank(q))q=s;
        return q;
    }
    /** 界面里写的字：把实际定出来的那一档写清楚，HEVC 版标出来，用户才知道体积为什么小。 */
    public static String qualityLabel(Context c){
        String q=quality(c);
        return q.equals(Q_4K)?"4K":q.equals(Q_1080HEVC)?"1080p HEVC":"1080p";
    }
    public static String qualityModeLabel(Context c){
        String p=pinned(c);
        if(p.equals(Q_AUTO))return "自动 · "+qualityLabel(c);
        String want=p.equals(Q_4K)?"4K":"1080p";
        String now=qualityLabel(c);
        return now.startsWith(want)?want+"（钉住）":want+"（钉住）· 现用 "+now;
    }
    /** 解码失败时降一档；用户钉死 4K 时不许降到 1080。降到底了返回 false。 */
    public static boolean stepDown(Context c){
        String q=quality(c);
        int i=rank(q);
        if(i>=RUNGS.length-1)return false;
        if(q.equals(Q_4K)&&pinned(c).equals(Q_4K))return false;
        forced=RUNGS[i+1];
        return true;
    }
    public static void clearForce(){forced=null;spaceCap=null;dlReset();}
    /** 这台机器的硬解 HEVC 能不能吃 3840x2160；软件解码器（OMX.google.* / c2.android.*）不算，4K 软解跑不动。 */
    public static boolean hasHardwareHevc4K(){
        Boolean known=hevc4k;
        if(known!=null)return known;
        boolean ok=supports("video/hevc",3840,2160);
        hevc4k=ok;
        return ok;
    }
    /** 1080p HEVC 比 H.264 小三分之一，盒子这类小存储机器靠它才装得下一条。 */
    public static boolean hasHardwareHevc1080(){
        Boolean known=hevc1080;
        if(known!=null)return known;
        boolean ok=hasHardwareHevc4K()||supports("video/hevc",1920,1080);
        hevc1080=ok;
        return ok;
    }
    private static boolean supports(String type,int width,int height){
        try{
            for(android.media.MediaCodecInfo info:new android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).getCodecInfos()){
                if(info.isEncoder())continue;
                String name=info.getName().toLowerCase(Locale.US);
                if(name.startsWith("omx.google.")||name.startsWith("c2.android."))continue;
                String[] types=info.getSupportedTypes();
                if(types==null)continue;
                for(String t:types){
                    if(!t.equalsIgnoreCase(type))continue;
                    android.media.MediaCodecInfo.VideoCapabilities v=info.getCapabilitiesForType(t).getVideoCapabilities();
                    if(v==null)continue;
                    // 不带尺寸表的解码器这里直接抛 IllegalArgumentException，抛了就当这台不认。
                    try{if(v.isSizeSupported(width,height))return true;}catch(IllegalArgumentException ignored){}
                }
            }
        }catch(Exception ignored){}
        return false;
    }
    private static int urlCol(String q){return q.equals(Q_4K)?3:q.equals(Q_1080HEVC)?6:2;}
    private static int mbCol(String q){return q.equals(Q_4K)?5:q.equals(Q_1080HEVC)?7:4;}
    private static String url(Context c,String[] clip){return clip[urlCol(quality(c))];}
    /** 清晰度写进文件名，换档不会拿另一档的旧缓存冒充。 */
    public static File aerialFile(Context c,String[] clip){return aerialFile(c,clip,quality(c));}
    private static File aerialFile(Context c,String[] clip,String q){return new File(aerialDir(c),clip[1]+"-"+q+".mov");}
    /** 清掉清单外的旧缓存（比如已去掉的夏威夷）和另一档清晰度的文件；永久移除的条目也一并删掉。
     *  当前清单、当前档位的 .part 半截文件要留下：那是断点续传接着下的那一半。
     *  但 .part 占着缓存预算却不算「已缓存」，不能永久留着：超过两天没长过就当续不上了，删掉腾位置。 */
    public static void pruneForeign(Context c){
        File[] files=aerialDir(c).listFiles((d,n)->n.endsWith(".mov")||n.endsWith(".mov.part"));
        if(files==null)return;
        String q=quality(c);
        Set<String> hide=hiddenIds(c);
        long now=System.currentTimeMillis();
        for(File f:files){
            String name=f.getName();
            boolean part=name.endsWith(".part");
            boolean known=false;
            for(String[] a:AERIALS)if(!hide.contains(a[1])&&(name.equals(a[1]+"-"+q+".mov")||name.equals(a[1]+"-"+q+".mov.part"))){known=true;break;}
            // 半截文件两天没动过：服务器那头多半已经没有了，留着只会白占预算。
            if(!known||part&&now-f.lastModified()>PART_STALE)f.delete();
        }
    }
    /** 半截文件多久没长过就放弃续传。 */
    private static final long PART_STALE=2L*24*3600*1000;

    /** 缓存里已有的精选视频，按清单顺序；永久移除的不算。 */
    public static List<String[]> cachedAerials(Context c){
        ArrayList<String[]> out=new ArrayList<>();
        Set<String> hide=hiddenIds(c);String q=quality(c);
        for(String[] a:AERIALS)if(!hide.contains(a[1])&&aerialFile(c,a,q).isFile())out.add(a);
        return out;
    }
    /** 用户「永久移除」的条目：记在 prefs 里，重启、换档、清缓存都不会把这一条加回来。 */
    public static Set<String> hiddenIds(Context c){
        HashSet<String> out=new HashSet<>();
        for(String id:prefs(c).getString("vid_hidden","").split(","))if(!id.isEmpty())out.add(id);
        return out;
    }
    /** 永久移除的条目，按清单顺序；设置里「已移除的视频」用它列出来，可以恢复。 */
    public static List<String[]> hiddenAerials(Context c){
        ArrayList<String[]> out=new ArrayList<>();
        Set<String> hide=hiddenIds(c);
        for(String[] a:AERIALS)if(hide.contains(a[1]))out.add(a);
        return out;
    }
    private static void saveHidden(Context c,Set<String> hide){
        StringBuilder b=new StringBuilder();
        for(String[] a:AERIALS)if(hide.contains(a[1])){if(b.length()>0)b.append(',');b.append(a[1]);}
        prefs(c).edit().putString("vid_hidden",b.toString()).apply();
    }
    /** 从下载清单里彻底去掉这一条（文件由 deleteAerial 删），下次进设置也不会再出现。 */
    public static void hideAerial(Context c,String[] clip){
        Set<String> hide=hiddenIds(c);
        hide.add(clip[1]);
        saveHidden(c,hide);
    }
    /** 恢复某一条：重新进候选，缓存空着时按正常规则补下；本次运行的删除/失败标记也一并抹掉。 */
    public static void showAerial(Context c,String[] clip){
        Set<String> hide=hiddenIds(c);
        hide.remove(clip[1]);
        saveHidden(c,hide);
        synchronized(dlFails){
            String key=dlKey(c,clip);
            dlFails.remove(key);dlSkip.remove(key);
        }
    }

    /** 可写分区的总容量：8G flash 的盒子这里通常只有 3–4G，系统占掉的那部分不算进来。 */
    private static volatile long capacityBytes,capacityAt;private static volatile String capacityPath;private static volatile Boolean panelNarrow;
    public static synchronized long totalBytes(Context c){
        String path=c.getFilesDir().getPath();long now=android.os.SystemClock.elapsedRealtime();
        if(path.equals(capacityPath)&&now-capacityAt<60000L)return capacityBytes;
        long value;try{value=new StatFs(path).getTotalBytes();}catch(Exception e){value=0;}
        capacityPath=path;capacityBytes=value;capacityAt=now;return value;
    }
    public static long freeBytes(Context c){try{return new StatFs(c.getFilesDir().getPath()).getAvailableBytes();}catch(Exception e){return Long.MAX_VALUE;}}

    /** 系统自己的低存储阈值 min(容量×百分比, 上限)；设置项为空时走框架默认 10% / 500MB。 */
    private static long systemThreshold(Context c){
        long total=totalBytes(c);
        if(total<=0)return FLOOR_MIN;
        int pct=android.provider.Settings.Global.getInt(c.getContentResolver(),"sys_storage_threshold_percentage",10);
        long cap=android.provider.Settings.Global.getLong(c.getContentResolver(),"sys_storage_threshold_max_bytes",500L<<20);
        return Math.min(total*pct/100,cap);
    }
    /**
     * 留给系统和其他应用的空间：大分区按 max(系统警告线, 容量十分之一)，封顶 8GB。
     * 小 flash（同 4K 那条判据，总容量不足 8G）改成 min(系统警告线, 300MB)：4.5G 的盒子十分之一就是 470MB，
     * 比它本来不多的可用空间还高，结果是能动预算只剩几十 MB，连一条片子都装不进去，更谈不上存两条换着放。
     * 300MB 够系统和别的应用写缓存，代价是这条线落在系统自己的警告线下面，状态栏会提示存储偏紧；
     * evict 拿它当硬底，跌破就删，绝不再往下吃。量不到分区时不改，走原来的规则。
     */
    public static long reserveBytes(Context c){
        long total=totalBytes(c);
        if(total>0&&total<SMALL_FLASH)return Math.min(systemThreshold(c),SMALL_RESERVE);
        return Math.min(FLOOR_MAX,Math.max(systemThreshold(c),total/10));
    }
    /** 挑片只花九成预算，留一成给别的应用：正好贴在系统警告线上放下的一条，别人再写几兆就会被系统挤掉。 */
    private static long headroom(long budget){return budget>0?budget-budget/10:0;}

    /**
     * 接的是不是内网：地址落在 192 段（家里和小路由器最常见，192.168 只是其中一段）或另两个私网段
     * （10、172.16-31，公司/宿舍常用）才算内网，才允许动流量去下载。看的是本机网卡的地址，不是服务器地址。
     * 手机热点也会发 192.168.43.x 这类地址，本机看不出它背后走的是蜂窝——这条判据管的是网段，不是计费方式。
     */
    public static boolean onLan(Context c){
        try{
            for(java.net.NetworkInterface n:Collections.list(java.net.NetworkInterface.getNetworkInterfaces())){
                if(!n.isUp()||n.isLoopback())continue;
                String name=n.getName();
                if(name.startsWith("p2p")||name.startsWith("tun")||name.startsWith("rmnet")||name.startsWith("dummy"))continue;
                for(java.net.InetAddress a:Collections.list(n.getInetAddresses())){
                    if(!(a instanceof java.net.Inet4Address)||a.isLoopbackAddress())continue;
                    // 只认私网段（192.168 / 10 / 172.16-31）：写 192. 开头会把 192.0.2.x 这类公网地址也当内网。
                    if(Net.lanIp(a.getHostAddress()))return true;
                }
            }
        }catch(Exception ignored){}
        return false;
    }
    /** 小空间机器不攒仓库：预算连三条平均体积的片子都装不下，就走「正在放＋备着」两条的滑动窗口。 */
    public static boolean rotating(Context c){
        long budget=headroom(room(c));
        long total=0;
        for(String[] a:AERIALS)total+=clipBytes(c,a);
        return budget<3*total/AERIALS.length;
    }
    /** 这一轮最多手里留几条：滑动窗口两条，空间帽更小时听空间帽的。 */
    private static int slots(Context c){
        int n=slotCap(c);
        return rotating(c)&&n>2?2:n;
    }
    /** 这一轮的节流间隔：满仓后半小时；还在补（比应有的条数少）时五分钟，滑动窗口缺货缩到一分钟。 */
    public static long pullGap(Context c,int cached){
        if(cached==0)return 300000L;
        int want=slots(c);
        if(cached<want)return rotating(c)?60000L:300000L;
        return 1800000L;
    }
    /** 条数的天花板，按可写分区分档：32G 八条、64G 十二条、再大十六条。只是不许超过，不是要凑够。 */
    public static int slotLimit(Context c){
        long g=totalBytes(c)/(1L<<30);
        if(g<8)return 3;
        if(g<16)return 6;
        if(g<=32)return 8;
        if(g<=64)return 12;
        return 16;
    }
    /**
     * 此刻真正存得下几条：把这一档的体积从小到大往「磁盘剩余＋已缓存」里塞，塞不下就停，
     * 再和绝对上限、条数天花板取小。每轮现算，所以同样的机器，空的那台存得多、快满的那台只存一条。
     */
    public static int slotCap(Context c){
        if(videoOff(c))return 0;
        long room=freeBytes(c)-reserveBytes(c)+cachedBytes(c);
        long cap=capBytes(c);
        if(cap>0)room=Math.min(room,cap);
        ArrayList<Long> sizes=new ArrayList<>();
        Set<String> hide=hiddenIds(c);
        for(String[] a:AERIALS)if(!hide.contains(a[1]))sizes.add(clipBytes(c,a));
        Collections.sort(sizes);
        int n=0;
        for(long b:sizes){if(b>room)break;room-=b;n++;}
        return Math.min(slotLimit(c),n);
    }
    private static SharedPreferences prefs(Context c){return c.getSharedPreferences("grlc",Context.MODE_PRIVATE);}
    /** 体积优先用这台机器实测到的响应头长度，没测过才用清单里写死的估值。 */
    public static long clipBytes(Context c,String[] a){return clipBytes(c,a,quality(c));}
    private static long clipBytes(Context c,String[] a,String rung){
        long known=prefs(c).getLong("aerial_size_"+a[1]+"_"+rung,0);
        return known>0?known:Long.parseLong(a[mbCol(rung)])<<20;
    }
    /** 这一档最便宜的一条要多少体积：判断空间撑不撑得起这一档，看的是它而不是平均值。全都移除时返回 0，不拦档位。 */
    private static long cheapest(Context c,String rung){
        long min=Long.MAX_VALUE;
        Set<String> hide=hiddenIds(c);
        for(String[] a:AERIALS)if(!hide.contains(a[1])){long b=clipBytes(c,a,rung);if(b<min)min=b;}
        return min==Long.MAX_VALUE?0:min;
    }
    /**
     * 按当前预算重算空间帽：从上限档往下找第一档「最便宜的一条也装得下」的，硬件不支持的跳过。
     * 需要告诉用户时返回一句提示，否则返回 null。档位没变就不打扰。
     */
    public static String refreshSpaceCap(Context c){
        if(videoOff(c)){spaceCap=null;return null;}
        // 库里已经有片子就别按空间往下挪档：挪档连文件名一起换，pruneForeign 会把唯一能放的旧片当外来文件删掉，
        // 结果是本来有视频可放的机器反而一条都不剩。要腾空间自有 evict 那条线管。
        if(!cachedAerials(c).isEmpty())return null;
        String before=qualityLabel(c);
        long budget=headroom(room(c));
        String start=ceiling(c);
        String f=forced;if(f!=null&&rank(f)>rank(start))start=f;
        String pick=null;
        for(int i=rank(start);i<RUNGS.length;i++){
            String r=RUNGS[i];
            if(supported(r)&&cheapest(c,r)<=budget){pick=r;break;}
        }
        // 一档都装不下：停在最低档，这一轮一条也不会下，桌面露出图片。
        spaceCap=pick!=null?pick:RUNGS[RUNGS.length-1];
        String after=qualityLabel(c);
        if(pick==null)return "剩余空间或缓存上限太小，连最小的一条（约 "+(cheapest(c,spaceCap)>>20)+"MB）都放不下，视频先用图片代替。在设置里调大缓存上限，或腾出空间后会自动恢复。";
        if(after.equals(before))return null;
        return "剩余空间或缓存上限装不下 "+before+"，已自动改用 "+after+"。设置里钉的档位没有动，腾出空间后会自动升回去。";
    }
    /** 剩余空间已经跌破安全下限：桌面据此立刻触发清理，不等半小时的拉取节流。 */
    public static boolean underPressure(Context c){return freeBytes(c)<reserveBytes(c);}
    public static long cachedBytes(Context c){return dirBytes(aerialDir(c));}
    /** 清空网络视频缓存（.part 半截文件一起清），返回释放的字节数。正在播的那条靠已打开的文件句柄继续放。 */
    public static long clearAerials(Context c){
        long freed=0;
        File[] files=aerialDir(c).listFiles();
        if(files!=null)for(File f:files)if(f.isFile()){
            long n=f.length();
            if(f.delete())freed+=n;
        }
        dlReset(); // 清过缓存就是重新开始，下载失败的账也跟着抹掉
        return freed;
    }
    /** 放过这一条就记个时间，淘汰按最久没播的删；正在放的那条永远最新，自然不会被选中。 */
    public static void notePlayed(Context c,File f){
        if(f==null)return;
        for(String[] a:AERIALS)if(aerialFile(c,a).equals(f)){
            prefs(c).edit().putLong("aerial_play_"+a[1],System.currentTimeMillis()).apply();
            return;
        }
    }
    private static long lastPlayed(Context c,String id){return prefs(c).getLong("aerial_play_"+id,0);}
    /** 预算连三条最便宜的都装不下时只认两条最有名的。这里不做磁盘统计，淘汰循环里每条都要问一次。 */
    private static String[] priorityIds(Context c){
        return spareBytes(c)<3*cheapest(c,quality(c))?PRIORITY_SMALL:PRIORITY;
    }
    private static boolean isPriority(Context c,String[] a){for(String id:priorityIds(c))if(id.equals(a[1]))return true;return false;}
    private static String[] byId(String id){for(String[] a:AERIALS)if(a[1].equals(id))return a;return null;}

    /**
     * 按空间智能补缓存：清掉清单外的旧文件 → 保证剩余空间与条数不越线 → 补齐 → 到日子换一条。
     * 每条都先拿体积和「（剩余 − 安全下限）的九成」比，装不下就放弃这一条，绝不硬塞。
     * 不在内网时前面的清理照做，后面的下载一条都不动；滑动窗口模式下不按天换，换片交给播放结束那条线。
     */
    public static int syncAerials(Context c,File playing){
        pruneForeign(c);
        long floor=reserveBytes(c);
        int slots=slots(c);
        evict(c,playing,floor,slots);
        if(videoOff(c)||!onLan(c))return 0;
        boolean rot=rotating(c);
        return fill(c,floor,slots)+(rot?0:swapNext(c,playing,floor,slots));
    }
    /** 只清理不下载，给桌面空间告急时实时调用。 */
    public static void relieve(Context c,File playing){evict(c,playing,reserveBytes(c),slots(c));}

    /**
     * 一条放完、也已经切到下一条了：这时才删刚放完的那条，让调用方去补新的。
     * 只在滑动窗口＋内网生效；手里只剩一条绝不动，那是保底；换片最快半小时一条，免得几十秒一条地烧流量。
     */
    public static boolean retirePlayed(Context c,File played){
        if(played==null||!rotating(c)||videoOff(c)||!onLan(c))return false;
        List<String[]> cached=cachedAerials(c);
        if(cached.size()<2)return false;
        long now=System.currentTimeMillis();
        SharedPreferences p=prefs(c);
        if(now-p.getLong("aerial_rot_at",0)<1800000L)return false;
        for(String[] a:cached)if(aerialFile(c,a).equals(played)){
            if(!aerialFile(c,a).delete())return false;
            p.edit().putLong("aerial_rot_at",now).apply();
            return true;
        }
        return false;
    }

    /**
     * 删片策略按分区大小分两种：
     * 大分区（>8G，有空间囤片）：只在「真超绝对上限」或「空间跌破安全下限」时才删，绝不因为剩余空间波动、
     *   动态条数预算变小就删——那会在远没到上限时反复删片、白写 flash。保持新鲜交给 swapNext：满一周
     *   先下一条新的、落地后只删一条最久没播的，净数量不变。
     * 小分区（<=8G，空间紧张）：仍按动态条数预算（3 条上限 + 实际空闲）删，免得撑爆系统分区。
     * 两种都遵循：正在放的那条不动，优先常驻名单最后才动。
     */
    private static void evict(Context c,File playing,long floor,int slots){
        long cap=videoOff(c)?0:capBytes(c);
        boolean small=totalBytes(c)<=SMALL_FLASH;
        List<String[]> cached=cachedAerials(c);
        boolean overCap=cap>0&&cachedBytes(c)>cap;
        boolean tight=freeBytes(c)<floor;
        boolean overSlots=small&&cached.size()>slots;
        if(!overCap&&!tight&&!overSlots)return;
        // 每次调用顶多删一条：配合外层节流（大 flash 6 小时 / 小 flash 30 分钟），
        // 一次告急只删最久没播的一条，绝不连删多条，尽量少写 flash。不够的部分留给下一个周期。
        String[] victim=oldest(c,cached,playing,true);
        if(victim==null)victim=oldest(c,cached,playing,false);
        if(victim!=null)aerialFile(c,victim).delete();
    }
    private static String[] oldest(Context c,List<String[]> cached,File playing,boolean skipPriority){
        String[] victim=null;long seen=Long.MAX_VALUE;
        for(String[] a:cached){
            if(playing!=null&&aerialFile(c,a).equals(playing))continue;
            if(skipPriority&&isPriority(c,a))continue;
            long t=lastPlayed(c,a[1]);
            if(t<seen){seen=t;victim=a;}
        }
        return victim;
    }
    /**
     * 满一周换一条，走先下后删：新的一条完整落地了才删最久没播的那条。
     * 反过来先删再下，下的那几分钟库里一条不剩，中途断流就连保底都没了；装不下两条就不换，
     * 手里这条继续放到下个周期——这样任何时刻至少有一条能放的留在盘上。
     */
    private static int swapNext(Context c,File playing,long floor,int slots){
        List<String[]> cached=cachedAerials(c);
        if(cached.size()<slots)return 0;
        long today=System.currentTimeMillis()/86400000L;
        SharedPreferences p=prefs(c);
        long last=p.getLong("aerial_swap_day",0);
        // 第一次满仓只记日子：刚下满就换一条，白花一次流量。
        if(last==0){p.edit().putLong("aerial_swap_day",today).apply();return 0;}
        if(today-last<7)return 0;
        String[] victim=oldest(c,cached,playing,true);
        if(victim==null)victim=oldest(c,cached,playing,false);
        // 只剩正在放的这一条也要换：新片子落了地再删它，播放器握着的是已打开的文件，不影响这一条放完。
        if(victim==null)victim=oldest(c,cached,null,false);
        if(victim==null)return 0;
        // 先下后删：新片落地时旧片还在，所以预算把将要删掉的那条算回来。
        long spare=swapSpare(c,aerialFile(c,victim).length());
        String[] next=pickFresh(c,cached,spare,victim[1]);
        if(next==null)return 0;
        String key=dlKey(c,next);
        if(!download(c,url(c,next),aerialFile(c,next),floor,spare)){dlFailed(key);return 0;} // 只记这一条的账，下一轮换别的再试
        dlDone(key);
        aerialFile(c,victim).delete();
        p.edit().putLong("aerial_swap_day",today).apply();
        return 1;
    }
    /** 换片预算：磁盘和绝对上限都把即将删掉的那条算进来，否则满仓以后永远换不动。 */
    private static long swapSpare(Context c,long victimBytes){
        long disk=freeBytes(c)-reserveBytes(c)+victimBytes;
        long cap=capBytes(c);
        if(cap<=0)return headroom(disk);
        return headroom(Math.min(disk,cap-cachedBytes(c)+victimBytes));
    }
    /**
     * 下载失败的记账：同一条同一档连试 4 次还拿不下来，就先放过这一条——别的片子、当前清晰度都不动。
     * 冷却半小时（正好是满仓那档的拉取间隔）后再给 4 次，拉到了就下，还是拉不到就继续过。
     * 取代原来「连挂两次就整轮不再下」的写法：一条坏片不该让这一轮别的片子也跟着停下。
     */
    private static final int DL_TRIES=4;
    private static final long DL_COOL=30*60*1000L;
    private static final java.util.HashMap<String,Integer> dlFails=new java.util.HashMap<>();
    private static final java.util.HashMap<String,Long> dlSkip=new java.util.HashMap<>();
    /** 按条和档位记：换档以后是另一个文件，失败次数不该串到新档上。 */
    private static String dlKey(Context c,String[] clip){return clip[1]+"-"+quality(c);}
    private static boolean dlCooling(String key){
        synchronized(dlFails){
            Long until=dlSkip.get(key);
            if(until==null)return false;
            if(System.currentTimeMillis()<until)return true;
            // 冷却到点了：清账，再给 4 次机会。
            dlSkip.remove(key);dlFails.remove(key);
            return false;
        }
    }
    private static void dlFailed(String key){
        synchronized(dlFails){
            Integer n=dlFails.get(key);
            int fails=(n==null?0:n)+1;
            if(fails>=DL_TRIES){dlFails.remove(key);dlSkip.put(key,System.currentTimeMillis()+DL_COOL);}
            else dlFails.put(key,fails);
        }
    }
    private static void dlDone(String key){synchronized(dlFails){dlFails.remove(key);dlSkip.remove(key);}}
    private static void dlReset(){synchronized(dlFails){dlFails.clear();dlSkip.clear();}}
    /**
     * 手动删除一条已下载的短片：只删这一个文件和它的半截 .part。
     * 删完先冷却一轮，把空出来的位置让给别的片子；之后若还有空间，它和别的条目一样可以再下回来。
     * 想彻底不再要这一条，走 hideAerial。
     */
    public static boolean deleteAerial(Context c,String[] clip){
        File f=aerialFile(c,clip);
        new File(f.getParentFile(),f.getName()+".part").delete();
        synchronized(dlFails){
            String key=dlKey(c,clip);
            dlFails.remove(key);
            dlSkip.put(key,System.currentTimeMillis()+DL_COOL);
        }
        return f.delete()||!f.isFile();
    }
    /** 没缓存过、体积又装得进预算的条目里挑一条：一条都还没有时先挑最小的，缓存起来了才随机。 */
    private static String[] pickFresh(Context c,List<String[]> cached,long budget,String avoid){
        ArrayList<String[]> ok=new ArrayList<>();
        Set<String> hide=hiddenIds(c);
        for(String[] a:AERIALS){
            if(a[1].equals(avoid))continue;
            if(hide.contains(a[1]))continue; // 用户永久移除的那一条，不进候选
            if(dlCooling(dlKey(c,a)))continue; // 连挂 4 次或刚手动删掉的，先放过一轮，别的照下
            boolean have=false;
            for(String[] x:cached)if(x[1].equals(a[1])){have=true;break;}
            if(!have&&clipBytes(c,a)<=budget)ok.add(a);
        }
        if(ok.isEmpty())return null;
        // 第一条要落地：几十 MB 的片子在半途断流的链路上永远下不完，先放一条最小的进去，桌面立刻就有视频。
        if(cached.isEmpty()){
            String[] small=ok.get(0);
            for(String[] a:ok)if(clipBytes(c,a)<clipBytes(c,small))small=a;
            return small;
        }
        Collections.shuffle(ok);
        return ok.get(0);
    }
    /** 补齐到条数上限：优先项先下，其余随机；一轮最多两条，剩下的下次再说。 */
    private static int fill(Context c,long floor,int slots){
        int done=0;
        final Set<String> hide=hiddenIds(c);
        // 库还空着先只下一条，桌面尽快有画面；之后一轮最多两条，别在开机那一会儿连下几 GB。
        final int limit=cachedAerials(c).isEmpty()?1:2;
        for(int guard=0;guard<AERIALS.length&&done<limit;guard++){
            List<String[]> cached=cachedAerials(c);
            if(cached.size()>=slots)break;
            long budget=spareBytes(c);
            if(budget<=0)break;
            String[] want=null;
            // 一条都还没落地时不抢优先项：先让最小的一条下完，桌面立刻有视频，这一轮后面再补优先项。
            if(!cached.isEmpty())
            for(String id:priorityIds(c)){
                String[] a=byId(id);
                if(a==null||hide.contains(a[1]))continue; // 永久移除的不抢优先位
                if(!aerialFile(c,a).isFile()&&clipBytes(c,a)<=budget&&!dlCooling(dlKey(c,a))){want=a;break;}
            }
            if(want==null)want=pickFresh(c,cached,budget,null);
            if(want==null)break;
            String key=dlKey(c,want);
            // 一条下不下来只跳过这一条：别的片子和当前档位都不受影响；同一条连挂 4 次才放它去冷却。
            if(download(c,url(c,want),aerialFile(c,want),floor,budget)){dlDone(key);done++;}
            else dlFailed(key);
        }
        return done;
    }

    private static String stem(String name){int d=name.lastIndexOf('.');return d<0?name:name.substring(0,d);}

    private static long dirBytes(File dir){
        long sum=0;
        File[] f=dir.listFiles();
        if(f!=null)for(File x:f)if(x.isFile())sum+=x.length();
        return sum;
    }

    /**
     * 流式落盘：先写 .part 再改名，坏文件永远不冒充完整缓存。
     * budget 是这一条能占的上限，floor 是全过程都不许跌破的剩余空间。
     * 视频支持断点续传：.part 在盘上就带着 Range 续下，服务器不支持（200）才从头再来；
     * 失败时保留 .part，下一轮接着写，几百 MB 的片子断一次链不再整条重来（pruneForeign 负责清掉过期不长的）。
     * 必应图片只有几 MB，不做续传：失败就把 .part 删掉，和原来一样。
     */
    private static boolean download(Context c,String url,File dest,long floor,long budget){
        HttpURLConnection conn=null;
        File tmp=new File(dest.getParentFile(),dest.getName()+".part");
        boolean resumable=dest.getName().endsWith(".mov");
        long resume=resumable&&tmp.isFile()?tmp.length():0; // 已在盘上的字节数，预算按这条的总长算
        boolean keepPart=resumable,restarted=false;
        try{
            if(resume>budget)return false; // 预算缩到连半截都装不下了，这轮不下
            while(true){
                conn=(HttpURLConnection)new URL(url).openConnection();
                conn.setConnectTimeout(8000);conn.setReadTimeout(30000);
                conn.setInstanceFollowRedirects(true);
                if(resume>0)conn.setRequestProperty("Range","bytes="+resume+"-");
                // setSSLSocketFactory 只在 HttpsURLConnection 上有；只对 sylvan 这个主机追加打包的 Apple 根。
                if(url.startsWith("https://sylvan.")&&conn instanceof javax.net.ssl.HttpsURLConnection)
                    ((javax.net.ssl.HttpsURLConnection)conn).setSSLSocketFactory(appleTrust(c));
                conn.connect();
                int code=conn.getResponseCode();
                if(code!=200&&code!=206){
                    if(code==416&&resume>0&&!restarted){
                        conn.disconnect();conn=null;tmp.delete();resume=0;restarted=true;continue;
                    }
                    if(code==416)keepPart=false;
                    return false;
                }
                long len=conn.getContentLengthLong(),total=-1;
                if(code==206){
                    long[] range=contentRange(conn.getHeaderField("Content-Range"));
                    if(range==null||range[0]!=resume||len>=0&&len!=range[1]-range[0]+1){
                        // 区间不连续时不能把响应接到旧字节后面；删掉半截，完整重下一次。
                        conn.disconnect();conn=null;
                        if(resume>0&&!restarted){tmp.delete();resume=0;restarted=true;continue;}
                        keepPart=false;return false;
                    }
                    total=range[2];
                }else{resume=0;total=len;} // 服务器不认 Range（200）：从头下，截断重写
                if(len>=0&&len>budget-resume||total>budget)return false;
                if(resume>0&&tmp.length()!=resume)return false;
                long written=0,mark=0;
                try(InputStream in=conn.getInputStream();FileOutputStream out=new FileOutputStream(tmp,resume>0)){
                    if(out.getChannel().position()!=resume)return false;
                    byte[] buf=new byte[64*1024];int n;
                    while((n=in.read(buf))>0){
                        out.write(buf,0,n);written+=n;
                        if(written>budget-resume)return false;
                        // 别的应用也在写盘，边下边看：真跌破下限或超出这一条的预算就半途放弃，半截留给续传。
                        if(written-mark>=(8L<<20)){mark=written;if(freeBytes(c)<floor)return false;}
                    }
                }
                long size=resume+written;
                if(len>=0&&written!=len||total>=0&&size!=total)return false;
                if(total>0&&resumable)
                    prefs(c).edit().putLong("aerial_size_"+stem(dest.getName()).replace('-','_'),total).apply();
                return tmp.renameTo(dest);
            }
        }catch(Exception e){return false;}
        finally{
            if(!keepPart&&tmp.isFile())tmp.delete();
            if(conn!=null)try{conn.disconnect();}catch(Exception ignored){}
        }
    }

    private static long[] contentRange(String value){
        if(value==null)return null;
        String[] parts=value.trim().split("\\s+");
        if(parts.length!=2||!parts[0].equalsIgnoreCase("bytes"))return null;
        String[] bounds=parts[1].split("/",-1);
        if(bounds.length!=2)return null;
        try{
            String[] span=bounds[0].split("-",-1);
            if(span.length!=2)return null;
            long start=Long.parseLong(span[0]),end=Long.parseLong(span[1]),total=Long.parseLong(bounds[1]);
            if(start<0||end<start||total<=end)return null;
            return new long[]{start,end,total};
        }catch(NumberFormatException e){return null;}
    }

    private static String read(Context c,String url) throws Exception {
        HttpURLConnection conn=(HttpURLConnection)new URL(url).openConnection();
        conn.setConnectTimeout(8000);conn.setReadTimeout(15000);
        try(InputStream in=conn.getInputStream();java.io.ByteArrayOutputStream out=new java.io.ByteArrayOutputStream()){
            byte[] buf=new byte[8192];int n;
            while((n=in.read(buf))>0)out.write(buf,0,n);
            return new String(out.toByteArray(),"UTF-8");
        }finally{conn.disconnect();}
    }

    /** sylvan 用 Apple 自家根签发，安卓默认信任库不认；只对这条主机追加打包的根证书。 */
    private static volatile SSLSocketFactory appleFactory;
    private static SSLSocketFactory appleTrust(Context c) throws Exception {
        SSLSocketFactory f=appleFactory;
        if(f!=null)return f;
        synchronized(WallSource.class){
            if(appleFactory==null){
                TrustManager[] base=defaultTrust();
                X509TrustManager apple=trustFor(appleRoot(c));
                SSLContext ctx=SSLContext.getInstance("TLS");
                ctx.init(null,new TrustManager[]{new X509TrustManager(){
                    public void checkClientTrusted(X509Certificate[] x,String a){}
                    public void checkServerTrusted(X509Certificate[] chain,String a) throws java.security.cert.CertificateException {
                        for(TrustManager t:base){try{((X509TrustManager)t).checkServerTrusted(chain,a);return;}catch(java.security.cert.CertificateException ignored){}}
                        apple.checkServerTrusted(chain,a);
                    }
                    public X509Certificate[] getAcceptedIssuers(){
                        ArrayList<X509Certificate> all=new ArrayList<>();
                        for(TrustManager t:base)all.addAll(Arrays.asList(((X509TrustManager)t).getAcceptedIssuers()));
                        return all.toArray(new X509Certificate[0]);
                    }
                }},null);
                appleFactory=ctx.getSocketFactory();
            }
            return appleFactory;
        }
    }

    private static TrustManager[] defaultTrust() throws Exception {
        javax.net.ssl.TrustManagerFactory tmf=javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
        tmf.init((java.security.KeyStore)null);
        return tmf.getTrustManagers();
    }

    private static X509TrustManager trustFor(X509Certificate root) throws Exception {
        java.security.KeyStore ks=java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType());
        ks.load(null,null);ks.setCertificateEntry("apple",root);
        javax.net.ssl.TrustManagerFactory tmf=javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        return (X509TrustManager)tmf.getTrustManagers()[0];
    }

    private static X509Certificate appleRoot(Context c) throws Exception {
        try(InputStream in=c.getResources().openRawResource(R.raw.apple_root_ca)){
            return (X509Certificate)CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
    }
}
