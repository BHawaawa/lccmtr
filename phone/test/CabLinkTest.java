package cn.lccmtr.client.phone;

import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** Local integration test: real discovery packets, pairing and encrypted control frames. */
public final class CabLinkTest {
    private static final String VERSION = "0.0.1";
    private static final String HUD = "{\"mode\":\"手动调车\"}";
    private static final String INPUT = "7:notch:3";
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
    private static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + 3_000_000_000L;
        while (!condition.getAsBoolean()) {
            check(System.nanoTime() < deadline, "Timed out");
            Thread.sleep(10);
        }
    }
    private static void discover(InetSocketAddress address) throws Exception {
        try (DatagramSocket udp = new DatagramSocket()) {
            udp.setSoTimeout(150);
            byte[] query = CabLink.DISCOVER.getBytes(StandardCharsets.UTF_8);
            for (int i = 0; i < 20; i++) {
                udp.send(new DatagramPacket(query, query.length, address));
                DatagramPacket reply = new DatagramPacket(new byte[80], 80);
                try { udp.receive(reply); } catch (SocketTimeoutException timeout) { continue; }
                check(reply.getSocketAddress().equals(address), "Wrong discovery address");
                check(new String(reply.getData(), 0, reply.getLength(), StandardCharsets.UTF_8)
                        .equals(CabLink.HELLO + VERSION), "Discovery version");
                return;
            }
            throw new AssertionError("No discovery response");
        }
    }
    private static CabLink pair(CabServer server, Socket socket, InetSocketAddress address) throws Exception {
        socket.connect(address, 2000);
        CabLink link = new CabLink(socket, false);
        link.send(CabLink.HELLO + VERSION);
        check(link.receive(80).equals("PAIR"), "Missing pairing challenge");
        await(() -> link.code.equals(server.pending()));
        for (String bad : new String[]{"", " 1234567", " abcdefgh", " 1234 5678", " " + link.code + " 0"}) {
            check(CabCommands.handle("lccmtr bind" + bad, server).startsWith("用法") && !server.connected(), "Invalid format accepted");
        }
        String wrong = (link.code.startsWith("0") ? "1" : "0") + link.code.substring(1);
        check(CabCommands.handle("lccmtr bind " + wrong, server).contains("不正确") && !server.connected(), "Wrong code accepted");
        link.send(INPUT);
        check(link.receive(128).contains("waiting"), "HUD leaked before approval");
        String bind = "lccmtr bind " + link.code;
        check(CabCommands.handle(bind, server).startsWith("手机驾驶台已绑定"), "Correct code rejected");
        check(CabCommands.handle(bind, server).contains("请先输入"), "Duplicate bind accepted");
        check(!server.approve(link.code), "Code reused while connected");
        check(server.connected() && server.pending() == null && server.poll() == null, "Approval boundary");
        server.publish(HUD);
        link.send("");
        check(HUD.equals(link.receive(128)), "HUD mismatch");
        return link;
    }
    public static void main(String[] args) throws Exception {
        int port;
        try (ServerSocket ephemeral = new ServerSocket(0)) { port = ephemeral.getLocalPort(); }
        InetSocketAddress address = new InetSocketAddress("127.0.0.1", port);
        AtomicReference<String> error = new AtomicReference<>();
        try (CabServer server = new CabServer(VERSION, port, error::set)) {
            discover(address);
            for (String command : new String[]{"lccmtr", "lccmtr shunt 1 station", "lccmtr dispatch", "lccmtr binding", "other bind"}) {
                check(CabCommands.handle(command, server) == null, "Intercepted " + command);
            }
            check(CabCommands.handle("lccuc_mtr bind 01234567", server) != null, "Legacy alias forwarded");
            check(CabCommands.handle("lccmtr bind 01234567", null) != null, "Code forwarded when disabled");
            check(CabCommands.handle("lccmtr bind 01234567", server).contains("没有等待"), "Missing phone check");
            try (Socket socket = new Socket()) {
                socket.connect(address, 2000);
                CabLink wrong = new CabLink(socket, false);
                wrong.send(CabLink.HELLO + "0.0.2");
                check(wrong.receive(80).equals("VERSION " + VERSION), "Version updated without re-pairing");
            }
            try (Socket socket = new Socket()) {
                CabLink link = pair(server, socket, address);
                link.send(INPUT);
                check(HUD.equals(link.receive(128)) && INPUT.equals(server.poll()), "Command not delivered");
                link.send(INPUT);
                link.receive(128);
                Thread.sleep(550);
                check(server.poll() == null, "Expired input survived");
                link.send(INPUT);
                link.receive(128);
                check(CabCommands.handle("lccmtr unbind", server).contains("已断开"), "Unbind failed");
                check(!server.connected() && server.poll() == null, "Input survived disconnect");
            }
            try (Socket socket = new Socket()) {
                CabLink link = pair(server, socket, address);
                Thread.sleep(1600);
                link.send(INPUT);
                try { link.receive(128); throw new AssertionError("Frozen HUD still live"); }
                catch (SocketTimeoutException timeout) { throw timeout; }
                catch (IOException disconnected) { /* game stopped publishing */ }
                await(() -> !server.connected());
            }
            discover(address);
            check(error.get() == null, error.get());
        }
        System.out.println("Cab link integration passed");
    }
}
