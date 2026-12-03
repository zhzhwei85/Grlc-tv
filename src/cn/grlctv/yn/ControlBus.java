package cn.grlctv.yn;

import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import java.lang.ref.WeakReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

final class ControlBus {
    static final String EXTRA_REMOTE = "grlc.remote";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static WeakReference<MainActivity> current = new WeakReference<>(null);

    private ControlBus() {}

    static void attach(MainActivity activity) { current = new WeakReference<>(activity); }

    static void detach(MainActivity activity) {
        MainActivity old = current.get();
        if (old == activity) current.clear();
    }

    static boolean ready() {
        MainActivity activity = current.get();
        return activity != null && !activity.isDestroyed() && activity.remoteReady();
    }

    static JSONObject execute(Context context, JSONObject request) {
        final JSONObject[] result = {null};
        MainActivity activity = current.get();
        if (activity != null && !activity.isDestroyed() && activity.remoteReady()) {
            CountDownLatch done = new CountDownLatch(1);
            MAIN.post(() -> {
                try { result[0] = activity.handleRemote(request); }
                catch (RuntimeException ignored) { result[0] = error("操作没有完成。"); }
                finally { done.countDown(); }
            });
            try { if (!done.await(1200, TimeUnit.MILLISECONDS)) return error("电视界面没有及时响应。"); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); return error("操作已取消。"); }
            return result[0] == null ? error("电视界面没有响应。") : result[0];
        }
        try {
            Intent intent = new Intent(context, MainActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            intent.putExtra(EXTRA_REMOTE, request.toString());
            context.startActivity(intent);
            JSONObject out = new JSONObject().put("ok", true).put("queued", true);
            return out;
        } catch (Exception ignored) {
            return error("无法打开脱岗TV，请先在电视上打开应用。");
        }
    }

    static JSONObject takePending(MainActivity activity) {
        try {
            Intent intent = activity.getIntent();
            String raw = intent == null ? null : intent.getStringExtra(EXTRA_REMOTE);
            if (raw == null || raw.isEmpty()) return null;
            intent.removeExtra(EXTRA_REMOTE);
            return new JSONObject(raw);
        } catch (Exception ignored) { return null; }
    }

    static JSONObject error(String message) {
        try { return new JSONObject().put("ok", false).put("error", message); }
        catch (Exception ignored) { return new JSONObject(); }
    }
}
