package cn.grlctv.yn;

import android.content.Context;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.*;
import android.widget.*;
import java.util.*;
import org.json.*;

/** Weather for the city chosen in Settings → 城市, or the main city of the TV's time zone until one is chosen.
 *  Chinese cities use their China Weather Network channel (weather.com.cn); world cities use Open-Meteo.
 *  The last forecast is kept, so Home shows it at once and offline. The card shows seven days; OK opens the
 *  full seven-day and three-hourly forecast. */
final class WeatherWidget extends Widget {
    static final long FRESH=30*60000L;
    static final float PAD=18,SLOTS_Y=52;
    final TextView city,temp,range,wind,error;
    final Glyph glyph;
    final LinearLayout slots;
    final View divider;
    boolean daily=true,focused;
    final Set<String> loading=new HashSet<>();
    JSONObject data;
    /** 0=第一城市（主城市），1=第二城市。只在插件内切换，不改任何设置，所以时钟两行不受影响。 */
    int slot=0;
    boolean hasSecond(){return secondCity()!=null;}
    Cities.City secondCity(){return Cities.byId(getContext(),host.prefs().getString("weather2_city",""));}
    Cities.City shownCity(){return slot==1?secondCity():selectedCity();}
    final Runnable tick=new Runnable(){public void run(){if(!active)return;load(false);timer.postDelayed(this,FRESH);}};

    WeatherWidget(Context context,WidgetBoard.Host host){
        super(context,host,WidgetBoard.width("weather"));
        Glyph pin=new Glyph(context).kind("pin").color(ink(0xB3));addView(pin,pos(10,10,PAD,13));
        float right=w-PAD;
        // City, temperature and the sky glyph sit close together: a half-character gap between each of them.
        // The city cap is the widest name that still leaves the temperature and glyph clear of the 高/低 column.
        LinearLayout head=new LinearLayout(context);head.setOrientation(LinearLayout.HORIZONTAL);head.setGravity(Gravity.CENTER_VERTICAL);
        city=text(cityName(),24,ink(0xFF),"sans-serif-medium");city.setSingleLine(true);city.setEllipsize(android.text.TextUtils.TruncateAt.END);city.setMaxWidth(px(100));legible(city);
        head.addView(city,new LinearLayout.LayoutParams(-2,-2));
        temp=text("—",24,ink(0xFF),"sans-serif-light");temp.setLetterSpacing(-.03f);legible(temp);
        LinearLayout.LayoutParams tlp=new LinearLayout.LayoutParams(-2,-2);tlp.leftMargin=px(13);head.addView(temp,tlp);
        glyph=new Glyph(context).kind("partly").color(ink(0xF2));
        LinearLayout.LayoutParams glp=new LinearLayout.LayoutParams(px(20),px(20));glp.leftMargin=px(11);head.addView(glyph,glp);
        addView(head,pos(-2,31,32,0));
        // High and low share the city row, at the city's size and height; the sky condition is the glyph past the temperature.
        range=text("",24,ink(0xF2),"sans-serif");range.setGravity(Gravity.RIGHT|Gravity.CENTER_VERTICAL);range.setSingleLine(true);legible(range);addView(range,pos(150,31,right-150,0));
        // The wind line gets a taller row of its own: it was touching the rule below it.
        wind=text("",14,ink(0xF2),"sans-serif");wind.setSingleLine(true);wind.setEllipsize(android.text.TextUtils.TruncateAt.END);legible(wind);addView(wind,pos(w-PAD*2,18,PAD,31));
        divider=new View(context);divider.setBackgroundColor(ink(0x1F));addView(divider,pos(w-PAD*2,1,PAD,50));
        slots=new LinearLayout(context);addView(slots,pos(w-PAD*2,42,PAD,SLOTS_Y));
        error=text("",16,ink(0xFF),"sans-serif");error.setGravity(Gravity.CENTER);error.setVisibility(GONE);legible(error);addView(error,pos(w-PAD*2,22,PAD,52));
        setFocusable(true);setFocusableInTouchMode(true);setSoundEffectsEnabled(false);setPivotX(px(w/2));setPivotY(px(WidgetBoard.ROW_H/2));
        // 聚焦卡片时上下键切换两座城市；只有一座城市时不拦截，交给 WidgetBoard 正常导航。
        setOnKeyListener((v,key,event)->{
            if(!focused||!hasSecond())return false;
            if(event.getAction()!=KeyEvent.ACTION_DOWN)return false;
            if(key==KeyEvent.KEYCODE_DPAD_UP||key==KeyEvent.KEYCODE_DPAD_DOWN){switchCity(key==KeyEvent.KEYCODE_DPAD_UP?1:-1);return true;}
            return false;
        });
        setOnFocusChangeListener((v,f)->{focused=f;paintFocus();if(f){heroNow();host.step(0);}});
        setOnClickListener(v->{host.open();press(this,1.04f);if(data==null){load(true);return;}host.weatherDetail(data,cityName(),slot);});
        // 记住上次切换到的城市；没选第二城市时始终停在第一城市。
        slot=host.prefs().getInt("weather_slot",0);
        if(slot!=0&&!hasSecond()){slot=0;host.prefs().edit().putInt("weather_slot",0).apply();}
        city.setText(cityName());
        // Only restore a cache that has the full seven days: a cache written before the seven-day parse worked would
        // otherwise keep showing four days for half an hour.
        try{
            String raw=host.prefs().getString(cacheKey(),"");
            if(!raw.isEmpty()&&keyFor(slot).equals(host.prefs().getString(cacheKey()+"_key",""))){
                JSONObject cached=new JSONObject(raw);
                JSONArray days=cached.optJSONArray("daily");
                if(days!=null&&days.length()>=7){data=cached;fill();}
            }
        }catch(JSONException ignored){}
        if(data==null)placeholder();
    }
    /** A city picked or located since the last paint: load() re-keys itself and refetches only then. */
    @Override void refresh(){load(false);}
    @Override void setActive(boolean value){
        boolean was=active;super.setActive(value);timer.removeCallbacks(tick);
        if(value&&!was)timer.post(tick);
    }
    private void paintFocus(){
        // 卡片不铺玻璃底，只留框线：未聚焦一条淡边，聚焦换亮边 + 原来的放大和上移。
        GradientDrawable bg=round(Color.TRANSPARENT,22);
        bg.setStroke(Math.max(1,px(focused?1.2f:.8f)),focused?(light()?0x4D000000:0xB3FFFFFF):(light()?0x14000000:0x1FFFFFFF));setBackground(bg);
        animate().cancel();float s=focused?1.04f:1;
        // A modest shadow: the card is large, and its shadow is drawn every frame.
        if(motion())animate().scaleX(s).scaleY(s).translationY(focused?-px(3):0).setDuration(focused?460:300).setInterpolator(focused?spring:ease).start();else{setScaleX(s);setScaleY(s);}
        setElevation(px(focused?10:0));
    }
    /** The selected city, or Miami in the promo demo (Promo). */
    private Cities.City selectedCity(){
        if(Promo.on){Cities.City c=Cities.byId(getContext(),"w:miami");if(c!=null)return c;}
        return Cities.selected(getContext(),host.prefs());
    }
    /** 当前显示的城市名（跟随 slot），而不是永远第一城市。 */
    String cityName(){if(Promo.on)return Promo.CITY;Cities.City c=shownCity();return c==null?selectedCity().name:c.name;}
    static boolean fahrenheit(android.content.SharedPreferences prefs){
        String unit=prefs.getString("temp_unit","auto");if(!unit.equals("auto"))return unit.equals("f");
        if(Promo.on)return true;
        // By the TV's time zone, not its language: many TVs outside the US run in US English.
        String zone=TimeZone.getDefault().getID();
        if(zone.startsWith("US/")||zone.equals("Pacific/Honolulu")||zone.startsWith("America/Indiana/")||zone.startsWith("America/Kentucky/")||zone.startsWith("America/North_Dakota/"))return true;
        return zone.startsWith("America/")&&Arrays.asList("New_York","Chicago","Denver","Los_Angeles","Phoenix","Anchorage","Adak","Boise","Detroit","Juneau","Menominee","Metlakatla","Nome","Sitka","Yakutat").contains(zone.substring(8));
    }
    private String cacheKey(){return slot==1?"weather2_json":"weather_json";}
    private String cacheAtKey(){return slot==1?"weather2_at":"weather_at";}
    private String keyFor(int s){Cities.City c=s==1?secondCity():selectedCity();return "v5|"+(c==null?"none":c.id)+"|"+(fahrenheit(host.prefs())?"F":"C");}
    private String key(){return slot+"|"+keyFor(slot);}
    void load(boolean force){
        final int s=slot;
        final Cities.City place=shownCity();
        if(place==null){
            if(slot!=0){slot=0;host.prefs().edit().putInt("weather_slot",0).apply();load(false);}
            return;
        }
        final String cacheIdentity=keyFor(s),requestKey=s+"|"+cacheIdentity,ck=cacheKey(),ak=cacheAtKey();
        if(!cacheIdentity.equals(host.prefs().getString(ck+"_key",""))){force=true;data=null;placeholder();}
        long at=host.prefs().getLong(ak,0);
        if(loading.contains(requestKey)||!force&&data!=null&&System.currentTimeMillis()-at<FRESH)return;
        loading.add(requestKey);final boolean f=fahrenheit(host.prefs());
        WidgetBoard.IO.execute(()->{
            JSONObject result=null;
            try{
                result=WeatherData.load(place,f);
                if(result==null||!result.has("current"))result=null;
            }catch(Exception e){android.util.Log.w("GrlcWeather","load "+place.id+" failed",e);}
            final JSONObject done=result;
            post(()->{
                loading.remove(requestKey);
                if(!requestKey.equals(key()))return;
                city.setText(place.name);
                if(done!=null){host.prefs().edit().putString(ck,done.toString()).putLong(ak,System.currentTimeMillis()).putString(ck+"_key",cacheIdentity).apply();data=done;fill();if(focused)heroNow();}
                else if(data!=null)showStale();
                else showError("暂时无法获取天气");});
        });
    }
    /** 插件内上下键切换城市：只在有两座城市时生效；切到新城市先显示它的缓存，再按需联网刷新。 */
    void switchCity(int direction){
        if(!hasSecond())return;
        int next=slot==0?1:0;   // 两座城市之间来回切
        if(next==slot)return;
        slot=next;host.prefs().edit().putInt("weather_slot",slot).apply();
        JSONObject cached=null;
        try{String raw=host.prefs().getString(cacheKey(),"");if(!raw.isEmpty()&&keyFor(slot).equals(host.prefs().getString(cacheKey()+"_key","")))cached=new JSONObject(raw);}catch(JSONException ignored){}
        data=cached;
        if(cached!=null){city.setText(shownCity().name);fill();if(focused)heroNow();}
        else placeholder();
        load(false);
    }
    /** Network failed but a saved forecast is on the card: keep it and write when it was fetched,
     *  rather than leaving the user to guess whether the numbers are from today. */
    private void showStale(){
        long at=host.prefs().getLong(cacheAtKey(),0);
        error.setText(at>0?"离线 · 上次 "+ago(at):"离线 · 上次的预报");
        error.setTextColor(ink(0xFF));   // 这一行平时给预警用暖色，离线提示回到普通墨色
        error.setVisibility(VISIBLE);
    }
    private String ago(long at){
        long minutes=Math.max(0,(System.currentTimeMillis()-at)/60000L);
        if(minutes<60)return minutes+" 分钟前";
        if(minutes<1440)return (minutes/60)+" 小时前";
        return (minutes/1440)+" 天前";
    }
    /** The card is translucent glass over the wallpaper, so white alone washes out on a bright sky or on water.
     *  A soft wide shadow only glows there, so every line carries a tight, dark one: 8px blur, 1px down, 70% black.
     *  The light theme's ink is already dark, so it gets none. */
    private void legible(TextView t){if(!light())t.setShadowLayer(px(4),0,px(1),0xB3000000);}
    private void placeholder(){city.setText(cityName());glyph.kind("cloud");temp.setTextColor(ink(0xFF));temp.setText("—");range.setText("");wind.setText("");slots.removeAllViews();error.setText("");error.setTextColor(ink(0xFF));error.setVisibility(GONE);}
    private void showError(String message){temp.setTextColor(ink(0xFF));temp.setText("—");range.setText("");wind.setText("");slots.removeAllViews();error.setTextColor(ink(0xFF));error.setText(message);error.setVisibility(VISIBLE);}
    private String deg(double v){return Math.round(v)+"°";}
    private double celsius(double v){return fahrenheit(host.prefs())?(v-32)*5/9:v;}
    /** A figure is coloured by how warm it is, in the scale set for Yunnan: below 5° deep blue, 5–15 light blue,
     *  15–24 green, 24–30 yellow, 30–35 orange, above 35 red. The figures are read as Celsius, whatever unit the
     *  TV shows, so the same weather always gets the same colour. */
    private int tempInk(double celsius){
        int t=(int)Math.round(celsius);
        if(light()){
            if(t<5)return 0xFF1F3FBF;
            if(t<15)return 0xFF0E7FB8;
            if(t<24)return 0xFF12884B;
            if(t<30)return 0xFFA8781A;
            if(t<=35)return 0xFFC4670F;
            return 0xFFC62828;
        }
        if(t<5)return 0xFF4C6FFF;
        if(t<15)return 0xFF55C8F0;
        if(t<24)return 0xFF4BD08B;
        if(t<30)return 0xFFFFC94D;
        if(t<=35)return 0xFFFF9A3D;
        return 0xFFFF5F5F;
    }
    private CharSequence rangeText(double high,double low){
        String hi=deg(high),lo=deg(low),line="高"+hi+" 低"+lo;
        SpannableString span=new SpannableString(line);
        span.setSpan(new ForegroundColorSpan(tempInk(celsius(high))),1,1+hi.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        span.setSpan(new ForegroundColorSpan(tempInk(celsius(low))),line.length()-lo.length(),line.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return span;
    }
    private void fill(){
        try{
            // 预警（alarmDZ）：有就占用备注行、用暖色写，没有就藏起来。离线时的「上次 …」仍由 showStale 写。
            String alert=data.optString("alert","");
            error.setVisibility(alert.isEmpty()?GONE:VISIBLE);
            error.setTextColor(0xFFFFB03A);
            error.setText(alert);
            JSONObject now=data.getJSONObject("current");
            temp.setText(deg(now.optDouble("temp")));
            temp.setTextColor(tempInk(celsius(now.optDouble("temp"))));
            glyph.kind(now.optString("kind","cloud"));
            JSONArray days=data.optJSONArray("daily");
            if(days!=null&&days.length()>0){
                JSONObject day=days.getJSONObject(0);
                range.setText(rangeText(day.optDouble("high"),day.optDouble("low")));
            }else range.setText("");
            String windText=now.optString("wind",""),humidity=now.optString("humidity","");
            StringBuilder detail=new StringBuilder();
            if(!windText.isEmpty())detail.append(windText);
            if(!humidity.isEmpty()){if(detail.length()>0)detail.append(" · ");detail.append("湿度").append(humidity);}
            wind.setText(detail);
            fillSlots(false);
        }catch(JSONException e){showError("暂时无法获取天气");}
    }
    /** Seven days (Today first) or the next eight three-hour slots. */
    private void fillSlots(boolean animate){
        if(data==null)return;
        Runnable build=()->{
            slots.removeAllViews();
            JSONArray series=data.optJSONArray(daily?"daily":"hourly");
            if(series==null)return;
            int count=daily?7:8;
            for(int i=0;i<Math.min(count,series.length());i++){
                JSONObject item=series.optJSONObject(i);if(item==null)continue;
                LinearLayout col=new LinearLayout(getContext());col.setOrientation(LinearLayout.VERTICAL);col.setGravity(Gravity.CENTER_HORIZONTAL|Gravity.CENTER_VERTICAL);
                TextView l=text(item.optString("label"),daily?9:9,ink(0xF2),"sans-serif-medium");l.setGravity(Gravity.CENTER);l.setSingleLine(true);l.setEllipsize(android.text.TextUtils.TruncateAt.END);legible(l);col.addView(l,new LinearLayout.LayoutParams(-1,px(11)));
                Glyph g=new Glyph(getContext()).kind(item.optString("kind","cloud")).color(ink(0xE6));LinearLayout.LayoutParams gp=new LinearLayout.LayoutParams(px(11),px(11));col.addView(g,gp);
                if(daily){
                    TextView hi=text(deg(item.optDouble("high")),10,ink(0xFF),"sans-serif-medium");hi.setGravity(Gravity.CENTER);legible(hi);col.addView(hi,new LinearLayout.LayoutParams(-1,px(10)));
                    TextView lo=text(deg(item.optDouble("low")),9,ink(0xE6),"sans-serif");lo.setGravity(Gravity.CENTER);legible(lo);col.addView(lo,new LinearLayout.LayoutParams(-1,px(9)));
                }else{
                    TextView v=text(deg(item.optDouble("temp")),10,ink(0xFF),"sans-serif-medium");v.setGravity(Gravity.CENTER);legible(v);col.addView(v,new LinearLayout.LayoutParams(-1,px(11)));
                }
                slots.addView(col,new LinearLayout.LayoutParams(0,-1,1));
            }
        };
        if(!animate||!motion()){build.run();return;}
        slots.animate().cancel();slots.animate().alpha(0).translationY(px(3)).setDuration(110).withEndAction(()->{build.run();slots.setTranslationY(-px(3));slots.animate().alpha(1).translationY(0).setDuration(300).setInterpolator(ease).start();}).start();
    }
    private void heroNow(){
        if(data==null){host.hero("weather",cityName(),error.getVisibility()==VISIBLE?error.getText()+"。按 OK 重试。":"正在加载天气预报…");return;}
        try{
            JSONObject now=data.getJSONObject("current"),day=null;
            JSONArray days=data.optJSONArray("daily");if(days!=null&&days.length()>0)day=days.getJSONObject(0);
            String title=cityName()+"  "+deg(now.optDouble("temp"));
            // The top line is capped to the hero's right half by MainActivity, so it reads as two short lines:
            // the sky with the wind and humidity, then today's high and low. Air quality stays on the OK page.
            String sky=now.optString("text",""),wind=now.optString("wind",""),humidity=now.optString("humidity","");
            StringBuilder first=new StringBuilder(sky);
            if(!wind.isEmpty()){if(first.length()>0)first.append(" · ");first.append(wind);}
            if(!humidity.isEmpty()){if(first.length()>0)first.append(" · ");first.append("湿度 ").append(humidity);}
            String limits=day==null?"":"最高 "+deg(day.optDouble("high"))+" 最低 "+deg(day.optDouble("low"));
            String detail=first.length()==0?limits:limits.isEmpty()?first.toString():first+"\n"+limits;
            host.hero("weather",title,detail);
        }catch(JSONException ignored){}
    }
}
