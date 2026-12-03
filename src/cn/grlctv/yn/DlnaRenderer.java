package cn.grlctv.yn;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Build;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.json.JSONObject;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

/** A small, one-instance UPnP AV MediaRenderer. It deliberately has no directory or DRM service. */
final class DlnaRenderer implements UploadServer.DlnaApi {
    private static final String SOAP_ENV = "http://schemas.xmlsoap.org/soap/envelope/";
    private static final String SOAP_ENC = "http://schemas.xmlsoap.org/soap/encoding/";
    private static final String CONTROL_NS = "urn:schemas-upnp-org:control-1-0";
    private static final String DIDL_NS = "urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/";
    private static final String DC_NS = "http://purl.org/dc/elements/1.1/";
    private static final int MAX_SOAP_BYTES = 64 * 1024;
    private static final int MAX_URL_LENGTH = 8192;
    private static final int MAX_REDIRECTS = 5;
    private static final int MAX_SUBSCRIPTIONS = 32;
    private static final int NOTIFICATION_ID = 4101;
    /** Advertised DLNA capabilities: byte-range seeks plus the standard streaming flags. Windows
     *  refuses a renderer that only lists a bare MIME type for some formats, so every common
     *  format gets an explicit entry and the PID stays honest about seek support. */
    private static final String DLNA_OP =
            "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000";
    private static final String SINK = "http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_LRG;" + DLNA_OP
            + ",http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_MED;" + DLNA_OP
            + ",http-get:*:image/jpeg:" + DLNA_OP
            + ",http-get:*:image/png:DLNA.ORG_PN=PNG_LRG;" + DLNA_OP
            + ",http-get:*:image/png:" + DLNA_OP
            + ",http-get:*:image/gif:*"
            + ",http-get:*:image/bmp:*"
            + ",http-get:*:video/mp4:DLNA.ORG_PN=AVC_MP4_MP_SD_AAC_MULT5;" + DLNA_OP
            + ",http-get:*:video/mp4:*"
            + ",http-get:*:video/x-matroska:*"
            + ",http-get:*:video/webm:*"
            + ",http-get:*:video/mpeg:*"
            + ",http-get:*:video/x-msvideo:*"
            + ",http-get:*:video/quicktime:*"
            + ",http-get:*:audio/mpeg:DLNA.ORG_PN=MP3;" + DLNA_OP
            + ",http-get:*:audio/mp4:*"
            + ",http-get:*:audio/aac:*"
            + ",http-get:*:audio/x-ms-wma:*"
            + ",http-get:*:image/*:*"
            + ",http-get:*:video/*:*"
            + ",http-get:*:audio/*:*"
            + ",http-get:*:video/*:" + DLNA_OP
            + ",http-get:*:*:*";

    interface MediaConnection extends AutoCloseable {
        int getResponseCode() throws IOException;
        String getHeaderField(String name);
        String getContentType();
        InputStream getInputStream() throws IOException;
        @Override void close();
    }

    private final Context context;
    private final int httpPort;
    private final String udn;
    private final String deviceName;
    private final Map<String, String> scpds = new HashMap<>();
    private final Object lifecycleLock = new Object();
    private final Object mediaLock = new Object();
    private final Object subscriptionLock = new Object();
    private final Map<String, Subscription> subscriptions = new HashMap<>();
    private SsdpAdvertiser advertiser;
    private ExecutorService downloader;
    private ExecutorService events;
    private volatile boolean running;
    private volatile String rendererError = "";
    private MediaSpec media;

    DlnaRenderer(Context context, int httpPort) {
        this.context = context.getApplicationContext();
        this.httpPort = httpPort;
        this.udn = stableUdn(this.context);
        this.deviceName = deviceName(this.context);
        scpds.put("ConnectionManager", connectionManagerScpd());
        scpds.put("AVTransport", avTransportScpd());
        scpds.put("RenderingControl", renderingControlScpd());
    }

    void start() {
        synchronized (lifecycleLock) {
            if (running) return;
            if (!LanPreferences.dlna(context)) return;
            cacheDir();
            running = true;
            rendererError = "";
            downloader = Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "DLNA 下载");
                thread.setDaemon(true);
                return thread;
            });
            events = Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "DLNA 事件");
                thread.setDaemon(true);
                return thread;
            });
            advertiser = new SsdpAdvertiser(context, udn, httpPort);
            advertiser.start();
        }
    }

    void stop() {
        SsdpAdvertiser ad;
        ExecutorService downloadExecutor, eventExecutor;
        synchronized (lifecycleLock) {
            if (!running && advertiser == null && downloader == null && events == null) return;
            running = false;
            ad = advertiser;
            advertiser = null;
            downloadExecutor = downloader;
            eventExecutor = events;
            downloader = null;
            events = null;
        }
        if (ad != null) ad.stop();
        if (downloadExecutor != null) downloadExecutor.shutdownNow();
        if (eventExecutor != null) eventExecutor.shutdownNow();
        synchronized (subscriptionLock) { subscriptions.clear(); }
        synchronized (mediaLock) {
            media = null;
            DlnaPlayback.stop();
        }
        deleteParts();
    }

    boolean running() { return running; }
    @Override public boolean active() { return running; }

    void stopPlayback() {
        synchronized (mediaLock) {
            DlnaPlayback.stop();
            media = null;
            rendererError = "";
        }
        notifySubscribers("AVTransport");
    }

    @Override public String description(String host) {
        if (!validDescriptionHost(host)) return null;
        String base = "http://" + host;
        StringBuilder xml = new StringBuilder(1024);
        xml.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
                .append("<root xmlns=\"urn:schemas-upnp-org:device-1-0\"")
                .append(" xmlns:dlna=\"urn:schemas-dlna-org:device-1-0\"")
                .append(" xmlns:pnpx=\"http://schemas.microsoft.com/windows/pnpx/2005/11\"")
                .append(" xmlns:df=\"http://schemas.microsoft.com/windows/2008/09/devicefoundation\">")
                .append("<specVersion><major>1</major><minor>1</minor></specVersion>")
                .append("<device><deviceType>urn:schemas-upnp-org:device:MediaRenderer:1</deviceType>")
                // Windows' "Cast to Device" only offers renderers that carry the DMR compatible id.
                .append("<pnpx:X_compatibleId>MS_DigitalMediaDeviceClass_DMR_V001</pnpx:X_compatibleId>")
                .append("<df:X_deviceCategory>Multimedia.DMR</df:X_deviceCategory>")
                .append("<dlna:X_DLNADOC>DMR-1.50</dlna:X_DLNADOC>")
                .append("<dlna:X_DLNACAP>av-upload,image-upload,audio-upload</dlna:X_DLNACAP>")
                .append("<friendlyName>").append(xml(deviceName)).append("</friendlyName>")
                .append("<manufacturer>grlctv</manufacturer>")
                .append("<modelName>").append(xml(Build.MODEL == null ? "Android TV" : Build.MODEL)).append("</modelName>")
                .append("<modelNumber>1</modelNumber><serialNumber>1</serialNumber><UDN>")
                .append(xml(udn)).append("</UDN><serviceList>");
        appendDescriptionService(xml, "ConnectionManager", "urn:schemas-upnp-org:service:ConnectionManager:1", base);
        appendDescriptionService(xml, "AVTransport", "urn:schemas-upnp-org:service:AVTransport:1", base);
        appendDescriptionService(xml, "RenderingControl", "urn:schemas-upnp-org:service:RenderingControl:1", base);
        xml.append("</serviceList><iconList><icon><mimetype>image/png</mimetype>")
                .append("<width>120</width><height>120</height><depth>32</depth>")
                .append("<url>/dlna/icon.png</url></icon></iconList>")
                .append("<presentationURL>/</presentationURL>")
                .append("</device></root>");
        return xml.toString();
    }

    private static void appendDescriptionService(StringBuilder xml, String id, String type, String base) {
        xml.append("<service><serviceType>").append(type).append("</serviceType><serviceId>urn:upnp-org:serviceId:")
                .append(id).append("</serviceId><SCPDURL>/dlna/").append(id)
                .append(".xml</SCPDURL><controlURL>/dlna/control/").append(id)
                .append("</controlURL><eventSubURL>/dlna/events/").append(id)
                .append("</eventSubURL></service>");
    }

    @Override public byte[] icon() {
        try {
            Drawable drawable = context.getDrawable(R.drawable.app_icon);
            if (drawable == null) return null;
            int width = 120, height = 120;
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            drawable.setBounds(0, 0, width, height);
            drawable.draw(canvas);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
            bitmap.recycle();
            return out.toByteArray();
        } catch (RuntimeException | OutOfMemoryError ignored) {
            return null;
        }
    }

    @Override public String scpd(String service) {
        String key = serviceKey(service);
        return key == null ? null : scpds.get(key);
    }

    @Override public UploadServer.DlnaResponse control(String service, String soapAction, String body) {
        String key = serviceKey(service);
        String action = actionName(soapAction, key);
        if (key == null || action == null || !knownAction(key, action)) return fault(key, action, 401, "Invalid Action");
        try {
            if (body == null || body.getBytes(StandardCharsets.UTF_8).length > MAX_SOAP_BYTES
                    || containsDoctype(body)) {
                return fault(key, action, 402, "Invalid Args");
            }
            Document document = parseXml(body);
            if (document == null) return fault(key, action, 402, "Invalid Args");
            Element envelope = document.getDocumentElement();
            if (envelope == null || !SOAP_ENV.equals(envelope.getNamespaceURI())
                    || !"Envelope".equals(envelope.getLocalName())) return fault(key, action, 402, "Invalid Args");
            Element soapBody = null;
            NodeList envelopeChildren = envelope.getChildNodes();
            for (int i = 0; i < envelopeChildren.getLength(); i++) {
                Node node = envelopeChildren.item(i);
                if (!(node instanceof Element)) continue;
                Element element = (Element) node;
                if ("Header".equals(element.getLocalName()) && SOAP_ENV.equals(element.getNamespaceURI())) continue;
                if (soapBody == null && "Body".equals(element.getLocalName()) && SOAP_ENV.equals(element.getNamespaceURI())) soapBody = element;
                else return fault(key, action, 402, "Invalid Args");
            }
            if (soapBody == null) return fault(key, action, 402, "Invalid Args");
            Element operation = null;
            NodeList bodyChildren = soapBody.getChildNodes();
            for (int i = 0; i < bodyChildren.getLength(); i++) {
                Node node = bodyChildren.item(i);
                if (!(node instanceof Element)) continue;
                if (operation != null) return fault(key, action, 402, "Invalid Args");
                operation = (Element) node;
            }
            if (operation == null || !action.equals(operation.getLocalName())
                    || !serviceUrn(key).equals(operation.getNamespaceURI())) {
                return fault(key, action, 401, "Invalid Action");
            }
            Map<String, String> arguments = arguments(operation, expectedArgs(key, action));
            validateArguments(key, action, arguments);
            return dispatch(key, action, arguments);
        } catch (FaultException e) {
            return fault(key, action, e.code, e.description);
        } catch (Exception ignored) {
            return fault(key, action, 501, "Action Failed");
        }
    }

    private UploadServer.DlnaResponse dispatch(String service, String action, Map<String, String> args) throws FaultException {
        if (service.equals("ConnectionManager")) return connectionManager(service, action, args);
        synchronized (mediaLock) {
            if (!running) throw new FaultException(701, "Transition not available");
            if (service.equals("AVTransport")) return avTransport(service, action, args);
            return renderingControl(service, action, args);
        }
    }

    private UploadServer.DlnaResponse connectionManager(String service, String action, Map<String, String> args) {
        Map<String, String> result = new LinkedHashMap<>();
        if (action.equals("GetProtocolInfo")) {
            result.put("Source", "");
            result.put("Sink", SINK);
        } else if (action.equals("GetCurrentConnectionIDs")) {
            result.put("ConnectionIDs", "0");
        } else if (action.equals("GetCurrentConnectionInfo")) {
            result.put("RcsID", "0");
            result.put("AVTransportID", "0");
            result.put("ProtocolInfo", SINK);
            result.put("PeerConnectionManager", "");
            result.put("PeerConnectionID", "-1");
            result.put("Direction", "Output");
            result.put("Status", "OK");
        }
        return success(service, action, result);
    }

    private UploadServer.DlnaResponse avTransport(String service, String action, Map<String, String> args) throws FaultException {
        Map<String, String> result = new LinkedHashMap<>();
        if (action.equals("SetAVTransportURI")) {
            String uri = args.get("CurrentURI");
            if (uri == null || uri.isEmpty()) {
                // An empty URI clears the transport; several controllers do this before sending
                // the real item and expect success rather than a fault.
                DlnaPlayback.stop();
                media = null;
                rendererError = "";
                notifySubscribers(service);
                return success(service, action, result);
            }
            if (!validMediaUrl(uri)) throw new FaultException(402, "Invalid Args");
            MetadataInfo metadataInfo = parseMetadata(args.get("CurrentURIMetaData"));
            String title = metadataInfo.title;
            if (title.isEmpty()) title = titleFromUrl(uri);
            DlnaPlayback.stop();
            media = new MediaSpec(uri, title, args.get("CurrentURIMetaData"), metadataInfo.mime);
            boolean audio = metadataInfo.mime.startsWith("audio/")
                    || uri.matches("(?i).*\\.(mp3|m4a|aac|wma|flac|ogg)(\\?.*)?");
            boolean video = metadataInfo.mime.startsWith("video/")
                    || uri.matches("(?i).*\\.(mp4|m4v|mkv|webm|mpg|mpeg|avi|mov|ts|m2ts)(\\?.*)?");
            media.audio = audio && !video;
            // video here means "played by MediaPlayer", which also covers audio-only items.
            media.video = video || audio;
            rendererError = "";
            notifySubscribers(service);
        } else if (action.equals("GetMediaInfo")) {
            result.put("CurrentURIMetaData", media == null ? "" : media.metadata);
            result.put("CurrentDuration", duration(DlnaPlayback.duration()));
            result.put("MediaDuration", duration(DlnaPlayback.duration()));
            result.put("NrTracks", "0");
            result.put("MediaType", media == null ? "NOT_IMPLEMENTED"
                    : media.audio ? "AUDIO" : media.video ? "VIDEO" : "IMAGE");
            result.put("RecordMedium", "NOT_IMPLEMENTED");
            result.put("WriteStatus", "NOT_IMPLEMENTED");
        } else if (action.equals("GetTransportInfo")) {
            result.put("CurrentTransportState", DlnaPlayback.transportState());
            result.put("CurrentTransportStatus", "OK");
            result.put("CurrentSpeed", "1");
        } else if (action.equals("GetPositionInfo")) {
            result.put("Track", DlnaPlayback.hasMedia() ? "1" : "0");
            result.put("TrackDuration", duration(DlnaPlayback.duration()));
            result.put("TrackMetaData", media == null ? "" : media.metadata);
            result.put("TrackURI", DlnaPlayback.currentUri().isEmpty() && media != null ? media.uri : DlnaPlayback.currentUri());
            result.put("RelTime", duration(DlnaPlayback.position()));
            result.put("AbsTime", duration(DlnaPlayback.position()));
            result.put("RelCount", Integer.toString((int) Math.min(Integer.MAX_VALUE, DlnaPlayback.position() / 1000)));
            result.put("AbsCount", Integer.toString((int) Math.min(Integer.MAX_VALUE, DlnaPlayback.position() / 1000)));
        } else if (action.equals("GetTransportSettings")) {
            result.put("PlayMode", "NORMAL");
            result.put("RecQualityMode", "NOT_IMPLEMENTED");
        } else if (action.equals("GetCurrentTransportActions")) {
            result.put("Actions", transportActions());
        } else if (action.equals("Play")) {
            if (media == null) throw new FaultException(701, "No contents");
            String state = DlnaPlayback.transportState();
            if (DlnaPlayback.PLAYING.equals(state) && media.uri.equals(DlnaPlayback.currentUri())) return success(service, action, result);
            if (DlnaPlayback.PAUSED_PLAYBACK.equals(state) && media.uri.equals(DlnaPlayback.currentUri())) {
                DlnaPlayback.resume();
            } else {
                if (media.video) {
                    // Start streaming at once. The old code first probed the source with a Range
                    // request and, when that failed, downloaded the whole file before answering
                    // the SOAP call; that is why casting from Xunlei took minutes.
                    Downloaded cached = cachedMedia(media);
                    if (cached != null) {
                        media.file = cached.file;
                        DlnaPlayback.play(cached.file, true, media.title, media.uri);
                    } else {
                        DlnaPlayback.playUrl(media.uri, true, media.title, media.uri);
                        watchStream(media);
                    }
                } else {
                    Downloaded downloaded;
                    try { downloaded = ensureMedia(media); }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new FaultException(703, "Read error");
                    } catch (IOException | RuntimeException e) {
                        if ("unsupported media".equals(e.getMessage())) throw new FaultException(704, "Format not supported");
                        throw new FaultException(703, "Read error");
                    }
                    media.file = downloaded.file;
                    media.video = downloaded.video;
                    DlnaPlayback.play(downloaded.file, downloaded.video, media.title, media.uri);
                }
            }
            rendererError = "";
            if (!DlnaPlayback.isActive() && !launchPlayer()) {
                DlnaPlayback.pause();
                rendererError = entryNotification() ? "播放页等待进入" : "无法打开播放页，请打开脱岗TV 后重试";
            }
            notifySubscribers(service);
        } else if (action.equals("Pause")) {
            if (!DlnaPlayback.hasMedia()) throw new FaultException(701, "No contents");
            DlnaPlayback.pause();
            notifySubscribers(service);
        } else if (action.equals("Stop")) {
            DlnaPlayback.stop();
            media = null;
            rendererError = "";
            notifySubscribers(service);
        } else if (action.equals("Seek")) {
            if (!DlnaPlayback.hasMedia()) throw new FaultException(701, "No contents");
            if (!"REL_TIME".equals(args.get("Unit"))) throw new FaultException(710, "Seek mode not supported");
            long target = parseTime(args.get("Target"));
            long total = DlnaPlayback.duration();
            if (total > 0 && target > total || total == 0 && target > 0) throw new FaultException(711, "Illegal seek target");
            DlnaPlayback.seek(target);
            notifySubscribers(service);
        }
        return success(service, action, result);
    }

    private UploadServer.DlnaResponse renderingControl(String service, String action, Map<String, String> args) {
        Map<String, String> result = new LinkedHashMap<>();
        if (action.equals("GetVolume")) {
            result.put("CurrentVolume", Integer.toString(DlnaPlayback.volume()));
        } else if (action.equals("SetVolume")) {
            DlnaPlayback.setVolume(Integer.parseInt(args.get("DesiredVolume")));
        } else if (action.equals("GetMute")) {
            result.put("CurrentMute", DlnaPlayback.muted() ? "1" : "0");
        } else if (action.equals("SetMute")) {
            DlnaPlayback.setMute(Boolean.parseBoolean(args.get("DesiredMute")));
        }
        notifySubscribers(service);
        return success(service, action, result);
    }

    JSONObject state() {
        JSONObject out = new JSONObject();
        synchronized (mediaLock) {
            try {
                out.put("enabled", LanPreferences.dlna(context));
                out.put("running", running);
                out.put("deviceName", deviceName);
                out.put("transportState", DlnaPlayback.transportState());
                String title = DlnaPlayback.currentTitle();
                String uri = DlnaPlayback.currentUri();
                if (title.isEmpty() && media != null) title = media.title;
                if (uri.isEmpty() && media != null) uri = media.uri;
                out.put("currentTitle", title);
                out.put("currentUri", uri);
                out.put("positionMs", DlnaPlayback.position());
                out.put("durationMs", DlnaPlayback.duration());
                out.put("volume", DlnaPlayback.volume());
                out.put("muted", DlnaPlayback.muted());
                out.put("error", rendererError.isEmpty() ? DlnaPlayback.error() : rendererError);
            } catch (Exception ignored) {}
        }
        return out;
    }

    @Override public String subscribe(String service, String callback, String timeout) {
        String key = serviceKey(service);
        String url = normalizeCallback(callback);
        if (key == null || url == null || !running) return null;
        long seconds = timeoutSeconds(timeout);
        if (seconds <= 0) return null;
        String sid = "uuid:" + UUID.randomUUID();
        Subscription subscription = new Subscription(key, url, sid, seconds);
        synchronized (subscriptionLock) {
            purgeSubscriptionsLocked(System.currentTimeMillis());
            if (subscriptions.size() >= MAX_SUBSCRIPTIONS) return null;
            subscriptions.put(sid, subscription);
        }
        if (!key.equals("ConnectionManager")) queueSubscriptionEvent(subscription, 0);
        return sid;
    }

    @Override public void unsubscribe(String sid) {
        if (sid == null) return;
        synchronized (subscriptionLock) { subscriptions.remove(sid); }
    }

    /** A controller must never be left with TRANSITIONING forever when the source is unreachable. */
    private void watchStream(final MediaSpec spec) {
        Thread watcher = new Thread(() -> {
            try { Thread.sleep(20000); }
            catch (InterruptedException e) { return; }
            synchronized (mediaLock) { if (media != spec || !running) return; }
            if (DlnaPlayback.TRANSITIONING.equals(DlnaPlayback.transportState())) {
                UploadServer.traceDlna("STREAM TIMEOUT " + spec.uri);
                DlnaPlayback.playerError("媒体源连接超时");
            }
        }, "DLNA 播放守护");
        watcher.setDaemon(true);
        watcher.start();
    }

    private boolean launchPlayer() {
        try {
            Intent intent = new Intent(context, RendererPlayerActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            context.startActivity(intent);
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private boolean entryNotification() {
        try {
            NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager == null) return false;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel channel = new NotificationChannel("dlna_renderer", "DLNA 播放",
                        NotificationManager.IMPORTANCE_DEFAULT);
                channel.setDescription("进入 DLNA 全屏播放页");
                manager.createNotificationChannel(channel);
            }
            Intent intent = new Intent(context, RendererPlayerActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pending = PendingIntent.getActivity(context, 0, intent, flags);
            Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(context, "dlna_renderer") : new Notification.Builder(context);
            builder.setSmallIcon(R.drawable.app_icon)
                    .setContentTitle("DLNA 媒体已就绪")
                    .setContentText("点击进入全屏播放")
                    .setContentIntent(pending)
                    .setAutoCancel(true)
                    .setCategory(Notification.CATEGORY_RECOMMENDATION);
            manager.notify(NOTIFICATION_ID, builder.build());
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private File cacheDir() {
        File directory = new File(context.getCacheDir(), "dlna");
        if (!directory.isDirectory() && !directory.mkdirs()) return context.getCacheDir();
        return directory;
    }

    /** Extensions a previously downloaded media file may have. Used only for cache probes. */
    private static final String[] MEDIA_EXTENSIONS = {
            "jpg", "jpeg", "png", "gif", "bmp", "webp",
            "mp4", "m4v", "mkv", "webm", "mpg", "mpeg", "avi", "mov", "ts", "m2ts",
            "mp3", "m4a", "aac", "wma", "flac", "ogg"
    };

    private Downloaded cachedMedia(MediaSpec spec) {
        File directory = cacheDir();
        String hash = sha256(spec.uri);
        for (String extension : MEDIA_EXTENSIONS) {
            File candidate = new File(directory, "dlna-" + hash + "." + extension);
            String mime = cachedMime(candidate, spec.metadataMime);
            if (mime != null) return new Downloaded(candidate, avMime(mime), mime, candidate.length());
        }
        return null;
    }

    private Downloaded ensureMedia(MediaSpec spec) throws IOException, InterruptedException {
        File directory = cacheDir();
        Downloaded cached = cachedMedia(spec);
        if (cached != null) return cached;
        ExecutorService executor;
        synchronized (lifecycleLock) { executor = downloader; }
        if (executor == null) throw new IOException("stopped");
        File part = File.createTempFile("dlna-", ".part", directory);
        Future<Downloaded> future = executor.submit(() -> downloadTo(spec, part));
        try {
            Downloaded downloaded = future.get();
            return downloaded;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException) throw (IOException) cause;
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw new IOException("download failed");
        } finally {
            if (!future.isDone()) future.cancel(true);
            if (part.exists()) part.delete();
        }
    }

    private String validatedStreamUrl(String source) throws IOException {
        URL current = checkedUrl(source);
        for (int redirects = 0; redirects <= MAX_REDIRECTS; redirects++) {
            MediaConnection connection = null;
            boolean rangeRejected = false;
            try {
                connection = openMediaConnection(current, "video/*,*/*;q=0.1", "bytes=0-0");
                int status = connection.getResponseCode();
                if (redirectStatus(status)) {
                    current = redirectTarget(current, connection);
                    continue;
                }
                if (status >= 200 && status < 300) return current.toString();
                rangeRejected = status == 400 || status == 405 || status == 416 || status == 501;
                if (!rangeRejected) throw new IOException("http " + status);
            } finally {
                if (connection != null) connection.close();
            }
            if (!rangeRejected) throw new IOException("range probe failed");
            try (MediaConnection fallback = openMediaConnection(current, "video/*,*/*;q=0.1", null)) {
                int status = fallback.getResponseCode();
                if (redirectStatus(status)) {
                    current = redirectTarget(current, fallback);
                    continue;
                }
                if (status >= 200 && status < 300) return current.toString();
                throw new IOException("http " + status);
            }
        }
        throw new IOException("too many redirects");
    }

    static boolean redirectStatus(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    static URL redirectTarget(URL current, MediaConnection connection) throws IOException {
        String location = connection.getHeaderField("Location");
        if (location == null || location.length() > MAX_URL_LENGTH || controlCharacter(location)) {
            throw new IOException("bad redirect");
        }
        return checkedUrl(new URL(current, location).toString());
    }

    private Downloaded downloadTo(MediaSpec spec, File part) throws IOException {
        URL current = checkedUrl(spec.uri);
        String contentType = null;
        for (int redirects = 0; redirects <= MAX_REDIRECTS; redirects++) {
            if (!running || Thread.currentThread().isInterrupted()) throw new IOException("stopped");
            MediaConnection connection = null;
            try {
                connection = openMediaConnection(current,
                        "image/jpeg,image/png,image/gif,image/bmp,video/*,audio/*,*/*;q=0.1");
                int status = connection.getResponseCode();
                if (redirectStatus(status)) {
                    current = redirectTarget(current, connection);
                    continue;
                }
                if (status < 200 || status >= 300) throw new IOException("http " + status);
                long declaredLength = -1;
                String lengthHeader = connection.getHeaderField("Content-Length");
                if (lengthHeader != null) {
                    if (!lengthHeader.matches("[0-9]+")) throw new IOException("bad length");
                    try { declaredLength = Long.parseLong(lengthHeader); }
                    catch (NumberFormatException e) { throw new IOException("bad length"); }
                    if (declaredLength > MediaLibrary.LIMIT) throw new IOException("too large");
                }
                String encoding = connection.getHeaderField("Content-Encoding");
                if (encoding != null && !"identity".equalsIgnoreCase(encoding.trim())) throw new IOException("encoded");
                contentType = baseMime(connection.getContentType());
                if (!genericMime(contentType) && !supportedMime(contentType)) throw new IOException("unsupported media");
                if (declaredLength > 0 && part.getParentFile().getUsableSpace() < declaredLength + MediaLibrary.HEADROOM) {
                    throw new IOException("quota");
                }
                String mime;
                long total;
                try (InputStream input = new BufferedInputStream(connection.getInputStream(), 16384);
                     FileOutputStream output = new FileOutputStream(part)) {
                    byte[] buffer = new byte[16384];
                    byte[] firstBytes = new byte[16];
                    int first = 0;
                    long count = 0;
                    int read;
                    while ((read = input.read(buffer)) != -1) {
                        if (!running || Thread.currentThread().isInterrupted()) throw new IOException("stopped");
                        if (read == 0) continue;
                        if (first < 16) {
                            int copy = Math.min(read, 16 - first);
                            System.arraycopy(buffer, 0, firstBytes, first, copy);
                            first += copy;
                        }
                        count += read;
                        if (count > MediaLibrary.LIMIT) throw new IOException("too large");
                        output.write(buffer, 0, read);
                    }
                    total = count;
                    output.flush();
                    output.getFD().sync();
                    mime = detectMime(firstBytes, first, contentType, spec.metadataMime, current.getPath());
                    if (mime == null) throw new IOException("unsupported media");
                    if (declaredLength >= 0 && total != declaredLength) throw new IOException("short response");
                }
                String extension = fileExtension(mime);
                File target = new File(part.getParentFile(), "dlna-" + sha256(spec.uri) + "." + extension);
                if (target.exists() && !target.delete()) throw new IOException("replace failed");
                if (Build.VERSION.SDK_INT >= 26) {
                    try {
                        Files.move(part.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
                    } catch (AtomicMoveNotSupportedException e) {
                        throw new IOException("atomic move unavailable");
                    }
                } else if (!part.renameTo(target)) {
                    throw new IOException("rename failed");
                }
                return new Downloaded(target, avMime(mime), mime, total);
            } finally {
                if (connection != null) connection.close();
            }
        }
        throw new IOException("too many redirects");
    }

    private static MediaConnection openMediaConnection(URL url, String accept) throws IOException {
        return openMediaConnection(url, accept, null);
    }

    static MediaConnection openMediaConnection(URL url, String accept, String range) throws IOException {
        // HttpURLConnection enforces the app-wide cleartext ban; this path only accepts checkedUrl's private literals.
        if ("http".equalsIgnoreCase(url.getProtocol())) return PrivateHttp.open(url, accept, range);
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(60000);
        connection.setRequestMethod("GET");
        connection.setRequestProperty("Accept", accept);
        connection.setRequestProperty("Accept-Encoding", "identity");
        if (range != null) connection.setRequestProperty("Range", range);
        return new MediaConnection() {
            @Override public int getResponseCode() throws IOException { return connection.getResponseCode(); }
            @Override public String getHeaderField(String name) { return connection.getHeaderField(name); }
            @Override public String getContentType() { return connection.getContentType(); }
            @Override public InputStream getInputStream() throws IOException { return connection.getInputStream(); }
            @Override public void close() { connection.disconnect(); }
        };
    }

    private static String cachedMime(File file, String metadataMime) {
        try {
            long length = file.length();
            if (!file.isFile() || length <= 0 || length > MediaLibrary.LIMIT) return null;
            byte[] bytes = new byte[16];
            int count;
            try (InputStream input = new FileInputStream(file)) { count = input.read(bytes); }
            return detectMime(bytes, Math.max(0, count), "", metadataMime, file.getPath());
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private static String detectMime(byte[] bytes, int count, String contentType, String metadataMime, String path) {
        String sniff = null;
        if (count >= 3 && (bytes[0] & 255) == 0xff && (bytes[1] & 255) == 0xd8 && (bytes[2] & 255) == 0xff) sniff = "image/jpeg";
        else if (count >= 8 && (bytes[0] & 255) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G'
                && bytes[4] == 0x0d && bytes[5] == 0x0a && bytes[6] == 0x1a && bytes[7] == 0x0a) sniff = "image/png";
        else if (count >= 6 && bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == '8'
                && (bytes[4] == '7' || bytes[4] == '9') && bytes[5] == 'a') sniff = "image/gif";
        else if (count >= 12 && bytes[4] == 'f' && bytes[5] == 't' && bytes[6] == 'y' && bytes[7] == 'p') sniff = "video/mp4";
        else if (count >= 2 && bytes[0] == 'B' && bytes[1] == 'M') sniff = "image/bmp";
        else if (count >= 12 && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'A' && bytes[9] == 'V' && bytes[10] == 'I' && bytes[11] == ' ') sniff = "video/x-msvideo";
        else if (count >= 3 && bytes[0] == 'I' && bytes[1] == 'D' && bytes[2] == '3') sniff = "audio/mpeg";
        String declared = baseMime(contentType), metadata = baseMime(metadataMime);
        if (!genericMime(declared) && !supportedMime(declared)) return null;
        if (sniff != null && !genericMime(declared) && !sniff.equals(declared)) return null;
        if (sniff != null) return sniff;
        if (supportedMime(declared)) return declared;
        if (supportedMime(metadata)) return metadata;
        String pathLower = path == null ? "" : path.toLowerCase(Locale.US);
        if (pathLower.endsWith(".jpg") || pathLower.endsWith(".jpeg")) return "image/jpeg";
        if (pathLower.endsWith(".png")) return "image/png";
        if (pathLower.endsWith(".gif")) return "image/gif";
        if (pathLower.endsWith(".bmp")) return "image/bmp";
        if (pathLower.endsWith(".mp4") || pathLower.endsWith(".m4v")) return "video/mp4";
        if (pathLower.endsWith(".mkv")) return "video/x-matroska";
        if (pathLower.endsWith(".webm")) return "video/webm";
        if (pathLower.endsWith(".mpg") || pathLower.endsWith(".mpeg")) return "video/mpeg";
        if (pathLower.endsWith(".avi")) return "video/x-msvideo";
        if (pathLower.endsWith(".mov")) return "video/quicktime";
        if (pathLower.endsWith(".mp3")) return "audio/mpeg";
        if (pathLower.endsWith(".m4a")) return "audio/mp4";
        if (pathLower.endsWith(".aac")) return "audio/aac";
        if (pathLower.endsWith(".wma")) return "audio/x-ms-wma";
        return null;
    }

    private void deleteParts() {
        File[] files = cacheDir().listFiles();
        if (files == null) return;
        for (File file : files) if (file.isFile() && file.getName().endsWith(".part")) file.delete();
    }

    private void notifySubscribers(String service) {
        synchronized (subscriptionLock) {
            purgeSubscriptionsLocked(System.currentTimeMillis());
            for (Subscription subscription : subscriptions.values()) {
                if (subscription.service.equals(service)) queueSubscriptionEvent(subscription,
                        (int) (eventSequence.incrementAndGet() & 0x7fffffff));
            }
        }
    }

    private final java.util.concurrent.atomic.AtomicInteger eventSequence =
            new java.util.concurrent.atomic.AtomicInteger();

    private void queueSubscriptionEvent(Subscription subscription, int sequence) {
        ExecutorService executor;
        synchronized (lifecycleLock) { executor = events; }
        if (executor == null || executor.isShutdown()) return;
        try { executor.execute(() -> postEvent(subscription, sequence)); }
        catch (RuntimeException ignored) {}
    }

    private void postEvent(Subscription subscription, int sequence) {
        synchronized (subscriptionLock) {
            if (!running || !subscription.equals(subscriptions.get(subscription.sid))) return;
        }
        try {
            URL url = checkedUrl(subscription.callback);
            if (!"http".equalsIgnoreCase(url.getProtocol())) return;
            String inner = lastChange(subscription.service);
            String body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                    + "<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\"><e:property><LastChange>"
                    + xml(inner) + "</LastChange></e:property></e:propertyset>";
            Map<String, String> headers = new HashMap<>();
            headers.put("NT", "upnp:event");
            headers.put("NTS", "upnp:propchange");
            headers.put("SID", subscription.sid);
            headers.put("SEQ", Integer.toString(sequence));
            int status = PrivateHttp.post(url, "text/xml; charset=\"utf-8\"", headers,
                    body.getBytes(StandardCharsets.UTF_8));
            if (status < 200 || status >= 300) return;
        } catch (Exception ignored) {
            // Delivery is best effort. A returned SID never claims that an event was delivered.
        }
    }

    private String lastChange(String service) {
        String namespace = service.equals("AVTransport")
                ? "urn:schemas-upnp-org:metadata-1-0/AVT/" : "urn:schemas-upnp-org:metadata-1-0/RCS/";
        StringBuilder event = new StringBuilder("<Event xmlns=\"").append(namespace).append("\"><InstanceID val=\"0\">");
        if (service.equals("AVTransport")) {
            event.append("<TransportState val=\"").append(xml(DlnaPlayback.transportState())).append("\"/>")
                    .append("<TransportStatus val=\"OK\"/><TransportPlaySpeed val=\"1\"/>")
                    .append("<CurrentMediaDuration val=\"").append(duration(DlnaPlayback.duration())).append("\"/>")
                    .append("<CurrentTrackDuration val=\"").append(duration(DlnaPlayback.duration())).append("\"/>")
                    .append("<RelativeTimePosition val=\"").append(duration(DlnaPlayback.position())).append("\"/>");
        } else {
            event.append("<Volume val=\"").append(DlnaPlayback.volume()).append("\"/>")
                    .append("<Mute val=\"").append(DlnaPlayback.muted() ? "1" : "0").append("\"/>");
        }
        return event.append("</InstanceID></Event>").toString();
    }

    private void purgeSubscriptionsLocked(long now) {
        Iterator<Subscription> iterator = subscriptions.values().iterator();
        while (iterator.hasNext()) if (iterator.next().expires <= now) iterator.remove();
    }

    private static long timeoutSeconds(String value) {
        if (value == null || value.length() > 64) return -1;
        String text = value.trim();
        if (!text.regionMatches(true, 0, "Second-", 0, 7)) return -1;
        String number = text.substring(7);
        if ("infinite".equalsIgnoreCase(number)) return Long.MAX_VALUE / 1000 - 1;
        if (!number.matches("[0-9]+")) return -1;
        try { return Math.max(1, Math.min(86400, Long.parseLong(number))); }
        catch (NumberFormatException e) { return -1; }
    }

    private static String normalizeCallback(String value) {
        if (value == null || value.length() > 4096) return null;
        String callback = value.trim();
        if (callback.startsWith("<") && callback.endsWith(">") && callback.length() > 2) {
            callback = callback.substring(1, callback.length() - 1).trim();
        }
        if (callback.indexOf('<') >= 0 || callback.indexOf('>') >= 0 || controlCharacter(callback)) return null;
        try {
            URL url = checkedUrl(callback);
            return "http".equalsIgnoreCase(url.getProtocol()) ? url.toString() : null;
        } catch (Exception ignored) { return null; }
    }

    static URL checkedUrl(String value) throws IOException {
        if (value == null || value.length() > MAX_URL_LENGTH || controlCharacter(value)) throw new IOException("bad url");
        URL url = new URL(value);
        if ((!"http".equalsIgnoreCase(url.getProtocol()) && !"https".equalsIgnoreCase(url.getProtocol()))
                || url.getUserInfo() != null || url.getRef() != null || !allowedLiteral(url.getHost())) {
            throw new IOException("bad url");
        }
        int port = url.getPort();
        if (port == 0 || port > 65535) throw new IOException("bad port");
        return url;
    }

    private static boolean validMediaUrl(String value) {
        try { checkedUrl(value); return true; }
        catch (Exception ignored) { return false; }
    }

    private static boolean allowedLiteral(String host) {
        if (host == null || host.isEmpty()) return false;
        String literal = host;
        if (literal.startsWith("[") && literal.endsWith("]")) literal = literal.substring(1, literal.length() - 1);
        if (literal.indexOf('%') >= 0 || literal.indexOf(':') >= 0) {
            if (!literal.matches("[0-9A-Fa-f:.]+")) return false;
            try {
                java.net.InetAddress address = java.net.InetAddress.getByName(literal);
                if (address.isLoopbackAddress()) return true;
                if (address instanceof java.net.Inet6Address) {
                    byte[] bytes = address.getAddress();
                    return bytes != null && bytes.length == 16 && (bytes[0] & 0xfe) == 0xfc;
                }
            } catch (Exception ignored) {}
            return false;
        }
        if (!literal.matches("[0-9.]+")) return false;
        String[] parts = literal.split("\\.", -1);
        if (parts.length != 4) return false;
        int[] values = new int[4];
        for (int i = 0; i < 4; i++) {
            if (!parts[i].matches("0|[1-9][0-9]{0,2}")) return false;
            values[i] = Integer.parseInt(parts[i]);
            if (values[i] > 255) return false;
        }
        return values[0] == 127 || values[0] == 10 || values[0] == 192 && values[1] == 168
                || values[0] == 172 && values[1] >= 16 && values[1] <= 31;
    }

    private static boolean controlCharacter(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c <= 0x20 || c == 0x7f) return true;
        }
        return false;
    }

    private boolean validDescriptionHost(String host) {
        if (host == null || host.length() > 64 || controlCharacter(host)) return false;
        int colon = host.lastIndexOf(':');
        if (colon <= 0 || colon != host.indexOf(':')) return false;
        String ip = host.substring(0, colon);
        try {
            int port = Integer.parseInt(host.substring(colon + 1));
            return port > 0 && port <= 65535 && ip.matches("[0-9.]+") && allowedLiteral(ip)
                    && !ip.startsWith("127.") && Net.lanIp(ip) && port == httpPort;
        } catch (RuntimeException ignored) { return false; }
    }

    private static MetadataInfo parseMetadata(String value) throws FaultException {
        try { return strictMetadata(value); }
        catch (FaultException e) {
            MetadataInfo lenient = lenientMetadata(value);
            if (lenient != null) return lenient;
            throw e;
        }
    }

    private static MetadataInfo strictMetadata(String value) throws FaultException {
        MetadataInfo result = new MetadataInfo();
        if (value == null || value.trim().isEmpty()) return result;
        String metadata = value.trim();
        if (metadata.length() > MAX_SOAP_BYTES || containsDoctype(metadata)) {
            throw new FaultException(402, "Invalid Args");
        }
        Document document = parseXml(metadata);
        if (document == null) throw new FaultException(402, "Invalid Args");
        Element root = document.getDocumentElement();
        if (root == null || !"DIDL-Lite".equals(root.getLocalName()) || !DIDL_NS.equals(root.getNamespaceURI())) {
            throw new FaultException(402, "Invalid Args");
        }
        findMetadata(root.getChildNodes(), result);
        result.title = cleanTitle(result.title);
        result.mime = baseMime(result.mime);
        if (!genericMime(result.mime) && !supportedMime(result.mime)) throw new FaultException(402, "Invalid Args");
        return result;
    }

    /** Windows and some other control points emit DIDL variations (namespace prefixes, extra
     *  metadata profiles) that the strict parser rejects. Recover the two fields we actually use. */
    private static MetadataInfo lenientMetadata(String value) {
        if (value == null || value.isEmpty() || value.length() > MAX_SOAP_BYTES || containsDoctype(value)) return null;
        MetadataInfo result = new MetadataInfo();
        java.util.regex.Pattern titlePattern = java.util.regex.Pattern.compile(
                "<(?:[A-Za-z0-9]+:)?title\\b[^>]*>(.*?)</(?:[A-Za-z0-9]+:)?title>",
                java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.DOTALL);
        java.util.regex.Matcher title = titlePattern.matcher(value);
        if (title.find()) result.title = cleanTitle(unescapeXml(title.group(1)));
        java.util.regex.Pattern resPattern = java.util.regex.Pattern.compile(
                "<res\\b[^>]*protocolInfo\\s*=\\s*([\"'])(.*?)\\1",
                java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.DOTALL);
        java.util.regex.Matcher res = resPattern.matcher(value);
        if (res.find()) {
            String[] parts = res.group(2).split(":");
            if (parts.length >= 3) result.mime = baseMime(parts[2]);
        }
        if (!genericMime(result.mime) && !supportedMime(result.mime)) result.mime = "";
        return result.title.isEmpty() && result.mime.isEmpty() ? null : result;
    }

    private static String unescapeXml(String value) {
        String text = value.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                .replace("&apos;", "'").replace("&amp;", "&");
        return text;
    }

    private static void findMetadata(NodeList nodes, MetadataInfo result) {
        for (int i = 0; i < nodes.getLength(); i++) {
            Node node = nodes.item(i);
            if (!(node instanceof Element)) continue;
            Element element = (Element) node;
            if (result.title.isEmpty() && "title".equals(element.getLocalName()) && DC_NS.equals(element.getNamespaceURI())) {
                result.title = cleanTitle(element.getTextContent());
            }
            if (result.mime.isEmpty() && "res".equals(element.getLocalName())
                    && (element.getNamespaceURI() == null || DIDL_NS.equals(element.getNamespaceURI()))) {
                String protocol = element.getAttribute("protocolInfo");
                String[] parts = protocol.split(":");
                if (parts.length >= 3) result.mime = parts[2];
            }
            findMetadata(element.getChildNodes(), result);
        }
    }

    private static String cleanTitle(String value) {
        if (value == null) return "";
        StringBuilder title = new StringBuilder();
        for (int i = 0; i < value.length() && title.length() < 256; i++) {
            char c = value.charAt(i);
            if (c >= 0x20 && c != 0x7f) title.append(c);
        }
        return title.toString().trim();
    }

    private static String titleFromUrl(String value) {
        try {
            String path = new URL(value).getPath();
            if (path == null || path.isEmpty() || path.endsWith("/")) return "DLNA media";
            String encoded = path.substring(path.lastIndexOf('/') + 1);
            String title = URLDecoder.decode(encoded.replace("+", "%2B"), "UTF-8");
            title = cleanTitle(title);
            return title.isEmpty() ? "DLNA media" : title;
        } catch (Exception ignored) { return "DLNA media"; }
    }

    private static Map<String, String> arguments(Element operation, String[] expected) throws FaultException {
        Map<String, String> result = new LinkedHashMap<>();
        Set<String> names = new HashSet<>();
        for (String name : expected) names.add(name);
        String operationNamespace = operation.getNamespaceURI();
        NodeList nodes = operation.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            Node node = nodes.item(i);
            if (!(node instanceof Element)) continue;
            Element element = (Element) node;
            String name = element.getLocalName();
            String namespace = element.getNamespaceURI();
            // Some controllers (Windows among them) prefix the arguments with the service
            // namespace. Accept that as long as it is the operation's own namespace.
            boolean wrongNamespace = namespace != null && !namespace.equals(operationNamespace);
            if (wrongNamespace || name == null || !names.contains(name) || result.containsKey(name)
                    || element.getElementsByTagName("*").getLength() > 0) throw new FaultException(402, "Invalid Args");
            String value = element.getTextContent().trim();
            int maximum = name.equals("CurrentURI") ? MAX_URL_LENGTH
                    : name.equals("CurrentURIMetaData") ? MAX_SOAP_BYTES : name.equals("Target") ? 64 : 512;
            if (value.length() > maximum) throw new FaultException(402, "Invalid Args");
            result.put(name, value);
        }
        if (result.size() != expected.length) throw new FaultException(402, "Invalid Args");
        return result;
    }

    private static String[] expectedArgs(String service, String action) {
        if (service.equals("ConnectionManager")) {
            if (action.equals("GetCurrentConnectionInfo")) return new String[]{"ConnectionID"};
            return new String[0];
        }
        if (action.equals("SetAVTransportURI")) return new String[]{"InstanceID", "CurrentURI", "CurrentURIMetaData"};
        if (action.equals("Play")) return new String[]{"InstanceID", "Speed"};
        if (action.equals("Seek")) return new String[]{"InstanceID", "Unit", "Target"};
        if (action.equals("SetVolume")) return new String[]{"InstanceID", "Channel", "DesiredVolume"};
        if (action.equals("SetMute")) return new String[]{"InstanceID", "Channel", "DesiredMute"};
        if (action.equals("GetVolume") || action.equals("GetMute")) return new String[]{"InstanceID", "Channel"};
        if (service.equals("AVTransport")) return new String[]{"InstanceID"};
        return new String[0];
    }

    private static boolean validateArguments(String service, String action, Map<String, String> args) throws FaultException {
        if (args.containsKey("InstanceID") && !"0".equals(args.get("InstanceID"))) throw new FaultException(402, "Invalid Args");
        if (service.equals("ConnectionManager")) {
            if (!args.isEmpty() && !"0".equals(args.get("ConnectionID"))) throw new FaultException(702, "No contents");
            return true;
        }
        if (action.equals("Play") && !"1".equals(args.get("Speed"))) throw new FaultException(713, "Play speed not supported");
        if (args.containsKey("Channel") && !"Master".equals(args.get("Channel"))) throw new FaultException(402, "Invalid Args");
        if (args.containsKey("DesiredVolume")) {
            String value = args.get("DesiredVolume");
            if (!value.matches("[0-9]+")) throw new FaultException(402, "Invalid Args");
            try { if (Integer.parseInt(value) > 100) throw new FaultException(402, "Invalid Args"); }
            catch (NumberFormatException e) { throw new FaultException(402, "Invalid Args"); }
        }
        if (args.containsKey("DesiredMute")) {
            String value = args.get("DesiredMute");
            if (!value.equals("0") && !value.equals("1") && !"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
                throw new FaultException(402, "Invalid Args");
            }
        }
        return true;
    }

    private static long parseTime(String value) throws FaultException {
        if (value == null || !value.matches("[0-9]+:[0-5][0-9]:[0-5][0-9](\\.[0-9]{1,3})?")) {
            throw new FaultException(402, "Invalid Args");
        }
        String[] parts = value.split(":");
        try {
            long hours = Long.parseLong(parts[0]);
            if (hours > 999999) throw new FaultException(402, "Invalid Args");
            int minutes = Integer.parseInt(parts[1]);
            int dot = parts[2].indexOf('.');
            int seconds = Integer.parseInt(dot < 0 ? parts[2] : parts[2].substring(0, dot));
            double fraction = dot < 0 ? 0 : Double.parseDouble("0." + parts[2].substring(dot + 1));
            long total = (hours * 3600 + minutes * 60 + seconds) * 1000 + Math.round(fraction * 1000);
            return Math.max(0, Math.min(Long.MAX_VALUE, total));
        } catch (NumberFormatException e) { throw new FaultException(402, "Invalid Args"); }
    }

    private static String duration(long value) {
        long millis = Math.max(0, value), seconds = millis / 1000;
        return (seconds / 3600) + ":" + String.format(Locale.US, "%02d", (seconds / 60) % 60)
                + ":" + String.format(Locale.US, "%02d", seconds % 60);
    }

    private static String transportActions() {
        String state = DlnaPlayback.transportState();
        if (DlnaPlayback.TRANSITIONING.equals(state)) return "Stop";
        if (DlnaPlayback.PLAYING.equals(state)) return "Pause, Stop, Seek";
        if (DlnaPlayback.PAUSED_PLAYBACK.equals(state)) return "Play, Pause, Stop, Seek";
        return DlnaPlayback.hasMedia() ? "Play, Stop" : "Play";
    }

    private static boolean knownAction(String service, String action) {
        if (service.equals("ConnectionManager")) {
            return action.equals("GetProtocolInfo") || action.equals("GetCurrentConnectionIDs") || action.equals("GetCurrentConnectionInfo");
        }
        if (service.equals("RenderingControl")) {
            return action.equals("GetVolume") || action.equals("SetVolume") || action.equals("GetMute") || action.equals("SetMute");
        }
        return action.equals("SetAVTransportURI") || action.equals("GetMediaInfo") || action.equals("GetTransportInfo")
                || action.equals("GetPositionInfo") || action.equals("GetTransportSettings")
                || action.equals("GetCurrentTransportActions") || action.equals("Play") || action.equals("Pause")
                || action.equals("Stop") || action.equals("Seek");
    }

    private static String serviceKey(String service) {
        if (service == null) return null;
        for (String key : new String[]{"ConnectionManager", "AVTransport", "RenderingControl"}) {
            if (key.equalsIgnoreCase(service) || serviceUrn(key).equals(service)) return key;
        }
        return null;
    }

    private static String serviceUrn(String key) {
        return "urn:schemas-upnp-org:service:" + key + ":1";
    }

    private static String actionName(String value, String service) {
        if (service == null || value == null) return null;
        value = value.trim();
        if (value.length() >= 2 && value.charAt(0) == '"' && value.charAt(value.length() - 1) == '"')
            value = value.substring(1, value.length() - 1);
        if (value.length() > 160) return null;
        int mark = value.indexOf('#');
        if (mark <= 0 || mark != value.lastIndexOf('#')) return null;
        if (!serviceUrn(service).equals(value.substring(0, mark))) return null;
        String action = value.substring(mark + 1);
        return action.matches("[A-Za-z][A-Za-z0-9]*") ? action : null;
    }

    private static boolean containsDoctype(String value) {
        for (int i = 0; i + 9 <= value.length(); i++) {
            if (value.regionMatches(true, i, "<!DOCTYPE", 0, 9)) return true;
        }
        return false;
    }

    private static Document parseXml(String value) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            feature(factory, "http://apache.org/xml/features/disallow-doctype-decl", true);
            feature(factory, "http://xml.org/sax/features/external-general-entities", false);
            feature(factory, "http://xml.org/sax/features/external-parameter-entities", false);
            feature(factory, "http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            feature(factory, "http://apache.org/xml/features/xinclude", false);
            feature(factory, javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setExpandEntityReferences(false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            builder.setEntityResolver((publicId, systemId) -> new InputSource(new StringReader("")));
            return builder.parse(new InputSource(new StringReader(value)));
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void feature(DocumentBuilderFactory factory, String name, boolean value) {
        try { factory.setFeature(name, value); }
        catch (Exception ignored) {}
    }

    private UploadServer.DlnaResponse success(String service, String action, Map<String, String> arguments) {
        StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><s:Envelope xmlns:s=\"")
                .append(SOAP_ENV).append("\" s:encodingStyle=\"").append(SOAP_ENC).append("\"><s:Body><u:")
                .append(action).append("Response xmlns:u=\"").append(serviceUrn(service)).append("\">");
        for (Map.Entry<String, String> entry : arguments.entrySet()) {
            xml.append('<').append(entry.getKey()).append('>').append(xml(entry.getValue())).append("</")
                    .append(entry.getKey()).append('>');
        }
        xml.append("</u:").append(action).append("Response></s:Body></s:Envelope>");
        UploadServer.DlnaResponse response = new UploadServer.DlnaResponse();
        response.type = "text/xml; charset=\"utf-8\"";
        response.body = xml.toString();
        return response;
    }

    private static UploadServer.DlnaResponse fault(String service, String action, int code, String description) {
        String urn = service == null ? "urn:schemas-upnp-org:service:AVTransport:1" : serviceUrn(service);
        String name = action == null ? "Unknown" : action;
        String body = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><s:Envelope xmlns:s=\"" + SOAP_ENV
                + "\" s:encodingStyle=\"" + SOAP_ENC + "\"><s:Body><s:Fault><faultcode>s:Client</faultcode>"
                + "<faultstring>UPnPError</faultstring><detail><UPnPError xmlns=\"" + CONTROL_NS
                + "\"><errorCode>" + code + "</errorCode><errorDescription>" + xml(description)
                + "</errorDescription></UPnPError></detail></s:Fault></s:Body></s:Envelope>";
        UploadServer.DlnaResponse response = new UploadServer.DlnaResponse();
        response.code = 500;
        response.type = "text/xml; charset=\"utf-8\"";
        response.body = body;
        return response;
    }

    private static String xml(String value) {
        if (value == null) return "";
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '&': out.append("&amp;"); break;
                case '<': out.append("&lt;"); break;
                case '>': out.append("&gt;"); break;
                case '"': out.append("&quot;"); break;
                case '\'': out.append("&apos;"); break;
                default:
                    if (c >= 0x20 || c == '\n' || c == '\r' || c == '\t') out.append(c);
            }
        }
        return out.toString();
    }

    private static String stableUdn(Context context) {
        synchronized (SettingSchema.LOCK) {
            android.content.SharedPreferences preferences = LanPreferences.prefs(context);
            String value = preferences.getString("dlna_udn", "");
            if (value.matches("uuid:[0-9a-fA-F-]{36}")) return value.toLowerCase(Locale.US);
            value = "uuid:" + UUID.randomUUID();
            SettingSchema.edit(preferences).putString("dlna_udn", value).commit();
            return value;
        }
    }

    private static String deviceName(Context context) {
        String name = "Android TV";
        try {
            PackageManager manager = context.getPackageManager();
            ApplicationInfo info = manager.getApplicationInfo(context.getPackageName(), 0);
            CharSequence label = manager.getApplicationLabel(info);
            if (label != null && label.length() > 0) name = label.toString();
        } catch (Exception ignored) {}
        String model = Build.MODEL == null ? "" : Build.MODEL.trim();
        if (!model.isEmpty()) name += " · " + model;
        return cleanTitle(name);
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(64);
            for (byte b : digest) out.append(String.format(Locale.US, "%02x", b & 255));
            return out.toString();
        } catch (Exception ignored) {
            return UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
        }
    }

    private static String baseMime(String value) {
        if (value == null) return "";
        String mime = value.split(";", 2)[0].trim().toLowerCase(Locale.US);
        return mime.equals("image/jpg") ? "image/jpeg" : mime;
    }

    private static boolean genericMime(String value) {
        return value.isEmpty() || value.equals("application/octet-stream") || value.equals("binary/octet-stream")
                || value.endsWith("/*");
    }

    private static boolean supportedMime(String value) {
        if (value.equals("image/jpeg") || value.equals("image/png") || value.equals("image/gif")
                || value.equals("image/bmp") || value.equals("image/webp")) return true;
        if (value.equals("video/mp4") || value.equals("video/x-matroska") || value.equals("video/webm")
                || value.equals("video/mpeg") || value.equals("video/x-msvideo")
                || value.equals("video/quicktime")) return true;
        return value.equals("audio/mpeg") || value.equals("audio/mp4") || value.equals("audio/aac")
                || value.equals("audio/x-ms-wma") || value.equals("audio/flac") || value.equals("audio/ogg");
    }

    /** True when MediaPlayer (not the image viewer) should handle the item. */
    private static boolean avMime(String value) {
        return value != null && (value.startsWith("video/") || value.startsWith("audio/"));
    }

    private static String fileExtension(String mime) {
        if (mime.equals("image/jpeg")) return "jpg";
        if (mime.equals("image/png")) return "png";
        if (mime.equals("image/gif")) return "gif";
        if (mime.equals("image/bmp")) return "bmp";
        if (mime.equals("video/mp4")) return "mp4";
        if (mime.equals("video/x-matroska")) return "mkv";
        if (mime.equals("video/webm")) return "webm";
        if (mime.equals("video/mpeg")) return "mpg";
        if (mime.equals("video/x-msvideo")) return "avi";
        if (mime.equals("video/quicktime")) return "mov";
        if (mime.equals("audio/mpeg")) return "mp3";
        if (mime.equals("audio/mp4")) return "m4a";
        if (mime.equals("audio/aac")) return "aac";
        if (mime.equals("audio/x-ms-wma")) return "wma";
        String slash = mime.substring(mime.indexOf('/') + 1);
        return slash.replaceAll("[^a-z0-9]", "");
    }

    private static final class MediaSpec {
        String uri, title, metadata, metadataMime;
        File file;
        boolean video;
        boolean audio;
        MediaSpec(String uri, String title, String metadata, String metadataMime) {
            this.uri = uri; this.title = title; this.metadata = metadata; this.metadataMime = metadataMime;
        }
    }

    private static final class MetadataInfo {
        String title = "", mime = "";
    }

    private static final class Downloaded {
        final File file;
        final boolean video;
        final String mime;
        final long length;
        Downloaded(File file, boolean video, String mime, long length) {
            this.file = file; this.video = video; this.mime = mime; this.length = length;
        }
    }

    private static final class Subscription {
        final String service, callback, sid;
        final long expires;
        Subscription(String service, String callback, String sid, long seconds) {
            this.service = service; this.callback = callback; this.sid = sid;
            this.expires = seconds > 1000000000L ? Long.MAX_VALUE : System.currentTimeMillis() + seconds * 1000;
        }
    }

    private static final class FaultException extends Exception {
        final int code;
        final String description;
        FaultException(int code, String description) { super(description); this.code = code; this.description = description; }
    }

    private static String scpd(String type, String variables, String actions) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><scpd xmlns=\"urn:schemas-upnp-org:service-1-0\">"
                + "<specVersion><major>1</major><minor>0</minor></specVersion><actionList>" + actions
                + "</actionList><serviceStateTable>" + variables + "</serviceStateTable></scpd>";
    }

    private static String stateVariable(String name, String type, String extra) {
        return "<stateVariable sendEvents=\"yes\"><name>" + name + "</name><dataType>" + type
                + "</dataType>" + extra + "</stateVariable>";
    }

    private static String allowedVariable(String name, String values) {
        StringBuilder extra = new StringBuilder("<allowedValueList>");
        for (String value : values.split(",")) extra.append("<allowedValue>").append(value).append("</allowedValue>");
        return stateVariable(name, "string", extra.append("</allowedValueList>").toString());
    }

    private static String action(String name, String arguments) {
        return "<action><name>" + name + "</name><argumentList>" + arguments + "</argumentList></action>";
    }

    private static String argument(String direction, String name, String state) {
        return "<argument><name>" + name + "</name><direction>" + direction + "</direction><relatedStateVariable>"
                + state + "</relatedStateVariable></argument>";
    }

    private static String connectionManagerScpd() {
        String vars = stateVariable("A_ARG_TYPE_ProtocolInfo", "string", "")
                + stateVariable("A_ARG_TYPE_ConnectionIDs", "string", "")
                + stateVariable("A_ARG_TYPE_ConnectionID", "i4", "")
                + stateVariable("A_ARG_TYPE_RcsID", "i4", "")
                + stateVariable("A_ARG_TYPE_AVTransportID", "i4", "")
                + stateVariable("A_ARG_TYPE_PeerConnectionManager", "string", "")
                + stateVariable("A_ARG_TYPE_PeerConnectionID", "i4", "")
                + allowedVariable("A_ARG_TYPE_Direction", "Input,Output")
                + allowedVariable("A_ARG_TYPE_Status", "OK,ContentFormatMismatch,InsufficientBandwidth,UnreliableChannel,Unknown")
                + stateVariable("LastChange", "string", "");
        String actions = action("GetProtocolInfo", argument("out", "Source", "A_ARG_TYPE_ProtocolInfo")
                + argument("out", "Sink", "A_ARG_TYPE_ProtocolInfo"))
                + action("GetCurrentConnectionIDs", argument("out", "ConnectionIDs", "A_ARG_TYPE_ConnectionIDs"))
                + action("GetCurrentConnectionInfo", argument("in", "ConnectionID", "A_ARG_TYPE_ConnectionID")
                + argument("out", "RcsID", "A_ARG_TYPE_RcsID") + argument("out", "AVTransportID", "A_ARG_TYPE_AVTransportID")
                + argument("out", "ProtocolInfo", "A_ARG_TYPE_ProtocolInfo")
                + argument("out", "PeerConnectionManager", "A_ARG_TYPE_PeerConnectionManager")
                + argument("out", "PeerConnectionID", "A_ARG_TYPE_PeerConnectionID")
                + argument("out", "Direction", "A_ARG_TYPE_Direction") + argument("out", "Status", "A_ARG_TYPE_Status"));
        return scpd(SsdpAdvertiser.CONNECTION_MANAGER, vars, actions);
    }

    private static String avTransportScpd() {
        String vars = stateVariable("LastChange", "string", "")
                + stateVariable("A_ARG_TYPE_InstanceID", "i4", "<allowedValueRange><minimum>0</minimum><maximum>4294967295</maximum><step>1</step></allowedValueRange>")
                + stateVariable("A_ARG_TYPE_SeekMode", "string", "<allowedValueList><allowedValue>REL_TIME</allowedValue></allowedValueList>")
                + stateVariable("A_ARG_TYPE_SeekTarget", "string", "")
                + allowedVariable("TransportState", "STOPPED,PLAYING,TRANSITIONING,PAUSED_PLAYBACK,NO_MEDIA_PRESENT")
                + allowedVariable("TransportStatus", "OK,ERROR_OCCURRED")
                + stateVariable("TransportPlaySpeed", "string", "<allowedValueList><allowedValue>1</allowedValue></allowedValueList>")
                + stateVariable("CurrentMediaDuration", "string", "") + stateVariable("CurrentTrackDuration", "string", "")
                + stateVariable("CurrentTrackURI", "string", "") + stateVariable("AVTransportURI", "string", "")
                + stateVariable("AVTransportURIMetaData", "string", "") + stateVariable("CurrentTrackMetaData", "string", "")
                + stateVariable("RelativeTimePosition", "string", "") + stateVariable("AbsoluteTimePosition", "string", "")
                + stateVariable("RelativeCounterPosition", "i4", "") + stateVariable("AbsoluteCounterPosition", "i4", "")
                + stateVariable("CurrentTransportActions", "string", "")
                + allowedVariable("CurrentPlayMode", "NORMAL")
                + allowedVariable("RecordStorageMedium", "NOT_IMPLEMENTED")
                + allowedVariable("WriteStatus", "NOT_IMPLEMENTED")
                + stateVariable("A_ARG_TYPE_NrTracks", "ui4", "") + stateVariable("A_ARG_TYPE_MediaType", "string", "")
                + stateVariable("A_ARG_TYPE_RecordMedium", "string", "") + stateVariable("A_ARG_TYPE_RecQualityMode", "string", "");
        String instance = argument("in", "InstanceID", "A_ARG_TYPE_InstanceID");
        String actions = action("SetAVTransportURI", instance + argument("in", "CurrentURI", "AVTransportURI")
                + argument("in", "CurrentURIMetaData", "AVTransportURIMetaData"))
                + action("GetMediaInfo", instance + argument("out", "CurrentURIMetaData", "AVTransportURIMetaData")
                + argument("out", "CurrentDuration", "CurrentMediaDuration") + argument("out", "MediaDuration", "CurrentMediaDuration")
                + argument("out", "NrTracks", "A_ARG_TYPE_NrTracks") + argument("out", "MediaType", "A_ARG_TYPE_MediaType")
                + argument("out", "RecordMedium", "A_ARG_TYPE_RecordMedium") + argument("out", "WriteStatus", "WriteStatus"))
                + action("GetTransportInfo", instance + argument("out", "CurrentTransportState", "TransportState")
                + argument("out", "CurrentTransportStatus", "TransportStatus") + argument("out", "CurrentSpeed", "TransportPlaySpeed"))
                + action("GetPositionInfo", instance + argument("out", "Track", "A_ARG_TYPE_NrTracks")
                + argument("out", "TrackDuration", "CurrentTrackDuration") + argument("out", "TrackMetaData", "CurrentTrackMetaData")
                + argument("out", "TrackURI", "CurrentTrackURI") + argument("out", "RelTime", "RelativeTimePosition")
                + argument("out", "AbsTime", "AbsoluteTimePosition") + argument("out", "RelCount", "RelativeCounterPosition")
                + argument("out", "AbsCount", "AbsoluteCounterPosition"))
                + action("GetTransportSettings", instance + argument("out", "PlayMode", "CurrentPlayMode")
                + argument("out", "RecQualityMode", "A_ARG_TYPE_RecQualityMode"))
                + action("GetCurrentTransportActions", instance + argument("out", "Actions", "CurrentTransportActions"))
                + action("Play", instance + argument("in", "Speed", "TransportPlaySpeed"))
                + action("Pause", instance) + action("Stop", instance)
                + action("Seek", instance + argument("in", "Unit", "A_ARG_TYPE_SeekMode") + argument("in", "Target", "A_ARG_TYPE_SeekTarget"));
        return scpd(SsdpAdvertiser.AV_TRANSPORT, vars, actions);
    }

    private static String renderingControlScpd() {
        String vars = stateVariable("LastChange", "string", "")
                + stateVariable("A_ARG_TYPE_InstanceID", "i4", "<allowedValueRange><minimum>0</minimum><maximum>4294967295</maximum><step>1</step></allowedValueRange>")
                + allowedVariable("A_ARG_TYPE_Channel", "Master")
                + stateVariable("Volume", "ui2", "<allowedValueRange><minimum>0</minimum><maximum>100</maximum><step>1</step></allowedValueRange>")
                + allowedVariable("Mute", "0,1") + allowedVariable("PresetNameList", "FactoryDefaults");
        String args = argument("in", "InstanceID", "A_ARG_TYPE_InstanceID") + argument("in", "Channel", "A_ARG_TYPE_Channel");
        String actions = action("GetVolume", args + argument("out", "CurrentVolume", "Volume"))
                + action("SetVolume", args + argument("in", "DesiredVolume", "Volume"))
                + action("GetMute", args + argument("out", "CurrentMute", "Mute"))
                + action("SetMute", args + argument("in", "DesiredMute", "Mute"));
        return scpd(SsdpAdvertiser.RENDERING_CONTROL, vars, actions);
    }
}
