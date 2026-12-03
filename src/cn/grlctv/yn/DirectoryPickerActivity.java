package cn.grlctv.yn;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;

public final class DirectoryPickerActivity extends Activity {
    private static final int REQUEST_STORAGE=910;
    private LinearLayout content;
    private TextView pathView,statusView;
    private Button chooseButton,upButton;
    private File current,volumeRoot;
    private boolean showingRoots;
    private final ArrayList<File> roots=new ArrayList<>();

    @Override protected void onCreate(Bundle state){
        super.onCreate(state);
        if(getActionBar()!=null)getActionBar().hide();
        setTitle("选择接收目录");
        LinearLayout page=new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(0xFF101010);
        int padding=dp(24);
        page.setPadding(padding,padding,padding,padding);
        setContentView(page);
        content=new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        page.addView(content,new LinearLayout.LayoutParams(-1,-1));
        if(hasListPermission()&&(Build.VERSION.SDK_INT>32
                ||checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)==PackageManager.PERMISSION_GRANTED
                ||appOwned(Environment.getExternalStorageDirectory())))showPicker();else showPermissionPanel();
    }

    private boolean hasListPermission(){
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)==PackageManager.PERMISSION_GRANTED
                ||appOwned(Environment.getExternalStorageDirectory());
    }

    private boolean appOwned(File file){
        File own=getExternalFilesDir(null);
        return own!=null&&file!=null&&within(own,file);
    }

    private void requestStorage(){
        ArrayList<String> wanted=new ArrayList<>();
        if(checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)!=PackageManager.PERMISSION_GRANTED)
            wanted.add(Manifest.permission.READ_EXTERNAL_STORAGE);
        if(Build.VERSION.SDK_INT<=32&&checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                !=PackageManager.PERMISSION_GRANTED)
            wanted.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        if(wanted.isEmpty()){showPicker();return;}
        try{requestPermissions(wanted.toArray(new String[0]),REQUEST_STORAGE);}
        catch(RuntimeException ignored){showPermissionPanel();}
    }

    private void showPermissionPanel(){
        content.removeAllViews();
        TextView title=text("需要存储权限",24,Color.WHITE,true);
        content.addView(title);
        TextView note=text("这台电视没有系统目录选择器。需要允许脱岗TV访问电视存储，才能选择接收目录并写入文件。",16,0xFFCCCCCC,false);
        note.setPadding(0,dp(12),0,dp(24));
        content.addView(note);
        Button grant=button("授权存储权限");
        grant.setOnClickListener(v->requestStorage());
        content.addView(grant,new LinearLayout.LayoutParams(-1,dp(52)));
        Button settings=button("打开应用设置");
        settings.setOnClickListener(v->openAppSettings());
        content.addView(settings,new LinearLayout.LayoutParams(-1,dp(52)));
        grant.requestFocus();
    }

    private void openAppSettings(){
        try{
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:"+getPackageName())));
        }catch(RuntimeException ignored){
            Toast(this,"没有可打开的应用权限页面。");
        }
    }

    private void showPicker(){
        content.removeAllViews();
        if(roots.isEmpty())discoverRoots();
        if(current==null){
            File primary=Environment.getExternalStorageDirectory();
            current=primary!=null&&primary.isDirectory()?primary:roots.isEmpty()?null:roots.get(0);
            volumeRoot=current;
        }
        if(current==null){
            content.addView(text("没有找到可用的电视存储目录。",18,Color.WHITE,false));
            return;
        }
        TextView title=text("选择接收目录",24,Color.WHITE,true);
        content.addView(title);
        pathView=text(current.getAbsolutePath(),14,0xFF9FA8DA,false);
        pathView.setSingleLine(true);
        pathView.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        pathView.setPadding(0,dp(8),0,0);
        content.addView(pathView);
        statusView=text("",14,0xFFCCCCCC,false);
        statusView.setPadding(0,dp(4),0,dp(12));
        content.addView(statusView);
        LinearLayout actions=new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        chooseButton=button("选择此目录");
        chooseButton.setOnClickListener(v->choose());
        actions.addView(chooseButton,new LinearLayout.LayoutParams(0,dp(48),1));
        upButton=button("上一级");
        upButton.setOnClickListener(v->up());
        LinearLayout.LayoutParams up=new LinearLayout.LayoutParams(0,dp(48),1);
        up.leftMargin=dp(10);actions.addView(upButton,up);
        Button devices=button("存储设备");
        devices.setOnClickListener(v->{showingRoots=true;refresh();});
        LinearLayout.LayoutParams device=new LinearLayout.LayoutParams(0,dp(48),1);
        device.leftMargin=dp(10);actions.addView(devices,device);
        content.addView(actions,new LinearLayout.LayoutParams(-1,dp(48)));
        ScrollView scroll=new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout list=new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(0,dp(12),0,0);
        scroll.addView(list,new ScrollLayoutParams());
        content.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        refresh(list);
    }

    private void refresh(){refresh(null);}

    private void refresh(LinearLayout list){
        if(list==null){
            for(int i=0;i<content.getChildCount();i++){
                View child=content.getChildAt(i);
                if(child instanceof ScrollView)list=(LinearLayout)((ScrollView)child).getChildAt(0);
            }
        }
        if(list==null)return;
        list.removeAllViews();
        pathView.setText(showingRoots?"存储设备":current.getAbsolutePath());
        statusView.setText(showingRoots?"选择内部存储或已连接的 U 盘。":
                current.canWrite()?"此目录可写入。":"此目录不可写，请选择其他目录。");
        chooseButton.setEnabled(!showingRoots&&current.canWrite());
        upButton.setEnabled(!showingRoots&&!current.equals(volumeRoot));
        ArrayList<File> entries=new ArrayList<>();
        if(showingRoots){
            entries.addAll(roots);
        }else{
            File[] children=current.listFiles();
            if(children!=null)for(File child:children)if(child.isDirectory())entries.add(child);
        }
        Collections.sort(entries,new Comparator<File>(){
            @Override public int compare(File a,File b){return a.getName().compareToIgnoreCase(b.getName());}
        });
        if(entries.isEmpty()){
            TextView empty=text(showingRoots?"没有可用存储设备。":"没有子目录。",16,0xFF888888,false);
            empty.setPadding(0,dp(16),0,dp(16));
            list.addView(empty);
        }
        for(File entry:entries){
            Button row=button(entry.getName());
            row.setGravity(Gravity.LEFT|Gravity.CENTER_VERTICAL);
            row.setContentDescription(entry.getAbsolutePath());
            row.setOnClickListener(v->enter(entry));
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,dp(52));
            lp.bottomMargin=dp(6);list.addView(row,lp);
        }
        if(!showingRoots&&chooseButton.isEnabled())chooseButton.requestFocus();
        else if(list.getChildCount()>0)list.getChildAt(0).requestFocus();
    }

    private void enter(File directory){
        try{
            File canonical=directory.getCanonicalFile();
            if(showingRoots){
                volumeRoot=canonical;
                showingRoots=false;
            }else if(!within(volumeRoot,canonical)){
                return;
            }
            current=canonical;
            refresh();
        }catch(IOException ignored){}
    }

    private void up(){
        if(showingRoots)return;
        if(current.equals(volumeRoot)){showingRoots=true;refresh();return;}
        File parent=current.getParentFile();
        if(parent==null||!within(volumeRoot,parent))current=volumeRoot;else current=parent;
        refresh();
    }

    private void choose(){
        if(showingRoots||current==null||!current.canWrite())return;
        Uri picked=Uri.fromFile(current);
        if(!SafStore.acceptFileTree(this,picked))return;
        Toast(this,"已选择接收目录："+current.getAbsolutePath());
        Intent data=new Intent();
        data.setData(picked);
        setResult(RESULT_OK,data);
        finish();
    }

    @Override public void onBackPressed(){
        if(!showingRoots&&!current.equals(volumeRoot))up();else super.onBackPressed();
    }

    @Override public void onRequestPermissionsResult(int request,String[] permissions,int[] results){
        super.onRequestPermissionsResult(request,permissions,results);
        if(request!=REQUEST_STORAGE)return;
        if(hasListPermission()&&(Build.VERSION.SDK_INT>32
                ||checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)==PackageManager.PERMISSION_GRANTED
                ||appOwned(Environment.getExternalStorageDirectory())))showPicker();else showPermissionPanel();
    }

    private void discoverRoots(){
        roots.clear();
        addRoot(Environment.getExternalStorageDirectory());
        addRoot(new File("/storage/emulated/0"));
        addChildren(new File("/storage"));
        addChildren(new File("/mnt/media_rw"));
        addChildren(new File("/mnt/usb"));
        addChildren(new File("/mnt/extsd"));
    }

    private void addChildren(File parent){
        File[] children=parent.listFiles();
        if(children!=null)for(File child:children)if(child.isDirectory())addRoot(child);
    }

    private void addRoot(File file){
        if(file==null||!file.isDirectory()||!file.canRead())return;
        try{
            File canonical=file.getCanonicalFile();
            for(File existing:roots)if(existing.equals(canonical))return;
            roots.add(canonical);
        }catch(IOException ignored){}
    }

    private static boolean within(File root,File file){
        String parent=root.getPath(),child=file.getPath();
        if(!parent.endsWith(File.separator))parent+=File.separator;
        return child.equals(root.getPath())||child.startsWith(parent);
    }

    private Button button(String label){
        Button button=new Button(this);
        button.setText(label);
        button.setTextSize(16);
        button.setTextColor(Color.WHITE);
        button.setMinHeight(dp(48));
        button.setAllCaps(false);
        return button;
    }

    private TextView text(String value,float size,int color,boolean bold){
        TextView view=new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if(bold)view.setTypeface(android.graphics.Typeface.create("sans-serif-medium",android.graphics.Typeface.NORMAL));
        return view;
    }

    private int dp(int value){return Math.round(value*getResources().getDisplayMetrics().density);}

    private static final class ScrollLayoutParams extends ScrollView.LayoutParams {
        ScrollLayoutParams(){super(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);}
    }

    private static void Toast(Activity activity,String message){
        android.widget.Toast.makeText(activity,message,android.widget.Toast.LENGTH_LONG).show();
    }
}
