package cn.lccmtr.mtr;

import net.minecraft.test.TestContext;
import org.mtr.core.data.*;
import org.mtr.core.simulation.Simulator;
import org.mtr.core.tool.Angle;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectAVLTreeMap;
import java.nio.file.Files;
import java.util.*;
import static cn.lccmtr.mtr.MtrAccess.*;
import static cn.lccmtr.mtr.SplitRun.*;
import static org.mtr.core.data.TransportMode.TRAIN;

final class SplitTest {
    static void verify(TestContext ctx) throws Exception {
        verifySlot(ctx); verifyUnlimited(ctx); verifyDeployment(ctx); verifyPairs(ctx);
        verify(ctx,false,false); verify(ctx,true,false); verify(ctx,true,true);
    }
    record Pair(Track track, Route original, Vehicle front, Vehicle rear) {}
    static Pair separate(TestContext ctx,boolean join) throws Exception {
        Track track = track("split");
        Simulator sim = track.sim();
        Depot depot = track.depot();
        Siding s = track.siding();
        List<Platform> platforms = track.platforms();
        Route a=route(sim,platforms,0,1,2,3), b=route(sim,platforms,0,1,3), c=route(sim,platforms,2,1,0), d=route(sim,platforms,1,0);
        depot.getRouteIds().add(b.getId());
        sim.sync();
        ctx.assertTrue(s.area==depot,"siding area");
        SplitService.edit(sim,s.getId(),true,null,"1-4","5-8");
        SplitService.edit(sim,depot.getId(),false,new SplitPlan(true,join,a.getId(),b.getId(),c.getId(),d.getId(),true),null,null);
        ctx.assertTrue(depot.getRouteIds().getLong(0)==b.getId() && depot.routes.get(0)==a,"normal cache must survive");
        // Do not publish a depot-only train while the branch is still being generated.
        long splitId = platforms.get(1).getId();
        for (int i = 0; i < 1000; i++) {
            depot.tick(); s.tick(); s.simulateTrain(50, null);
            if (!vehicles(s).isEmpty()) break;
        }
        var run=(SplitRun)SplitService.state(s).lccmtr$runtime();
        ctx.assertTrue(vehicles(s).size() == 1 && run != null && run.error == null, "path build " + depot.getLastGeneratedStatus() + " " + (run == null ? "no run" : run.error));
        Vehicle v=vehicles(s).iterator().next();
        PathData stop=v.vehicleExtraData.immutablePath.stream().filter(t -> t.getSavedRailBaseId()==splitId).findFirst().orElseThrow(() -> new AssertionError("Missing split platform after route generation"));
        set(v,"railProgress",stop.getEndDistance()); set(v,"departureIndex",0L); set(v,"elapsedDwellTime",6000L);
        // The fixture dispatches one train by hand. No timetable slots should fire again during replay.
        set(sim,"lastMillis",sim.getCurrentMillis());
        ((List<Long>)get(s,"departures")).add(sim.getCurrentMillis());
        call(v.vehicleExtraData,"openDoors");
        for (int i=0;i<84;i++) s.simulateTrain(50,null);
        ctx.assertTrue(vehicles(s).size()==1 && speed(v)==0,"door interlock");
        for(int i=0;i<20 && vehicles(s).size()==1;i++) s.simulateTrain(50,null);
        ctx.assertTrue(vehicles(s).size()==2 && speed(v)>0,"two independent vehicles");
        Vehicle rear=vehicles(s).stream().filter(t->t!=v).findFirst().orElseThrow();
        ctx.assertTrue(rear.vehicleExtraData.immutableVehicleCars.size()==4 && v.vehicleExtraData.immutableVehicleCars.size()==4 && closed(v) && closed(rear),"4+4 closed");
        ctx.assertTrue(v.getId()!=rear.getId() && (boolean)call(v.vehicleExtraData,"checkForUpdate"),"publish shortened train without riders");
        for (Vehicle half : List.of(v,rear)) {
            var update=new org.mtr.core.operation.VehicleUpdate(half,half.vehicleExtraData.copy(0));
            var decoded=new org.mtr.core.operation.VehicleUpdate(new org.mtr.core.serializer.JsonReader(org.mtr.core.tool.Utilities.getJsonObjectFromData(update)));
            Part marker=part(decoded.getVehicle());
            ctx.assertTrue(marker!=null && marker.pair==v.getId() && marker.rear==(half==rear)
                    && decoded.getVehicleExtraData().immutableVehicleCars.size()==4,"split visibility marker and car count on wire");
        }
        s.setEarlyVehicleIncreaseDwellTime(false);
        ((Siding)get(rear,"siding")).setEarlyVehicleIncreaseDwellTime(false);
        return new Pair(track,b,v,rear);
    }
    static void verifySlot(TestContext ctx) throws Exception {
        Pair pair=separate(ctx,false);
        Siding s=pair.track.siding;
        set(pair.front,"railProgress",number(pair.front.vehicleExtraData,"getTotalDistance"));
        for (int i=0;i<5;i++) s.simulateTrain(50,null);
        ctx.assertTrue(vehicles(s).size()==1 && vehicles(s).contains(pair.rear),"rear still owns the only slot after front returns");
        set(pair.rear,"railProgress",number(pair.rear.vehicleExtraData,"getTotalDistance"));
        for (int i=0;i<2;i++) s.simulateTrain(50,null);
        ctx.assertTrue(vehicles(s).size()==1 && vehicles(s).iterator().next().vehicleExtraData.immutableVehicleCars.size()==8,"one replacement after both halves return");
    }
    static void verifyUnlimited(TestContext ctx) throws Exception {
        Pair pair=separate(ctx,false);
        Siding s=pair.track.siding;
        Simulator sim=pair.track.sim;
        s.setUnlimitedVehicles(true);
        set(pair.front,"railProgress",number(pair.front.vehicleExtraData,"getTotalDistance"));
        for (int i=0;i<3;i++) s.simulateTrain(50,null);
        Vehicle waiting=vehicles(s).stream().filter(t -> part(t)==null).findFirst().orElseThrow();
        long now=sim.getCurrentMillis();
        var departures=(List<Long>)get(s,"departures");
        departures.clear(); departures.add(now);
        set(sim,"lastMillis",now-50);
        s.simulateTrain(50,null);
        ctx.assertTrue(vehicles(s).contains(pair.rear) && !waiting.getIsOnRoute(),"do not duplicate a departure still served by its rear");
        departures.set(0,now-1000); departures.add(now);
        s.simulateTrain(50,null);
        ctx.assertTrue(waiting.getIsOnRoute() && waiting.getDepartureIndex()==1,"a different departure can still start");
    }
    static void verifyDeployment(TestContext ctx) throws Exception {
        Pair pair=separate(ctx,false);
        Siding s=pair.track.siding;
        var stops=part(pair.front).run.frozen();
        double boundary=stops.splitA()+pair.front.vehicleExtraData.getTotalVehicleLength()
                +200+TRAIN.stoppingSpace-(stops.splitB()-progress(pair.rear));
        set(pair.front,"railProgress",boundary);
        hold(pair.rear,null,0,1000);
        ctx.assertTrue(!part(pair.rear).departed,"instant replay requires strictly more than 200 m of clearance");
        set(pair.front,"railProgress",boundary+1);
        hold(pair.rear,null,0,50);
        ctx.assertTrue(!part(pair.rear).departed,"a missing live frame must not release the rear");
        call(pair.front,"setNextStoppingIndex");
        var depots=new ObjectArrayList<Depot>();
        depots.add(pair.track.depot);
        var departures=(List<Long>)get(s,"departures");
        departures.clear();
        for (int i=1;i<=12;i++) departures.add(pair.track.sim.getCurrentMillis()+600000L*i);
        pair.track.sim.instantDeployDepots(depots);
        ctx.assertTrue(vehicles(s).size()==1 && part(vehicles(s).iterator().next())==null,"one intact train after a day of replay");
        ctx.assertTrue(part(pair.rear).departed && !vehicles(s).contains(pair.rear),"instant deployment must not strand rear sets");
    }
    static void verifyPairs(TestContext ctx) throws Exception {
        Pair pair=separate(ctx,true);
        Siding s=pair.track.siding;
        s.setMaxVehicles(2);
        s.simulateTrain(50,null);
        ctx.assertTrue(vehicles(s).size()==3,"one split pair must leave a second slot available");
        Vehicle second=vehicles(s).stream().filter(t -> part(t)==null).findFirst().orElseThrow();
        ((List<Long>)get(s,"departures")).add(pair.track.sim.getCurrentMillis()+60000);
        Frozen stops=part(pair.front).run.frozen();
        set(second,"railProgress",stops.splitA());
        second.startUp(1,pair.track.sim.getCurrentMillis());
        s.simulateTrain(50,null);
        ctx.assertTrue(vehicles(s).size()==4,"two split pairs");
        Vehicle secondRear=vehicles(s).stream().filter(t -> part(t).rear && t!=pair.rear).findFirst().orElseThrow();
        for (Vehicle v:vehicles(s)) { set(v,"speed",0D); part(v).departed=true; }
        set(pair.front,"railProgress",stops.joinA());
        set(secondRear,"railProgress",stops.joinB());
        double rearStop=stops.joinB()-pair.front.vehicleExtraData.getTotalVehicleLength();
        double frontStop=stops.joinA()-secondRear.vehicleExtraData.getTotalVehicleLength();
        ctx.assertTrue(destination(pair.rear,stops.joinB())==rearStop && destination(second,stops.joinA())==frontStop,"each arrival uses its own mate");
        set(pair.rear,"railProgress",rearStop-TRAIN.stoppingSpace);
        set(second,"railProgress",frontStop);
        s.simulateTrain(50,null);
        ctx.assertTrue(vehicles(s).size()==2 && part(pair.front).joined && part(second).joined,"both arrival orders join at the end of the leading set");
    }
    static void verify(TestContext ctx,boolean join,boolean switchMode) throws Exception {
        Pair pair=separate(ctx,join);
        Simulator sim=pair.track.sim;
        Depot depot=pair.track.depot;
        Siding s=pair.track.siding;
        Vehicle v=pair.front, rear=pair.rear;
        var frames=new ObjectArrayList<Object2ObjectAVLTreeMap<Position,Object2ObjectAVLTreeMap<Position,VehiclePosition>>>();
        frames.add(new Object2ObjectAVLTreeMap<>()); frames.add(new Object2ObjectAVLTreeMap<>());
        int index=org.mtr.core.tool.Utilities.getIndexFromConditionalList(rear.vehicleExtraData.immutablePath,progress(rear));
        double start=progress(v), length=v.vehicleExtraData.getTotalVehicleLength();
        long base=(long)get(rear,"sidingDepartureTime");
        ctx.assertTrue(hold(rear,frames,index,50) && speed(rear)==0,"front still on platform even with empty track map");
        double boundary=progress(rear)+200+TRAIN.stoppingSpace+length;
        for (double gap : new double[]{-1,0,1}) {
            set(v,"railProgress",boundary+gap);
            frames.get(0).clear(); v.initVehiclePositions(frames.get(0));
            ctx.assertTrue(openAhead(rear,index,frames)==(gap>0),"strict MTR clearance at "+(200+gap));
        }
        frames.get(0).clear();
        if (join) {
            set(v,"railProgress",start);
            for(int i=0;i<1200 && speed(rear)==0;i++) {
                frames.get(1).clear();
                s.simulateTrain(50,frames);
                if (i==400) ctx.assertTrue(speed(rear)==0 && part(rear).platformCleared,"occupied beyond 20 seconds");
            }
            ctx.assertTrue(part(rear).heldMillis>20000,"wait for clear track");
        } else {
            call(v,"setNextStoppingIndex");
            s.simulateTrain(50,frames);
            ctx.assertTrue(part(rear).heldMillis<20000,"early release");
        }
        ctx.assertTrue(speed(rear)>0 && (long)get(rear,"sidingDepartureTime")==base+part(rear).heldMillis,"release and actual wait: join=" + join + " front=" + progress(v) + " rear=" + progress(rear) + " held=" + part(rear).heldMillis + " speed=" + speed(rear) + " delta=" + ((long)get(rear,"sidingDepartureTime")-base));
        if (switchMode) {
            TimetableService.handle(sim,Long.toString(depot.getId()),"{action:'switch',mode:'TIMETABLED',confirmed:true,expectedRevision:0}");
            ctx.assertTrue(v.dutyPath!=null && rear.dutyPath!=null && v.dutyPath!=rear.dutyPath,"Protect distinct split paths");
        }
        boolean combined=false;
        for(int i=0;i<12000 && (vehicles(s).contains(v)||vehicles(s).contains(rear));i++) {
            s.simulateTrain(50,null);
            if (part(v).joined) {
                combined=true;
                ctx.assertTrue(v.vehicleExtraData.immutableVehicleCars.size()==8 && !vehicles(s).contains(rear),"joined consist");
            }
        }
        ctx.assertTrue(combined==join && !vehicles(s).contains(v) && !vehicles(s).contains(rear),"return join="+join+" a="+progress(v)+" b="+progress(rear)+" closed="+closed(v)+closed(rear)+" rev="+v.getReversed()+rear.getReversed()+" speed="+speed(v)+"/"+speed(rear));
        if (switchMode) return;
        SplitService.edit(sim,depot.getId(),false,SplitPlan.NORMAL,null,null);
        ctx.assertTrue(depot.routes.get(0)==pair.original,"restore normal route");
    }
    record Track(Simulator sim, Depot depot, Siding siding, List<Platform> platforms) {}
    static Track track(String dimension) throws Exception {
        Simulator sim = new Simulator(dimension,new String[]{dimension},Files.createTempDirectory(dimension+"-test"),false);
        Depot depot = new Depot(TRAIN,sim);
        depot.setCorners(new Position(-10,55,-10),new Position(70,75,10));
        sim.depots.add(depot);
        Siding s = new Siding(pos(0),pos(1),64,TRAIN,sim);
        s.setMaxVehicles(1);
        s.setAcceleration(0.000004); s.setDeceleration(0.000004);
        ObjectArrayList<VehicleCar> cars = new ObjectArrayList<>();
        for(int i=0;i<8;i++) cars.add(new VehicleCar("test"+i,6,3,-2,2,0,0));
        s.setVehicleCars(cars);
        sim.sidings.add(s);
        List<Platform> platforms = new ArrayList<>();
        for(int i=0;i<=10;i++) {
            Position a=pos(i), b=pos(i+1);
            var styles=new ObjectArrayList<String>();
            if(i==0) sim.rails.add(Rail.newSidingRail(a,Angle.E,b,Angle.W,Rail.Shape.QUADRATIC,0,styles,TRAIN));
            else if(i==10) sim.rails.add(Rail.newTurnBackRail(a,Angle.E,b,Angle.W,Rail.Shape.QUADRATIC,0,styles,TRAIN));
            else if(i%2==0) {
                sim.rails.add(Rail.newPlatformRail(a,Angle.E,b,Angle.W,Rail.Shape.QUADRATIC,0,styles,TRAIN));
                Platform p=new Platform(a,b,TRAIN,sim); p.setDwellTime(10000); platforms.add(p); sim.platforms.add(p);
            } else sim.rails.add(Rail.newRail(a,Angle.E,b,Angle.W,Rail.Shape.QUADRATIC,0,styles,60,60,false,false,true,false,true,TRAIN));
        }
        return new Track(sim, depot, s, platforms);
    }
    static Position pos(int i){return new Position(i*64,64,0);}
    static Route route(Simulator sim,List<Platform> platforms,int... order){
        Route route=new Route(TRAIN,sim);
        for(int i:order) route.getRoutePlatforms().add(new RoutePlatformData(platforms.get(i).getId()));
        sim.routes.add(route); return route;
    }
}
