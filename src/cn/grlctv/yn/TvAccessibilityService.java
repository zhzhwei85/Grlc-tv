package cn.grlctv.yn;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.content.Intent;
import android.provider.Settings;
import android.graphics.Path;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.Display;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

final class TvAccessibilityService extends AccessibilityService {
    private static final int MAX_NODES = 800;
    private static final int MAX_DEPTH = 48;
    private static final long TAP_DURATION_MS = 80L;
    private static final long SCROLL_DURATION_MS = 260L;
    private static final long DEFAULT_SWIPE_DURATION_MS = 300L;
    private static final long MIN_SWIPE_DURATION_MS = 80L;
    private static final long MAX_SWIPE_DURATION_MS = 1500L;
    private static final long MAX_GESTURE_WAIT_MS = 2500L;
    private static final long GESTURE_CALLBACK_GRACE_MS = 750L;
    private static final Set<String> ACTIONS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "back", "home", "recents", "notifications", "quick_settings",
            "focus.up", "focus.down", "focus.left", "focus.right",
            "select", "click", "scroll.up", "scroll.down", "tap", "swipe")));

    private static volatile WeakReference<TvAccessibilityService> serviceRef =
            new WeakReference<>(null);

    private final Object actionLock = new Object();
    private volatile boolean connected;
    private HandlerThread gestureThread;
    private Handler gestureHandler;

    static boolean available() {
        TvAccessibilityService service = serviceRef == null ? null : serviceRef.get();
        return service != null && service.connected;
    }

    static boolean settingsAvailable(Context context) {
        try {
            return new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .resolveActivity(context.getPackageManager()) != null;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    static JSONObject perform(JSONObject request) {
        try {
            if (request == null) return failure("请求格式无效。");
            Object rawAction = request.opt("action");
            if (!(rawAction instanceof String)) return failure("缺少有效操作。");
            String action = ((String) rawAction).trim();
            if (!ACTIONS.contains(action)) return failure("不支持的操作。");

            TvAccessibilityService service = serviceRef == null ? null : serviceRef.get();
            if (service == null || !service.connected) return failure("无障碍服务未启用。");
            synchronized (service.actionLock) {
                if (!service.connected || serviceRef.get() != service) {
                    return failure("无障碍服务已断开。");
                }
                return result(service.performAction(action, request));
            }
        } catch (Throwable ignored) {
            return failure("操作失败。");
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        if (gestureThread == null || !gestureThread.isAlive()) {
            gestureThread = new HandlerThread("TV 无障碍手势");
            gestureThread.start();
            gestureHandler = new Handler(gestureThread.getLooper());
        }
        connected = true;
        serviceRef = new WeakReference<>(this);
    }

    @Override
    public boolean onUnbind(Intent intent) {
        connected = false;
        if (serviceRef != null && serviceRef.get() == this) {
            serviceRef = new WeakReference<>(null);
        }
        gestureHandler = null;
        if (gestureThread != null) {
            gestureThread.quitSafely();
            gestureThread = null;
        }
        return super.onUnbind(intent);
    }

    @Override
    public void onInterrupt() {
    }

    @Override public void onDestroy() {
        connected = false;
        if (serviceRef != null && serviceRef.get() == this) serviceRef = new WeakReference<>(null);
        gestureHandler = null;
        if (gestureThread != null) {
            gestureThread.quitSafely();
            gestureThread = null;
        }
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
    }

    private String performAction(String action, JSONObject request) {
        switch (action) {
            case "back":
                return globalAction(GLOBAL_ACTION_BACK);
            case "home":
                return globalAction(GLOBAL_ACTION_HOME);
            case "recents":
                return globalAction(GLOBAL_ACTION_RECENTS);
            case "notifications":
                return globalAction(GLOBAL_ACTION_NOTIFICATIONS);
            case "quick_settings":
                return globalAction(GLOBAL_ACTION_QUICK_SETTINGS);
            case "focus.up":
            case "focus.down":
            case "focus.left":
            case "focus.right":
                return moveFocus(action);
            case "select":
                return selectFocus();
            case "click":
                return clickAt(request);
            case "scroll.up":
                return scroll(true);
            case "scroll.down":
                return scroll(false);
            case "tap":
                return tap(request);
            case "swipe":
                return swipe(request);
            default:
                return "不支持的操作。";
        }
    }

    private String globalAction(int action) {
        return performGlobalAction(action) ? null : "系统未执行该全局操作。";
    }

    private String selectFocus() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return "当前没有可访问窗口。";
        AccessibilityNodeInfo focus = null;
        try {
            focus = root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY);
            if (focus == null) focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (focus == null) return "当前没有可访问性或输入焦点。";
            if (!focus.isEnabled()) return "当前焦点不可用。";
            if (!focus.isClickable()) return "当前焦点不可点击。";
            return focus.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    ? null : "无法点击当前焦点。";
        } finally {
            recycle(focus);
            recycle(root);
        }
    }

    private String moveFocus(String action) {
        int direction;
        switch (action) {
            case "focus.up": direction = 0; break;
            case "focus.down": direction = 1; break;
            case "focus.left": direction = 2; break;
            default: direction = 3; break;
        }

        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return "当前没有可访问窗口。";
        AccessibilityNodeInfo current = null;
        List<Candidate> candidates = new ArrayList<>();
        try {
            current = root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY);
            if (current == null) current = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (current == null) return "当前没有可访问性或输入焦点。";
            Rect sourceBounds = new Rect();
            current.getBoundsInScreen(sourceBounds);
            if (sourceBounds.isEmpty()) return "当前焦点没有有效屏幕区域。";
            int sourceX = sourceBounds.centerX();
            int sourceY = sourceBounds.centerY();

            Traversal traversal = new Traversal();
            traversal.walk(root, 0, (node, depth) -> {
                if (!node.isVisibleToUser() || !node.isEnabled()
                        || (!node.isFocusable() && !node.isClickable())) return false;
                Rect bounds = new Rect();
                node.getBoundsInScreen(bounds);
                if (bounds.isEmpty()) return false;
                int x = bounds.centerX();
                int y = bounds.centerY();
                boolean inDirection;
                switch (direction) {
                    case 0: inDirection = y < sourceY; break;
                    case 1: inDirection = y > sourceY; break;
                    case 2: inDirection = x < sourceX; break;
                    default: inDirection = x > sourceX; break;
                }
                if (!inDirection) return false;
                double dx = (double) x - sourceX;
                double dy = (double) y - sourceY;
                candidates.add(new Candidate(node, depth, dx * dx + dy * dy,
                        (long) bounds.width() * bounds.height()));
                return true;
            });
            root = null;
            if (candidates.isEmpty()) return "未找到 " + action + " 方向的可见可聚焦节点。";
            Collections.sort(candidates, (left, right) -> {
                int byDistance = Double.compare(left.distance, right.distance);
                return byDistance != 0 ? byDistance : Long.compare(left.area, right.area);
            });
            for (Candidate candidate : candidates) {
                if (candidate.node.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)) {
                    return null;
                }
            }
            return "无法移动到 " + action + " 方向的节点。";
        } finally {
            recycle(current);
            recycle(root);
            recycleCandidates(candidates);
        }
    }

    private String clickAt(JSONObject request) {
        Double normalizedX = unitCoordinate(request, "x");
        Double normalizedY = unitCoordinate(request, "y");
        if (normalizedX == null || normalizedY == null) {
            return "click 需要 0..1 的 x/y 坐标。";
        }
        Point screen = screenSize();
        if (screen == null) return "无法获取屏幕尺寸。";
        int x = pixel(normalizedX, screen.x);
        int y = pixel(normalizedY, screen.y);
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return "当前没有可访问窗口。";
        List<Candidate> candidates = new ArrayList<>();
        try {
            Traversal traversal = new Traversal();
            traversal.walk(root, 0, (node, depth) -> {
                if (!node.isVisibleToUser() || !node.isEnabled() || !node.isClickable()) {
                    return false;
                }
                Rect bounds = new Rect();
                node.getBoundsInScreen(bounds);
                if (!bounds.contains(x, y)) return false;
                candidates.add(new Candidate(node, depth, 0d,
                        (long) bounds.width() * bounds.height()));
                return true;
            });
            root = null;
            if (candidates.isEmpty()) return "坐标处没有可见可点击节点。";
            Collections.sort(candidates, (left, right) -> {
                int byDepth = Integer.compare(right.depth, left.depth);
                return byDepth != 0 ? byDepth : Long.compare(left.area, right.area);
            });
            for (Candidate candidate : candidates) {
                if (candidate.node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return null;
            }
            return "无法点击坐标处的节点。";
        } finally {
            recycle(root);
            recycleCandidates(candidates);
        }
    }

    private String tap(JSONObject request) {
        Double normalizedX = unitCoordinate(request, "x");
        Double normalizedY = unitCoordinate(request, "y");
        if (normalizedX == null || normalizedY == null) {
            return "tap 需要 0..1 的 x/y 坐标。";
        }
        Point screen = screenSize();
        if (screen == null) return "无法获取屏幕尺寸。";
        Path path = new Path();
        path.moveTo(pixel(normalizedX, screen.x), pixel(normalizedY, screen.y));
        return dispatchGesture(path, TAP_DURATION_MS) ? null : "轻触操作失败。";
    }

    private String swipe(JSONObject request) {
        Double x = unitCoordinate(request, "x");
        Double y = unitCoordinate(request, "y");
        Double x2 = unitCoordinate(request, "x2");
        Double y2 = unitCoordinate(request, "y2");
        if (x == null || y == null || x2 == null || y2 == null) {
            return "swipe 需要 0..1 的 x/y/x2/y2 坐标。";
        }
        long duration = swipeDuration(request);
        if (duration < MIN_SWIPE_DURATION_MS) return "swipe duration 必须为 80..1500 毫秒。";
        Point screen = screenSize();
        if (screen == null) return "无法获取屏幕尺寸。";
        int startX = pixel(x, screen.x);
        int startY = pixel(y, screen.y);
        int endX = pixel(x2, screen.x);
        int endY = pixel(y2, screen.y);
        if (startX == endX && startY == endY) return "swipe 起点和终点不能相同。";
        Path path = new Path();
        path.moveTo(startX, startY);
        path.lineTo(endX, endY);
        return dispatchGesture(path, duration) ? null : "滑动操作失败。";
    }

    private String scroll(boolean upward) {
        Point screen = screenSize();
        if (screen == null) return "无法获取屏幕尺寸。";
        float startY = screen.y * (upward ? 0.62f : 0.38f);
        float endY = screen.y * (upward ? 0.38f : 0.62f);
        Path path = new Path();
        path.moveTo(screen.x * 0.5f, startY);
        path.lineTo(screen.x * 0.5f, endY);
        return dispatchGesture(path, SCROLL_DURATION_MS) ? null : "滚动操作失败。";
    }

    private boolean dispatchGesture(Path path, long duration) {
        try {
            Handler handler = gestureHandler;
            if (handler == null) return false;
            GestureDescription description = new GestureDescription.Builder()
                    .addStroke(new GestureDescription.StrokeDescription(path, 0L, duration))
                    .build();
            GestureCallback callback = new GestureCallback();
            if (!dispatchGesture(description, callback, handler)) return false;
            long waitMs = Math.min(MAX_GESTURE_WAIT_MS,
                    duration + GESTURE_CALLBACK_GRACE_MS);
            return callback.done.await(waitMs, TimeUnit.MILLISECONDS) && callback.completed;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private Point screenSize() {
        WindowManager windows = (WindowManager) getSystemService(WINDOW_SERVICE);
        Display display = windows == null ? null : windows.getDefaultDisplay();
        if (display == null) return null;
        Point size = new Point();
        try {
            display.getRealSize(size);
        } catch (RuntimeException ignored) {
        }
        if (size.x <= 0 || size.y <= 0) {
            size.x = getResources().getDisplayMetrics().widthPixels;
            size.y = getResources().getDisplayMetrics().heightPixels;
        }
        return size.x > 0 && size.y > 0 ? size : null;
    }

    private static Double unitCoordinate(JSONObject request, String key) {
        Object value = request.opt(key);
        if (!(value instanceof Number)) return null;
        double number = ((Number) value).doubleValue();
        if (Double.isNaN(number) || Double.isInfinite(number)
                || number < 0d || number > 1d) return null;
        return number;
    }

    private static long swipeDuration(JSONObject request) {
        if (!request.has("duration")) return DEFAULT_SWIPE_DURATION_MS;
        Object value = request.opt("duration");
        if (!(value instanceof Number)) return -1L;
        double duration = ((Number) value).doubleValue();
        if (Double.isNaN(duration) || Double.isInfinite(duration)
                || duration != Math.rint(duration)
                || duration < MIN_SWIPE_DURATION_MS
                || duration > MAX_SWIPE_DURATION_MS) return -1L;
        return (long) duration;
    }

    private static int pixel(double normalized, int extent) {
        return (int) Math.round(normalized * (extent - 1));
    }

    private static JSONObject result(String error) {
        JSONObject result = new JSONObject();
        try {
            result.put("ok", error == null);
            if (error != null) result.put("error", error);
            result.put("global", true);
        } catch (Throwable ignored) {
        }
        return result;
    }

    private static JSONObject failure(String error) {
        return result(error);
    }

    private static void recycle(AccessibilityNodeInfo node) {
        if (node == null) return;
        try {
            node.recycle();
        } catch (Throwable ignored) {
        }
    }

    private static void recycleCandidates(List<Candidate> candidates) {
        for (Candidate candidate : candidates) recycle(candidate.node);
        candidates.clear();
    }

    private static final class Candidate {
        final AccessibilityNodeInfo node;
        final int depth;
        final double distance;
        final long area;

        Candidate(AccessibilityNodeInfo node, int depth, double distance, long area) {
            this.node = node;
            this.depth = depth;
            this.distance = distance;
            this.area = area;
        }
    }

    private interface Collector {
        boolean collect(AccessibilityNodeInfo node, int depth);
    }

    private static final class Traversal {
        int visited;

        void walk(AccessibilityNodeInfo node, int depth, Collector collector) {
            if (node == null) return;
            if (depth > MAX_DEPTH || visited >= MAX_NODES) {
                recycle(node);
                return;
            }
            visited++;
            boolean retained = false;
            try {
                retained = collector.collect(node, depth);
                if (depth < MAX_DEPTH && visited < MAX_NODES) {
                    int childCount = Math.min(node.getChildCount(), MAX_NODES - visited);
                    for (int i = 0; i < childCount && visited < MAX_NODES; i++) {
                        walk(node.getChild(i), depth + 1, collector);
                    }
                }
            } finally {
                if (!retained) recycle(node);
            }
        }
    }

    private static final class GestureCallback extends GestureResultCallback {
        final CountDownLatch done = new CountDownLatch(1);
        volatile boolean completed;

        @Override
        public void onCompleted(GestureDescription gesture) {
            completed = true;
            done.countDown();
        }

        @Override
        public void onCancelled(GestureDescription gesture) {
            completed = false;
            done.countDown();
        }
    }
}
