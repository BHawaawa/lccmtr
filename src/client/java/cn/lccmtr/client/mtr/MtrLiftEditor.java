package cn.lccmtr.client.mtr;

import cn.lccmtr.mtr.MtrLiftSettings;
import com.google.gson.Gson;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.text.Text;

final class MtrLiftEditor extends Screen {
    private record Edit(String liftId, MtrLiftSettings.Profile profile, MtrLiftSettings.Cabin cabin) { }
    private static final Gson JSON = new Gson();
    private static final String[] LABELS = {"加速度", "最高速度", "高度", "宽度", "深度", "旋转角度", "X 偏移", "Y 偏移", "Z 偏移", "显示屏颜色"};
    private final MtrLiftSettings.LiftEntry entry;
    private final TextFieldWidget[] fields = new TextFieldWidget[LABELS.length];
    private boolean opaque, doubleSided;
    private String error = "";

    MtrLiftEditor(String data) {
        super(Text.literal("电梯设置"));
        entry = JSON.fromJson(data, MtrLiftSettings.LiftEntry.class);
        opaque = entry.profile().opaque();
        doubleSided = entry.cabin().doubleSided();
    }

    @Override protected void init() {
        var profile = entry.profile();
        var cabin = entry.cabin();
        String[] values = { Double.toString(profile.acceleration()), Double.toString(profile.speed()),
                Double.toString(cabin.height()), Double.toString(cabin.width()), Double.toString(cabin.depth()), Double.toString(cabin.angle()),
                Double.toString(cabin.offsetX()), Double.toString(cabin.offsetY()), Double.toString(cabin.offsetZ()), profile.color() };
        int panel = Math.min(width - 16, 330);
        int x = (width - panel) / 2;
        int column = panel / 2;
        for (int i = 0; i < fields.length; i++) {
            String value = fields[i] == null ? values[i] : fields[i].getText();
            fields[i] = new TextFieldWidget(textRenderer, x + i % 2 * column + 64, 28 + i / 2 * 22, column - 68, 18, Text.literal(LABELS[i]));
            fields[i].setMaxLength(24);
            fields[i].setText(value);
            addDrawableChild(fields[i]);
        }
        addDrawableChild(ButtonWidget.builder(materialLabel(), button -> { opaque = !opaque; button.setMessage(materialLabel()); })
                .dimensions(x, 140, column - 4, 20).build());
        addDrawableChild(ButtonWidget.builder(doorsLabel(), button -> { doubleSided = !doubleSided; button.setMessage(doorsLabel()); })
                .dimensions(x + column, 140, column - 4, 20).build());
        addDrawableChild(ButtonWidget.builder(Text.literal("保存"), button -> save()).dimensions(x, 164, column - 4, 20).build());
        addDrawableChild(ButtonWidget.builder(Text.literal("取消"), button -> close()).dimensions(x + column, 164, column - 4, 20).build());
    }

    private Text materialLabel() { return Text.literal(opaque ? "不透明轿厢" : "使用原材质"); }
    private Text doorsLabel() { return Text.literal(doubleSided ? "双面开门" : "单面开门"); }
    private double number(int index) { return Double.parseDouble(fields[index].getText()); }

    private void save() {
        try {
            var profile = new MtrLiftSettings.Profile(number(0), number(1), opaque, fields[9].getText());
            var cabin = new MtrLiftSettings.Cabin(number(2), number(3), number(4), number(6), number(7), number(8), number(5), doubleSided);
            var buffer = PacketByteBufs.create();
            buffer.writeString(JSON.toJson(new Edit(entry.id(), profile, cabin)));
            ClientPlayNetworking.send(MtrLiftSettings.EDITOR, buffer);
            close();
        } catch (NumberFormatException invalid) { error = "请输入有效数字"; }
        catch (IllegalArgumentException invalid) { error = invalid.getMessage(); }
    }

    @Override public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        renderBackground(context);
        context.drawCenteredTextWithShadow(textRenderer, title.copy().append(" · " + entry.name()), width / 2, 10, 0xffffff);
        for (int i = 0; i < fields.length; i++) context.drawTextWithShadow(textRenderer, LABELS[i], fields[i].getX() - 64, fields[i].getY() + 5, 0xcdd6ea);
        context.drawCenteredTextWithShadow(textRenderer, error, width / 2, 190, 0xffa09a);
        super.render(context, mouseX, mouseY, delta);
    }
}
