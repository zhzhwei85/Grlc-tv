package cn.grlctv.yn;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

final class PrivateHttp {
    private static final int MAX_HEADER_BYTES = 64 * 1024;
    private static final int MAX_LINE_BYTES = 16 * 1024;

    private PrivateHttp() {}

    static Response open(URL url, String accept) throws IOException {
        return open(url, accept, null);
    }

    static Response open(URL url, String accept, String range) throws IOException {
        if (!"http".equalsIgnoreCase(url.getProtocol()) || url.getUserInfo() != null || url.getRef() != null)
            throw new IOException("bad url");
        String host = url.getHost();
        if (host == null || host.isEmpty()) throw new IOException("bad host");
        String connectHost = host;
        String hostHeader = host;
        if (host.startsWith("[") && host.endsWith("]")) {
            connectHost = host.substring(1, host.length() - 1);
        } else if (host.indexOf(':') >= 0) {
            hostHeader = "[" + host + "]";
        }
        int port = url.getPort() == -1 ? 80 : url.getPort();
        if (port <= 0 || port > 65535) throw new IOException("bad port");
        if (port != 80) hostHeader += ":" + port;
        String target = url.getFile();
        if (target == null || target.isEmpty()) target = "/";
        if (!safeTarget(target)) throw new IOException("bad target");
        if (accept == null || unsafeHeaderValue(accept) || (range != null && unsafeHeaderValue(range)))
            throw new IOException("bad header");
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(connectHost, port), 15000);
            socket.setSoTimeout(60000);
            OutputStream output = socket.getOutputStream();
            String request = "GET " + target + " HTTP/1.1\r\nHost: " + hostHeader
                    + "\r\nAccept: " + accept + "\r\nAccept-Encoding: identity\r\n";
            if (range != null) request += "Range: " + range + "\r\n";
            request += "Connection: close\r\n\r\n";
            output.write(request.getBytes(StandardCharsets.US_ASCII));
            output.flush();
            InputStream input = new BufferedInputStream(socket.getInputStream(), 16384);
            String statusLine = readLine(input);
            if (!statusLine.startsWith("HTTP/1.") || statusLine.length() < 12)
                throw new IOException("bad status");
            int status;
            try { status = Integer.parseInt(statusLine.substring(9, 12)); }
            catch (RuntimeException e) { throw new IOException("bad status"); }
            if (status < 100 || status > 599) throw new IOException("bad status");
            Map<String, String> headers = new HashMap<>();
            int headerBytes = 0;
            while (true) {
                String line = readLine(input);
                headerBytes += line.length() + 2;
                if (headerBytes > MAX_HEADER_BYTES) throw new IOException("large headers");
                if (line.isEmpty()) break;
                int colon = line.indexOf(':');
                if (colon <= 0) throw new IOException("bad header");
                String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String value = line.substring(colon + 1).trim();
                if (!headers.containsKey(name)) headers.put(name, value);
            }
            InputStream body = input;
            if ("chunked".equalsIgnoreCase(headers.get("transfer-encoding")))
                body = new ChunkedInputStream(input);
            return new Response(status, headers, body, socket);
        } catch (IOException | RuntimeException e) {
            try { socket.close(); } catch (IOException ignored) {}
            throw e;
        }
    }

    static int post(URL url, String contentType, Map<String, String> headers, byte[] body) throws IOException {
        if (!"http".equalsIgnoreCase(url.getProtocol()) || url.getUserInfo() != null || url.getRef() != null)
            throw new IOException("bad url");
        String host = url.getHost();
        if (host == null || host.isEmpty()) throw new IOException("bad host");
        String connectHost = host;
        String hostHeader = host;
        if (host.startsWith("[") && host.endsWith("]")) {
            connectHost = host.substring(1, host.length() - 1);
        } else if (host.indexOf(':') >= 0) {
            hostHeader = "[" + host + "]";
        }
        int port = url.getPort() == -1 ? 80 : url.getPort();
        if (port <= 0 || port > 65535) throw new IOException("bad port");
        if (port != 80) hostHeader += ":" + port;
        String target = url.getFile();
        if (target == null || target.isEmpty()) target = "/";
        if (!safeTarget(target)) throw new IOException("bad target");
        if (body == null || contentType == null || unsafeHeaderField(contentType)) throw new IOException("bad header");
        StringBuilder request = new StringBuilder("POST ").append(target).append(" HTTP/1.1\r\nHost: ")
                .append(hostHeader).append("\r\nContent-Type: ").append(contentType)
                .append("\r\nContent-Length: ").append(body.length).append("\r\nConnection: close\r\n");
        for (Map.Entry<String, String> header : headers.entrySet()) {
            String name = header.getKey();
            String value = header.getValue();
            if (!name.matches("[A-Za-z0-9!#$%&'*+.^_`|~-]+") || value == null || unsafeHeaderField(value)
                    || name.equalsIgnoreCase("Host") || name.equalsIgnoreCase("Content-Type")
                    || name.equalsIgnoreCase("Content-Length") || name.equalsIgnoreCase("Connection"))
                throw new IOException("bad header");
            request.append(name).append(": ").append(value).append("\r\n");
        }
        request.append("\r\n");
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(connectHost, port), 2000);
            socket.setSoTimeout(2000);
            OutputStream output = socket.getOutputStream();
            output.write(request.toString().getBytes(StandardCharsets.US_ASCII));
            output.write(body);
            output.flush();
            String statusLine = readLine(new BufferedInputStream(socket.getInputStream(), 1024));
            if (!statusLine.startsWith("HTTP/1.") || statusLine.length() < 12) throw new IOException("bad status");
            try { return Integer.parseInt(statusLine.substring(9, 12)); }
            catch (RuntimeException e) { throw new IOException("bad status"); }
        } finally {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    /** GET 和 POST 共用：请求目标里不能有空格、控制字符或非 ASCII 字符，否则会拼出畸形请求行。 */
    static boolean safeTarget(String target) {
        if (target == null || target.isEmpty()) return false;
        for (int i = 0; i < target.length(); i++) {
            char c = target.charAt(i);
            if (c > 0x7e || c <= 0x20) return false;   // 0x7f(DEL) 同样不能进请求行
        }
        return true;
    }

    private static boolean unsafeHeaderField(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7f) return true;
        }
        return false;
    }

    private static String readLine(InputStream input) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        while (true) {
            int value = input.read();
            if (value < 0) throw new EOFException("eof in headers");
            if (value == '\n') {
                int length = bytes.size();
                if (length > 0 && bytes.toByteArray()[length - 1] == '\r') length--;
                return new String(bytes.toByteArray(), 0, length, StandardCharsets.US_ASCII);
            }
            if (bytes.size() >= MAX_LINE_BYTES) throw new IOException("large header line");
            bytes.write(value);
        }
    }

    private static boolean unsafeHeaderValue(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c <= 0x20 || c >= 0x7f) return true;
        }
        return false;
    }

    static final class Response implements DlnaRenderer.MediaConnection {
        private final int status;
        private final Map<String, String> headers;
        private final InputStream body;
        private final Socket socket;

        Response(int status, Map<String, String> headers, InputStream body, Socket socket) {
            this.status = status;
            this.headers = headers;
            this.body = body;
            this.socket = socket;
        }

        @Override public int getResponseCode() { return status; }
        @Override public String getHeaderField(String name) { return headers.get(name.toLowerCase(Locale.ROOT)); }
        @Override public String getContentType() { return getHeaderField("content-type"); }
        @Override public InputStream getInputStream() { return body; }
        @Override public void close() {
            try { body.close(); } catch (IOException ignored) {}
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    private static final class ChunkedInputStream extends InputStream {
        private final InputStream input;
        private long remaining;
        private boolean done;

        ChunkedInputStream(InputStream input) { this.input = input; }

        @Override public int read() throws IOException {
            if (remaining == 0 && !done) readChunkSize();
            if (done) return -1;
            int value = input.read();
            if (value < 0) throw new EOFException("eof in chunk");
            remaining--;
            if (remaining == 0) consumeChunkEnd();
            return value;
        }

        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (remaining == 0 && !done) readChunkSize();
            if (done) return -1;
            int count = input.read(bytes, offset, (int)Math.min(length, remaining));
            if (count < 0) throw new EOFException("eof in chunk");
            remaining -= count;
            if (remaining == 0) consumeChunkEnd();
            return count;
        }

        private void consumeChunkEnd() throws IOException {
            int first = input.read();
            int second = input.read();
            if (first != '\r' || second != '\n') throw new IOException("bad chunk end");
        }

        private void readChunkSize() throws IOException {
            String line = readLine(input);
            int semicolon = line.indexOf(';');
            if (semicolon >= 0) line = line.substring(0, semicolon).trim();
            if (line.isEmpty() || line.length() > 16 || !line.matches("[0-9A-Fa-f]+"))
                throw new IOException("bad chunk: " + line);
            long size;
            try { size = Long.parseLong(line, 16); }
            catch (RuntimeException e) { throw new IOException("bad chunk"); }
            if (size < 0) throw new IOException("bad chunk");
            remaining = size;
            if (size == 0) {
                while (true) {
                    String trailer = readLine(input);
                    if (trailer.isEmpty()) break;
                }
                done = true;
            }
        }

        @Override public void close() throws IOException { input.close(); }
    }
}
