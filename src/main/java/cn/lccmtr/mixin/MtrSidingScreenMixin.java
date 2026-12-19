package cn.lccmtr.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.ModifyConstant;

@Pseudo
@Mixin(targets = "org.mtr.mod.screen.SidingScreen", remap = false)
abstract class MtrSidingScreenMixin {
    @ModifyConstant(method = "<init>", constant = @Constant(doubleValue = 196.00000000000003), require = 2)
    private static double lccmtr$sliderSteps(double original) { return 1960; }

    @ModifyConstant(method = "init2", constant = @Constant(doubleValue = 1e7), require = 2)
    private double lccmtr$readSlider(double original) { return 1e8; }

    @ModifyConstant(method = "onClose2", constant = @Constant(floatValue = 1e7f), require = 2)
    private float lccmtr$writeSlider(float original) { return 1e8f; }

    @ModifyConstant(method = "onClose2", constant = @Constant(intValue = 8), require = 2)
    private int lccmtr$savePrecision(int original) { return 9; }

    @ModifyConstant(method = "accelerationSliderFormatter", constant = @Constant(doubleValue = 1e7))
    private static double lccmtr$displaySlider(double original) { return 1e8; }

    // The formatter also uses 1 as the second index in String.format's argument array.
    @ModifyArg(method = "accelerationSliderFormatter", at = @At(value = "INVOKE",
            target = "Lorg/mtr/core/tool/Utilities;round(DI)D"), index = 1, require = 2, allow = 2)
    private static int lccmtr$displayPrecision(int original) { return 2; }
}
