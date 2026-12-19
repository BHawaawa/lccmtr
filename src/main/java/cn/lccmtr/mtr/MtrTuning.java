package cn.lccmtr.mtr;

import cn.lccmtr.Lccmtr;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

import static cn.lccmtr.mtr.MtrAccess.*;

public final class MtrTuning {
    public record Stop(boolean keepDoorsClosed, Long dwellMillis, Long closedWaitMillis) { }
    private record Hold(String key, double position, long elapsed) { }
    private record Settings(boolean earlyBraking, long closedWaitMillis, Map<String, Stop> stops, Map<String, Boolean> shuntIgnoreOneWay, Map<String, Boolean> sidingShunt, Map<String, Integer> speedLimits) { }
    private static final Path FILE = ConfigPaths.TUNING;
    private static final Gson JSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Map<Object, Hold> HOLDS = java.util.Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, StationBroadcastScheduler> BROADCASTS = java.util.Collections.synchronizedMap(new WeakHashMap<>());
    private record Broadcast(String dimension, String station, String platform, StationBroadcastScheduler.Type type, double x1, double z1, double x2, double z2) { }
    private static final ConcurrentLinkedQueue<Broadcast> PENDING_BROADCASTS = new ConcurrentLinkedQueue<>();
    private static volatile Settings settings = new Settings(true, 0, Map.of(), Map.of(), Map.of(), Map.of());

    private MtrTuning() { }

    public static synchronized void load() {
        try {
            if (!Files.exists(FILE)) {
                Files.createDirectories(FILE.getParent());
                Files.writeString(FILE, JSON.toJson(settings));
                return;
            }
            Settings raw = JSON.fromJson(Files.readString(FILE), Settings.class);
            if (raw == null || raw.closedWaitMillis() < 0 || raw.closedWaitMillis() > 600_000) throw new IllegalArgumentException("closedWaitMillis");
            Map<String, Stop> stops = new HashMap<>();
            if (raw.stops() != null) raw.stops().forEach((key, stop) -> {
                if (stop == null || invalid(stop.dwellMillis()) || invalid(stop.closedWaitMillis())) throw new IllegalArgumentException(key);
                stops.put(key, stop);
            });
            Map<String, Integer> limits = new HashMap<>();
            if (raw.speedLimits() != null) raw.speedLimits().forEach((key, value) -> { if (value == null || value < 1 || value > 1000) throw new IllegalArgumentException(key); limits.put(key, value); });
            settings = new Settings(raw.earlyBraking(), raw.closedWaitMillis(), Map.copyOf(stops), raw.shuntIgnoreOneWay() == null ? Map.of() : Map.copyOf(raw.shuntIgnoreOneWay()), raw.sidingShunt() == null ? Map.of() : Map.copyOf(raw.sidingShunt()), Map.copyOf(limits));
        } catch (IOException | RuntimeException e) {
            Lccmtr.LOGGER.error("Invalid MTR tuning configuration at {}", FILE, e);
            throw new IllegalArgumentException("MTR 配置无效，已保留之前设置", e);
        }
    }

    record Global(Boolean earlyBraking, Long closedWaitMillis) { }

    static synchronized Global global(Global update) {
        if (update != null) {
            if (update.earlyBraking() == null || update.closedWaitMillis() == null || invalid(update.closedWaitMillis())) {
                throw new IllegalArgumentException("关门等待时间须在 0–600000 毫秒之间");
            }
            var next = new Settings(update.earlyBraking(), update.closedWaitMillis(), settings.stops(),
                    settings.shuntIgnoreOneWay(), settings.sidingShunt(), settings.speedLimits());
            try {
                Path staged = Files.createTempFile(FILE.getParent(), "lccmtr-", ".json");
                try {
                    Files.writeString(staged, JSON.toJson(next));
                    Files.move(staged, FILE, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } finally { Files.deleteIfExists(staged); }
            } catch (IOException error) { throw new IllegalStateException("无法保存全服运行规则", error); }
            settings = next;
        }
        return new Global(settings.earlyBraking(), settings.closedWaitMillis());
    }

    static synchronized Map<String, Object> stopRule(String key, boolean save, Stop stop) {
        if (save) {
            if (stop != null && (invalid(stop.dwellMillis()) || invalid(stop.closedWaitMillis()))) throw new IllegalArgumentException("停站时间须在 0–600000 毫秒之间");
            Settings previous = settings;
            Map<String, Stop> stops = new HashMap<>(previous.stops());
            if (stop == null) stops.remove(key);
            else stops.put(key, stop);
            Settings updated = new Settings(previous.earlyBraking(), previous.closedWaitMillis(), Map.copyOf(stops), previous.shuntIgnoreOneWay(), previous.sidingShunt(), previous.speedLimits());
            try {
                Path file = Files.createTempFile(FILE.getParent(), "lccmtr-", ".json");
                try {
                    Files.writeString(file, JSON.toJson(updated));
                    Files.move(file, FILE, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                } finally { Files.deleteIfExists(file); }
            } catch (IOException e) { throw new IllegalStateException("无法保存停站规则", e); }
            settings = updated;
        }
        Map<String, Object> result = new HashMap<>();
        result.put("rule", settings.stops().get(key));
        return result;
    }

    private static boolean invalid(Long time) { return time != null && (time < 0 || time > 600_000); }

    static synchronized void setIgnoreOneWay(String dimension, long depot, boolean ignore) {
        Settings previous = settings;
        Map<String, Boolean> rules = new HashMap<>(previous.shuntIgnoreOneWay());
        rules.put(dimension + "/" + depot, ignore);
        Settings updated = new Settings(previous.earlyBraking(), previous.closedWaitMillis(), previous.stops(), Map.copyOf(rules), previous.sidingShunt(), previous.speedLimits());
        try {
            Path file = Files.createTempFile(FILE.getParent(), "lccmtr-", ".json");
            try {
                Files.writeString(file, JSON.toJson(updated));
                Files.move(file, FILE, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(file); }
        } catch (IOException e) { throw new IllegalArgumentException("无法保存车厂调车设置", e); }
        settings = updated;
    }

    static Boolean sidingShunt(String key) { return settings.sidingShunt().get(key); }

    static synchronized void setSidingShunt(String key, boolean shunt) {
        Settings previous = settings;
        Map<String, Boolean> rules = new HashMap<>(previous.sidingShunt());
        rules.put(key, shunt);
        Settings updated = new Settings(previous.earlyBraking(), previous.closedWaitMillis(), previous.stops(),
                previous.shuntIgnoreOneWay(), Map.copyOf(rules), previous.speedLimits());
        try {
            Path file = Files.createTempFile(FILE.getParent(), "lccmtr-", ".json");
            try {
                Files.writeString(file, JSON.toJson(updated));
                Files.move(file, FILE, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(file); }
        } catch (IOException e) { throw new IllegalArgumentException("无法保存侧线驾驶模式", e); }
        settings = updated;
    }

    static boolean ignoreOneWay(Object vehicle) {
        Object extra = get(vehicle, "vehicleExtraData");
        return ignoreOneWay((String) get(get(vehicle, "data"), "dimension"), ((Number) call(extra, "getDepotId")).longValue());
    }

    static boolean ignoreOneWay(String dimension, long depot) {
        return settings.shuntIgnoreOneWay().getOrDefault(dimension + "/" + depot, true);
    }

    static Integer speedLimit(String dimension, long rail) { return settings.speedLimits().get(dimension + "/" + rail); }

    static synchronized void setSpeedLimit(String dimension, long rail, int kmh) {
        if (kmh < 1 || kmh > 1000) throw new IllegalArgumentException("轨道限速必须在 1–1000 km/h");
        Settings previous = settings;
        Map<String, Integer> limits = new HashMap<>(previous.speedLimits());
        limits.put(dimension + "/" + rail, kmh);
        saveSettings(new Settings(previous.earlyBraking(), previous.closedWaitMillis(), previous.stops(), previous.shuntIgnoreOneWay(), previous.sidingShunt(), Map.copyOf(limits)));
    }

    static synchronized void clearSpeedLimit(String dimension, long rail) {
        Settings previous = settings;
        Map<String, Integer> limits = new HashMap<>(previous.speedLimits());
        limits.remove(dimension + "/" + rail);
        saveSettings(new Settings(previous.earlyBraking(), previous.closedWaitMillis(), previous.stops(), previous.shuntIgnoreOneWay(), previous.sidingShunt(), Map.copyOf(limits)));
    }

    private static void saveSettings(Settings updated) {
        try {
            Path file = Files.createTempFile(FILE.getParent(), "lccmtr-", ".json");
            try { Files.writeString(file, JSON.toJson(updated)); Files.move(file, FILE, java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
            finally { Files.deleteIfExists(file); }
        } catch (IOException e) { throw new IllegalArgumentException("无法保存轨道限速设置", e); }
        settings = updated;
    }

    public static boolean earlyBraking() { return settings.earlyBraking(); }

    public static double roundedAcceleration(double acceleration) {
        if (!(acceleration > 0) || !Double.isFinite(acceleration)) return 4e-6;
        return Math.max(4e-7, Math.min(2e-5, Math.round(acceleration * 1e10) / 1e10));
    }

    public static boolean holdAtPlatform(Object vehicle, int currentIndex, long millis) {
        Settings configuration = settings;
        if (configuration.closedWaitMillis() == 0 && configuration.stops().isEmpty()) return false;
        if ((Boolean) get(vehicle, "isClientside") || flag(vehicle, "isCurrentlyManual") || MtrOperations.manualOverride(vehicle) != null) return false;
        List<?> path = path(vehicle);
        if (currentIndex < 1 || currentIndex >= path.size()) return false;
        double progress = progress(vehicle);
        if (progress != number(path.get(currentIndex), "getStartDistance")) return false;
        Object previous = path.get(currentIndex - 1);
        long platform = ((Number) call(previous, "getSavedRailBaseId")).longValue();
        if (platform == 0 || !flag(call(previous, "getRail"), "isPlatform")) return false;
        Object extra = get(vehicle, "vehicleExtraData");
        String world = (String) get(get(vehicle, "data"), "dimension");
        String key = world + "/" + routeForPlatform(extra, platform) + "/" + platform;
        Stop stop = configuration.stops().get(key);
        if (stop == null && configuration.closedWaitMillis() == 0) return false;
        long defaultDwell = ((Number) call(previous, "getDwellTime")).longValue();
        if (defaultDwell <= 0 && stop == null) return false;
        long dwell = stop != null && stop.dwellMillis() != null ? stop.dwellMillis() : defaultDwell;
        long wait = stop != null && stop.closedWaitMillis() != null ? stop.closedWaitMillis() : configuration.closedWaitMillis();
        boolean doors = dwell > 1000 && (stop == null || !stop.keepDoorsClosed());
        long closeAt = doors ? Math.max(1000, Math.max(dwell / 2, dwell - 4200)) : dwell;
        Hold previousHold = HOLDS.get(vehicle);
        long elapsed = previousHold != null && previousHold.position() == progress && previousHold.key().equals(key) ? previousHold.elapsed() : 0;
        long total = Math.max(dwell, closeAt + (doors ? 4200 : 0)) + wait;
        StationBroadcastScheduler scheduler = BROADCASTS.computeIfAbsent(vehicle, ignored -> new StationBroadcastScheduler());
        String station;
        String platformName;
        try { station = String.valueOf(call(extra, "getNextStationName")); } catch (RuntimeException ignored) { station = "下一站"; }
        try { platformName = String.valueOf(platform); } catch (RuntimeException ignored) { platformName = "站台"; }
        Object sim = get(vehicle, "data");
        double[] stationPoint = platformSegment(sim, platform);
        for (StationBroadcastScheduler.Announcement announcement : scheduler.due(station, platformName, elapsed, 0, closeAt, total)) {
            Lccmtr.LOGGER.info("列车 {} 广播 {}：{} {}", id(vehicle), announcement.type(), announcement.station(), announcement.platform());
            if (stationPoint != null) PENDING_BROADCASTS.add(new Broadcast(world, announcement.station(), announcement.platform(), announcement.type(), stationPoint[0], stationPoint[1], stationPoint[2], stationPoint[3]));
        }
        if (elapsed >= total && ((Number) get(vehicle, "doorCooldown")).longValue() <= 0) {
            BROADCASTS.remove(vehicle);
            set(vehicle, "elapsedDwellTime", defaultDwell);
            return false;
        }
        HOLDS.put(vehicle, new Hold(key, progress, Math.min(total + 6000, elapsed + Math.max(0, millis))));
        call(extra, elapsed >= 1000 && elapsed < closeAt && doors ? "openDoors" : "closeDoors");
        call(extra, "setStoppingPoint", new Class<?>[]{double.class}, progress);
        return true;
    }

    private static long routeForPlatform(Object extra, long platform) {
        for (String phase : List.of("This", "Next", "Previous")) {
            if (((Number) call(extra, "get" + phase + "PlatformId")).longValue() == platform) {
                return ((Number) call(extra, "get" + phase + "RouteId")).longValue();
            }
        }
        return 0;
    }

    /** Returns the full platform centerline in x/z. Broadcasts use this segment as their coverage area. */
    private static double[] platformSegment(Object sim, long platformId) {
        try {
            Object platform = ((Map<?, ?>) get(sim, "platformIdMap")).get(platformId);
            if (platform == null) return null;
            Object a = get(platform, "position1"), b = get(platform, "position2");
            return new double[]{number(a, "getX") + .5, number(a, "getZ") + .5,
                    number(b, "getX") + .5, number(b, "getZ") + .5};
        } catch (RuntimeException ignored) { return null; }
    }

    private static boolean withinPlatformBroadcastArea(ServerPlayerEntity player, Broadcast broadcast) {
        double ax = broadcast.x1(), az = broadcast.z1();
        double bx = broadcast.x2(), bz = broadcast.z2();
        double px = player.getX(), pz = player.getZ();
        double dx = bx - ax, dz = bz - az;
        double lengthSquared = dx * dx + dz * dz;
        double t = lengthSquared <= 1.0e-6 ? 0 : ((px - ax) * dx + (pz - az) * dz) / lengthSquared;
        t = Math.max(0, Math.min(1, t));
        double nearestX = ax + t * dx;
        double nearestZ = az + t * dz;
        double offsetX = px - nearestX, offsetZ = pz - nearestZ;
        return offsetX * offsetX + offsetZ * offsetZ <= 8.0 * 8.0;
    }

    public static void flushBroadcasts(MinecraftServer server) {
        Broadcast broadcast;
        while ((broadcast = PENDING_BROADCASTS.poll()) != null) {
            var key = net.minecraft.registry.RegistryKey.of(net.minecraft.registry.RegistryKeys.WORLD, new net.minecraft.util.Identifier(broadcast.dimension()));
            var world = server.getWorld(key);
            if (world == null) continue;
            String message = switch (broadcast.type()) {
                case ARRIVAL -> "列车已到达 " + broadcast.station() + "，请先下后上";
                case DOORS_CLOSING -> broadcast.station() + " " + broadcast.platform() + " 即将关门，请勿靠近车门";
                case DEPARTURE -> "列车即将离开 " + broadcast.station();
            };
            for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
                if (player.getWorld() != world) continue;
                if (!withinPlatformBroadcastArea(player, broadcast)) continue;
                player.sendMessage(Text.literal("§e[车站广播] §f" + message), false);
                player.playSound(SoundEvents.BLOCK_NOTE_BLOCK_BELL.value(), 0.8f, broadcast.type() == StationBroadcastScheduler.Type.DOORS_CLOSING ? 1.2f : 1.0f);
            }
        }
    }
    public static void clearHold(Object vehicle) { HOLDS.remove(vehicle); }
}
