package cn.lccmtr.client.mixin;

import cn.lccmtr.mtr.SplitPlan;
import org.mtr.core.data.VehicleCar;
import org.mtr.mapping.holder.Identifier;
import org.mtr.mod.data.VehicleExtension;
import org.mtr.mod.render.PositionAndRotation;
import org.mtr.mod.render.RenderVehicles.PreviousConnectionPositions;
import org.mtr.mod.resource.VehicleResource;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets="org.mtr.mod.render.RenderVehicles",remap=false)
abstract class MtrCouplerMixin {
    @Shadow private static void renderConnection(boolean first,boolean last,boolean lit,PreviousConnectionPositions previous,
        Identifier a,Identifier b,Identifier c,Identifier d,Identifier e,Identifier f,PositionAndRotation pose,
        boolean offset,double length,double width,double height,double y,double z,double roll,boolean running) { throw new AssertionError(); }

    @Unique private static final Identifier lccmtr$steel = new Identifier("lccmtr","textures/coupler_steel.png");
    @Unique private static final PreviousConnectionPositions lccmtr$ends = new PreviousConnectionPositions();
    @Unique private static Object lccmtr$pass;
    @Unique private static int lccmtr$lastCar, lccmtr$direction;

    @Inject(method="lambda$render$12",at=@At("RETURN"))
    private static void lccmtr$coupler(@Coerce Object matrices,VehicleExtension vehicle,int index,int[] displays,
        PositionAndRotation absolute,@Coerce Object doors,boolean preview,@Coerce Object gangways,@Coerce Object barriers,
        VehicleResource resource,PositionAndRotation pose,@Coerce Object offset,@Coerce Object details,double roll,
        int modelIndex,@Coerce Object model,CallbackInfo ci) {
        if (modelIndex!=0) return;
        VehicleCar car=vehicle.vehicleExtraData.immutableVehicleCars.get(index);
        int direction=SplitPlan.direction(car.getVehicleId());
        if (direction==0) direction=SplitPlan.direction(resource.getName().getString());
        // MTR creates a fresh gangway list per vehicle per render pass. Never span culled cars or different trains.
        boolean connect=gangways==lccmtr$pass && index==lccmtr$lastCar+1 && direction*lccmtr$direction==-1;
        if (direction!=0) {
            double width=Math.max(.18,Math.min(.48,car.getWidth()*.14));
            Identifier t=lccmtr$steel;
            double couplerLength=Math.max(.08,Math.min(.42,car.getLength()*.08));
            renderConnection(connect,true,false,lccmtr$ends,t,t,t,t,t,t,pose,offset==null,couplerLength,width,width*.65,.76,.35,roll,vehicle.getIsOnRoute());
        }
        lccmtr$pass=gangways;
        lccmtr$direction=direction;
        lccmtr$lastCar=index;
    }
}
