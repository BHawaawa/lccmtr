package cn.lccmtr.mtr;

import cn.lccmtr.Lccmtr;
import cn.lccmtr.mtr.rail.RailPoseExtra;
import cn.lccmtr.mtr.rail.RailPoseExtraHolder;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;

import java.util.Map;

import static cn.lccmtr.mtr.MtrAccess.get;

/** Server side persistence and synchronization for rail superelevation. */
public final class RailSuperelevationNetworking {
    public static final Identifier EDIT = Lccmtr.id("mtr_rail_superelevation");
    private RailSuperelevationNetworking() { }

    public static void register() {
        ServerPlayNetworking.registerGlobalReceiver(EDIT, (server, player, handler, buffer, responseSender) -> {
            byte action = buffer.readByte();
            long railId = buffer.readLong();
            double degrees = buffer.readDouble();
            double halfGauge = buffer.readDouble();
            if (buffer.isReadable() || action < 0 || action > 2) return;
            server.execute(() -> {
                if (!player.hasPermissionLevel(2)) {
                    player.sendMessage(Text.literal("需要管理员权限才能编辑轨道超高"), true);
                    return;
                }
                String dimension = MtrCommands.dimension(player.getServerWorld().getRegistryKey().getValue());
                MtrOperations.submit(dimension, sim -> {
                    Object rail = ((Map<?, ?>) get(sim, "railIdMap")).get(railId);
                    if (rail == null) throw new IllegalArgumentException("找不到轨道 " + railId);
                    RailPoseExtraHolder holder = (RailPoseExtraHolder) rail;
                    RailPoseExtra pose = action == 2 ? RailPoseExtra.DEFAULT : holder.getFangSuPose();
                    if (action == 1) {
                        double clamped = Math.max(-RailPoseExtra.MAX_RAIL_TILT_DEGREES, Math.min(RailPoseExtra.MAX_RAIL_TILT_DEGREES, degrees));
                        double gauge = Math.max(0.1, Math.min(5.0, halfGauge));
                        pose = pose.withRailTilt(clamped, clamped, clamped, 0.5, gauge);
                        holder.setFangSuPose(pose);
                        holder.rebuildRailMath();
                    } else if (action == 2) {
                        holder.setFangSuPose(RailPoseExtra.DEFAULT);
                        holder.rebuildRailMath();
                    }
                    RailPoseExtra result = holder.getFangSuPose();
                    return new double[]{result.hasRailTilt() ? result.railTiltStartDegrees : 0.0, result.halfGauge};
                }, value -> server.execute(() -> reply(player, action, railId, value[0], value[1], action == 0 ? "已读取轨道超高" : action == 2 ? "已恢复无超高" : "已保存轨道超高")),
                        error -> server.execute(() -> player.sendMessage(Text.literal(error), true)));
            });
        });
    }

    private static void reply(ServerPlayerEntity player, byte action, long railId, double degrees, double halfGauge, String message) {
        if (!ServerPlayNetworking.canSend(player, EDIT)) return;
        var buffer = PacketByteBufs.create();
        buffer.writeByte(action);
        buffer.writeLong(railId);
        buffer.writeDouble(degrees);
        buffer.writeDouble(halfGauge);
        buffer.writeString(message, 256);
        ServerPlayNetworking.send(player, EDIT, buffer);
    }
}
