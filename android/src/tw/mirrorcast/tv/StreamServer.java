package tw.mirrorcast.tv;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Dual-mode streaming server on :8790:
 *  - HTTP/1.1 live 192-byte M2TS for Samsung DLNA (DLNA.ORG_OP=00 + Accept-Ranges: none)
 *  - RFC 6455 WebSocket live box-aligned fMP4 broadcaster for MirrorCast Receiver v2.0
 */
public final class StreamServer {
    public static final long FAKE_SIZE = 1_900_000_000L;
    public static final String FAKE_DURATION = "0:36:00.000";
    public static final String DLNA_FLAGS = "DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01500000000000000000000000000000";
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int MAX_RING_BYTES = 24 * 1024 * 1024;
    private static final int INITIAL_BURST_BYTES = 256 * 1024;

    public interface Logger {
        void log(String msg);
    }

    public interface WsClientListener {
        void onCountChanged(int count);
    }

    private static final class Chunk {
        final long offset;
        final byte[] data;
        final boolean isKeyBoundary;

        Chunk(long offset, byte[] data, boolean isKeyBoundary) {
            this.offset = offset;
            this.data = data;
            this.isKeyBoundary = isKeyBoundary;
        }
    }

    private static final class WsClient {
        final Socket socket;
        final OutputStream out;
        final Object sendLock = new Object();
        volatile boolean readyForFrags = false;
        volatile boolean closed = false;

        WsClient(Socket socket) throws IOException {
            this.socket = socket;
            this.out = socket.getOutputStream();
        }

        boolean sendFrame(int opcode, byte[] payload) {
            synchronized (sendLock) {
                if (closed) return false;
                try {
                    int n = payload.length;
                    out.write(0x80 | (opcode & 0x0F));
                    if (n < 126) {
                        out.write(n);
                    } else if (n < 65536) {
                        out.write(126);
                        out.write((n >> 8) & 0xFF);
                        out.write(n & 0xFF);
                    } else {
                        out.write(127);
                        for (int shift = 56; shift >= 0; shift -= 8) {
                            out.write((int) (((long) n >>> shift) & 0xFF));
                        }
                    }
                    if (n > 0) out.write(payload);
                    out.flush();
                    return true;
                } catch (IOException e) {
                    closed = true;
                    return false;
                }
            }
        }

        void closeQuietly() {
            closed = true;
            try { socket.close(); } catch (IOException ignored) { }
        }
    }

    private final int port;
    private final Logger logger;
    private final Object lock = new Object();
    private final ArrayDeque<Chunk> ring = new ArrayDeque<>();
    private int ringBytes = 0;
    private long producedTotal = 0;

    private final CopyOnWriteArrayList<WsClient> wsClients = new CopyOnWriteArrayList<>();
    private volatile byte[] wsInitSegment = null;
    private volatile String wsHelloJson = null;
    private volatile String wsPingJson = null;
    private volatile WsClientListener wsClientListener = null;

    private volatile boolean running = false;
    private ServerSocket serverSocket;

    public StreamServer(int port, Logger logger) {
        this.port = port;
        this.logger = logger;
    }

    public void setWsClientListener(WsClientListener listener) {
        this.wsClientListener = listener;
    }

    public void setWsHello(String json) {
        this.wsHelloJson = json;
    }

    public void setWsPing(String json) {
        this.wsPingJson = json;
    }

    public void pushWsSegment(byte[] seg, boolean isInit) {
        if (seg == null || seg.length == 0) return;
        if (isInit) {
            wsInitSegment = seg.clone();
            String hello = wsHelloJson;
            byte[] helloBytes = hello != null ? hello.getBytes(StandardCharsets.UTF_8) : null;
            for (WsClient c : wsClients) {
                if (!c.readyForFrags) {
                    boolean ok = true;
                    if (helloBytes != null) ok = c.sendFrame(0x1, helloBytes);
                    if (ok) ok = c.sendFrame(0x2, wsInitSegment);
                    if (ok) c.readyForFrags = true;
                    else removeWsClient(c);
                }
            }
        } else {
            for (WsClient c : wsClients) {
                if (c.readyForFrags && !c.sendFrame(0x2, seg)) {
                    removeWsClient(c);
                }
            }
        }
    }

    private void removeWsClient(WsClient c) {
        if (wsClients.remove(c)) {
            c.closeQuietly();
            int n = wsClients.size();
            logger.log("電視接收器已斷線（剩餘 " + n + " 台）");
            WsClientListener l = wsClientListener;
            if (l != null) l.onCountChanged(n);
        }
    }

    public void push(byte[] data, boolean isKeyBoundary) {
        if (data == null || data.length == 0) return;
        synchronized (lock) {
            ring.addLast(new Chunk(producedTotal, data.clone(), isKeyBoundary));
            producedTotal += data.length;
            ringBytes += data.length;
            while (ringBytes > MAX_RING_BYTES && ring.size() > 1) {
                Chunk old = ring.removeFirst();
                ringBytes -= old.data.length;
            }
            lock.notifyAll();
        }
    }

    public long totalBytes() {
        synchronized (lock) {
            return producedTotal;
        }
    }

    public void start() throws IOException {
        running = true;
        serverSocket = new ServerSocket(port);
        serverSocket.setReuseAddress(true);
        Thread t = new Thread(this::acceptLoop, "MirrorCast-HTTP");
        t.setDaemon(true);
        t.start();
    }

    public void stop() {
        running = false;
        synchronized (lock) {
            lock.notifyAll();
        }
        for (WsClient c : wsClients) {
            c.closeQuietly();
        }
        wsClients.clear();
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) { }
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket client = serverSocket.accept();
                client.setTcpNoDelay(true);
                client.setSoTimeout(15000);
                Thread t = new Thread(() -> serve(client), "MirrorCast-Client");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (running) logger.log("HTTP accept error: " + e.getMessage());
            }
        }
    }

    private void serve(Socket socket) {
        try {
            BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            String reqLine = reader.readLine();
            if (reqLine == null) {
                socket.close();
                return;
            }
            String wsKey = null;
            boolean isWsUpgrade = false;
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String name = line.substring(0, colon).trim().toLowerCase();
                    String val = line.substring(colon + 1).trim();
                    if ("upgrade".equals(name) && "websocket".equalsIgnoreCase(val)) {
                        isWsUpgrade = true;
                    } else if ("sec-websocket-key".equals(name)) {
                        wsKey = val;
                    }
                }
            }
            if (isWsUpgrade && wsKey != null) {
                serveWebSocket(socket, wsKey);
                return;
            }
            if (reqLine.startsWith("GET /mc-ping") || reqLine.startsWith("OPTIONS /mc-ping")) {
                servePing(socket, reqLine.startsWith("GET "));
                return;
            }
            serveDlnaHttp(socket, reqLine);
        } catch (IOException ignored) {
            try { socket.close(); } catch (IOException ignored2) { }
        }
    }

    private void serveWebSocket(Socket socket, String wsKey) throws IOException {
        try {
            socket.setSoTimeout(0); // keep idle WS connection open
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest((wsKey + WS_GUID).getBytes(StandardCharsets.US_ASCII));
            String accept = Base64.getEncoder().encodeToString(digest);
            String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
            OutputStream os = socket.getOutputStream();
            os.write(resp.getBytes(StandardCharsets.US_ASCII));
            os.flush();
        } catch (Exception e) {
            socket.close();
            return;
        }

        WsClient client = new WsClient(socket);
        wsClients.add(client);
        int count = wsClients.size();
        logger.log("電視接收器已連線（共 " + count + " 台）");
        WsClientListener l = wsClientListener;
        if (l != null) l.onCountChanged(count);

        byte[] cachedInit = wsInitSegment;
        if (cachedInit != null) {
            boolean ok = true;
            String hello = wsHelloJson;
            if (hello != null) ok = client.sendFrame(0x1, hello.getBytes(StandardCharsets.UTF_8));
            if (ok) ok = client.sendFrame(0x2, cachedInit);
            if (ok) client.readyForFrags = true;
            else {
                removeWsClient(client);
                return;
            }
        }

        // Read loop to handle Ping/Pong & detect Close/EOF.
        try {
            InputStream in = socket.getInputStream();
            byte[] hdr = new byte[2];
            while (running && !client.closed) {
                if (!readExact(in, hdr, 2)) break;
                int opcode = hdr[0] & 0x0F;
                boolean masked = (hdr[1] & 0x80) != 0;
                long len = hdr[1] & 0x7F;
                if (len == 126) {
                    byte[] ext = new byte[2];
                    if (!readExact(in, ext, 2)) break;
                    len = ((ext[0] & 0xFF) << 8) | (ext[1] & 0xFF);
                } else if (len == 127) {
                    byte[] ext = new byte[8];
                    if (!readExact(in, ext, 8)) break;
                    len = 0;
                    for (byte b : ext) len = (len << 8) | (b & 0xFF);
                }
                byte[] mask = new byte[4];
                if (masked && !readExact(in, mask, 4)) break;
                if (len > 1024 * 1024) break;
                byte[] payload = new byte[(int) len];
                if (len > 0 && !readExact(in, payload, (int) len)) break;
                if (masked) {
                    for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
                }
                if (opcode == 0x8) {
                    client.sendFrame(0x8, new byte[0]);
                    break;
                } else if (opcode == 0x9) {
                    client.sendFrame(0xA, payload);
                }
            }
        } catch (IOException ignored) {
        } finally {
            removeWsClient(client);
        }
    }

    private static boolean readExact(InputStream in, byte[] buf, int count) throws IOException {
        int off = 0;
        while (off < count) {
            int n = in.read(buf, off, count - off);
            if (n <= 0) return false;
            off += n;
        }
        return true;
    }

    private void servePing(Socket socket, boolean sendBody) {
        try (Socket s = socket) {
            OutputStream os = s.getOutputStream();
            String ping = wsPingJson;
            if (ping == null) {
                String notFound = "HTTP/1.1 404 Not Found\r\n"
                        + "Access-Control-Allow-Origin: *\r\n"
                        + "Content-Length: 0\r\n"
                        + "Connection: close\r\n\r\n";
                os.write(notFound.getBytes(StandardCharsets.US_ASCII));
                os.flush();
                return;
            }
            byte[] body = ping.getBytes(StandardCharsets.UTF_8);
            String header = "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: application/json; charset=utf-8\r\n"
                    + "Access-Control-Allow-Origin: *\r\n"
                    + "Access-Control-Allow-Methods: GET, OPTIONS\r\n"
                    + "Cache-Control: no-store\r\n"
                    + "Content-Length: " + body.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            os.write(header.getBytes(StandardCharsets.US_ASCII));
            if (sendBody) os.write(body);
            os.flush();
        } catch (IOException ignored) { }
    }

    private void serveDlnaHttp(Socket socket, String reqLine) {
        try (Socket s = socket) {
            boolean isHead = reqLine.toUpperCase().startsWith("HEAD");
            if (!isHead && !reqLine.toUpperCase().startsWith("GET")) return;

            String header = "HTTP/1.1 200 OK\r\n"
                    + "Content-Length: " + FAKE_SIZE + "\r\n"
                    + "Content-Type: video/vnd.dlna.mpeg-tts\r\n"
                    + "Accept-Ranges: none\r\n"
                    + "transferMode.dlna.org: Streaming\r\n"
                    + "contentFeatures.dlna.org: http-get:*:video/vnd.dlna.mpeg-tts:" + DLNA_FLAGS + "\r\n"
                    + "Connection: close\r\n\r\n";
            OutputStream os = s.getOutputStream();
            os.write(header.getBytes(StandardCharsets.US_ASCII));
            os.flush();
            if (isHead) return;

            logger.log("電視已連線：" + reqLine);

            long pos;
            synchronized (lock) {
                long target = Math.max(0, producedTotal - INITIAL_BURST_BYTES);
                Chunk bestKey = null;
                for (Chunk c : ring) {
                    if (c.isKeyBoundary) {
                        if (c.offset <= producedTotal - 64 * 1024 || bestKey == null) {
                            bestKey = c;
                        }
                    }
                }
                if (bestKey != null && bestKey.offset >= Math.max(0, producedTotal - 2 * 1024 * 1024)) {
                    pos = bestKey.offset;
                } else {
                    pos = ring.isEmpty() ? producedTotal : Math.max(ring.getFirst().offset, target);
                }
            }

            while (running) {
                List<byte[]> toSend = new ArrayList<>();
                synchronized (lock) {
                    while (producedTotal <= pos && running) {
                        try {
                            lock.wait(1000);
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                    if (!running) return;
                    if (!ring.isEmpty() && pos < ring.getFirst().offset) {
                        pos = ring.getFirst().offset;
                    }
                    for (Chunk c : ring) {
                        if (c.offset + c.data.length > pos) {
                            if (c.offset >= pos) {
                                toSend.add(c.data);
                            } else {
                                int skip = (int) (pos - c.offset);
                                byte[] slice = new byte[c.data.length - skip];
                                System.arraycopy(c.data, skip, slice, 0, slice.length);
                                toSend.add(slice);
                            }
                        }
                    }
                    pos = producedTotal;
                }
                for (byte[] b : toSend) {
                    os.write(b);
                }
                os.flush();
            }
        } catch (IOException ignored) {
            logger.log("電視連線中斷");
        }
    }
}
