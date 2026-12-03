package cn.grlctv.yn;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.Iterator;
import java.util.HashSet;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Validates and applies one LAN patch atomically. The TV menus and browser therefore cannot overwrite each other silently. */
final class LanSettings {
    interface Provider{
        JSONObject options(String kind,String query);
        JSONObject status();
        ActionResult perform(String action,String id,boolean permanent);
        boolean houseAvailable();
        boolean inputsAvailable();
        boolean appInstalled(String packageName);
        boolean sceneValid(String scene);
    }
    static final class ActionResult{
        boolean ok;
        String error="",message="";
        JSONObject state;
    }
    static final class Result{
        boolean ok,conflict;
        String error="";
        final HashSet<String> keys=new HashSet<>();
        JSONObject state;
    }
    private final Context context;
    private final SharedPreferences prefs;
    private final Provider provider;
    private String lastFingerprint;

    LanSettings(Context context,SharedPreferences prefs,Provider provider){
        this.context=context.getApplicationContext();this.prefs=prefs;this.provider=provider;
    }
    private long revision(){return prefs.getLong(SettingSchema.REVISION,0);}
    private String fingerprint(){return SettingSchema.values(prefs).toString()+"|wall_file="+prefs.getString("wall_file","");}
    private void touchRevision(){
        String now=fingerprint();
        if(lastFingerprint==null){
            lastFingerprint=now;
            String saved=prefs.getString(SettingSchema.FINGERPRINT,null);
            if(saved==null){
                SettingSchema.edit(prefs).putString(SettingSchema.FINGERPRINT,now)
                        .putLong(SettingSchema.REVISION,revision()+1).apply();
            }else if(!saved.equals(now)){
                SettingSchema.edit(prefs).putString(SettingSchema.FINGERPRINT,now)
                        .putLong(SettingSchema.REVISION,revision()+1).apply();
            }
            return;
        }
        if(!now.equals(lastFingerprint)){
            SettingSchema.edit(prefs).putString(SettingSchema.FINGERPRINT,now)
                    .putLong(SettingSchema.REVISION,revision()+1).apply();
            lastFingerprint=now;
        }
    }
    JSONObject state(){
        synchronized(SettingSchema.LOCK){
            touchRevision();JSONObject values=SettingSchema.values(prefs);JSONObject out=new JSONObject();
            try{
                out.put("schema",1).put("revision",revision()).put("values",values).put("meta",SettingSchema.describe(context));
                JSONObject labels=new JSONObject();
                for(String key:new String[]{"weather_city_id","weather2_city"}){
                    String id=values.optString(key);Cities.City city=id.isEmpty()?null:Cities.byId(context,id);
                    labels.put(key,city==null?"":city.name+" · "+city.subtitle());
                }
                out.put("labels",labels);
                String wallpaperLabel;
                if(!prefs.getString("wall_file","").isEmpty())wallpaperLabel="手机照片";
                else if(!prefs.getString("wall_ext","").isEmpty())wallpaperLabel=prefs.getString("wall_ext","").equals("video")?"网络视频":"网络壁纸";
                else if(values.optJSONArray("wp_src")!=null&&values.optJSONArray("wp_src").length()>0)wallpaperLabel="桌面轮播";
                else wallpaperLabel="内置壁纸";
                out.put("wallpaperLabel",wallpaperLabel);
                out.put("status",provider.status());
                JSONObject caps=new JSONObject().put("house",provider.houseAvailable()).put("inputs",provider.inputsAvailable());
                out.put("capabilities",caps);
            }catch(Exception ignored){}
            return out;
        }
    }
    JSONObject options(String kind,String query){return provider.options(kind,query);}

    Result save(JSONObject request){
        Result result=new Result();synchronized(SettingSchema.LOCK){
            touchRevision();
            if(!request.has("baseRevision"))return fail(result,"缺少版本号，请刷新页面。");
            double base=request.optDouble("baseRevision",Double.NaN);
            if(Double.isNaN(base)||base!=Math.rint(base))return fail(result,"版本号无效，请刷新页面。");
            if((long)base!=revision()){
                result.conflict=true;result.state=state();return fail(result,"设置已在电视上发生变化，请确认后重试。");
            }
            JSONObject patch=request.optJSONObject("settings");
            if(patch==null)return fail(result,"没有收到设置。");
            JSONObject current=SettingSchema.values(prefs),normalized=new JSONObject();
            HashSet<String> userChanged=new HashSet<>(),explicit=new HashSet<>();
            try{
                if(request.has("dirty")){
                    JSONArray dirty=request.getJSONArray("dirty");
                    for(int i=0;i<dirty.length();i++){
                        String key=dirty.getString(i);
                        if(!patch.has(key)||(!SettingSchema.contains(key)&&!key.equals("widget_off")))return fail(result,"修改项不正确，请刷新页面。");
                        explicit.add(key);
                    }
                }
                Iterator<String> patchKeys=patch.keys();while(patchKeys.hasNext()){
                    String key=patchKeys.next();
                    if(!SettingSchema.contains(key)&&!key.equals("widget_off"))return fail(result,"不支持的设置项。");
                    Object value=normalize(key,patch.get(key));
                    normalized.put(key,value);
                    if(explicit.contains(key)||!same(value,current.opt(key)))userChanged.add(key);
                }
                crossEffects(normalized,userChanged);
                HashSet<String> applied=new HashSet<>(userChanged);
                Iterator<String> accepted=normalized.keys();while(accepted.hasNext()){
                    String key=accepted.next();if(!same(normalized.get(key),current.opt(key)))applied.add(key);
                }
                if(applied.isEmpty()){result.ok=true;result.state=state();return result;}
                SharedPreferences.Editor editor=SettingSchema.edit(prefs);
                Iterator<String> changed=applied.iterator();while(changed.hasNext()){
                    String key=changed.next();
                    Object value=normalized.get(key);result.keys.add(key);
                    if(key.equals("widget_order")){
                        JSONArray a=(JSONArray)value;editor.putString(key,SettingSchema.storedWidgets(a));
                        JSONArray off=normalized.has("widget_off")?normalized.getJSONArray("widget_off"):current.getJSONArray("widget_off");
                        editor.putString("widget_off",storedList(off,SettingSchema.WIDGETS));
                    }else if(key.equals("widget_off")){
                        if(!normalized.has("widget_order"))editor.putString(key,storedList((JSONArray)value,SettingSchema.WIDGETS));
                    }else if(value instanceof Boolean)editor.putBoolean(key,(Boolean)value);
                    else if(value instanceof Integer)editor.putInt(key,(Integer)value);
                    else if(value instanceof JSONArray)editor.putString(key,SettingSchema.storedList((JSONArray)value,SettingSchema.field(key).key.equals("wp_src")?SettingSchema.WP_VALUES:SettingSchema.SS_VALUES));
                    else if(value instanceof JSONObject)editor.putString(key,value.toString());
                    else editor.putString(key,String.valueOf(value));
                }
                if(userChanged.contains("wallpaper")){
                    editor.putString("wall_ext","").remove("wall_file");
                }
                editor.putLong(SettingSchema.REVISION,revision()+1).apply();
                lastFingerprint=fingerprint();
                SettingSchema.edit(prefs).putString(SettingSchema.FINGERPRINT,lastFingerprint).apply();
                result.ok=true;result.state=state();
            }catch(Exception e){return fail(result,"设置格式不正确，请刷新页面后重试。");}
        }
        return result;
    }
    ActionResult act(JSONObject request){
        ActionResult result=new ActionResult();synchronized(SettingSchema.LOCK){
            try{
                String action=request.optString("action");
                if(!action.equals("delete_video")&&!action.equals("clear_cache")&&!action.equals("restore_video"))return actionFail(result,"不支持的操作。");
                String id=request.optString("id");
                if(!action.equals("clear_cache")&&(id.isEmpty()||id.length()>64))return actionFail(result,"没有收到视频。");
                if(action.equals("clear_cache")&&!id.isEmpty())return actionFail(result,"操作参数不正确。");
                if(request.has("permanent")&&!(request.get("permanent")instanceof Boolean))return actionFail(result,"操作参数不正确。");
                boolean permanent=request.optBoolean("permanent",false);
                if(permanent&&!action.equals("delete_video"))return actionFail(result,"操作参数不正确。");
                ActionResult performed=provider.perform(action,id,permanent);
                if(performed==null)return actionFail(result,"操作没有完成。");
                result=performed;
                result.state=state();
                return result;
            }catch(Exception e){return actionFail(result,"操作格式不正确，请刷新页面后重试。");}
        }
    }
    private ActionResult actionFail(ActionResult result,String error){result.ok=false;result.error=error;result.state=state();return result;}
    private Result fail(Result result,String error){result.error=error;if(result.state==null)result.state=state();return result;}
    private void crossEffects(JSONObject patch,HashSet<String> changed)throws Exception{
        if(changed.contains("wallpaper")){
            patch.put("wp_src",new JSONArray());
        }
        if(changed.contains("weather_city_id")){
            String city=patch.getString("weather_city_id");
            if(!city.isEmpty())patch.put("weather_city_auto",false);
        }
        if(changed.contains("weather2_city")){
            String city=patch.getString("weather2_city");
            if(!city.isEmpty())patch.put("clock_w2",true);
        }
    }
    private Object normalize(String key,Object value)throws Exception{
        if(key.equals("widget_off")){
            if(!(value instanceof JSONArray))throw new IllegalArgumentException();
            JSONArray a=(JSONArray)value;if(a.length()>SettingSchema.WIDGETS.length)throw new IllegalArgumentException();
            JSONArray out=new JSONArray();HashSet<String> seen=new HashSet<>();
            for(int i=0;i<a.length();i++){String id=a.optString(i);if(!java.util.Arrays.asList(SettingSchema.WIDGETS).contains(id)||!seen.add(id))throw new IllegalArgumentException();out.put(id);}
            if(!provider.houseAvailable()&&!WidgetBoard.on(prefs,"house"))addWidget(out,seen,"house");
            if(!provider.inputsAvailable()&&!WidgetBoard.on(prefs,"inputs"))addWidget(out,seen,"inputs");
            return out;
        }
        SettingSchema.Field f=SettingSchema.field(key);
        switch(f.type){
            case"bool":if(!(value instanceof Boolean))throw new IllegalArgumentException();return value;
            case"int":return integer(value,0,1000000);
            case"choice":{
                boolean numeric=f.value instanceof Number;
                if(numeric){int n=integer(value,0,1000000);for(int i=0;i<f.choices.length();i++)if(n==Integer.parseInt(f.choices.getJSONObject(i).getString("value")))return n;throw new IllegalArgumentException();}
                String s=string(value,128).trim();for(int i=0;i<f.choices.length();i++)if(s.equals(f.choices.getJSONObject(i).getString("value")))return s;throw new IllegalArgumentException();
            }
            case"list":{
                if(!(value instanceof JSONArray))throw new IllegalArgumentException();JSONArray a=(JSONArray)value;String[] allowed=f.key.equals("wp_src")?SettingSchema.WP_VALUES:SettingSchema.SS_VALUES;
                JSONArray out=new JSONArray();HashSet<String> seen=new HashSet<>();if(a.length()>allowed.length)throw new IllegalArgumentException();
                for(int i=0;i<a.length();i++){String v=a.getString(i);if(!java.util.Arrays.asList(allowed).contains(v)||!seen.add(v))throw new IllegalArgumentException();out.put(v);}
                return out;
            }
            case"widgets":{
                if(!(value instanceof JSONArray))throw new IllegalArgumentException();JSONArray a=(JSONArray)value;if(a.length()!=SettingSchema.WIDGETS.length)throw new IllegalArgumentException();
                HashSet<String> seen=new HashSet<>();for(int i=0;i<a.length();i++){String id=a.getString(i);if(!java.util.Arrays.asList(SettingSchema.WIDGETS).contains(id)||!seen.add(id))throw new IllegalArgumentException();}
                return a;
            }
            case"text":{
                String s=string(value,24).trim();if(s.indexOf('\n')>=0||s.indexOf('\r')>=0)throw new IllegalArgumentException();return s;
            }
            case"city":case"city2":{
                String s=string(value,64).trim();if(!s.isEmpty()&&Cities.byId(context,s)==null)throw new IllegalArgumentException();return s;
            }
            case"cap":{
                if(value instanceof Number){int n=integer(value,64,8192);return String.valueOf(n);}
                String s=string(value,16).trim();if(s.equals("auto")||s.equals("off"))return s;
                try{int n=Integer.parseInt(s);if(n<64||n>8192)throw new IllegalArgumentException();return String.valueOf(n);}catch(NumberFormatException e){throw new IllegalArgumentException();}
            }
            case"scenes":{
                if(!(value instanceof JSONObject))throw new IllegalArgumentException();JSONObject in=(JSONObject)value,out;try{out=new JSONObject(prefs.getString(key,"{}"));}catch(Exception invalid){out=new JSONObject();}if(in.length()>16)throw new IllegalArgumentException();
                Iterator<String> sceneKeys=in.keys();while(sceneKeys.hasNext()){
                    String scene=sceneKeys.next();
                    if(!provider.sceneValid(scene))throw new IllegalArgumentException();String pkg=string(in.get(scene),255).trim();
                    if(!pkg.isEmpty()&&(!validPackage(pkg)||!provider.appInstalled(pkg)))throw new IllegalArgumentException();out.put(scene,pkg);
                }
                return out;
            }
            default:throw new IllegalArgumentException();
        }
    }
    private static void addWidget(JSONArray out,HashSet<String> seen,String id){if(seen.add(id))out.put(id);}
    private static boolean validPackage(String value){return value.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+");}
    private static String string(Object value,int max)throws Exception{if(!(value instanceof String)||((String)value).length()>max)throw new IllegalArgumentException();return (String)value;}
    private static int integer(Object value,int min,int max)throws Exception{
        if(!(value instanceof Number)&&!(value instanceof String))throw new IllegalArgumentException();
        if(value instanceof String&&!((String)value).matches("-?[0-9]+"))throw new IllegalArgumentException();
        double d=Double.parseDouble(String.valueOf(value));if(d!=Math.rint(d)||d<min||d>max)throw new IllegalArgumentException();return (int)d;
    }
    private static boolean same(Object a,Object b){
        if(a==null)return b==null;if(b==null)return false;
        if(a instanceof JSONArray&&b instanceof JSONArray)return a.toString().equals(b.toString());
        if(a instanceof JSONObject&&b instanceof JSONObject)return a.toString().equals(b.toString());
        return a.equals(b);
    }
    private static String storedList(JSONArray a,String[] allowed){return SettingSchema.storedList(a,allowed);}
}
