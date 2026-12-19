package cn.lccmtr.yunbei;

import cn.lccmtr.Lccmtr;
import net.fabricmc.fabric.api.entity.event.v1.ServerEntityWorldChangeEvents;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;

public final class LinkWandNetworking {
    public static final Identifier SYNC = Lccmtr.id("yunbei_signal_sync");
    public static final Identifier SET_MODE = Lccmtr.id("yunbei_signal_mode");
    private LinkWandNetworking() { }

    static void register() {
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> sendBindings(handler.player));
        ServerEntityWorldChangeEvents.AFTER_PLAYER_CHANGE_WORLD.register((player, from, to) -> sendBindings(player));
        ServerPlayNetworking.registerGlobalReceiver(SET_MODE, (server, player, handler, buf, sender) -> {
            String group = buf.readString(128);
            BlockPos pos = buf.readBlockPos();
            boolean railway = buf.readBoolean();
            server.execute(() -> setMode(player, group, pos, railway));
        });
    }

    private static void setMode(ServerPlayerEntity player, String group, BlockPos pos, boolean railway) {
        ServerWorld world = player.getServerWorld();
        if (group.isBlank() || !player.getMainHandStack().isOf(cn.lccmtr.Lccmtr.YUNBEI_LINK_WAND)
                && !player.getOffHandStack().isOf(cn.lccmtr.Lccmtr.YUNBEI_LINK_WAND)) return;
        if (!world.isChunkLoaded(pos) || player.squaredDistanceTo(pos.toCenterPos()) > 100) return;
        var lamp = YunbeiTrafficCompat.lamp(world, pos, group);
        if (lamp == null || !(YunbeiTrafficCompat.invoke(lamp.entity(), "getGroupPositions") instanceof java.util.List<?> members)) return;
        int count = ((Number) YunbeiTrafficCompat.invoke(lamp.entity(), "getPhaseCount")).intValue();
        long mask = 0;
        for (Object member : members) {
            if (!(member instanceof BlockPos memberPos)) continue;
            var other = YunbeiTrafficCompat.lamp(world, memberPos, group);
            if (other != null) mask |= other.phases();
        }
        var state = RailSignalState.get(world);
        if (railway) {
            if (mask == 0) mask = RailSignalState.CrossingConfig.full(count);
            state.setCrossing(group, new RailSignalState.CrossingConfig(count, mask, members.stream().filter(BlockPos.class::isInstance).map(BlockPos.class::cast).toList()));
            player.sendMessage(net.minecraft.text.Text.literal("已切换为铁路控制"), true);
        } else {
            state.setCrossing(group, null);
            for (Object member : members) if (member instanceof BlockPos memberPos) {
                var other = YunbeiTrafficCompat.lamp(world, memberPos, group);
                if (other != null) YunbeiTrafficCompat.invoke(other.entity(), "startCycle");
            }
            player.sendMessage(net.minecraft.text.Text.literal("已切换为信号灯控制"), true);
        }
        RailSignalService.tick(world.getServer());
        broadcast(world);
    }

    static void broadcast(ServerWorld world) {
        world.getPlayers().forEach(LinkWandNetworking::sendBindings);
    }

    private static void sendBindings(ServerPlayerEntity player) {
        PacketByteBuf buf = PacketByteBufs.create();
        var world = player.getServerWorld();
        buf.writeIdentifier(world.getRegistryKey().getValue());
        var bindings = RailSignalState.get(world).all();
        buf.writeVarInt(bindings.size());
        for (var binding : bindings) {
            buf.writeBlockPos(binding.start());
            buf.writeBlockPos(binding.end());
            buf.writeCollection(binding.signals(), PacketByteBuf::writeBlockPos);
        }
        var crossings = RailSignalState.get(world).crossings();
        buf.writeVarInt(crossings.size());
        crossings.forEach((group, config) -> { buf.writeString(group); buf.writeLong(config.railMask()); });
        ServerPlayNetworking.send(player, SYNC, buf);
    }
}
