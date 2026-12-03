package cn.grlctv.yn;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.graphics.PixelFormat;
import android.media.AudioAttributes;
import android.media.ExifInterface;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.util.Log;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.Toast;
import java.io.File;
import java.lang.ref.WeakReference;

/** Full-screen, resource-free player used by the DLNA renderer. */
public final class RendererPlayerActivity extends Activity
        implements DlnaPlayback.Listener, SurfaceHolder.Callback,
        MediaPlayer.OnPreparedListener, MediaPlayer.OnCompletionListener,
        MediaPlayer.OnErrorListener, MediaPlayer.OnVideoSizeChangedListener {
    private static final long TICK_MS = 500;
    private static final long MAX_IMAGE_PIXELS = 8L * 1024 * 1024;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private FrameLayout root;
    private SurfaceView surfaceView;
    private ImageView imageView;
    private SurfaceHolder holder;
    private MediaPlayer player;
    private DlnaStreamProxy streamProxy;
    private Bitmap bitmap;
    private DlnaPlayback.Media current;
    private long renderedGeneration = -1;
    private boolean surfaceReady;
    private boolean preparing;
    private boolean wantPlay;
    private boolean destroyed;
    private long pendingSeek = -1;

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            MediaPlayer value = player;
            if (value != null && !destroyed) {
                try {
                    if (value.isPlaying()) {
                        DlnaPlayback.reportPosition(value.getCurrentPosition(), value.getDuration());
                    }
                } catch (IllegalStateException ignored) {}
                ui.postDelayed(this, TICK_MS);
            }
        }
    };

    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN
                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                WindowManager.LayoutParams.FLAG_FULLSCREEN
                        | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setFormat(PixelFormat.OPAQUE);
        immersive();

        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);
        surfaceView = new SurfaceView(this);
        surfaceView.setBackgroundColor(0xFF000000);
        // Amlogic composites alpha video frames as invisible on this TCL firmware.
        surfaceView.getHolder().setFormat(PixelFormat.OPAQUE);
        // This firmware ignores z-order changes made after the player is prepared.
        surfaceView.setZOrderOnTop(true);
        surfaceView.getHolder().addCallback(this);
        imageView = new ImageView(this);
        imageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        imageView.setBackgroundColor(0xFF000000);
        imageView.setVisibility(View.GONE);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        root.addView(imageView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
    }

    @Override protected void onStart() {
        super.onStart();
        DlnaPlayback.attach(this);
        restore();
    }

    @Override protected void onResume() {
        super.onResume();
        immersive();
        ui.removeCallbacks(ticker);
        ui.postDelayed(ticker, TICK_MS);
    }

    @Override protected void onPause() {
        ui.removeCallbacks(ticker);
        if (player != null && wantPlay) {
            try { if (player.isPlaying()) { player.pause(); DlnaPlayback.playerPaused(); } }
            catch (IllegalStateException ignored) {}
            wantPlay = false;
        }
        super.onPause();
    }

    @Override protected void onStop() {
        releasePlayer();
        DlnaPlayback.detach(this);
        super.onStop();
    }

    @Override protected void onDestroy() {
        destroyed = true;
        ui.removeCallbacksAndMessages(null);
        DlnaPlayback.detach(this);
        releasePlayer();
        recycleBitmap();
        super.onDestroy();
    }

    @Override public void onPlay(long generation) {
        ui.post(() -> load(generation));
    }

    @Override public void onPauseRequested() {
        ui.post(() -> pausePlayer());
    }

    @Override public void onStopRequested() {
        ui.post(() -> finish());
    }

    @Override public void onSeek(long positionMs) {
        ui.post(() -> seekPlayer(positionMs));
    }

    @Override public void onVolume(int volume, boolean muted) {
        ui.post(() -> applyVolume(volume, muted));
    }

    @Override public void onError(String message) {
        ui.post(() -> {
            if (!destroyed) Toast.makeText(this, message == null ? "播放失败" : message, Toast.LENGTH_LONG).show();
            finish();
        });
    }

    @Override public void surfaceCreated(SurfaceHolder value) {
        holder = value;
        surfaceReady = true;
        if (current != null && current.video) prepareVideo();
    }

    @Override public void surfaceChanged(SurfaceHolder value, int format, int width, int height) {
        if (player != null) fitVideo(width, height);
    }

    @Override public void surfaceDestroyed(SurfaceHolder value) {
        surfaceReady = false;
        holder = null;
        releasePlayer();
    }

    @Override public void onPrepared(MediaPlayer value) {
        if (destroyed || value != player || current == null) return;
        preparing = false;
        try {
            long duration = Math.max(0, value.getDuration());
            DlnaPlayback.reportReady(duration);
            fitVideo(root.getWidth(), root.getHeight());
            if (pendingSeek >= 0) {
                long target = duration > 0 ? Math.min(pendingSeek, duration) : pendingSeek;
                value.seekTo((int) Math.min(Integer.MAX_VALUE, target));
                pendingSeek = -1;
            }
            if (wantPlay) {
                value.start();
                ui.removeCallbacks(ticker);
                ui.postDelayed(ticker, TICK_MS);
            } else {
                value.pause();
                DlnaPlayback.playerPaused();
            }
        } catch (IllegalStateException e) {
            failPlayer(e);
        }
    }

    @Override public void onCompletion(MediaPlayer value) {
        if (value != player || current == null) return;
        wantPlay = false;
        pendingSeek = 0;
        try { DlnaPlayback.reportPosition(value.getDuration(), value.getDuration()); }
        catch (IllegalStateException ignored) {}
        DlnaPlayback.playerPaused();
    }

    @Override public boolean onError(MediaPlayer value, int what, int extra) {
        if (value != player) return true;
        failPlayer(new IllegalStateException("MediaPlayer error " + what + "/" + extra));
        return true;
    }

    @Override public void onVideoSizeChanged(MediaPlayer value, int width, int height) {
        if (value == player) fitVideo(root.getWidth(), root.getHeight());
    }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (wantPlay && current != null) pausePlayer();
            else finish();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER
                || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_SPACE) {
            if (current == null) return true;
            if (wantPlay) pausePlayer();
            else resumePlayer();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private void restore() {
        DlnaPlayback.Media value = DlnaPlayback.snapshot();
        if (value == null || DlnaPlayback.STOPPED.equals(DlnaPlayback.transportState())) {
            finish();
            return;
        }
        load(value.generation);
    }

    private void load(long generation) {
        if (destroyed) return;
        DlnaPlayback.Media value = DlnaPlayback.snapshot();
        if (value == null || value.generation != generation) return;
        if (current != null && current.generation == generation) {
            wantPlay = DlnaPlayback.PLAYING.equals(DlnaPlayback.transportState())
                    || DlnaPlayback.TRANSITIONING.equals(DlnaPlayback.transportState());
            if (value.video) {
                if (wantPlay) resumePlayer();
                else pausePlayer();
            } else if (wantPlay) DlnaPlayback.reportReady(0);
            else DlnaPlayback.playerPaused();
            return;
        }
        renderedGeneration = generation;
        releasePlayer();
        recycleBitmap();
        current = value;
        pendingSeek = DlnaPlayback.position();
        wantPlay = DlnaPlayback.PLAYING.equals(DlnaPlayback.transportState())
                || DlnaPlayback.TRANSITIONING.equals(DlnaPlayback.transportState());
        if (value.video) {
            imageView.setVisibility(View.GONE);
            surfaceView.setVisibility(View.VISIBLE);
            if (surfaceReady) prepareVideo();
        } else {
            surfaceView.setVisibility(View.GONE);
            imageView.setVisibility(View.VISIBLE);
            decodeImage(value);
        }
    }

    private void prepareVideo() {
        if (destroyed || current == null || !current.video || !surfaceReady || holder == null
                || (player != null && !preparing)) return;
        releasePlayer();
        MediaPlayer value = new MediaPlayer();
        try {
            value.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build());
            value.setDisplay(holder);
            value.setScreenOnWhilePlaying(true);
            value.setOnPreparedListener(this);
            value.setOnCompletionListener(this);
            value.setOnErrorListener(this);
            value.setOnVideoSizeChangedListener(this);
            applyVolumeTo(value);
            if (current.file != null) value.setDataSource(current.file.getAbsolutePath());
            else {
                streamProxy = DlnaStreamProxy.start(this, current.streamUri);
                value.setDataSource(streamProxy.url());
            }
            player = value;
            preparing = true;
            value.prepareAsync();
        } catch (Exception e) {
            try { value.release(); } catch (IllegalStateException ignored) {}
            failPlayer(e);
        }
    }

    private void resumePlayer() {
        if (current == null || destroyed) return;
        wantPlay = true;
        if (!current.video) {
            DlnaPlayback.reportReady(0);
            return;
        }
        if (player == null) {
            prepareVideo();
            return;
        }
        try {
            if (preparing) return;
            if (pendingSeek >= 0) {
                long duration = Math.max(0, player.getDuration());
                player.seekTo((int) Math.min(Integer.MAX_VALUE,
                        duration > 0 ? Math.min(duration, pendingSeek) : pendingSeek));
                pendingSeek = -1;
            }
            player.start();
            DlnaPlayback.reportReady(player.getDuration());
            ui.removeCallbacks(ticker);
            ui.postDelayed(ticker, TICK_MS);
        } catch (IllegalStateException e) {
            failPlayer(e);
        }
    }

    private void pausePlayer() {
        wantPlay = false;
        if (current != null && !current.video) {
            DlnaPlayback.playerPaused();
            return;
        }
        if (player == null) return;
        try {
            if (player.isPlaying()) {
                player.pause();
                DlnaPlayback.reportPosition(player.getCurrentPosition(), player.getDuration());
            }
            DlnaPlayback.playerPaused();
        } catch (IllegalStateException ignored) {}
    }

    private void seekPlayer(long positionMs) {
        if (current == null || positionMs < 0) return;
        pendingSeek = positionMs;
        if (!current.video) return;
        if (player == null || preparing) return;
        try {
            long duration = Math.max(0, player.getDuration());
            long target = duration > 0 ? Math.min(duration, positionMs) : positionMs;
            player.seekTo((int) Math.min(Integer.MAX_VALUE, target));
            pendingSeek = -1;
            DlnaPlayback.reportPosition(target, duration);
        } catch (IllegalStateException e) {
            failPlayer(e);
        }
    }

    private void applyVolume(int volume, boolean muted) {
        applyVolumeTo(player);
    }

    private void applyVolumeTo(MediaPlayer value) {
        if (value == null) return;
        try {
            float level = DlnaPlayback.muted() ? 0f : DlnaPlayback.volume() / 100f;
            value.setVolume(level, level);
        } catch (IllegalStateException ignored) {}
    }

    private void fitVideo(int width, int height) {
        MediaPlayer value = player;
        if (value == null || root == null || width <= 0 || height <= 0) return;
        try {
            int videoWidth = value.getVideoWidth(), videoHeight = value.getVideoHeight();
            if (videoWidth <= 0 || videoHeight <= 0) return;
            double scale = Math.min((double) width / videoWidth, (double) height / videoHeight);
            int targetWidth = Math.max(1, (int) Math.round(videoWidth * scale));
            int targetHeight = Math.max(1, (int) Math.round(videoHeight * scale));
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(targetWidth, targetHeight, Gravity.CENTER);
            surfaceView.setLayoutParams(params);
        } catch (IllegalStateException ignored) {}
    }

    private void decodeImage(DlnaPlayback.Media value) {
        final WeakReference<RendererPlayerActivity> self = new WeakReference<>(this);
        final long generation = value.generation;
        final int targetWidth = Math.max(1, root.getWidth());
        final int targetHeight = Math.max(1, root.getHeight());
        Thread thread = new Thread(() -> {
            Bitmap decoded = decodeSampled(value.file, targetWidth, targetHeight);
            RendererPlayerActivity activity = self.get();
            if (activity == null) { if (decoded != null) decoded.recycle(); return; }
            activity.ui.post(() -> activity.showImage(generation, decoded));
        }, "DLNA 图片解码");
        thread.setDaemon(true);
        thread.start();
    }

    private static Bitmap decodeSampled(File file, int targetWidth, int targetHeight) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), options);
        if (options.outWidth <= 0 || options.outHeight <= 0) return null;
        boolean swap = false;
        try {
            ExifInterface exif = new ExifInterface(file.getAbsolutePath());
            int orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            swap = orientation == ExifInterface.ORIENTATION_ROTATE_90
                    || orientation == ExifInterface.ORIENTATION_ROTATE_270
                    || orientation == ExifInterface.ORIENTATION_TRANSPOSE
                    || orientation == ExifInterface.ORIENTATION_TRANSVERSE;
        } catch (Exception ignored) {}
        int width = swap ? options.outHeight : options.outWidth;
        int height = swap ? options.outWidth : options.outHeight;
        int sample = 1;
        while ((width / (sample * 2) >= targetWidth || height / (sample * 2) >= targetHeight
                || (long) width / sample * (height / sample) > MAX_IMAGE_PIXELS) && sample < 1024) {
            sample *= 2;
        }
        options.inJustDecodeBounds = false;
        options.inSampleSize = sample;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap decoded;
        try { decoded = BitmapFactory.decodeFile(file.getAbsolutePath(), options); }
        catch (RuntimeException | OutOfMemoryError ignored) { return null; }
        if (decoded == null) return null;
        try {
            ExifInterface exif = new ExifInterface(file.getAbsolutePath());
            int orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            Matrix matrix = new Matrix();
            switch (orientation) {
                case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: matrix.setScale(-1, 1); break;
                case ExifInterface.ORIENTATION_ROTATE_180: matrix.setRotate(180); break;
                case ExifInterface.ORIENTATION_FLIP_VERTICAL: matrix.setScale(1, -1); break;
                case ExifInterface.ORIENTATION_TRANSPOSE:
                    matrix.setRotate(90); matrix.postScale(-1, 1); break;
                case ExifInterface.ORIENTATION_ROTATE_90: matrix.setRotate(90); break;
                case ExifInterface.ORIENTATION_TRANSVERSE:
                    matrix.setRotate(-90); matrix.postScale(-1, 1); break;
                case ExifInterface.ORIENTATION_ROTATE_270: matrix.setRotate(-90); break;
                default: return decoded;
            }
            Bitmap rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.getWidth(), decoded.getHeight(), matrix, true);
            if (rotated != decoded) decoded.recycle();
            return rotated;
        } catch (Exception ignored) {
            return decoded;
        } catch (OutOfMemoryError ignored) {
            decoded.recycle();
            return null;
        }
    }

    private void showImage(long generation, Bitmap decoded) {
        if (destroyed || current == null || current.generation != generation) {
            if (decoded != null) decoded.recycle();
            return;
        }
        if (decoded == null) {
            DlnaPlayback.playerError("图片无法解码");
            return;
        }
        recycleBitmap();
        bitmap = decoded;
        imageView.setImageBitmap(bitmap);
        imageView.setVisibility(View.VISIBLE);
        DlnaPlayback.reportReady(0);
        if (!wantPlay) DlnaPlayback.playerPaused();
    }

    private void releasePlayer() {
        MediaPlayer value = player;
        player = null;
        preparing = false;
        if (value != null) {
            value.setOnPreparedListener(null);
            value.setOnCompletionListener(null);
            value.setOnErrorListener(null);
            value.setOnVideoSizeChangedListener(null);
            try { value.stop(); } catch (IllegalStateException ignored) {}
            value.release();
        }
        releaseProxy();
    }

    private void releaseProxy() {
        DlnaStreamProxy value = streamProxy;
        streamProxy = null;
        if (value != null) value.close();
    }

    private void recycleBitmap() {
        imageView.setImageDrawable(null);
        if (bitmap != null) {
            bitmap.recycle();
            bitmap = null;
        }
    }

    private void failPlayer(Exception error) {
        Log.e("DlnaPlayer", "playback failed", error);
        UploadServer.traceDlna("PLAYER FAIL " + (error == null ? "" : error.getMessage()));
        DlnaPlayback.playerError("无法播放此媒体");
    }

    private void immersive() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }
}
