package cn.lccmtr.mtr;

import cn.lccmtr.Lccmtr;
import cn.lccmtr.yunbei.RailSignalService;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.fabricmc.loader.api.FabricLoader;

import java.util.ArrayList;
import java.util.Collection;

import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.function.Consumer;
import java.util.function.Function;

import static cn.lccmtr.mtr.MtrAccess.*;

public final class MtrOperations {
    private static final Map<Object, Lease> LEASES = Collections.synchronizedMap(new WeakHashMap<>());
    /** 1 is the left door and 2 is the right door, relative to the current travel direction. */
    private static final Map<Object, Integer> DOOR_SIDES = Collections.synchronizedMap(new WeakHashMap<>());
    private static final class Lease {
        long missing, empty, frozen;
        boolean released, expired;
    }

    private record Movement(double endpoint, String mode, UUID driver, String destination) { }
    private record PendingDispatch(String platform, String coordinate, String section, double brakingPoint, String destination) { }
    private record SavedSegment(String from, String to, double start, double end, long savedRail, long dwell, int stopIndex) { }
    private record SavedMovement(List<SavedSegment> path, Movement movement, PendingDispatch pending, TrainHold hold) { }
    private static final com.google.gson.Gson SAVE_JSON = new com.google.gson.Gson();
    private static final String SAVE_KEY = "lccmtrTemporaryMovement";
    private record RailPoint(Object rail, double offset, double distance) { }
    private record TrainHold(double endpoint, String mode) { }
    record Branch(int index, String destination, double length, double angle, int kmh, String junction, double remaining, int signal) { }
    record RouteStep(String junction, String destination, double angle, int kmh) { }
    record RoutePlanView(String destination, List<RouteStep> steps, List<Branch> choices, String junction, boolean committed) { }
    record SignalBlock(double distance, int state, String label, long from, long to, int limit, int flags) { }
    record Car(double x1, double z1, double x2, double z2) { }
    record DashboardInfo(String route, String number, String origin, String direction, String depot, String operator, int color, boolean doors) { }
    private static final Map<Object, String> OPERATORS = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Long> CROSSING_REFRESH = Collections.synchronizedMap(new WeakHashMap<>());
    private static final long CROSSING_REFRESH_INTERVAL_NANOS = 100_000_000L;
    static void recordOperator(Object sim, long trainId, String username) {
        if (username != null) OPERATORS.put(findTrain(sim, trainId), username);
    }

    private static DashboardInfo dashboardInfo(Object vehicle, Object extra, DutySchedule.Line line) {
        try {
            if (line != null) {
                return new DashboardInfo(line.name(), line.number(), line.origin(), line.direction(),
                        MtrOptional.string(get(vehicle, "siding"), "getDepotName", ""), OPERATORS.get(vehicle),
                        line.color(), MtrOptional.number(extra, "getDoorMultiplier", 0) > 0);
            }
            Object sim = get(vehicle, "data");
            Object depot = ((Map<?, ?>) get(sim, "depotIdMap")).get(call(extra, "getDepotId"));
            Object route = ((Map<?, ?>) get(sim, "routeIdMap")).get(call(extra, "getThisRouteId"));
            String origin = "";
            if (route != null) {
                List<?> stops = (List<?>) call(route, "getRoutePlatforms");
                if (!stops.isEmpty()) {
                    Object first = ((Map<?, ?>) get(sim, "platformIdMap")).get(get(stops.get(0), "platformId"));
                    if (first != null) origin = MtrOptional.string(first, "getStationName", "");
                }
            }
            return new DashboardInfo(MtrOptional.string(extra, "getThisRouteName", ""), MtrOptional.string(extra, "getThisRouteNumber", ""), origin,
                    MtrOptional.string(extra, "getThisRouteDestination", ""), depot == null ? "" : MtrOptional.string(depot, "getName", ""),
                    OPERATORS.get(vehicle), (int) MtrOptional.number(extra, "getThisRouteColor", 0), MtrOptional.number(extra, "getDoorMultiplier", 0) > 0);
        } catch (RuntimeException ignored) {
            return new DashboardInfo("", "", "", "", "", OPERATORS.get(vehicle), 0, false);
        }
    }

    record Train(String id, String mode, double speed, double x, double z, String destination, String secondaryDestination, String next, double meters, int power, double acceleration, double braking, List<Car> cars, DashboardInfo info, Long deviationMs, boolean onRoute, String routeName, String currentStation, String nextStation, String currentTrainNumber, DutySchedule.View duty) { }
    record Platform(String id, String name, double x, double z) { }
    record Track(String id, double[][] points) { }
    record RouteStop(String platform, String destination) { }
    record Route(String id, String name, List<RouteStop> stops) { }
    record MapArea(String id, String name, int color, long zone, int children, double x1, double z1, double x2, double z2) { }
    record Snapshot(List<Track> tracks, List<Train> trains, List<Platform> platforms, List<Route> routes, List<MapArea> stations, List<MapArea> depots) { }

    private static final Map<Object, Movement> MOVEMENTS = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, PendingDispatch> PENDING = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, TrainHold> HOLDS = Collections.synchronizedMap(new WeakHashMap<>());
    private static final String CORE = "org.mtr.core.data.";
    private static final double END_MARGIN = 0.5;
    private static final double SHUNT_LOOKAHEAD = 5000;
    private static final Map<Object, Long> SHUNT_RETRY = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Integer> OFFLINE_PENDING = Collections.synchronizedMap(new WeakHashMap<>());
    private record DraftRoute(List<RouteStep> steps, String destination) { }
    private record ActiveRoute(List<RouteStep> steps, String destination) { }
    private record PlannedJunction(String key, RailSearch.Edge incoming, double remaining, List<RailSearch.Edge> options) { }
    private static final Map<Object, DraftRoute> DRAFT_ROUTES = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, ActiveRoute> ACTIVE_ROUTES = Collections.synchronizedMap(new WeakHashMap<>());

    private MtrOperations() { }

    public static boolean supported() {
        return FabricLoader.getInstance().getModContainer("mtr").map(mod -> {
            String version = mod.getMetadata().getVersion().getFriendlyString();
            return version.equals("4.0.5") || version.startsWith("4.0.5+");
        }).orElse(false);
    }

    static List<String> dimensions() { return simulators().stream().map(sim -> (String) get(sim, "dimension")).toList(); }

    private static List<?> simulators() {
        Object main = get(type("org.mtr.mod.Init"), null, "main");
        return main == null ? List.of() : (List<?>) get(main, "simulators");
    }

    static <T> void submit(String world, Function<Object, T> task, Consumer<T> success, Consumer<String> failure) {
        submitDetailed(world, task, success, error -> failure.accept(error.getMessage()));
    }

    /**
     * Simulator-thread bridge which preserves domain exceptions for endpoints that need
     * structured validation or revision-conflict responses.
     */
    static <T> void submitDetailed(String world, Function<Object, T> task, Consumer<T> success, Consumer<RuntimeException> failure) {
        try {
            Object simulator = simulators().stream().filter(sim -> world.equals(get(sim, "dimension"))).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("MTR 维度不可用"));
            call(simulator, "run", new Class<?>[]{Runnable.class}, (Runnable) () -> {
                try { success.accept(task.apply(simulator)); }
                catch (IllegalArgumentException e) { failure.accept(e); }
                catch (RuntimeException e) {
                    Lccmtr.LOGGER.error("MTR 4.0.5 operation failed", e);
                    failure.accept(new IllegalStateException("MTR 操作失败，请查阅服务器日志", e));
                }
            });
        } catch (IllegalArgumentException e) { failure.accept(e); }
        catch (RuntimeException e) {
            Lccmtr.LOGGER.error("MTR 4.0.5 operation failed", e);
            failure.accept(new IllegalStateException("MTR 操作失败，请查阅服务器日志", e));
        }
    }

    static void refreshTimetableSidings(Object simulator, String dimension, String depotId) {
        if (simulator == null || dimension == null || dimension.isBlank() || depotId == null || depotId.isBlank()) return;
        try {
            if (dimension.equals(get(simulator, "dimension"))) {
                TimetableService.refreshSidings(dimension, depotId, timetableSidings(simulator, depotId));
            }
        } catch (RuntimeException ignored) { }
    }

    static List<TimetableService.Siding> timetableSidings(Object sim, String depotId) {
        long targetDepot;
        try { targetDepot = Long.parseLong(depotId); } catch (RuntimeException error) { return null; }
        List<TimetableService.Siding> result = new ArrayList<>();
        Collection<?> allSidings = (Collection<?>) get(sim, "sidings");
        if (allSidings == null) return null;
        for (Object siding : allSidings) {
            Object area = get(siding, "area");
            if (area == null || id(area) != targetDepot) continue;
            TimetableService.SidingUse use = flag(siding, "getIsManual")
                    ? TimetableService.SidingUse.MANUAL : TimetableService.SidingUse.OPERATIONAL;
            TimetableService.Siding entry = new TimetableService.Siding(Long.toString(id(siding)), use, "");
            // MTR stores the editable depot siding number as the saved rail's name.
            entry.number = MtrOptional.string(siding, "getName", "").strip();
            result.add(entry);
        }
        result.sort(Comparator.comparing(siding -> siding.id));
        return result;
    }

    static void startPlannedTrain(Object sim, Object vehicle) {
        if (!trainMode(vehicle)) throw new IllegalArgumentException("只能启动铁路车底");
        if (flag(vehicle, "getIsOnRoute")) throw new IllegalArgumentException("车底已经在线");
        Object extra = get(vehicle, "vehicleExtraData");
        long now = ((Number) call(sim, "getCurrentMillis")).longValue();
        if (path(vehicle).size() <= 1) throw new IllegalArgumentException("侧线尚无有效交路，请在 MTR 中生成车厂路径");
        call(vehicle, "startUp", new Class<?>[]{long.class, long.class}, TimetableService.PLANNED_DEPARTURE, now);
        if (!flag(vehicle, "getIsOnRoute")) throw new IllegalArgumentException("车底未能出库，请检查车门和运行指令");
        call(extra, "setPowerLevel", new Class<?>[]{int.class}, 1);
        MOVEMENTS.remove(vehicle); PENDING.remove(vehicle); HOLDS.remove(vehicle);
        call(sim, "save");
    }

    static Object findTrain(Object sim, long id) {
        return trains(sim).stream().filter(train -> id(train) == id).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("找不到运行中的列车 " + id));
    }

    private static List<Object> trains(Object sim) {
        List<Object> vehicles = new ArrayList<>();
        for (Object siding : (Collection<?>) get(sim, "sidings")) vehicles.addAll((Collection<?>) get(siding, "vehicles"));
        return vehicles;
    }

    private static boolean trainMode(Object vehicle) { return "TRAIN".equals(get(vehicle, "transportMode").toString()); }

    static Object drivenTrain(Object simulator, UUID player) {
        return trains(simulator).stream().filter(MtrOperations::trainMode).filter(vehicle -> isDriver(vehicle, player)).findFirst().orElse(null);
    }

    static Object hudTrain(Object simulator, UUID player) {
        return trains(simulator).stream().filter(MtrOperations::trainMode).filter(vehicle -> hasDriverKey(vehicle, player)).findFirst().orElse(null);
    }

    private static boolean isDriver(Object vehicle, UUID player) {
        return hasDriverKey(vehicle, player) && allowsDriverControl(vehicle);
    }

    static boolean allowsDriverControl(Object vehicle) {
        return flag(get(vehicle, "vehicleExtraData"), "getIsManualAllowed") && SplitRun.canDrive(vehicle);
    }

    // MTR's rider flag follows the valid key in either hand, independently of ATO.
    private static boolean hasDriverKey(Object vehicle, UUID player) {
        Object extra = get(vehicle, "vehicleExtraData");
        boolean[] matches = {false};
        call(extra, "iterateRidingEntities", new Class<?>[]{Consumer.class}, (Consumer<Object>) rider -> {
            if (player.equals(get(rider, "uuid")) && flag(rider, "isOnVehicle") && flag(rider, "isDriver")) matches[0] = true;
        });
        return matches[0];
    }

    static List<SignalBlock> signalPreview(Object sim, Object vehicle, double range) {
        long trainId = id(vehicle);
        double current = progress(vehicle);
        List<SignalBlock> result = new ArrayList<>();
        String nextStop = (String) call(get(vehicle, "vehicleExtraData"), "getNextStationName");
        boolean stopNamed = false;
        for (Object segment : path(vehicle)) {
            double end = number(segment, "getEndDistance");
            if (end <= current) continue;
            double distance = Math.max(0, number(segment, "getStartDistance") - current);
            if (distance > range) break;
            Object rail = call(segment, "getRail");
            int state = linkedAspect(sim, segment);
            if (state != 2) {
                int nativeState = signalAspect(rail, trainId);
                if (nativeState != 3) state = nativeState;
            }
            String label = "";
            if (!stopNamed && number(segment, "getDwellTime") > 0) {
                label = nextStop;
                stopNamed = true;
            }
            boolean reverse = (Boolean) get(segment, "reversePositions");
            Object from = call(segment, reverse ? "getOrderedPosition2" : "getOrderedPosition1");
            Object to = call(segment, reverse ? "getOrderedPosition1" : "getOrderedPosition2");
            int flags = (flag(rail, "isPlatform") ? 1 : 0) | (connected(sim, from).size() > 2 ? 2 : 0)
                    | (number(segment, "getDwellTime") > 0 ? 4 : 0);
            result.add(new SignalBlock(distance, state, label, blockPos(from).asLong(), blockPos(to).asLong(),
                    (int) number(segment, "getSpeedLimitKilometersPerHour"), flags));
            if (result.size() >= 96) break;
        }
        // A clear signal before a red occupied block is the approach/caution aspect.
        for (int i = 0; i + 1 < result.size(); i++) {
            SignalBlock here = result.get(i), next = result.get(i + 1);
            if (here.state() == 0 && next.state() == 2) result.set(i, new SignalBlock(here.distance(), 1, here.label(), here.from(), here.to(), here.limit(), here.flags()));
        }
        return result;
    }

    private static BlockPos blockPos(Object position) {
        return new BlockPos((int) number(position, "getX"), (int) number(position, "getY"), (int) number(position, "getZ"));
    }

    private static int linkedAspect(Object sim, Object segment) {
        if (!RailSignalService.active() || !type("org.mtr.core.simulation.Simulator").isInstance(sim)) return 3;
        return RailSignalService.aspect((String) get(sim, "dimension"), blockPos(call(segment, "getOrderedPosition1")),
                blockPos(call(segment, "getOrderedPosition2")));
    }

    // Progress is the front of the consist. MTR speed is measured in metres per millisecond.
    static int crossingOccupancy(double head, double length, double velocity, double start, double end) {
        if (head >= start && head - length <= end) return 2;
        return head < start && velocity > 0 && start - head <= velocity * 3000 ? 1 : 0;
    }

    public static void updateCrossingStates(Object sim) {
        if (sim == null) return;
        long now = System.nanoTime();
        synchronized (CROSSING_REFRESH) {
            Long previous = CROSSING_REFRESH.get(sim);
            if (previous != null && now - previous < CROSSING_REFRESH_INTERVAL_NANOS) return;
            CROSSING_REFRESH.put(sim, now);
        }
        String dimension = (String) get(sim, "dimension");
        Collection<RailSignalService.Crossing> crossings = RailSignalService.crossingSnapshot();
        if (crossings.isEmpty()) return;
        List<?> vehicles = trains(sim);
        for (RailSignalService.Crossing crossing : crossings) {
            if (!dimension.equals(crossing.dimension())) continue;
            int state = 0;
            for (Object vehicle : vehicles) {
                if (!trainMode(vehicle)) continue;
                double current = progress(vehicle);
                double length = number(get(vehicle, "vehicleExtraData"), "getTotalVehicleLength");
                double velocity = Math.abs(speed(vehicle));
                for (Object segment : path(vehicle)) {
                    BlockPos first = blockPos(call(segment, "getOrderedPosition1"));
                    BlockPos second = blockPos(call(segment, "getOrderedPosition2"));
                    if (!sameSection(first, second, crossing.start(), crossing.end())) continue;
                    double start = number(segment, "getStartDistance");
                    double end = number(segment, "getEndDistance");
                    state = Math.max(state, crossingOccupancy(current, length, velocity, start, end));
                    if (state == 2) break;
                }
                if (state == 2) break;
            }
            crossing.occupancy().set(state);
        }
    }

    private static boolean sameSection(BlockPos a, BlockPos b, BlockPos c, BlockPos d) {
        return a.equals(c) && b.equals(d) || a.equals(d) && b.equals(c);
    }

    public static void reserveRedSignals(Object sim) {
        if (!RailSignalService.active()) return;
        RailSignalService.forEachBlocked((String) get(sim, "dimension"), (a, b) -> {
            Object rail = railBetween(sim, a, b);
            if (rail == null || ((Collection<?>) call(rail, "getSignalColors")).isEmpty()) return;
            // MTR uses vehicle 0 for manual occupancy. Let its normal tick expire the reservation.
            Class<?> reservation = type(CORE + "Rail$BlockReservation");
            call(rail, "isBlocked", new Class<?>[]{long.class, reservation}, 0L, get(reservation, null, "CURRENTLY_RESERVE"));
        });
    }

    public static boolean blockedByLight(Object vehicle, int index) {
        if (!RailSignalService.active()) return false;
        Object segment = path(vehicle).get(index);
        // A change behind the front of the train must not trap it in the crossing.
        return progress(vehicle) <= number(segment, "getStartDistance") && linkedAspect(get(vehicle, "data"), segment) == 2;
    }

    static Object railBetween(Object data, BlockPos a, BlockPos b) {
        Class<?> position = type(CORE + "Position");
        Class<?>[] signature = {long.class, long.class, long.class};
        Object from = create(position, signature, a.getX(), a.getY(), a.getZ());
        Object to = create(position, signature, b.getX(), b.getY(), b.getZ());
        Map<?, ?> rails = (Map<?, ?>) get(data, "positionsToRail");
        return rails.get(from) instanceof Map<?, ?> adjacent ? adjacent.get(to) : null;
    }

    public static void checkRail(String dimension, BlockPos a, BlockPos b, Consumer<Boolean> result) {
        submit(dimension, sim -> railBetween(sim, a, b) != null, result, error -> result.accept(false));
    }

    public static List<Vec3d> clientCurve(BlockPos a, BlockPos b) {
        Object data = call(type("org.mtr.mod.client.MinecraftClientData"), "getInstance");
        Object rail = data == null ? null : railBetween(data, a, b);
        if (rail == null) return List.of(a.toCenterPos(), b.toCenterPos());
        Object math = get(rail, "railMath");
        double length = number(math, "getLength");
        int steps = Math.min(256, Math.max(2, (int) Math.ceil(length / 4) * 2));
        List<Vec3d> points = new ArrayList<>();
        for (int i = 0; i <= steps; i++) {
            Object v = call(math, "getPosition", new Class<?>[]{double.class, boolean.class}, length * i / steps, false);
            points.add(new Vec3d(component(v, "x"), component(v, "y") + 0.25, component(v, "z")));
        }
        return points;
    }

    private static int signalAspect(Object rail, long trainId) {
        Object colors = call(rail, "getSignalColors");
        if (((java.util.Collection<?>) colors).isEmpty()) return 3;
        Object reservation = Enum.valueOf((Class) type(CORE + "Rail$BlockReservation"), "DO_NOT_RESERVE");
        boolean blocked = (Boolean) call(rail, "isBlocked", new Class<?>[]{long.class, reservation.getClass()}, trainId, reservation);
        return blocked ? 2 : 0;
    }

    record GuidePoint(double x, double y, double z) { }

    static List<GuidePoint> routeGuide(Object vehicle) {
        Movement movement = MOVEMENTS.get(vehicle);
        if (movement == null || !movement.mode().equals("手动调车")) return List.of();
        double head = progress(vehicle), limit = Math.min(head + 128, movement.endpoint());
        List<GuidePoint> points = new ArrayList<>();
        Class<?>[] signature = {double.class};
        // PathData takes a segment-local distance and handles reversed rails itself.
        for (Object segment : path(vehicle)) {
            double start = number(segment, "getStartDistance");
            if (start >= limit || points.size() >= 192) break;
            double end = Math.min(limit, number(segment, "getEndDistance"));
            double from = Math.max(head, start);
            if (end <= from) continue;
            int steps = (int)Math.ceil(end - from);
            for (int i = points.isEmpty() ? 0 : 1; i <= steps && points.size() < 192; i++) {
                Object v = call(segment, "getPosition", signature, from - start + (end - from) * i / steps);
                if (v == null) return points;
                points.add(new GuidePoint(component(v, "x"), component(v, "y"), component(v, "z")));
            }
        }
        return points;
    }

    static List<Branch> branches(Object sim, UUID actor) {
        Object vehicle = requireDriver(sim, actor);
        Junction junction = junction(sim, vehicle);
        List<Branch> result = new ArrayList<>();
        for (int i = 0; i < junction.options().size(); i++) {
            var edge = junction.options().get(i);
            result.add(new Branch(i + 1, coordinates(edge.to()), edge.length(), displayTurn(junction.incoming(), edge),
                    (int)Math.round(edge.speed() * 3600), junction.key(), Math.max(0, junction.end() - progress(vehicle)),
                    signalAspect(edge.rail(), id(vehicle))));
        }
        return result;
    }

    private static String routeJunctionKey(RailSearch.Edge edge) {
        return coordinates(edge.from()) + ">" + coordinates(edge.to());
    }

    private static List<Branch> routeBranches(Object sim, Object vehicle, PlannedJunction state) {
        List<Branch> result = new ArrayList<>();
        for (int i = 0; i < state.options().size(); i++) {
            RailSearch.Edge edge = state.options().get(i);
            result.add(new Branch(i + 1, coordinates(edge.to()), edge.length(), displayTurn(state.incoming(), edge),
                    (int)Math.round(edge.speed() * 3600), state.key(), Math.max(0, state.remaining()),
                    signalAspect(edge.rail(), id(vehicle))));
        }
        return result;
    }

    /** Walk a proposed route without mutating the MTR vehicle. Single exits are followed automatically. */
    private static PlannedJunction routeState(Object sim, Object vehicle, DraftRoute draft) {
        Junction actual = junction(sim, vehicle);
        RailSearch.Edge incoming = actual.incoming();
        double remaining = Math.max(0, actual.end() - progress(vehicle));
        for (int step = 0; step < draft.steps().size(); step++) {
            RouteStep planned = draft.steps().get(step);
            String key = routeJunctionKey(incoming);
            List<RailSearch.Edge> options = step == 0 && key.equals(routeJunctionKey(actual.incoming()))
                    ? actual.options() : connections(sim, incoming, get(vehicle, "transportMode"), true, MtrTuning.ignoreOneWay(vehicle));
            if (!key.equals(planned.junction()) && !(step == 0 && actual.key().equals(planned.junction())))
                throw new IllegalArgumentException("预选进路已变化，请重新规划");
            RailSearch.Edge selected = options.stream().filter(edge -> coordinates(edge.to()).equals(planned.destination())).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("预选道岔已变化，请重新规划"));
            incoming = selected;
            remaining += selected.length();
            int guard = 0;
            while (guard++ < 256) {
                List<RailSearch.Edge> next = connections(sim, incoming, get(vehicle, "transportMode"), true, MtrTuning.ignoreOneWay(vehicle));
                if (next.size() != 1 || remaining >= SHUNT_LOOKAHEAD) {
                    return new PlannedJunction(routeJunctionKey(incoming), incoming, remaining, next);
                }
                incoming = next.get(0);
                remaining += incoming.length();
            }
            throw new IllegalArgumentException("进路规划超过允许范围");
        }
        return new PlannedJunction(actual.key(), actual.incoming(), Math.max(0, actual.end() - progress(vehicle)), actual.options());
    }

    static RoutePlanView routePlan(Object sim, UUID actor) {
        Object vehicle = drivenTrain(sim, actor);
        if (vehicle == null) return emptyRoutePlan();
        return routePlanForVehicle(sim, vehicle);
    }

    static RoutePlanView emptyRoutePlan() {
        return new RoutePlanView("", List.of(), List.of(), "", false);
    }

    private static RoutePlanView routePlanForVehicle(Object sim, Object vehicle) {
        Movement movement = MOVEMENTS.get(vehicle);
        if (movement == null || !"手动调车".equals(movement.mode())) return emptyRoutePlan();
        DraftRoute draft = DRAFT_ROUTES.get(vehicle);
        ActiveRoute active = ACTIVE_ROUTES.get(vehicle);
        List<RouteStep> steps = draft != null ? draft.steps() : active == null ? List.of() : active.steps();
        String destination = draft != null ? draft.destination() : active == null ? "" : active.destination();
        PlannedJunction state = routeState(sim, vehicle, new DraftRoute(steps, destination));
        return new RoutePlanView(destination, steps, routeBranches(sim, vehicle, state), state.key(), active != null && draft == null);
    }

    static RoutePlanView routePlanAdd(Object sim, UUID actor, int number, String expected) {
        Object vehicle = requireDriver(sim, actor);
        requireShunt(vehicle, actor);
        DraftRoute old = DRAFT_ROUTES.getOrDefault(vehicle, new DraftRoute(List.of(), ""));
        PlannedJunction state = routeState(sim, vehicle, old);
        if (number < 1 || number > state.options().size()) throw new IllegalArgumentException("预选道岔已变化");
        RailSearch.Edge selected = state.options().get(number - 1);
        String endpoint = coordinates(selected.to());
        if (!endpoint.equals(expected) && !(state.key() + "|" + endpoint).equals(expected))
            throw new IllegalArgumentException("预选道岔已变化");
        List<RouteStep> steps = new ArrayList<>(old.steps());
        steps.add(new RouteStep(state.key(), endpoint, displayTurn(state.incoming(), selected), (int)Math.round(selected.speed() * 3600)));
        DRAFT_ROUTES.put(vehicle, new DraftRoute(List.copyOf(steps), old.destination()));
        return routePlan(sim, actor);
    }

    static RoutePlanView webRoutePlan(Object sim, long trainId) {
        Object vehicle = findTrain(sim, trainId);
        requireShunt(vehicle, null);
        return routePlanForVehicle(sim, vehicle);
    }

    static RoutePlanView webRoutePlanAdd(Object sim, long trainId, int number, String expected) {
        Object vehicle = findTrain(sim, trainId);
        requireShunt(vehicle, null);
        DraftRoute old = DRAFT_ROUTES.getOrDefault(vehicle, new DraftRoute(List.of(), ""));
        PlannedJunction state = routeState(sim, vehicle, old);
        if (number < 1 || number > state.options().size()) throw new IllegalArgumentException("预选道岔已变化");
        RailSearch.Edge selected = state.options().get(number - 1);
        String endpoint = coordinates(selected.to());
        if (!endpoint.equals(expected) && !(state.key() + "|" + endpoint).equals(expected))
            throw new IllegalArgumentException("预选道岔已变化");
        List<RouteStep> steps = new ArrayList<>(old.steps());
        steps.add(new RouteStep(state.key(), endpoint, displayTurn(state.incoming(), selected), (int)Math.round(selected.speed() * 3600)));
        DRAFT_ROUTES.put(vehicle, new DraftRoute(List.copyOf(steps), old.destination()));
        return routePlanForVehicle(sim, vehicle);
    }

    static RoutePlanView webRoutePlanDestination(Object sim, long trainId, String destination) {
        Object vehicle = findTrain(sim, trainId);
        requireShunt(vehicle, null);
        String value = destination == null ? "" : destination.trim();
        if (value.length() > 120) throw new IllegalArgumentException("最终目的地名称过长");
        DraftRoute old = DRAFT_ROUTES.getOrDefault(vehicle, new DraftRoute(List.of(), ""));
        DRAFT_ROUTES.put(vehicle, new DraftRoute(old.steps(), value));
        return routePlanForVehicle(sim, vehicle);
    }

    static RoutePlanView webRoutePlanUndo(Object sim, long trainId) {
        Object vehicle = findTrain(sim, trainId);
        requireShunt(vehicle, null);
        DraftRoute old = DRAFT_ROUTES.getOrDefault(vehicle, new DraftRoute(List.of(), ""));
        if (!old.steps().isEmpty()) DRAFT_ROUTES.put(vehicle, new DraftRoute(old.steps().subList(0, old.steps().size() - 1), old.destination()));
        return routePlanForVehicle(sim, vehicle);
    }

    static RoutePlanView webRoutePlanClear(Object sim, long trainId) {
        Object vehicle = findTrain(sim, trainId);
        requireShunt(vehicle, null);
        DRAFT_ROUTES.remove(vehicle);
        ACTIVE_ROUTES.remove(vehicle);
        return routePlanForVehicle(sim, vehicle);
    }

    static String webRoutePlanCommit(Object sim, long trainId) {
        Object vehicle = findTrain(sim, trainId);
        requireShunt(vehicle, null);
        DraftRoute draft = DRAFT_ROUTES.get(vehicle);
        if (draft == null || draft.steps().isEmpty()) throw new IllegalArgumentException("请先加入至少一个道岔");
        Junction actual = junction(sim, vehicle);
        RouteStep first = draft.steps().get(0);
        RailSearch.Edge selected = actual.options().stream().filter(edge -> coordinates(edge.to()).equals(first.destination())).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("首个道岔已变化，请重新规划"));
        chooseVehicle(sim, vehicle, null, actual.options().indexOf(selected) + 1, actual.key() + "|" + first.destination());
        List<RouteStep> rest = draft.steps().subList(1, draft.steps().size());
        DRAFT_ROUTES.remove(vehicle);
        if (rest.isEmpty()) ACTIVE_ROUTES.remove(vehicle);
        else ACTIVE_ROUTES.put(vehicle, new ActiveRoute(List.copyOf(rest), draft.destination()));
        return draft.destination().isEmpty() ? "已确认预选进路" : "已确认进路，目的地：" + draft.destination();
    }

    static RoutePlanView routePlanDestination(Object sim, UUID actor, String destination) {
        Object vehicle = requireDriver(sim, actor);
        requireShunt(vehicle, actor);
        String value = destination == null ? "" : destination.trim();
        if (value.length() > 120) throw new IllegalArgumentException("最终目的地名称过长");
        DraftRoute old = DRAFT_ROUTES.getOrDefault(vehicle, new DraftRoute(List.of(), ""));
        DRAFT_ROUTES.put(vehicle, new DraftRoute(old.steps(), value));
        return routePlan(sim, actor);
    }

    static RoutePlanView routePlanUndo(Object sim, UUID actor) {
        Object vehicle = requireDriver(sim, actor);
        DraftRoute old = DRAFT_ROUTES.getOrDefault(vehicle, new DraftRoute(List.of(), ""));
        if (!old.steps().isEmpty()) DRAFT_ROUTES.put(vehicle, new DraftRoute(old.steps().subList(0, old.steps().size() - 1), old.destination()));
        return routePlan(sim, actor);
    }

    static RoutePlanView routePlanClear(Object sim, UUID actor) {
        Object vehicle = requireDriver(sim, actor);
        DRAFT_ROUTES.remove(vehicle);
        ACTIVE_ROUTES.remove(vehicle);
        return routePlan(sim, actor);
    }

    static String routePlanCommit(Object sim, UUID actor) {
        Object vehicle = requireDriver(sim, actor);
        requireShunt(vehicle, actor);
        DraftRoute draft = DRAFT_ROUTES.get(vehicle);
        if (draft == null || draft.steps().isEmpty()) throw new IllegalArgumentException("请先加入至少一个道岔");
        Junction actual = junction(sim, vehicle);
        RouteStep first = draft.steps().get(0);
        RailSearch.Edge selected = actual.options().stream().filter(edge -> coordinates(edge.to()).equals(first.destination())).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("首个道岔已变化，请重新规划"));
        chooseVehicle(sim, vehicle, actor, actual.options().indexOf(selected) + 1, actual.key() + "|" + first.destination());
        List<RouteStep> rest = draft.steps().subList(1, draft.steps().size());
        DRAFT_ROUTES.remove(vehicle);
        if (rest.isEmpty()) ACTIVE_ROUTES.remove(vehicle);
        else ACTIVE_ROUTES.put(vehicle, new ActiveRoute(List.copyOf(rest), draft.destination()));
        return draft.destination().isEmpty() ? "已确认预选进路" : "已确认进路，目的地：" + draft.destination();
    }

    private static void requireShunt(Object vehicle, UUID actor) {
        Movement movement = MOVEMENTS.get(vehicle);
        if (movement == null || !"手动调车".equals(movement.mode()) || (actor == null ? movement.driver() != null : !actor.equals(movement.driver())))
            throw new IllegalArgumentException("请先进入调车");
    }

    private record RoutePath(List<?> segments, int repeatStart, int repeatEnd, double distance) { }
    private static final Map<Object, RoutePath> ROUTE_PATHS = Collections.synchronizedMap(new WeakHashMap<>());

    private static void rememberRoute(Object vehicle) {
        Object extra = get(vehicle, "vehicleExtraData");
        ROUTE_PATHS.computeIfAbsent(vehicle, ignored -> new RoutePath(List.copyOf(path(vehicle)),
                (int) number(extra, "getRepeatIndex1"), (int) number(extra, "getRepeatIndex2"), number(extra, "getTotalDistance")));
    }

    static String drivingMode(Object sim, UUID driver, boolean shunt) {
        Object vehicle = requireDriver(sim, driver);
        if (speed(vehicle) != 0) throw new IllegalArgumentException("请停车后切换驾驶模式");
        Movement movement = MOVEMENTS.get(vehicle);
        if (movement != null && movement.driver() != null && !driver.equals(movement.driver())
                && !LEASES.computeIfAbsent(vehicle, ignored -> new Lease()).released) {
            throw new IllegalArgumentException("此车由另一名司机调车");
        }
        if (shunt) {
            if (movement != null && driver.equals(movement.driver()) && movement.mode().equals("手动调车")) return "已处于调车手动驾驶";
            return toggleShunt(sim, driver);
        }
        Object extra = get(vehicle, "vehicleExtraData");
        if (movement != null) {
            RoutePath original = ROUTE_PATHS.get(vehicle);
            if (original == null || original.segments().isEmpty()) throw new IllegalArgumentException("没有可恢复的线路，请在 MTR 车厂生成路径");
            double head = progress(vehicle);
            List<?> current = path(vehicle);
            int headIndex = anchor(current, head);
            int tailIndex = anchor(current, head - number(extra, "getTotalVehicleLength") + 2e-6);
            if (tailIndex < 0) throw new IllegalArgumentException("需将整列车驶回原线路方向后再切换");
            double restoredHead = Double.NaN;
            for (int candidate = headIndex - tailIndex; candidate < original.segments().size(); candidate++) {
                boolean matches = true;
                for (int index = tailIndex; index <= headIndex; index++) {
                    RailSearch.Edge actual = pathEdge(sim, current.get(index));
                    RailSearch.Edge expected = pathEdge(sim, original.segments().get(candidate - headIndex + index));
                    if (actual.rail() != expected.rail() || !actual.from().equals(expected.from())
                            || !actual.to().equals(expected.to()) || connected(sim, expected.from()).get(expected.to()) != expected.rail()) {
                        matches = false;
                        break;
                    }
                }
                if (matches) {
                    double position = number(original.segments().get(candidate), "getStartDistance") + head - number(current.get(headIndex), "getStartDistance");
                    if (Double.isFinite(restoredHead)) throw new IllegalArgumentException("同一轨道对应多个线路位置，请驶到可唯一定位的区段");
                    restoredHead = position;
                }
            }
            if (!Double.isFinite(restoredHead)) throw new IllegalArgumentException("需将整列车驶回原线路方向后再切换");
            setPath(vehicle, new ArrayList<>(original.segments()));
            set(extra, "repeatIndex1", (long) original.repeatStart());
            set(extra, "repeatIndex2", (long) original.repeatEnd());
            set(extra, "totalDistance", original.distance());
            set(vehicle, "railProgress", restoredHead);
            MOVEMENTS.remove(vehicle);
            ROUTE_PATHS.remove(vehicle);
            LEASES.remove(vehicle);
        }
        HOLDS.remove(vehicle);
        PENDING.remove(vehicle);
        set(vehicle, "atoOverride", false);
        set(vehicle, "manualCooldown", (long) number(extra, "getManualToAutomaticTime"));
        call(vehicle, "setNextStoppingIndex");
        park(vehicle);
        return "已切换到按线路手动驾驶";
    }

    static String toggleShunt(Object sim, UUID driver) {
        Object vehicle = requireDriver(sim, driver);
        String siding = get(sim, "dimension") + "/" + call(get(vehicle, "vehicleExtraData"), "getSidingId");
        if (flag(vehicle, "isMoving")) throw new IllegalArgumentException("请停车后切换调车模式");
        Movement current = MOVEMENTS.get(vehicle);
        if (!Boolean.TRUE.equals(MtrTuning.sidingShunt(siding)) && (current == null || !current.mode().equals("手动调车") || !driver.equals(current.driver()))) {
            throw new IllegalArgumentException("此侧线设为按线路手动驾驶");
        }
        if (current != null && current.driver() != null && !current.driver().equals(driver) && !LEASES.computeIfAbsent(vehicle, ignored -> new Lease()).released) throw new IllegalArgumentException("此车由另一名司机调车");
        if (current != null && current.mode().equals("手动调车") && driver.equals(current.driver())) {
            MOVEMENTS.put(vehicle, new Movement(current.endpoint(), "调车冻结", driver, current.destination()));
            park(vehicle);
            return "调车已冻结";
        }
        var incoming = incoming(sim, vehicle);
        HOLDS.remove(vehicle); PENDING.remove(vehicle);
        installShunt(sim, vehicle, driver, incoming, new ArrayList<>());
        LEASES.remove(vehicle);
        return "已进入调车";
    }

    static String choose(Object sim, UUID actor, int number, String expected) {
        Object vehicle = requireDriver(sim, actor);
        return chooseVehicle(sim, vehicle, actor, number, expected);
    }

    private static String chooseVehicle(Object sim, Object vehicle, UUID actor, int number, String expected) {
        Movement active = MOVEMENTS.get(vehicle);
        if (active == null || !active.mode().equals("手动调车") || (actor == null ? active.driver() != null : !actor.equals(active.driver()))) throw new IllegalArgumentException("请先进入调车");
        Junction junction = junction(sim, vehicle);
        List<RailSearch.Edge> options = junction.options();
        if (number < 1 || number > options.size()) throw new IllegalArgumentException("道岔选项已变化");
        RailSearch.Edge selected = options.get(number - 1);
        if (!expected.equals(coordinates(selected.to())) && !expected.equals(junction.key() + "|" + coordinates(selected.to()))) {
            throw new IllegalArgumentException("道岔选项已变化");
        }
        List<RailSearch.Edge> extension = new ArrayList<>();
        List<?> currentPath = path(vehicle);
        for (int index = anchor(currentPath, progress(vehicle)) + 1; index <= junction.index(); index++) {
            var edge = pathEdge(sim, currentPath.get(index));
            extension.add(shuntEdge(sim, edge.rail(), edge.from(), edge.to(), MtrTuning.ignoreOneWay(vehicle)));
        }
        extension.add(selected);
        installShunt(sim, vehicle, actor, selected, extension);
        return "已选方向 → " + coordinates(selected.to()) + "。请用驾驶档位继续行驶。";
    }

    private static void installShunt(Object sim, Object vehicle, UUID actor, RailSearch.Edge last, List<RailSearch.Edge> extension) {
        extendMainLine(sim, vehicle, last, extension, SHUNT_LOOKAHEAD);
        RailSearch.Edge end = extension.isEmpty() ? last : extension.get(extension.size() - 1);
        install(sim, vehicle, extension, "手动调车", actor, coordinates(end.to()));
        SHUNT_RETRY.remove(vehicle);
    }

    // Limit by distance, not visited nodes: a loop is a valid continuation on the next lap.
    private static void extendMainLine(Object sim, Object vehicle, RailSearch.Edge last, List<RailSearch.Edge> extension, double remaining) {
        Object mode = get(vehicle, "transportMode");
        boolean ignoreOneWay = MtrTuning.ignoreOneWay(vehicle);
        while (remaining > 0) {
            var options = connections(sim, last, mode, true, ignoreOneWay);
            if (options.isEmpty()) break;
            RailSearch.Edge incoming = last;
            last = options.size() == 1 ? options.get(0) : options.stream().min(Comparator
                    .comparingDouble((RailSearch.Edge edge) -> Math.abs(entryTurn(incoming, edge)))
                    .thenComparing(Comparator.comparingDouble(RailSearch.Edge::speed).reversed())).orElseThrow();
            extension.add(last);
            remaining -= last.length();
        }
    }

    static String reverseShunt(Object sim, UUID actor) {
        Object vehicle = requireDriver(sim, actor);
        return reverseShuntVehicle(sim, vehicle, actor);
    }

    private static String reverseShuntVehicle(Object sim, Object vehicle, UUID actor) {
        validate(vehicle, true);
        Movement movement = MOVEMENTS.get(vehicle);
        if (movement == null || !"手动调车".equals(movement.mode()) || (actor == null ? movement.driver() != null : !actor.equals(movement.driver()))) throw new IllegalArgumentException("请先进入调车");
        if (flag(vehicle, "isMoving")) throw new IllegalArgumentException("请停车后换向");
        List<?> old = path(vehicle);
        int index = anchor(old, progress(vehicle));
        RailSearch.Edge incoming = incoming(sim, vehicle);
        Object extra = get(vehicle, "vehicleExtraData");
        double head = progress(vehicle), tail = head - number(extra, "getTotalVehicleLength");
        int last = anchor(old, Math.nextUp(tail) + 2e-6);
        if (last < 0 || index < last) throw new IllegalArgumentException("车尾路径不完整，无法换向");
        double base = Math.max(number(extra, "getDefaultPosition") + END_MARGIN, number(old.get(index), "getStartDistance"));
        double newHead = base + number(old.get(index), "getEndDistance") - tail;
        List<Object> plan = new ArrayList<>();
        double end = base;
        RailSearch.Edge back = null;
        for (int i=index; i>=last; i--) {
            var segment = pathEdge(sim, old.get(i));
            if (connected(sim, segment.from()).get(segment.to()) != segment.rail()) throw new IllegalArgumentException("轨道已修改，请重新选择进路");
            back = shuntEdge(sim, segment.rail(), segment.to(), segment.from(), MtrTuning.ignoreOneWay(vehicle));
            if (back.speed() <= 0) throw new IllegalArgumentException("车厂禁止逆向使用单向轨道");
            plan.add(makeSegment(back, end, end + back.length(), 0, 0, 0));
            end += back.length();
        }
        setPath(vehicle, plan);
        set(vehicle, "railProgress", newHead);
        set(vehicle, "reversed", !(Boolean) get(vehicle, "reversed"));
        PENDING.remove(vehicle);
        HOLDS.remove(vehicle);
        MOVEMENTS.put(vehicle, new Movement(end - END_MARGIN, "手动调车", actor, coordinates(back.to())));
        SHUNT_RETRY.remove(vehicle);
        park(vehicle);
        return "已换向，请选择前方道岔或使用驾驶档位继续";
    }

    static List<WebBranch> webShuntBranches(Object sim, long trainId) {
        Object vehicle = findTrain(sim, trainId);
        Movement movement = MOVEMENTS.get(vehicle);
        if (movement == null || !"手动调车".equals(movement.mode()) || movement.driver() != null) throw new IllegalArgumentException("列车尚未进入网页调车");
        return branchesForVehicle(sim, vehicle);
    }

    static String webShuntEnter(Object sim, long trainId) {
        Object vehicle = findTrain(sim, trainId);
        if (!trainMode(vehicle) || flag(vehicle, "isMoving")) throw new IllegalArgumentException("请先停车后进入网页调车");
        Movement current = MOVEMENTS.get(vehicle);
        if (current != null && current.driver() != null) throw new IllegalArgumentException("列车正在由玩家手动驾驶");
        if (current != null && "手动调车".equals(current.mode()) && current.driver() == null) return "列车已在网页调车模式";
        RailSearch.Edge incoming = incoming(sim, vehicle);
        HOLDS.remove(vehicle); PENDING.remove(vehicle);
        installShunt(sim, vehicle, null, incoming, new ArrayList<>());
        return "已进入网页调车";
    }

    static String webShuntChoose(Object sim, long trainId, int number, String expected) {
        Object vehicle = findTrain(sim, trainId);
        Junction junction = junction(sim, vehicle);
        if (number < 1 || number > junction.options().size() || !sectionId(junction.options().get(number - 1).rail()).equals(expected))
            throw new IllegalArgumentException("道岔选项已变化，请重新选择");
        chooseVehicle(sim, vehicle, null, number, junction.key() + "|" + coordinates(junction.options().get(number - 1).to()));
        return "已选择调车进路 " + number;
    }

    static String webShuntReverse(Object sim, long trainId) {
        return reverseShuntVehicle(sim, findTrain(sim, trainId), null);
    }

    private static List<WebBranch> branchesForVehicle(Object sim, Object vehicle) {
        Junction junction = junction(sim, vehicle);
        List<WebBranch> result = new ArrayList<>();
        for (int i = 0; i < junction.options().size(); i++) {
            RailSearch.Edge edge = junction.options().get(i);
            result.add(new WebBranch(i + 1, sectionId(edge.rail()), displayTurn(junction.incoming(), edge),
                    Math.max(0, junction.end() - progress(vehicle)), signalAspect(edge.rail(), id(vehicle)),
                    occupancy(sim, vehicle, junction.index(), List.of(edge))));
        }
        return result;
    }

    private static Object requireDriver(Object sim, UUID actor) {
        Object vehicle = drivenTrain(sim, actor);
        if (vehicle == null) throw new IllegalArgumentException("请先持 MTR 驾驶钥匙进入允许手动驾驶的列车");
        return vehicle;
    }

    private record Junction(int index, RailSearch.Edge incoming, double end, List<RailSearch.Edge> options) {
        String key() { return coordinates(incoming.from()) + ">" + coordinates(incoming.to()) + "@" + end; }
    }

    private static Junction junction(Object sim, Object vehicle) {
        validate(vehicle, true);
        Movement movement = MOVEMENTS.get(vehicle);
        boolean active = movement != null && "手动调车".equals(movement.mode());
        if (flag(vehicle, "isMoving") && !active) throw new IllegalArgumentException("请先停车并进入调车");
        List<?> currentPath = path(vehicle);
        int index = anchor(currentPath, progress(vehicle));
        if (index < 0) throw new IllegalArgumentException("当前位置没有可用于接续的轨道");
        int last = active ? currentPath.size() - 1 : index;
        for (; index <= last; index++) {
            Object segment = currentPath.get(index);
            RailSearch.Edge edge = pathEdge(sim, segment);
            double end = number(segment, "getEndDistance");
            if (connected(sim, edge.from()).get(edge.to()) != edge.rail()) throw new IllegalArgumentException("前方轨道已修改");
            List<RailSearch.Edge> options = connections(sim, edge, get(vehicle, "transportMode"), true, MtrTuning.ignoreOneWay(vehicle));
            if (end > progress(vehicle) + 1e-6 && (options.size() > 1 || index == last)) {
                // Menu and confirmation must use the same left-to-right indices.
                options.sort(Comparator.comparingDouble(next -> displayTurn(edge, next)));
                return new Junction(index, edge, end, options);
            }
        }
        throw new IllegalArgumentException("前方没有可修改的进路");
    }

    static String dispatch(Object sim, long trainId, long platformId) {
        return dispatch(sim, trainId, Long.toString(platformId), null);
    }

    static String dispatch(Object sim, long trainId, Long platformId, String coordinate) {
        return dispatch(sim, trainId, platformId == null ? null : Long.toString(platformId), coordinate, false);
    }

    static String dispatch(Object sim, long trainId, String platformTarget, String coordinate) {
        return dispatch(sim, trainId, platformTarget, coordinate, false);
    }

    record WebBranch(int index, String section, double angle, double remaining, int signal, Occupancy preview) { }
    record OccupiedSection(String id, double from, double to) { }
    record Occupancy(double length, List<OccupiedSection> sections) { }

    private static String sectionId(Object rail) { return (String) call(rail, "getHexId"); }

    // Walk backwards from the same head stop used by install(), retaining the existing path under the train.
    private static Occupancy occupancy(Object sim, Object vehicle, int index, List<RailSearch.Edge> extension) {
        double length = number(get(vehicle, "vehicleExtraData"), "getTotalVehicleLength");
        double remaining = length, margin = END_MARGIN;
        List<OccupiedSection> sections = new ArrayList<>();
        List<?> current = path(vehicle);
        int next = extension.size();
        while (remaining > 1e-6 && (next > 0 || index >= 0)) {
            RailSearch.Edge edge = next > 0 ? extension.get(--next) : pathEdge(sim, current.get(index--));
            double head = edge.length() - margin;
            margin = Math.max(0, -head);
            if (head <= 0) continue;
            double used = Math.min(head, remaining);
            boolean reverse = directedOffset(edge, 0) > 0;
            double start = (head - used) / edge.length(), end = head / edge.length();
            sections.add(new OccupiedSection(sectionId(edge.rail()), reverse ? 1 - start : start, reverse ? 1 - end : end));
            remaining -= used;
        }
        return new Occupancy(length, sections);
    }

    private static List<RailSearch.Edge> sectionRoute(Object sim, Object vehicle, RailSearch.Edge incoming, String section) {
        if (section == null || section.isBlank()) throw new IllegalArgumentException("请选择轨道区间");
        if (section.equals(sectionId(incoming.rail()))) {
            List<?> current = path(vehicle);
            if (number(current.get(anchor(current, progress(vehicle))), "getEndDistance") - END_MARGIN <= progress(vehicle))
                throw new IllegalArgumentException("列车已到达该区间末端");
            return List.of();
        }
        Object mode = get(vehicle, "transportMode");
        List<RailSearch.Edge> route = RailSearch.find(incoming, edge -> connections(sim, edge, mode),
                edge -> section.equals(sectionId(edge.rail())));
        if (route.isEmpty()) throw new IllegalArgumentException("从当前行进方向无法到达该区间");
        return route;
    }

    static Occupancy previewSection(Object sim, long trainId, String section) {
        Object vehicle = findTrain(sim, trainId);
        validate(vehicle, false, true);
        return occupancy(sim, vehicle, anchor(path(vehicle), progress(vehicle)), sectionRoute(sim, vehicle, incoming(sim, vehicle), section));
    }

    static String dispatchSection(Object sim, long trainId, String section) {
        return dispatch(sim, trainId, null, null, true, Objects.requireNonNull(section));
    }

    private static String dispatch(Object sim, long trainId, String platformTarget, String coordinate, boolean takeover) {
        return dispatch(sim, trainId, platformTarget, coordinate, takeover, null);
    }

    private static String dispatch(Object sim, long trainId, String platformTarget, String coordinate, boolean takeover, String section) {
        Object vehicle = findTrain(sim, trainId);
        validate(vehicle, false, takeover);
        if (HOLDS.containsKey(vehicle)) throw new IllegalArgumentException("请先解除扣车或恢复运行");
        Object mode = get(vehicle, "transportMode");
        RailSearch.Edge incoming = incoming(sim, vehicle);
        java.util.function.Predicate<RailSearch.Edge> goal;
        String name;
        RailPoint point;
        List<RailSearch.Edge> selectedOverride = List.of();
        if (section != null) {
            point = null;
            selectedOverride = sectionRoute(sim, vehicle, incoming, section);
            goal = edge -> section.equals(sectionId(edge.rail()));
            name = "轨道区间 " + section;
        } else if (platformTarget != null) {
            point = null;
            Object target = ((Map<?, ?>) get(sim, "platformIdMap")).get(Long.parseLong(platformTarget));
            if (target == null || !trainMode(target)) throw new IllegalArgumentException("铁路站台不存在");
            Object p1 = get(target, "position1");
            Object p2 = get(target, "position2");
            goal = edge -> flag(edge.rail(), "isPlatform") && sameEndpoints(edge, p1, p2);
            name = targetName(target);
        } else {
            if (coordinate == null || !coordinate.matches("-?\\d+,-?\\d+,-?\\d+")) throw new IllegalArgumentException("请输入轨道节点坐标 X,Y,Z");
            Object position = parsePosition(coordinate);
            if (connected(sim, position).isEmpty()) {
                point = nearestRail(sim, position, mode);
                goal = edge -> edge.rail() == point.rail();
            } else {
                point = null;
                goal = edge -> edge.to().equals(position);
            }
            name = coordinates(position);
        }
        int index = anchor(path(vehicle), progress(vehicle));
        Object currentSegment = path(vehicle).get(index);
        boolean targetOnCurrentRail = platformTarget == null && goal.test(incoming) && (point == null ||
                number(currentSegment, "getStartDistance") + directedOffset(incoming, point.offset()) > progress(vehicle) + END_MARGIN);
        List<RailSearch.Edge> selected = targetOnCurrentRail ? List.of() :
                (selectedOverride.isEmpty() ? RailSearch.find(incoming, edge -> connections(sim, edge, mode), goal) : selectedOverride);
        if (selected.isEmpty() && !targetOnCurrentRail) throw new IllegalArgumentException("从当前行进方向无法到达目标");
        if (flag(vehicle, "isMoving")) {
            if (takeover) {
                set(vehicle, "atoOverride", true);
                set(vehicle, "manualCooldown", 0L);
            }
            double velocity = speed(vehicle);
            Object extra = get(vehicle, "vehicleExtraData");
            double deceleration = number(extra, "getDeceleration");
            double brakingPoint = progress(vehicle) + velocity * velocity / (2 * Math.max(4e-7, deceleration)) + Math.max(1, velocity * 100);
            PENDING.put(vehicle, new PendingDispatch(platformTarget, coordinate, section, brakingPoint, name));
            set(vehicle, "stoppingCooldown", 0L);
            return "列车 " + trainId + " 将先停车，再调度至 " + name;
        }
        PENDING.remove(vehicle);
        install(sim, vehicle, selected, "在线调度", null, name);
        if (point != null) {
            RailSearch.Edge last = targetOnCurrentRail ? incoming : selected.get(selected.size() - 1);
            List<?> plan = path(vehicle);
            Object segment = plan.get(plan.size() - 1);
            double offset = Math.min(last.length() - END_MARGIN, directedOffset(last, point.offset()));
            double endpoint = number(segment, "getStartDistance") + Math.max(END_MARGIN, offset);
            MOVEMENTS.put(vehicle, new Movement(endpoint, "在线调度", null, name));
            call(get(vehicle, "vehicleExtraData"), "setStoppingPoint", new Class<?>[]{double.class}, endpoint);
        }
        return "列车 " + trainId + " 已调度至 " + name;
    }

    static String setOnline(Object sim, long trainId) {
        Object vehicle = findTrain(sim, trainId);
        if (get(vehicle, "siding") instanceof org.mtr.core.data.Siding siding && siding.usesTimetable()) throw new IllegalArgumentException("车次运行已接管发车，请通过计划调度");
        if (!trainMode(vehicle)) throw new IllegalArgumentException("只能操作铁路列车");
        if (flag(vehicle, "getIsOnRoute")) throw new IllegalArgumentException("列车已经在线");
        Object extra = get(vehicle, "vehicleExtraData");
        long now = ((Number) call(sim, "getCurrentMillis")).longValue();
        call(vehicle, "startUp", new Class<?>[]{long.class, long.class}, -1L, now);
        call(extra, "setPowerLevel", new Class<?>[]{int.class}, 1);
        MOVEMENTS.remove(vehicle); PENDING.remove(vehicle); HOLDS.remove(vehicle);
        call(sim, "sync"); call(sim, "save");
        return "列车 " + trainId + " 已上线并立即发车";
    }

    static String setOffline(Object sim, long trainId) {
        Object vehicle = findTrain(sim, trainId);
        if (!trainMode(vehicle)) throw new IllegalArgumentException("只能操作铁路列车");
        if (!flag(vehicle, "getIsOnRoute")) throw new IllegalArgumentException("列车已经在车厂");
        if (flag(vehicle, "isMoving")) {
            Object platform = nearestPlatform(sim, vehicle);
            if (platform == null) throw new IllegalArgumentException("线路上没有可用于清客的车站");
            OFFLINE_PENDING.put(vehicle, 1);
            dispatch(sim, trainId, id(platform), null);
            return "列车将前往最近车站清客并自动回库";
        }
        forceHome(vehicle);
        call(sim, "sync"); call(sim, "save");
        return "列车 " + trainId + " 已下线并回库";
    }
    static void forceHome(Object vehicle) {
        Object extra = get(vehicle, "vehicleExtraData");
        call(extra, "closeDoors"); call(extra, "setPowerLevel", new Class<?>[]{int.class}, 0);
        set(vehicle, "railProgress", number(extra, "getDefaultPosition"));
        set(vehicle, "speed", 0d); set(vehicle, "departureIndex", -1L); set(vehicle, "sidingDepartureTime", -1L);
        MOVEMENTS.remove(vehicle); PENDING.remove(vehicle); HOLDS.remove(vehicle); ROUTE_PATHS.remove(vehicle); OFFLINE_PENDING.remove(vehicle);
    }
    private static Object nearestPlatform(Object sim, Object vehicle) {
        Object mode = get(vehicle, "transportMode");
        RailSearch.Edge incoming;
        try { incoming = incoming(sim, vehicle); } catch (RuntimeException ignored) { return null; }
        Object best = null;
        double bestCost = Double.POSITIVE_INFINITY;
        for (Object platform : (Collection<?>) get(sim, "platforms")) {
            if (!Objects.equals(get(platform, "transportMode"), mode) || flag(platform, "isSiding")) continue;
            Object a = get(platform, "position1"), b = get(platform, "position2");
            List<RailSearch.Edge> route = RailSearch.find(incoming, edge -> connections(sim, edge, mode),
                    edge -> flag(edge.rail(), "isPlatform") && sameEndpoints(edge, a, b));
            if (route.isEmpty()) continue;
            boolean occupied = platformOccupied(platform) || route.stream().anyMatch(edge -> railOccupied(edge.rail()));
            if (occupied) continue;
            double cost = route.stream().mapToDouble(edge -> edge.length() / Math.max(1e-6, edge.speed())).sum();
            if (cost < bestCost) { bestCost = cost; best = platform; }
        }
        return best;
    }
    private static double directedOffset(RailSearch.Edge edge, double offset) {
        int order = ((Number) call(edge.from(), "compareTo", new Class<?>[]{type(CORE + "Position")}, edge.to())).intValue();
        return order <= 0 ? offset : edge.length() - offset;
    }

    private static RailPoint nearestRail(Object sim, Object position, Object mode) {
        double x = number(position, "getX") + 0.5, y = number(position, "getY"), z = number(position, "getZ") + 0.5;
        RailPoint closest = null;
        for (Object rail : (Collection<?>) get(sim, "rails")) {
            if (!Objects.equals(call(rail, "getTransportMode"), mode) || flag(rail, "isSiding")) continue;
            Object math = get(rail, "railMath");
            double length = number(math, "getLength");
            if (!(length > END_MARGIN * 2)) continue;
            var signature = new Class<?>[]{double.class, boolean.class};
            int steps = (int) Math.ceil(length / 4);
            if (steps > 1024) continue;
            Object previous = call(math, "getPosition", signature, 0d, false);
            for (int i = 1; i <= steps; i++) {
                Object next = call(math, "getPosition", signature, i * length / steps, false);
                double ax = component(previous, "x"), ay = component(previous, "y"), az = component(previous, "z");
                double dx = component(next, "x") - ax, dy = component(next, "y") - ay, dz = component(next, "z") - az;
                double lengthSquared = dx * dx + dy * dy + dz * dz;
                if (lengthSquared > 0) {
                    double fraction = Math.max(0, Math.min(1, ((x - ax) * dx + (y - ay) * dy + (z - az) * dz) / lengthSquared));
                    double ex = x - ax - fraction * dx, ey = y - ay - fraction * dy, ez = z - az - fraction * dz;
                    double distance = ex * ex + ey * ey + ez * ez;
                    if (distance <= 4 && (closest == null || distance < closest.distance())) {
                        closest = new RailPoint(rail, (i - 1 + fraction) * length / steps, distance);
                    }
                }
                previous = next;
            }
        }
        if (closest == null) throw new IllegalArgumentException("该坐标两格内没有铁路轨道");
        return closest;
    }

    static String control(Object sim, long trainId, String action) {
        Object vehicle = findTrain(sim, trainId);
        return switch (action) {
            case "emergency", "hold" -> {
                if (MOVEMENTS.get(vehicle) != null && MOVEMENTS.get(vehicle).driver() != null) throw new IllegalArgumentException("列车正在调车");
                validate(vehicle, false);
                boolean emergency = action.equals("emergency");
                double deceleration = emergency ? 4e-5 : number(get(vehicle, "vehicleExtraData"), "getDeceleration");
                double velocity = speed(vehicle);
                HOLDS.put(vehicle, new TrainHold(progress(vehicle) + velocity * velocity / (2 * deceleration), emergency ? "紧急停车" : "扣车"));
                PENDING.remove(vehicle);
                set(vehicle, "stoppingCooldown", 0L);
                yield emergency ? "已命令列车紧急制动" : "已命令列车制动并保持停车";
            }
            case "resume", "release" -> {
                TrainHold previous = HOLDS.get(vehicle);
                if (action.equals("release") && (previous == null || !previous.mode().equals("扣车"))) throw new IllegalArgumentException("该列车未被扣车");
                if (HOLDS.remove(vehicle) == null && PENDING.remove(vehicle) == null) throw new IllegalArgumentException("该列车没有可解除的停车指令");
                set(vehicle, "stoppingCooldown", 0L);
                yield "已解除停车指令";
            }
            default -> throw new IllegalArgumentException("无此调度指令");
        };
    }

    static String deleteTrain(Object sim, long trainId) {
        Object vehicle = findTrain(sim, trainId);
        if (flag(vehicle, "isMoving")) throw new IllegalArgumentException("列车正在运行，请停车后再删除");
        Object extra = get(vehicle, "vehicleExtraData");
        if (flag(extra, "getIsCurrentlyManual")) throw new IllegalArgumentException("列车正在由玩家手动驾驶");
        Movement movement = MOVEMENTS.get(vehicle);
        if (movement != null && (movement.driver() != null || "手动调车".equals(movement.mode()))) throw new IllegalArgumentException("请先退出调车模式后再删除");
        boolean removed = false;
        for (Object siding : (Collection<?>) get(sim, "sidings")) {
            @SuppressWarnings("unchecked") Collection<Object> vehicles = (Collection<Object>) get(siding, "vehicles");
            removed |= vehicles.remove(vehicle);
        }
        if (!removed) throw new IllegalArgumentException("列车已不存在");
        MOVEMENTS.remove(vehicle);
        ROUTE_PATHS.remove(vehicle);
        LEASES.remove(vehicle);
        PENDING.remove(vehicle);
        HOLDS.remove(vehicle);
        OPERATORS.remove(vehicle);
        call(sim, "sync");
        call(sim, "save");
        return "已删除列车 " + trainId;
    }

    private static void validate(Object vehicle, boolean manual) {
        validate(vehicle, manual, false);
    }

    private static void validate(Object vehicle, boolean manual, boolean takeover) {
        Object extra = get(vehicle, "vehicleExtraData");
        if (!trainMode(vehicle) || (!manual && (!flag(vehicle, "getIsOnRoute") || flag(vehicle, "closeToDepot")))) {
            throw new IllegalArgumentException("请选已驶离车厂的在途铁路列车");
        }
        if (!manual && !takeover && flag(extra, "getIsCurrentlyManual")) throw new IllegalArgumentException("驾驶员正在控制此列车");
    }

    private static RailSearch.Edge incoming(Object sim, Object vehicle) {
        List<?> path = path(vehicle);
        int index = anchor(path, progress(vehicle));
        if (index < 0) throw new IllegalArgumentException("当前位置没有可用于接续的轨道");
        RailSearch.Edge edge = pathEdge(sim, path.get(index));
        if (connected(sim, edge.from()).get(edge.to()) != edge.rail()) throw new IllegalArgumentException("当前轨道已修改或无法读取");
        return edge;
    }

    private static RailSearch.Edge pathEdge(Object sim, Object segment) {
        boolean reverse = (Boolean) get(segment, "reversePositions");
        Object from = call(segment, reverse ? "getOrderedPosition2" : "getOrderedPosition1");
        Object to = call(segment, reverse ? "getOrderedPosition1" : "getOrderedPosition2");
        Object rail = call(segment, "getRail");
        if (rail == null) throw new IllegalArgumentException("当前轨道已修改或无法读取");
        return edge(sim, rail, from, to);
    }

    /** A stopped head exactly on a joint has not entered the next segment. */
    private static int anchor(List<?> path, double progress) {
        for (int i = path.size() - 1; i >= 0; i--) if (number(path.get(i), "getStartDistance") < progress - 1e-6) return i;
        return -1;
    }

    private static Map<?, ?> connected(Object sim, Object from) {
        Object map = ((Map<?, ?>) get(sim, "positionsToRail")).get(from);
        return map == null ? Map.of() : (Map<?, ?>) map;
    }

    private static RailSearch.Edge edge(Object sim, Object rail, Object from, Object to) {
        Class<?> position = type(CORE + "Position");
        Object heading = call(rail, "getStartAngle", new Class<?>[]{position}, from);
        Object arrival = call(call(rail, "getStartAngle", new Class<?>[]{position}, to), "getOpposite");
        double speed = ((Number) call(rail, "getSpeedLimitMetersPerMillisecond", new Class<?>[]{position}, from)).doubleValue();
        if (speed > 0) {
            String dimension = (String) get(sim, "dimension");
            long railId = RailSpeedLimit.railId((String) call(rail, "getHexId"));
            Integer limit = MtrTuning.speedLimit(dimension, railId);
            if (limit != null) speed = RailSpeedLimit.of(limit).metersPerMillisecond();
        }
        return new RailSearch.Edge(rail, from, to, heading, arrival, number(get(rail, "railMath"), "getLength"), speed);
    }

    static void setSpeedLimit(Object sim, long railId, int kmh) { String dimension = (String) get(sim, "dimension"); MtrTuning.setSpeedLimit(dimension, railId, kmh); }
    static void clearSpeedLimit(Object sim, long railId) { String dimension = (String) get(sim, "dimension"); MtrTuning.clearSpeedLimit(dimension, railId); }

    private static double turn(RailSearch.Edge incoming, RailSearch.Edge next) {
        double a = ((Number)get(incoming.arrival(), "angleDegrees")).doubleValue();
        double b = ((Number)get(next.heading(), "angleDegrees")).doubleValue();
        return Math.IEEEremainder(b-a,360);
    }

    private static double displayTurn(RailSearch.Edge incoming, RailSearch.Edge next) {
        // Parallel crossovers share the entry tangent. Project the outgoing chord onto
        // the arriving train's axes; in Minecraft X/Z, positive lateral means right.
        double heading = Math.toRadians(((Number) get(incoming.arrival(), "angleDegrees")).doubleValue());
        double dx = number(next.to(), "getX") - number(next.from(), "getX");
        double dz = number(next.to(), "getZ") - number(next.from(), "getZ");
        double lateral = dz * Math.cos(heading) - dx * Math.sin(heading);
        double forward = dx * Math.cos(heading) + dz * Math.sin(heading);
        if (Math.abs(lateral) < 1e-4) return turn(incoming, next);
        return Math.toDegrees(Math.atan2(lateral, forward));
    }

    private static double entryTurn(RailSearch.Edge incoming, RailSearch.Edge next) {
        try {
            Object aMath = get(incoming.rail(), "railMath"), bMath = get(next.rail(), "railMath");
            double aLength = number(aMath, "getLength"), bLength = number(bMath, "getLength");
            double sample = Math.min(2, Math.max(.25, Math.min(aLength, bLength) / 4));
            boolean reverseA = directedOffset(incoming, 0) > 0, reverseB = directedOffset(next, 0) > 0;
            Object a0 = call(aMath, "getPosition", new Class<?>[]{double.class, boolean.class}, Math.max(0, aLength - sample), reverseA);
            Object a1 = call(aMath, "getPosition", new Class<?>[]{double.class, boolean.class}, aLength, reverseA);
            Object b0 = call(bMath, "getPosition", new Class<?>[]{double.class, boolean.class}, 0d, reverseB);
            Object b1 = call(bMath, "getPosition", new Class<?>[]{double.class, boolean.class}, sample, reverseB);
            double ax = component(a1, "x") - component(a0, "x"), az = component(a1, "z") - component(a0, "z");
            double bx = component(b1, "x") - component(b0, "x"), bz = component(b1, "z") - component(b0, "z");
            return Math.toDegrees(Math.atan2(ax * bz - az * bx, ax * bx + az * bz));
        } catch (RuntimeException ignored) {
            return turn(incoming, next);
        }
    }
    private static RailSearch.Edge shuntEdge(Object sim, Object rail, Object from, Object to, boolean ignoreOneWay) {
        var forward = edge(sim, rail, from, to);
        double limit = forward.speed() > 0 || !ignoreOneWay ? forward.speed() : edge(sim, rail, to, from).speed();
        return new RailSearch.Edge(rail, from, to, forward.heading(), forward.arrival(), forward.length(), Math.min(100d/3600, limit));
    }
    private static List<RailSearch.Edge> connections(Object sim, RailSearch.Edge incoming, Object mode) {
        return connections(sim, incoming, mode, false, false);
    }
    private static List<RailSearch.Edge> connections(Object sim, RailSearch.Edge incoming, Object mode, boolean shunt, boolean ignoreOneWay) {
        List<RailSearch.Edge> result = new ArrayList<>();
        connected(sim, incoming.to()).forEach((to, rail) -> {
            if (!Objects.equals(call(rail, "getTransportMode"), mode) || to.equals(incoming.from()) || (!shunt && flag(rail, "isSiding"))) return;
            RailSearch.Edge next = shunt ? shuntEdge(sim, rail, incoming.to(), to, ignoreOneWay) : edge(sim, rail, incoming.to(), to);
            if (next.speed() > 0 && Double.isFinite(next.length()) && (shunt ? next.length() >= 1 - 1e-6 && Math.abs(turn(incoming,next)) <= 90
                    : next.length() > END_MARGIN * 2 && next.heading().equals(incoming.arrival()))) result.add(next);
        });
        result.sort(Comparator.comparingDouble((RailSearch.Edge next) -> shunt ? turn(incoming,next) : 0).thenComparing(next -> coordinates(next.to())));
        return result;
    }

    private static boolean sameEndpoints(RailSearch.Edge edge, Object a, Object b) {
        return edge.from().equals(a) && edge.to().equals(b) || edge.from().equals(b) && edge.to().equals(a);
    }

    private static void install(Object sim, Object vehicle, List<RailSearch.Edge> edges, String mode, UUID driver, String destination) {
        Object extra = get(vehicle, "vehicleExtraData");
        rememberRoute(vehicle);
        List<?> old = path(vehicle);
        int anchor = anchor(old, progress(vehicle));
        List<Object> plan = new ArrayList<>(old.subList(0, anchor + 1));
        double end = number(plan.get(anchor), "getEndDistance");
        int stopIndex = ((Number) call(plan.get(anchor), "getStopIndex")).intValue();
        for (RailSearch.Edge edge : edges) {
            plan.add(makeSegment(edge, end, end + edge.length(), 0, 0, stopIndex));
            end += edge.length();
        }
        setPath(vehicle, plan);
        set(vehicle, "deviationSpeedAdjustment", 1.0);
        set(vehicle, "stoppingCooldown", 0L);
        set(vehicle, "atoOverride", driver == null);
        call(extra, "closeDoors");
        if (!flag(vehicle, "isMoving")) call(extra, "setPowerLevel", new Class<?>[]{int.class}, 0);
        call(extra, "setStoppingPoint", new Class<?>[]{double.class}, end - END_MARGIN);
        if (driver != null && !flag(vehicle, "getIsOnRoute")) {
            set(vehicle, "railProgress", Math.nextUp(number(extra, "getDefaultPosition")));
        }
        MOVEMENTS.put(vehicle, new Movement(end - END_MARGIN, mode, driver, destination));
    }

    private static Object makeSegment(RailSearch.Edge edge, double start, double end, long savedRail, long dwell, int stopIndex) {
        Class<?> pathClass = type(CORE + "PathData");
        Class<?> position = type(CORE + "Position");
        Object proto = create(pathClass, new Class<?>[]{type(CORE + "Rail"), long.class, long.class, int.class, position, position},
                edge.rail(), savedRail, dwell, stopIndex, edge.from(), edge.to());
        Object segment = create(pathClass, new Class<?>[]{pathClass, double.class, double.class}, proto, start, end);
        set(segment, "speedLimit", Math.max(1L, Math.round(edge.speed() * 3600)));
        return segment;
    }

    private static void setPath(Object vehicle, List<Object> plan) {
        Object extra = get(vehicle, "vehicleExtraData");
        Object immutable = create(path(vehicle).getClass(), new Class<?>[]{Collection.class}, plan);
        @SuppressWarnings("unchecked") Collection<Object> serialized = (Collection<Object>) get(extra, "path");
        serialized.clear();
        serialized.addAll(plan);
        set(extra, "immutablePath", immutable);
        double end = number(plan.get(plan.size() - 1), "getEndDistance");
        set(extra, "totalDistance", end + Math.max(0, (number(extra, "getRailLength") - number(extra, "getTotalVehicleLength")) / 2));
        set(extra, "repeatIndex1", 0L);
        set(extra, "repeatIndex2", 0L);
        set(vehicle, "stoppingCooldown", 0L);
    }

    public static double limit(Object vehicle, double normal) {
        Movement movement = MOVEMENTS.get(vehicle);
        double endpoint = movement == null ? normal : movement.endpoint();
        PendingDispatch pending = PENDING.get(vehicle);
        TrainHold hold = HOLDS.get(vehicle);
        if (hold != null) return Math.min(endpoint, hold.endpoint());
        return pending == null ? endpoint : Math.min(endpoint, pending.brakingPoint());
    }

    public static boolean holdStopped(Object vehicle) {
        if (HOLDS.containsKey(vehicle)) return park(vehicle);
        Integer offlinePhase = OFFLINE_PENDING.get(vehicle);
        if (offlinePhase != null && offlinePhase == 2) {
            Movement active = MOVEMENTS.get(vehicle);
            if (active == null || progress(vehicle) >= active.endpoint() - 1e-4) {
                finishOffline(vehicle);
                return true;
            }
        }
        PendingDispatch pending = PENDING.remove(vehicle);
        if (pending != null && !flag(vehicle, "isCurrentlyManual")) {
            try {
                dispatch(get(vehicle, "data"), id(vehicle), pending.platform(), pending.coordinate(), false, pending.section());
            } catch (IllegalArgumentException failure) {
                // Keep the train in place when track topology has changed while braking.
                MOVEMENTS.put(vehicle, new Movement(progress(vehicle), "调度失败，已停车", null, pending.destination()));
                Lccmtr.LOGGER.info("Dispatch for MTR train {} stopped: {}", id(vehicle), failure.getMessage());
            }
        }
        Movement movement = MOVEMENTS.get(vehicle);
        if (movement == null) return false;
        if (movement.mode().equals("调车冻结")) return park(vehicle);
        if (progress(vehicle) < movement.endpoint() - 1e-4 && (movement.driver() == null || isDriver(vehicle, movement.driver()))) return false;
        if (OFFLINE_PENDING.getOrDefault(vehicle, 0) == 1) {
            try {
                Object siding = nearestSiding(vehicle);
                if (siding != null) {
                    OFFLINE_PENDING.put(vehicle, 2);
                    dispatch(get(vehicle, "data"), id(vehicle), id(siding), null);
                    return false;
                }
            } catch (RuntimeException failure) {
                Lccmtr.LOGGER.info("No depot route for MTR train {}, taking it offline at station: {}", id(vehicle), failure.getMessage());
            }
            finishOffline(vehicle);
            return true;
        }
        return park(vehicle);
    }

    private static void finishOffline(Object vehicle) {
        Object extra = get(vehicle, "vehicleExtraData");
        call(extra, "closeDoors");
        DOOR_SIDES.remove(vehicle);
        call(extra, "setPowerLevel", new Class<?>[]{int.class}, 0);
        set(vehicle, "railProgress", number(extra, "getDefaultPosition"));
        set(vehicle, "speed", 0d); set(vehicle, "departureIndex", -1L); set(vehicle, "sidingDepartureTime", -1L);
        MOVEMENTS.remove(vehicle); PENDING.remove(vehicle); HOLDS.remove(vehicle); ROUTE_PATHS.remove(vehicle); OFFLINE_PENDING.remove(vehicle);
    }

    private static Object nearestSiding(Object vehicle) {
        Object head = call(vehicle, "getHeadPosition");
        if (head == null) return null;
        Object mode = get(vehicle, "transportMode");
        double x = component(head, "x"), z = component(head, "z");
        Object best = null; double distance = Double.POSITIVE_INFINITY;
        for (Object platform : (Collection<?>) get(get(vehicle, "data"), "platforms")) {
            if (!Objects.equals(get(platform, "transportMode"), mode) || !flag(platform, "isSiding")) continue;
            Object a = get(platform, "position1"), b = get(platform, "position2");
            double px = (number(a, "getX") + number(b, "getX")) / 2, pz = (number(a, "getZ") + number(b, "getZ")) / 2;
            double d = Math.hypot(px - x, pz - z);
            if (d < distance) { distance = d; best = platform; }
        }
        return best;
    }

    private static boolean park(Object vehicle) {
        Object extra = get(vehicle, "vehicleExtraData");
        call(extra, "closeDoors");
        DOOR_SIDES.remove(vehicle);
        call(extra, "setPowerLevel", new Class<?>[]{int.class}, 0);
        call(extra, "setStoppingPoint", new Class<?>[]{double.class}, progress(vehicle));
        return true;
    }

    static boolean atoActive(Object vehicle) {
        return !MOVEMENTS.containsKey(vehicle) && !PENDING.containsKey(vehicle) && !HOLDS.containsKey(vehicle)
                && (boolean) get(vehicle, "atoOverride");
    }

    /** Simulator thread only. Resolve the driver again; the phone cannot target arbitrary trains. */
    static String cabControl(Object sim, UUID driver, String trainId, String action, int value, String route) {
        Object vehicle = requireDriver(sim, driver);
        if (!Long.toString(id(vehicle)).equals(trainId)) throw new IllegalArgumentException("驾驶列车已变更");
        Movement movement = MOVEMENTS.get(vehicle);
        if (HOLDS.containsKey(vehicle) || PENDING.containsKey(vehicle)
                || movement != null && !driver.equals(movement.driver())) throw new IllegalArgumentException("列车受调度控制");
        if (action.equals("shunt")) return toggleShunt(sim, driver);
        if (action.equals("line")) return drivingMode(sim, driver, false);
        if (movement != null && !movement.mode().equals("手动调车")) throw new IllegalArgumentException("请先恢复调车");
        Object extra = get(vehicle, "vehicleExtraData");
        boolean moving = flag(vehicle, "isMoving");
        boolean open = number(extra, "getDoorMultiplier") > 0;
        switch (action) {
            case "confirm":
                if (!route.contains("|")) throw new IllegalArgumentException("无效进路");
                return chooseVehicle(sim, vehicle, driver, value, route);
            case "reverse": return reverseShunt(sim, driver);
            case "open":
                if (open) throw new IllegalArgumentException("请先关门");
                return openDoorSide(sim, driver, value);
            case "close":
                if (moving || !open || doorSide(vehicle) != 0 && doorSide(vehicle) != value)
                    throw new IllegalArgumentException("车门状态已变化");
                call(extra, "closeDoors");
                DOOR_SIDES.remove(vehicle);
                return "已关门";
            case "ato":
                if (movement != null || !moving || open) throw new IllegalArgumentException("请按线路手动起步后接通 ATO");
                set(vehicle, "atoOverride", true);
                return "ATO 已接通";
            case "release":
                // Don't release braking, take over ATO or undo a different local setting on link loss.
                if (value > 0 && value == number(extra, "getPowerLevel") && !atoActive(vehicle))
                    call(extra, "setPowerLevel", new Class<?>[]{int.class}, 0);
                return "";
            case "notch":
                if (!MtrCommands.validCabNotch(value)) throw new IllegalArgumentException("手柄档位超出范围");
                if (value > 0 && open) throw new IllegalArgumentException("请先关门");
                // Apply the actual notch, preserving manual takeover from ATO.
                set(vehicle, "atoOverride", false);
                call(extra, "setPowerLevel", new Class<?>[]{int.class}, value);
                return "";
            default: throw new IllegalArgumentException("未知驾驶操作");
        }
    }

    static String openDoorSide(Object sim, UUID actor, int side) {
        Object vehicle = requireDriver(sim, actor);
        if (side != 1 && side != 2) throw new IllegalArgumentException("无效的开门方向");
        if (flag(vehicle, "isMoving")) throw new IllegalArgumentException("请停车后开门");
        DOOR_SIDES.put(vehicle, side);
        call(get(vehicle, "vehicleExtraData"), "openDoors");
        return side == 1 ? "已打开行进方向左门" : "已打开行进方向右门";
    }

    static int doorSide(Object vehicle) {
        return DOOR_SIDES.getOrDefault(vehicle, 0);
    }

    static int[] driverTelemetry(Object vehicle) {
        Object extra = get(vehicle, "vehicleExtraData");
        var plan = path(vehicle);
        int index = anchor(plan, progress(vehicle));
        return new int[]{(int)Math.round(number(extra, "getMaxManualSpeed")*3600),
                index < 0 ? 0 : (int)number(plan.get(index), "getSpeedLimitKilometersPerHour"),
                number(extra, "getDoorMultiplier") > 0 ? 100 : 0,
                doorSide(vehicle)};
    }

    private static void applyActiveRoute(Object vehicle, Movement movement) {
        ActiveRoute active = ACTIVE_ROUTES.get(vehicle);
        if (active == null || active.steps().isEmpty() || movement.driver() == null) return;
        try {
            Object sim = get(vehicle, "data");
            Junction current = junction(sim, vehicle);
            RouteStep next = active.steps().get(0);
            if (!routeJunctionKey(current.incoming()).equals(next.junction())) return;
            RailSearch.Edge selected = current.options().stream().filter(edge -> coordinates(edge.to()).equals(next.destination())).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("预选进路与现场轨道不一致，已停止自动接续"));
            chooseVehicle(sim, vehicle, movement.driver(), current.options().indexOf(selected) + 1,
                    current.key() + "|" + next.destination());
            List<RouteStep> rest = active.steps().subList(1, active.steps().size());
            if (rest.isEmpty()) ACTIVE_ROUTES.remove(vehicle);
            else ACTIVE_ROUTES.put(vehicle, new ActiveRoute(List.copyOf(rest), active.destination()));
        } catch (IllegalArgumentException error) {
            ACTIVE_ROUTES.remove(vehicle);
            Lccmtr.LOGGER.warn("手动调车预选进路已取消：{}", error.getMessage());
        }
    }

    private static void continueShunt(Object vehicle, Movement movement, long millis) {
        double head = progress(vehicle);
        double remaining = movement.endpoint() - head;
        if (remaining > Math.max(1000, Math.min(SHUNT_LOOKAHEAD, speed(vehicle) * 180000))) return;
        long retry = SHUNT_RETRY.getOrDefault(vehicle, 0L) - millis;
        if (retry > 0) {
            SHUNT_RETRY.put(vehicle, retry);
            return;
        }
        // Retry at a real dead end too: tracks may have been connected since the last tick.
        SHUNT_RETRY.put(vehicle, 1000L);
        Object sim = get(vehicle, "data");
        List<?> old = path(vehicle);
        if (old.isEmpty()) return;
        Object last = old.get(old.size() - 1);
        if (call(last, "getRail") == null) return;
        RailSearch.Edge incoming = pathEdge(sim, last);
        if (connected(sim, incoming.from()).get(incoming.to()) != incoming.rail()) return;
        List<RailSearch.Edge> extension = new ArrayList<>();
        extendMainLine(sim, vehicle, incoming, extension, SHUNT_LOOKAHEAD);
        if (extension.isEmpty()) return;

        // Keep one segment behind the tail for MTR occupancy, and preserve absolute distances.
        Object extra = get(vehicle, "vehicleExtraData");
        int first = Math.max(0, anchor(old, head - number(extra, "getTotalVehicleLength")) - 1);
        List<Object> plan = new ArrayList<>(old.subList(first, old.size()));
        double end = number(last, "getEndDistance");
        int stopIndex = (int) number(last, "getStopIndex");
        for (RailSearch.Edge edge : extension) {
            plan.add(makeSegment(edge, end, end + edge.length(), 0, 0, stopIndex));
            end += edge.length();
        }
        setPath(vehicle, plan);
        set(vehicle, "nextStoppingIndexAto", (long) plan.size() - 1);
        set(vehicle, "nextStoppingIndexManual", (long) plan.size() - 1);
        MOVEMENTS.put(vehicle, new Movement(end - END_MARGIN, movement.mode(), movement.driver(),
                coordinates(extension.get(extension.size() - 1).to())));
        call(extra, "setStoppingPoint", new Class<?>[]{double.class}, end - END_MARGIN);
        SHUNT_RETRY.remove(vehicle);
    }

    public static void tickShunt(Object vehicle, long millis) {
        Movement movement = MOVEMENTS.get(vehicle);
        if (movement == null || (Boolean) get(vehicle, "isClientside")) return;
        if (movement.mode().equals("手动调车") && !HOLDS.containsKey(vehicle) && !PENDING.containsKey(vehicle)) {
            applyActiveRoute(vehicle, movement);
            movement = MOVEMENTS.get(vehicle);
            continueShunt(vehicle, movement, millis);
            movement = MOVEMENTS.get(vehicle);
        }
        if (movement.driver() == null) return;
        Lease lease = LEASES.computeIfAbsent(vehicle, ignored -> new Lease());
        boolean[] occupied = {false};
        Object extra = get(vehicle, "vehicleExtraData");
        call(extra, "iterateRidingEntities", new Class<?>[]{Consumer.class}, (Consumer<Object>) rider -> occupied[0] = true);
        if (!lease.released) {
            lease.missing = isDriver(vehicle, movement.driver()) ? 0 : lease.missing + millis;
            lease.released = lease.missing >= 10_000;
        }
        if (movement.mode().equals("调车冻结")) {
            lease.frozen = occupied[0] ? 0 : lease.frozen + millis;
            lease.expired = lease.frozen >= 120_000;
        } else {
            lease.empty = occupied[0] ? 0 : lease.empty + millis;
            if (lease.empty >= 60_000 && speed(vehicle) == 0) {
                MOVEMENTS.put(vehicle, new Movement(movement.endpoint(), "调车冻结", movement.driver(), movement.destination()));
                park(vehicle);
            }
        }
    }

    public static void reclaimShunts(Object siding) {
        ((Collection<?>) get(siding, "vehicles")).removeIf(vehicle -> {
            Lease lease = LEASES.get(vehicle);
            if (lease == null || !lease.expired) return false;
            LEASES.remove(vehicle);
            MOVEMENTS.remove(vehicle);
            return true;
        });
    }

    public static void beforeMoving(Object vehicle) {
        Movement movement = MOVEMENTS.get(vehicle);
        if (movement == null && PENDING.containsKey(vehicle) && flag(vehicle, "isCurrentlyManual")) PENDING.remove(vehicle);
        if (movement != null && movement.driver() != null && !isDriver(vehicle, movement.driver())) {
            call(get(vehicle, "vehicleExtraData"), "setPowerLevel", new Class<?>[]{int.class}, -8);
        }
    }

    public static Boolean manualOverride(Object vehicle) {
        Movement movement = MOVEMENTS.get(vehicle);
        return movement == null ? null : movement.driver() != null;
    }

    public static void saveMovement(Object vehicle, Object writer) {
        if ((Boolean) get(vehicle, "isClientside")) return;
        Movement movement = MOVEMENTS.get(vehicle);
        PendingDispatch pending = PENDING.get(vehicle);
        TrainHold hold = HOLDS.get(vehicle);
        if (movement == null && pending == null && hold == null) return;
        List<SavedSegment> plan = new ArrayList<>();
        if (movement != null) for (Object segment : path(vehicle)) {
            boolean reverse = (Boolean) get(segment, "reversePositions");
            String from = coordinates(call(segment, reverse ? "getOrderedPosition2" : "getOrderedPosition1"));
            String to = coordinates(call(segment, reverse ? "getOrderedPosition1" : "getOrderedPosition2"));
            plan.add(new SavedSegment(from, to, number(segment, "getStartDistance"), number(segment, "getEndDistance"),
                    ((Number) call(segment, "getSavedRailBaseId")).longValue(), ((Number) call(segment, "getDwellTime")).longValue(),
                    ((Number) call(segment, "getStopIndex")).intValue()));
        }
        call(writer, "writeString", new Class<?>[]{String.class, String.class}, SAVE_KEY, SAVE_JSON.toJson(new SavedMovement(plan, movement, pending, hold)));
    }

    public static void restoreMovement(Object vehicle, Object reader) {
        if ((Boolean) get(vehicle, "isClientside")) return;
        String data = (String) call(reader, "getString", new Class<?>[]{String.class, String.class}, SAVE_KEY, "");
        if (data.isEmpty()) data = (String) call(reader, "getString", new Class<?>[]{String.class, String.class}, "lccucTemporaryMovement", "");
        if (data.isEmpty()) return;
        try {
            SavedMovement state = SAVE_JSON.fromJson(data, SavedMovement.class);
            if (state.movement() != null) {
                rememberRoute(vehicle);
                List<Object> plan = new ArrayList<>();
                Object sim = get(vehicle, "data");
                for (SavedSegment segment : state.path()) {
                    Object from = parsePosition(segment.from());
                    Object to = parsePosition(segment.to());
                    Object rail = connected(sim, from).get(to);
                    if (rail == null) throw new IllegalArgumentException("原轨道已修改");
                    RailSearch.Edge edge = state.movement().driver() != null ? shuntEdge(sim, rail, from, to, true) : edge(sim, rail, from, to);
                    if (Math.abs(edge.length() - (segment.end() - segment.start())) > 0.01) throw new IllegalArgumentException("原轨道长度已修改");
                    plan.add(makeSegment(edge, segment.start(), segment.end(), segment.savedRail(), segment.dwell(), segment.stopIndex()));
                }
                if (plan.isEmpty() || progress(vehicle) > number(plan.get(plan.size() - 1), "getEndDistance") || anchor(plan, progress(vehicle)) < 0) throw new IllegalArgumentException("车辆不在原路径内");
                setPath(vehicle, plan);
                MOVEMENTS.put(vehicle, state.movement());
            }
            if (state.pending() != null) PENDING.put(vehicle, state.pending());
            if (state.hold() != null) HOLDS.put(vehicle, state.hold());
            set(vehicle, "speed", 0d);
            park(vehicle);
        } catch (RuntimeException error) {
            Lccmtr.LOGGER.warn("Cannot restore temporary movement for MTR train {}", id(vehicle), error);
            set(vehicle, "railProgress", number(get(vehicle, "vehicleExtraData"), "getDefaultPosition"));
            set(vehicle, "speed", 0d);
        }
    }

    private static Object parsePosition(String coordinate) {
        String[] xyz = coordinate.split(",");
        return create(type(CORE + "Position"), new Class<?>[]{long.class, long.class, long.class}, Long.parseLong(xyz[0]), Long.parseLong(xyz[1]), Long.parseLong(xyz[2]));
    }

    private static String coordinates(Object position) {
        return call(position, "getX") + "," + call(position, "getY") + "," + call(position, "getZ");
    }

    static Train train(Object vehicle) { return train(vehicle, false); }

    private static Train train(Object vehicle, boolean includeCars) {
        Object vector = call(vehicle, "getHeadPosition");
        Movement movement = MOVEMENTS.get(vehicle);
        Object extra = get(vehicle, "vehicleExtraData");
        double meters = -1;
        for (Object segment : path(vehicle)) {
            if (number(segment, "getDwellTime") > 0 && number(segment, "getEndDistance") > progress(vehicle)) {
                meters = number(segment, "getEndDistance") - progress(vehicle);
                break;
            }
        }
        PendingDispatch pending = PENDING.get(vehicle);
        TrainHold hold = HOLDS.get(vehicle);
        if (hold != null) meters = Math.max(0, hold.endpoint() - progress(vehicle));
        else if (pending != null) meters = Math.max(0, pending.brakingPoint() - progress(vehicle));
        else if (movement != null) meters = Math.max(0, movement.endpoint() - progress(vehicle));
        String state = hold != null ? hold.mode() : pending != null ? "调度制动" : movement == null ? (flag(extra, "getIsCurrentlyManual") ? "手动驾驶" : "时刻表") : movement.mode();
        Long deviationMs = includeCars && movement == null && get(vehicle, "siding") != null
                && number(vehicle, "getDepartureIndex") >= 0 && !(Boolean)get(get(vehicle, "transportMode"), "continuousMovement")
                ? ((Number)get(vehicle, "deviation")).longValue() : null;
        var running = TimetableService.runningDuty(vehicle, includeCars && movement == null);
        if (running.deviationMs() != null) deviationMs = running.deviationMs();
        DashboardInfo info = includeCars ? dashboardInfo(vehicle, extra, running.line()) : null;
        return new Train(Long.toString(id(vehicle)), state, speed(vehicle) * 3600,
                component(vector, "x"), component(vector, "z"), pending != null ? pending.destination() : movement == null ? "" : movement.destination(),
                SplitRun.secondaryDestination(vehicle), (String) call(extra, "getNextStationName"), meters, ((Number) call(extra, "getPowerLevel")).intValue(), MtrOptional.number(extra, "getAcceleration", 0), MtrOptional.number(extra, "getDeceleration", 0), includeCars ? cars(vehicle) : List.of(),
                info, deviationMs, flag(vehicle, "getIsOnRoute"), info == null ? MtrOptional.string(extra, "getThisRouteName", "") : info.route(), MtrOptional.string(extra, "getThisStationName", ""), MtrOptional.string(extra, "getNextStationName", ""), running.number(), running.duty());
    }

    private static List<Car> cars(Object vehicle) {
        List<Car> cars = new ArrayList<>();
        for (Object car : (List<?>) call(vehicle, "getVehicleCarsAndPositions")) {
            List<?> bogies = (List<?>) call(car, "right");
            if (bogies.isEmpty()) continue;
            Object first = call(bogies.get(0), "left");
            Object last = call(bogies.get(bogies.size() - 1), "right");
            if (first != null && last != null) {
                cars.add(new Car(component(first, "x"), component(first, "z"), component(last, "x"), component(last, "z")));
            }
        }
        return cars;
    }

    private static double component(Object vector, String component) { return vector == null ? 0 : ((Number) get(vector, component)).doubleValue(); }

    static Snapshot snapshot(Object sim, boolean tracks) {
        DashboardNetwork network = tracks ? DashboardNetwork.read(sim) : null;
        List<Track> geometry = new ArrayList<>();
        if (tracks) for (Object rail : network.rails()) {
            DashboardNetwork.Curve curve = DashboardNetwork.curve(rail);
            if (curve == null) continue;
            double[][] points = new double[curve.xs().length][2];
            for (int i = 0; i < points.length; i++) {
                points[i][0] = curve.xs()[i];
                points[i][1] = curve.zs()[i];
            }
            geometry.add(new Track(sectionId(rail), points));
        }
        List<Train> vehicles = trains(sim).stream().filter(MtrOperations::trainMode).map(vehicle -> train(vehicle, true)).toList();
        List<Platform> platforms = new ArrayList<>();
        if (tracks) for (Object platform : network.platforms()) {
            Object a = get(platform, "position1");
            Object b = get(platform, "position2");
            platforms.add(new Platform(Long.toString(id(platform)), call(platform, "getStationName") + " / " + call(platform, "getName"),
                    (number(a, "getX") + number(b, "getX")) / 2, (number(a, "getZ") + number(b, "getZ")) / 2));
        }
        List<Route> routes = new ArrayList<>();
        if (tracks) for (DashboardNetwork.TrainRoute route : network.trainRoutes()) {
            routes.add(dashboardRoute(route));
        }
        return new Snapshot(geometry, vehicles, platforms, routes, tracks ? areas(sim, "stations") : List.of(), tracks ? areas(sim, "depots") : List.of());
    }

    private static List<MapArea> areas(Object sim, String group) {
        List<MapArea> list = new ArrayList<>();
        for (Object area : (Collection<?>)get(sim, group)) {
            Object a = get(area,"position1"), b = get(area,"position2");
            if (a == null || b == null) continue;
            list.add(new MapArea(Long.toString(id(area)), (String)call(area,"getName"), ((Number)call(area,"getColor")).intValue(),
                    group.equals("stations") ? ((Number)call(area,"getZone1")).longValue() : 0,
                    ((Collection<?>)get(area,"savedRails")).size(), number(a,"getX"),number(a,"getZ"),number(b,"getX"),number(b,"getZ")));
        }
        return list;
    }

    private static Route route(Object route) {
        return dashboardRoute(DashboardNetwork.trainRoute(route));
    }

    private static Route dashboardRoute(DashboardNetwork.TrainRoute route) {
        List<RouteStop> stops = new ArrayList<>();
        for (var stop : route.stops()) {
            stops.add(new RouteStop(Long.toString(stop.platformId()), stop.destination()));
        }
        return new Route(Long.toString(route.id()), route.name(), stops);
    }

    static Route saveRoute(Object sim, String routeId, String name, List<RouteStop> expected, List<RouteStop> replacement) {
        if (name == null || name.isBlank() || name.length() > 128 || replacement == null || replacement.isEmpty() || replacement.size() > 512) {
            throw new IllegalArgumentException("请输入线路名称和 1–512 个停站");
        }
        Class<?> mode = type(CORE + "TransportMode");
        Object target = routeId == null ? create(type(CORE + "Route"), new Class<?>[]{mode, type(CORE + "Data")}, get(mode, null, "TRAIN"), sim)
                : ((Map<?, ?>) get(sim, "routeIdMap")).get(Long.parseLong(routeId));
        if (target == null || !trainMode(target)) throw new IllegalArgumentException("线路不存在");
        if (routeId != null && !route(target).stops().equals(expected)) throw new IllegalArgumentException("线路站序已变化，请刷新");
        List<Object> next = new ArrayList<>();
        for (RouteStop stop : replacement) {
            if (stop == null || stop.platform() == null || stop.destination() == null || stop.destination().length() > 256) throw new IllegalArgumentException("无效停站");
            long platform = Long.parseLong(stop.platform());
            Object saved = ((Map<?, ?>) get(sim, "platformIdMap")).get(platform);
            if (saved == null || !trainMode(saved)) throw new IllegalArgumentException("铁路站台不存在");
            Object item = create(type(CORE + "RoutePlatformData"), new Class<?>[]{long.class}, platform);
            call(item, "setCustomDestination", new Class<?>[]{String.class}, stop.destination());
            next.add(item);
        }
        @SuppressWarnings("unchecked") Collection<Object> all = (Collection<Object>) get(sim, "routes");
        @SuppressWarnings("unchecked") List<Object> stops = (List<Object>) call(target, "getRoutePlatforms");
        List<Object> old = new ArrayList<>(stops);
        String oldName = (String) call(target, "getName");
        try {
            stops.clear();
            stops.addAll(next);
            call(target, "setName", new Class<?>[]{String.class}, name.strip());
            if (routeId == null) all.add(target);
            call(sim, "sync");
            call(sim, "save");
        } catch (RuntimeException e) {
            if (routeId == null) all.remove(target);
            stops.clear();
            stops.addAll(old);
            call(target, "setName", new Class<?>[]{String.class}, oldName);
            call(sim, "sync");
            throw e;
        }
        return route(target);
    }

    private static String targetName(Object target) {
        try { return String.valueOf(call(target, "getName")); } catch (RuntimeException ignored) { }
        try { return String.valueOf(call(target, "getStationName")); } catch (RuntimeException ignored) { return Long.toString(id(target)); }
    }

    private static boolean railOccupied(Object rail) {
        final boolean[] occupied = {false};
        for (String method : List.of("iterateCurrentlyBlockedSignalColors", "iteratePreBlockedSignalColors")) {
            try {
                java.lang.reflect.Method iterator = java.util.Arrays.stream(rail.getClass().getMethods())
                        .filter(candidate -> candidate.getName().equals(method) && candidate.getParameterCount() == 1).findFirst().orElse(null);
                if (iterator == null) continue;
                Class<?> consumerType = iterator.getParameterTypes()[0];
                Object consumer = java.lang.reflect.Proxy.newProxyInstance(consumerType.getClassLoader(), new Class<?>[]{consumerType},
                        (proxy, invoked, args) -> { occupied[0] = true; return null; });
                iterator.invoke(rail, consumer);
                if (occupied[0]) return true;
            } catch (ReflectiveOperationException | RuntimeException ignored) { }
        }
        return false;
    }

    private static boolean platformOccupied(Object platform) {
        try {
            for (Object rail : (Collection<?>) get(platform, "savedRails")) if (railOccupied(rail)) return true;
        } catch (RuntimeException ignored) { }
        return false;
    }

    static Object stopRule(Object sim, String route, String platform, boolean save, MtrTuning.Stop stop) {
        if (route == null || platform == null) throw new IllegalArgumentException("请选择线路与站台");
        Object target = ((Map<?, ?>) get(sim, "routeIdMap")).get(Long.parseLong(route));
        if (target == null || route(target).stops().stream().noneMatch(item -> item.platform().equals(platform))) {
            throw new IllegalArgumentException("该站台不在线路内");
        }
        return MtrTuning.stopRule(get(sim, "dimension") + "/" + route + "/" + platform, save, stop);
    }

    static Route reorder(Object sim, long routeId, List<RouteStop> expected, List<Integer> order) {
        Object target = ((Map<?, ?>) get(sim, "routeIdMap")).get(routeId);
        if (target == null || !trainMode(target)) throw new IllegalArgumentException("线路不存在");
        if (!route(target).stops().equals(expected)) throw new IllegalArgumentException("线路已被修改，请刷新后重试");
        @SuppressWarnings("unchecked") List<Object> stops = (List<Object>) call(target, "getRoutePlatforms");
        if (order == null || order.size() != stops.size() || new java.util.HashSet<>(order).size() != stops.size()) {
            throw new IllegalArgumentException("站序无效");
        }
        List<Object> reordered = new ArrayList<>(order.size());
        for (Integer index : order) {
            if (index == null || index < 0 || index >= stops.size()) throw new IllegalArgumentException("站序无效");
            reordered.add(stops.get(index));
        }
        List<Object> original = new ArrayList<>(stops);
        try {
            stops.clear();
            stops.addAll(reordered);
            call(sim, "sync");
            call(sim, "save");
        } catch (RuntimeException failure) {
            stops.clear();
            stops.addAll(original);
            call(sim, "sync");
            throw failure;
        }
        return route(target);
    }
}
