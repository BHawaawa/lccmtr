package cn.lccmtr.client.mixin;

import cn.lccmtr.client.mtr.MtrDriverHud;
import org.mtr.mod.data.VehicleExtension;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "org.mtr.mod.render.DrivingGuiRenderer", remap = false)
public abstract class MtrDrivingGuiRendererMixin {
    @Shadow
    private static VehicleExtension vehicle;

    @Inject(method = "render", at = @At("HEAD"), cancellable = true, remap = false)
    private static void lccmtr$hideAutomaticSpeedometer(CallbackInfo ci) {
        if (MtrDriverHud.shouldSuppressMtrSpeedometer()) {
            ci.cancel();
            return;
        }
        // The ATS ring lights up orange once the train can no longer stop at its stopping point;
        // mirror that stop-prompt lamp on the top signal panel for as long as MTR's dashboard is shown.
        if (vehicle != null) MtrDriverHud.observeMtrStopLamp(vehicle.isVehiclePastSafeStoppingDistance());
    }
}
