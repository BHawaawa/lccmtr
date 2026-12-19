package cn.lccmtr.client.mtr;

import cn.lccmtr.Lccmtr;
import cn.lccmtr.client.phone.CabCommands;
import cn.lccmtr.client.phone.CabLink;
import cn.lccmtr.client.phone.CabServer;
import cn.lccmtr.mtr.MtrCommands;
import com.google.gson.Gson;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.Text;

import java.util.List;
import java.util.Set;
import java.util.function.IntConsumer;

/** Main-thread boundary between the local link, HUD and player-scoped Fabric packets. */
final class PhoneCab {
    private static final Gson JSON = new Gson();
    private static final Set<String> MODES = Set.of("手动驾驶", "手动调车", "调车冻结", "ATO运行");
    private static final Set<String> ACTIONS = Set.of("open", "close", "ato", "notch", "reverse", "line", "shunt", "confirm", "select",
            "plan-add", "plan-undo", "plan-clear", "plan-destination", "plan-confirm");
    private static CabServer server;
    private static String displayed, train = "", mode = "", status = "", tractionTrain = "";
    private static int generation, traction;
    private static long statusUntil, lastFrame;
    private static List<String> routes = List.of();
    private PhoneCab() { }

    static void register() {
        // A Fabric client command named "lccmtr" would also intercept server subcommands.
        ClientSendMessageEvents.ALLOW_COMMAND.register(command -> {
            String reply = CabCommands.handle(command, server);
            if (reply == null) return true;
            var player = MinecraftClient.getInstance().player;
            if (player != null) player.sendMessage(Text.literal(reply), false);
            return false;
        });
        if (Boolean.getBoolean("lccmtr.phone.disable")) return;
        String version = FabricLoader.getInstance().getModContainer(Lccmtr.MOD_ID).orElseThrow().getMetadata().getVersion().getFriendlyString();
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            close();
            server = new CabServer(version, CabLink.PORT, error -> {
                Lccmtr.LOGGER.warn(error);
                client.execute(() -> { if (client.player != null) client.player.sendMessage(Text.literal(error), false); });
            });
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> close());
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> close());
        ClientPlayNetworking.registerGlobalReceiver(MtrCommands.CAB, (client, handler, buffer, sender) -> {
            boolean success = buffer.readBoolean();
            String message = buffer.readString();
            client.execute(() -> {
                if (client.getNetworkHandler() != handler) return;
                feedback((success ? "" : "未执行：") + message);
                if (client.player != null) client.player.sendMessage(Text.literal(status), true);
            });
        });
    }

    private static void close() {
        if (server != null) server.close();
        server = null;
        displayed = null;
        traction = 0;
        statusUntil = 0;
        generation++;
    }

    private static long now() { return System.nanoTime() / 1_000_000; }
    private static void feedback(String text) { status = text; statusUntil = now() + 2400; }

    private static void send(String id, String action, int value, String route) {
        var packet = PacketByteBufs.create();
        packet.writeString(id);
        packet.writeString(action);
        packet.writeInt(value);
        packet.writeString(route);
        ClientPlayNetworking.send(MtrCommands.CAB, packet);
    }

    static boolean tick(MinecraftClient client) {
        if (server == null || client.player == null) return false;
        server.tick();
        String code = server.pending();
        if (code != null && (!code.equals(displayed) || client.player.age % 30 == 0)) {
            client.player.sendMessage(Text.literal("手机驾驶台请求连接 · 请输入 /lccmtr bind <手机上的8位绑定码>"), true);
        } else if (code == null && displayed != null) {
            client.player.sendMessage(Text.empty(), true);
        }
        displayed = code;
        if (!server.connected()) {
            release();
            return false;
        }
        return true;
    }

    private static void release() {
        if (traction > 0 && ClientPlayNetworking.canSend(MtrCommands.CAB)) send(tractionTrain, "release", traction, "");
        traction = 0;
    }

    private record Frame(int generation, String lock, String status, MtrDriverHud.Reading reading,
                         int limit, int doors, int side, int aspect, boolean stop, String error, String info,
                         List<MtrDriverHud.Option> options, int selected, List<MtrDriverHud.Preview> preview, MtrDriverHud.RoutePlan routePlan) { }

    static void update(String id, MtrDriverHud.Reading reading, boolean driving, int limit, int doors, int side,
                       int aspect, boolean stop, String error, String info, List<MtrDriverHud.Option> options,
                       int selected, List<MtrDriverHud.Preview> preview, MtrDriverHud.RoutePlan routePlan, IntConsumer select) {
        String lock = !ClientPlayNetworking.canSend(MtrCommands.CAB) ? "请在服务器安装同版本 LCCMTR"
                : reading == null || id.isEmpty() ? "请持驾驶钥匙进入允许手动驾驶的列车"
                : !reading.canControl() ? "当前列车仅可查看仪表"
                : !driving ? "请返回游戏驾驶画面" : !error.isEmpty() ? error
                : !MODES.contains(reading.mode()) ? "当前模式不可控：" + reading.mode() : "";
        List<String> keys = options.stream().map(MtrDriverHud.Option::destination).toList();
        String context = lock.isEmpty() ? reading.mode() : lock;
        if (!id.equals(train) || !mode.equals(context) || !keys.equals(routes)) {
            generation++;
            train = id;
            mode = context;
            routes = keys;
        }
        if (!lock.isEmpty() || !tractionTrain.equals(train)) release();
        String input = server.poll();
        if (input != null && lock.isEmpty()) {
            String[] fields = input.split(":", 4);
            if (fields.length >= 3 && fields[0].equals(Integer.toString(generation)) && ACTIONS.contains(fields[1])
                    && fields[2].matches("-?[0-9]{1,4}")) {
                String action = fields[1];
                int value = Integer.parseInt(fields[2]);
                String route = fields.length == 4 ? fields[3] : "";
                if (action.equals("confirm") || action.equals("select")) {
                    if (!mode.equals("手动调车") || value < 0 || value >= options.size()) return;
                    route = keys.get(value);
                    selected = value;
                    select.accept(value);
                    value++; // MTR numbers branches from 1.
                }
                if (action.equals("plan-add")) {
                    List<MtrDriverHud.Option> planOptions = routePlan == null ? options : routePlan.choices();
                    if (!mode.equals("手动调车") || value < 0 || value >= planOptions.size()) return;
                    route = planOptions.get(value).destination();
                }
                if (action.startsWith("plan-") || !action.equals("select")) {
                    if (action.equals("notch")) {
                        if (!MtrCommands.validCabNotch(value) || value > 0 && doors > 0) return;
                        traction = value;
                        tractionTrain = train;
                    }
                    if (action.equals("plan-destination") && route.length() > 120) return;
                    if (action.startsWith("plan-")) {
                        var packet = net.fabricmc.fabric.api.networking.v1.PacketByteBufs.create();
                        packet.writeByte(action.equals("plan-add") ? 1 : action.equals("plan-destination") ? 2 : action.equals("plan-undo") ? 3 : action.equals("plan-clear") ? 0 : 4);
                        packet.writeVarInt(action.equals("plan-add") ? value : 0);
                        packet.writeString(route, 256);
                        ClientPlayNetworking.send(MtrCommands.ROUTE_PLAN, packet);
                    } else send(train, action, value, route);
                }
            } else feedback("驾驶画面已变化，请重新操作");
        }
        if (input == null && now() - lastFrame < 90) return;
        lastFrame = now();
        server.publish(JSON.toJson(new Frame(generation, lock, now() < statusUntil ? status : "", reading,
                limit, doors, side, aspect, stop, error, info, options, selected, preview, routePlan)));
    }
}
