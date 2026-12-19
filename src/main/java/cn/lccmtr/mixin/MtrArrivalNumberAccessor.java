package cn.lccmtr.mixin;

import org.mtr.core.generated.operation.ArrivalResponseSchema;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Only override the number on the outgoing arrival, never on the shared Route. */
@Mixin(value = ArrivalResponseSchema.class, remap = false)
public interface MtrArrivalNumberAccessor {
    @Mutable @Accessor("routeNumber") void lccmtr$setTrainNumber(String number);
}
