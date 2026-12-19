package cn.lccmtr.client.mtr;

import cn.lccmtr.mtr.MtrCommands;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.text.Text;

/** Adds controls to the MTR side track screen without linking optional MTR classes. */
final class SidingDrivingScreen {
    private static final String SCREEN_TYPE = "org.mtr.mod.screen.SidingScreen";
    private record Controls(Screen screen, long id, ButtonWidget mode, ButtonWidget oneWay) { }
    private static Controls controls;
    private static boolean shunt, ignoreOneWay;

    private SidingDrivingScreen() { }

    static void register() {
        ServiceScreen.register();
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (!screen.getClass().getName().equals(SCREEN_TYPE) || !ClientPlayNetworking.canSend(MtrCommands.SIDING)) return;
            if (client.player == null || !client.player.hasPermissionLevel(2)) return;
            long id = sidingId(screen);
            int buttonWidth = Math.min(156, (width - 16) / 2);
            int left = (width - buttonWidth * 2 - 4) / 2;
            int y = height - 25;
            ButtonWidget mode = ButtonWidget.builder(Text.literal("读取驾驶模式…"), button -> send(1, !shunt))
                    .dimensions(left, y, buttonWidth, 20).build();
            ButtonWidget oneWay = ButtonWidget.builder(Text.literal("读取车厂调车设置…"), button -> send(2, !ignoreOneWay))
                    .dimensions(left + buttonWidth + 4, y, buttonWidth, 20).build();
            controls = new Controls(screen, id, mode, oneWay);
            mode.active = false;
            oneWay.active = false;
            Screens.getButtons(screen).add(mode);
            Screens.getButtons(screen).add(oneWay);
            ScreenEvents.remove(screen).register(closed -> {
                if (controls != null && controls.screen() == closed) controls = null;
            });
            send(0, false);
        });
        ClientPlayNetworking.registerGlobalReceiver(MtrCommands.SIDING, (client, handler, buffer, sender) -> {
            long id = buffer.readLong();
            boolean newShunt = buffer.readBoolean();
            boolean newIgnore = buffer.readBoolean();
            client.execute(() -> {
                Controls open = controls;
                if (client.getNetworkHandler() != handler || open == null || open.screen() != client.currentScreen || open.id() != id) return;
                shunt = newShunt;
                ignoreOneWay = newIgnore;
                open.mode().setMessage(Text.literal(shunt ? "手动驾驶：调车" : "手动驾驶：按线路"));
                open.oneWay().setMessage(Text.literal(ignoreOneWay ? "车厂：忽略单向限制" : "车厂：遵守单向限制"));
                open.mode().active = true;
                open.oneWay().active = true;
            });
        });
    }

    private static void send(int action, boolean value) {
        var packet = PacketByteBufs.create();
        packet.writeLong(controls.id());
        packet.writeByte(action);
        if (action != 0) packet.writeBoolean(value);
        ClientPlayNetworking.send(MtrCommands.SIDING, packet);
    }

    private static long sidingId(Screen screen) {
        try {
            var field = screen.getClass().getSuperclass().getDeclaredField("savedRailBase");
            field.setAccessible(true);
            Object siding = field.get(screen);
            return ((Number) siding.getClass().getMethod("getId").invoke(siding)).longValue();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("无法读取 MTR 侧线", e);
        }
    }
}
