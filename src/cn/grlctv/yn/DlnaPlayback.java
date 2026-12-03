package cn.grlctv.yn;

import java.io.File;
import java.lang.ref.WeakReference;

/** Process-local bridge between the LAN control thread and the full-screen player Activity. */
final class DlnaPlayback {
    static final String STOPPED = "STOPPED";
    static final String PLAYING = "PLAYING";
    static final String PAUSED_PLAYBACK = "PAUSED_PLAYBACK";
    static final String TRANSITIONING = "TRANSITIONING";

    interface Listener {
        void onPlay(long generation);
        void onPauseRequested();
        void onStopRequested();
        void onSeek(long positionMs);
        void onVolume(int volume, boolean muted);
        void onError(String message);
    }

    static final class Media {
        final File file;
        final boolean video;
        final String title;
        final String uri;
        final String streamUri;
        final long generation;
        Media(File file, boolean video, String title, String uri, String streamUri, long generation) {
            this.file = file;
            this.video = video;
            this.title = title;
            this.uri = uri;
            this.streamUri = streamUri;
            this.generation = generation;
        }
    }

    private static final Object LOCK = new Object();
    private static WeakReference<Listener> listener;
    private static boolean active;
    private static Media media;
    private static boolean loaded;
    private static String transportState = STOPPED;
    private static String error = "";
    private static long generation;
    private static long positionMs;
    private static long durationMs;
    private static int volume = 50;
    private static boolean muted;

    private DlnaPlayback() {}

    static void attach(Listener value) {
        synchronized (LOCK) {
            listener = value == null ? null : new WeakReference<>(value);
            active = value != null;
        }
    }

    static void detach(Listener value) {
        synchronized (LOCK) {
            Listener current = listener == null ? null : listener.get();
            if (current == value) {
                listener = null;
                active = false;
            }
        }
    }

    static boolean isActive() {
        synchronized (LOCK) { return active && listener != null && listener.get() != null; }
    }

    static void play(File file, boolean video, String title, String uri) {
        if (file == null || !file.isFile()) {
            playerError("媒体文件不可用");
            return;
        }
        startMedia(file, video, title, uri, null);
    }

    static void playUrl(String url, boolean video, String title, String uri) {
        if (url == null || url.isEmpty()) {
            playerError("媒体地址不可用");
            return;
        }
        startMedia(null, video, title, uri, url);
    }

    private static void startMedia(File file, boolean video, String title, String uri, String streamUri) {
        synchronized (LOCK) {
            loaded = true;
            positionMs = 0;
            durationMs = 0;
            error = "";
            transportState = TRANSITIONING;
            media = new Media(file, video, title == null ? "" : title, uri == null ? "" : uri, streamUri, ++generation);
            notifyLocked(new Runnable() {
                @Override public void run() {
                    Listener target = listener == null ? null : listener.get();
                    if (target != null) target.onPlay(mediaGenerationLocked());
                }
            });
        }
    }

    static void play() {
        resume();
    }

    static void resume() {
        synchronized (LOCK) {
            if (!loaded || !PAUSED_PLAYBACK.equals(transportState) || media == null) return;
            error = "";
            transportState = PLAYING;
            final long id = media.generation;
            notifyLocked(new Runnable() {
                @Override public void run() {
                    Listener target = listener == null ? null : listener.get();
                    if (target != null) target.onPlay(id);
                }
            });
        }
    }

    static void pause() {
        synchronized (LOCK) {
            if (!loaded || (!PLAYING.equals(transportState) && !TRANSITIONING.equals(transportState))) return;
            transportState = PAUSED_PLAYBACK;
            notifyLocked(new Runnable() {
                @Override public void run() {
                    Listener target = listener == null ? null : listener.get();
                    if (target != null) target.onPauseRequested();
                }
            });
        }
    }

    static void stop() {
        synchronized (LOCK) {
            loaded = false;
            transportState = STOPPED;
            positionMs = 0;
            durationMs = 0;
            error = "";
            notifyLocked(new Runnable() {
                @Override public void run() {
                    Listener target = listener == null ? null : listener.get();
                    if (target != null) target.onStopRequested();
                }
            });
        }
    }

    static void seek(long value) {
        synchronized (LOCK) {
            if (!loaded || value < 0) return;
            long target = durationMs > 0 ? Math.min(value, durationMs) : value;
            positionMs = target;
            notifyLocked(new Runnable() {
                @Override public void run() {
                    Listener target = listener == null ? null : listener.get();
                    if (target != null) target.onSeek(positionMs);
                }
            });
        }
    }

    static void setVolume(int value) {
        synchronized (LOCK) {
            volume = Math.max(0, Math.min(100, value));
            notifyVolumeLocked();
        }
    }

    static void setMute(boolean value) {
        synchronized (LOCK) {
            muted = value;
            notifyVolumeLocked();
        }
    }

    static long position() {
        synchronized (LOCK) { return Math.max(0, positionMs); }
    }

    static long duration() {
        synchronized (LOCK) { return Math.max(0, durationMs); }
    }

    static int volume() {
        synchronized (LOCK) { return volume; }
    }

    static boolean muted() {
        synchronized (LOCK) { return muted; }
    }

    static String transportState() {
        synchronized (LOCK) { return transportState; }
    }

    static String currentTitle() {
        synchronized (LOCK) { return media == null ? "" : media.title; }
    }

    static String currentUri() {
        synchronized (LOCK) { return media == null ? "" : media.uri; }
    }

    static String error() {
        synchronized (LOCK) { return error; }
    }

    static boolean hasMedia() {
        synchronized (LOCK) { return media != null; }
    }

    static Media snapshot() {
        synchronized (LOCK) { return media; }
    }

    static void reportReady(long duration) {
        synchronized (LOCK) {
            durationMs = Math.max(0, duration);
            if (loaded && TRANSITIONING.equals(transportState)) transportState = PLAYING;
        }
    }

    static void reportPosition(long position, long duration) {
        synchronized (LOCK) {
            positionMs = Math.max(0, position);
            if (duration >= 0) durationMs = duration;
            if (loaded && TRANSITIONING.equals(transportState)) transportState = PLAYING;
        }
    }

    static void playerPaused() {
        synchronized (LOCK) {
            if (loaded && !STOPPED.equals(transportState)) transportState = PAUSED_PLAYBACK;
        }
    }

    static void playerStopped() {
        synchronized (LOCK) {
            if (loaded) transportState = PAUSED_PLAYBACK;
        }
    }

    static void playerError(String message) {
        synchronized (LOCK) {
            loaded = false;
            transportState = STOPPED;
            positionMs = 0;
            durationMs = 0;
            error = message == null ? "播放失败" : message;
            notifyLocked(new Runnable() {
                @Override public void run() {
                    Listener target = listener == null ? null : listener.get();
                    if (target != null) target.onError(error);
                }
            });
        }
    }

    private static void notifyVolumeLocked() {
        notifyLocked(new Runnable() {
            @Override public void run() {
                Listener target = listener == null ? null : listener.get();
                if (target != null) target.onVolume(volume, muted);
            }
        });
    }

    private static long mediaGenerationLocked() {
        return media == null ? generation : media.generation;
    }

    private static void notifyLocked(Runnable runnable) {
        Listener target = listener == null ? null : listener.get();
        if (target != null) {
            try { runnable.run(); }
            catch (RuntimeException ignored) {}
        }
    }
}
