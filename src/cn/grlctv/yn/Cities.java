package cn.grlctv.yn;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.TimeZone;

/** The cities the weather can show. Chinese cities carry the exact AREAID channel China Weather Network
 *  (weather.com.cn) uses for its own forecast pages; world cities carry coordinates for Open-Meteo.
 *  No location permission is needed: the user picks a city in Settings, and the picker can search all 3221
 *  Chinese districts/counties plus the major cities of the world by name, pinyin or initials. */
final class Cities {
    static final String[] HOT_CN={"101010100","101020100","101280101","101280601","101210101","101270101","101040100",
            "101200101","101110101","101190101","101030100","101190401","101250101","101180101","101120201",
            "101230201","101290101","101050101","101130101","101140101","101320101","101330101","101340101"};
    static final String[] HOT_WORLD={"tokyo","newyork","london","paris","sydney","singapore","seoul","dubai",
            "losangeles","sanfrancisco","bangkok","moscow","toronto","auckland","cairo","saopaulo"};

    static final class City {
        final String id,name,path,pinyin,english,country;
        final double lat,lon;
        final boolean china;
        City(String id,String name,String path,String pinyin,String english,String country,double lat,double lon,boolean china){
            this.id=id;this.name=name;this.path=path;this.pinyin=pinyin;this.english=english;this.country=country;
            this.lat=lat;this.lon=lon;this.china=china;
        }
        String subtitle(){
            if(china)return path;
            return english==null||english.isEmpty()?country:english+" · "+country;
        }
        String source(){return china?"中国天气网":"Open-Meteo";}
        String label(){return china?name:name;}
    }

    private static ArrayList<City> all;
    private static HashMap<String,City> index;

    static synchronized ArrayList<City> all(Context context){
        if(all!=null)return all;
        ArrayList<City> list=new ArrayList<>();
        for(String[] f:lines(context,R.raw.cities_cn)){
            if(f.length<6)continue;
            String id=f[0].trim(),province=f[1].trim(),city=f[2].trim(),name=f[3].trim(),py=f[4].trim(),ini=f[5].trim();
            if(id.isEmpty()||name.isEmpty())continue;
            String path=province;
            if(!city.isEmpty()&&!city.equals(province))path=province+" · "+city;
            list.add(new City(id,name,path,(py+" "+ini).trim(),"","",0,0,true));
        }
        for(String[] f:lines(context,R.raw.cities_world)){
            if(f.length<7)continue;
            String id="w:"+f[0].trim(),name=f[1].trim(),en=f[2].trim(),country=f[3].trim();
            double lat,lon;
            try{lat=Double.parseDouble(f[4]);lon=Double.parseDouble(f[5]);}catch(NumberFormatException e){continue;}
            list.add(new City(id,name,country,f[6].trim(),en,country,lat,lon,false));
        }
        index=new HashMap<>();
        for(City c:list)index.put(c.id,c);
        all=list;
        return all;
    }

    private static ArrayList<String[]> lines(Context context,int resource){
        ArrayList<String[]> out=new ArrayList<>();
        try(BufferedReader r=new BufferedReader(new InputStreamReader(context.getResources().openRawResource(resource),StandardCharsets.UTF_8))){
            String line;
            while((line=r.readLine())!=null){
                line=line.trim();
                if(line.isEmpty()||line.startsWith("#"))continue;
                out.add(line.split("\\|",-1));
            }
        }catch(Exception ignored){}
        return out;
    }

    static synchronized City byId(Context context,String id){
        if(id==null||id.isEmpty())return null;
        if(index==null)all(context);
        return index.get(id);
    }

    /** The city the weather shows. 设置 → 首页 → 城市 · 自动定位 on: the city located from the TV's own
     *  connection, and the time zone default (Kunming on Chinese TVs) while nothing has been located yet.
     *  The switch off: the city picked in 城市 · 手动, then the same default if nothing was ever picked. */
    static City selected(Context context,SharedPreferences prefs){
        if(autoLocated(prefs)){
            City located=byId(context,prefs.getString("weather_city_located",""));
            return located!=null?located:fallback(context);
        }
        City saved=byId(context,prefs.getString("weather_city_id",""));
        return saved!=null?saved:fallback(context);
    }

    /** 城市 · 手动 右侧显示的字：选过的城市，被自动定位压住时说明一下。 */
    static String manualLabel(Context context,SharedPreferences prefs){
        City saved=byId(context,prefs.getString("weather_city_id",""));
        if(saved==null)return autoLocated(prefs)?"跟随定位":"未选择";
        return autoLocated(prefs)?saved.name+"（已暂停）":saved.name;
    }

    /** The two are mutually exclusive and this switch is the one that decides; picking a city turns it off. */
    static boolean autoLocated(SharedPreferences prefs){return prefs.getBoolean("weather_city_auto",true);}

    static City fallback(Context context){
        String zone=TimeZone.getDefault().getID();
        String id=null;
        if(zone.equals("Asia/Shanghai")||zone.equals("Asia/Chongqing")||zone.equals("Asia/Harbin")||zone.equals("PRC"))id="101290101";
        else if(zone.equals("Asia/Hong_Kong"))id="101320101";
        else if(zone.equals("Asia/Macau"))id="101330101";
        else if(zone.equals("Asia/Taipei"))id="101340101";
        else if(zone.equals("Asia/Urumqi"))id="101130101";
        else if(zone.equals("Asia/Lhasa"))id="101140101";
        City city=byId(context,id);
        if(city!=null)return city;
        String name=zoneName(zone);
        City world=byName(context,name);
        if(world==null)world=byEnglish(context,name);
        if(world!=null)return world;
        double[] place=Daylight.place(context);
        if(place==null){double meridian=TimeZone.getDefault().getRawOffset()/3600000.0*15;place=new double[]{45,meridian};}
        return new City("z:"+zone,name,zone,"","","",place[0],place[1],false);
    }

    private static City byName(Context context,String name){
        if(name==null)return null;
        for(City c:all(context))if(c.name.equals(name))return c;
        return null;
    }

    private static City byEnglish(Context context,String english){
        if(english==null)return null;
        for(City c:all(context))if(!c.china&&c.english!=null&&c.english.equalsIgnoreCase(english))return c;
        return null;
    }

    private static String zoneName(String zone){
        switch(zone){
            case "Asia/Tokyo":return "东京";case "Asia/Seoul":return "首尔";case "Asia/Singapore":return "新加坡";
            case "Asia/Bangkok":return "曼谷";case "Asia/Dubai":return "迪拜";case "Asia/Kolkata":return "新德里";
            case "Asia/Jakarta":return "雅加达";case "Asia/Manila":return "马尼拉";case "Asia/Karachi":return "卡拉奇";
            case "Europe/London":return "伦敦";case "Europe/Paris":return "巴黎";case "Europe/Berlin":return "柏林";
            case "Europe/Madrid":return "马德里";case "Europe/Rome":return "罗马";case "Europe/Moscow":return "莫斯科";
            case "Europe/Amsterdam":return "阿姆斯特丹";case "Europe/Stockholm":return "斯德哥尔摩";
            case "America/New_York":return "纽约";case "America/Chicago":return "芝加哥";case "America/Denver":return "丹佛";
            case "America/Los_Angeles":return "洛杉矶";case "America/Toronto":return "多伦多";case "America/Vancouver":return "温哥华";
            case "America/Sao_Paulo":return "圣保罗";case "America/Mexico_City":return "墨西哥城";
            case "Australia/Sydney":return "悉尼";case "Australia/Melbourne":return "墨尔本";case "Australia/Perth":return "珀斯";
            case "Pacific/Auckland":return "奥克兰";case "Africa/Cairo":return "开罗";case "Africa/Johannesburg":return "约翰内斯堡";
            default:return Daylight.city();
        }
    }

    /** A pick in 城市 · 手动: it takes over, so 自动定位 switches itself off. */
    static void save(SharedPreferences prefs,City city){
        SettingSchema.edit(prefs).putString("weather_city_id",city.id).putBoolean("weather_city_auto",false).apply();
    }

    /** The located city is cached on its own so the manual pick survives while 自动定位 is on. */
    static void saveLocated(SharedPreferences prefs,City city){
        SettingSchema.edit(prefs).putString("weather_city_located",city.id).putLong("weather_city_at",System.currentTimeMillis()).apply();
    }

    /** Once a day once a city is located, every half hour while nothing has been located yet. */
    static boolean dueForLocation(SharedPreferences prefs){
        if(!autoLocated(prefs))return false;
        long waited=System.currentTimeMillis()-prefs.getLong("weather_city_at",0);
        return waited>(prefs.getString("weather_city_located","").isEmpty()?1800000L:86400000L);
    }

    /** Where the TV's own internet connection is, read from the IP the answer comes back to.
     *  No location permission and no GPS: the stripped TV firmwares have neither a permission sheet nor a
     *  network position provider, so this is the one kind of locating that works on them.
     *  Blocks — call it off the UI thread. Null when the network has nothing we can match. */
    static City locate(Context context){
        City chinese=byIpText(context,read("https://myip.ipip.net"));
        if(chinese!=null)return chinese;
        return byGeoIp(context,read("https://api.ip.sb/geoip"));
    }

    /** "当前 IP：119.62.20.129  来自于：中国 云南 昆明  联通" — the place names are Chinese, so they match
     *  the district list by name. Tried from the right: the carrier word never matches. */
    private static City byIpText(Context context,String page){
        if(page==null)return null;
        int at=page.indexOf("来自于：");
        if(at<0)return null;
        String[] parts=page.substring(at+4).trim().split("\\s+");
        for(int i=parts.length-1;i>=0;i--){City c=byName(context,parts[i]);if(c!=null)return c;}
        return null;
    }

    private static City byGeoIp(Context context,String body){
        if(body==null)return null;
        try{
            org.json.JSONObject json=new org.json.JSONObject(body);
            String name=json.optString("city","").trim();
            if(name.isEmpty())return null;
            if(json.optString("country_code","").equals("CN")){
                City c=byPinyin(context,name);
                if(c!=null)return c;
            }
            City world=byEnglish(context,name);
            return world!=null?world:byPinyin(context,name);
        }catch(Exception notJson){return null;}
    }

    /** The pinyin column is "kunming km"; ip.sb writes the same city as "Kunming". */
    private static City byPinyin(Context context,String name){
        String want=name.toLowerCase(Locale.US).trim();
        if(want.endsWith(" city"))want=want.substring(0,want.length()-5);
        if(want.isEmpty())return null;
        for(City c:all(context))if(c.china&&c.pinyin.startsWith(want+" "))return c;
        return null;
    }

    private static String read(String url){
        try{
            java.net.HttpURLConnection conn=(java.net.HttpURLConnection)new java.net.URL(url).openConnection();
            conn.setConnectTimeout(4000);conn.setReadTimeout(4000);conn.setRequestProperty("User-Agent","Mozilla/5.0");
            BufferedReader in=new BufferedReader(new InputStreamReader(conn.getInputStream(),StandardCharsets.UTF_8));
            StringBuilder body=new StringBuilder();String line;
            while((line=in.readLine())!=null){body.append(line).append(' ');if(body.length()>4096)break;}
            in.close();conn.disconnect();
            return body.toString();
        }catch(Exception unreachable){return null;}
    }

    /** Searches names, pinyin, initials, English names and the province/city path. Empty query: hot cities.
     *  filter: 0 = all, 1 = China, 2 = the world. */
    static ArrayList<City> search(Context context,String query,int filter){
        ArrayList<City> source=all(context),list=new ArrayList<>();
        String q=query==null?"":query.trim().toLowerCase(Locale.ROOT);
        String compact=q.replace(" ","");
        if(compact.isEmpty()){
            String[] ids=filter==2?HOT_WORLD:filter==1?HOT_CN:merge(HOT_CN,HOT_WORLD);
            for(String id:ids){City c=byId(context,id.startsWith("w:")||isWorldId(id)?(id.startsWith("w:")?id:"w:"+id):id);if(c!=null&&(filter==0||(filter==1)==c.china))list.add(c);}
            return list;
        }
        String bare=bare(compact);
        final class Hit{City city;int score;Hit(City c,int s){city=c;score=s;}}
        ArrayList<Hit> hits=new ArrayList<>();
        for(City c:source){
            if(filter==1&&!c.china||filter==2&&c.china)continue;
            String name=c.name.toLowerCase(Locale.ROOT),bn=bare(name),py=c.pinyin==null?"":c.pinyin.toLowerCase(Locale.ROOT),en=c.english==null?"":c.english.toLowerCase(Locale.ROOT);
            String path=c.path==null?"":c.path.toLowerCase(Locale.ROOT);
            int score=-1;
            if(name.equals(compact)||bn.equals(bare))score=0;
            else if(name.startsWith(compact)||bn.startsWith(bare))score=1;
            else if(name.contains(compact)||bare.length()>1&&bn.contains(bare))score=2;
            else if(py.startsWith(compact))score=3;
            else if(py.contains(" "+compact)||py.contains(compact))score=4;
            else if(en.startsWith(compact))score=5;
            else if(en.contains(compact))score=6;
            else if(path.contains(compact))score=7;
            if(score>=0)hits.add(new Hit(c,score));
        }
        Collections.sort(hits,(a,b)->a.score!=b.score?Integer.compare(a.score,b.score):Integer.compare(a.city.name.length(),b.city.name.length()));
        for(Hit h:hits)if(list.size()<120)list.add(h.city);
        return list;
    }

    /** The province/region a Chinese channel belongs to: 浙江, 北京, 内蒙古… */
    static String province(City c){
        if(c==null||!c.china)return "";
        int at=c.path==null?-1:c.path.indexOf(" · ");
        return at<0?c.path:c.path.substring(0,at);
    }

    /** Province → number of channels, in the order of the channels file (北京, 上海, 天津…). */
    static LinkedHashMap<String,Integer> provinceCounts(Context context){
        LinkedHashMap<String,Integer> out=new LinkedHashMap<>();
        for(City c:all(context)){
            if(!c.china)continue;
            String p=province(c);
            Integer n=out.get(p);
            out.put(p,n==null?1:n+1);
        }
        return out;
    }

    /** Every channel of one province, in file order. */
    static ArrayList<City> inProvince(Context context,String province){
        ArrayList<City> out=new ArrayList<>();
        if(province==null||province.isEmpty())return out;
        for(City c:all(context))if(c.china&&province.equals(province(c)))out.add(c);
        return out;
    }

    /** The world cities, for browsing without typing. */
    static ArrayList<City> world(Context context){
        ArrayList<City> out=new ArrayList<>();
        for(City c:all(context))if(!c.china)out.add(c);
        return out;
    }

    private static boolean isWorldId(String id){for(String w:HOT_WORLD)if(w.equals(id))return true;return false;}
    private static String[] merge(String[] a,String[] b){
        String[] out=new String[a.length+b.length];System.arraycopy(a,0,out,0,a.length);System.arraycopy(b,0,out,a.length,b.length);return out;
    }
    private static String bare(String s){
        return s.replaceAll("(特别行政区|自治县|自治旗|自治区|地区|新区|林区|市辖区|市|县|区|旗|盟)$","");
    }
}
