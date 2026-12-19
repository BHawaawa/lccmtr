package cn.lccmtr.mtr;

import org.mtr.core.data.*;
import org.mtr.core.simulation.Simulator;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.*;
import org.mtr.libraries.it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.*;
import static cn.lccmtr.mtr.MtrAccess.*;
import static cn.lccmtr.mtr.SplitService.*;

/** One simulation per siding. The rear set shares the dispatch slot but has its own MTR vehicle and path. */
@SuppressWarnings("unchecked")
public final class SplitRun {
    public interface Member {
        Part lccmtr$part();
        void lccmtr$part(Part part);
    }
    public static final class Part {
        long pair, heldMillis, adjustment;
        boolean rear, departed, joined, platformCleared;
        transient SplitRun run;
        transient Vehicle mate;
        public boolean isRear() { return rear; }
        public boolean sharesSlot() { return rear && mate != null; }
    }
    public static void save(Object v,Object writer) {
        if (v instanceof Member m && m.lccmtr$part()!=null) ((org.mtr.core.serializer.WriterBase)writer).writeString("lccmtrPart",JSON.toJson(m.lccmtr$part()));
    }
    public static void restore(Object v,Object reader) {
        var source = (org.mtr.core.serializer.ReaderBase) reader;
        String value = source.getString("lccmtrPart", source.getString("lccucPart", ""));
        if (!value.isEmpty()) attach(v,JSON.fromJson(value,Part.class));
    }
    static Part part(Object v) { return ((Member)v).lccmtr$part(); }
    static void attach(Object v, Part p) { ((Member)v).lccmtr$part(p); }
    static Collection<Vehicle> vehicles(Siding s) { return (Collection<Vehicle>)get(s,"vehicles"); }
    private final Simulator sim;
    private final Siding home;
    private Siding branch, frontTrack;
    private boolean reverse;
    // Freeze the existing pair, not the depot configuration, when the service mode changes.
    record Frozen(int cut, boolean reverse, double splitA, double splitB, double joinA, double joinB,
                  double approachA, double approachB, long offset) {}
    Frozen frozen() { return new Frozen(cut,reverse,splitA,splitB,joinA,joinB,approachA,approachB,offset); }
    private SplitRun(Siding s, Frozen f) {
        home=s; sim=(Simulator)get(s,"data"); ready=true;
        cut=f.cut; reverse=f.reverse; splitA=f.splitA; splitB=f.splitB; joinA=f.joinA; joinB=f.joinB;
        approachA=f.approachA; approachB=f.approachB; offset=f.offset;
    }
    static void restorePair(Vehicle v, Frozen f) {
        Siding s = (Siding)get(v,"siding");
        SplitRun run = (SplitRun)state(s).lccmtr$runtime();
        if (run == null) { run = new SplitRun(s,f); state(s).lccmtr$runtime(run); }
        Part p = part(v);
        if (p.rear) run.branch=v.dutyPath; else run.frontTrack=v.dutyPath;
        run.load(v,p);
    }
    static void preserve(Siding home, Siding frozen) {
        var run = (SplitRun)state(home).lccmtr$runtime();
        if (run != null && run.ready && vehicles(home).stream().anyMatch(v -> part(v)!=null && v.getIsOnRoute())) {
            if (frozen != null) run.frontTrack=frozen;
            for (Vehicle v : vehicles(home)) {
                Part p=part(v);
                if (p!=null && v.getIsOnRoute()) v.protectDuty(p.rear ? run.branch : run.frontTrack);
            }
        } else state(home).lccmtr$runtime(null);
    }
    private Stops stops;
    private final Long2ObjectOpenHashMap<Vehicle> fronts = new Long2ObjectOpenHashMap<>();
    private final List<Vehicle> rears = new ArrayList<>();
    private final List<Vehicle> pending = new ArrayList<>();
    private int cut;
    private boolean ready;
    String error;
    private double splitA, splitB, joinA, joinB, approachA, approachB;
    private long offset;

    SplitRun(Siding s) {
        home = frontTrack = s;
        sim = (Simulator)get(s,"data");
        cut = cut(s);
        try {
            SplitPlan plan = plan(s.area);
            reverse = plan.reverseAfterSplit();
            stops = validate(sim,s.area,plan);
            branch = branch(sim,s,plan);
        } catch (IllegalArgumentException e) { error = e.getMessage(); }
    }
    static ObjectArrayList<PathData> path(Siding s,String field) { return (ObjectArrayList<PathData>)get(s,field); }
    static VehicleExtraData extra(Siding s,List<VehicleCar> cars) {
        return VehicleExtraData.create(s.area.getId(),s.getId(),s.getRailLength(),new ObjectArrayList<>(cars),
                path(s,"pathSidingToMainRoute"),path(s,"pathMainRoute"),path(s,"pathMainRouteToSiding"),
                (PathData)get(s,"defaultPathData"),false,s.getAcceleration(),s.getDeceleration(),false,s.getMaxManualSpeed(),s.getManualToAutomaticTime());
    }
    private PathData stop(VehicleExtraData route,long id,double after) {
        for (PathData segment : route.immutablePath) {
            if (segment.getSavedRailBaseId() == id && segment.getEndDistance() > after && segment.getDwellTime() > 0) return segment;
        }
        throw new IllegalArgumentException("分离或重联站无有效停车路径，请刷新路线");
    }
    private void prepare() {
        branch.area.tick();
        branch.tick();
        if (branch.area.getLastGeneratedStatus() == Depot.GeneratedStatus.PATH_NOT_FOUND) error = "后车路径创建失败";
        if (branch.area.getLastGeneratedStatus() != Depot.GeneratedStatus.SUCCESSFUL || path(home,"pathMainRoute").isEmpty()) return;
        for (Siding track : List.of(home,branch)) for (String field : List.of("pathSidingToMainRoute","pathMainRoute","pathMainRouteToSiding"))
            if (path(track,field).isEmpty()) return;
        try {
            var frontPath = extra(home,home.getVehicleCars());
            var rearPath = extra(branch,branch.getVehicleCars());
            PathData a = stop(frontPath,stops.split(),0), b = stop(rearPath,stops.split(),0);
            splitA = a.getEndDistance(); splitB = b.getEndDistance();
            if (a.reversePositions != b.reversePositions) throw new IllegalArgumentException("分离站两车方向不同");
            if (stops.join()!=0) {
                PathData c = stop(frontPath,stops.join(),splitA), d = stop(rearPath,stops.join(),splitB);
                if (c.reversePositions != d.reversePositions) throw new IllegalArgumentException("重联站两车方向不同");
                joinA = c.getEndDistance(); joinB = d.getEndDistance();
                approachA = previousStop(frontPath,splitA,joinA);
                approachB = previousStop(rearPath,splitB,joinB);
                offset = Math.round(branch.getTimeAlongRoute(joinB)-branch.getTimeAlongRoute(splitB)
                        - home.getTimeAlongRoute(joinA)+home.getTimeAlongRoute(splitA));
            }
            ready = true;
        } catch (IllegalArgumentException e) { error = e.getMessage(); }
    }
    private double previousStop(VehicleExtraData route,double split,double join) {
        double result = -1;
        for (PathData segment : route.immutablePath) {
            double end = segment.getEndDistance();
            if (end>split && end<join && segment.getDwellTime()>0 && sim.platformIdMap.containsKey(segment.getSavedRailBaseId())) result=end;
        }
        return result;
    }
    static boolean canDrive(Object vehicle) {
        Part p = vehicle instanceof Member m ? m.lccmtr$part() : null;
        return p == null || !p.rear;
    }

    static String secondaryDestination(Object vehicle) {
        if (!(vehicle instanceof Member m)) return "";
        Part p = m.lccmtr$part();
        if (p == null || p.run == null || p.joined) return "";
        Vehicle other = p.mate;
        if (other == null || other.vehicleExtraData == null) return "";
        return MtrOptional.string(other.vehicleExtraData, "getThisRouteDestination", "");
    }

    public static boolean before(Object object) {
        Siding s = (Siding)object;
        if (s.area == null) return false;
        SplitRun run = (SplitRun)state(s).lccmtr$runtime();
        if (run == null) {
            if (s.getIsManual() || state(s.area).lccmtr$config().isEmpty() || !(get(s,"data") instanceof Simulator) || !plan(s.area).multi()) return false;
            if (cut(s)==0) return true;
            run = new SplitRun(s);
            state(s).lccmtr$runtime(run);
        }
        if (run.error != null) return true;
        if (!run.ready) run.prepare();
        if (!run.ready) return true;
        // Rebuild from the live collection so restores and external removals cannot leave stale links.
        run.fronts.clear();
        run.rears.clear();
        // startUp may also be requested outside Siding's simulation loop.
        run.insertPending();
        for (Vehicle v : vehicles(s)) {
            Part p = part(v);
            if (p == null) continue;
            if (p.run != run) run.load(v,p);
            if (p.joined) continue;
            p.mate = null;
            if (p.rear) run.rears.add(v);
            else run.fronts.put(p.pair,v);
        }
        for (Vehicle rear : run.rears) {
            Part p = part(rear);
            p.mate = run.fronts.get(p.pair);
            if (p.mate != null) part(p.mate).mate = rear;
        }
        return false;
    }
    private void load(Vehicle v,Part p) {
        p.run = this;
        if (p.joined) return;
        var cars = home.getVehicleCars();
        Siding s = p.rear ? branch : frontTrack;
        set(v,"siding",p.rear ? branch : home);
        set(v,"vehicleExtraData",extra(s,p.rear ? cars.subList(cut,cars.size()) : cars.subList(0,cut)));
        call(v,"setNextStoppingIndex");
    }
    private void insertPending() {
        if (pending.isEmpty()) return;
        vehicles(home).addAll(pending);
        pending.clear();
    }
    public static void after(Object object,long millis,Object positions) {
        Siding s = (Siding)object;
        if (!(state(s).lccmtr$runtime() instanceof SplitRun run) || !run.ready) return;
        if (s.area == null) return;
        // Only insert newly created rears, once Siding's iterator has finished.
        if (!run.pending.isEmpty()) {
            run.rears.addAll(run.pending);
            run.insertPending();
        }
        for (Vehicle rear : run.rears) {
            Part p = part(rear);
            if (p.mate != null && !p.mate.getIsOnRoute()) p.mate = null;
            if (!p.departed) p.heldMillis += millis;
            rear.simulate(millis,(ObjectArrayList)positions,null);
            if (!rear.getIsOnRoute()) {
                if (p.mate != null) part(p.mate).mate = null;
                vehicles(s).remove(rear);
            } else if (p.mate != null && run.joinA > 0) run.combine(p.mate,rear);
        }
        if (run.frontTrack != s && vehicles(s).stream().noneMatch(v -> part(v)!=null)) state(s).lccmtr$runtime(null);
    }
    static boolean closed(Vehicle v) {
        return v.vehicleExtraData.getDoorMultiplier() < 0 && (long)get(v,"doorCooldown") == 0;
    }
    // Called immediately before MTR commits a signal-cleared start, after its door timer has expired.
    public static boolean startup(Object object) {
        Vehicle v = (Vehicle)object;
        Siding s = (Siding)get(v,"siding");
        if (s == null) return false;
        Part p = part(v);
        if (p != null) {
            if (!v.getIsOnRoute()) return true;
            if (p.joined || p.run == null) return false;
            double target = p.rear ? p.run.joinB : p.run.joinA;
            if (p.mate != null && target > 0 && Math.abs(progress(v)-target)<0.001) {
                call(v.vehicleExtraData,"closeDoors");
                return true;
            }
            return false;
        }
        if (v.dutyPath != null || s.getIsManual()) return false;
        if (!(state(s).lccmtr$runtime() instanceof SplitRun run) || !run.ready || Math.abs(progress(v)-run.splitA)>0.001) return false;
        if (!closed(v)) { call(v.vehicleExtraData,"closeDoors"); return true; }
        run.split(v);
        return false;
    }
    void split(Vehicle v) {
        VehicleExtraData original = v.vehicleExtraData;
        var cars = original.immutableVehicleCars;
        VehicleExtraData front = extra(home,cars.subList(0,cut));
        VehicleExtraData back = extra(branch,cars.subList(cut,cars.size()));
        Vehicle rear = new Vehicle(back,branch,home.getTransportMode(),sim);
        set(rear,"railProgress",splitB-original.getTotalVehicleLength()+back.getTotalVehicleLength());
        set(rear,"departureIndex",v.getDepartureIndex());
        set(rear,"sidingDepartureTime",(long)get(v,"sidingDepartureTime"));
        set(back,"stoppingPoint",progress(rear));
        Part a = new Part(), b = new Part();
        a.pair = b.pair = v.getId(); a.run = b.run = this;
        a.departed = true; b.rear = true;
        a.mate = rear; b.mate = v;
        set(rear,"reversed",v.getReversed());
        attach(v,a); attach(rear,b);
        // MTR's update check does not compare car counts. Send the shortened train
        // with the new rear even when no passengers or door changes trigger an update.
        set(front,"hasRidingEntityUpdate",true);
        set(v,"vehicleExtraData",front);
        original.iterateRidingEntities(r -> {
            boolean second = r.getRidingCar() >= cut;
            transfer(r,second ? rear : v,second ? -cut : 0);
        });
        pending.add(rear);
    }
    private void transfer(VehicleRidingEntity r,Vehicle to,int offset) {
        set(r,"ridingCar",r.getRidingCar()+offset);
        ((Collection<VehicleRidingEntity>)get(to.vehicleExtraData,"ridingEntities")).add(r);
        set(to.vehicleExtraData,"hasRidingEntityUpdate",true);
        sim.ride(r.uuid,to.getId());
    }
    // Stop the second set at the free end of the platform even on unsignalled track.
    public static double destination(Object object,double original) {
        Part p = part(object);
        if (p==null || p.run==null || p.joined || p.run.joinA<=0) return original;
        SplitRun run=p.run;
        double target=p.rear ? run.joinB : run.joinA;
        if (Math.abs(target-original)>0.001) return original;
        Vehicle mate = p.mate;
        if (mate==null || part(mate).pair!=p.pair || speed(mate)>0 || Math.abs(progress(mate)-(p.rear ? run.joinA : run.joinB))>0.001) return original;
        return Math.max(progress(object),target-mate.vehicleExtraData.getTotalVehicleLength());
    }
    private static final double MIN_CLEARANCE = 200;
    private static double blockedDistance(Vehicle v,int index,Object positions,double distance,boolean reserve) {
        return (double)call(v,"railBlockedDistance",new Class[]{int.class,double.class,double.class,ObjectArrayList.class,boolean.class,boolean.class},
                index,progress(v),distance,positions,reserve,false);
    }
    static boolean openAhead(Vehicle v,int index,Object positions) {
        if (!(positions instanceof ObjectArrayList<?> frames) || frames.size()<2) return false;
        var path = v.vehicleExtraData.immutablePath;
        if (index<0 || index>=path.size() || path.get(path.size()-1).getEndDistance()-progress(v)<=MIN_CLEARANCE) return false;
        // MTR excludes the far endpoint and adds its own stopping margin. Probe just beyond it without reserving distant signals.
        double blocked = blockedDistance(v,index,positions,MIN_CLEARANCE+0.000001,false);
        return blocked<0 || blocked>MIN_CLEARANCE;
    }
    public static boolean hold(Object object,Object positions,int index,long millis) {
        Part p = part(object);
        if (p == null || p.run == null || p.joined) return false;
        Vehicle v = (Vehicle)object;
        // The second arrival stops short of the platform endpoint. Keep it stationary
        // while the first arrival completes its door cycle, in either arrival order.
        double join = p.rear ? p.run.joinB : p.run.joinA;
        double stop = join>0 && progress(v)<join ? destination(v,join) : join;
        if (stop<join && stop-progress(v)<=p.run.home.getTransportMode().stoppingSpace+1) {
            call(v.vehicleExtraData,"closeDoors");
            return true;
        }
        if (p.adjustment>0 && Math.abs(progress(v)-(p.rear ? p.run.approachB : p.run.approachA))<0.001 && (long)get(v,"elapsedDwellTime")>=1000) {
            long delay=Math.min(millis,p.adjustment);
            p.adjustment-=delay;
            set(v,"sidingDepartureTime",(long)get(v,"sidingDepartureTime")+delay);
            return true;
        }
        if (!p.rear || p.departed) return false;
        Vehicle front = p.mate;
        double tailFromSplit = front == null ? Double.POSITIVE_INFINITY
                : progress(front)-front.vehicleExtraData.getTotalVehicleLength()-p.run.splitA;
        if (tailFromSplit>0) p.platformCleared=true;
        if ((p.run.reverse && !p.platformCleared) || !closed(v)) return true;
        // MTR instantDeployDepots replays one-second steps without track frames.
        // Compare the front tail and rear nose in coordinates relative to their shared stop.
        if (positions == null && millis == 1000) {
            double gap = tailFromSplit + (p.run.splitB-progress(v));
            if (gap <= MIN_CLEARANCE + p.run.home.getTransportMode().stoppingSpace) return true;
        } else if (!openAhead(v,index,positions) || blockedDistance(v,index,positions,0,true)>=0) return true;
        v.startUp(v.getDepartureIndex(),(long)get(v,"sidingDepartureTime")+p.heldMillis);
        if (speed(v)>0) {
            p.departed = true;
            if (p.run.joinA>0 && front!=null && part(front)!=null) {
                long difference = p.run.offset+p.heldMillis;
                part(front).adjustment = Math.max(0,difference);
                p.adjustment = Math.max(0,-difference);
            }
            // The rear is still within the platform. Do not make it call at the same stop again.
            double actual = progress(v);
            set(v,"railProgress",p.run.splitB+0.000004);
            call(v,"setNextStoppingIndex");
            set(v,"railProgress",actual);
        }
        return true;
    }
    private void combine(Vehicle front, Vehicle rear) {
        if (speed(front)>0 || speed(rear)>0 || front.getReversed()!=rear.getReversed()) return;
        double a = joinA-progress(front), b = joinB-progress(rear);
        double tolerance = home.getTransportMode().stoppingSpace + 1;
        // One nose reaches the stop; the other can be behind the first set by its
        // length plus MTR's stopping margin. Unoccupied replay can place both at the stop.
        boolean frontFirst = Math.abs(a)<0.001 && b>=-0.001 && b<=front.vehicleExtraData.getTotalVehicleLength()+tolerance;
        boolean rearFirst = Math.abs(b)<0.001 && a>=-0.001 && a<=rear.vehicleExtraData.getTotalVehicleLength()+tolerance;
        if ((!frontFirst && !rearFirst) || !closed(front) || !closed(rear)) return;
        VehicleExtraData first = front.vehicleExtraData;
        set(front,"vehicleExtraData",extra(frontTrack,frontTrack.getVehicleCars()));
        set(front.vehicleExtraData,"hasRidingEntityUpdate",true);
        first.iterateRidingEntities(r -> transfer(r,front,0));
        rear.vehicleExtraData.iterateRidingEntities(r -> transfer(r,front,cut));
        set(front,"railProgress",joinA);
        set(front,"elapsedDwellTime",Math.max((long)get(front,"elapsedDwellTime"),(long)get(rear,"elapsedDwellTime")));
        set(front,"sidingDepartureTime",sim.getCurrentMillis()-(long)frontTrack.getTimeAlongRoute(joinA));
        call(front,"setNextStoppingIndex");
        part(front).joined = true;
        vehicles(home).remove(rear);
        part(front).mate = null;
        part(rear).mate = null;
    }
}
