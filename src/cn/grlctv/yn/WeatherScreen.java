package cn.grlctv.yn;

import android.app.Activity;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import org.json.*;
import java.text.SimpleDateFormat;
import java.util.*;

/** Full-screen weather detail: seven daily cards, and the selected day's eight three-hour slots with wind.
 *  Opened from the Home weather card; Back closes it through MainActivity's overlay stack. */
final class WeatherScreen {
    private final Activity activity;
    private final FrameLayout overlay;
    private final JSONObject data;
    private final String city;
    private final JSONObject other;
    private final String otherCity;
    private final float unit;
    private final ArrayList<View> cards=new ArrayList<>();
    private LinearLayout hours;
    private TextView hoursTitle;
    private int selected;
    private int slot;                       // 0=当前进入的城市, 1=另一座城市
    private int renderId;                   // 每次重画递增，丢弃上一页残留的异步回调
    private final FrameLayout content;      // 可重建的城市内容

    /** 卡片事件、焦点请求和分时动画共用同一份“还是当前页”的判定，便于测试直接覆盖。 */
    static boolean stillCurrent(int id,int currentId,Object view,Object host){
        return id==currentId&&view==host;
    }

    private WeatherScreen(Activity activity,FrameLayout overlay,JSONObject data,String city,JSONObject other,String otherCity,float unit){
        this.activity=activity;this.overlay=overlay;this.data=data;this.city=city;
        this.other=other;this.otherCity=otherCity;this.slot=0;this.unit=unit;
        content=new FrameLayout(activity);
    }

    static void show(Activity activity,FrameLayout overlay,JSONObject data,String city,JSONObject other,String otherCity,float unit){
        WeatherScreen screen=new WeatherScreen(activity,overlay,data,city,other,otherCity,unit);
        screen.build();
    }

    static final class Selection{
        final JSONObject data;
        final String city;
        Selection(JSONObject data,String city){this.data=data;this.city=city;}
    }

    static Selection select(JSONObject data,String city,JSONObject other,String otherCity,int slot){
        JSONObject selected=slot==1?other:data;
        String name=slot==1?otherCity:city;
        if(selected==null){selected=data;name=city;}
        return new Selection(selected,name);
    }

    private int px(float v){return Math.round(v*unit);}
    private FrameLayout.LayoutParams pos(float w,float h,float x,float y){
        FrameLayout.LayoutParams p=new FrameLayout.LayoutParams(px(w),px(h));p.leftMargin=px(x);p.topMargin=px(y);return p;
    }
    private TextView text(String value,float size,int color,String font){
        TextView t=new TextView(activity);t.setText(value);t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,px(size));
        t.setTextColor(color);t.setTypeface(Typeface.create(font,Typeface.NORMAL));t.setIncludeFontPadding(false);return t;
    }
    private GradientDrawable shape(int color,float radius){
        GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(px(radius));return d;
    }

    private void build(){
        // 内容放进 content 容器，切换城市时可以整体清空重建。
        content.setClipChildren(false);content.setClipToPadding(false);
        overlay.addView(content,new FrameLayout.LayoutParams(-1,-1));
        render();
    }
    /** 上下键切换城市并重画；render() 末尾会把焦点给新页第一张卡片。 */
    private void switchSlot(){
        if(other==null)return;
        slot=slot==0?1:0;
        render();
    }
    /** 按当前 slot 重画整页。 */
    private void render(){
        final int id=++renderId;
        if(hours!=null)hours.animate().cancel();   // 旧分时条的动画不再持有 view
        content.removeAllViews();cards.clear();
        Selection selection=select(data,city,other,otherCity,slot);
        JSONObject d=selection.data;
        String name=selection.city;
        JSONObject now=d.optJSONObject("current");
        JSONArray days=d.optJSONArray("daily");
        JSONArray daySlots=d.optJSONArray("hourlyDays");
        if(now==null)now=new JSONObject();

        // Header —— 城市名恢复白色，和原来一致。
        TextView title=text(name,32,0xFFFFFFFF,"sans-serif-medium");title.setSingleLine(true);title.setEllipsize(TextUtils.TruncateAt.END);
        content.addView(title,pos(600,44,48,20));
        String meta=new SimpleDateFormat("M月d日 EEEE",Locale.CHINA).format(new Date());
        String source=d.optString("source","").equals("cn")?"中国天气网":"Open-Meteo";
        String updated=d.optString("updated","");
        if(!updated.isEmpty())meta+=" · 更新 "+updated;
        meta+=" · "+source;
        if(other!=null)meta+=" · 上下键切换城市";
        TextView metaView=text(meta,12,0x99FFFFFF,"sans-serif");content.addView(metaView,pos(700,20,48,61));

        TextView temp=text(Math.round(now.optDouble("temp"))+"°",64,0xFFFFFFFF,"sans-serif-light");
        temp.setLetterSpacing(-.03f);content.addView(temp,pos(190,82,47,80));
        TextView condition=text(now.optString("text",""),20,0xF2FFFFFF,"sans-serif-medium");
        content.addView(condition,pos(380,28,235,87));
        JSONObject today=days==null||days.length()==0?null:days.optJSONObject(0);
        String range="";
        if(today!=null)range="高 "+Math.round(today.optDouble("high"))+"°   低 "+Math.round(today.optDouble("low"))+"°";
        content.addView(text(range,14,0xD9FFFFFF,"sans-serif-medium"),pos(380,24,235,118));

        StringBuilder detail=new StringBuilder();
        String wind=now.optString("wind",""),humidity=now.optString("humidity",""),aqi=now.optString("aqi","");
        if(!wind.isEmpty())detail.append(wind);
        if(!humidity.isEmpty()){if(detail.length()>0)detail.append("  ·  ");detail.append("湿度 ").append(humidity);}
        if(!aqi.isEmpty()){if(detail.length()>0)detail.append("  ·  ");detail.append("空气质量 ").append(aqi);}
        if(today!=null&&!today.optString("wind","").isEmpty()){
            if(detail.length()>0)detail.append("  ·  ");detail.append("今日风 ").append(today.optString("wind"));
        }
        content.addView(text(detail.toString(),12,0xA6FFFFFF,"sans-serif"),pos(600,20,235,145));

        Glyph glyph=new Glyph(activity).kind(now.optString("kind","partly")).color(0xF2FFFFFF);
        content.addView(glyph,pos(64,64,820,74));
        View rule=new View(activity);rule.setBackgroundColor(0x26FFFFFF);content.addView(rule,pos(864,1,48,176));

        // Seven day cards
        if(days!=null){
            for(int i=0;i<Math.min(7,days.length());i++){
                JSONObject day=days.optJSONObject(i);if(day==null)continue;
                FrameLayout card=new FrameLayout(activity);
                card.setFocusable(true);card.setFocusableInTouchMode(true);card.setSoundEffectsEnabled(false);
                card.setClipChildren(false);card.setClipToPadding(false);
                final int index=i;
                card.setOnFocusChangeListener((v,f)->{
                    paint(card,f);
                    // 旧页卡片的延迟回调不能改写当前页的分时标题。
                    if(f&&stillCurrent(id,renderId,card.getParent(),content)){selected=index;showHours(day,true);}
                });
                // 上下键在两张城市的详细页间切换；焦点就在卡片上，这里一定能收到按键。
                card.setOnKeyListener((v,key,event)->{
                    if(other==null)return false;
                    if(event.getAction()!=KeyEvent.ACTION_DOWN)return false;
                    if(key==KeyEvent.KEYCODE_DPAD_UP||key==KeyEvent.KEYCODE_DPAD_DOWN){
                        switchSlot();
                        return true;
                    }
                    return false;
                });
                card.setOnClickListener(v->{
                    if(!stillCurrent(id,renderId,card.getParent(),content))return;
                    selected=index;showHours(day,false);
                });
                card.setContentDescription(day.optString("label")+"，"+day.optString("text")+"，最高"+Math.round(day.optDouble("high"))+"度，最低"+Math.round(day.optDouble("low"))+"度");
                card.addView(text(day.optString("label"),13,0xFFFFFFFF,"sans-serif-medium"),pos(100,18,10,8));
                card.addView(text(day.optString("month_day"),9.5f,0x80FFFFFF,"sans-serif"),pos(100,14,10,25));
                Glyph g=new Glyph(activity).kind(day.optString("kind","cloud")).color(0xE6FFFFFF);
                card.addView(g,pos(24,24,48,40));
                TextView desc=text(day.optString("text"),10.5f,0xD9FFFFFF,"sans-serif");desc.setSingleLine(true);desc.setEllipsize(TextUtils.TruncateAt.END);desc.setGravity(Gravity.CENTER);
                card.addView(desc,pos(100,14,10,64));
                String high=Math.round(day.optDouble("high"))+"°",low=Math.round(day.optDouble("low"))+"°";
                TextView temps=text(high+"  "+low,13,0xFFFFFFFF,"sans-serif-medium");temps.setGravity(Gravity.CENTER);
                android.text.SpannableString span=new android.text.SpannableString(high+"  "+low);
                span.setSpan(new android.text.style.ForegroundColorSpan(0x80FFFFFF),high.length()+2,span.length(),android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                temps.setText(span);card.addView(temps,pos(100,18,10,80));
                TextView windView=text(day.optString("wind"),9,0x8CFFFFFF,"sans-serif");
                windView.setSingleLine(true);windView.setEllipsize(TextUtils.TruncateAt.END);windView.setGravity(Gravity.CENTER);
                card.addView(windView,pos(100,13,10,99));
                paint(card,false);
                content.addView(card,pos(120,112,48+i*124,190));
                cards.add(card);
            }
        }

        // Hourly strip for the selected day
        hoursTitle=text("分时天气",14,0xFFFFFFFF,"sans-serif-medium");
        content.addView(hoursTitle,pos(700,22,48,316));
        hours=new LinearLayout(activity);hours.setOrientation(LinearLayout.HORIZONTAL);hours.setClipChildren(false);
        content.addView(hours,pos(864,146,48,340));
        TextView hint=text("左右选择日期  ·  "+(other!=null?"上下切换城市  ·  ":"")+"按返回关闭",11,0x66FFFFFF,"sans-serif");
        content.addView(hint,pos(600,18,48,510));

        if(!cards.isEmpty()){
            final View first=cards.get(0);
            // 只有当前这一页、且卡片仍挂在 content 上才给焦点；旧页的 post 不能抢焦点。
            content.post(()->{if(stillCurrent(id,renderId,first.getParent(),content))first.requestFocus();});
            if(days!=null&&days.length()>0)showHours(days.optJSONObject(0),false);
        }else if(daySlots!=null&&daySlots.length()>0){
            showHours(daySlots.optJSONObject(0),false);
        }
    }

    private void paint(FrameLayout card,boolean focused){
        GradientDrawable bg=shape(focused?0x33FFFFFF:0x12FFFFFF,12);
        bg.setStroke(px(focused?1.6f:1),focused?0xFFFFFFFF:0x1FFFFFFF);
        card.setBackground(bg);
        card.animate().cancel();
        if(focused)card.animate().scaleX(1.035f).scaleY(1.035f).setDuration(240).setInterpolator(new android.view.animation.PathInterpolator(.22f,1f,.36f,1f)).start();
        else{card.setScaleX(1);card.setScaleY(1);}
    }

    private void showHours(JSONObject day,boolean animate){
        if(day==null)return;
        String label=day.optString("label"),weekName=day.optString("week");
        // "周一 11/2 周一" reads wrong: the label is already the weekday for later cards.
        hoursTitle.setText("分时天气 · "+label+"  "+day.optString("month_day")+(weekName.isEmpty()||weekName.equals(label)?"":"  "+weekName));
        final JSONArray slots=slotsFor(day);
        Runnable build=()->{
            hours.removeAllViews();
            if(slots==null||slots.length()==0){
                TextView empty=text("这个城市暂时没有分时数据，请看上方日预报。",12,0x99FFFFFF,"sans-serif");
                empty.setGravity(Gravity.CENTER);hours.addView(empty,new LinearLayout.LayoutParams(-1,-1));return;
            }
            for(int i=0;i<Math.min(8,slots.length());i++){
                JSONObject slot=slots.optJSONObject(i);if(slot==null)continue;
                FrameLayout cell=new FrameLayout(activity);cell.setBackground(shape(0x12FFFFFF,10));
                TextView time=text(slot.optString("label"),12.5f,0xF2FFFFFF,"sans-serif-medium");time.setGravity(Gravity.CENTER);cell.addView(time,pos(100,18,2,7));
                Glyph g=new Glyph(activity).kind(slot.optString("kind","cloud")).color(0xE6FFFFFF);cell.addView(g,pos(25,25,39,29));
                TextView temp=text(Math.round(slot.optDouble("temp"))+"°",17,0xFFFFFFFF,"sans-serif-medium");temp.setGravity(Gravity.CENTER);cell.addView(temp,pos(100,24,2,56));
                TextView desc=text(slot.optString("text",""),10.5f,0xA6FFFFFF,"sans-serif");desc.setGravity(Gravity.CENTER);desc.setSingleLine(true);desc.setEllipsize(TextUtils.TruncateAt.END);cell.addView(desc,pos(98,14,1,82));
                String direction=slot.optString("wind_direction",slot.optString("wind",""));
                String level=slot.optString("wind_level","");
                TextView windDir=text(direction,9.5f,0x8CFFFFFF,"sans-serif");windDir.setGravity(Gravity.CENTER);windDir.setSingleLine(true);windDir.setEllipsize(TextUtils.TruncateAt.END);cell.addView(windDir,pos(100,13,2,100));
                if(!level.isEmpty()){TextView force=text(level,9.5f,0x8CFFFFFF,"sans-serif");force.setGravity(Gravity.CENTER);cell.addView(force,pos(100,13,2,114));}
                LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,px(146),1);if(i>0)lp.leftMargin=px(4);
                hours.addView(cell,lp);
            }
        };
        if(!animate){build.run();return;}
        final int id=renderId;final LinearLayout target=hours;
        target.animate().cancel();target.animate().alpha(0).translationY(px(3)).setDuration(100).withEndAction(()->{
            // 切城市后旧延时回调直接丢弃，不重建旧页的分时条。
            if(!stillCurrent(id,renderId,target,hours))return;
            build.run();target.setTranslationY(-px(2));target.animate().alpha(1).translationY(0).setDuration(240).start();
        }).start();
    }

    private JSONArray slotsFor(JSONObject day){
        JSONObject d=select(data,city,other,otherCity,slot).data;
        JSONArray groups=d.optJSONArray("hourlyDays");
        if(groups==null)return null;
        String date=day.optString("date","");
        for(int i=0;i<groups.length();i++){
            JSONObject group=groups.optJSONObject(i);
            if(group!=null&&date.equals(group.optString("date")))return group.optJSONArray("slots");
        }
        return null;
    }
}
