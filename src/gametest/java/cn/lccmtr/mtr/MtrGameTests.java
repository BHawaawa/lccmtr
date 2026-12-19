package cn.lccmtr.mtr;

import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.registry.Registries;
import net.minecraft.util.Identifier;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.math.BlockPos;
import cn.lccmtr.yunbei.RailSignalState;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import static cn.lccmtr.mtr.MtrAccess.*;

public final class MtrGameTests implements FabricGameTest {
    private static void rejects(Runnable input) {
        try { input.run(); } catch (IllegalArgumentException expected) { return; }
        throw new AssertionError("Invalid phone command accepted");
    }

    @GameTest(templateName = FabricGameTest.EMPTY_STRUCTURE)
    public void crossingOccupancy(TestContext context) {
        context.assertTrue(MtrOperations.crossingOccupancy(69, 40, 0.01, 100, 110) == 0, "Outside warning window");
        context.assertTrue(MtrOperations.crossingOccupancy(70, 40, 0.01, 100, 110) == 1, "Three-second warning");
        context.assertTrue(MtrOperations.crossingOccupancy(99, 40, 0, 100, 110) == 0, "Stopped before crossing");
        context.assertTrue(MtrOperations.crossingOccupancy(100, 40, 0, 100, 110) == 2, "Front enters crossing");
        context.assertTrue(MtrOperations.crossingOccupancy(130, 40, 0, 100, 110) == 2, "Stopped across crossing");
        context.assertTrue(MtrOperations.crossingOccupancy(150, 40, 0.01, 100, 110) == 2, "Tail at boundary");
        context.assertTrue(MtrOperations.crossingOccupancy(151, 40, 0.01, 100, 110) == 0, "Tail cleared crossing");
        context.complete();
    }

    @GameTest(templateName = FabricGameTest.EMPTY_STRUCTURE)
    public void depotSidingNumbers(TestContext context) throws Exception {
        var sim = new org.mtr.core.simulation.Simulator("numbers", new String[]{"numbers"}, Files.createTempDirectory("siding-numbers"), false);
        var train = org.mtr.core.data.TransportMode.TRAIN;
        var depot = new org.mtr.core.data.Depot(train, sim);
        var siding = new org.mtr.core.data.Siding(new org.mtr.core.data.Position(0, 64, 0), new org.mtr.core.data.Position(64, 64, 0), 64, train, sim);
        siding.area = depot;
        siding.setName("01");
        sim.sidings.add(siding);
        String depotId = Long.toString(depot.getId());
        MtrOperations.refreshTimetableSidings(sim, "numbers", depotId);
        var original = TimetableService.snapshot("numbers", depotId);
        context.assertTrue(original.sidings.size() == 1 && "01".equals(original.sidings.get(0).number), "Preserve the MTR siding number");
        siding.setName("B12");
        MtrOperations.refreshTimetableSidings(sim, "numbers", depotId);
        var saved = TimetableService.saveDraft("numbers", depotId, original.sidings, List.of(), original.revision);
        context.assertTrue(saved.sidings.get(0).id.equals(Long.toString(siding.getId())) && "B12".equals(saved.sidings.get(0).number), "A stale draft cannot undo renumbering");
        context.complete();
    }

    @GameTest(templateName = FabricGameTest.EMPTY_STRUCTURE)
    @SuppressWarnings("deprecation")
    public void timetableDispatch(TestContext context) throws Exception {
        TimetableDispatchTest.verify(context);
        context.complete();
    }

    @GameTest(templateName = FabricGameTest.EMPTY_STRUCTURE)
    public void independentGroups(TestContext context) throws Exception {
        GroupDispatchTest.verify(context);
        context.complete();
    }

    @GameTest(templateName = FabricGameTest.EMPTY_STRUCTURE)
    public void dailyTimetable(TestContext context) {
        var request = new TimetableService.GeneratorRequest();
        request.sidings = List.of("1");
        request.firstDeparture = "23:30";
        request.count = 2;
        var slots = TimetableService.generate(request);
        context.assertTrue(slots.get(0).departureTime.equals("23:30") && slots.get(1).departureTime.equals("00:00"), "Generator wraps at midnight");

        var zone = java.time.ZoneId.of("Asia/Shanghai");
        var sidings = List.of(new TimetableService.Siding("1", TimetableService.SidingUse.OPERATIONAL, ""));
        var legacy = slots.get(0);
        legacy.departureTime = "";
        legacy.departureAt = java.time.Instant.parse("2026-12-19T15:30:00Z").toEpochMilli();
        context.assertTrue(TimetableService.validate(slots, sidings, zone).valid && legacy.departureTime.equals("23:30") && legacy.departureAt == null, "Legacy slots use the depot clock");
        legacy.departureTime = "24:01";
        context.assertTrue(!TimetableService.validate(slots, sidings, zone).valid, "Reject invalid daily times");
        legacy.departureTime = "23:30";

        var state = new TimetableService.DepotState();
        state.timezone = zone.getId();
        state.published = slots;
        long midnight = java.time.Instant.parse("2026-12-19T16:00:00Z").toEpochMilli();
        TimetableService.refreshDailyTasks(state, midnight - 3_600_000);
        var running = state.tasks.get(0);
        running.state = TimetableService.TaskState.RUNNING;
        context.assertTrue(state.tasks.get(1).plannedDepartureAt == midnight, "Past times roll forward to tomorrow");
        TimetableService.refreshDailyTasks(state, midnight + 50);
        context.assertTrue(state.tasks.size() == 3 && state.tasks.contains(running), "Keep the previous day's active train");
        var due = state.tasks.get(2);
        context.assertTrue(due.plannedDepartureAt == midnight && due.state == TimetableService.TaskState.SCHEDULED, "Midnight train survives normal tick delay");
        due.state = TimetableService.TaskState.COMPLETED;
        running.state = TimetableService.TaskState.COMPLETED;
        TimetableService.refreshDailyTasks(state, midnight + 86_400_050);
        context.assertTrue(state.tasks.size() == 2 && !state.tasks.get(1).taskId.equals(due.taskId)
                && state.tasks.get(1).plannedDepartureAt == midnight + 86_400_000, "Completed trains repeat with fresh daily tasks");
        context.complete();
    }

    @GameTest(templateName = FabricGameTest.EMPTY_STRUCTURE)
    public void forkRegistration(TestContext context) {
        context.assertTrue(MtrOperations.supported(), "Fabric must expose mtr 4.0.5");
        context.assertTrue(SplitRun.Member.class.isAssignableFrom(org.mtr.core.data.Vehicle.class), "Fork vehicle must be loaded");
        context.assertTrue(Registries.ITEM.containsId(new Identifier("mtr", "rail_connector_100")), "MTR item registration");
        context.assertTrue(Registries.ITEM.containsId(new Identifier("lccmtr", "yunbei_link_wand")), "LCCMTR registration");
        for (String id : List.of("jsblock", "msd")) {
            if (FabricLoader.getInstance().isModLoaded(id)) {
                context.assertTrue(Registries.BLOCK.getIds().stream().anyMatch(key -> key.getNamespace().equals(id)), id + " block registration");
            }
        }
        context.complete();
    }

    @GameTest(templateName = FabricGameTest.EMPTY_STRUCTURE)
    public void manualDynamics(TestContext context) throws Exception {
        ManualDynamicsTest.verify(context);
        context.complete();
    }

    @GameTest(templateName = FabricGameTest.EMPTY_STRUCTURE)
    public void splitMigration(TestContext context) {
        var nbt = new net.minecraft.nbt.NbtCompound();
        nbt.putString("id", "lccuc:yunbei_link_wand");
        nbt.putByte("Count", (byte) 1);
        var tag = new net.minecraft.nbt.NbtCompound();
        tag.putLong("Signal", 42L);
        nbt.put("tag", tag);
        var wand = net.minecraft.item.ItemStack.fromNbt(nbt);
        context.assertTrue(wand.isOf(cn.lccmtr.Lccmtr.YUNBEI_LINK_WAND), "Legacy wand must still load");
        context.assertTrue(wand.getOrCreateNbt().getLong("Signal") == 42L, "Bound signal must survive migration");
        context.assertTrue("lccmtr:yunbei_link_wand".equals(wand.writeNbt(new net.minecraft.nbt.NbtCompound()).getString("id")), "Write the new wand ID");
        var root = context.getWorld().getServer().getCommandManager().getDispatcher().getRoot();
        context.assertTrue(root.getChild("lccuc_mtr").getRedirect() == root.getChild("lccmtr"), "Old commands redirect to LCCMTR");
        context.complete();
    }

    @GameTest(templateName = FabricGameTest.EMPTY_STRUCTURE)
    public void splitService(TestContext context) throws Exception {
        SplitTest.verify(context);
        context.complete();
    }

    @GameTest(templateName = FabricGameTest.EMPTY_STRUCTURE)
    public void railSearchBudget(TestContext context) {
        var start = new RailSearch.Edge("start", -1, 0, 0, 0, 1, 1);
        var goal = new RailSearch.Edge("end", 1, 2, 0, 0, 31000, 1);
        var edges = new java.util.ArrayList<RailSearch.Edge>();
        edges.add(new RailSearch.Edge("closed", 0, 2, 0, 0, 1, 0));
        for (int i = 30000; i > 0; i--) edges.add(new RailSearch.Edge(i, 0, 1, 0, 0, i, 1));
        var path = RailSearch.find(start, edge -> edge == start ? edges : List.of(goal), edge -> edge.to().equals(2));
        context.assertTrue(path.equals(List.of(edges.get(edges.size() - 1), goal)), "Stale costs must not exhaust the search budget");
        context.assertTrue(RailSearch.find(start, edge -> List.of(edges.get(0)), edge -> true).isEmpty(), "Closed rail cannot be a destination");
        context.complete();
    }

    @GameTest(templateName = FabricGameTest.EMPTY_STRUCTURE)
    public void linkWandBindings(TestContext context) {
        var state = new RailSignalState();
        BlockPos a = new BlockPos(-32, 64, 2), b = new BlockPos(0, 64, 2);
        BlockPos first = a.up(), second = b.up();
        context.assertTrue(!state.toggle(a, b, first) && !state.toggle(b, a, second), "Two lights can control one rail");
        context.assertTrue(state.all().size() == 1 && state.find(a, b).signals().size() == 2, "Reversed endpoints share a section");
        context.assertTrue(state.toggle(b, a, first) && state.find(a, b).signals().equals(java.util.Set.of(second)), "Only the selected light is removed");
        context.assertTrue(state.toggle(a, b, second) && state.all().isEmpty(), "Empty section is removed");
        context.complete();
    }

    @GameTest(templateName = FabricGameTest.EMPTY_STRUCTURE)
    public void realMtrDispatchAndGeometry(TestContext context) throws Exception {
        context.assertTrue(MtrOperations.dimensions().contains("minecraft/overworld"), "MTR dimension adapter");
        Class<?> positionType = core("Position");
        Class<?> railType = core("Rail");
        Class<?> pathType = core("PathData");
        Class<?> data = core("Data");
        Class<?> modeType = core("TransportMode");
        Class<?> sidingType = core("Siding");
        Class<?> angle = type("org.mtr.core.tool.Angle");
        Class<?> shape = core("Rail$Shape");
        Class<?> array = type("org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList");
        Object train = get(modeType, null, "TRAIN");
        Object east = get(angle, null, "E");
        Object west = get(angle, null, "W");
        Object quadratic = get(shape, null, "QUADRATIC");
        Object styles = create(array, new Class<?>[0]);
        Object sim = create(type("org.mtr.core.simulation.Simulator"), new Class<?>[]{String.class, String[].class, Path.class, boolean.class},
                "test", new String[]{"test"}, Files.createTempDirectory("lccmtr-test"), false);
        Object a = position(0), b = position(64), c = position(128), d = position(192);
        Object sidingRail = call(railType, "newSidingRail", new Class<?>[]{positionType, angle, positionType, angle, shape, double.class, array, modeType}, a, east, b, west, quadratic, 0d, styles, train);
        Object rail = call(railType, "newRail", new Class<?>[]{positionType, angle, positionType, angle, shape, double.class, array, long.class, long.class, boolean.class, boolean.class, boolean.class, boolean.class, boolean.class, modeType}, b, east, c, west, quadratic, 0d, styles, 60L, 0L, false, false, true, false, true, train);
        Object platformRail = call(railType, "newPlatformRail", new Class<?>[]{positionType, angle, positionType, angle, shape, double.class, array, modeType}, c, east, d, west, quadratic, 0d, styles, train);
        add(get(sim, "rails"), sidingRail, rail, platformRail);
        Object platform = create(core("Platform"), new Class<?>[]{positionType, positionType, modeType, data}, c, d, train, sim);
        add(get(sim, "platforms"), platform);
        Object siding = create(sidingType, new Class<?>[]{positionType, positionType, double.class, modeType, data}, a, b, 64d, train, sim);
        add(get(sim, "sidings"), siding);
        call(sim, "sync");
        BlockPos firstNode = new BlockPos(64, 64, 0), secondNode = new BlockPos(128, 64, 0);
        context.assertTrue(MtrOperations.railBetween(sim, firstNode, secondNode) == rail, "Direct rail lookup");
        context.assertTrue(MtrOperations.railBetween(sim, secondNode, firstNode) == rail, "Reverse rail lookup");
        context.assertTrue(MtrOperations.railBetween(sim, firstNode, new BlockPos(192, 64, 0)) == null, "Indirect connections are rejected");
        Object depotPath = segment(pathType, railType, positionType, sidingRail, a, b, 0, 64);
        Object mainPath = segment(pathType, railType, positionType, rail, b, c, 64, 128);
        set(mainPath, "speedLimit", 60L);
        Object cars = create(array, new Class<?>[0]);
        add(cars, create(core("VehicleCar"), new Class<?>[]{String.class, double.class, double.class, double.class, double.class, double.class, double.class}, "test", 10d, 3d, -3d, 3d, 0d, 0d));
        Object extra = call(core("VehicleExtraData"), "create", new Class<?>[]{long.class, long.class, double.class, array, array, array, array, pathType, boolean.class, double.class, double.class, boolean.class, double.class, long.class},
                1L, id(siding), 64d, cars, styles, styles, styles, depotPath, false, 0.000004, 0.000004, true, 0.02, 5000L);
        add(get(extra, "path"), mainPath);
        set(extra, "immutablePath", create(get(extra, "immutablePath").getClass(), new Class<?>[]{Collection.class}, get(extra, "path")));
        set(extra, "totalDistance", 140.0);
        Object vehicle = create(core("Vehicle"), new Class<?>[]{core("VehicleExtraData"), sidingType, modeType, data}, extra, siding, train, sim);
        if (cn.lccmtr.yunbei.YunbeiTrafficCompat.loaded()) {
            verifyLinkedSignal(context, sim, vehicle, rail, firstNode, secondNode, array);
        }
        set(vehicle, "railProgress", 108.0);
        add(get(siding, "vehicles"), vehicle);
        MtrOperations.Snapshot before = MtrOperations.snapshot(sim, true);
        context.assertTrue(before.tracks().size() == 3 && before.trains().size() == 1 && before.platforms().size() == 1, "The real MTR snapshot must expose tracks, train and platform");
        context.assertTrue(MtrOperations.drivenTrain(sim, UUID.randomUUID()) == null, "Shunting requires a driver");
        set(vehicle, "speed", 0.003);
        String section = (String) call(platformRail, "getHexId");
        MtrOperations.Occupancy preview = MtrOperations.previewSection(sim, id(vehicle), section);
        context.assertTrue(preview.sections().size() == 1 && preview.sections().get(0).id().equals(section)
                && Math.abs(Math.abs(preview.sections().get(0).to() - preview.sections().get(0).from()) * 64 - preview.length()) < 1e-6
                && path(vehicle).size() == 2, "Preview covers the train length without changing the path");
        String queued = MtrOperations.dispatchSection(sim, id(vehicle), section);
        context.assertTrue(queued.contains("先停车") && path(vehicle).size() == 2, "A moving train keeps its path while braking");
        set(vehicle, "speed", 0.0);
        long limitId = RailSpeedLimit.railId((String) call(platformRail, "getHexId"));
        Integer previous = MtrTuning.speedLimit("test", limitId);
        try {
            MtrOperations.setSpeedLimit(sim, limitId, 36);
            MtrOperations.holdStopped(vehicle);
            context.assertTrue(path(vehicle).size()==3 && number(path(vehicle).get(2), "getSpeedLimitKilometersPerHour")==36, "Queued dispatch applies custom platform limit");
        } finally {
            if (previous == null) MtrOperations.clearSpeedLimit(sim, limitId);
            else MtrOperations.setSpeedLimit(sim, limitId, previous);
        }
        String result = MtrOperations.dispatch(sim, id(vehicle), id(platform));
        context.assertTrue(result.contains(Long.toString(id(vehicle))) && path(vehicle).size() == 3, "Dispatch installs a directed rail extension");
        double endpoint = number(path(vehicle).get(2), "getEndDistance") - 0.5;
        double nativeLimit = number(vehicle, "getPathStoppingPoint");
        context.assertTrue(Math.abs(endpoint - nativeLimit) < 1e-6, "The injected native stopping point must be at the destination");
        var newRoute = MtrOperations.saveRoute(sim, null, "Dispatch test", null,
                List.of(new MtrOperations.RouteStop(Long.toString(id(platform)), "Terminus")));
        context.assertTrue(newRoute.stops().size() == 1 && newRoute.stops().get(0).destination().equals("Terminus"), "A web-created route must sync its stops");
        Class<?> writer = type("org.mtr.core.serializer.WriterBase");
        Class<?> jsonObject = type("org.mtr.libraries.com.google.gson.JsonObject");
        Object serialized = create(jsonObject, new Class<?>[0]);
        Object jsonWriter = create(type("org.mtr.core.serializer.JsonWriter"), new Class<?>[]{jsonObject}, serialized);
        call(vehicle, "serializeData", new Class<?>[]{writer}, jsonWriter);
        Object savedReader = call(type("org.mtr.core.serializer.JsonReader"), "parse", new Class<?>[]{String.class}, serialized.toString());
        Object restored = create(core("Vehicle"), new Class<?>[]{core("VehicleExtraData"), sidingType, type("org.mtr.core.serializer.ReaderBase"), data},
                extra, siding, savedReader, sim);
        context.assertTrue(Math.abs(number(restored, "getPathStoppingPoint") - endpoint) < 0.001 && speed(restored) == 0,
                "A temporary path and destination must survive vehicle serialization");
        MtrOperations.control(sim, id(vehicle), "hold");
        context.assertTrue(MtrOperations.holdStopped(vehicle) && MtrOperations.train(vehicle).mode().equals("扣车"), "Hold immediately parks a stopped train");
        MtrOperations.control(sim, id(vehicle), "release");
        context.assertTrue(MtrOperations.train(vehicle).mode().equals("在线调度"), "Release must retain the assigned destination");
        context.assertTrue(MtrOperations.train(vehicle).meters() > 0, "Distance telemetry points to the dispatch destination");
        Class<?> longMap = type("org.mtr.libraries.it.unimi.dsi.fastutil.longs.Long2LongAVLTreeMap");
        for (int i = 0; i < 12_000 && (progress(vehicle) < endpoint || speed(vehicle) > 0); i++) {
            call(vehicle, "simulate", new Class<?>[]{long.class, array, longMap}, 10L, null, null);
        }
        context.assertTrue(Math.abs(progress(vehicle) - endpoint) < 0.001 && speed(vehicle) == 0, "MTR must stop the train at the target: head=" + progress(vehicle) + ", target=" + endpoint + ", speed=" + speed(vehicle));
        set(vehicle, "railProgress", 108.0);
        MtrOperations.dispatch(sim, id(vehicle), (Long) null, "156,64,0");
        context.assertTrue(Math.abs(number(vehicle, "getPathStoppingPoint") - 156) < 1.0,
                "Dispatch must target an interior position on the rail");
        UUID driver = UUID.randomUUID();
        Object rider = create(core("VehicleRidingEntity"), new Class<?>[]{UUID.class,long.class,double.class,double.class,double.class,boolean.class,boolean.class,boolean.class,boolean.class,boolean.class,boolean.class,boolean.class},
                driver,0L,0d,0d,0d,false,true,false,false,false,false,false);
        add(get(extra,"ridingEntities"),rider);
        set(vehicle,"speed",0.0);
        MtrOperations.drivingMode(sim, driver, false);
        context.assertTrue(path(vehicle).size() == 2 && Math.abs(progress(vehicle) - 108) < 0.001,
                "Returning to route driving restores the original path without shifting the vehicle");
        String trainId = Long.toString(id(vehicle));
        for (int side : new int[]{1, 2}) {
            MtrOperations.cabControl(sim, driver, trainId, "open", side, "");
            context.assertTrue(MtrOperations.doorSide(vehicle) == side && number(extra,"getDoorMultiplier") > 0, "Phone side open");
            rejects(() -> MtrOperations.cabControl(sim, driver, trainId, "notch", 1, ""));
            rejects(() -> MtrOperations.cabControl(sim, driver, trainId, "notch", 9, ""));
            MtrOperations.cabControl(sim, driver, trainId, "close", side, "");
            context.assertTrue(number(extra,"getDoorMultiplier") <= 0, "Phone close");
        }
        rejects(() -> MtrOperations.cabControl(sim, driver, trainId, "ato", 0, ""));
        rejects(() -> MtrOperations.cabControl(sim, UUID.randomUUID(), trainId, "notch", 1, ""));
        rejects(() -> MtrOperations.cabControl(sim, driver, "other", "notch", 1, ""));
        rejects(() -> MtrOperations.cabControl(sim, driver, trainId, "notch", 10, ""));
        rejects(() -> MtrOperations.cabControl(sim, driver, trainId, "notch", -9, ""));
        set(vehicle,"speed",0.002);
        rejects(() -> MtrOperations.cabControl(sim, driver, trainId, "open", 1, ""));
        MtrOperations.cabControl(sim, driver, trainId, "ato", 0, "");
        context.assertTrue(MtrOperations.atoActive(vehicle) && !flag(vehicle,"isCurrentlyManual"), "ATO takes over");
        var atoHud = MtrCommands.driverFrame(sim, driver);
        context.assertTrue(atoHud.ato() && atoHud.train() != null && !atoHud.signals().isEmpty() && atoHud.canControl(),
                "ATO keeps the driver's instruments and signal preview");
        set(rider, "isDriver", false);
        context.assertTrue(MtrCommands.driverFrame(sim, driver).train() == null, "Stowing the key hides the HUD");
        set(rider, "isDriver", true);
        set(extra, "isManualAllowed", false);
        var readOnlyHud = MtrCommands.driverFrame(sim, driver);
        context.assertTrue(!readOnlyHud.canControl() && readOnlyHud.train() != null && !readOnlyHud.signals().isEmpty(),
                "A key holder can view instruments without manual driving permission");
        rejects(() -> MtrOperations.cabControl(sim, driver, trainId, "notch", 1, ""));
        set(extra, "isManualAllowed", true);
        for (int notch = -8; notch <= 9; notch++) {
            MtrOperations.cabControl(sim, driver, trainId, "notch", notch, "");
            context.assertTrue(!MtrOperations.atoActive(vehicle) && number(extra,"getPowerLevel")==notch, "Phone notch " + notch);
            context.assertTrue(MtrOperations.train(vehicle).power() == notch, "Phone feedback " + notch);
            MtrOperations.cabControl(sim, driver, trainId, "release", notch > 0 ? notch : 9, "");
            context.assertTrue(number(extra,"getPowerLevel")==Math.min(notch,0), "Disconnect preserves braking only");
        }
        set(vehicle,"speed",0.0);
        MtrTuning.setSidingShunt("test/" + id(siding), true);
        MtrOperations.drivingMode(sim, driver, true);
        MtrOperations.drivingMode(sim, driver, false);
        context.assertTrue(path(vehicle).size() == 2 && MtrOperations.manualOverride(vehicle) == null,
                "A stopped train can switch from route driving to shunting and back");
        MtrOperations.toggleShunt(sim,driver);
        Object alternate = create(positionType, new Class<?>[]{long.class,long.class,long.class}, 192L,64L,16L);
        Object alternateRail = call(railType, "newRail", new Class<?>[]{positionType, angle, positionType, angle, shape, double.class, array, long.class, long.class, boolean.class, boolean.class, boolean.class, boolean.class, boolean.class, modeType}, c, east, alternate, west, quadratic, 0d, styles, 60L, 60L, false, false, true, false, true, train);
        Object left = create(positionType, new Class<?>[]{long.class,long.class,long.class}, 192L,64L,-4L);
        add(get(sim,"rails"), alternateRail, testTrack(c, left, styles));
        Object spur = create(positionType, new Class<?>[]{long.class,long.class,long.class}, 256L,64L,16L);
        add(get(sim, "rails"), testTrack(d, spur, styles), testTrack(d, position(193), styles));
        for (long x = 193; x < 6401; x += 64) {
            add(get(sim, "rails"), testTrack(position(x), position(x + 64), styles));
        }
        call(sim,"sync");
        var options = MtrOperations.branches(sim,driver);
        var other = options.stream().filter(option -> option.destination().equals("192,64,16")).findFirst().orElseThrow();
        var straight = options.stream().filter(option -> option.destination().equals("192,64,0")).findFirst().orElseThrow();
        var shallow = options.stream().filter(option -> option.destination().equals("192,64,-4")).findFirst().orElseThrow();
        context.assertTrue(shallow.angle() < 0 && straight.angle() == 0 && other.angle() > 0
                && shallow.index() < straight.index() && straight.index() < other.index(),
                "Parallel turnout branches must be ordered left, straight, right even below six degrees");
        set(vehicle,"speed",0.002);
        rejects(() -> MtrOperations.cabControl(sim, driver, trainId, "confirm", other.index(), "old|route"));
        MtrOperations.cabControl(sim, driver, trainId, "confirm", other.index(), other.junction()+"|"+other.destination());
        MtrOperations.choose(sim,driver,straight.index(),straight.junction()+"|"+straight.destination());
        context.assertTrue(Math.abs(speed(vehicle)-0.002)<1e-8 && Math.abs(progress(vehicle)-108)<0.001
                && call(path(vehicle).get(2),"getRail")==platformRail,"A moving driver can amend an upcoming turnout without changing speed or position");
        call(sim, "ride", new Class<?>[]{UUID.class, long.class}, driver, id(vehicle));
        call(extra, "setPowerLevel", new Class<?>[]{int.class}, 5);
        Class<?>[] simulate = {long.class, array, longMap};
        for (int i = 0; i < 12500 && speed(vehicle) > 0; i++) {
            call(vehicle, "simulate", simulate, 50L, null, null);
            if (progress(vehicle) < 6390 && number(extra, "getPowerLevel") < 0) {
                throw new AssertionError("Unexpected braking at " + progress(vehicle) + ", endpoint=" + number(vehicle, "getPathStoppingPoint"));
            }
        }
        double shuntEnd = number(vehicle, "getPathStoppingPoint");
        context.assertTrue(Math.abs(shuntEnd - 6400.5) < .001 && progress(vehicle) > 6399.0
                        && progress(vehicle) <= shuntEnd && speed(vehicle) == 0,
                "Shunt must stop at the real end: head=" + progress(vehicle) + ", endpoint=" + shuntEnd + ", speed=" + speed(vehicle));
        add(get(sim, "rails"), testTrack(position(6401), position(6465), styles));
        call(sim, "sync");
        for (int i = 0; i < 25; i++) call(vehicle, "simulate", simulate, 50L, null, null);
        context.assertTrue(speed(vehicle) == 0 && number(vehicle, "getPathStoppingPoint") > 6464,
                "Connecting track must extend the route without applying power");
        call(extra, "setPowerLevel", new Class<?>[]{int.class}, 5);
        for (int i = 0; i < 80 && progress(vehicle) < 6403; i++) call(vehicle, "simulate", simulate, 50L, null, null);
        context.assertTrue(progress(vehicle) >= 6403, "The driver can restart across the former dead end");
        set(vehicle, "speed", 0d);
        var beforeReverse = MtrOperations.snapshot(sim,true).trains().get(0).cars().get(0);
        MtrOperations.reverseShunt(sim,driver);
        var afterReverse = MtrOperations.snapshot(sim,true).trains().get(0).cars().get(0);
        context.assertTrue(Math.abs(beforeReverse.x1()-afterReverse.x1())<0.01 && Math.abs(beforeReverse.x2()-afterReverse.x2())<0.01,"Reversing across a joint must preserve both bogie locations");
        context.assertTrue(number(path(vehicle).get(path(vehicle).size()-1),"getSpeedLimitKilometersPerHour")==60,"Reverse shunt on one-way rail uses the forward limit");
        double reverseStart = progress(vehicle);
        call(extra, "setPowerLevel", new Class<?>[]{int.class}, 5);
        for (int i = 0; i < 300; i++) call(vehicle, "simulate", simulate, 50L, null, null);
        context.assertTrue(progress(vehicle) > reverseStart + 60, "Reversing must continue beyond the occupied rails");
        set(vehicle, "speed", 0d);
        MtrOperations.toggleShunt(sim,driver);
        context.assertTrue(MtrOperations.holdStopped(vehicle),"Frozen shunt remains parked");
        ((Collection<?>)get(extra,"ridingEntities")).clear();
        context.assertTrue(MtrCommands.driverFrame(sim, driver).train() == null, "Leaving the train hides the HUD");
        MtrOperations.tickShunt(vehicle,119_999);
        MtrOperations.reclaimShunts(siding);
        context.assertTrue(((Collection<?>)get(siding,"vehicles")).contains(vehicle),"Frozen train survives until the reclaim deadline");
        MtrOperations.tickShunt(vehicle,1);
        MtrOperations.reclaimShunts(siding);
        context.assertTrue(!((Collection<?>)get(siding,"vehicles")).contains(vehicle),"Unoccupied frozen train is reclaimed after two minutes");
        var lift = create(core("Lift"), new Class<?>[]{data}, sim);
        call(lift, "tick", new Class<?>[]{long.class}, 10L);
        context.assertTrue(progress(lift) == 0, "A stationary lift stays put");
        @SuppressWarnings("unchecked") var liftIndex = (java.util.Map<Long, Object>) get(sim, "liftIdMap");
        liftIndex.put(id(lift), lift);
        var edited = MtrLiftSettings.edit(sim, id(lift), null, new MtrLiftSettings.Cabin(4, 3, 4, 1, 0, -1, 90, true), false);
        context.assertTrue(edited.cabin().width() == 3 && edited.cabin().doubleSided(), "The selected lift must receive its cabin geometry");
        context.complete();
    }

    private static Class<?> core(String name) { return type("org.mtr.core.data." + name); }
    private static void verifyLinkedSignal(TestContext context, Object sim, Object vehicle, Object rail,
                                           BlockPos a, BlockPos b, Class<?> array) throws Exception {
        var snapshot = field(cn.lccmtr.yunbei.RailSignalService.class, "aspects");
        Object previous = snapshot.get(null);
        Object section = call(type("cn.lccmtr.yunbei.RailSignalService$Section"), "of",
                new Class<?>[]{String.class, BlockPos.class, BlockPos.class}, "test", b, a);
        Class<?>[] check = {int.class, array, boolean.class, boolean.class};
        Collection<?> colors = (Collection<?>) get(rail, "signalColors");
        try {
            snapshot.set(null, java.util.Map.of(section, 2));
            set(vehicle, "railProgress", 60d);
            context.assertTrue((boolean) call(vehicle, "checkAndBlockSignal", check, 1, null, true, false), "Red blocks an uncolored rail");
            set(vehicle, "railProgress", 65d);
            context.assertTrue(!(boolean) call(vehicle, "checkAndBlockSignal", check, 1, null, true, false), "Train already inside can leave");
            set(vehicle, "railProgress", 60d);
            add(colors, 123L);
            MtrOperations.reserveRedSignals(sim);
            context.assertTrue(!((java.util.Map<?, ?>) get(rail, "currentlyBlockedVehicleIds")).isEmpty(), "Red reserves the MTR signal");
            snapshot.set(null, java.util.Map.of(section, 0));
            for (int i = 0; i < 2; i++) call(rail, "tick1", new Class<?>[]{sim.getClass()}, sim);
            context.assertTrue(!(boolean) call(vehicle, "checkAndBlockSignal", check, 1, null, false, true), "Green releases the rail");
        } finally {
            colors.clear();
            snapshot.set(null, previous);
        }
    }

    private static Object testTrack(Object from, Object to, Object styles) {
        Class<?> p = core("Position"), angle = type("org.mtr.core.tool.Angle"), shape = core("Rail$Shape"), mode = core("TransportMode");
        return call(core("Rail"), "newRail", new Class<?>[]{p, angle, p, angle, shape, double.class, styles.getClass(), long.class, long.class,
                boolean.class, boolean.class, boolean.class, boolean.class, boolean.class, mode}, from, get(angle, null, "E"), to, get(angle, null, "W"),
                get(shape, null, "QUADRATIC"), 0d, styles, 60L, 0L, false, false, true, false, true, get(mode, null, "TRAIN"));
    }
    private static Object position(long x) { return create(core("Position"), new Class<?>[]{long.class, long.class, long.class}, x, 64L, 0L); }
    private static Object segment(Class<?> path, Class<?> rail, Class<?> position, Object track, Object from, Object end, double start, double finish) {
        var segment = create(path, new Class<?>[]{rail, long.class, long.class, int.class, position, position}, track, 0L, 0L, 0, from, end);
        return create(path, new Class<?>[]{path, double.class, double.class}, segment, start, finish);
    }
    @SuppressWarnings("unchecked")
    private static void add(Object target, Object... elements) { ((Collection<Object>) target).addAll(List.of(elements)); }
}
