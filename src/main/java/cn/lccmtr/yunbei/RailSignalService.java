package cn.lccmtr.yunbei;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

public final class RailSignalService {
    private record Section(String dimension, long first, long second) {
        static Section of(String dimension, BlockPos a, BlockPos b) { return new Section(dimension, Math.min(a.asLong(), b.asLong()), Math.max(a.asLong(), b.asLong())); }
    }
    private static volatile Map<Section, Integer> aspects = Map.of();
    private static volatile Map<Section, Crossing> crossings = Map.of();
    private RailSignalService() { }
    public static void register() {
        if (!YunbeiTrafficCompat.loaded()) return;
        LinkWandNetworking.register();
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            // Signal lights do not need a full world scan every 50 ms. Refresh at 4 Hz.
            // Explicit configuration changes still call tick(server) immediately.
            if (server.getTicks() % 5 == 0) tick(server);
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> { aspects = Map.of(); crossings = Map.of(); });
    }
    static String dimension(ServerWorld world) { return world.getRegistryKey().getValue().toString().replace(':', '/'); }
    public static boolean active() { return !aspects.isEmpty(); }
    // The simulator publishes into the current binding only. Removed sections and old worlds
    // cannot leak their last occupancy into a newly created binding at the same coordinates.
    public record Crossing(String dimension, BlockPos start, BlockPos end, AtomicInteger occupancy) { }
    public static Collection<Crossing> crossingSnapshot() { return crossings.values(); }
    public static int aspect(String dimension, BlockPos a, BlockPos b) { return aspects.getOrDefault(Section.of(dimension, a, b), 3); }
    public static void forEachBlocked(String dimension, BiConsumer<BlockPos, BlockPos> action) {
        aspects.forEach((section, value) -> { if (value == 2 && section.dimension().equals(dimension)) action.accept(BlockPos.fromLong(section.first()), BlockPos.fromLong(section.second())); });
    }
    static void tick(MinecraftServer server) {
        Map<Section, Integer> next = new HashMap<>();
        Map<Section, Crossing> watched = new HashMap<>();
        for (ServerWorld world : server.getWorlds()) {
            String dim = dimension(world);
            RailSignalState state = RailSignalState.get(world);
            Map<String, Boolean> activeGroups = new HashMap<>();
            Map<String, RailSignalState.CrossingConfig> configs = state.crossings();
            for (var entry : configs.entrySet()) {
                String group = entry.getKey();
                var config = entry.getValue();
                for (var binding : state.all()) {
                    boolean uses = binding.signals().stream().anyMatch(config.members()::contains);
                    if (!uses) continue;
                    Section section = Section.of(dim, binding.start(), binding.end());
                    Crossing crossing = watched.computeIfAbsent(section, key -> {
                        Crossing existing = crossings.get(key);
                        return existing != null ? existing : new Crossing(dim, binding.start(), binding.end(), new AtomicInteger());
                    });
                    activeGroups.merge(group, crossing.occupancy().get() > 0, Boolean::logicalOr);
                }
                boolean active = activeGroups.getOrDefault(group, false);
                for (BlockPos member : config.members()) {
                    if (!world.isChunkLoaded(member)) continue;
                    var lamp = YunbeiTrafficCompat.lamp(world, member, group);
                    if (lamp == null) continue;
                    lamp.stop();
                    long railwayPhases = lamp.phases() & config.railMask();
                    YunbeiTrafficCompat.setLight(world, member, active && railwayPhases != 0 ? "green" : active ? "red" : railwayPhases != 0 ? "yellow" : "green");
                }
            }
            boolean changed = false;
            for (var binding : state.all()) {
                int aspect = 0;
                for (BlockPos signal : binding.signals()) {
                    if (!world.isChunkLoaded(signal)) continue;
                    var crossing = configs.values().stream().filter(c -> c.members().contains(signal)).findFirst().orElse(null);
                    if (crossing != null) continue;
                    String light = YunbeiTrafficCompat.light(world.getBlockState(signal));
                    if (light == null) { state.toggle(binding.start(), binding.end(), signal); changed = true; }
                    else if (light.equals("red") || light.equals("yellow")) { aspect = 2; }
                }
                if (aspect != 0) next.put(Section.of(dim, binding.start(), binding.end()), aspect);
            }
            if (changed) LinkWandNetworking.broadcast(world);
        }
        aspects = Map.copyOf(next);
        crossings = Map.copyOf(watched);
    }
}
