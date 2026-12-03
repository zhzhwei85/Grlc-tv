package cn.grlctv.yn;

import android.content.Context;

/** 内网地址判断。WallSource 判断要不要花流量下载、MainActivity 判断手机扫码能不能连上，
 *  两处用的是同一条规则，所以放在这里，不再从 MainActivity 借一个静态方法。 */
final class Net {
    private Net(){}

    /** Private ranges only: a public address or 169.254.x is not one a phone on the same Wi-Fi can reach. */
    static boolean lanIp(String ip){
        if(ip==null)return false;
        if(ip.startsWith("192.168.")||ip.startsWith("10."))return true;
        if(ip.startsWith("172.")){
            int dot=ip.indexOf('.',4);
            try{int second=Integer.parseInt(ip.substring(4,dot));return second>=16&&second<=31;}catch(RuntimeException ignored){}
        }
        return false;
    }

    static String localIp(Context context){
        try{
            android.net.ConnectivityManager cm=(android.net.ConnectivityManager)context.getSystemService(Context.CONNECTIVITY_SERVICE);
            android.net.Network active=cm==null?null:cm.getActiveNetwork();
            android.net.LinkProperties lp=active==null?null:cm.getLinkProperties(active);
            if(lp!=null){
                String other=null;
                for(android.net.LinkAddress la:lp.getLinkAddresses()){
                    java.net.InetAddress a=la.getAddress();
                    if(!(a instanceof java.net.Inet4Address)||a.isLoopbackAddress())continue;
                    String ip=a.getHostAddress();if(lanIp(ip))return ip;if(other==null)other=ip;
                }
                if(other!=null)return other;
            }
        }catch(RuntimeException ignored){}
        try{
            for(java.net.NetworkInterface network:java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())){
                if(!network.isUp()||network.isLoopback())continue;
                String name=network.getName();
                if(name.startsWith("p2p")||name.startsWith("tun")||name.startsWith("rmnet")||name.startsWith("dummy"))continue;
                for(java.net.InetAddress address:java.util.Collections.list(network.getInetAddresses()))
                    if(address instanceof java.net.Inet4Address&&!address.isLoopbackAddress()&&lanIp(address.getHostAddress()))return address.getHostAddress();
            }
        }catch(Exception ignored){}
        return null;
    }
}
