package cn.lccmtr.mixin;

import cn.lccmtr.mtr.rail.RailPoseExtra;
import cn.lccmtr.mtr.rail.RailPoseExtraHolder;
import org.mtr.core.data.Position;
import org.mtr.core.data.Rail;
import org.mtr.core.generated.data.RailSchema;
import org.mtr.core.serializer.ReaderBase;
import org.mtr.core.serializer.WriterBase;
import org.mtr.core.tool.Angle;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(value = RailSchema.class, remap = false)
public abstract class MtrRailSchemaPoseMixin implements RailPoseExtraHolder {
    @Shadow @Final protected Position position1;
    @Shadow @Final protected Position position2;
    @Shadow @Final protected Angle angle1;
    @Shadow @Final protected Angle angle2;
    @Shadow @Final protected Rail.Shape shape;
    @Shadow @Final protected double verticalRadius;

    @Unique private RailPoseExtra lccmtr$pose;

    @Inject(method = "<init>(Lorg/mtr/core/serializer/ReaderBase;)V", at = @At("TAIL"), remap = false)
    private void lccmtr$readPose(ReaderBase reader, CallbackInfo ci) {
        lccmtr$pose = RailPoseExtra.decode(reader.getString(RailPoseExtra.KEY, ""));
    }

    @Inject(method = "serializeData", at = @At("TAIL"), remap = false)
    private void lccmtr$writePose(WriterBase writer, CallbackInfo ci) {
        RailPoseExtra pose = getFangSuPose();
        if (pose.shouldPersist()) writer.writeString(RailPoseExtra.KEY, pose.encode());
    }

    @Override public RailPoseExtra getFangSuPose() { return lccmtr$pose == null ? RailPoseExtra.DEFAULT : lccmtr$pose; }
    @Override public void setFangSuPose(RailPoseExtra pose) { lccmtr$pose = pose == null ? RailPoseExtra.DEFAULT : pose; }
    @Override public Position fangsu$getPosition1() { return position1; }
    @Override public Position fangsu$getPosition2() { return position2; }
    @Override public Angle fangsu$getAngle1() { return angle1; }
    @Override public Angle fangsu$getAngle2() { return angle2; }
    @Override public Rail.Shape fangsu$getShape() { return shape; }
    @Override public double fangsu$getVerticalRadius() { return verticalRadius; }
}
