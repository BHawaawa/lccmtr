package cn.lccmtr.yunbei;

import cn.lccmtr.mtr.MtrOperations;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.BlockState;
import net.minecraft.registry.Registries;
import net.minecraft.state.property.Property;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.util.List;

public final class YunbeiTrafficCompat {
    private YunbeiTrafficCompat() { }

    public static boolean loaded() {
        return FabricLoader.getInstance().isModLoaded("yunbeiuc") && MtrOperations.supported();
    }

    static String light(BlockState state) {
        if (!Registries.BLOCK.getId(state.getBlock()).getNamespace().equals("yunbeiuc")) return null;
        Property<?> property = state.getBlock().getStateManager().getProperty("light_state");
        return property == null ? null : value(state, property);
    }

    public interface PhaseMemory {
        void lccmtr$restorePhases(int count);
    }

    record Lamp(Object entity, String group, long phases) {
        @SuppressWarnings("unchecked")
        List<BlockPos> members() {
            return (List<BlockPos>) invoke(entity, "getGroupPositions");
        }

        void stop() {
            if (Boolean.TRUE.equals(invoke(entity, "isCycleActive"))) invoke(entity, "stopCycle");
        }

        void restore(int count) {
            if (entity instanceof PhaseMemory memory) memory.lccmtr$restorePhases(count);
        }
    }

    static Object invoke(Object target, String method) {
        try {
            return target.getClass().getMethod(method).invoke(target);
        } catch (ReflectiveOperationException ignored) {
            return null; // Older Yunbei versions lack marker groups and native rail bindings.
        }
    }

    static Lamp lamp(ServerWorld world, BlockPos pos, String group) {
        if (!world.isChunkLoaded(pos) || light(world.getBlockState(pos)) == null) return null;
        var entity = world.getBlockEntity(pos);
        if (entity == null || !group.equals(invoke(entity, "getGroupId"))
                || Boolean.TRUE.equals(invoke(entity, "isMarkerGroup"))) return null;
        long phases = 0;
        if (invoke(entity, "getPhaseIndices") instanceof List<?> indices) {
            for (Object value : indices) {
                if (value instanceof Integer i && i >= 0 && i < 16) phases |= 1L << i;
            }
        }
        return new Lamp(entity, group, phases);
    }

    private static <T extends Comparable<T>> String value(BlockState state, Property<T> property) {
        return property.name(state.get(property));
    }

    static boolean isInPhaseGroup(ServerWorld world, BlockPos pos) {
        var e = world.getBlockEntity(pos);
        return e != null && light(world.getBlockState(pos)) != null && Boolean.TRUE.equals(invoke(e, "isInGroup"));
    }

    static int activePhase(ServerWorld world, BlockPos pos) {
        var e = world.getBlockEntity(pos); Object value = e == null ? null : invoke(e, "getActivePhase");
        return value instanceof Number n ? n.intValue() : -1;
    }

    static boolean setLight(ServerWorld world, BlockPos pos, String name) {
        if (world == null || !world.isChunkLoaded(pos) || light(world.getBlockState(pos)) == null) return false;
        Property<?> property = world.getBlockState(pos).getBlock().getStateManager().getProperty("light_state");
        if (property == null) return false;
        BlockState next = setValue(world.getBlockState(pos), property, name);
        if (next == null || next.equals(world.getBlockState(pos))) return false;
        world.setBlockState(pos, next, 3);
        return true;
    }

    private static <T extends Comparable<T>> BlockState setValue(BlockState state, Property<T> property, String name) {
        for (T value : property.getValues()) if (property.name(value).equals(name)) return state.with(property, value);
        return null;
    }
}
