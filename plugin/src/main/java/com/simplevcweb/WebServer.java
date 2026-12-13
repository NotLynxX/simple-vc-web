package com.simplevcweb;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/** small web server: shows the voice page and handles the page's websocket */
final class WebServer {

    interface Handler {
        /** false = don't let this connection in */
        boolean accepts(String token);
        /** the token for a typed code, or null */
        String tokenForCode(String code);
        void onOpen(WsConn conn, String token);
        void onText(WsConn conn, String text);
        void onBinary(WsConn conn, byte[] data);
        void onClose(WsConn conn);
    }

    private final Logger log;
    private final Handler handler;
    private final byte[] page;
    private ServerSocket server;
    private volatile boolean running;

    WebServer(Logger log, Handler handler, byte[] page) {
        this.log = log;
        this.handler = handler;
        this.page = page;
    }

    /** starts the server and returns the port (port 0 picks any free one) */
    int start(String bind, int port) throws IOException {
        server = new ServerSocket();
        server.setReuseAddress(true);
        InetAddress addr = bind == null || bind.isBlank() || bind.equals("*") ? null : InetAddress.getByName(bind);
        server.bind(addr == null ? new InetSocketAddress(port) : new InetSocketAddress(addr, port), 64);
        running = true;
        Thread t = new Thread(this::acceptLoop, "svw-web");
        t.setDaemon(true);
        t.start();
        return server.getLocalPort();
    }

    void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (IOException ignored) { }
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = server.accept();
                Thread.ofVirtual().name("svw-conn").start(() -> handle(s));
            } catch (IOException e) {
                if (running) log.log(Level.FINE, "accept failed", e);
            }
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 8192) throw new IOException("header too long");
        }
        if (c == -1 && b.size() == 0) return null;
        return b.toString(StandardCharsets.ISO_8859_1);
    }

    private void handle(Socket s) {
        try {
            s.setSoTimeout(15000);
            s.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();
            String request = readLine(in);
            if (request == null) { s.close(); return; }
            Map<String, String> headers = new HashMap<>();
            for (int i = 0; i < 100; i++) {
                String line = readLine(in);
                if (line == null || line.isEmpty()) break;
                int colon = line.indexOf(':');
                if (colon > 0) headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT), line.substring(colon + 1).trim());
            }
            String[] parts = request.split(" ");
            if (parts.length < 2 || !parts[0].equals("GET")) { respond(out, 405, "text/plain", "Method not allowed".getBytes()); s.close(); return; }
            String target = parts[1];
            String path = target;
            Map<String, String> query = new HashMap<>();
            int q = target.indexOf('?');
            if (q >= 0) {
                path = target.substring(0, q);
                for (String kv : target.substring(q + 1).split("&")) {
                    int eq = kv.indexOf('=');
                    if (eq > 0) query.put(URLDecoder.decode(kv.substring(0, eq), StandardCharsets.UTF_8), URLDecoder.decode(kv.substring(eq + 1), StandardCharsets.UTF_8));
                }
            }
            if (path.equals("/ws") && "websocket".equalsIgnoreCase(headers.get("upgrade"))) {
                String token = query.getOrDefault("t", "");
                String key = headers.get("sec-websocket-key");
                if (key == null || !handler.accepts(token)) { respond(out, 403, "text/plain", "This voice link has expired. Get a new one in game with /voice.".getBytes()); s.close(); return; }
                String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                        .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.ISO_8859_1)));
                out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                s.setSoTimeout(60000);
                WsConn conn = new WsConn(s, out);
                handler.onOpen(conn, token);
                try {
                    conn.readLoop(in, text -> handler.onText(conn, text), bin -> handler.onBinary(conn, bin));
                } finally {
                    conn.close();
                    handler.onClose(conn);
                }
                return;
            }
            switch (path) {
                case "/", "/index.html" -> respond(out, 200, "text/html; charset=utf-8", page);
                case "/health" -> {
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 2\r\nCache-Control: no-store\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\nok").getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                }
                case "/code" -> {
                    String ip = headers.getOrDefault("x-dv-client", headers.getOrDefault("cf-connecting-ip", String.valueOf(s.getInetAddress())));
                    if (!allowCodeTry(ip)) { respond(out, 429, "application/json", "{\"error\":\"Too many tries. Wait a minute and try again.\"}".getBytes()); break; }
                    String code = query.getOrDefault("c", "").trim().toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
                    String token = code.length() == 6 || code.length() == 8 ? handler.tokenForCode(code) : null;
                    if (token == null && !allowFailure()) { respond(out, 429, "application/json", "{\"error\":\"Too many wrong codes right now. Wait a minute and try again.\"}".getBytes()); break; }
                    if (token == null) respond(out, 404, "application/json", "{\"error\":\"That code isn't right or was already used. Check game chat for your newest code.\"}".getBytes());
                    else respond(out, 200, "application/json", ("{\"t\":\"" + token + "\"}").getBytes());
                }
                case "/favicon.ico" -> respond(out, 204, "text/plain", new byte[0]);
                default -> respond(out, 404, "text/plain", "Not found".getBytes());
            }
            s.close();
        } catch (Exception e) {
            try { s.close(); } catch (IOException ignored) { }
        }
    }

    private final Map<String, long[]> codeTries = new java.util.concurrent.ConcurrentHashMap<>();

    /** max 10 code tries a minute from one person */
    private boolean allowCodeTry(String ip) {
        long now = System.currentTimeMillis();
        long[] t = codeTries.computeIfAbsent(ip, k -> new long[]{now, 0});
        synchronized (t) {
            if (now - t[0] > 60_000) { t[0] = now; t[1] = 0; }
            if (codeTries.size() > 5000) codeTries.clear();
            return ++t[1] <= 10;
        }
    }

    private final long[] failures = {0, 0};

    /** max 200 wrong codes a minute from everyone together */
    private boolean allowFailure() {
        long now = System.currentTimeMillis();
        synchronized (failures) {
            if (now - failures[0] > 60_000) { failures[0] = now; failures[1] = 0; }
            return ++failures[1] <= 200;
        }
    }

    private static void respond(OutputStream out, int code, String type, byte[] body) throws IOException {
        String status = switch (code) {
            case 200 -> "OK"; case 204 -> "No Content"; case 403 -> "Forbidden"; case 404 -> "Not Found"; case 429 -> "Too Many Requests"; default -> "Error";
        };
        String head = "HTTP/1.1 " + code + " " + status + "\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length
                + "\r\nCache-Control: no-store\r\nPermissions-Policy: microphone=(self)\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    /** one open websocket. sends go through a queue so a slow browser can't hold up the sound */
    static final class WsConn {
        private final Socket socket;
        private final OutputStream out;
        private final java.util.concurrent.LinkedBlockingDeque<byte[]> queue = new java.util.concurrent.LinkedBlockingDeque<>();
        private volatile boolean open = true;
        volatile Object attachment;

        WsConn(Socket socket, OutputStream out) {
            this.socket = socket;
            this.out = out;
            Thread.ofVirtual().name("svw-writer").start(this::writeLoop);
        }

        boolean isOpen() {
            return open;
        }

        void sendText(String text) {
            enqueue(frame(0x1, text.getBytes(StandardCharsets.UTF_8)), true);
        }

        /** sound gets skipped if the browser falls behind */
        void sendAudio(byte[] data) {
            enqueue(frame(0x2, data), false);
        }

        private void enqueue(byte[] f, boolean important) {
            if (!open) return;
            if (!important && queue.size() > 25) return;
            queue.offer(f);
        }

        private void writeLoop() {
            try {
                while (open) {
                    byte[] f = queue.poll(5, java.util.concurrent.TimeUnit.SECONDS);
                    if (f == null) continue;
                    synchronized (this) {
                        out.write(f);
                        while ((f = queue.poll()) != null) out.write(f);
                        out.flush();
                    }
                }
            } catch (Exception e) {
                close();
            }
        }

        void close() {
            if (!open) return;
            open = false;
            try {
                synchronized (this) {
                    out.write(frame(0x8, new byte[0]));
                    out.flush();
                }
            } catch (IOException ignored) { }
            try { socket.close(); } catch (IOException ignored) { }
        }

        /** sends anything waiting (like a goodbye message), then closes */
        void closeAfterFlush() {
            Thread.ofVirtual().start(() -> {
                for (int i = 0; i < 20 && !queue.isEmpty(); i++) {
                    try { Thread.sleep(50); } catch (InterruptedException ignored) { }
                }
                close();
            });
        }

        static byte[] frame(int opcode, byte[] payload) {
            int n = payload.length;
            int headLen = n < 126 ? 2 : n < 65536 ? 4 : 10;
            byte[] f = new byte[headLen + n];
            f[0] = (byte) (0x80 | opcode);
            if (n < 126) {
                f[1] = (byte) n;
            } else if (n < 65536) {
                f[1] = 126;
                f[2] = (byte) (n >>> 8);
                f[3] = (byte) n;
            } else {
                f[1] = 127;
                for (int i = 0; i < 8; i++) f[2 + i] = (byte) (((long) n) >>> (56 - 8 * i));
            }
            System.arraycopy(payload, 0, f, headLen, n);
            return f;
        }

        private static void readFully(InputStream in, byte[] b) throws IOException {
            int off = 0;
            while (off < b.length) {
                int r = in.read(b, off, b.length - off);
                if (r < 0) throw new IOException("closed");
                off += r;
            }
        }

        void readLoop(InputStream in, Consumer<String> onText, Consumer<byte[]> onBinary) throws IOException {
            ByteArrayOutputStream partial = null;
            int partialOp = 0;
            byte[] h = new byte[2];
            while (open) {
                readFully(in, h);
                boolean fin = (h[0] & 0x80) != 0;
                int op = h[0] & 0x0F;
                boolean masked = (h[1] & 0x80) != 0;
                long len = h[1] & 0x7F;
                if (len == 126) {
                    byte[] e = new byte[2]; readFully(in, e);
                    len = ((e[0] & 0xFF) << 8) | (e[1] & 0xFF);
                } else if (len == 127) {
                    byte[] e = new byte[8]; readFully(in, e);
                    len = 0;
                    for (byte x : e) len = (len << 8) | (x & 0xFF);
                }
                if (len > 65536) throw new IOException("frame too big");
                byte[] mask = new byte[4];
                if (masked) readFully(in, mask);
                byte[] data = new byte[(int) len];
                readFully(in, data);
                if (masked) for (int i = 0; i < data.length; i++) data[i] ^= mask[i & 3];
                switch (op) {
                    case 0x8 -> { return; }
                    case 0x9 -> queue.offer(frame(0xA, data));
                    case 0xA -> { }
                    case 0x0 -> {
                        if (partial == null) break;
                        partial.write(data);
                        if (partial.size() > 262144) throw new IOException("message too big");
                        if (fin) {
                            byte[] all = partial.toByteArray();
                            partial = null;
                            if (partialOp == 0x1) onText.accept(new String(all, StandardCharsets.UTF_8)); else onBinary.accept(all);
                        }
                    }
                    case 0x1, 0x2 -> {
                        if (!fin) {
                            partial = new ByteArrayOutputStream();
                            partial.write(data);
                            partialOp = op;
                        } else if (op == 0x1) {
                            onText.accept(new String(data, StandardCharsets.UTF_8));
                        } else {
                            onBinary.accept(data);
                        }
                    }
                    default -> throw new IOException("bad opcode");
                }
            }
        }
    }
}
