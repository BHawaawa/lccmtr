package cn.lccmtr.mixin;

import cn.lccmtr.mtr.MtrOperations;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "org.mtr.core.simulation.Simulator", remap = false)
abstract class YunbeiSimulatorMixin {
    @Inject(method = "tick(J)V", at = @At("HEAD"))
    private void lccmtr$reserveRedSignals(long elapsed, CallbackInfo ci) {
        MtrOperations.reserveRedSignals(this);
        MtrOperations.updateCrossingStates(this);
    }
}
