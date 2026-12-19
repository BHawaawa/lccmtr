package cn.lccmtr.client.mixin;

import cn.lccmtr.client.mtr.MtrDriverHud;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Keeps the driver's selected side visible when MTR renders the two door animations. */
@Pseudo
@Mixin(targets = "org.mtr.mod.model.ModelTrainBase", remap = false)
abstract class MtrModelTrainBaseMixin {
    @ModifyVariable(method = "render(Lorg/mtr/mod/render/StoredMatrixTransformations;Lorg/mtr/core/data/NameColorDataBase;Lorg/mtr/mapping/holder/Identifier;IFFZIIZZZZZ)V", at = @At("HEAD"), ordinal = 0, argsOnly = true, remap = false)
    private float lccmtr$filterLeftDoor(float value) {
        return MtrDriverHud.doorSide() == 2 ? 0 : value;
    }

    @ModifyVariable(method = "render(Lorg/mtr/mod/render/StoredMatrixTransformations;Lorg/mtr/core/data/NameColorDataBase;Lorg/mtr/mapping/holder/Identifier;IFFZIIZZZZZ)V", at = @At("HEAD"), ordinal = 1, argsOnly = true, remap = false)
    private float lccmtr$filterRightDoor(float value) {
        return MtrDriverHud.doorSide() == 1 ? 0 : value;
    }
}
