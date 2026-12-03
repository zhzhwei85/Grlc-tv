package cn.grlctv.yn;

import android.content.Context;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/** Minimal SSDP advertiser. LOCATION is emitted only for a current private IPv4 address. */
final class SsdpAdvertiser {
    private static final String GROUP = "239.255.255.250";
    private static final String ROOT = "upnp:rootdevice";
    static final String DEVICE = "urn:schemas-upnp-org:device:MediaRenderer:1";
    static final String CONNECTION_MANAGER = "urn:schemas-upnp-org:service:ConnectionManager:1";
    static final String AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1";
    static final String RENDERING_CONTROL = "urn:schemas-upnp-org:service:RenderingControl:1";

    private static final int MAX_AGE = 1800;
    private static final long NOTICE_INTERVAL_MS = 10 * 60 * 1000L;
    private static final int RESPONSE_DELAY_MAX_MS = 120;

    private final Context context;
    private final String udn;
    private final int httpPort;
    private final int bootId = (int) ((System.currentTimeMillis() / 1000) & 0x7fffffff);
    private final Object lock = new Object();
    private final Random random = new Random();
    private MulticastSocket socket;
    private Thread thread;
    private volatile boolean running;

    SsdpAdvertiser(Context context, String udn, int httpPort) {
        this.context = context.getApplicationContext();
        this.udn = udn;
        this.httpPort = httpPort;
    }

    void start() {
        synchronized (lock) {
            if (running) return;
            MulticastSocket value = null;
            try {
                value = openSocket(1900);
            } catch (IOException | RuntimeException e) {
                try { value = openSocket(0); }
                catch (IOException | RuntimeException ignored) {
                    return;
                }
            }
            socket = value;
            running = true;
            final MulticastSocket opened = value;
            thread = new Thread(() -> loop(opened), "DLNA SSDP");
            thread.setDaemon(true);
            thread.start();
        }
    }

    /** Port 1900 may already be held by the TV's own DLNA stack. SO_REUSEADDR lets both
     *  listeners receive M-SEARCH, which is what makes the renderer show up in Windows. */
    private static MulticastSocket openSocket(int port) throws IOException {
        MulticastSocket value = new MulticastSocket(null);
        try {
            value.setReuseAddress(true);
            value.bind(new InetSocketAddress(port));
            value.setTimeToLive(4);
            value.setLoopbackMode(false);
            value.setSoTimeout(500);
            value.joinGroup(InetAddress.getByName(GROUP));
            return value;
        } catch (IOException | RuntimeException e) {
            try { value.close(); } catch (RuntimeException ignored) {}
            throw e;
        }
    }

    void stop() {
        MulticastSocket value;
        Thread worker;
        synchronized (lock) {
            if (!running && socket == null) return;
            running = false;
            value = socket;
            socket = null;
            worker = thread;
            thread = null;
        }
        try { sendNotices(value, "byebye"); } catch (IOException | RuntimeException ignored) {}
        if (value != null) value.close();
        if (worker != null && worker != Thread.currentThread()) worker.interrupt();
    }

    boolean running() { return running; }

    private void loop(MulticastSocket value) {
        announce(value);
        long nextNotice = System.currentTimeMillis() + NOTICE_INTERVAL_MS;
        byte[] buffer = new byte[8192];
        while (running) {
            long now = System.currentTimeMillis();
            if (now >= nextNotice) {
                announce(value);
                nextNotice = now + NOTICE_INTERVAL_MS;
            }
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                value.receive(packet);
                if (packet.getLength() <= 0 || packet.getLength() > buffer.length) continue;
                String request = new String(packet.getData(), packet.getOffset(), packet.getLength(),
                        StandardCharsets.UTF_8);
                List<String> found = searchTargets(request);
                if (found.isEmpty() || localIp() == null) continue;
                // Spec allows a short spread, but Windows gives up quickly: answer in ~0-120 ms.
                int delay = RESPONSE_DELAY_MAX_MS <= 0 ? 0 : random.nextInt(RESPONSE_DELAY_MAX_MS + 1);
                try { Thread.sleep(delay); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                if (!running || value.isClosed()) return;
                for (String target : found) send(value, packet.getAddress(), packet.getPort(), response(target));
            } catch (SocketTimeoutException e) {
                if (!running) return;
            } catch (IOException e) {
                if (!running) return;
            } catch (RuntimeException ignored) {
                if (!running) return;
            }
        }
    }

    private void announce(MulticastSocket value) {
        try { sendNotices(value, "alive"); }
        catch (IOException | RuntimeException ignored) {}
    }

    private void sendNotices(MulticastSocket value, String nts) throws IOException {
        if (value == null || value.isClosed()) return;
        InetAddress group = InetAddress.getByName(GROUP);
        for (String target : targets()) send(value, group, 1900, notice(target, nts));
    }

    private static List<String> searchTargets(String request) {
        List<String> result = new ArrayList<>(1);
        if (request == null || request.length() > 4096) return result;
        String[] lines = request.split("\\r?\\n");
        if (lines.length == 0) return result;
        String[] start = lines[0].trim().split(" ");
        if (start.length != 3 || !"M-SEARCH".equalsIgnoreCase(start[0])
                || !"*".equals(start[1]) || !start[2].startsWith("HTTP/1.")) return result;
        boolean man = false;
        String st = null;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) break;
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String name = line.substring(0, colon).trim().toLowerCase(Locale.US);
            String value = line.substring(colon + 1).trim();
            if (name.equals("man")) man = "\"ssdp:discover\"".equalsIgnoreCase(value);
            else if (name.equals("st")) st = value;
        }
        if (!man || st == null || st.length() > 256) return result;
        if ("ssdp:all".equalsIgnoreCase(st)) {
            result.addAll(targets());
            return result;
        }
        for (String target : targets()) {
            if (target.equalsIgnoreCase(st)) { result.add(target); break; }
        }
        return result;
    }

    private static List<String> targets() {
        List<String> values = new ArrayList<>(5);
        values.add(ROOT);
        values.add(DEVICE);
        values.add(CONNECTION_MANAGER);
        values.add(AV_TRANSPORT);
        values.add(RENDERING_CONTROL);
        return values;
    }

    private String location() {
        String ip = localIp();
        return ip == null ? null : "http://" + ip + ":" + httpPort + "/dlna/description.xml";
    }

    private String localIp() {
        String ip = Net.localIp(context);
        return ip != null && Net.lanIp(ip) && ip.matches("[0-9.]+") ? ip : null;
    }

    private String notice(String target, String nts) {
        String headers = common(target, "NOTIFY * HTTP/1.1", false);
        if (headers.isEmpty()) return "";
        return headers + "NT: " + target + "\r\nNTS: ssdp:" + nts + "\r\n\r\n";
    }

    private String response(String target) {
        String headers = common(target, "HTTP/1.1 200 OK", true);
        return headers.isEmpty() ? "" : headers + "\r\n";
    }

    private String common(String target, String firstLine, boolean response) {
        String location = location();
        if (location == null) return "";
        return firstLine + "\r\nCACHE-CONTROL: max-age=" + MAX_AGE + "\r\n"
                + "DATE: " + httpDate() + "\r\n"
                + (response ? "EXT:\r\n" : "")
                + "LOCATION: " + location + "\r\n"
                + "SERVER: Android UPnP/1.0 DLNAMR/1.0\r\n"
                + (response ? "ST: " + target + "\r\n" : "")
                + "USN: " + usn(target) + "\r\n"
                + "BOOTID.UPNP.ORG: " + bootId + "\r\n"
                + "CONFIGID.UPNP.ORG: 1\r\n";
    }

    private String usn(String target) {
        if (ROOT.equals(target)) return udn + "::upnp:rootdevice";
        if (DEVICE.equals(target)) return udn + "::" + DEVICE;
        return udn + "::" + target;
    }

    private static String httpDate() {
        java.text.SimpleDateFormat format = new java.text.SimpleDateFormat(
                "EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US);
        format.setTimeZone(java.util.TimeZone.getTimeZone("GMT"));
        return format.format(new java.util.Date());
    }

    private static void send(MulticastSocket socket, InetAddress address, int port, String message)
            throws IOException {
        if (message.isEmpty()) return;
        byte[] bytes = message.getBytes(StandardCharsets.US_ASCII);
        socket.send(new DatagramPacket(bytes, bytes.length, address, port));
    }
}
