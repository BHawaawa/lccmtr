package cn.lccmtr.yunbei;

import cn.lccmtr.mtr.MtrOperations;
import net.minecraft.item.Item;
import net.minecraft.item.ItemUsageContext;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.math.BlockPos;

public final class LinkWandItem extends Item {
    private static final String SIGNAL = "Signal";
    private static final String START = "Start";
    private static final String WORLD = "SignalWorld";

    public LinkWandItem() { super(new Settings().maxCount(1)); }

    private static ActionResult message(ServerPlayerEntity player, String key) {
        player.sendMessage(Text.translatable("message.lccmtr.link." + key), true);
        return ActionResult.SUCCESS;
    }

    private static boolean node(ServerWorld world, BlockPos pos) {
        if (!world.isChunkLoaded(pos)) return false;
        for (Class<?> c = world.getBlockState(pos).getBlock().getClass(); c != null; c = c.getSuperclass()) {
            if (c.getName().equals("org.mtr.mod.block.BlockNode")) return true;
        }
        return false;
    }

    @Override public ActionResult useOnBlock(ItemUsageContext context) {
        if (!(context.getPlayer() instanceof ServerPlayerEntity player)) return ActionResult.SUCCESS;
        if (!YunbeiTrafficCompat.loaded()) return message(player, "missing");
        ServerWorld world = player.getServerWorld();
        String dimension = RailSignalService.dimension(world);
        BlockPos clicked = context.getBlockPos();
        var nbt = context.getStack().getOrCreateNbt();
        if (YunbeiTrafficCompat.light(world.getBlockState(clicked)) != null) {
            if (!player.isSneaking()) return message(player, "bind");
            nbt.putLong(SIGNAL, clicked.asLong());
            nbt.putString(WORLD, dimension);
            nbt.remove(START);
            return message(player, "bound");
        }
        if (!nbt.contains(SIGNAL) || !dimension.equals(nbt.getString(WORLD))) return message(player, "bind");
        if (!node(world, clicked)) return message(player, "node");
        BlockPos signal = BlockPos.fromLong(nbt.getLong(SIGNAL));
        if (!world.isChunkLoaded(signal) || YunbeiTrafficCompat.light(world.getBlockState(signal)) == null) {
            nbt.remove(START);
            return message(player, "invalid");
        }
        if (!nbt.contains(START)) {
            nbt.putLong(START, clicked.asLong());
            return message(player, "first");
        }
        BlockPos start = BlockPos.fromLong(nbt.getLong(START));
        nbt.remove(START);
        if (start.equals(clicked) || !node(world, start)) return message(player, "disconnected");
        var server = world.getServer();
        MtrOperations.checkRail(dimension, start, clicked, connected -> server.execute(() -> {
            if (player.isDisconnected() || player.getServerWorld() != world) return;
            if (!connected || !node(world, start) || !node(world, clicked)) {
                message(player, "disconnected");
                return;
            }
            if (!world.isChunkLoaded(signal) || YunbeiTrafficCompat.light(world.getBlockState(signal)) == null) {
                message(player, "invalid");
                return;
            }
            boolean removed = RailSignalState.get(world).toggle(start, clicked, signal);
            message(player, removed ? "removed" : "added");
            RailSignalService.tick(server);
            LinkWandNetworking.broadcast(world);
        }));
        return ActionResult.SUCCESS;
    }
}
