package cn.lccmtr.client.yunbei;

import cn.lccmtr.Lccmtr;
import cn.lccmtr.mtr.MtrOperations;
import cn.lccmtr.yunbei.LinkWandNetworking;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import net.minecraft.client.gui.screen.Screen;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class YunbeiSignalClient {
    private record Binding(BlockPos start, BlockPos end, List<BlockPos> signals) { }
    private static List<Binding> bindings = List.of();
    private static final Map<Binding, List<Vec3d>> CURVES = new HashMap<>();
    private static Identifier dimension;
    private static final Map<String, Boolean> RAILWAY_MODES = new HashMap<>();
    public static boolean railwayMode(String group) { return RAILWAY_MODES.getOrDefault(group, false); }
    public static void setRailwayMode(String group, boolean value) { RAILWAY_MODES.put(group, value); }
    private static long refresh;

    private YunbeiSignalClient() { }

    public static void register() {
        ClientPlayNetworking.registerGlobalReceiver(LinkWandNetworking.SYNC, (client, handler, buf, sender) -> {
            Identifier world = buf.readIdentifier();
            var next = buf.readList(b -> new Binding(b.readBlockPos(), b.readBlockPos(), b.readList(PacketByteBuf::readBlockPos)));
            int modes = buf.readVarInt();
            var modeGroups = new HashMap<String, Boolean>();
            for (int i = 0; i < modes; i++) { modeGroups.put(buf.readString(128), true); buf.readLong(); }
            client.execute(() -> {
                dimension = world;
                RAILWAY_MODES.clear(); RAILWAY_MODES.putAll(modeGroups);
                bindings = next;
                CURVES.clear();
            });
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            RAILWAY_MODES.clear();
            bindings = List.of();
            CURVES.clear();
            refresh = 0;
        });
        WorldRenderEvents.AFTER_ENTITIES.register(YunbeiSignalClient::render);
    }

    private static void render(WorldRenderContext context) {
        var player = MinecraftClient.getInstance().player;
        if (bindings.isEmpty() || player == null || !context.world().getRegistryKey().getValue().equals(dimension)) return;
        if (!player.getMainHandStack().isOf(Lccmtr.YUNBEI_LINK_WAND)
                && !player.getOffHandStack().isOf(Lccmtr.YUNBEI_LINK_WAND)) return;
        if (context.world().getTime() >= refresh) {
            CURVES.clear();
            refresh = context.world().getTime() + 40;
        }
        Vec3d camera = context.camera().getPos();
        MatrixStack matrices = context.matrixStack();
        VertexConsumer lines = context.consumers().getBuffer(RenderLayer.getLines());
        for (Binding binding : bindings) {
            if (!new Box(binding.start(), binding.end()).expand(192).contains(camera)
                    && binding.signals().stream().noneMatch(pos -> pos.isWithinDistance(camera, 192))) continue;
            var points = CURVES.computeIfAbsent(binding, key -> MtrOperations.clientCurve(key.start(), key.end()));
            for (BlockPos node : List.of(binding.start(), binding.end())) {
                WorldRenderer.drawBox(matrices, lines, new Box(node).expand(0.01).offset(camera.negate()), 0.1f, 0.9f, 1, 1);
            }
            for (int i = 1; i < points.size(); i++) {
                line(lines, matrices.peek(), camera, points.get(i - 1), points.get(i), 0.1f, 0.9f, 1);
            }
            Vec3d mid = points.size() == 2 ? points.get(0).lerp(points.get(1), 0.5) : points.get(points.size() / 2);
            for (BlockPos signal : binding.signals()) {
                line(lines, matrices.peek(), camera, mid, signal.toCenterPos(), 1, 0.45f, 0.1f);
            }
        }
    }

    private static void line(VertexConsumer out, MatrixStack.Entry matrix, Vec3d camera, Vec3d a, Vec3d b,
                             float r, float g, float blue) {
        Vec3d normal = b.subtract(a).normalize();
        for (Vec3d point : List.of(a, b)) {
            Vec3d v = point.subtract(camera);
            out.vertex(matrix.getPositionMatrix(), (float) v.x, (float) v.y, (float) v.z).color(r, g, blue, 1f)
                    .normal(matrix.getNormalMatrix(), (float) normal.x, (float) normal.y, (float) normal.z).next();
        }
    }
}
