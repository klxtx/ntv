package xiao.bu.tv;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Phase-2 DLNA cast relay: exposes the currently playing stream as a plain
 * LAN HTTP URL that any DLNA TV can pull without auth headers or a P2P engine.
 *
 * <p>Problem it solves. DLNA is "push a URL, TV pulls it itself". Two sources
 * cannot be pushed directly:
 * <ol>
 *   <li>P2P channels live on {@code http://127.0.0.1:9101/<guid>.ts} — a TV
 *       reading that URL would pull its own loopback, not ours.</li>
 *   <li>Auth HTTP/HLS sources need Referer/UA/Cookie headers; a TV's bare GET
 *       gets a 403.</li>
 * </ol>
 *
 * <p>This relay listens on {@code 0.0.0.0:9202} and hands the TV
 * {@code http://<our-lan-ip>:9202/cast.ts}. Internally it pulls the real
 * upstream with the right headers and
 * broadcasts raw bytes to every connected TV. Because the LAN URL never
 * changes, a channel switch only needs to re-arm the upstream + re-Play with a
 * nonce — the TV keeps pulling the same URL and transparently receives the new
 * stream.
 *
 * <p>All blocking work runs on dedicated daemon threads.
 */
final class CastRelay {
    private static final String TAG = "CastRelay";

    /** TV-facing endpoint, bound to all interfaces so the LAN can reach it. */
    static final int PORT = 9202;
    private static final String PATH = "/cast.ts";

    private static final long STALL_MS = 10000L;
    private static final int QUEUE_CHUNKS = 48;
    private static final int CONNECT_TIMEOUT = 6000;
    private static final int READ_TIMEOUT = 5000;

    private static final byte[] HEAD_END = {'\r', '\n', '\r', '\n'};
    private static final byte[] CLIENT_HEAD = ("HTTP/1.1 200 OK\r\n"
            + "Accept-Ranges: bytes\r\n"
            + "Cache-Control: no-cache\r\n"
            + "Content-Type: video/mp2t\r\n"
            + "Connection: close\r\n"
            + "\r\n").getBytes();

    private static volatile CastRelay sInstance;

    static CastRelay get() {
        CastRelay local = sInstance;
        if (local == null) {
            synchronized (CastRelay.class) {
                local = sInstance;
                if (local == null) {
                    local = new CastRelay();
                    sInstance = local;
                }
            }
        }
        return local;
    }

    /** Upstream being pulled right now. Guarded by {@link #upstreamLock}. */
    private final Object upstreamLock = new Object();
    private volatile String upstreamUrl = "";
    private volatile Map<String, String> upstreamHeaders = new LinkedHashMap<String, String>();
    private volatile long armSeq;              // bumped on every re-arm
    private volatile long lastByteAt;

    private ServerSocket listener;
    private Thread acceptThread;
    private Thread upstreamThread;
    private long runningArmSeq;
    private final ArrayList<Client> clients = new ArrayList<Client>();

    private CastRelay() { }

    // --- public API -----------------------------------------------------------

    /** The URL a TV should be told to pull. */
    String tvUrl(String lanIp) {
        return "http://" + lanIp + ":" + PORT + PATH;
    }

    /**
     * Points the relay at an upstream and (re)starts pulling. Safe to call from
     * any thread; a channel switch simply bumps {@link #armSeq} so the upstream
     * loop drops its old connection and re-opens against the new source.
     *
     * @param url     real HTTP(S) URL, or a local 127.0.0.1:9101 relay URL
     * @param headers IJK-style "Name: value\r\n..." block, may be null
     */
    void arm(String url, String headers) {
        Map<String, String> parsed = parseHeaders(headers);
        synchronized (upstreamLock) {
            this.upstreamUrl = url == null ? "" : url;
            this.upstreamHeaders = parsed;
            this.armSeq++;
            this.lastByteAt = System.currentTimeMillis();
            upstreamLock.notifyAll();
        }
        Log.i(TAG, "arm seq=" + armSeq + " url=" + mask(url)
                + " headers=" + parsed.size());
    }

    /** Stop pulling and drop all TV clients. */
    void disarm() {
        synchronized (upstreamLock) {
            this.upstreamUrl = "";
            this.upstreamHeaders = new LinkedHashMap<String, String>();
            this.armSeq++;
            upstreamLock.notifyAll();
        }
        dropAllClients();
    }

    boolean isArmed() {
        return upstreamUrl != null && upstreamUrl.length() > 0;
    }

    /** Blocks until at least one byte is relayed, or the timeout elapses. */
    boolean awaitFirstByte(long timeoutMs) {
        long base = armSeq;
        long start = lastByteAt;
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            synchronized (upstreamLock) {
                if (armSeq != base || lastByteAt > start) return true;
                try {
                    upstreamLock.wait(150L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return false;
    }

    // --- listener -------------------------------------------------------------

    private void ensureListener() {
        if (listener != null && !listener.isClosed()) return;
        synchronized (this) {
            if (listener != null && !listener.isClosed()) return;
            try {
                ServerSocket socket = new ServerSocket();
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress(InetAddress.getByName("0.0.0.0"), PORT), 8);
                listener = socket;
                Thread accept = new Thread(new Runnable() {
                    @Override public void run() { acceptLoop(); }
                }, "cast-relay-accept");
                accept.setDaemon(true);
                accept.start();
                Log.i(TAG, "listening on 0.0.0.0:" + PORT);
            } catch (IOException error) {
                Log.w(TAG, "bind failed: " + error);
                return;
            }
            if (upstreamThread == null) {
                upstreamThread = new Thread(new Runnable() {
                    @Override public void run() { upstreamLoop(); }
                }, "cast-relay-upstream");
                upstreamThread.setDaemon(true);
                upstreamThread.start();
            }
        }
    }

    private void acceptLoop() {
        while (true) {
            final Socket tv;
            try {
                tv = listener.accept();
            } catch (IOException error) {
                Log.w(TAG, "accept ended: " + error);
                return;
            }
            Thread thread = new Thread(new Runnable() {
                @Override public void run() { serveTv(tv); }
            }, "cast-relay-client");
            thread.setDaemon(true);
            thread.start();
        }
    }

    private void serveTv(Socket tv) {
        Client client = null;
        try {
            tv.setTcpNoDelay(true);
            if (!readRequestHead(tv)) {
                closeQuietly(tv);
                return;
            }
            // No arm yet: still attach, TV will just wait for first bytes.
            OutputStream out = tv.getOutputStream();
            out.write(CLIENT_HEAD);
            out.flush();
            client = new Client(tv, out);
            synchronized (clients) { clients.add(client); }
            Log.i(TAG, "TV attached (" + clients.size() + " total)");
            client.pump();
        } catch (Throwable error) {
            Log.w(TAG, "TV client error: " + error);
        } finally {
            if (client != null) client.close();
            synchronized (clients) { clients.remove(client); }
        }
    }

    private static boolean readRequestHead(Socket tv) throws IOException {
        tv.setSoTimeout(6000);
        InputStream in = tv.getInputStream();
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        while (head.size() < 8192) {
            int n = in.read(buf);
            if (n < 0) return false;
            head.write(buf, 0, n);
            if (indexOf(head.toByteArray(), HEAD_END) >= 0) return true;
        }
        return false;
    }

    // --- upstream -------------------------------------------------------------

    private void upstreamLoop() {
        long backoff = 700L;
        while (true) {
            long seq = armSeq;
            String url = upstreamUrl;
            if (url == null || url.length() == 0) {
                waitForArm(seq);
                continue;
            }
            runningArmSeq = seq;
            Map<String, String> headers = upstreamHeaders;
            boolean clean = false;
            try {
                pullOnce(url, headers, seq);
                clean = true;
            } catch (Throwable error) {
                Log.w(TAG, "upstream error seq=" + seq + ": " + error);
            }
            if (armSeq != seq) {
                // Re-armed mid-stream: loop immediately against the new source.
                backoff = 300L;
                continue;
            }
            if (!clean) sleep(backoff);
            backoff = Math.min(backoff * 2L, 4000L);
        }
    }

    private void waitForArm(long seq) {
        synchronized (upstreamLock) {
            while (armSeq == seq && (upstreamUrl == null || upstreamUrl.length() == 0)) {
                try {
                    upstreamLock.wait(300L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /** Opens one HTTP(S) upstream and streams its body to all TV clients. */
    private void pullOnce(String url, Map<String, String> headers, long seq) throws IOException {
        HttpURLConnection connection = null;
        InputStream in = null;
        try {
            connection = (HttpURLConnection) new URL(url).openConnection();
            connection.setConnectTimeout(CONNECT_TIMEOUT);
            connection.setReadTimeout(READ_TIMEOUT);
            connection.setRequestMethod("GET");
            connection.setInstanceFollowRedirects(true);
            connection.setRequestProperty("Accept", "*/*");
            connection.setRequestProperty("User-Agent", "Lavf/58.29.100");
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                connection.setRequestProperty(entry.getKey(), entry.getValue());
            }
            connection.setRequestProperty("Range", "bytes=0-");
            connection.connect();
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("upstream HTTP " + code);
            }
            in = connection.getInputStream();
            byte[] buf = new byte[65536];
            while (armSeq == seq) {
                int n;
                try {
                    n = in.read(buf);
                } catch (java.net.SocketTimeoutException idle) {
                    if (System.currentTimeMillis() - lastByteAt > STALL_MS) {
                        throw new IOException("upstream stalled");
                    }
                    continue;
                }
                if (n < 0) throw new IOException("upstream EOF");
                if (n > 0) {
                    lastByteAt = System.currentTimeMillis();
                    byte[] chunk = new byte[n];
                    System.arraycopy(buf, 0, chunk, 0, n);
                    broadcast(chunk);
                    synchronized (upstreamLock) { upstreamLock.notifyAll(); }
                }
            }
        } finally {
            if (in != null) {
                try { in.close(); } catch (Throwable ignored) { }
            }
            if (connection != null) connection.disconnect();
        }
    }

    private void broadcast(byte[] chunk) {
        synchronized (clients) {
            for (int i = clients.size() - 1; i >= 0; i--) {
                Client client = clients.get(i);
                if (!client.offer(chunk)) {
                    clients.remove(i);
                    client.close();
                    Log.i(TAG, "TV dropped (slow)");
                }
            }
        }
    }

    private void dropAllClients() {
        synchronized (clients) {
            for (Client client : clients) client.close();
            clients.clear();
        }
    }

    // --- helpers --------------------------------------------------------------

    public void ensureStarted() {
        ensureListener();
    }

    /** Parse IJK "Name: value\r\n..." header block into a case-preserved map. */
    static Map<String, String> parseHeaders(String block) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        if (block == null || block.length() == 0) return out;
        String[] lines = block.split("\\r?\\n");
        for (String line : lines) {
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String name = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            if (name.length() > 0 && value.length() > 0) out.put(name, value);
        }
        return out;
    }

    private static String mask(String url) {
        if (url == null) return "";
        return url.length() > 90 ? url.substring(0, 90) + "…" : url;
    }

    private static int indexOf(byte[] data, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= data.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (data[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (Throwable ignored) { }
    }

    /** One connected TV, drained by its own writer thread. */
    private static final class Client {
        private final Socket socket;
        private final OutputStream out;
        private volatile boolean alive = true;
        private final LinkedBlockingQueue<byte[]> queue =
                new LinkedBlockingQueue<byte[]>(QUEUE_CHUNKS);

        Client(Socket socket, OutputStream out) {
            this.socket = socket;
            this.out = out;
        }

        boolean offer(byte[] chunk) {
            return alive && queue.offer(chunk);
        }

        void pump() {
            try {
                while (alive) {
                    byte[] chunk = queue.poll(1L, TimeUnit.SECONDS);
                    if (chunk == null) continue;
                    out.write(chunk);
                    out.flush();
                }
            } catch (Throwable ignored) {
            } finally {
                close();
            }
        }

        void close() {
            alive = false;
            closeQuietly(socket);
        }
    }
}
