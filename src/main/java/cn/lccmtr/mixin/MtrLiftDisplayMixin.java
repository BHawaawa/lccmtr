package cn.lccmtr.mixin;

import cn.lccmtr.mtr.MtrLiftSettings;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import java.util.function.BiConsumer;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;

@Pseudo
@Mixin(targets = "org.mtr.mod.render.RenderLifts", remap = false)
abstract class MtrLiftDisplayMixin {
    @Inject(method = "lambda$render$6", at = @At("HEAD"))
    private static void lccmtr$beginCabin(boolean debug, @Coerce Object world, @Coerce Object list, @Coerce Object camera,
                                        @Coerce Object position, boolean riding, @Coerce Object player, long elapsed,
                                        @Coerce Object wrapper, CallbackInfo callback) {
        MtrLiftSettings.beginCabin(wrapper);
    }

    @Inject(method = "lambda$render$6", at = @At("RETURN"))
    private static void lccmtr$endCabin(CallbackInfo callback) { MtrLiftSettings.endCabin(); }

    @Inject(method = "renderLiftDisplay", at = @At("HEAD"))
    private static void lccmtr$beginDisplay(@Coerce Object transformations, @Coerce Object world, @Coerce Object lift,
                                           float width, float height, CallbackInfo callback) { MtrLiftSettings.beginDisplay(lift); }

    @Inject(method = "renderLiftDisplay", at = @At("RETURN"))
    private static void lccmtr$endDisplay(CallbackInfo callback) { MtrLiftSettings.endDisplay(); }

    @ModifyArg(method = "renderLiftDisplay", at = @At(value = "INVOKE", target = "Lorg/mtr/mod/render/MainRenderer;scheduleRender(Lorg/mtr/mod/render/QueuedRenderLayer;Ljava/util/function/BiConsumer;)V"), index = 1)
    private static BiConsumer<Object, Object> lccmtr$textRenderer(BiConsumer<Object, Object> renderer) { return MtrLiftSettings.captureDisplay(renderer); }

    @ModifyArg(method = "renderLiftDisplay", at = @At(value = "INVOKE", target = "Lorg/mtr/mod/render/MainRenderer;scheduleRender(Lorg/mtr/mapping/holder/Identifier;ZLorg/mtr/mod/render/QueuedRenderLayer;Ljava/util/function/BiConsumer;)V"), index = 3)
    private static BiConsumer<Object, Object> lccmtr$arrowRenderer(BiConsumer<Object, Object> renderer) { return MtrLiftSettings.captureDisplay(renderer); }

    @ModifyConstant(method = {"lambda$renderLiftDisplay$10", "lambda$renderLiftDisplay$11"}, constant = @Constant(intValue = 0xffff0000))
    private static int lccmtr$displayColor(int original) { return MtrLiftSettings.displayColor(); }
}
