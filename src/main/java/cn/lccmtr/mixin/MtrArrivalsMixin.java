package cn.lccmtr.mixin;

import cn.lccmtr.mtr.TimetableService;
import org.mtr.core.generated.operation.ArrivalsRequestSchema;
import org.mtr.core.operation.ArrivalResponse;
import org.mtr.core.operation.ArrivalsRequest;
import org.mtr.core.operation.ArrivalsResponse;
import org.mtr.core.simulation.Simulator;
import org.mtr.libraries.it.unimi.dsi.fastutil.longs.LongAVLTreeSet;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectAVLTreeSet;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.spongepowered.asm.mixin.injection.callback.LocalCapture;

@Mixin(value = ArrivalsRequest.class, remap = false)
abstract class MtrArrivalsMixin extends ArrivalsRequestSchema {
    private MtrArrivalsMixin() { super(0, 0); }

    // Private duty paths are intentionally absent from Route.depots. Use the resolved
    // platform set (including station and hex queries) before MTR sorts and limits results.
    @Inject(method = "getArrivals", at = @At(value = "INVOKE", target = "Ljava/util/Collections;sort(Ljava/util/List;)V"),
            locals = LocalCapture.CAPTURE_FAILHARD)
    private void lccmtr$includeDuties(Simulator sim, CallbackInfoReturnable<ArrivalsResponse> ci,
                                       ObjectArrayList<ArrivalResponse> arrivals, ObjectAVLTreeSet<String> visited,
                                       LongAVLTreeSet platforms) {
        TimetableService.addArrivals(sim, platforms, maxCountPerPlatform, arrivals);
    }
}
