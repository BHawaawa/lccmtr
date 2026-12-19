package cn.lccmtr.mixin;

import cn.lccmtr.mtr.rail.FangSuRailMath;
import cn.lccmtr.mtr.rail.RailPoseExtra;
import cn.lccmtr.mtr.rail.RailPoseExtraHolder;
import org.mtr.core.data.Position;
import org.mtr.core.data.Rail;
import org.mtr.core.data.RailMath;
import org.mtr.core.serializer.ReaderBase;
import org.mtr.core.tool.Angle;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(value = Rail.class, remap = false)
public abstract class MtrRailPoseMixin implements RailPoseExtraHolder {
    @Shadow @Final @Mutable public RailMath railMath;

    @Redirect(method = "<init>", at = @At(value = "NEW", target = "(Lorg/mtr/core/data/Position;Lorg/mtr/core/tool/Angle;Lorg/mtr/core/data/Position;Lorg/mtr/core/tool/Angle;Lorg/mtr/core/data/Rail$Shape;D)Lorg/mtr/core/data/RailMath;"), require = 0, remap = false)
    private RailMath lccmtr$redirectRailMath(Position first, Angle firstAngle, Position second, Angle secondAngle, Rail.Shape shape, double verticalRadius) {
        RailPoseExtra pose = getFangSuPose();
        if (!pose.affectsGeometry()) return new RailMath(first, firstAngle, second, secondAngle, shape, verticalRadius);
        boolean firstIsPosition1 = fangsu$getPosition1().equals(first);
        return new FangSuRailMath(first, firstAngle, second, secondAngle, shape, verticalRadius, pose, firstIsPosition1);
    }

    @Inject(method = "<init>(Lorg/mtr/core/serializer/ReaderBase;)V", at = @At("RETURN"), require = 0, remap = false)
    private void lccmtr$rebuildAfterDeserialize(ReaderBase reader, CallbackInfo ci) {
        lccmtr$rebuildIfNeeded();
    }

    @Unique private void lccmtr$rebuildIfNeeded() {
        if (getFangSuPose().affectsGeometry() && !(railMath instanceof FangSuRailMath)) rebuildRailMath();
    }

    @Override public void rebuildRailMath() {
        RailPoseExtra pose = getFangSuPose();
        Position p1 = fangsu$getPosition1();
        Position p2 = fangsu$getPosition2();
        Angle a1 = fangsu$getAngle1();
        Angle a2 = fangsu$getAngle2();
        boolean firstIsPosition1 = p1.compareTo(p2) <= 0;
        Position first = firstIsPosition1 ? p1 : p2;
        Position second = firstIsPosition1 ? p2 : p1;
        Angle firstAngle = firstIsPosition1 ? a1 : a2;
        Angle secondAngle = firstIsPosition1 ? a2 : a1;
        if (!pose.affectsGeometry()) railMath = new RailMath(first, firstAngle, second, secondAngle, fangsu$getShape(), fangsu$getVerticalRadius());
        else railMath = new FangSuRailMath(first, firstAngle, second, secondAngle, fangsu$getShape(), fangsu$getVerticalRadius(), pose, firstIsPosition1);
    }
}
