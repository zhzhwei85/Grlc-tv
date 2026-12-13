package cn.grlctv.yn;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** The adjustable settings shared by the TV menus and the LAN page. Internal caches and actions never appear here. */
final class SettingSchema {
    static final String REVISION="lan_settings_rev";
    static final String FINGERPRINT="lan_settings_fingerprint";
    static final Object LOCK=new Object();
    static final String[] WIDGETS=WidgetBoard.IDS;
    static final String[] WP_VALUES={"builtin","mine","online","video"};
    static final String[] SS_VALUES={"sync","builtin","mine","online","video"};
    private static final String[] WP_LABELS={"内置壁纸","我的壁纸","网络壁纸","网络视频"};
    private static final String[] SS_LABELS={"与桌面壁纸同步","内置壁纸","我的壁纸","网络壁纸","网络视频"};
    private static final LinkedHashMap<String,Field> FIELDS=fields();
    private SettingSchema(){}
    static SharedPreferences.Editor edit(SharedPreferences prefs){return new LockedEditor(prefs.edit());}
    private static final class LockedEditor implements SharedPreferences.Editor{
        private final SharedPreferences.Editor editor;
        LockedEditor(SharedPreferences.Editor editor){this.editor=editor;}
        @Override public SharedPreferences.Editor putInt(String key,int value){editor.putInt(key,value);return this;}
        @Override public SharedPreferences.Editor putLong(String key,long value){editor.putLong(key,value);return this;}
        @Override public SharedPreferences.Editor putFloat(String key,float value){editor.putFloat(key,value);return this;}
        @Override public SharedPreferences.Editor putBoolean(String key,boolean value){editor.putBoolean(key,value);return this;}
        @Override public SharedPreferences.Editor putString(String key,String value){editor.putString(key,value);return this;}
        @Override public SharedPreferences.Editor putStringSet(String key,Set<String> values){editor.putStringSet(key,values);return this;}
        @Override public SharedPreferences.Editor remove(String key){editor.remove(key);return this;}
        @Override public SharedPreferences.Editor clear(){editor.clear();return this;}
        @Override public void apply(){synchronized(LOCK){editor.apply();}}
        @Override public boolean commit(){synchronized(LOCK){return editor.commit();}}
    }

    static final class Field{
        final String key,group,label,type,help;
        final Object value;
        final JSONArray choices;
        Field(String key,String group,String label,String type,Object value){
            this(key,group,label,type,value,null,null);
        }
        Field(String key,String group,String label,String type,Object value,JSONArray choices,String help){
            this.key=key;this.group=group;this.label=label;this.type=type;this.value=value;this.choices=choices;this.help=help;
        }
    }
    private static Field bool(String k,String g,String l,boolean v){return new Field(k,g,l,"bool",v);}
    private static Field integer(String k,String g,String l,int v,int min,int max){return new Field(k,g,l,"int",v,choices(min,max),null);}
    private static Field choice(String k,String g,String l,String v,String[] values,String[] labels){return new Field(k,g,l,"choice",v,choices(values,labels),null);}
    private static Field integerChoice(String k,String g,String l,int v,String[] values,String[] labels){return new Field(k,g,l,"choice",v,choices(values,labels),null);}
    private static Field list(String k,String g,String l,String v,String[] values,String[] labels){return new Field(k,g,l,"list",v,choices(values,labels),null);}
    private static JSONArray choices(int min,int max){JSONArray a=new JSONArray();for(int i=min;i<=max;i++)a.put(choice(String.valueOf(i),String.valueOf(i)));return a;}
    private static JSONArray choices(String[] values,String[] labels){JSONArray a=new JSONArray();for(int i=0;i<values.length;i++)a.put(choice(values[i],labels[i]));return a;}
    private static JSONArray indexedChoices(String[] labels){JSONArray a=new JSONArray();for(int i=0;i<labels.length;i++)a.put(choice(String.valueOf(i),labels[i]));return a;}
    private static JSONArray capChoices(){
        JSONArray a=new JSONArray().put(choice(WallSource.CAP_AUTO,"自动 · 按分区容量"));
        for(int mb:WallSource.CAP_CHOICES)a.put(choice(String.valueOf(mb),capSpace((long)mb<<20)));
        return a.put(choice(WallSource.CAP_OFF,"关闭 · 不缓存网络视频"));
    }
    private static String capSpace(long bytes){return bytes>=(1L<<30)?String.format(Locale.US,"%.1f GB",bytes/1073741824f):Math.max(0,bytes>>20)+" MB";}
    private static JSONObject choice(String value,String label){JSONObject o=new JSONObject();try{o.put("value",value).put("label",label);}catch(Exception ignored){}return o;}
    private static Field wallpaper(){
        String[] values=new String[MainActivity.WALLPAPERS.length],labels=MainActivity.WALLPAPERS;
        for(int i=0;i<values.length;i++)values[i]=String.valueOf(i);
        return new Field("wallpaper","appearance","内置壁纸","choice",0,choices(values,labels),"选择后会结束手机照片和网络壁纸的单张模式。");
    }
    private static LinkedHashMap<String,Field> fields(){
        LinkedHashMap<String,Field> f=new LinkedHashMap<>();
        f.put("wallpaper",wallpaper());
        f.put("wp_src",list("wp_src","appearance","壁纸内容","",WP_VALUES,WP_LABELS));
        f.put("vid_quality",choice("vid_quality","appearance","视频清晰度","auto",new String[]{"auto","1080","4k"},new String[]{"自动 · 按屏幕、解码器和空间","1080p · 优先 HEVC","4K · HEVC"}));
        f.put("vid_cap",new Field("vid_cap","appearance","视频缓存上限","cap",WallSource.CAP_AUTO,capChoices(),"固定档位与电视端一致；自定义范围 64–8192 MB。"));
        f.put("ss_interval",integerChoice("ss_interval","appearance","壁纸轮播时间",60,new String[]{"10","30","60","180","300"},new String[]{"10 秒","30 秒","1 分钟","3 分钟","5 分钟"}));
        f.put("text_size",integerChoice("text_size","appearance","大字号",0,new String[]{"0","1"},new String[]{"标准","大"}));
        f.put("night_mode",choice("night_mode","appearance","夜间模式","off",new String[]{"off","auto"},new String[]{"关闭","日落—日出"}));
        f.put("verse",bool("verse","appearance","诗歌",true));
        f.put("name",new Field("name","appearance","贵姓芳名","text","",null,"最多 24 个字符。"));
        f.put("ss_src",list("ss_src","saver","屏保内容","mine",SS_VALUES,SS_LABELS));
        f.put("ss_minutes",new Field("ss_minutes","saver","屏保时长","choice",0,choices(new String[]{"0","1","3","5","10","30"},new String[]{"关闭","1 分钟","3 分钟","5 分钟","10 分钟","30 分钟"}),null));
        f.put("ss_clock",bool("ss_clock","saver","屏保时钟",false));
        f.put("ss_clock_pos",new Field("ss_clock_pos","saver","屏保时钟位置","choice",0,indexedChoices(MainActivity.SAVER_PLACES),null));
        f.put("ss_clock_size",new Field("ss_clock_size","saver","屏保时钟大小","choice",1,indexedChoices(MainActivity.CLOCK_SIZES),null));
        f.put("ss_w1",bool("ss_w1","saver","屏保天气 · 第一城市",true));
        f.put("ss_w2",bool("ss_w2","saver","屏保天气 · 第二城市",false));
        f.put("ss_holiday",new Field("ss_holiday","saver","屏保节日","bool",true,null,"屏保时钟最后一行的节日，独立于首页时钟；默认开启。"));
        f.put("ss_vid_sound",bool("ss_vid_sound","saver","屏保视频声音",true));
        f.put("motion",bool("motion","motion","流畅动画",true));
        f.put("ambient",bool("ambient","motion","动态壁纸",true));
        f.put("sound",bool("sound","motion","导航音效",true));
        f.put("widget_order",new Field("widget_order","home","首页小组件","widgets","",null,null));
        f.put("clock",bool("clock","home","首页时钟",true));
        f.put("clock_pos",new Field("clock_pos","home","时钟位置","choice",0,indexedChoices(MainActivity.CLOCK_PLACES),null));
        f.put("clock_size",new Field("clock_size","home","时钟大小","choice",1,indexedChoices(MainActivity.CLOCK_SIZES),null));
        f.put("weather_city_id",new Field("weather_city_id","home","第一城市 · 手动","city","",null,"手动选择城市后会关闭自动定位。"));
        f.put("weather_city_auto",bool("weather_city_auto","home","第一城市 · 自动定位",true));
        f.put("clock_w1",bool("clock_w1","home","时钟天气 · 第一城市",true));
        f.put("clock_w2",bool("clock_w2","home","时钟天气 · 第二城市",false));
        f.put("clock_holiday",new Field("clock_holiday","home","时钟节日","bool",true,null,"首页时钟最后一行的节日（含国家公祭日），默认开启；关闭后只影响首页，不影响屏保。"));
        f.put("weather2_city",new Field("weather2_city","home","第二城市 · 手动","city2","",null,"选择后会打开首页时钟的第二城市天气。"));
        f.put("clock_idle_hide",bool("clock_idle_hide","home","空闲隐藏时钟",true));
        f.put("temp_unit",choice("temp_unit","home","温度单位","auto",new String[]{"auto","c","f"},new String[]{"自动","摄氏度","华氏度"}));
        f.put("scene_app_packages",new Field("scene_app_packages","home","场景应用","scenes","{}",null,"仅绑定已安装应用；留空表示只执行场景。"));
        f.put("boot_start",bool("boot_start","system","开机自启",false));
        return f;
    }
    static boolean contains(String key){return FIELDS.containsKey(key);}
    static Field field(String key){return FIELDS.get(key);}
    static String[] keys(){return FIELDS.keySet().toArray(new String[0]);}
    static String groupLabel(String group){switch(group){case"appearance":return"外观";case"saver":return"屏保";case"motion":return"动态与声音";case"home":return"首页";default:return"系统";}}
    static String widgetLabel(String id){return WidgetBoard.title(id);}

    static JSONObject describe(){
        JSONObject out=new JSONObject();JSONArray groups=new JSONArray();String group="";
        try{
            out.put("schema",1);
            for(Field f:FIELDS.values()){
                if(!f.group.equals(group)){group=f.group;JSONObject g=new JSONObject();g.put("id",group).put("label",groupLabel(group)).put("fields",new JSONArray());groups.put(g);}
                JSONObject g=groups.getJSONObject(groups.length()-1),meta=new JSONObject();
                meta.put("key",f.key).put("label",f.label).put("type",f.type).put("help",f.help==null?"":f.help);
                if(f.choices!=null)meta.put("choices",f.choices);
                if(f.key.equals("wallpaper"))meta.put("related","wall_file");
                if(f.key.equals("widget_order"))meta.put("related","widget_off");
                g.getJSONArray("fields").put(meta);
            }
            JSONArray widgets=new JSONArray();for(String id:WIDGETS)widgets.put(choice(id,widgetLabel(id)));
            out.put("groups",groups).put("widgets",widgets);
        }catch(Exception ignored){}
        return out;
    }
    static JSONObject describe(Context context){
        JSONObject out=describe();if(context==null)return out;
        try{
            JSONArray groups=out.getJSONArray("groups");
            for(int i=0;i<groups.length();i++){
                JSONArray fields=groups.getJSONObject(i).getJSONArray("fields");
                for(int j=0;j<fields.length();j++){
                    JSONObject field=fields.getJSONObject(j);if(!field.getString("key").equals("vid_cap"))continue;
                    JSONArray choices=field.getJSONArray("choices");
                    choices.getJSONObject(0).put("label","自动 · 按分区容量（"+capSpace(WallSource.autoCapBytes(context))+"）");
                }
            }
        }catch(Exception ignored){}
        return out;
    }
    static Object read(SharedPreferences prefs,String key){
        Field f=FIELDS.get(key);if(f==null)return null;
        switch(f.type){
            case"bool":return key.equals("weather_city_auto")?Cities.autoLocated(prefs):prefs.getBoolean(key,(Boolean)f.value);
            case"int":return prefs.getInt(key,(Integer)f.value);
            case"choice":return f.value instanceof Number?prefs.getInt(key,((Number)f.value).intValue()):prefs.getString(key,(String)f.value);
            case"list":return ordered(prefs.getString(key,(String)f.value),f.key.equals("wp_src")?WP_VALUES:SS_VALUES);
            case"widgets":return new JSONArray(WidgetBoard.order(prefs));
            case"city":case"city2":case"text":return prefs.getString(key,(String)f.value);
            case"cap":return prefs.getString(key,(String)f.value);
            case"scenes":return map(prefs.getString(key,"{}"));
            default:return f.value;
        }
    }
    private static JSONArray ordered(String raw,String[] allowed){
        JSONArray a=new JSONArray();for(String v:raw.split(","))if(Arrays.asList(allowed).contains(v))a.put(v);return a;
    }
    private static JSONObject map(String raw){try{return new JSONObject(raw);}catch(Exception ignored){return new JSONObject();}}
    static JSONObject values(SharedPreferences prefs){
        JSONObject values=new JSONObject();
        for(String key:FIELDS.keySet())try{values.put(key,read(prefs,key));}catch(Exception ignored){}
        JSONArray off=new JSONArray();for(String id:WIDGETS)if(!WidgetBoard.on(prefs,id))off.put(id);
        try{values.put("widget_off",off);}catch(Exception ignored){}
        return values;
    }
    static String storedList(JSONArray array,String[] allowed){
        ArrayList<String> out=new ArrayList<>();HashSet<String> seen=new HashSet<>();
        for(int i=0;i<array.length();i++){String v=array.optString(i);if(Arrays.asList(allowed).contains(v)&&seen.add(v))out.add(v);}
        return android.text.TextUtils.join(",",out);
    }
    static String storedWidgets(JSONArray array){
        ArrayList<String> out=new ArrayList<>();HashSet<String> seen=new HashSet<>();
        for(int i=0;i<array.length();i++){String v=array.optString(i);if(Arrays.asList(WIDGETS).contains(v)&&seen.add(v))out.add(v);}
        return android.text.TextUtils.join(",",out);
    }
}
