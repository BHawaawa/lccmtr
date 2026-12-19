package cn.lccmtr.client.mtr;

import cn.lccmtr.Lccmtr;
import cn.lccmtr.mtr.RailSpeedLimitNetworking;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.text.Text;

/** Small editor opened after using the MTR brush on a rail. */
public final class RailSpeedLimitScreen extends Screen {
    private final Screen parent;
    private final long railId;
    private TextFieldWidget input;
    private boolean inputEdited;
    private String status = "正在读取轨道限速…";

    private RailSpeedLimitScreen(Screen parent, long railId) {
        super(Text.literal("轨道自定义限速"));
        this.parent = parent;
        this.railId = railId;
    }

    public static void open(long railId) {
        MinecraftClient client = MinecraftClient.getInstance();
        client.execute(() -> {
            if (client.currentScreen instanceof RailSpeedLimitScreen) return;
            RailSpeedLimitScreen screen = new RailSpeedLimitScreen(client.currentScreen, railId);
            client.setScreen(screen);
            screen.request(false);
        });
    }

    public static void register() {
        ClientPlayNetworking.registerGlobalReceiver(RailSpeedLimitNetworking.EDIT, (client, handler, buffer, sender) -> {
            byte action = buffer.readByte();
            long railId = buffer.readLong();
            int kmh = buffer.readInt();
            String message = buffer.readString(256);
            client.execute(() -> {
                if (client.getNetworkHandler() != handler) return;
                if (!(client.currentScreen instanceof RailSpeedLimitScreen screen) || screen.railId != railId) return;
                if (action != 0 || !screen.inputEdited) screen.input.setText(Integer.toString(kmh));
                screen.status = message;
            });
        });
    }

    private void request(boolean save) {
        if (!ClientPlayNetworking.canSend(RailSpeedLimitNetworking.EDIT)) {
            status = "服务器未启用轨道限速编辑";
            return;
        }
        var buffer = PacketByteBufs.create();
        buffer.writeByte(save ? 1 : 0).writeLong(railId).writeInt(save ? parse() : 0);
        ClientPlayNetworking.send(RailSpeedLimitNetworking.EDIT, buffer);
    }

    private int parse() {
        try {
            return Math.max(1, Math.min(1000, Integer.parseInt(input.getText().trim())));
        } catch (NumberFormatException ignored) {
            return 80;
        }
    }

    @Override protected void init() {
        String speedText = input == null ? "80" : input.getText();
        int y = height / 2 - 24;
        input = new TextFieldWidget(textRenderer, width / 2 - 80, y, 160, 20, Text.literal("km/h"));
        input.setText(speedText);
        input.setMaxLength(4);
        input.setTextPredicate(value -> value.isEmpty() || value.matches("\\d{1,4}"));
        input.setChangedListener(value -> inputEdited = true);
        addDrawableChild(input);
        addDrawableChild(ButtonWidget.builder(Text.literal("保存"), button -> {
            request(true);
            status = "已提交保存";
        }).dimensions(width / 2 - 82, y + 30, 78, 20).build());
        addDrawableChild(ButtonWidget.builder(Text.literal("恢复 MTR 原生"), button -> {
            if (ClientPlayNetworking.canSend(RailSpeedLimitNetworking.EDIT)) {
                var buffer = PacketByteBufs.create();
                buffer.writeByte(2).writeLong(railId).writeInt(0);
                ClientPlayNetworking.send(RailSpeedLimitNetworking.EDIT, buffer);
                status = "已恢复 MTR 原生速度等级";
            }
        }).dimensions(width / 2 + 4, y + 30, 126, 20).build());
        addDrawableChild(ButtonWidget.builder(Text.literal("编辑轨道超高"), button -> RailSuperelevationScreen.open(railId))
                .dimensions(width / 2 - 82, y + 58, 126, 20).build());
        addDrawableChild(ButtonWidget.builder(Text.literal("取消"), button -> close()).dimensions(width / 2 + 4, y + 58, 78, 20).build());
        setInitialFocus(input);
    }

    @Override public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        renderBackground(context);
        context.drawCenteredTextWithShadow(textRenderer, title, width / 2, height / 2 - 58, 0xffffff);
        context.drawCenteredTextWithShadow(textRenderer, Text.literal("请输入 1–1000 km/h，轨道 ID " + railId), width / 2, height / 2 - 42, 0xaaaaaa);
        context.drawCenteredTextWithShadow(textRenderer, Text.literal(status), width / 2, height / 2 + 88, 0xffdd88);
        super.render(context, mouseX, mouseY, delta);
    }

    @Override public void close() { client.setScreen(parent); }
}
