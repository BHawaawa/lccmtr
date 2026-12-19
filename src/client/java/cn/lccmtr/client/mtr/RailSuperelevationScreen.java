package cn.lccmtr.client.mtr;

import cn.lccmtr.mtr.RailSuperelevationNetworking;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.text.Text;

public final class RailSuperelevationScreen extends Screen {
    private final Screen parent;
    private final long railId;
    private TextFieldWidget degrees;
    private TextFieldWidget gauge;
    private boolean degreesEdited, gaugeEdited;
    private String status = "正在读取轨道超高…";
    private RailSuperelevationScreen(Screen parent, long railId) { super(Text.literal("轨道外轨超高")); this.parent = parent; this.railId = railId; }
    public static void open(long railId) {
        MinecraftClient client = MinecraftClient.getInstance();
        client.execute(() -> { RailSuperelevationScreen screen = new RailSuperelevationScreen(client.currentScreen, railId); client.setScreen(screen); screen.request((byte)0); });
    }
    public static void register() {
        ClientPlayNetworking.registerGlobalReceiver(RailSuperelevationNetworking.EDIT, (client, handler, buffer, sender) -> {
            byte action = buffer.readByte(); long id = buffer.readLong(); double d = buffer.readDouble(); double g = buffer.readDouble(); String message = buffer.readString(256);
            client.execute(() -> {
                if (client.getNetworkHandler() != handler) return;
                if (!(client.currentScreen instanceof RailSuperelevationScreen screen) || screen.railId != id) return;
                if (action != 0 || !screen.degreesEdited) screen.degrees.setText(String.format(java.util.Locale.ROOT, "%.3f", d));
                if (action != 0 || !screen.gaugeEdited) screen.gauge.setText(String.format(java.util.Locale.ROOT, "%.4f", g));
                screen.status = message;
            });
        });
    }
    private void request(byte action) {
        if (!ClientPlayNetworking.canSend(RailSuperelevationNetworking.EDIT)) { status = "服务器未启用轨道超高编辑"; return; }
        var buffer = PacketByteBufs.create();
        buffer.writeByte(action);
        buffer.writeLong(railId);
        buffer.writeDouble(parse(degrees, 0));
        buffer.writeDouble(parse(gauge, 0.7175));
        ClientPlayNetworking.send(RailSuperelevationNetworking.EDIT, buffer);
    }
    private static double parse(TextFieldWidget field, double fallback) { try { return Double.parseDouble(field.getText().trim()); } catch (NumberFormatException ignored) { return fallback; } }
    @Override protected void init() {
        String degreesText = degrees == null ? "0" : degrees.getText();
        String gaugeText = gauge == null ? "0.7175" : gauge.getText();
        int y = height / 2 - 40;
        degrees = new TextFieldWidget(textRenderer, width / 2 - 80, y, 160, 20, Text.literal("角度"));
        degrees.setMaxLength(8);
        degrees.setText(degreesText);
        degrees.setChangedListener(value -> degreesEdited = true);
        addDrawableChild(degrees);
        gauge = new TextFieldWidget(textRenderer, width / 2 - 80, y + 28, 160, 20, Text.literal("半轨距"));
        gauge.setMaxLength(8);
        gauge.setText(gaugeText);
        gauge.setChangedListener(value -> gaugeEdited = true);
        addDrawableChild(gauge);
        addDrawableChild(ButtonWidget.builder(Text.literal("保存"), b -> { request((byte)1); status = "已提交保存"; }).dimensions(width / 2 - 82, y + 58, 78, 20).build());
        addDrawableChild(ButtonWidget.builder(Text.literal("恢复默认"), b -> { request((byte)2); status = "已提交恢复"; }).dimensions(width / 2 + 4, y + 58, 78, 20).build());
        addDrawableChild(ButtonWidget.builder(Text.literal("取消"), b -> close()).dimensions(width / 2 - 39, y + 86, 78, 20).build()); setInitialFocus(degrees);
    }
    @Override public void render(DrawContext context, int mouseX, int mouseY, float delta) { renderBackground(context); context.drawCenteredTextWithShadow(textRenderer, title, width / 2, height / 2 - 78, 0xffffff); context.drawCenteredTextWithShadow(textRenderer, Text.literal("正值表示沿轨道前进方向右侧抬高"), width / 2, height / 2 - 64, 0xaaaaaa); context.drawCenteredTextWithShadow(textRenderer, Text.literal("超高角度（度）"), width / 2 - 120, height / 2 - 45, 0xdddddd); context.drawCenteredTextWithShadow(textRenderer, Text.literal("半轨距（格）"), width / 2 - 120, height / 2 - 17, 0xdddddd); context.drawCenteredTextWithShadow(textRenderer, Text.literal(status), width / 2, height / 2 + 112, 0xffdd88); super.render(context, mouseX, mouseY, delta); }
    @Override public void close() { client.setScreen(parent); }
}
