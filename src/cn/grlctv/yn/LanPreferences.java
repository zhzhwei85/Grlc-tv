package cn.grlctv.yn;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

final class LanPreferences {
    static final String SERVICE = "lan_service";
    static final String BACKGROUND = "lan_background";
    static final String CONTROL = "lan_control";
    static final String FILE_WRITE = "lan_file_write";
    static final String DLNA = "dlna_renderer";
    static final String TREE = "lan_file_tree";

    private LanPreferences() {}

    static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences("grlc", Context.MODE_PRIVATE);
    }

    static boolean service(Context context) { return prefs(context).getBoolean(SERVICE, true); }
    static boolean background(Context context) { return prefs(context).getBoolean(BACKGROUND, false); }
    static boolean control(Context context) { return prefs(context).getBoolean(CONTROL, false); }
    static boolean fileWrite(Context context) { return prefs(context).getBoolean(FILE_WRITE, false); }
    static boolean dlna(Context context) { return prefs(context).getBoolean(DLNA, false); }
    static String tree(Context context) { return prefs(context).getString(TREE, ""); }

    static void set(Context context, String key, boolean value) {
        SettingSchema.edit(prefs(context)).putBoolean(key, value).apply();
    }

    static void setTree(Context context, Uri tree) {
        SettingSchema.edit(prefs(context)).putString(TREE, tree == null ? "" : tree.toString()).apply();
    }
}
