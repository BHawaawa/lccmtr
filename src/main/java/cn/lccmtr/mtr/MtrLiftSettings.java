package cn.lccmtr.mtr;

import cn.lccmtr.Lccmtr;
import com.google.gson.Gson;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.Identifier;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

import static cn.lccmtr.mtr.MtrAccess.*;

public final class MtrLiftSettings {
    public record Profile(double acceleration, double speed, boolean opaque, String color) {
        public Profile {
            if (!(acceleration >= .1 && acceleration <= 20) || !(speed >= .1 && speed <= 30) || color == null || !color.matches("#[0-9a-fA-F]{6}")) {
                throw new IllegalArgumentException("电梯加速度范围 0.1–20 m/s²，最高速度 0.1–30 m/s，颜色格式 #RRGGBB");
            }
        }
    }

    public record Cabin(double height, double width, double depth, double offsetX, double offsetY, double offsetZ, double angle, boolean doubleSided) {
        public Cabin {
            for (double size : new double[]{height, width, depth}) if (!(size > 0 && size <= 64)) throw new IllegalArgumentException("轿厢尺寸范围 0–64");
            for (double offset : new double[]{offsetX, offsetY, offsetZ}) if (!(Math.abs(offset) <= 64)) throw new IllegalArgumentException("偏移范围 ±64");
            if (!Double.isFinite(angle) || Math.abs(angle) > 360) throw new IllegalArgumentException("无效旋转角度");
        }
    }
    private record LiftEdit(String liftId, Profile profile, Cabin cabin, boolean reset) { }
    public record LiftEntry(String id, String name, Profile profile, Cabin cabin, boolean overridden) { }
    private record Profiles(Profile defaults, Map<String, Profile> overrides) { }
    private static final ThreadLocal<Profile> CABIN_RENDER = new ThreadLocal<>();
    private static final ThreadLocal<Profile> DISPLAY_RENDER = new ThreadLocal<>();
    private static volatile Map<String, Profile> serverOverrides = Map.of(), clientOverrides = Map.of();
    private static final Profile DEFAULT = new Profile(4, 10, false, "#ff0000");
    private static volatile Profile serverProfile = DEFAULT;
    private static volatile Profile clientProfile = DEFAULT;
    private static volatile MinecraftServer server;
    public static final Identifier OPEN_EDITOR = Lccmtr.id("mtr_lift_open_editor");
    public static final Identifier EDITOR = Lccmtr.id("mtr_lift_editor");
    public static final Identifier CHANNEL = Lccmtr.id("mtr_lift_profile");
    private static final Gson JSON = new Gson();

    private MtrLiftSettings() { }

    static void register() {
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STARTING.register(minecraft -> {
            server = minecraft;
            var file = ConfigPaths.LIFTS;
            serverProfile = DEFAULT;
            serverOverrides = Map.of();
            if (Files.exists(file)) try {
                var parsed = com.google.gson.JsonParser.parseString(Files.readString(file));
                if (parsed.getAsJsonObject().has("defaults")) {
                    Profiles loaded = JSON.fromJson(parsed, Profiles.class);
                    if (loaded.defaults() != null) serverProfile = loaded.defaults();
                    if (loaded.overrides() != null) serverOverrides = Map.copyOf(loaded.overrides());
                } else serverProfile = JSON.fromJson(parsed, Profile.class);
            } catch (IOException | RuntimeException e) { Lccmtr.LOGGER.error("Could not read MTR lift settings", e); }
        });
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STOPPED.register(minecraft -> server = null);
        ServerPlayNetworking.registerGlobalReceiver(OPEN_EDITOR, (minecraft, player, handler, buffer, sender) -> {
            long liftId = buffer.readLong();
            if (buffer.isReadable()) return;
            minecraft.execute(() -> {
                if (!player.hasPermissionLevel(2) || player.isRemoved()) return;
                var world = player.getServerWorld();
                String dimension = world.getRegistryKey().getValue().toString().replace(':', '/');
                MtrOperations.submit(dimension, sim -> {
                    Object lift = ((Map<?, ?>) get(sim, "liftIdMap")).get(liftId);
                    if (lift == null) throw new IllegalArgumentException("电梯不存在");
                    return describe(lift);
                }, entry -> minecraft.execute(() -> {
                    if (!player.isRemoved() && player.getServerWorld() == world) openEditor(player, entry);
                }), error -> minecraft.execute(() -> player.sendMessage(net.minecraft.text.Text.literal(error))));
            });
        });
        ServerPlayNetworking.registerGlobalReceiver(EDITOR, (minecraft, player, handler, buffer, sender) -> {
            if (!player.hasPermissionLevel(2)) return;
            String payload = buffer.readString(2048);
            minecraft.execute(() -> {
                if (!player.hasPermissionLevel(2) || player.isRemoved()) return;
                String dimension = player.getServerWorld().getRegistryKey().getValue().toString().replace(':', '/');
                MtrOperations.submit(dimension, sim -> {
                    LiftEdit request;
                    try { request = JSON.fromJson(payload, LiftEdit.class); }
                    catch (com.google.gson.JsonParseException error) { throw new IllegalArgumentException("电梯参数无效"); }
                    if (request == null || request.liftId() == null) throw new IllegalArgumentException("缺少电梯 ID");
                    return edit(sim, Long.parseLong(request.liftId()), request.profile(), request.cabin(), request.reset());
                }, entry -> minecraft.execute(() -> player.sendMessage(net.minecraft.text.Text.literal("电梯设置已保存"))),
                    error -> minecraft.execute(() -> player.sendMessage(net.minecraft.text.Text.literal(error))));
            });
        });
        net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents.JOIN.register((handler, sender, minecraft) -> send(handler.player));
    }

    static Profile serverProfile() { return serverProfile; }

    static synchronized Profile save(Profile profile) {
        persist(profile, serverOverrides);
        return profile;
    }

    private static synchronized void persist(Profile profile, Map<String, Profile> overrides) {
        if (JSON.toJson(new Profiles(profile, overrides)).length() > 28_000) throw new IllegalArgumentException("单台电梯配置数量已达同步上限");
        var file = ConfigPaths.LIFTS;
        try {
            var temporary = Files.createTempFile(file.getParent(), "lccmtr-lifts-", ".json");
            try {
                Files.writeString(temporary, JSON.toJson(new Profiles(profile, overrides)));
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(temporary); }
        } catch (IOException e) { throw new IllegalStateException("保存电梯设置失败", e); }
        serverProfile = profile;
        serverOverrides = Map.copyOf(overrides);
        MinecraftServer minecraft = server;
        if (minecraft != null) minecraft.execute(() -> minecraft.getPlayerManager().getPlayerList().forEach(MtrLiftSettings::send));
    }

    private static void send(ServerPlayerEntity player) {
        if (!ServerPlayNetworking.canSend(player, CHANNEL)) return;
        var buffer = PacketByteBufs.create();
        buffer.writeString(JSON.toJson(new Profiles(serverProfile, serverOverrides)));
        ServerPlayNetworking.send(player, CHANNEL, buffer);
    }

    public static void receive(String data) {
        Profiles profiles = JSON.fromJson(data, Profiles.class);
        clientProfile = profiles.defaults();
        clientOverrides = Map.copyOf(profiles.overrides());
    }
    public static void disconnect() { clientProfile = DEFAULT; clientOverrides = Map.of(); }
    public static Profile state(Object lift) {
        boolean client = (Boolean) get(lift, "isClientside");
        return (client ? clientOverrides : serverOverrides).getOrDefault(Long.toString(id(lift)), client ? clientProfile : serverProfile);
    }
    public static void beginCabin(Object wrapper) { CABIN_RENDER.set(state(call(wrapper, "getLift"))); }
    public static void endCabin() { CABIN_RENDER.remove(); }
    public static void beginDisplay(Object lift) { DISPLAY_RENDER.set(state(lift)); }
    public static void endDisplay() { DISPLAY_RENDER.remove(); }
    public static java.util.function.BiConsumer<Object, Object> captureDisplay(java.util.function.BiConsumer<Object, Object> render) {
        Profile profile = DISPLAY_RENDER.get();
        return (graphics, offset) -> {
            Profile previous = DISPLAY_RENDER.get();
            DISPLAY_RENDER.set(profile);
            try { render.accept(graphics, offset); }
            finally { if (previous == null) DISPLAY_RENDER.remove(); else DISPLAY_RENDER.set(previous); }
        };
    }
    public static int displayColor() {
        Profile profile = DISPLAY_RENDER.get();
        return 0xff000000 | Integer.parseInt((profile == null ? clientProfile : profile).color().substring(1), 16);
    }
    public static Object liftTexture() {
        Profile profile = CABIN_RENDER.get();
        return profile != null && profile.opaque() ? Texture.OPAQUE : null;
    }
    static Object handle(Object sim, String json) {
        LiftEdit edit = JSON.fromJson(json, LiftEdit.class);
        if (edit == null) throw new IllegalArgumentException("电梯参数无效");
        if (edit.liftId() == null) return ((Collection<?>) get(sim, "lifts")).stream().map(MtrLiftSettings::describe).toList();
        return edit(sim, Long.parseLong(edit.liftId()), edit.profile(), edit.cabin(), edit.reset());
    }
    static LiftEntry nearest(Object sim, long x, long y, long z) {
        Object here = create(type("org.mtr.core.data.Position"), new Class<?>[]{long.class, long.class, long.class}, x, y, z);
        Object closest = null;
        long distance = 17;
        for (Object lift : (Collection<?>) get(sim, "lifts")) {
            for (Object floor : (Collection<?>) get(lift, "floors")) {
                Object position = call(floor, "getPosition");
                long candidate = ((Number) call(position, "manhattanDistance", new Class<?>[]{here.getClass()}, here)).longValue();
                if (candidate < distance) { closest = lift; distance = candidate; }
            }
        }
        if (closest == null) throw new IllegalArgumentException("请站到电梯楼层站点附近（16 格内）");
        return describe(closest);
    }

    static void openEditor(ServerPlayerEntity player, LiftEntry entry) {
        if (!ServerPlayNetworking.canSend(player, EDITOR)) return;
        var data = PacketByteBufs.create();
        data.writeString(JSON.toJson(entry));
        ServerPlayNetworking.send(player, EDITOR, data);
    }

    static synchronized LiftEntry edit(Object sim, long liftId, Profile profile, Cabin cabin, boolean reset) {
        Object lift = ((Map<?, ?>) get(sim, "liftIdMap")).get(liftId);
        if (lift == null) throw new IllegalArgumentException("电梯不存在");
        if (reset || profile != null) {
            var next = new HashMap<>(serverOverrides);
            if (reset) next.remove(Long.toString(liftId)); else next.put(Long.toString(liftId), profile);
            persist(serverProfile, next);
        }
        if (cabin != null) {
            Class<?> angle = type("org.mtr.core.tool.Angle");
            call(lift, "setDimensions", new Class<?>[]{double.class, double.class, double.class, double.class, double.class, double.class},
                    cabin.height(), cabin.width(), cabin.depth(), cabin.offsetX(), cabin.offsetY(), cabin.offsetZ());
            call(lift, "setAngle", new Class<?>[]{angle}, call(angle, "fromAngle", new Class<?>[]{float.class}, (float) cabin.angle()));
            call(lift, "setIsDoubleSided", new Class<?>[]{boolean.class}, cabin.doubleSided());
            set(lift, "needsUpdate", true);
            call(sim, "save");
        }
        return describe(lift);
    }
    private static LiftEntry describe(Object lift) {
        String id = Long.toString(id(lift));
        Cabin cabin = new Cabin(number(lift, "getHeight"), number(lift, "getWidth"), number(lift, "getDepth"),
                number(lift, "getOffsetX"), number(lift, "getOffsetY"), number(lift, "getOffsetZ"),
                ((Number) get(call(lift, "getAngle"), "angleDegrees")).doubleValue(), flag(lift, "getIsDoubleSided"));
        return new LiftEntry(id, (String) call(lift, "getName"), state(lift), cabin, serverOverrides.containsKey(id));
    }

    private static final class Texture {
        private static final Object OPAQUE = MtrAccess.create(MtrAccess.type("org.mtr.mapping.holder.Identifier"),
                new Class<?>[]{String.class, String.class}, "lccmtr", "textures/entity/lift_opaque.png");
    }
}
