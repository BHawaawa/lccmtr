package cn.lccmtr.mtr;

import cn.lccmtr.Lccmtr;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.sound.SoundEvents;

import java.util.Collection;
import java.util.Map;

import static cn.lccmtr.mtr.MtrAccess.*;

/** Server side operations for brush-edited rail speed limits. */
public final class RailSpeedLimitNetworking {
    public static final Identifier EDIT = Lccmtr.id("mtr_rail_speed_limit");
    private RailSpeedLimitNetworking() { }

    public static void register() {
        ServerPlayNetworking.registerGlobalReceiver(EDIT, (server, player, handler, buffer, responseSender) -> {
            byte action = buffer.readByte();
            long railId = buffer.readLong();
            int kmh = buffer.readInt();
            if (buffer.isReadable() || action < 0 || action > 2) return;
            server.execute(() -> {
                if (!player.hasPermissionLevel(2)) {
                    player.sendMessage(Text.literal("需要管理员权限才能编辑轨道限速"), true);
                    return;
                }
                String dimension = MtrCommands.dimension(player.getServerWorld().getRegistryKey().getValue());
                MtrOperations.submit(dimension, sim -> {
                    Object rail = ((Map<?, ?>) get(sim, "railIdMap")).get(railId);
                    if (rail == null) throw new IllegalArgumentException("找不到轨道 " + railId);
                    if (action == 0) {
                        Integer configured = MtrTuning.speedLimit(dimension, railId);
                        return configured == null ? nativeSpeed(rail) : configured;
                    }
                    if (action == 1) {
                        MtrOperations.setSpeedLimit(sim, railId, kmh);
                        return kmh;
                    }
                    MtrOperations.clearSpeedLimit(sim, railId);
                    return nativeSpeed(rail);
                }, value -> server.execute(() -> reply(player, action, railId, value, "已更新轨道限速")),
                        error -> server.execute(() -> player.sendMessage(Text.literal(error), true)));
            });
        });
    }

    private static int nativeSpeed(Object rail) {
        try {
            return (int) Math.round(((Number) call(rail, "getSpeedLimitKilometersPerHour", new Class<?>[]{boolean.class}, false)).doubleValue());
        } catch (RuntimeException ignored) {
            return 80;
        }
    }

    private static void reply(ServerPlayerEntity player, byte action, long railId, int kmh, String message) {
        if (!ServerPlayNetworking.canSend(player, EDIT)) return;
        var buffer = PacketByteBufs.create();
        buffer.writeByte(action);
        buffer.writeLong(railId);
        buffer.writeInt(kmh);
        buffer.writeString(message, 256);
        ServerPlayNetworking.send(player, EDIT, buffer);
    }
}
