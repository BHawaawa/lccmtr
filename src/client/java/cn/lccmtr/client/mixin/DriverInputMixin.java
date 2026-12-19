package cn.lccmtr.client.mixin;

import cn.lccmtr.client.mtr.MtrDriverHud;
import net.minecraft.client.MinecraftClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// Driver door controls take precedence over general item-use handlers while driving.
@Mixin(value = MinecraftClient.class, priority = 1100)
public abstract class DriverInputMixin {
    @Inject(method = "doItemUse", at = @At("HEAD"), cancellable = true)
    private void lccmtr$rightDoor(CallbackInfo ci) {
        if (MtrDriverHud.shouldConsumeDoorInput(false)) ci.cancel();
    }

    @Inject(method = "doAttack", at = @At("HEAD"), cancellable = true)
    private void lccmtr$leftDoor(CallbackInfoReturnable<Boolean> ci) {
        if (MtrDriverHud.shouldConsumeDoorInput(true)) ci.setReturnValue(false);
    }
}
