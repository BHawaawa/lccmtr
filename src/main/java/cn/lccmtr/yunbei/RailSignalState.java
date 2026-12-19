package cn.lccmtr.yunbei;

import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtList;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.PersistentState;

import java.util.*;

/** Persisted mapping from an unordered pair of MTR nodes to one or more Yunbei traffic lights. */
public final class RailSignalState extends PersistentState {
    public record CrossingConfig(int phaseCount, long railMask, List<BlockPos> members) {
        public CrossingConfig(int phaseCount, long railMask) { this(phaseCount, railMask, List.of()); }

        public boolean hasRailPhase() { return railMask != 0; }
        public boolean isRail(int index) { return index >= 0 && index < phaseCount && (railMask & (1L << index)) != 0; }
        public static long full(int count) { return (1L << count) - 1; }

        public CrossingConfig {
            phaseCount = Math.max(2, Math.min(16, phaseCount));
            railMask &= (1L << phaseCount) - 1;
            members = List.copyOf(members);
        }

        public String color(long phases, long requested) {
            long rail = phases & railMask;
            if ((requested & railMask) != 0) return (requested & rail) != 0 ? "green" : "red";
            return rail != 0 ? "yellow" : "green";
        }
    }

    public record Binding(BlockPos start, BlockPos end, Set<BlockPos> signals) {
        public Binding { start = start.toImmutable(); end = end.toImmutable(); signals = Set.copyOf(signals); }
        public boolean matches(BlockPos a, BlockPos b) { return start.equals(a) && end.equals(b) || start.equals(b) && end.equals(a); }
    }

    private final Map<String, Binding> bindings = new LinkedHashMap<>();
    private final Map<String, CrossingConfig> crossings = new LinkedHashMap<>();

    public static RailSignalState get(ServerWorld world) {
        var manager = world.getPersistentStateManager();
        return manager.getOrCreate(RailSignalState::read, () -> {
            RailSignalState previous = manager.get(RailSignalState::read, "lccuc_yunbei_rail_signals");
            if (previous == null) return new RailSignalState();
            RailSignalState migrated = read(previous.writeNbt(new NbtCompound()));
            migrated.markDirty();
            return migrated;
        }, "lccmtr_yunbei_rail_signals");
    }

    private static String key(BlockPos a, BlockPos b) {
        long x = a.asLong(), y = b.asLong();
        return Long.toUnsignedString(Math.min(x, y)) + ":" + Long.toUnsignedString(Math.max(x, y));
    }

    public Binding find(BlockPos a, BlockPos b) { return bindings.get(key(a, b)); }

    public boolean toggle(BlockPos a, BlockPos b, BlockPos signal) {
        String key = key(a, b);
        Binding existing = bindings.get(key);
        Set<BlockPos> signals = new LinkedHashSet<>(existing == null ? Set.of() : existing.signals());
        boolean removed;
        if (signals.remove(signal)) removed = true;
        else { signals.add(signal.toImmutable()); removed = false; }
        if (signals.isEmpty()) bindings.remove(key);
        else bindings.put(key, new Binding(a, b, signals));
        markDirty();
        return removed;
    }

    public Collection<Binding> all() { return List.copyOf(bindings.values()); }

    public CrossingConfig crossing(BlockPos signal) { return crossings.values().stream().filter(c -> c.members().contains(signal)).findFirst().orElse(null); }

    public Map<String, CrossingConfig> crossings() { return Collections.unmodifiableMap(crossings); }

    public void setCrossing(String group, CrossingConfig config) {
        if (config == null) crossings.remove(group);
        else crossings.put(group, config);
        markDirty();
    }

    @Override public NbtCompound writeNbt(NbtCompound nbt) {
        NbtList list = new NbtList();
        for (Binding binding : bindings.values()) {
            NbtCompound item = new NbtCompound();
            item.putLong("Start", binding.start().asLong()); item.putLong("End", binding.end().asLong());
            NbtList signals = new NbtList();
            for (BlockPos signal : binding.signals()) { NbtCompound pos = new NbtCompound(); pos.putLong("Pos", signal.asLong()); signals.add(pos); }
            item.put("Signals", signals); list.add(item);
        }
        nbt.put("Bindings", list);
        NbtList crossingList = new NbtList();
        crossings.forEach((group, config) -> {
            NbtCompound item = new NbtCompound();
            item.putString("Group", group);
            item.putLongArray("Members", config.members().stream().mapToLong(BlockPos::asLong).toArray());
            item.putInt("PhaseCount", config.phaseCount());
            item.putLong("RailMask", config.railMask());
            crossingList.add(item);
        });
        nbt.put("Crossings", crossingList);
        return nbt;
    }

    public static RailSignalState read(NbtCompound nbt) {
        RailSignalState state = new RailSignalState();
        for (var element : nbt.getList("Bindings", 10)) {
            NbtCompound item = (NbtCompound) element;
            BlockPos start = BlockPos.fromLong(item.getLong("Start")), end = BlockPos.fromLong(item.getLong("End"));
            Set<BlockPos> signals = new LinkedHashSet<>();
            for (var signal : item.getList("Signals", 10)) signals.add(BlockPos.fromLong(((NbtCompound) signal).getLong("Pos")));
            if (!signals.isEmpty()) state.bindings.put(key(start, end), new Binding(start, end, signals));
        }
        for (var element : nbt.getList("Crossings", 10)) {
            NbtCompound item = (NbtCompound) element;
            String group = item.getString("Group");
            var members = Arrays.stream(item.getLongArray("Members")).mapToObj(BlockPos::fromLong).toList();
            if (!group.isBlank() && !members.isEmpty()) {
                state.crossings.put(group, new CrossingConfig(item.getInt("PhaseCount"), item.getLong("RailMask"), members));
            }
        }
        return state;
    }
}
