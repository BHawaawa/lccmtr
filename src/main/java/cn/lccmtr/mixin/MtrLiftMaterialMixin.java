package cn.lccmtr.mixin;

import cn.lccmtr.mtr.MtrLiftSettings;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "org.mtr.mod.resource.LiftResource", remap = false)
abstract class MtrLiftMaterialMixin {
    @Inject(method = "getTexture", at = @At("HEAD"), cancellable = true)
    private void lccmtr$cabinMaterial(CallbackInfoReturnable<Object> result) {
        Object texture = MtrLiftSettings.liftTexture();
        if (texture != null) result.setReturnValue(texture);
    }
}
