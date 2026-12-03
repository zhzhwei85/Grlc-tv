package cn.grlctv.yn;

import android.app.Activity;
import android.graphics.Color;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.MediaController;
import android.widget.TextView;
import android.widget.VideoView;

public final class PlayFileActivity extends Activity {
    private VideoView video;
    private TextView status;
    private MediaController controls;
    private int resumePosition;
    private boolean prepared;

    @Override public void onCreate(Bundle state){
        super.onCreate(state);
        if(state!=null)resumePosition=state.getInt("position");
        FrameLayout root=new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        video=new VideoView(this);
        video.setLayoutParams(new FrameLayout.LayoutParams(-1,-1));
        root.addView(video);
        status=new TextView(this);
        status.setTextColor(Color.WHITE);
        status.setTextSize(18);
        status.setGravity(Gravity.CENTER);
        status.setPadding(32,32,32,32);
        status.setVisibility(View.VISIBLE);
        root.addView(status,new FrameLayout.LayoutParams(-1,-1));
        setContentView(root);
        controls=new MediaController(this);
        controls.setAnchorView(video);
        video.setMediaController(controls);
        String path=getIntent().getStringExtra("path");
        String uri=getIntent().getStringExtra("uri");
        String name=getIntent().getStringExtra("name");
        status.setText(name==null?"正在打开…":"正在打开 "+name);
        try{
            if(path!=null)video.setVideoPath(path);
            else if(uri!=null)video.setVideoURI(Uri.parse(uri));
            else{showError("文件地址无效。");return;}
            video.setOnPreparedListener(new MediaPlayer.OnPreparedListener(){
                @Override public void onPrepared(MediaPlayer player){
                    prepared=true;
                    status.setVisibility(View.GONE);
                    if(resumePosition>0)video.seekTo(resumePosition);
                    video.start();
                    controls.show(3000);
                }
            });
            video.setOnErrorListener(new MediaPlayer.OnErrorListener(){
                @Override public boolean onError(MediaPlayer player,int what,int extra){
                    showError("无法播放此文件，可能是格式不受电视支持，或文件已失效。");
                    return true;
                }
            });
            video.setOnCompletionListener(new MediaPlayer.OnCompletionListener(){
                @Override public void onCompletion(MediaPlayer player){finish();}
            });
        }catch(RuntimeException e){showError("无法播放此文件，请返回后重试。");}
    }

    private void showError(String message){
        status.setText(message);
        status.setVisibility(View.VISIBLE);
    }

    @Override protected void onPause(){
        if(prepared)resumePosition=video.getCurrentPosition();
        video.pause();
        super.onPause();
    }

    @Override protected void onResume(){
        super.onResume();
        if(prepared&&!video.isPlaying())video.start();
    }

    @Override protected void onDestroy(){
        if(controls!=null)controls.hide();
        video.stopPlayback();
        super.onDestroy();
    }

    @Override protected void onSaveInstanceState(Bundle state){
        super.onSaveInstanceState(state);
        if(prepared)state.putInt("position",video.getCurrentPosition());
    }
}
