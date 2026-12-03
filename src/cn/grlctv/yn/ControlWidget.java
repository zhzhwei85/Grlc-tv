package cn.grlctv.yn;

import android.content.*;
import android.net.*;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.view.*;
import android.widget.*;

/** Control: the TV's connection, picture and sound, accessories and settings as four tiles, in the spirit of
 *  Control Center. Each shows its state and opens the matching page of the TV's own Settings. */
final class ControlWidget extends Widget {
    static final float PAD=18,GAP=12;
    final float tileW=(w-PAD*2-GAP)/2,tileH=(WidgetBoard.ROW_H-PAD*2-GAP)/2;
    final Tile network,picture,accessories,settings;
    final Runnable tick=new Runnable(){public void run(){if(!active)return;update();timer.postDelayed(this,15000);}};

    ControlWidget(Context context,WidgetBoard.Host host){
        super(context,host,WidgetBoard.width("control"));
        network=tile("wifi","Wi-Fi",0,0,0,()->host.settings("wifi"));
        picture=tile("tv","画面与声音",1,1,0,()->host.settings("root"));
        accessories=tile("remote","配件",2,0,1,()->host.settings("root"));
        settings=tile("gear","设置",3,1,1,()->host.settings("root"));
        accessories.set("遥控器、蓝牙设备","在电视设置的「蓝牙」中配对遥控器、音箱、耳机或手柄。",false);
        settings.set("应用、存储等","电视的全部设置：应用、存储、日期、语言等。",false);
        update();
    }
    private Tile tile(String kind,String title,int index,int col,int row,Runnable action){Tile t=new Tile(kind,title,tileW,tileH,index,action);addView(t,pos(tileW,tileH,PAD+col*(tileW+GAP),PAD+row*(tileH+GAP)));return t;}
    @Override void setActive(boolean value){boolean was=active;super.setActive(value);timer.removeCallbacks(tick);if(value&&!was)timer.post(tick);}
    @Override void refresh(){update();}

    @SuppressWarnings("deprecation")
    void update(){
        Context c=getContext();
        try{
            ConnectivityManager cm=(ConnectivityManager)c.getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkCapabilities caps=cm.getNetworkCapabilities(cm.getActiveNetwork());
            if(caps!=null&&caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)){network.glyph.kind("ethernet");network.name.setText("有线网络");network.set("已连接","已通过网线连接。按 OK 打开网络设置。",true);}
            else if(caps!=null&&caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)){
                WifiInfo info=((WifiManager)c.getApplicationContext().getSystemService(Context.WIFI_SERVICE)).getConnectionInfo();
                String ssid=info==null?null:info.getSSID();if(ssid!=null){ssid=ssid.replace("\"","");if(ssid.startsWith("<")||ssid.isEmpty())ssid=null;}
                int level=info==null?0:WifiManager.calculateSignalLevel(info.getRssi(),4);String signal=new String[]{"较弱","一般","良好","极佳"}[Math.max(0,Math.min(3,level))];
                boolean online=caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                network.glyph.kind("wifi");network.name.setText("Wi-Fi");
                network.set(ssid!=null?ssid:online?signal+" 信号":"无网络",(ssid!=null?"已连接到 "+ssid+". ":"已连接。")+signal+" 信号"+(online?"":"，无网络")+"。按 OK 打开 Wi-Fi 设置。",true);
            } else {network.glyph.kind("offline");network.name.setText("Wi-Fi");network.set("未连接","电视当前离线。按 OK 打开 Wi-Fi 设置进行连接。",false);}
        }catch(RuntimeException e){network.set("网络设置","按 OK 打开网络设置。",false);}
        try{
            Display.Mode mode=((android.app.Activity)host.activity()).getWindowManager().getDefaultDisplay().getMode();
            int h=Math.min(mode.getPhysicalHeight(),mode.getPhysicalWidth());String res=h>=2160?"4K":h>=1440?"1440p":h>=1080?"1080p":h>=720?"720p":h+"p";
            String hz=Math.round(mode.getRefreshRate())+" Hz";
            picture.set(res+" · "+hz,"输出 "+res+"，刷新率 "+hz+"。按 OK 打开电视设置，再选「图效」或「声效」调整画面与声音。",false);
        }catch(RuntimeException e){picture.set("显示与音频","按 OK 打开显示与声音设置。",false);}
    }
}
