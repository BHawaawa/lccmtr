package cn.lccmtr.cab;

import android.app.Activity;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.webkit.*;
import cn.lccmtr.client.phone.CabLink;
import org.json.JSONObject;

import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

public final class CabActivity extends Activity {
    private static final String ROOT = "https://cab.invalid/";
    private WebView view;
    private String version;
    private volatile boolean active;
    private volatile Connection connection;
    private volatile DatagramSocket scanner;
    private volatile Thread discovery;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        try { version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
        catch (android.content.pm.PackageManager.NameNotFoundException e) { throw new IllegalStateException(e); }
        view = new WebView(this);
        view.setBackgroundColor(0xff121519);
        view.setKeepScreenOn(true);
        view.getSettings().setJavaScriptEnabled(true);
        view.getSettings().setAllowFileAccess(false);
        view.getSettings().setAllowContentAccess(false);
        // No remote pages, frames, file URLs or network resources have access to the native bridge.
        view.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView w, WebResourceRequest r) { return true; }
            @Override public WebResourceResponse shouldInterceptRequest(WebView w, WebResourceRequest r) {
                String url = r.getUrl().toString();
                if (url.startsWith(ROOT)) {
                    String name = url.substring(ROOT.length());
                    if (name.matches("[a-z0-9_]+\\.(html|js|css|ttf|png)")) {
                        String type = name.endsWith("js") ? "application/javascript" : name.endsWith("css") ? "text/css" :
                                name.endsWith("png") ? "image/png" : name.endsWith("ttf") ? "font/ttf" : "text/html";
                        try { return new WebResourceResponse(type, "UTF-8", getAssets().open(name)); }
                        catch (IOException ignored) { }
                    }
                }
                return new WebResourceResponse("text/plain", "UTF-8", null);
            }
        });
        view.addJavascriptInterface(new Bridge(), "AndroidCab");
        setContentView(view);
        view.loadUrl(ROOT + "index.html");
    }

    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) view.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @Override protected void onResume() {
        super.onResume();
        active = true;
        discovery = new Thread(this::discover, "cab-discovery");
        discovery.start();
    }

    @Override protected void onPause() {
        active = false;
        discovery = null;
        DatagramSocket udp = scanner;
        if (udp != null) udp.close();
        disconnect("");
        super.onPause();
    }

    @Override protected void onDestroy() {
        view.destroy();
        super.onDestroy();
    }

    private void emit(String event, String value) {
        view.evaluateJavascript("window.receiveCab && receiveCab(" + JSONObject.quote(event) + "," + JSONObject.quote(value) + ")", null);
    }

    private void disconnect(String reason) {
        Connection old = connection;
        connection = null;
        if (old != null) {
            try { old.socket.close(); } catch (IOException ignored) { }
            emit("offline", reason);
        }
    }

    private void discover() {
        while (Thread.currentThread() == discovery) {
            try (DatagramSocket udp = new DatagramSocket()) {
                scanner = udp;
                udp.setBroadcast(true);
                udp.setSoTimeout(500);
                byte[] query = CabLink.DISCOVER.getBytes(StandardCharsets.UTF_8);
                while (Thread.currentThread() == discovery && !udp.isClosed()) {
                    if (connection != null) { SystemClock.sleep(500); continue; }
                    java.util.Set<InetAddress> targets = new java.util.HashSet<>();
                    targets.add(InetAddress.getByName("255.255.255.255"));
                    try {
                        var interfaces = NetworkInterface.getNetworkInterfaces();
                        if (interfaces != null) for (NetworkInterface nic : Collections.list(interfaces)) {
                            for (InterfaceAddress address : nic.getInterfaceAddresses()) {
                                if (address.getBroadcast() != null && CabLink.local(address.getAddress())) targets.add(address.getBroadcast());
                            }
                        }
                    } catch (SocketException | SecurityException ignored) { /* Still try limited broadcast. */ }
                    for (InetAddress target : targets) {
                        try { udp.send(new DatagramPacket(query, query.length, target, CabLink.PORT)); }
                        catch (IOException ignored) { }
                    }
                    long until = SystemClock.elapsedRealtime() + 2200;
                    while (active && connection == null && SystemClock.elapsedRealtime() < until) {
                        DatagramPacket packet = new DatagramPacket(new byte[80], 80);
                        try { udp.receive(packet); } catch (SocketTimeoutException ignored) { continue; }
                        String text = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8);
                        if (packet.getPort() == CabLink.PORT && CabLink.local(packet.getAddress()) && text.startsWith(CabLink.HELLO)) {
                            String host = packet.getAddress().getHostAddress() + " " + text.substring(CabLink.HELLO.length());
                            runOnUiThread(() -> { if (active && connection == null) emit("host", host); });
                        }
                    }
                }
            } catch (IOException | SecurityException e) {
                if (active) SystemClock.sleep(2000);
            }
        }
    }

    public final class Bridge {
        @JavascriptInterface public String version() { return version; }
        @JavascriptInterface public void connect(String ip) {
            runOnUiThread(() -> {
                if (!active || connection != null) return;
                connection = new Connection(ip);
                new Thread(connection, "cab-link").start();
            });
        }
        @JavascriptInterface public void cancel() { runOnUiThread(() -> disconnect("")); }
        @JavascriptInterface public void command(String text) {
            Connection current = connection;
            if (current == null || text.length() > 128) return;
            if (text.contains(":notch:")) current.queue.removeIf(item -> item.text.contains(":notch:"));
            current.queue.offer(new Input(text));
        }
    }

    private static final class Input {
        final String text;
        final long time = SystemClock.elapsedRealtime();
        Input(String text) { this.text = text; }
    }

    private final class Connection implements Runnable {
        final Socket socket = new Socket(Proxy.NO_PROXY);
        final ArrayBlockingQueue<Input> queue = new ArrayBlockingQueue<>(8);
        final String ip;
        Connection(String ip) { this.ip = ip; }
        void post(String event, String data) {
            runOnUiThread(() -> { if (connection == this) emit(event, data); });
        }
        @Override public void run() {
            String reason = "连接已断开，请检查同一 Wi-Fi、游戏和防火墙";
            try (Socket ignored = socket) {
                if (!ip.matches("([0-9]{1,3}\\.){3}[0-9]{1,3}")) throw new IOException();
                InetAddress address = InetAddress.getByName(ip);
                if (!CabLink.local(address)) throw new IOException();
                socket.connect(new InetSocketAddress(address, CabLink.PORT), 3000);
                CabLink link = new CabLink(socket, false);
                link.send(CabLink.HELLO + version);
                String hello = link.receive(80);
                if (hello.startsWith("VERSION ")) { reason = "版本不一致，电脑版为 " + hello.substring(8); return; }
                if (!hello.equals("PAIR")) return;
                post("pair", link.code);
                while (active && connection == this) {
                    Input input = queue.poll(100, TimeUnit.MILLISECONDS);
                    link.send(input == null || SystemClock.elapsedRealtime() - input.time > 450 ? "" : input.text);
                    String frame = link.receive(262144);
                    if (!new JSONObject(frame).optBoolean("waiting")) post("frame", frame);
                }
            } catch (Exception ignored) {
                // A broken, incompatible or unauthenticated connection never replays input.
            } finally {
                String message = reason;
                runOnUiThread(() -> { if (connection == this) disconnect(message); });
            }
        }
    }
}
