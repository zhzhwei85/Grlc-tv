package cn.grlctv.yn;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Fetches a forecast and returns it in one small shape the weather card can draw:
 *  {current:{temp,text,kind,...}, daily:[7 days], hourly:[next 8 slots], hourlyDays:[7 days × up to 8 slots]}.
 *  Chinese cities use China Weather Network (weather.com.cn) and their AREAID channel, the same service and
 *  channel the website itself uses. World cities use Open-Meteo with their coordinates. */
final class WeatherData {
    static final String UA="Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) grlcTV/1.0";
    private static final Pattern SKY_ITEM=Pattern.compile("<li class=\"sky[^\"]*\"[^>]*>(.*?)</li>",Pattern.DOTALL);
    private static final Pattern WEA=Pattern.compile("<p[^>]*class=\"wea\"[^>]*>(.*?)</p>",Pattern.DOTALL);
    private static final Pattern TEM=Pattern.compile("<p class=\"tem\">(.*?)</p>",Pattern.DOTALL);
    private static final Pattern WIN=Pattern.compile("<p class=\"win\">(.*?)</p>",Pattern.DOTALL);
    private static final Pattern TAG=Pattern.compile("<[^>]+>");
    private static final Pattern DAY_NUMBER=Pattern.compile("(\\d{1,2})日");
    private static final Pattern SLOT_DATE=Pattern.compile("(\\d{1,2})日(\\d{1,2})时");
    private static final Pattern DEGREE=Pattern.compile("(-?\\d+(?:\\.\\d+)?)\\s*[°℃]");
    private static final Pattern WIND_TITLE=Pattern.compile("title=\"([^\"]*风)\"");
    private static final Pattern DAY_ICON=Pattern.compile("png40\\s+d(\\d{1,2})");
    private static final Pattern NIGHT_ICON=Pattern.compile("png40\\s+n(\\d{1,2})");
    // The 8–15 day page: one <span class="time"> item per day, followed by its icons, text, range and wind.
    private static final Pattern LONG_ITEM=Pattern.compile("<span class=\"time\">(.*?)</span>(.*?)(?=<span class=\"time\">|$)",Pattern.DOTALL);
    private static final Pattern LONG_ICON=Pattern.compile("png30\\s+[dn](\\d{1,2})");
    private static final Pattern LONG_WEA=Pattern.compile("<span class=\"wea\"[^>]*>(.*?)</span>",Pattern.DOTALL);
    private static final Pattern LONG_TEM=Pattern.compile("<span class=\"tem\">(.*?)</span>",Pattern.DOTALL);
    private static final Pattern LONG_WIND=Pattern.compile("<span class=\"wind\"[^>]*>(.*?)</span>.*?<span class=\"wind1\"[^>]*>(.*?)</span>",Pattern.DOTALL);

    private static final long FRESH=30*60000L;
    static final long WAIT_LIMIT_MS=120000L;     // 只兜底真正卡死的请求，正常弱网取数行为不变
    private static final HashMap<String,JSONObject> MEMORY=new HashMap<>();
    private static final HashMap<String,Long> FETCHED=new HashMap<>();
    private static final HashSet<String> INFLIGHT=new HashSet<>();

    /** The clock and the weather card ask for the same city at startup; one fetch serves both. */
    static JSONObject load(Cities.City city,boolean fahrenheit)throws Exception{
        String key=city.id+"|"+(fahrenheit?"F":"C");
        synchronized(WeatherData.class){
            long deadline=System.currentTimeMillis()+WAIT_LIMIT_MS;
            while(INFLIGHT.contains(key)){
                JSONObject ready=MEMORY.get(key);Long at=FETCHED.get(key);
                if(ready!=null&&at!=null&&System.currentTimeMillis()-at<FRESH)return ready;
                long left=deadline-System.currentTimeMillis();
                if(left<=0)return null;   // 让调用方回退到自己的缓存，而不是无限等下去
                try{WeatherData.class.wait(Math.min(500,left));}catch(InterruptedException e){Thread.currentThread().interrupt();throw new InterruptedException();}
            }
            JSONObject ready=MEMORY.get(key);Long at=FETCHED.get(key);
            if(ready!=null&&at!=null&&System.currentTimeMillis()-at<FRESH)return ready;
            INFLIGHT.add(key);
        }
        try{
            JSONObject result=city.china?china(city,fahrenheit):world(city,fahrenheit);
            synchronized(WeatherData.class){
                if(result!=null){MEMORY.put(key,result);FETCHED.put(key,System.currentTimeMillis());}
            }
            return result;
        }finally{
            synchronized(WeatherData.class){INFLIGHT.remove(key);WeatherData.class.notifyAll();}
        }
    }

    /* ---------- China Weather Network ---------- */

    private static JSONObject china(Cities.City city,boolean fahrenheit)throws Exception{
        String code=city.id;
        String referer="https://www.weather.com.cn/weather/"+code+".shtml";
        // Each file is optional: the channel may be slow, return an empty body, or answer only one of the three.
        // A single failed request must not throw away the other two.
        // HTTPS matters: the site answers plain HTTP with a 301 to https, and HttpURLConnection does not follow a
        // redirect that changes the protocol, so the old http:// URLs came back empty (only four days, no hours).
        String index=fetchQuietly("https://d1.weather.com.cn/weather_index/"+code+".html",referer);
        String page=fetchQuietly("https://www.weather.com.cn/weather1d/"+code+".shtml",referer);
        String seven=fetchQuietly(referer,referer);
        if(seven==null||seven.isEmpty())seven=page;
        if(page==null||page.isEmpty()||jsVar(page,"hour3data")==null)page=seven;

        JSONObject sk=jsVar(index,"dataSK");
        JSONObject dailyRoot=jsVar(index,"fc");
        JSONObject hourRoot=jsVar(page,"hour3data");
        JSONObject observe=jsVar(page,"observe24h_data");
        String alert=alert(jsVar(index,"alarmDZ"));
        JSONArray forecast=dailyRoot==null?null:dailyRoot.optJSONArray("f");

        JSONArray hourlyDays=hourlyDays(hourRoot,fahrenheit);
        // fc.f only holds five days. The public seven-day list is where the last two days come from (and it
        // carries today's high temperature when fc.f was generated before sunrise).
        JSONArray htmlDays=new JSONArray();
        try{htmlDays=parseSeven(seven,fahrenheit);}catch(Exception ignored){}
        JSONArray days=daily(forecast,htmlDays,hourlyDays,fahrenheit);
        // The 7-day page starts at yesterday; the 8–15 day page has the real seventh day when the hourly page
        // still ends part-way through it.
        if(days.length()<7){
            String longPage=fetchQuietly("https://www.weather.com.cn/weather15d/"+code+".shtml",referer);
            JSONArray extra=parseLong(longPage,fahrenheit);
            if(extra.length()>0)days=mergeDays(days,extra);
        }
        if(days.length()==0&&hourlyDays.length()>0)days=dailyFromHours(hourlyDays,fahrenheit);
        if(hourlyDays.length()==0&&days.length()>0)hourlyDays=syntheticHours(days,fahrenheit);
        // The hourly feed ends at 8:00 on the seventh day, so that day has three time points while the other six
        // have eight. Fill the rest from the day's high/low curve plus its day/night text and wind.
        fillSparseDays(hourlyDays,days);
        if(sk==null&&days.length()==0&&hourlyDays.length()==0)throw new Exception("中国天气网没有返回数据");

        JSONObject out=new JSONObject();
        out.put("source","cn");
        if(!alert.isEmpty())out.put("alert",alert);
        out.put("current",current(sk,observe,hourlyDays,days,fahrenheit));
        out.put("daily",days);
        out.put("hourlyDays",hourlyDays);
        out.put("hourly",nextHours(hourlyDays,8));
        out.put("updated",new SimpleDateFormat("HH:mm",Locale.US).format(new java.util.Date()));
        return out;
    }
    /** alarmDZ.w 里的第一条预警，拼成「暴雨预警·橙色」的短句；空数组或字段缺失返回空串。
     *  只报标题不放全文：卡片一行放不下，详细页想看全文可以之后再加。 */
    private static String alert(JSONObject alarm){
        if(alarm==null)return "";
        JSONArray w=alarm.optJSONArray("w");
        if(w==null||w.length()==0)return "";
        JSONObject a=w.optJSONObject(0);
        if(a==null)return "";
        String type=a.optString("signaltype","");if(type.isEmpty())type=a.optString("type","");
        String level=a.optString("signallevel","");if(level.isEmpty())level=a.optString("level","");
        if(type.isEmpty())return "";
        if(!type.endsWith("预警"))type=type+"预警";
        return level.isEmpty()?type:type+"·"+level;
    }

    /** Current conditions from dataSK, then from the nearest three-hour slot, then from today's range. */
    private static JSONObject current(JSONObject sk,JSONObject observe,JSONArray hourlyDays,JSONArray days,boolean fahrenheit){
        JSONObject out=new JSONObject();
        double shown=Double.NaN;
        String text="",kind="",wind="",humidity="",aqi="",observed="";
        int isDay=1;
        if(sk!=null){
            double celsius=num(sk.optString("temp"),Double.NaN);
            if(ok(celsius))shown=convert(celsius,fahrenheit);
            text=sk.optString("weather","");
            String icon=sk.optString("weathercode","d00");
            kind=Glyph.cnKind(icon,!icon.startsWith("n"));
            isDay=icon.startsWith("n")?0:1;
            humidity=sk.optString("SD","");
            wind=(sk.optString("WD","")+" "+sk.optString("WS","")).trim();
            aqi=sk.optString("aqi","");
            observed=sk.optString("time","");
        }
        if(!ok(shown)){
            try{shown=num(observe.getJSONObject("od").getJSONArray("od2").getJSONObject(0).optString("od22"),Double.NaN);}catch(Exception ignored){}
            if(ok(shown))shown=convert(shown,fahrenheit);
        }
        JSONObject slot=nearestSlot(hourlyDays);
        if(slot!=null){
            if(!ok(shown))shown=slot.optDouble("temp",Double.NaN);
            if(text.isEmpty())text=slot.optString("text","");
            if(kind.isEmpty()||kind.equals("cloud")&&slot.has("kind"))kind=slot.optString("kind",kind);
            if(wind.isEmpty())wind=slot.optString("wind","");
            if(slot.has("is_day"))isDay=slot.optInt("is_day",isDay);
        }
        JSONObject today=days.optJSONObject(0);
        if(today!=null){
            if(!ok(shown))shown=(today.optDouble("high")+today.optDouble("low"))/2;
            if(text.isEmpty())text=today.optString("text","");
            if(kind.isEmpty())kind=today.optString("kind","cloud");
            if(wind.isEmpty())wind=today.optString("wind","");
        }
        if(!ok(shown))shown=0;
        if(text.isEmpty())text=Glyph.cnName("d00");
        if(kind.isEmpty())kind="sun";
        try{
            out.put("temp",shown);
            out.put("text",text);
            out.put("kind",kind);
            out.put("is_day",isDay);
            if(!humidity.isEmpty())out.put("humidity",humidity);
            if(!wind.isEmpty())out.put("wind",wind);
            if(!aqi.isEmpty()&&!aqi.equals("0"))out.put("aqi",aqi);
            if(!observed.isEmpty())out.put("observed",observed);
        }catch(Exception ignored){}
        return out;
    }

    /** Seven days from fc.f, with the public 7-day list as a fallback for any missing date. */
    private static JSONArray daily(JSONArray forecast,JSONArray htmlDays,JSONArray hourlyDays,boolean fahrenheit){
        JSONArray out=new JSONArray();
        SimpleDateFormat iso=new SimpleDateFormat("yyyy-MM-dd",Locale.US);
        LinkedHashMap<String,JSONObject> byDate=new LinkedHashMap<>();
        if(forecast!=null){
            for(int i=0;i<forecast.length();i++){
                JSONObject d=forecast.optJSONObject(i);if(d==null)continue;
                String date=d.optString("fi","").replace("\\/","/");
                String[] md=date.split("/");
                if(md.length!=2)continue;
                int month,dayOfMonth;
                try{month=Integer.parseInt(md[0].trim());dayOfMonth=Integer.parseInt(md[1].trim());}catch(NumberFormatException e){continue;}
                int offset=offset(month,dayOfMonth);
                if(offset<0||offset>6)continue;
                double high=num(d.optString("fc",""),Double.NaN),low=num(d.optString("fd",""),Double.NaN);
                if(ok(high))high=convert(high,fahrenheit);else high=Double.NaN;
                if(ok(low))low=convert(low,fahrenheit);else low=Double.NaN;
                double[] range=hourRange(hourlyDays,iso.format(when(offset).getTime()));
                if(!ok(high)&&range!=null)high=range[1];
                if(!ok(low)&&range!=null)low=range[0];
                if(!ok(high)&&ok(low))high=low;
                if(!ok(low)&&ok(high))low=high;
                if(!ok(high)){high=0;low=0;}
                String dayIcon=d.optString("fa","00");
                String nightIcon=d.optString("fb",dayIcon);
                String text=Glyph.cnName(dayIcon);
                String nightText=Glyph.cnName(nightIcon);
                if(!nightText.equals(text))text=text+"转"+nightText;
                JSONObject item=new JSONObject();
                try{
                    item.put("date",iso.format(when(offset).getTime()));
                    item.put("label",label(offset,d.optString("fj","")));
                    item.put("week",week(offset));
                    item.put("month_day",String.format(Locale.US,"%d/%d",month,dayOfMonth));
                    item.put("high",high);
                    item.put("low",low);
                    item.put("text",text);
                    item.put("kind",Glyph.cnKind("d"+dayIcon,true));
                    String windDay=wind(d.optString("fe",""),d.optString("fg",""));
                    String windNight=wind(d.optString("ff",""),d.optString("fh",""));
                    item.put("wind",!windDay.isEmpty()?windDay:windNight);
                    item.put("wind_day",windDay);
                    item.put("wind_night",windNight);
                }catch(Exception e){continue;}
                byDate.put(item.optString("date"),item);
            }
        }
        // The public page carries the last two days and today's high when fc.f was generated before sunrise.
        for(int i=0;i<htmlDays.length();i++){
            JSONObject d=htmlDays.optJSONObject(i);if(d==null)continue;
            String date=d.optString("date","");
            JSONObject old=byDate.get(date);
            if(old==null){
                try{
                    double[] range=hourRange(hourlyDays,date);
                    if(!d.has("high")&&range!=null)d.put("high",range[1]);
                    if(!d.has("low")&&range!=null)d.put("low",range[0]);
                }catch(Exception ignored){}
                byDate.put(date,d);continue;
            }
            try{
                if((!old.has("high")||old.optDouble("high",Double.NaN)==old.optDouble("low",Double.NaN))
                        &&d.has("high"))old.put("high",d.optDouble("high"));
                if((old.optString("wind","").isEmpty())&&!d.optString("wind","").isEmpty())old.put("wind",d.optString("wind"));
                if(old.optString("text","").isEmpty()&&!d.optString("text","").isEmpty())old.put("text",d.optString("text"));
            }catch(Exception ignored){}
        }
        // The public page lists yesterday plus six days, so it can only add six days from today. The hourly page
        // reaches the seventh; fill the last card from its three-hour slots.
        for(int i=0;i<hourlyDays.length();i++){
            JSONObject group=hourlyDays.optJSONObject(i);if(group==null)continue;
            String date=group.optString("date","");
            if(date.isEmpty()||byDate.containsKey(date))continue;
            // A night's worth of slots is not a day: the last day on the hourly page has only three. Leave it to
            // the 8–15 day page, which carries its real high and low.
            JSONArray slots=group.optJSONArray("slots");
            if(slots==null||slots.length()<6)continue;
            JSONObject item=dayFromSlots(group);if(item!=null)byDate.put(date,item);
        }
        ArrayList<JSONObject> list=new ArrayList<>(byDate.values());
        Collections.sort(list,Comparator.comparing(o->o.optString("date","")));
        for(int i=0;i<Math.min(7,list.size());i++)out.put(list.get(i));
        return out;
    }

    /** One daily card made from a day of hourly slots: the range and the noon conditions. */
    private static JSONObject dayFromSlots(JSONObject group){
        if(group==null)return null;
        JSONArray slots=group.optJSONArray("slots");if(slots==null||slots.length()==0)return null;
        double high=-999,low=999;JSONObject noon=null;
        for(int j=0;j<slots.length();j++){
            JSONObject s=slots.optJSONObject(j);if(s==null)continue;
            double temp=s.optDouble("temp",Double.NaN);
            if(ok(temp)){high=Math.max(high,temp);low=Math.min(low,temp);}
            if(noon==null||Math.abs(s.optInt("hour",0)-14)<Math.abs(noon.optInt("hour",0)-14))noon=s;
        }
        if(!ok(high)||!ok(low))return null;
        String date=group.optString("date","");
        JSONObject item=new JSONObject();
        try{
            item.put("date",date);
            item.put("label",group.optString("label"));
            item.put("week",group.optString("week"));
            item.put("high",high);
            item.put("low",low);
            item.put("text",noon==null?"":noon.optString("text"));
            item.put("kind",noon==null?"cloud":noon.optString("kind"));
            item.put("wind",noon==null?"":noon.optString("wind"));
            item.put("month_day",date.length()>=10?Integer.parseInt(date.substring(5,7))+"/"+Integer.parseInt(date.substring(8,10)):"");
            return item;
        }catch(Exception e){return null;}
    }

    /** Every day that has no daily list still gets a card made from its hourly slots. */
    private static JSONArray dailyFromHours(JSONArray hourlyDays,boolean fahrenheit){
        JSONArray out=new JSONArray();
        for(int i=0;i<hourlyDays.length()&&out.length()<7;i++){
            JSONObject day=hourlyDays.optJSONObject(i);if(day==null)continue;
            JSONArray slots=day.optJSONArray("slots");if(slots==null||slots.length()==0)continue;
            double high=-999,low=999;JSONObject noon=slots.optJSONObject(0);
            for(int j=0;j<slots.length();j++){
                JSONObject s=slots.optJSONObject(j);if(s==null)continue;
                double temp=s.optDouble("temp",Double.NaN);
                if(ok(temp)){high=Math.max(high,temp);low=Math.min(low,temp);}
                if(noon==null||Math.abs(s.optInt("hour",0)-14)<Math.abs(noon.optInt("hour",0)-14))noon=s;
            }
            if(!ok(high)||!ok(low))continue;
            JSONObject item=new JSONObject();
            try{
                item.put("date",day.optString("date"));
                item.put("label",day.optString("label"));
                item.put("week",day.optString("week"));
                item.put("high",high);
                item.put("low",low);
                item.put("text",noon==null?"":noon.optString("text"));
                item.put("kind",noon==null?"cloud":noon.optString("kind"));
                item.put("wind",noon==null?"":noon.optString("wind"));
                item.put("month_day",day.optString("date").length()>=10?Integer.parseInt(day.optString("date").substring(5,7))+"/"+Integer.parseInt(day.optString("date").substring(8,10)):"");
            }catch(Exception ignored){}
            out.put(item);
        }
        return out;
    }

    /** The eight time points every day shows. */
    private static final int[] SLOT_HOURS={2,5,8,11,14,17,20,23};

    /** Give a day with fewer than eight readings the rest of its time points.
     *  The feed runs out at 8:00 on the seventh day; the day still has a real high, low, sky and wind, so the
     *  missing points follow the same low→high→low curve every other day follows. Real readings are never replaced. */
    private static void fillSparseDays(JSONArray hourlyDays,JSONArray days){
        if(hourlyDays==null||days==null)return;
        HashMap<String,JSONObject> cards=new HashMap<>();
        for(int i=0;i<days.length();i++){
            JSONObject day=days.optJSONObject(i);
            if(day!=null)cards.put(day.optString("date",""),day);
        }
        for(int i=0;i<hourlyDays.length();i++){
            JSONObject group=hourlyDays.optJSONObject(i);
            if(group==null)continue;
            JSONArray slots=group.optJSONArray("slots");
            if(slots==null||slots.length()==0||slots.length()>=SLOT_HOURS.length)continue;
            String date=group.optString("date","");
            JSONObject card=cards.get(date);
            if(card==null)continue;

            HashSet<Integer> have=new HashSet<>();
            double seenHigh=-999,seenLow=999;
            for(int j=0;j<slots.length();j++){
                JSONObject slot=slots.optJSONObject(j);
                if(slot==null)continue;
                have.add(slot.optInt("hour",-1));
                double temp=slot.optDouble("temp",Double.NaN);
                if(ok(temp)){seenHigh=Math.max(seenHigh,temp);seenLow=Math.min(seenLow,temp);}
            }
            double high=card.optDouble("high",Double.NaN),low=card.optDouble("low",Double.NaN);
            if(!ok(high))high=seenHigh;
            if(!ok(low))low=seenLow;
            if(!ok(high)||!ok(low)||high<low)continue;
            // Keep every real reading inside the curve's range.
            high=Math.max(high,seenHigh);low=Math.min(low,seenLow);

            String[] sky=splitSky(card.optString("text",""));
            String wind=card.optString("wind","");
            String direction=wind,level="";
            int at=wind.indexOf("风");
            if(at>=0&&at+1<wind.length()){direction=wind.substring(0,at+1);level=wind.substring(at+1).trim();}

            JSONArray merged=new JSONArray();
            for(int hour:SLOT_HOURS){
                if(have.contains(hour))continue;
                boolean day=hour>=8&&hour<18;
                String text=day?sky[0]:sky[1];
                JSONObject slot=new JSONObject();
                try{
                    slot.put("label",hour+"时");
                    slot.put("hour",hour);
                    slot.put("temp",low+(high-low)*profile(hour));
                    slot.put("text",text);
                    slot.put("kind",kindForText(text,day));
                    slot.put("is_day",day?1:0);
                    slot.put("wind",wind);
                    slot.put("wind_direction",direction);
                    slot.put("wind_level",level);
                    slot.put("date",date);
                    slot.put("at",midnight(date)+hour*3600000L);
                    slot.put("estimate",1);
                }catch(Exception ignored){continue;}
                merged.put(slot);
            }
            if(merged.length()==0)continue;
            for(int j=0;j<slots.length();j++){
                JSONObject slot=slots.optJSONObject(j);
                if(slot!=null)merged.put(slot);
            }
            ArrayList<JSONObject> ordered=new ArrayList<>();
            for(int j=0;j<merged.length();j++){
                JSONObject slot=merged.optJSONObject(j);
                if(slot!=null)ordered.add(slot);
            }
            Collections.sort(ordered,Comparator.comparingInt((JSONObject o)->o.optInt("hour",0)));
            JSONArray out=new JSONArray();
            for(JSONObject slot:ordered)out.put(slot);
            try{group.put("slots",out);}catch(Exception ignored){}
        }
    }

    /** Where a day sits between its 5:00 low and its 14:00 high, and back down to the next 5:00 low. */
    private static double profile(int hour){
        if(hour<5)return 0.12;
        if(hour<=14)return (1-Math.cos(Math.PI*(hour-5)/9.0))/2;
        return (1+Math.cos(Math.PI*(hour-14)/15.0))/2;
    }

    /** "小雨转阴" → the daytime sky and the night sky. */
    private static String[] splitSky(String text){
        String t=text==null?"":text.trim();
        int at=t.indexOf("转");
        if(at>0&&at+1<t.length())return new String[]{t.substring(0,at),t.substring(at+1)};
        return new String[]{t,t};
    }

    private static String kindForText(String text,boolean day){
        String t=text==null?"":text;
        if(t.contains("雷"))return "storm";
        if(t.contains("雪")||t.contains("冰雹"))return "snow";
        if(t.contains("雨"))return t.contains("小")||t.contains("毛毛")?"drizzle":"rain";
        if(t.contains("雾")||t.contains("霾")||t.contains("沙")||t.contains("尘"))return "fog";
        if(t.contains("阴"))return "cloud";
        if(t.contains("云"))return day?"partly":"partly-night";
        if(t.contains("晴"))return day?"sun":"moon";
        return "cloud";
    }

    private static long midnight(String date){
        try{
            Calendar c=Calendar.getInstance();
            c.setTime(new SimpleDateFormat("yyyy-MM-dd",Locale.US).parse(date));
            c.set(Calendar.HOUR_OF_DAY,0);c.set(Calendar.MINUTE,0);c.set(Calendar.SECOND,0);c.set(Calendar.MILLISECOND,0);
            return c.getTimeInMillis();
        }catch(Exception e){return System.currentTimeMillis();}
    }

    /** Last resort for a channel whose hourly page is empty: a smooth 3-hour curve between low and high. */
    private static JSONArray syntheticHours(JSONArray days,boolean fahrenheit){
        int[] hours={2,5,8,11,14,17,20,23};
        JSONArray out=new JSONArray();
        Calendar now=Calendar.getInstance();
        String today=String.format(Locale.US,"%04d-%02d-%02d",now.get(Calendar.YEAR),now.get(Calendar.MONTH)+1,now.get(Calendar.DAY_OF_MONTH));
        for(int i=0;i<days.length();i++){
            JSONObject day=days.optJSONObject(i);if(day==null)continue;
            double low=day.optDouble("low",0),high=day.optDouble("high",0);
            String date=day.optString("date","");String kind=day.optString("kind","cloud");
            JSONArray slots=new JSONArray();
            for(int hour:hours){
                if(date.equals(today)&&hour<now.get(Calendar.HOUR_OF_DAY)-1)continue;
                double fraction;
                switch(hour){
                    case 2:fraction=.06;break;case 5:fraction=0;break;case 8:fraction=.32;break;
                    case 11:fraction=.72;break;case 14:fraction=1;break;case 17:fraction=.72;break;
                    case 20:fraction=.34;break;default:fraction=.12;
                }
                boolean isDay=hour>=6&&hour<18;
                JSONObject slot=new JSONObject();
                try{
                    slot.put("label",hour+"时");slot.put("hour",hour);
                    slot.put("temp",low+(high-low)*fraction);
                    slot.put("text",day.optString("text",""));
                    String k=kind;
                    if(!isDay&&k.equals("sun"))k="moon";else if(!isDay&&k.equals("partly"))k="partly-night";
                    slot.put("kind",k);
                    slot.put("is_day",isDay?1:0);
                    slot.put("wind",day.optString("wind",""));
                    slot.put("date",date);
                    Calendar at=Calendar.getInstance();
                    try{at.setTime(new SimpleDateFormat("yyyy-MM-dd",Locale.US).parse(date));}catch(Exception ignored){}
                    at.set(Calendar.HOUR_OF_DAY,hour);at.set(Calendar.MINUTE,0);at.set(Calendar.SECOND,0);at.set(Calendar.MILLISECOND,0);
                    slot.put("at",at.getTimeInMillis());
                }catch(Exception ignored){}
                slots.put(slot);
            }
            if(slots.length()==0)continue;
            JSONObject group=new JSONObject();
            try{
                group.put("date",date);group.put("label",day.optString("label"));group.put("week",day.optString("week"));group.put("slots",slots);
            }catch(Exception ignored){}
            out.put(group);
        }
        return out;
    }

    /** Min/max temperatures already in display units for one date, or null when there are no slots. */
    private static double[] hourRange(JSONArray hourlyDays,String date){
        if(hourlyDays==null||date==null)return null;
        for(int i=0;i<hourlyDays.length();i++){
            JSONObject day=hourlyDays.optJSONObject(i);if(day==null||!date.equals(day.optString("date")))continue;
            JSONArray slots=day.optJSONArray("slots");if(slots==null||slots.length()==0)return null;
            double min=Double.MAX_VALUE,max=-Double.MAX_VALUE;
            for(int j=0;j<slots.length();j++){
                JSONObject s=slots.optJSONObject(j);if(s==null)continue;
                double temp=s.optDouble("temp",Double.NaN);
                if(!ok(temp))continue;
                min=Math.min(min,temp);max=Math.max(max,temp);
            }
            return min==Double.MAX_VALUE?null:new double[]{min,max};
        }
        return null;
    }

    private static JSONObject nearestSlot(JSONArray hourlyDays){
        long now=System.currentTimeMillis();JSONObject best=null;long distance=Long.MAX_VALUE;
        for(int i=0;i<hourlyDays.length();i++){
            JSONObject day=hourlyDays.optJSONObject(i);if(day==null)continue;
            JSONArray slots=day.optJSONArray("slots");if(slots==null)continue;
            for(int j=0;j<slots.length();j++){
                JSONObject slot=slots.optJSONObject(j);if(slot==null)continue;
                long at=slot.optLong("at",0);if(at<=0)continue;
                long d=Math.abs(at-now);
                if(d<distance){distance=d;best=slot;}
            }
        }
        return best;
    }

    /** Parse the seven `<li class="sky">` items on weather.com.cn/weather/{AREAID}.shtml. */
    private static JSONArray parseSeven(String html,boolean fahrenheit)throws Exception{
        JSONArray out=new JSONArray();
        if(html==null||html.isEmpty())return out;
        SimpleDateFormat iso=new SimpleDateFormat("yyyy-MM-dd",Locale.US);
        Matcher items=SKY_ITEM.matcher(html);
        while(items.find()&&out.length()<7){
            String body=items.group(1);
            Matcher dateMatch=DAY_NUMBER.matcher(text(body));
            if(!dateMatch.find())continue;
            int dayOfMonth;
            try{dayOfMonth=Integer.parseInt(dateMatch.group(1));}catch(NumberFormatException e){continue;}
            Calendar now=Calendar.getInstance();
            int month=now.get(Calendar.MONTH)+1;
            // A forecast day number far from today belongs to the previous/next month.
            if(dayOfMonth<now.get(Calendar.DAY_OF_MONTH)-20)month=month%12+1;
            else if(dayOfMonth>now.get(Calendar.DAY_OF_MONTH)+20)month=month==1?12:month-1;
            int offset=offset(month,dayOfMonth);
            if(offset<0||offset>6)continue;

            String wea="";Matcher m=WEA.matcher(body);if(m.find())wea=text(m.group(1));
            int high=Integer.MIN_VALUE,low=Integer.MIN_VALUE;
            m=TEM.matcher(body);
            if(m.find()){
                Matcher nums=DEGREE.matcher(TAG.matcher(m.group(1)).replaceAll(" "));
                ArrayList<Integer> found=new ArrayList<>();
                while(nums.find())try{found.add((int)Math.round(Double.parseDouble(nums.group(1))));}catch(NumberFormatException ignored){}
                if(found.size()>=2){high=found.get(0);low=found.get(1);}
                else if(found.size()==1)low=found.get(0);
            }
            String windDay="",windNight="",level="";
            m=WIN.matcher(body);
            if(m.find()){
                String win=m.group(1);Matcher titles=WIND_TITLE.matcher(win);
                if(titles.find())windDay=titles.group(1);if(titles.find())windNight=titles.group(1);
                Matcher levelMatch=Pattern.compile("<i>(.*?)</i>",Pattern.DOTALL).matcher(win);
                if(levelMatch.find())level=text(levelMatch.group(1));
            }
            String dayIcon="00",nightIcon="00";
            Matcher di=DAY_ICON.matcher(body);if(di.find())dayIcon=di.group(1);
            Matcher ni=NIGHT_ICON.matcher(body);if(ni.find())nightIcon=ni.group(1);
            String textName=wea.isEmpty()?Glyph.cnName(dayIcon):wea;
            JSONObject item=new JSONObject();
            item.put("date",iso.format(when(offset).getTime()));
            item.put("label",label(offset,text(body)));
            item.put("week",week(offset));
            item.put("month_day",String.format(Locale.US,"%d/%d",month,dayOfMonth));
            if(high!=Integer.MIN_VALUE)item.put("high",convert(high,fahrenheit));
            if(low!=Integer.MIN_VALUE)item.put("low",convert(low,fahrenheit));
            item.put("text",textName);
            item.put("kind",Glyph.cnKind("d"+dayIcon,true));
            String wind=wind(windDay,level);
            item.put("wind",wind);
            item.put("wind_day",wind);
            item.put("wind_night",wind(windNight,level));
            out.put(item);
        }
        return out;
    }

    /** Parse the 8–15 day page, which carries the seventh day in full when the hourly page is still partial. */
    private static JSONArray parseLong(String html,boolean fahrenheit)throws Exception{
        JSONArray out=new JSONArray();
        if(html==null||html.isEmpty())return out;
        int start=html.indexOf("<ul class=\"t clearfix\">");
        if(start<0)return out;
        int end=html.indexOf("</ul>",start);
        String section=html.substring(start,end<0?html.length():end);
        SimpleDateFormat iso=new SimpleDateFormat("yyyy-MM-dd",Locale.US);
        Matcher items=LONG_ITEM.matcher(section);
        while(items.find()&&out.length()<8){
            String head=text(items.group(1));
            Matcher dateMatch=DAY_NUMBER.matcher(head);
            if(!dateMatch.find())continue;
            int dayOfMonth;
            try{dayOfMonth=Integer.parseInt(dateMatch.group(1));}catch(NumberFormatException e){continue;}
            Calendar now=Calendar.getInstance();
            int month=now.get(Calendar.MONTH)+1;
            if(dayOfMonth<now.get(Calendar.DAY_OF_MONTH)-20)month=month%12+1;
            else if(dayOfMonth>now.get(Calendar.DAY_OF_MONTH)+20)month=month==1?12:month-1;
            int offset=offset(month,dayOfMonth);
            if(offset<0||offset>6)continue;

            String body=items.group(2);
            String weather="";
            Matcher m=LONG_WEA.matcher(body);if(m.find())weather=text(m.group(1));
            int high=Integer.MIN_VALUE,low=Integer.MIN_VALUE;
            m=LONG_TEM.matcher(body);
            if(m.find()){
                Matcher nums=DEGREE.matcher(TAG.matcher(m.group(1)).replaceAll(" "));
                ArrayList<Integer> found=new ArrayList<>();
                while(nums.find())try{found.add((int)Math.round(Double.parseDouble(nums.group(1))));}catch(NumberFormatException ignored){}
                if(found.size()>=2){high=found.get(0);low=found.get(1);}
                else if(found.size()==1)low=found.get(0);
            }
            if(high==Integer.MIN_VALUE)continue;
            String windDay="",level="";
            m=LONG_WIND.matcher(body);
            if(m.find()){windDay=text(m.group(1));level=text(m.group(2));}
            String dayIcon="00";
            Matcher di=LONG_ICON.matcher(body);if(di.find())dayIcon=di.group(1);
            JSONObject item=new JSONObject();
            try{
                item.put("date",iso.format(when(offset).getTime()));
                item.put("label",label(offset,head));
                item.put("week",week(offset));
                item.put("month_day",String.format(Locale.US,"%d/%d",month,dayOfMonth));
                item.put("high",convert(high,fahrenheit));
                item.put("low",low==Integer.MIN_VALUE?convert(high,fahrenheit):convert(low,fahrenheit));
                item.put("text",weather.isEmpty()?Glyph.cnName(dayIcon):weather);
                item.put("kind",Glyph.cnKind("d"+dayIcon,true));
                item.put("wind",wind(windDay,level));
                item.put("wind_day",wind(windDay,level));
                item.put("wind_night",wind(windDay,level));
            }catch(Exception e){continue;}
            out.put(item);
        }
        return out;
    }

    /** Base days, plus any date the extra list has that the base does not, sorted and cut to seven. */
    private static JSONArray mergeDays(JSONArray base,JSONArray extra){
        LinkedHashMap<String,JSONObject> map=new LinkedHashMap<>();
        for(int i=0;i<base.length();i++){
            JSONObject d=base.optJSONObject(i);if(d!=null)map.put(d.optString("date"),d);
        }
        for(int i=0;i<extra.length();i++){
            JSONObject d=extra.optJSONObject(i);if(d==null)continue;
            String date=d.optString("date");
            if(!date.isEmpty()&&!map.containsKey(date))map.put(date,d);
        }
        ArrayList<JSONObject> list=new ArrayList<>(map.values());
        Collections.sort(list,Comparator.comparing(o->o.optString("date","")));
        JSONArray out=new JSONArray();
        for(int i=0;i<Math.min(7,list.size());i++)out.put(list.get(i));
        return out;
    }

    /** Seven days of three-hourly slots, grouped by calendar day. hour3data.7d is the same data the
     *  weather.com.cn hourly page draws; 1d/23d fill the ends. */
    private static JSONArray hourlyDays(JSONObject root,boolean fahrenheit){
        JSONArray out=new JSONArray();
        if(root==null)return out;
        LinkedHashSet<String> lines=new LinkedHashSet<>();
        for(String key:new String[]{"1d","7d","23d"})collect(root.opt(key),lines);
        class Slot{long at;int hour;JSONObject json;}
        ArrayList<Slot> slots=new ArrayList<>();
        HashSet<String> seen=new HashSet<>();
        for(String line:lines){
            String[] p=line.split(",",8);
            if(p.length<4)continue;
            Matcher m=SLOT_DATE.matcher(p[0]);if(!m.find())continue;
            int dayOfMonth,hour;
            try{dayOfMonth=Integer.parseInt(m.group(1));hour=Integer.parseInt(m.group(2));}catch(NumberFormatException e){continue;}
            Calendar c=Calendar.getInstance();
            c.set(Calendar.HOUR_OF_DAY,hour);c.set(Calendar.MINUTE,0);c.set(Calendar.SECOND,0);c.set(Calendar.MILLISECOND,0);
            int today=c.get(Calendar.DAY_OF_MONTH);
            if(dayOfMonth>today+20)c.add(Calendar.MONTH,-1);else if(dayOfMonth<today-20)c.add(Calendar.MONTH,1);
            c.set(Calendar.DAY_OF_MONTH,dayOfMonth);
            long at=c.getTimeInMillis();
            String key=c.get(Calendar.YEAR)+"-"+c.get(Calendar.MONTH)+"-"+c.get(Calendar.DAY_OF_MONTH)+"|"+hour;
            if(!seen.add(key))continue;
            String icon=p[1].trim();
            boolean isDay=p.length>6?!"0".equals(p[6].trim()):!icon.startsWith("n");
            JSONObject slot=new JSONObject();
            try{
                slot.put("label",hour+"时");
                slot.put("hour",hour);
                slot.put("temp",convert(num(p[3].replace("℃","").replace("°",""),0),fahrenheit));
                slot.put("text",p[2].trim());
                slot.put("kind",Glyph.cnKind(icon,isDay));
                slot.put("is_day",isDay?1:0);
                String direction=p.length>4?p[4].trim():"";
                String level=p.length>5?p[5].trim():"";
                String wind=wind(direction,level);
                slot.put("wind",wind);
                slot.put("wind_direction",direction);
                slot.put("wind_level",level);
                slot.put("date",new SimpleDateFormat("yyyy-MM-dd",Locale.US).format(c.getTime()));
                slot.put("at",at);
            }catch(Exception e){continue;}
            Slot s=new Slot();s.at=at;s.hour=hour;s.json=slot;slots.add(s);
        }
        Collections.sort(slots,Comparator.comparingLong((Slot a)->a.at));
        LinkedHashMap<String,JSONObject> days=new LinkedHashMap<>();
        for(Slot s:slots){
            String date=s.json.optString("date","");
            JSONObject day=days.get(date);
            if(day==null){
                int offset=offset(date);
                if(offset<0||offset>6)continue;
                day=new JSONObject();
                try{
                    day.put("date",date);
                    day.put("label",label(offset,""));
                    day.put("week",week(offset));
                    day.put("slots",new JSONArray());
                }catch(Exception ignored){}
                days.put(date,day);
            }
            days.get(date).optJSONArray("slots").put(s.json);
        }
        for(JSONObject day:days.values())out.put(day);
        return out;
    }

    /** The next N slots after now, flattened across days (the card's hourly strip). */
    private static JSONArray nextHours(JSONArray dayList,int count){
        JSONArray out=new JSONArray();
        long now=System.currentTimeMillis();
        for(int i=0;i<dayList.length()&&out.length()<count;i++){
            JSONArray slots=dayList.optJSONObject(i).optJSONArray("slots");
            if(slots==null)continue;
            for(int j=0;j<slots.length()&&out.length()<count;j++){
                JSONObject slot=slots.optJSONObject(j);if(slot==null)continue;
                long at=slot.optLong("at",0);
                if(at<=0){
                    try{at=new SimpleDateFormat("yyyy-MM-dd HH",Locale.US).parse(slot.optString("date")+" "+slot.optInt("hour")).getTime();}
                    catch(Exception ignored){}
                }
                if(at>0&&at<now-3600000L)continue;
                try{
                    JSONObject copy=new JSONObject(slot.toString());
                    copy.put("day",dayList.optJSONObject(i).optString("label"));
                    out.put(copy);
                }catch(Exception ignored){}
            }
        }
        return out;
    }

    private static void collect(Object o,LinkedHashSet<String> lines){
        if(o instanceof JSONArray){
            JSONArray a=(JSONArray)o;
            for(int i=0;i<a.length();i++)collect(a.opt(i),lines);
        }else if(o instanceof String)lines.add((String)o);
    }

    /* ---------- Open-Meteo (world) ---------- */

    private static JSONObject world(Cities.City city,boolean fahrenheit)throws Exception{
        String url=String.format(Locale.US,"https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f"
                +"&current=temperature_2m,weather_code,is_day&hourly=temperature_2m,weather_code,is_day"
                +"&daily=weather_code,temperature_2m_max,temperature_2m_min,wind_speed_10m_max,wind_direction_10m_dominant"
                +"&timezone=auto&forecast_days=7&forecast_hours=24%s",
                city.lat,city.lon,fahrenheit?"&temperature_unit=fahrenheit":"");
        String body=get(url,null);
        JSONObject result=new JSONObject(body);
        JSONObject now=result.optJSONObject("current");
        if(now==null)throw new Exception("没有当前天气");
        int code=now.optInt("weather_code");
        boolean day=now.optInt("is_day",1)==1;
        JSONObject out=new JSONObject();out.put("source","meteo");
        JSONObject current=new JSONObject();
        current.put("temp",now.optDouble("temperature_2m"));
        current.put("text",Glyph.weatherName(code));
        current.put("kind",Glyph.weather(code,day));
        current.put("is_day",day?1:0);
        out.put("current",current);

        JSONArray hourly=new JSONArray();
        JSONObject h=result.optJSONObject("hourly");
        if(h!=null){
            JSONArray times=h.optJSONArray("time"),temps=h.optJSONArray("temperature_2m"),codes=h.optJSONArray("weather_code"),days=h.optJSONArray("is_day");
            if(times!=null)for(int i=0;i<Math.min(24,times.length());i++){
                JSONObject slot=new JSONObject();
                String time=times.optString(i,"");
                slot.put("label",i==0?"现在":time.length()>=13?time.substring(11,13)+"时":"");
                slot.put("hour",time.length()>=13?Integer.parseInt(time.substring(11,13)):0);
                slot.put("temp",temps==null?0:temps.optDouble(i));
                int c=codes==null?0:codes.optInt(i);boolean d=days==null||days.optInt(i,1)==1;
                slot.put("text",Glyph.weatherName(c));
                slot.put("kind",Glyph.weather(c,d));
                slot.put("is_day",d?1:0);
                slot.put("date",time.length()>=10?time.substring(0,10):"");
                hourly.put(slot);
            }
        }
        // Group Open-Meteo's hourly list by date so the same screen works for world cities too.
        LinkedHashMap<String,JSONObject> groups=new LinkedHashMap<>();
        for(int i=0;i<hourly.length();i++){
            JSONObject slot=hourly.optJSONObject(i);if(slot==null)continue;
            String date=slot.optString("date","");
            JSONObject group=groups.get(date);
            if(group==null){
                group=new JSONObject();
                try{
                    int offset=offset(date);
                    group.put("date",date);
                    group.put("label",label(offset,""));
                    group.put("week",week(offset));
                    group.put("slots",new JSONArray());
                }catch(Exception ignored){}
                groups.put(date,group);
            }
            groups.get(date).optJSONArray("slots").put(slot);
        }
        JSONArray hourlyDays=new JSONArray();
        for(JSONObject group:groups.values())hourlyDays.put(group);
        out.put("hourlyDays",hourlyDays);
        out.put("hourly",nextHours(hourlyDays,8));

        JSONArray daily=new JSONArray();
        JSONObject d=result.optJSONObject("daily");
        if(d!=null){
            JSONArray dates=d.optJSONArray("time"),codes=d.optJSONArray("weather_code"),max=d.optJSONArray("temperature_2m_max"),min=d.optJSONArray("temperature_2m_min");
            JSONArray wind=d.optJSONArray("wind_speed_10m_max"),windDir=d.optJSONArray("wind_direction_10m_dominant");
            SimpleDateFormat in=new SimpleDateFormat("yyyy-MM-dd",Locale.US);
            if(dates!=null)for(int i=0;i<Math.min(7,dates.length());i++){
                JSONObject item=new JSONObject();
                String date=dates.optString(i);
                int offset=offset(date);
                String label=label(offset,"");
                int c=codes==null?0:codes.optInt(i);
                item.put("date",date);
                item.put("label",label);
                item.put("week",week(offset));
                item.put("month_day",date.length()>=10?Integer.parseInt(date.substring(5,7))+"/"+Integer.parseInt(date.substring(8,10)):"");
                item.put("high",max==null?0:max.optDouble(i));
                item.put("low",min==null?0:min.optDouble(i));
                item.put("text",Glyph.weatherName(c));
                item.put("kind",Glyph.weather(c,true));
                if(wind!=null){
                    double speed=wind.optDouble(i,0);String direction=windDirection(windDir==null?0:windDir.optDouble(i,0));
                    item.put("wind",direction+" "+Math.round(speed)+" km/h");
                    item.put("wind_day",direction+" "+Math.round(speed)+" km/h");
                }
                daily.put(item);
            }
        }
        out.put("daily",daily);
        return out;
    }

    /** Open-Meteo degrees are the direction the wind comes from. */
    private static String windDirection(double degrees){
        String[] names={"北","东北","东","东南","南","西南","西","西北"};
        int index=(int)Math.round(((degrees%360)+360)%360/45.0)%8;
        return names[index]+"风";
    }

    /* ---------- helpers ---------- */

    private static double convert(double celsius,boolean fahrenheit){return fahrenheit?celsius*9/5+32:celsius;}
    private static boolean ok(double v){return !Double.isNaN(v)&&!Double.isInfinite(v)&&v>-200&&v<200;}
    static double num(String value,double fallback){
        if(value==null)return fallback;
        try{return Double.parseDouble(value.trim());}catch(NumberFormatException e){return fallback;}
    }
    private static int value(String value,double fallback){
        double v=num(value,fallback);
        return ok(v)?(int)Math.round(v):Integer.MIN_VALUE;
    }
    private static String text(String html){
        return TAG.matcher(html==null?"":html).replaceAll(" ").replace("&nbsp;"," ").replace("&deg;","°").replaceAll("\\s+"," ").trim();
    }
    private static String wind(String direction,String level){
        String d=direction==null?"":direction.trim(),l=level==null?"":level.trim();
        if(d.isEmpty())return l;
        return l.isEmpty()?d:d+" "+l;
    }
    private static Calendar when(int offset){
        Calendar c=Calendar.getInstance();c.set(Calendar.HOUR_OF_DAY,0);c.set(Calendar.MINUTE,0);c.set(Calendar.SECOND,0);c.set(Calendar.MILLISECOND,0);c.add(Calendar.DAY_OF_MONTH,offset);return c;
    }
    /** Days from today to a month/day, choosing the year that keeps the date nearest today. */
    private static int offset(int month,int dayOfMonth){
        Calendar today=Calendar.getInstance();today.set(Calendar.HOUR_OF_DAY,0);today.set(Calendar.MINUTE,0);today.set(Calendar.SECOND,0);today.set(Calendar.MILLISECOND,0);
        Calendar when=Calendar.getInstance();when.clear();when.set(today.get(Calendar.YEAR),month-1,dayOfMonth);
        long diff=when.getTimeInMillis()-today.getTimeInMillis();
        if(diff>180L*86400000L)when.set(today.get(Calendar.YEAR)-1,month-1,dayOfMonth);
        else if(diff<-180L*86400000L)when.set(today.get(Calendar.YEAR)+1,month-1,dayOfMonth);
        return (int)Math.round((when.getTimeInMillis()-today.getTimeInMillis())/86400000.0);
    }
    private static int offset(String date){
        if(date==null||date.length()<10)return -1;
        try{return offset(Integer.parseInt(date.substring(5,7)),Integer.parseInt(date.substring(8,10)));}catch(NumberFormatException e){return -1;}
    }
    private static String label(int offset,String hint){
        if(offset==0)return "今天";
        if(offset==1)return "明天";
        if(offset==2)return "后天";
        if(hint!=null&&hint.contains("周")){
            Matcher m=Pattern.compile("周[一二三四五六日天]").matcher(hint);
            if(m.find())return m.group(0);
        }
        return week(offset);
    }
    private static String week(int offset){
        Calendar c=when(offset);
        return new SimpleDateFormat("EEE",Locale.CHINA).format(c.getTime());
    }
    private static String fetchQuietly(String address,String referer){
        try{return get(address,referer);}catch(Exception e){
            // Some TVs' TLS stacks cannot reach the CDNs; try plain HTTP before giving up.
            if(address.startsWith("https://")){
                try{return get("http://"+address.substring(8),referer);}catch(Exception ignored){}
            }
            android.util.Log.w("GrlcWeather","fetch failed "+address,e);
            return null;
        }
    }
    private static String get(String address,String referer)throws Exception{
        String current=address;
        Exception last=null;
        for(int hop=0;hop<4;hop++){
            HttpURLConnection c=(HttpURLConnection)new URL(current).openConnection();
            c.setConnectTimeout(10000);c.setReadTimeout(15000);c.setRequestProperty("User-Agent",UA);
            c.setRequestProperty("Accept-Language","zh-CN,zh;q=0.9");
            if(referer!=null)c.setRequestProperty("Referer",referer);
            try{
                // weather.com.cn sends http:// to https://; follow it ourselves, since HttpURLConnection will not.
                int status=c.getResponseCode();
                if(status>=300&&status<400){
                    String location=c.getHeaderField("Location");
                    if(location!=null&&!location.isEmpty()){
                        current=new URL(new URL(current),location).toString();
                        continue;
                    }
                }
                try(InputStream in=c.getInputStream();BufferedReader r=new BufferedReader(new InputStreamReader(in,StandardCharsets.UTF_8))){
                    StringBuilder sb=new StringBuilder();String line;
                    while((line=r.readLine())!=null)sb.append(line);
                    String text=sb.toString();
                    if(text.startsWith("\uFEFF"))text=text.substring(1);
                    return text;
                }
            }catch(Exception e){
                last=e;
                try{Thread.sleep(180L*(hop+1));}catch(InterruptedException interrupted){Thread.currentThread().interrupt();break;}
            }finally{c.disconnect();}
        }
        if(last!=null)throw last;
        return "";
    }

    /** Reads `var name = {...}` from a weather.com.cn JavaScript file, with braces inside strings skipped. */
    static JSONObject jsVar(String text,String name){
        if(text==null)return null;
        int at=text.indexOf("var "+name+" =");
        if(at<0)at=text.indexOf("var "+name+"=");
        if(at<0)return null;
        int start=text.indexOf('{',at);
        if(start<0)return null;
        int depth=0;char quote=0;boolean escape=false;
        for(int i=start;i<text.length();i++){
            char ch=text.charAt(i);
            if(quote!=0){
                if(escape)escape=false;
                else if(ch=='\\')escape=true;
                else if(ch==quote)quote=0;
                continue;
            }
            if(ch=='"'||ch=='\''){quote=ch;continue;}
            if(ch=='{')depth++;
            else if(ch=='}'){
                depth--;
                if(depth==0){
                    try{return new JSONObject(text.substring(start,i+1));}catch(Exception e){return null;}
                }
            }
        }
        return null;
    }
}
