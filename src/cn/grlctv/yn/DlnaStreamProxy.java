package cn.grlctv.yn;

import android.content.Context;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

final class DlnaStreamProxy implements AutoCloseable {
    private static final int MAX_HEADER_BYTES = 16 * 1024;
    private static final long DISK_HEADROOM = 64L * 1024 * 1024;
    private static final long MAX_CACHE_BYTES = 64L * 1024 * 1024;
    private static final int BUFFER_SIZE = 64 * 1024;
    private static final int MAX_REDIRECTS = 5;

    private final ServerSocket server;
    private final File directory;
    private final File cache;
    private final String path;
    private final RemoteSource source;
    private final Set<Socket> clients=ConcurrentHashMap.newKeySet();
    private volatile boolean running = true;

    private DlnaStreamProxy(ServerSocket server, File directory, File cache, URL source) {
        this.server = server;
        this.directory = directory;
        this.cache = cache;
        this.source = new RemoteSource(source, cache);
        this.path = "/" + UUID.randomUUID().toString().replace("-", "");
    }

    static DlnaStreamProxy start(Context context, String source) throws IOException {
        return start(new File(context.getCacheDir(), "dlna-stream"), source);
    }

    static DlnaStreamProxy start(File directory, String source) throws IOException {
        URL checked = DlnaRenderer.checkedUrl(source);
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("cache directory");
        File cache = File.createTempFile("stream-", ".cache", directory);
        ServerSocket server = new ServerSocket();
        boolean bound = false;
        try {
            server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 16);
            bound = true;
            DlnaStreamProxy proxy = new DlnaStreamProxy(server, directory, cache, checked);
            Thread thread = new Thread(proxy::acceptLoop, "DLNA 本机流代理");
            thread.setDaemon(true);
            thread.start();
            return proxy;
        } catch (IOException | RuntimeException e) {
            if (bound) {
                try { server.close(); } catch (IOException ignored) {}
            }
            if (cache.exists() && !cache.delete()) throw new IOException("cache cleanup");
            throw e;
        }
    }

    String url() {
        return "http://127.0.0.1:" + server.getLocalPort() + path;
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket client = server.accept();
                if(!running){client.close();return;}
                clients.add(client);
                Thread thread = new Thread(() -> handle(client), "DLNA 流媒体客户端");
                thread.setDaemon(true);
                thread.start();
            } catch (IOException e) {
                if (!running) return;
                // accept 偶发失败不能让代理处于「还活着但不再接 Range 请求」的假死状态。
                if (server.isClosed()) { close(); return; }
                try { Thread.sleep(100); } catch (InterruptedException interrupted) {
                    close(); Thread.currentThread().interrupt(); return;
                }
            }
        }
    }

    private void handle(Socket client) {
        try (Socket socket = client) {
            socket.setSoTimeout(60000);
            BufferedInputStream input = new BufferedInputStream(socket.getInputStream(), BUFFER_SIZE);
            Request request = readRequest(input);
            if (request == null || !path.equals(request.path)
                    || !("127.0.0.1:" + server.getLocalPort()).equals(request.headers.get("host"))) {
                respondError(socket.getOutputStream(), 404, "Not Found");
                return;
            }
            if (!"GET".equals(request.method) && !"HEAD".equals(request.method)) {
                respondError(socket.getOutputStream(), 405, "Method Not Allowed");
                return;
            }
            try {
                source.open();
            } catch (IOException | RuntimeException e) {
                respondError(socket.getOutputStream(), 502, "Bad Gateway");
                return;
            }
            long total = source.length();
            String range = request.headers.get("range");
            long start = 0;
            long end = total >= 0 ? total - 1 : -1;
            boolean partial = false;
            if (range != null && total >= 0) {
                try {
                    partial = true;
                    if (range.startsWith("bytes=-")) {
                        long suffix = Long.parseLong(range.substring(7));
                        if (suffix <= 0) throw new NumberFormatException();
                        start = Math.max(0, total - suffix);
                        end = total - 1;
                    } else {
                        if (!range.startsWith("bytes=")) throw new NumberFormatException();
                        String value = range.substring(6);
                        int dash = value.indexOf('-');
                        if (dash <= 0) throw new NumberFormatException();
                        start = Long.parseLong(value.substring(0, dash));
                        if (dash + 1 < value.length()) end = Long.parseLong(value.substring(dash + 1));
                        if (end < start) throw new NumberFormatException();
                        if (end >= total) end = total - 1;
                    }
                    if (start >= total) throw new NumberFormatException();
                } catch (RuntimeException e) {
                    respondError(socket.getOutputStream(), 416, "Range Not Satisfiable",
                            "Content-Range: bytes */" + total + "\r\n");
                    return;
                }
            }
            long length = total >= 0 ? end - start + 1 : -1;
            UploadServer.traceDlna("PROXY REQ range=" + range + " start=" + start + " end=" + end
                    + " total=" + total + " partial=" + partial);
            OutputStream output = new BufferedOutputStream(socket.getOutputStream(), BUFFER_SIZE);
            String headers = (partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n")
                    + "Content-Type: " + source.contentType() + "\r\n"
                    + "Accept-Ranges: bytes\r\n"
                    + (partial ? "Content-Range: bytes " + start + "-" + end + "/" + total + "\r\n" : "")
                    + (length >= 0 ? "Content-Length: " + length + "\r\n" : "")
                    + "Connection: close\r\n\r\n";
            output.write(headers.getBytes(StandardCharsets.US_ASCII));
            output.flush();
            if ("HEAD".equals(request.method)) return;
            byte[] buffer = new byte[BUFFER_SIZE];
            long position = start;
            long remaining = length;
            while (remaining != 0) {
                int wanted = remaining > 0 ? (int)Math.min(buffer.length, remaining) : buffer.length;
                int count = source.readAt(position, buffer, 0, wanted);
                if (count < 0) break;
                output.write(buffer, 0, count);
                position += count;
                if (remaining > 0) remaining -= count;
            }
            output.flush();
        } catch (IOException | RuntimeException ignored) {
        } finally {
            clients.remove(client);
        }
    }

    private static Request readRequest(InputStream input) throws IOException {
        String requestLine = readLine(input);
        if (requestLine.isEmpty()) return null;
        String[] parts = requestLine.split(" ");
        if (parts.length != 3 || !requestLine.endsWith("HTTP/1.1")) return null;
        Map<String, String> headers = new HashMap<>();
        int bytes = requestLine.length() + 2;
        while (true) {
            String line = readLine(input);
            bytes += line.length() + 2;
            if (bytes > MAX_HEADER_BYTES) throw new IOException("large headers");
            if (line.isEmpty()) break;
            int colon = line.indexOf(':');
            if (colon <= 0) throw new IOException("bad header");
            String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            if (!headers.containsKey(name)) headers.put(name, line.substring(colon + 1).trim());
        }
        return new Request(parts[0], parts[1], headers);
    }

    private static String readLine(InputStream input) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        while (true) {
            int value = input.read();
            if (value < 0) throw new IOException("eof in headers");
            if (value == '\n') {
                int length = bytes.size();
                if (length > 0 && bytes.toByteArray()[length - 1] == '\r') length--;
                return new String(bytes.toByteArray(), 0, length, StandardCharsets.US_ASCII);
            }
            if (bytes.size() >= MAX_HEADER_BYTES) throw new IOException("large header line");
            bytes.write(value);
        }
    }

    private static void respondError(OutputStream output, int status, String reason) throws IOException {
        respondError(output, status, reason, null);
    }

    private static void respondError(OutputStream output, int status, String reason, String extra) throws IOException {
        byte[] body = (reason + "\n").getBytes(StandardCharsets.US_ASCII);
        String headers = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: text/plain; charset=us-ascii\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + (extra == null ? "" : extra)
                + "Connection: close\r\n\r\n";
        output.write(headers.getBytes(StandardCharsets.US_ASCII));
        output.write(body);
        output.flush();
    }

    @Override public void close() {
        if (!running) return;
        running = false;
        try { server.close(); } catch (IOException ignored) {}
        for(Socket client:clients){try{client.close();}catch(IOException ignored){}}
        clients.clear();
        source.close();
        if (cache.exists() && !cache.delete()) cache.deleteOnExit();
    }

    private static final class Request {
        final String method;
        final String path;
        final Map<String, String> headers;

        Request(String method, String path, Map<String, String> headers) {
            this.method = method;
            this.path = path;
            this.headers = headers;
        }
    }

    private static final class RemoteSource {
        private static final int MAX_SEGMENTS = 16;
        private final URL url;
        private final File cache;
        private final List<Segment> segments = new ArrayList<>();
        private DlnaRenderer.MediaConnection connection;
        private InputStream input;
        private RandomAccessFile storage;
        private URL resolved;
        private String contentType = "application/octet-stream";
        private long totalLength = -1;
        private boolean rangeSupported;
        private boolean opened;
        private volatile boolean closed;
        private Segment active;
        private long fetchPosition;
        private boolean ended;

        RemoteSource(URL url, File cache) {
            this.url = url;
            this.cache = cache;
        }

        /** Ask for a Range up front. A 206 tells us the origin can seek, which lets the player
         *  jump to a trailing MP4 moov atom instead of downloading the whole file first. */
        synchronized void open() throws IOException {
            if (closed) throw new IOException("closed");
            if (opened) return;
            RandomAccessFile openedStorage = null;
            DlnaRenderer.MediaConnection chosen = null;
            try {
                OpenResult result = openWithRange(url, "bytes=0-");
                int status = result.status;
                chosen = result.connection;
                resolved = result.url;
                if (status == 206) {
                    rangeSupported = true;
                    String range = chosen.getHeaderField("Content-Range");
                    if (startFromRange(range) != 0) throw new IOException("bad range start");
                    totalLength = totalFromRange(range);
                } else if (status == 200) {
                    rangeSupported = false;
                    totalLength = lengthFromHeader(chosen);
                } else if (status == 400 || status == 405 || status == 416 || status == 501) {
                    chosen.close();
                    chosen = null;
                    result = openWithRange(url, null);
                    chosen = result.connection;
                    resolved = result.url;
                    status = result.status;
                    if (status != 200) throw new IOException("http " + status);
                    rangeSupported = false;
                    totalLength = lengthFromHeader(chosen);
                } else {
                    throw new IOException("http " + status);
                }
                validate(chosen);
                if(closed)throw new IOException("closed");
                synchronized(this){
                    if(closed){chosen.close();throw new IOException("closed");}
                    openedStorage = new RandomAccessFile(cache, "rw");
                    openedStorage.setLength(0);
                    connection = chosen;
                    input = new BufferedInputStream(chosen.getInputStream(), BUFFER_SIZE);
                    storage = openedStorage;
                    active = new Segment(0, 0);
                    fetchPosition = 0;
                    segments.add(active);
                    ended = false;
                    opened = true;
                }
                UploadServer.traceDlna("PROXY OPEN " + resolved + " status=" + status
                        + " range=" + rangeSupported + " type=" + contentType + " length=" + totalLength);
            } catch (IOException | RuntimeException e) {
                UploadServer.traceDlna("PROXY FAIL " + e.getClass().getSimpleName() + ": " + e.getMessage());
                try { if (input != null) input.close(); } catch (IOException ignored) {}
                try { if (openedStorage != null) openedStorage.close(); } catch (IOException ignored) {}
                if (chosen != null) chosen.close();
                input = null;
                segments.clear();
                active = null;
                throw e;
            }
        }

        private OpenResult openWithRange(URL start, String range) throws IOException {
            URL current = start;
            for (int redirects = 0; ; redirects++) {
                if (redirects > MAX_REDIRECTS) throw new IOException("too many redirects");
                DlnaRenderer.MediaConnection candidate =
                        DlnaRenderer.openMediaConnection(current, "video/*,*/*;q=0.1", range);
                int status = candidate.getResponseCode();
                if (DlnaRenderer.redirectStatus(status)) {
                    URL next = DlnaRenderer.redirectTarget(current, candidate);
                    UploadServer.traceDlna("PROXY REDIRECT " + status + " -> " + next);
                    candidate.close();
                    current = next;
                    continue;
                }
                return new OpenResult(candidate, current, status);
            }
        }

        private void validate(DlnaRenderer.MediaConnection candidate) throws IOException {
            String encoding = candidate.getHeaderField("Content-Encoding");
            if (encoding != null && !"identity".equalsIgnoreCase(encoding.trim()))
                throw new IOException("encoded response");
            if (cache.getParentFile().getUsableSpace() < DISK_HEADROOM) throw new IOException("quota");
            String type = candidate.getContentType();
            if (type != null) {
                int semicolon = type.indexOf(';');
                if (semicolon >= 0) type = type.substring(0, semicolon).trim();
                if (type.matches("[A-Za-z0-9.+/*-]+")) contentType = type;
            }
        }

        private static long lengthFromHeader(DlnaRenderer.MediaConnection candidate) throws IOException {
            String value = candidate.getHeaderField("Content-Length");
            if (value == null) return -1;
            if (!value.matches("[0-9]+")) throw new IOException("bad length");
            try { return Long.parseLong(value); }
            catch (NumberFormatException e) { throw new IOException("bad length"); }
        }

        private static long totalFromRange(String value) {
            if (value == null) return -1;
            int slash = value.lastIndexOf('/');
            if (slash <= 0) return -1;
            String total = value.substring(slash + 1).trim();
            if (!total.matches("[0-9]+")) return -1;
            try { return Long.parseLong(total); }
            catch (NumberFormatException e) { return -1; }
        }

        private static long startFromRange(String value) {
            if (value == null || !value.regionMatches(true, 0, "bytes ", 0, 6)) return -1;
            int dash = value.indexOf('-', 6);
            if (dash <= 6) return -1;
            try { return Long.parseLong(value.substring(6, dash).trim()); }
            catch (NumberFormatException e) { return -1; }
        }

        private void closeStream() {
            try { if (input != null) input.close(); } catch (IOException ignored) {}
            if (connection != null) connection.close();
            input = null;
            connection = null;
        }

        /** Keep already-read ranges in the sparse cache. A player that reads the MP4 tail first
         *  and then the header can come back for the tail without another network request. */
        private void restart(long position) throws IOException {
            if(closed)throw new IOException("closed");
            closeStream();
            DlnaRenderer.MediaConnection candidate;
            long offset;
            if (rangeSupported && totalLength > 0 && position < totalLength) {
                OpenResult result = openWithRange(resolved == null ? url : resolved,
                        "bytes=" + position + "-");
                candidate = result.connection;
                if (result.status != 206) {
                    candidate.close();
                    throw new IOException("range refused");
                }
                if (startFromRange(candidate.getHeaderField("Content-Range")) != position) {
                    candidate.close();
                    throw new IOException("bad range start");
                }
                offset = position;
            } else {
                OpenResult result = openWithRange(resolved == null ? url : resolved, null);
                candidate = result.connection;
                if (result.status != 200) {
                    candidate.close();
                    throw new IOException("http " + result.status);
                }
                offset = 0;
            }
            validate(candidate);
            synchronized(this){
                if(closed){candidate.close();throw new IOException("closed");}
                Iterator<Segment> iterator = segments.iterator();
                while (iterator.hasNext()) {
                    Segment segment = iterator.next();
                    if (segment == active) continue;
                    if (segment.start >= offset) iterator.remove();
                    else if (segment.end > offset) segment.end = offset;
                }
                compactCache();
                active = new Segment(offset, cachedBytes());
                fetchPosition = offset;
                segments.add(active);
                while (segments.size() > MAX_SEGMENTS) {
                    Segment victim = null;
                    for (Segment segment : segments) {
                        if (segment != active) { victim = segment; break; }
                    }
                    if (victim == null) break;
                    segments.remove(victim);
                }
                connection = candidate;
                input = new BufferedInputStream(candidate.getInputStream(), BUFFER_SIZE);
                ended = false;
            }
            UploadServer.traceDlna("PROXY SEEK " + position + " -> " + offset);
        }

        synchronized long length() {
            return totalLength;
        }

        synchronized String contentType() {
            return contentType;
        }

        synchronized int readAt(long position, byte[] bytes, int offset, int length) throws IOException {
            open();
            if (position < 0 || length <= 0 || totalLength >= 0 && position >= totalLength) return -1;
            int copied = 0;
            while (copied < length) {
                long absolute = position + copied;
                Segment found = null;
                for (Segment segment : segments) {
                    if (absolute >= segment.start && absolute < segment.end) { found = segment; break; }
                }
                if (found != null) {
                    int available = (int) Math.min(length - copied, found.end - absolute);
                    storage.seek(found.cacheStart + absolute - found.start);
                    storage.readFully(bytes, offset + copied, available);
                    copied += available;
                    continue;
                }
                if (active != null && absolute >= active.end && !ended) {
                    // fetchPosition can be ahead of active.end once the cache budget is exhausted.
                    if (absolute == fetchPosition || !rangeSupported && absolute > fetchPosition) {
                        long skip = Math.max(0, absolute - fetchPosition);
                        int fillLength = length - copied;
                        if (skip > 0) fillLength = (int)Math.min(fillLength, skip);
                        int count=fill(bytes,offset+copied,fillLength);
                        if(count<0)return copied==0?-1:copied;
                        if(skip==0)copied+=count;
                        continue;
                    }
                    restart(absolute);
                    continue;
                }
                restart(absolute);
            }
            return copied;
        }

        private int fill(byte[] bytes, int offset, int length) throws IOException {
            if (ended || active == null) return -1;
            int count;
            do { count = input.read(bytes, offset, length); } while (count == 0);
            if (count < 0) {
                ended = true;
                return -1;
            }
            long from = fetchPosition;
            long to = from + count;
            if (totalLength >= 0 && to > totalLength) throw new IOException("long response");
            int cached = 0;
            if (from == active.end) {
                long used = cachedBytes();
                Iterator<Segment> iterator = segments.iterator();
                while (used + count > MAX_CACHE_BYTES && iterator.hasNext()) {
                    Segment segment = iterator.next();
                    if (segment == active) continue;
                    used -= segment.end - segment.start;
                    iterator.remove();
                }
                compactCache();
                cached = (int)Math.min(count, Math.max(0, MAX_CACHE_BYTES - used));
            }
            if (cached > 0) {
                Iterator<Segment> iterator = segments.iterator();
                while (iterator.hasNext()) {
                    Segment segment = iterator.next();
                    if (segment == active) continue;
                    if (segment.start >= from && segment.start < from + cached) iterator.remove();
                    else if (segment.start < from && segment.end > from) segment.end = from;
                }
                storage.seek(active.cacheStart + from - active.start);
                storage.write(bytes, offset, cached);
                active.end = from + cached;
            }
            fetchPosition = to;
            return count;
        }

        private void compactCache() throws IOException {
            long target = 0;
            boolean move = false;
            for (Segment segment : segments) {
                if (segment.cacheStart != target) move = true;
                target += segment.end - segment.start;
            }
            if (!move) {
                if (storage.length() != target) storage.setLength(target);
                return;
            }
            byte[] buffer = new byte[BUFFER_SIZE];
            target = 0;
            for (Segment segment : segments) {
                long length = segment.end - segment.start;
                long copied = 0;
                while (copied < length) {
                    int count = (int)Math.min(buffer.length, length - copied);
                    storage.seek(segment.cacheStart + copied);
                    storage.readFully(buffer, 0, count);
                    storage.seek(target + copied);
                    storage.write(buffer, 0, count);
                    copied += count;
                }
                segment.cacheStart = target;
                target += length;
            }
            storage.setLength(target);
        }

        private long cachedBytes() {
            long bytes = 0;
            for (Segment segment : segments) bytes += segment.end - segment.start;
            return bytes;
        }

        void close() {
            closed = true;
            closeStream();
            synchronized (this) {
                try { if (storage != null) storage.close(); } catch (IOException ignored) {}
                storage = null;
                segments.clear();
                active = null;
            }
        }

        private static final class Segment {
            final long start;
            long cacheStart;
            long end;
            Segment(long start, long cacheStart) { this.start = start; this.cacheStart = cacheStart; this.end = start; }
        }

        private static final class OpenResult {
            final DlnaRenderer.MediaConnection connection;
            final URL url;
            final int status;
            OpenResult(DlnaRenderer.MediaConnection connection, URL url, int status) {
                this.connection = connection;
                this.url = url;
                this.status = status;
            }
        }
    }
}
