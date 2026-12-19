package cn.lccmtr.client.phone;

import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.function.Consumer;

/** One local driver per game client. Network threads never access game objects. */
public final class CabServer implements AutoCloseable {
    private static final String WAIT = "{\"waiting\":true}";
    private final String version;
    private final Consumer<String> error;
    private final int port;
    private volatile ServerSocket listener;
    private volatile DatagramSocket discovery;
    private volatile Session session;
    private volatile boolean closed;

    private static final class Session {
        final Socket socket;
        final ArrayBlockingQueue<Input> commands = new ArrayBlockingQueue<>(8);
        volatile long lastSeen = now(), lastPublished, bindDeadline;
        volatile String code, frame = WAIT;
        volatile boolean approved;
        Session(Socket socket) { this.socket = socket; }
        void stop() {
            approved = false;
            try { socket.close(); } catch (IOException ignored) { }
        }
    }
    private record Input(String text, long time) { }
    private static long now() { return System.nanoTime() / 1_000_000; }

    public CabServer(String version, int port, Consumer<String> error) {
        this.version = version;
        this.error = error;
        this.port = port;
        start("TCP", this::listen);
    }

    private static void start(String name, Runnable runnable) {
        Thread thread = new Thread(runnable, "LCCMTR phone " + name);
        thread.setDaemon(true);
        thread.start();
    }

    private void listen() {
        try (ServerSocket tcp = new ServerSocket()) {
            listener = tcp;
            if (closed) return;
            tcp.setReuseAddress(true);
            tcp.bind(new InetSocketAddress("0.0.0.0", port), 2);
            start("UDP", this::discover);
            while (!closed) {
                try (Socket socket = tcp.accept()) {
                    if (closed || !CabLink.local(socket.getInetAddress())) continue;
                    Session client = new Session(socket);
                    session = client;
                    try { serve(client); }
                    catch (IOException | GeneralSecurityException | RuntimeException ignored) { /* Timeout, bad frame or disconnect. */ }
                    finally { client.stop(); session = null; }
                }
            }
        } catch (IOException e) {
            if (!closed) error.accept("手机驾驶 TCP " + port + " 不可用：" + e.getMessage());
        }
    }

    private void discover() {
        try (DatagramSocket udp = new DatagramSocket(null)) {
            discovery = udp;
            if (closed) return;
            udp.bind(new InetSocketAddress("0.0.0.0", port));
            byte[] response = (CabLink.HELLO + version).getBytes(StandardCharsets.UTF_8);
            while (!closed) {
                DatagramPacket request = new DatagramPacket(new byte[64], 64);
                udp.receive(request);
                if (session == null && CabLink.local(request.getAddress()) && CabLink.DISCOVER.equals(
                        new String(request.getData(), 0, request.getLength(), StandardCharsets.UTF_8))) {
                    udp.send(new DatagramPacket(response, response.length, request.getSocketAddress()));
                }
            }
        } catch (IOException e) {
            if (!closed) error.accept("手机自动发现 UDP " + port + " 不可用：" + e.getMessage());
        }
    }

    private void serve(Session client) throws IOException, GeneralSecurityException {
        CabLink link = new CabLink(client.socket, true);
        if (!(CabLink.HELLO + version).equals(link.receive(64))) {
            link.send("VERSION " + version);
            return;
        }
        link.send("PAIR");
        client.bindDeadline = now() + 45000;
        client.code = link.code;
        boolean sentHud = false;
        while (!closed && !client.socket.isClosed()) {
            String command = link.receive(128);
            long time = now();
            if (time - client.lastSeen > 3500 || !client.approved && time >= client.bindDeadline) return;
            client.lastSeen = time;
            // A live socket is not proof that Minecraft is still ticking.
            if (client.approved && time - client.lastPublished > 1500) return;
            if (sentHud && client.approved && !command.isEmpty() && !client.commands.offer(new Input(command, time))) return;
            String frame = client.approved ? client.frame : WAIT;
            link.send(frame);
            sentHud = !WAIT.equals(frame);
            try { Thread.sleep(35); } catch (InterruptedException e) { return; }
        }
    }

    /** Called from END_CLIENT_TICK, including when single-player is paused. */
    public void tick() {
        Session s = session;
        if (s != null && now() - s.lastSeen > 3500) s.stop();
    }

    public String pending() {
        Session s = session;
        return s == null || s.approved || s.socket.isClosed() || now() >= s.bindDeadline ? null : s.code;
    }

    public boolean connected() {
        Session s = session;
        return s != null && s.approved;
    }

    public boolean approve(String code) {
        Session s = session;
        long time = now();
        if (closed || s == null || s.approved || s.socket.isClosed() || time >= s.bindDeadline
                || time - s.lastSeen > 3500 || code == null || !code.equals(s.code)) return false;
        s.lastPublished = time;
        s.approved = true;
        return true;
    }

    public void disconnect() {
        Session s = session;
        if (s != null) s.stop();
    }

    public void publish(String frame) {
        Session s = session;
        if (s != null && s.approved) {
            s.frame = frame;
            s.lastPublished = now();
        }
    }

    public String poll() {
        Session s = session;
        if (s == null || !s.approved) return null;
        Input input;
        while ((input = s.commands.poll()) != null) if (now() - input.time < 500) return input.text;
        return null;
    }

    @Override public void close() {
        closed = true;
        disconnect();
        if (discovery != null) discovery.close();
        try { if (listener != null) listener.close(); } catch (IOException ignored) { }
    }
}
