package cn.lccmtr.client.mtr;

import cn.lccmtr.Lccmtr;
import cn.lccmtr.mtr.MtrLiftSettings;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.text.Text;

final class MtrLiftScreenButton {
    private MtrLiftScreenButton() { }

    static void register() {
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (!screen.getClass().getName().equals("org.mtr.mod.screen.LiftCustomizationScreen")
                    || !ClientPlayNetworking.canSend(MtrLiftSettings.OPEN_EDITOR)
                    || client.player == null || !client.player.hasPermissionLevel(2)) return;
            try {
                var field = screen.getClass().getDeclaredField("lift");
                field.setAccessible(true);
                Object lift = field.get(screen);
                long liftId = ((Number) lift.getClass().getMethod("getId").invoke(lift)).longValue();
                Screens.getButtons(screen).add(ButtonWidget.builder(Text.literal("高级电梯设置"), button -> {
                    var packet = PacketByteBufs.create();
                    packet.writeLong(liftId);
                    ClientPlayNetworking.send(MtrLiftSettings.OPEN_EDITOR, packet);
                }).dimensions(width - 126, 6, 120, 20).build());
            } catch (ReflectiveOperationException error) {
                Lccmtr.LOGGER.warn("Could not read lift from MTR customization screen", error);
            }
        });
    }
}
