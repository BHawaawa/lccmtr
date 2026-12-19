package cn.lccmtr.mixin;

import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.gen.Accessor;

@Pseudo
@Mixin(targets="org.mtr.mod.client.VehicleRidingMovement",remap=false)
public interface MtrRiderAccessor {
    @Accessor("ridingVehicleId") static void lccmtr$vehicle(long id) { throw new AssertionError(); }
    @Accessor("ridingVehicleCarNumber") static int lccmtr$car() { throw new AssertionError(); }
    @Accessor("ridingVehicleCarNumber") static void lccmtr$car(int index) { throw new AssertionError(); }
}
