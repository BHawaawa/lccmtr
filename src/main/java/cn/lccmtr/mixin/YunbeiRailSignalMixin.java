package cn.lccmtr.mixin;

import cn.lccmtr.mtr.MtrOperations;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "org.mtr.core.data.Vehicle", remap = false)
abstract class YunbeiRailSignalMixin {
    @Inject(method = "checkAndBlockSignal", at = @At("HEAD"), cancellable = true, require = 1)
    private void lccmtr$yunbeiSignal(int index, @Coerce Object vehiclePositions, boolean reserve, boolean checkCurrentOnly, CallbackInfoReturnable<Boolean> callback) {
        if (MtrOperations.blockedByLight(this, index)) callback.setReturnValue(true);
    }
}
