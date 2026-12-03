package cn.grlctv.yn;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;

/** Opens the television's own settings pages.
 *
 *  TCL televisions ship /product/app/SystemSettings (com.tcl.settings) instead of AOSP Settings, and its
 *  MainActivity is the only settings activity. It does understand two actions, WIFISETTING and
 *  NETWORKSETTINGS; every other page is a fragment inside that activity, so we open its root. The standard
 *  android.settings.* intents resolve to nothing on these sets, which is why opening them blindly used to
 *  throw ActivityNotFoundException and take Grlc down with it. Every launch here is explicit and checked. */
final class TvSettings {
    static final String PACKAGE="com.tcl.settings";
    static final String ACTIVITY="com.tcl.settings.ui.MainActivity";
    private static final String WIFI="android.intent.action.WIFISETTING";
    private static final String NETWORK="android.intent.action.NETWORKSETTINGS";
    private static final String NOTIFICATION_LISTENERS="android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS";

    private TvSettings(){}

    /** The TV's settings: Wi-Fi, the network panel, or the root drawer (picture, sound, Bluetooth, apps…). */
    static boolean open(Activity activity,String page){
        Intent tcl;
        if("wifi".equals(page))tcl=new Intent(WIFI);
        else if("network".equals(page))tcl=new Intent(NETWORK);
        else tcl=new Intent(Intent.ACTION_MAIN);
        tcl.setComponent(new ComponentName(PACKAGE,ACTIVITY));
        if(launch(activity,tcl))return true;

        // AOSP and Google TV use the standard pages; try them before giving up.
        String[] fallback="wifi".equals(page)
                ?new String[]{Settings.ACTION_WIFI_SETTINGS,Settings.ACTION_SETTINGS}
                :new String[]{Settings.ACTION_SETTINGS};
        for(String action:fallback)if(launch(activity,new Intent(action)))return true;
        return false;
    }

    /** Notification access (needed by Now Playing) has no page on most TCL sets. */
    static boolean notificationAccess(Activity activity){
        if(launch(activity,new Intent(NOTIFICATION_LISTENERS)))return true;
        return false;
    }

    /** App info: the standard page when the TV has one, otherwise no page at all.
     *  Never fall back to the settings root: on FiberHome sets that root opens an auth screen. */
    static boolean appInfo(Activity activity,String pkg){
        Intent intent=new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+pkg));
        if(activity.getPackageManager().resolveActivity(intent,0)==null)return false;
        return launch(activity,intent);
    }

    /** Open a settings page in Grlc's own task.
     *
     *  This used to add FLAG_ACTIVITY_NEW_TASK. That put the TV's settings in a task of its own, and its Back
     *  key ended the task on top of TCL's own launcher instead of Grlc, so Grlc looked as if it had quit.
     *  Without the flag the settings page sits directly above Grlc, and Back pops straight back to Grlc. */
    private static boolean launch(Activity activity,Intent intent){
        try{
            activity.startActivity(intent);
            activity.overridePendingTransition(0,0);
            return true;
        }catch(RuntimeException missing){
            // Some firmware only exports the page to a new task; keep that as a last resort.
            try{
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                activity.startActivity(intent);
                activity.overridePendingTransition(0,0);
                return true;
            }catch(RuntimeException again){
                return false;
            }
        }
    }
}
