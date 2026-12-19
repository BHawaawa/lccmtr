package cn.lccmtr.mtr;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import org.mtr.core.data.Vehicle;
import org.mtr.core.data.Depot;
import cn.lccmtr.mtr.DepotPlan.Group;
import org.mtr.core.simulation.Simulator;
import org.mtr.core.operation.ArrivalResponse;
import org.mtr.libraries.it.unimi.dsi.fastutil.longs.LongSet;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Server-owned timetable and vehicle-run state.  The web site is only a client of
 * this service: drafts, revisions, task ownership and the clock all live here.
 */
public final class TimetableService {
    public enum Mode { ORDINARY, TIMETABLED }
    public enum SidingUse { OPERATIONAL, RESERVE, MANUAL, DISABLED }
    public enum TaskState { SCHEDULED, WAITING_VEHICLE, CLAIMED, OUTBOUND, WAITING_DEPARTURE, RUNNING, RETURNING, STABLING, COMPLETED, BLOCKED, SKIPPED }

    public static final class Siding {
        public String id = "";
        public String number = "";
        public SidingUse use = SidingUse.OPERATIONAL;
        public String vehicleKey = "";
        public String occupiedTaskId = "";
        public long availableAt;
        public boolean manualLock;
        public Siding() { }
        public Siding(String id, SidingUse use, String vehicleKey) { this.id = id; this.use = use; this.vehicleKey = vehicleKey; }
    }

    public static final class Slot {
        public String slotId = "";
        public String outboundTrainNumber = "";
        public String returnTrainNumber = "";
        public String sidingId = "";
        public String outboundRouteId = "";
        public String returnRouteId = "";
        public String departureTime = "";
        public boolean enabled = true;

        @Deprecated public String trainNumber;
        @Deprecated public String routeId;
        @Deprecated public Long departureAt;
        @Deprecated public long releaseAt;
        @Deprecated public long expectedReturnAt;
        @Deprecated public long readyAt;

        public Slot() { }
        public Slot(String slotId, String outboundTrainNumber, String returnTrainNumber, String sidingId,
                    String outboundRouteId, String returnRouteId, String departureTime) {
            this.slotId = slotId; this.outboundTrainNumber = outboundTrainNumber; this.returnTrainNumber = returnTrainNumber;
            this.sidingId = sidingId; this.outboundRouteId = outboundRouteId; this.returnRouteId = returnRouteId;
            this.departureTime = departureTime;
        }
    }

    public static final class Task {
        public String taskId = "";
        public Group group;
        public int index;
        public String currentNumber = "", day = "";
        public List<Double> ends = List.of();
        public String slotId = "";
        public String outboundTrainNumber = "";
        public String returnTrainNumber = "";
        public String sidingId = "";
        public String vehicleId = "";
        public TaskState state = TaskState.SCHEDULED;
        public long plannedDepartureAt;
        private String departureZone;
        private transient DutySchedule schedule;
        public long actualReleaseAt = -1;
        public long actualDepartureAt = -1;
        public long actualReturnAt = -1;
        public String exception = "";

        @Deprecated public String trainNumber;
        @Deprecated public long plannedReleaseAt;
        @Deprecated public long plannedReturnAt;
        @Deprecated public long plannedReadyAt;

        public Task() { }
    }

    public static final class DepotState {
        public String dimension = "";
        public String depotId = "";
        public Mode currentMode = Mode.ORDINARY;
        public Mode targetMode = Mode.ORDINARY;
        public boolean paused;
        public long revision;
        public String activeRevision = "";
        public String timezone = ZoneId.systemDefault().getId();
        public List<Group> groups = new ArrayList<>();
        public boolean grouped;
        private transient GroupPaths paths, prepared;
        private transient Simulator owner;
        private transient boolean recovering;
        private transient long discoverAt;
        private transient long nextDayAt;
        public List<Siding> sidings = new ArrayList<>();
        public List<Slot> draft = new ArrayList<>();
        public List<Slot> published = new ArrayList<>();
        public List<Task> tasks = new ArrayList<>();
        public List<String> audit = new ArrayList<>();
    }

    public static final class Issue {
        public String code;
        public String row;
        public String object;
        public String message;
        public long earliestAt;
        Issue(String code, String row, String object, String message, long earliestAt) {
            this.code = code; this.row = row; this.object = object; this.message = message; this.earliestAt = earliestAt;
        }
    }

    public static final class Validation {
        public boolean valid;
        public List<Issue> issues = new ArrayList<>();
        public List<Slot> ordered = new ArrayList<>();
        Validation(boolean valid) { this.valid = valid; }
    }

    public static final class GeneratorRequest {
        public String outboundPrefix = "";
        public int outboundStartNumber = -1;
        public String returnPrefix = "";
        public int returnStartNumber = -1;
        public String prefix = "G";
        public int startNumber = 101;
        public int step = 2;
        public String firstDeparture = "06:00";
        public int intervalMinutes = 30;
        public int count;
        public String lastDeparture = "";
        public String outboundRouteId = "";
        public String returnRouteId = "";
        public String routeId = "";
        public String depotId = "";
        public List<String> sidings = new ArrayList<>();
    }

    private static final Pattern TIME = Pattern.compile("(?:[01][0-9]|2[0-3]):[0-5][0-9]");
    private static final Gson JSON = new Gson();
    private static final Path FILE = ConfigPaths.DISPATCH.resolve("timetables.json");
    private static final Map<String, DepotState> STATES = new ConcurrentHashMap<>();
    private static final Set<String> LOADED = new HashSet<>();
    private static final Map<String, Long> LAST_TICKS = new HashMap<>();
    // MTR reserves -1 for idle/manual vehicles and non-negative indices for native departures.
    public static final long PLANNED_DEPARTURE = -2L;
    private static final Object LOCK = new Object();

    private TimetableService() { }

    public static List<Slot> generate(GeneratorRequest request) {
        if (request == null || request.sidings == null || request.sidings.isEmpty()) throw new IllegalArgumentException("至少选择一条运营侧线");
        if (request.step <= 0 || request.intervalMinutes <= 0) {
            throw new IllegalArgumentException("班次生成参数无效");
        }
        String outboundPrefix = request.outboundPrefix == null || request.outboundPrefix.isBlank() ? request.prefix : request.outboundPrefix;
        String returnPrefix = request.returnPrefix == null || request.returnPrefix.isBlank() ? outboundPrefix : request.returnPrefix;
        int outboundStart = request.outboundStartNumber < 0 ? request.startNumber : request.outboundStartNumber;
        int returnStart = request.returnStartNumber < 0 ? outboundStart : request.returnStartNumber;
        String outboundRoute = request.outboundRouteId == null || request.outboundRouteId.isBlank() ? request.routeId : request.outboundRouteId;
        String returnRoute = request.returnRouteId == null || request.returnRouteId.isBlank() ? outboundRoute : request.returnRouteId;
        LocalTime first = parseTime(request.firstDeparture);
        int count = request.count;
        if (count <= 0 && request.lastDeparture != null && !request.lastDeparture.isBlank()) {
            LocalTime last = parseTime(request.lastDeparture);
            int minutes = Math.floorMod(last.toSecondOfDay() - first.toSecondOfDay(), 24 * 3600) / 60;
            count = minutes / request.intervalMinutes + 1;
        }
        if (count <= 0 || count > 4096) throw new IllegalArgumentException("班次数量须为 1–4096");
        List<Slot> result = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            String departure = first.plusMinutes((long) i * request.intervalMinutes).toString();
            String siding = request.sidings.get(i % request.sidings.size());
            String outboundNumber = outboundPrefix + (outboundStart + i * request.step);
            String returnNumber = returnPrefix + (returnStart + i * request.step);
            String slotId = UUID.nameUUIDFromBytes((request.depotId + "|" + outboundNumber + "|" + returnNumber + "|" + i).getBytes(StandardCharsets.UTF_8)).toString();
            result.add(new Slot(slotId, outboundNumber, returnNumber, siding, outboundRoute, returnRoute, departure));
        }
        return result;
    }

    public static Validation validate(List<Slot> slots, List<Siding> sidings, ZoneId zone) {
        Validation result = new Validation(true);
        if (slots == null) slots = List.of();
        normalizeSlots(slots, zone);
        Map<String, Siding> sidingMap = new HashMap<>();
        if (sidings != null) for (Siding siding : sidings) sidingMap.put(siding.id, siding);
        Set<String> numbers = new HashSet<>(), ids = new HashSet<>();
        int index = 0;
        for (Slot slot : slots) {
            String row = Integer.toString(++index);
            if (slot == null || slot.slotId == null || slot.slotId.isBlank()) { result.issues.add(issue("MISSING_SLOT_ID", row, "", "缺少稳定 slotId", 0)); continue; }
            if (!ids.add(slot.slotId)) result.issues.add(issue("DUPLICATE_SLOT_ID", row, slot.slotId, "同一运营日 slotId 重复", 0));
            if (slot.outboundTrainNumber == null || slot.outboundTrainNumber.isBlank()) result.issues.add(issue("MISSING_OUTBOUND_TRAIN_NUMBER", row, slot.slotId, "缺少去程担当车次", 0));
            else if (!numbers.add(slot.outboundTrainNumber)) result.issues.add(issue("DUPLICATE_TRAIN_NUMBER", row, slot.outboundTrainNumber, "同一运营日车次编号重复", 0));
            if (slot.returnTrainNumber == null || slot.returnTrainNumber.isBlank()) result.issues.add(issue("MISSING_RETURN_TRAIN_NUMBER", row, slot.slotId, "缺少回程担当车次", 0));
            else if (!slot.returnTrainNumber.equals(slot.outboundTrainNumber) && !numbers.add(slot.returnTrainNumber)) result.issues.add(issue("DUPLICATE_TRAIN_NUMBER", row, slot.returnTrainNumber, "同一运营日车次编号重复", 0));
            Siding siding = sidingMap.get(slot.sidingId);
            if (siding == null) result.issues.add(issue("SIDING_NOT_FOUND", row, slot.sidingId, "侧线不存在或未纳入车厂", 0));
            else if (siding.use != SidingUse.OPERATIONAL && siding.use != SidingUse.RESERVE) result.issues.add(issue("SIDING_NOT_OPERATIONAL", row, slot.sidingId, "手动或停用侧线不能自动发车", 0));
            if (slot.departureTime.isBlank()) result.issues.add(issue("MISSING_DEPARTURE_TIME", row, slot.slotId, "缺少发车时间", 0));
            else if (!validTime(slot.departureTime)) result.issues.add(issue("INVALID_DEPARTURE_TIME", row, slot.slotId, "发车时间必须为 HH:mm", 0));
        }
        result.ordered = slots.stream().filter(java.util.Objects::nonNull).sorted(Comparator.comparing(s -> s.departureTime)).toList();
        result.valid = result.issues.isEmpty();
        return result;
    }

    private static Issue issue(String code, String row, String object, String message, long earliestAt) { return new Issue(code, row, object, message, earliestAt); }
    private static boolean validTime(String value) {
        return value != null && TIME.matcher(value).matches();
    }
    private static LocalTime parseTime(String value) {
        if (!validTime(value)) throw new IllegalArgumentException("时间必须为 HH:mm");
        return LocalTime.parse(value);
    }

    /** Both the bridge and Fabric receiver enter here on the simulator thread. */
    public static DepotPlan.View handle(Object simulator, String depotId, String payload) {
        Simulator sim = (Simulator)simulator;
        Depot depot = sim.depotIdMap.get(Long.parseLong(depotId));
        if (depot == null || !Long.toString(depot.getId()).equals(depotId)) throw new IllegalArgumentException("车厂不存在");
        JsonObject input = payload == null || payload.isBlank() ? new JsonObject() : JsonParser.parseString(payload).getAsJsonObject();
        String action = input.has("action") ? input.get("action").getAsString() : "snapshot";
        synchronized (LOCK) {
            DepotState s = state(sim.dimension,depotId);
            if (!action.equals("snapshot")) {
                long revision = input.has("expectedRevision") ? input.get("expectedRevision").getAsLong() : -1;
                if (revision != s.revision) throw new RevisionConflict("计划已在其他窗口修改，请重新读取",revision,s.revision);
                long now = sim.getCurrentMillis();
                switch (action) {
                    case "switch" -> {
                        if (!input.has("confirmed") || !input.get("confirmed").getAsBoolean()) throw new IllegalArgumentException(DepotPlan.WARNING);
                        Mode mode = Mode.valueOf(input.get("mode").getAsString());
                        if (mode == s.currentMode) throw new IllegalArgumentException("模式未改变");
                        if (mode == Mode.TIMETABLED && depot.getTransportMode() != org.mtr.core.data.TransportMode.TRAIN)
                            throw new IllegalArgumentException("按车次运行仅支持铁路车厂");
                        reset(sim,depot,s);
                        s.currentMode = s.targetMode = mode;
                    }
                    case "apply", "validate" -> {
                        if (s.currentMode != Mode.TIMETABLED) throw new IllegalArgumentException("请先确认切换到按车次运行");
                        List<Group> groups = JSON.fromJson(input.get("groups"),new TypeToken<List<Group>>(){}.getType());
                        if (groups == null) throw new IllegalArgumentException("缺少交路组");
                        Set<String> ids = new HashSet<>(), numbers = new HashSet<>();
                        for (Group group : groups) {
                            if (group == null || group.id == null || group.id.isBlank() || !ids.add(group.id)) throw new IllegalArgumentException("交路组 ID 无效或重复");
                            group.validate(numbers);
                            for (String id : group.routeIds) {
                                try {
                                    if (SplitService.stops(sim,depot,Long.parseLong(id)).size() < 2) throw new IllegalArgumentException();
                                } catch (IllegalArgumentException e) { throw new IllegalArgumentException(group.time+" 线路失效、站台不足或交通类型不兼容："+id); }
                            }
                        }
                        groups.sort(Comparator.comparing(g -> g.time));
                        String timezone = input.get("timezone").getAsString().strip();
                        if (timezone.isEmpty()) throw new IllegalArgumentException("请填写时区");
                        zone(timezone);
                        String color = input.has("color") ? input.get("color").getAsString() : null;
                        if (color != null && !color.matches("[0-9a-fA-F]{6}")) throw new IllegalArgumentException("车厂颜色应为六位十六进制");
                        if (action.equals("validate")) return view(sim,depot,s);
                        if (!s.grouped) reset(sim,depot,s);
                        if (input.has("name")) depot.setName(input.get("name").getAsString());
                        if (color != null) depot.setColor(Integer.parseInt(color,16));
                        s.groups = groups;
                        s.timezone = timezone;
                        s.paths = null;
                        schedule(s,now,true);
                    }
                    case "refresh" -> {
                        if (!s.grouped || s.currentMode != Mode.TIMETABLED) throw new IllegalArgumentException("请先保存独立交路组");
                        s.paths = null;
                        for (Task task : s.tasks) if (task.state == TaskState.BLOCKED && task.vehicleId.isEmpty()) {
                            task.exception = "";
                            task.state = task.plannedDepartureAt <= now ? TaskState.WAITING_VEHICLE : TaskState.SCHEDULED;
                        }
                    }
                    case "clear" -> {
                        if (!input.has("confirmed") || !input.get("confirmed").getAsBoolean()) throw new IllegalArgumentException("请确认清除车辆");
                        for (var track : depot.savedRails) track.clearVehicles();
                        for (Task task : s.tasks) if (keepsRunningTask(task)) block(task,"车辆已手动清除");
                        releaseInactiveClaims(s);
                    }
                    default -> throw new IllegalArgumentException("请刷新页面使用新版车厂计划");
                }
                s.revision++;
                s.activeRevision = Long.toString(s.revision);
                persist();
                sim.save();
            }
            return view(sim,depot,s);
        }
    }

    private static DepotPlan.View view(Simulator sim, Depot depot, DepotState s) {
        var choices = sim.routes.stream().filter(r -> r.isTransportMode(depot)).map(r -> new DepotPlan.Choice(Long.toString(r.getId()),r.getName()))
                .sorted(Comparator.comparing(DepotPlan.Choice::name)).toList();
        var groups = new ArrayList<>(s.groups);
        if (!s.grouped) for (Slot old : s.published.isEmpty() ? s.draft : s.published) {
            Group g = new Group();
            g.id = old.slotId; g.enabled = old.enabled; g.time = old.departureTime+":00";
            g.numbers.add(old.outboundTrainNumber); g.numbers.add(old.returnTrainNumber);
            g.routeIds.add(old.outboundRouteId); g.routeIds.add(old.returnRouteId);
            groups.add(g);
        }
        groups.sort(Comparator.comparing(g -> g.time));
        var tasks = s.tasks.stream().map(t -> new DepotPlan.Status(t.slotId,t.state.name(),t.currentNumber,t.index,t.exception,t.vehicleId,t.day)).toList();
        return new DepotPlan.View(s.currentMode.name(),s.revision,s.timezone,depot.getName(),String.format("%06X",depot.getColor() & 0xffffff),!s.grouped && !groups.isEmpty(),groups,choices,tasks);
    }

    public static void clearNative(Depot depot) {
        depot.getRealTimeDepartures().clear();
        for (int hour=0;hour<24;hour++) depot.setFrequency(hour,0);
        depot.setRepeatInfinitely(false);
        depot.getRouteIds().clear();
        depot.getPath().clear();
        SplitService.state(depot).lccmtr$config("");
    }
    public static boolean ownsNative(Object object) {
        if (!(object instanceof Depot depot) || !(MtrAccess.get(depot,"data") instanceof Simulator sim) || sim.depotIdMap.get(depot.getId()) != depot) return false;
        synchronized (LOCK) {
            load();
            var s = STATES.get(sim.dimension+"|"+depot.getId());
            return s != null && s.grouped && s.currentMode == Mode.TIMETABLED;
        }
    }
    private static void reset(Simulator sim, Depot depot, DepotState s) {
        for (var home : depot.savedRails) {
            org.mtr.core.data.Siding frozen = null;
            for (Vehicle v : SplitRun.vehicles(home)) if (v.getIsOnRoute() && v.dutyPath == null) {
                if (v.repeatsDuty()) MtrOperations.forceHome(v);
                else {
                    if (frozen == null) frozen = GroupPaths.freeze(sim,home);
                    v.protectDuty(frozen);
                }
            }
            SplitRun.preserve(home,frozen);
            home.resetSchedule();
        }
        clearNative(depot);
        depot.writeRouteCache(sim.routeIdMap);
        s.paused = false;
        s.draft.clear(); s.published.clear(); s.groups.clear();
        s.tasks.removeIf(t -> !keepsRunningTask(t));
        releaseInactiveClaims(s);
        s.grouped = true;
        s.paths = s.prepared = null;
        s.owner = null;
        s.nextDayAt = 0;
    }

    private static void schedule(DepotState s, long now, boolean edit) {
        ZoneId zone = zone(s.timezone);
        LocalDate date = Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
        long start = date.atStartOfDay(zone).toInstant().toEpochMilli();
        s.nextDayAt = date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli();
        Map<String,Task> today = new HashMap<>();
        List<Task> next = new ArrayList<>();
        for (Task t : s.tasks) {
            if (keepsRunningTask(t)) next.add(t);
            if (t.plannedDepartureAt >= start && t.plannedDepartureAt < s.nextDayAt) today.put(t.slotId,t);
            else if (t.state == TaskState.WAITING_VEHICLE) t.state = TaskState.SKIPPED;
        }
        for (Group g : s.groups) if (g.enabled) {
            Task old = today.get(g.id);
            long due = date.atTime(LocalTime.parse(g.time)).atZone(zone).toInstant().toEpochMilli();
            if (old != null) {
                if (keepsRunningTask(old)) continue;
                if (!old.vehicleId.isEmpty() || (!edit && old.plannedDepartureAt == due)) {
                    next.add(old);
                    continue;
                }
            }
            Task task = new Task();
            task.day = date.toString();
            task.taskId = s.dimension+"|"+s.depotId+"|"+task.day+"|"+g.id;
            task.slotId = g.id;
            task.group = g;
            task.plannedDepartureAt = due;
            if (old != null && old.plannedDepartureAt == due && old.state == TaskState.WAITING_VEHICLE)
                task.state = TaskState.WAITING_VEHICLE;
            else if (due < now - Math.floorMod(now,1000) && (edit || s.recovering)) task.state = TaskState.SKIPPED;
            next.add(task);
        }
        next.sort(Comparator.comparingLong(t -> t.plannedDepartureAt));
        s.tasks = next;
    }

    private static boolean tickGroups(Simulator sim, DepotState s, long now) {
        Depot depot = sim.depotIdMap.get(Long.parseLong(s.depotId));
        if (depot == null) return false;
        boolean changed = false;
        if (s.paths == null || s.owner != sim || now >= s.discoverAt) {
            if (s.owner != sim) { s.paths = null; s.owner = sim; }
            var found = MtrOperations.timetableSidings(sim,s.depotId);
            if (found != null) found.sort(Comparator.comparingLong((Siding track) -> {
                try { return Long.parseLong(track.number); } catch (NumberFormatException e) { return Long.MAX_VALUE; }
            }).thenComparing(track -> track.number).thenComparing(track -> track.id));
            refreshSidings(s.dimension,s.depotId,found);
            s.discoverAt = now+5000;
        }
        if (now >= s.nextDayAt) { schedule(s,now,false); changed = true; }
        if (s.recovering) {
            for (Task t : s.tasks) if (t.state == TaskState.SCHEDULED && t.plannedDepartureAt < now - Math.floorMod(now,1000)) t.state = TaskState.SKIPPED;
            s.recovering = false;
            changed = true;
        }
        if (s.paths == null) s.paths = new GroupPaths(sim);
        if (s.prepared != s.paths) {
            for (Group g : s.groups) if (g.enabled) for (var home : depot.savedRails) if (!home.getIsManual()) s.paths.job(home,g.routeIds);
            s.prepared = s.paths;
        }
        s.paths.advance();
        for (Task t : s.tasks) if (keepsRunningTask(t)) changed |= trackRun(sim,s,t,now);
        for (Task t : s.tasks) if (t.state == TaskState.SCHEDULED || t.state == TaskState.WAITING_VEHICLE) {
            boolean pending = false, valid = false;
            String error = null;
            for (Siding siding : s.sidings) {
                var home = sim.sidingIdMap.get(Long.parseLong(siding.id));
                if (home == null || home.area != depot || home.getIsManual() || siding.manualLock || siding.use == SidingUse.DISABLED || siding.use == SidingUse.MANUAL || home.getVehicleCars().isEmpty()) continue;
                var job = s.paths.job(home,t.group.routeIds);
                if (job.error != null) { error = job.error; continue; }
                if (job.ends == null) { pending = true; continue; }
                valid = true;
                if (now < t.plannedDepartureAt) break;
                if (!siding.occupiedTaskId.isBlank() || siding.availableAt > now) continue;
                var vehicles = SplitRun.vehicles(home);
                if (vehicles.size() != 1) continue;
                Vehicle v = vehicles.iterator().next();
                if (v.getIsOnRoute() || v.isMoving()) continue;
                if (!job.stillValid()) { error = job.error; valid = false; continue; }
                t.sidingId = siding.id;
                t.vehicleId = Long.toString(v.getId());
                t.ends = job.ends;
                t.departureZone = s.timezone;
                t.currentNumber = t.group.numbers.get(0);
                siding.vehicleKey = t.vehicleId;
                siding.occupiedTaskId = t.taskId;
                t.state = TaskState.CLAIMED;
                t.exception = "";
                persist();
                try {
                    v.bindDuty(job.track);
                    MtrOperations.startPlannedTrain(sim,v);
                    t.actualDepartureAt = t.actualReleaseAt = now;
                    t.state = TaskState.RUNNING;
                } catch (RuntimeException e) {
                    block(t,e.getMessage());
                    siding.occupiedTaskId = "";
                }
                changed = true;
                break;
            }
            if (t.state == TaskState.CLAIMED || !t.vehicleId.isEmpty()) continue;
            if (!pending && !valid && error != null) { block(t,error); changed = true; }
            else if (now >= t.plannedDepartureAt) changed |= waitForVehicle(t,pending ? "正在生成路径" : "等待可用自动侧线");
        }
        return changed;
    }

    /** Join actual, claimed trains to the request. Never advertise queued or unassigned plans. */
    public static void addArrivals(Simulator sim, LongSet platforms, long count, ObjectArrayList<ArrivalResponse> arrivals) {
        if (count <= 0 || platforms.isEmpty()) return;
        synchronized (LOCK) {
            for (DepotState state : STATES.values()) {
                if (!sim.dimension.equals(state.dimension)) continue;
                for (Task task : state.tasks) {
                    // A terminating train may already be RETURNING while still at its last platform.
                    if (!keepsRunningTask(task) || task.vehicleId.isEmpty()) continue;
                    var home = liveSiding(sim, state, task);
                    if (home != null) home.addDutyArrivals(sim, platforms, count, arrivals, task);
                }
            }
        }
    }

    static String numberFor(Object vehicle) {
        return runningDuty(vehicle, false).number();
    }

    static DutySchedule.Running runningDuty(Object vehicle, boolean dashboard) {
        if (!(vehicle instanceof Vehicle v) || !v.getIsOnRoute() || v.getDepartureIndex() != PLANNED_DEPARTURE
                || !(MtrAccess.get(v, "data") instanceof Simulator sim)
                || !(MtrAccess.get(v, "siding") instanceof org.mtr.core.data.Siding home) || home.area == null)
            return DutySchedule.NONE;
        synchronized (LOCK) {
            DepotState state = STATES.get(sim.dimension + "|" + home.area.getId());
            if (state == null) return DutySchedule.NONE;
            String id = Long.toString(v.getId()), sidingId = Long.toString(home.getId());
            for (Task task : state.tasks) {
                if (!id.equals(task.vehicleId) || !sidingId.equals(task.sidingId) || !keepsRunningTask(task)) continue;
                if (!dashboard && task.group != null) return new DutySchedule.Running(task.currentNumber, null, null);
                if (task.schedule == null) {
                    var path = v.dutyPath == null ? home : v.dutyPath;
                    task.schedule = DutySchedule.create(sim, path, task, zone(task.departureZone == null ? state.timezone : task.departureZone));
                }
                if (task.schedule == null) return new DutySchedule.Running(task.currentNumber, null, null);
                return task.schedule.running(v, task, sim.getCurrentMillis(), dashboard);
            }
            return DutySchedule.NONE;
        }
    }

    public static DepotState snapshot(String dimension, String depotId) {
        synchronized (LOCK) {
            DepotState state = state(dimension, depotId);
            return JSON.fromJson(JSON.toJson(state), DepotState.class);
        }
    }

    public static DepotState saveDraft(String dimension, String depotId, List<Siding> sidings, List<Slot> draft, long expectedRevision) {
        synchronized (LOCK) {
            DepotState state = state(dimension, depotId);
            if (expectedRevision >= 0 && state.revision != expectedRevision) throw new RevisionConflict("计划已被其他窗口修改，请刷新后重试", expectedRevision, state.revision);
            List<Siding> configuredSidings = mergeSidingConfiguration(state, sidings);
            Validation check = validate(draft, configuredSidings, zone(state.timezone));
            if (!check.valid) throw new PlanException("计划校验失败", check.issues);
            state.sidings = configuredSidings; state.draft = copy(draft, Slot.class); state.revision++;
            state.audit.add("保存草稿 revision=" + state.revision);
            persist();
            return snapshot(dimension, depotId);
        }
    }

    public static DepotState publish(String dimension, String depotId, long expectedRevision, boolean enable) {
        synchronized (LOCK) {
            DepotState state = state(dimension, depotId);
            if (state.revision != expectedRevision) throw new RevisionConflict("计划版本已变化，请刷新后重试", expectedRevision, state.revision);
            long now = System.currentTimeMillis();
            Validation check = validate(state.draft, state.sidings, zone(state.timezone));
            if (!check.valid) throw new PlanException("发布前校验失败", check.issues);
            List<Slot> candidate = copy(state.draft, Slot.class);
            if (enable && !hasEnabledSlot(candidate)) {
                throw new IllegalArgumentException("没有已发布且启用的班次，不能启用车次运行");
            }
            state.published = candidate;
            state.activeRevision = Long.toString(state.revision);
            rebuildFutureTasks(state, now);
            if (enable) {
                state.targetMode = Mode.TIMETABLED;
                state.currentMode = Mode.TIMETABLED;
            }
            state.audit.add("发布 revision=" + state.revision + (enable ? " 并启用车次运行" : ""));
            persist();
            return snapshot(dimension, depotId);
        }
    }

    public static DepotState setMode(String dimension, String depotId, Mode mode) {
        synchronized (LOCK) {
            DepotState state = state(dimension, depotId);
            long now = System.currentTimeMillis();
            if (mode == Mode.TIMETABLED && !hasEnabledSlot(state.published)) throw new IllegalArgumentException("没有已发布且启用的班次，不能启用车次运行");
            state.targetMode = mode;
            if (mode == Mode.ORDINARY) {
                state.currentMode = Mode.ORDINARY;
                state.paused = false;
            } else {
                rebuildFutureTasks(state, now);
                state.currentMode = Mode.TIMETABLED;
            }
            state.audit.add("切换运营模式 " + mode);
            persist();
            return snapshot(dimension, depotId);
        }
    }

    public static DepotState setPaused(String dimension, String depotId, boolean paused) {
        synchronized (LOCK) {
            DepotState state = state(dimension, depotId);
            if (!paused) skipOverdueTasks(state, System.currentTimeMillis());
            state.paused = paused;
            state.audit.add(paused ? "暂停新发车" : "恢复新发车");
            persist();
            return snapshot(dimension, depotId);
        }
    }

    public static DepotState setTimezone(String dimension, String depotId, String timezone) {
        ZoneId zone = zone(timezone);
        synchronized (LOCK) {
            DepotState state = state(dimension, depotId);
            state.timezone = zone.getId();
            rebuildFutureTasks(state, System.currentTimeMillis());
            state.audit.add("设置车厂时区 " + state.timezone);
            persist();
            return snapshot(dimension, depotId);
        }
    }

    public static void refreshSidings(String dimension, String depotId, List<Siding> discovered) {
        // null means discovery failed; an empty list is a successful discovery of an empty depot.
        if (discovered == null) return;
        synchronized (LOCK) {
            DepotState state = state(dimension, depotId);
            String before = JSON.toJson(state.sidings);
            Map<String, Siding> old = new HashMap<>();
            for (Siding siding : state.sidings) old.put(siding.id, siding);
            List<Siding> merged = new ArrayList<>();
            for (Siding fresh : discovered) {
                if (fresh == null || fresh.id == null || fresh.id.isBlank()) continue;
                Siding prior = old.get(fresh.id);
                if (prior == null) prior = fresh;
                else {
                    prior.number = fresh.number;
                    if (state.grouped && prior.use != SidingUse.DISABLED && prior.use != SidingUse.RESERVE) prior.use = fresh.use;
                    prior.vehicleKey = prior.vehicleKey == null ? "" : prior.vehicleKey;
                    if (prior.use == null) prior.use = fresh.use == null ? SidingUse.OPERATIONAL : fresh.use;
                }
                merged.add(prior);
            }
            if (!before.equals(JSON.toJson(merged))) {
                state.sidings = merged;
                persist();
            }
        }
    }

    /** Called on the owning simulator thread after MTR has caught up; no web request is involved. */
    public static void tick(Simulator simulator) {
        tick(simulator, simulator.getCurrentMillis());
    }

    static void tick(Simulator simulator, long now) {
        String dimension = simulator.dimension;
        synchronized (LOCK) {
            load();
            long previous = LAST_TICKS.getOrDefault(dimension, Long.MIN_VALUE);
            if (now < previous) return; // clock rollback must not replay tasks
            LAST_TICKS.put(dimension, now);
            for (DepotState state : STATES.values()) {
                if (!dimension.equals(state.dimension)) continue;
                boolean enabled = state.currentMode == Mode.TIMETABLED;
                if (enabled && state.grouped) {
                    if (tickGroups(simulator,state,now)) { releaseInactiveClaims(state); persist(); }
                    continue;
                }
                boolean changed = enabled && refreshDailyTasks(state, now);
                for (Task task : state.tasks) {
                    if (keepsRunningTask(task)) {
                        changed |= trackRun(simulator, state, task, now);
                    } else if (enabled && !state.paused && task.plannedDepartureAt <= now
                            && (task.state == TaskState.SCHEDULED || task.state == TaskState.WAITING_VEHICLE)) {
                        changed |= dispatch(simulator, state, task, now);
                    }
                }
                if (changed) {
                    releaseInactiveClaims(state);
                    persist();
                }
            }
        }
    }

    private static org.mtr.core.data.Siding liveSiding(Simulator simulator, DepotState state, Task task) {
        org.mtr.core.data.Siding live;
        try { live = simulator.sidingIdMap.get(Long.parseLong(task.sidingId)); }
        catch (NumberFormatException ignored) { return null; }
        return live != null && live.area != null && state.depotId.equals(Long.toString(live.area.getId())) ? live : null;
    }

    private static boolean dispatch(Simulator simulator, DepotState state, Task task, long now) {
        Siding siding = siding(state, task.sidingId);
        var live = liveSiding(simulator, state, task);
        if (siding == null || live == null || live.getIsManual() || siding.manualLock || siding.use == SidingUse.MANUAL || siding.use == SidingUse.DISABLED) {
            block(task, "侧线不可自动出库");
            return true;
        }
        if (!siding.occupiedTaskId.isBlank() || siding.availableAt > now) return waitForVehicle(task, "等待上一班完整交路结束");
        Vehicle ready = null;
        for (Vehicle vehicle : SplitRun.vehicles(live)) {
            if (vehicle.getIsOnRoute() || vehicle.isMoving()) return waitForVehicle(task, "等待指定车底回库");
            ready = vehicle;
        }
        if (ready == null) return waitForVehicle(task, "等待固定车底");
        String vehicleId = Long.toString(ready.getId());
        // MTR replaces idle vehicles when regenerating paths. Only rebind an unclaimed
        // siding if the previous vehicle really disappeared, never while it is elsewhere.
        if (!siding.vehicleKey.isBlank() && !vehicleId.equals(siding.vehicleKey)) {
            for (var other : simulator.sidings) for (Vehicle vehicle : SplitRun.vehicles(other)) {
                if (siding.vehicleKey.equals(Long.toString(vehicle.getId()))) return waitForVehicle(task, "等待指定车底回库");
            }
        }
        siding.vehicleKey = vehicleId;
        siding.occupiedTaskId = task.taskId;
        task.vehicleId = vehicleId;
        task.departureZone = state.timezone;
        task.state = TaskState.CLAIMED;
        task.exception = "";
        try {
            // Save the claim before launching so a failed save never starts a run.
            persist();
            MtrOperations.startPlannedTrain(simulator, ready);
            task.actualReleaseAt = now;
            task.actualDepartureAt = now;
            task.state = TaskState.RUNNING;
        } catch (RuntimeException error) {
            block(task, error.getMessage());
            siding.occupiedTaskId = "";
        }
        return true;
    }

    private static boolean trackRun(Simulator simulator, DepotState state, Task task, long now) {
        Siding siding = siding(state, task.sidingId);
        var live = liveSiding(simulator, state, task);
        if (siding == null || live == null) { block(task, "原侧线已不存在"); return true; }
        Vehicle train = null;
        for (Vehicle vehicle : SplitRun.vehicles(live)) {
            if (Long.toString(vehicle.getId()).equals(task.vehicleId)) { train = vehicle; break; }
        }
        if (train == null) { block(task, "绑定车底实体消失或已离开原侧线"); return true; }
        if (!siding.occupiedTaskId.isBlank() && !siding.occupiedTaskId.equals(task.taskId)) {
            block(task, "原侧线被其他任务占用");
            return true;
        }
        siding.occupiedTaskId = task.taskId;
        if (train.getIsOnRoute()) {
            if (task.group != null) {
                double distance = MtrAccess.progress(train);
                int index = 0;
                while (index < task.ends.size() && distance >= task.ends.get(index)-0.00001) index++;
                TaskState phase = index == task.ends.size() ? TaskState.RETURNING : TaskState.RUNNING;
                if (task.state == phase && task.index == index) return false;
                task.index = index;
                task.state = phase;
                task.currentNumber = phase == TaskState.RETURNING ? "" : task.group.numbers.get(index);
                if (task.actualDepartureAt < 0) task.actualDepartureAt = now;
                return true;
            }
            if (task.state == TaskState.RUNNING && task.actualDepartureAt >= 0) return false;
            if (task.actualDepartureAt < 0) task.actualDepartureAt = now;
            task.state = TaskState.RUNNING;
            task.exception = "";
            return true;
        }
        if (task.actualDepartureAt < 0) {
            // A persisted claim may predate a crash. Never launch it twice.
            if (now <= task.plannedDepartureAt + Duration.ofMinutes(2).toMillis()) return false;
            block(task, "车底未能出库进入交路");
            return true;
        }
        if (train.isMoving()) return false;
        task.currentNumber = "";
        task.schedule = null;
        task.actualReturnAt = now;
        task.state = TaskState.COMPLETED;
        siding.availableAt = now;
        siding.occupiedTaskId = "";
        return true;
    }

    private static void releaseInactiveClaims(DepotState state) {
        Set<String> active = new HashSet<>();
        for (Task task : state.tasks) if (keepsRunningTask(task)) active.add(task.taskId);
        for (Siding siding : state.sidings) {
            if (!active.contains(siding.occupiedTaskId)) siding.occupiedTaskId = "";
        }
    }

    public static boolean isTimetabled(String dimension, long depotId) {
        synchronized (LOCK) {
            load();
            DepotState state = STATES.get(dimension + "|" + depotId);
            return state != null && state.currentMode == Mode.TIMETABLED;
        }
    }

    public static final class PlanException extends IllegalArgumentException {
        public final List<Issue> issues;
        PlanException(String message, List<Issue> issues) { super(message); this.issues = issues; }
    }

    public static final class RevisionConflict extends IllegalArgumentException {
        public final long expected;
        public final long actual;
        RevisionConflict(String message, long expected, long actual) { super(message); this.expected = expected; this.actual = actual; }
    }

    private static ZoneId zone(String value) {
        try { return ZoneId.of(value == null || value.isBlank() ? "UTC" : value); }
        catch (RuntimeException error) { throw new IllegalArgumentException("无效时区"); }
    }

    private static boolean waitForVehicle(Task task, String reason) {
        if (task.state == TaskState.WAITING_VEHICLE && reason.equals(task.exception)) return false;
        task.state = TaskState.WAITING_VEHICLE;
        task.exception = reason;
        return true;
    }
    private static void block(Task task, String reason) { task.state = TaskState.BLOCKED; task.exception = reason == null || reason.isBlank() ? "运行受阻" : reason; }
    private static Siding siding(DepotState state, String id) { return state.sidings.stream().filter(s -> id.equals(s.id)).findFirst().orElse(null); }
    private static boolean hasEnabledSlot(List<Slot> slots) {
        return slots != null && slots.stream().anyMatch(slot -> slot != null && slot.enabled && validTime(slot.departureTime));
    }
    private static boolean skipOverdueTasks(DepotState state, long cutoff) {
        if (state.tasks == null) return false;
        boolean changed = false;
        for (Task task : state.tasks) {
            if ((task.state == TaskState.SCHEDULED || task.state == TaskState.WAITING_VEHICLE)
                    && task.plannedDepartureAt < cutoff) {
                task.state = TaskState.SKIPPED;
                task.exception = "计划执行窗口已错过";
                changed = true;
            }
        }
        return changed;
    }
    private static List<Siding> mergeSidingConfiguration(DepotState state, List<Siding> requested) {
        List<Siding> source = requested == null ? state.sidings : requested;
        Map<String, Siding> known = new HashMap<>();
        for (Siding current : state.sidings) if (current != null && current.id != null) known.put(current.id, current);
        List<Siding> merged = new ArrayList<>();
        for (Siding config : source) {
            if (config == null || config.id == null || config.id.isBlank()) continue;
            Siding current = known.get(config.id);
            if (current == null) throw new IllegalArgumentException("当前车厂的侧线已变更，请重新读取计划");
            Siding result = new Siding(current.id, config.use == null ? current.use : config.use, current.vehicleKey == null ? "" : current.vehicleKey);
            result.number = current.number;
            result.occupiedTaskId = current.occupiedTaskId == null ? "" : current.occupiedTaskId;
            result.availableAt = current.availableAt;
            result.manualLock = current.manualLock;
            merged.add(result);
        }
        return merged;
    }
    private static boolean keepsRunningTask(Task task) {
        return task != null && switch (task.state) {
            case CLAIMED, OUTBOUND, WAITING_DEPARTURE, RUNNING, RETURNING, STABLING -> true;
            default -> false;
        };
    }
    private static void normalizeSlots(List<Slot> slots, ZoneId zone) {
        if (slots == null) return;
        for (Slot slot : slots) normalizeSlot(slot, zone);
    }
    private static void normalizeSlot(Slot slot, ZoneId zone) {
        if (slot == null) return;
        if ((slot.outboundTrainNumber == null || slot.outboundTrainNumber.isBlank()) && slot.trainNumber != null) slot.outboundTrainNumber = slot.trainNumber;
        if ((slot.outboundRouteId == null || slot.outboundRouteId.isBlank()) && slot.routeId != null) slot.outboundRouteId = slot.routeId;
        if (slot.departureTime == null || slot.departureTime.isBlank()) {
            long legacy = slot.departureAt != null && slot.departureAt > 0 ? slot.departureAt : slot.releaseAt;
            slot.departureTime = legacy > 0 ? Instant.ofEpochMilli(legacy).atZone(zone).toLocalTime().truncatedTo(ChronoUnit.MINUTES).toString() : "";
        }
        slot.departureAt = null;
        if (slot.returnTrainNumber == null || slot.returnTrainNumber.isBlank()) slot.returnTrainNumber = slot.outboundTrainNumber;
        if (slot.returnRouteId == null || slot.returnRouteId.isBlank()) slot.returnRouteId = slot.outboundRouteId;
        slot.trainNumber = null;
        slot.routeId = null;
        slot.releaseAt = 0;
        slot.expectedReturnAt = 0;
        slot.readyAt = 0;
    }
    private static void normalizeState(DepotState state) {
        if (state == null) return;
        ZoneId zone = zone(state.timezone);
        state.recovering = true;
        normalizeSlots(state.draft, zone);
        normalizeSlots(state.published, zone);
        if (state.tasks == null) return;
        for (Task task : state.tasks) {
            if (task == null) continue;
            if ((task.outboundTrainNumber == null || task.outboundTrainNumber.isBlank()) && task.trainNumber != null) task.outboundTrainNumber = task.trainNumber;
            if (task.returnTrainNumber == null || task.returnTrainNumber.isBlank()) task.returnTrainNumber = task.outboundTrainNumber;
            if (task.plannedDepartureAt <= 0 && task.plannedReleaseAt > 0) task.plannedDepartureAt = task.plannedReleaseAt;
            task.trainNumber = null;
            task.plannedReleaseAt = 0;
            task.plannedReturnAt = 0;
            task.plannedReadyAt = 0;
        }
        releaseInactiveClaims(state);
    }
    static boolean refreshDailyTasks(DepotState state, long now) {
        if (state.published == null) state.published = new ArrayList<>();
        if (state.tasks == null) state.tasks = new ArrayList<>();
        // A server tick usually lands just after HH:mm:00, not at the exact millisecond.
        long cutoff = dispatchCutoff(state, now);
        boolean rollover = now >= state.nextDayAt && !state.published.isEmpty();
        if (rollover) rebuildFutureTasks(state, cutoff);
        return skipOverdueTasks(state, cutoff) || rollover;
    }

    private static long dispatchCutoff(DepotState state, long now) {
        return state.paused ? now : now - Math.floorMod(now, 60_000L);
    }

    private static void rebuildFutureTasks(DepotState state, long now) {
        now = dispatchCutoff(state, now);
        ZoneId zone = zone(state.timezone);
        LocalDate today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
        LocalDate tomorrow = today.plusDays(1);
        state.nextDayAt = tomorrow.atStartOfDay(zone).toInstant().toEpochMilli();
        List<Task> next = new ArrayList<>();
        Map<String, Task> existing = new HashMap<>();
        // Keep overnight runs and their siding ownership independent of the next day's run.
        if (state.tasks != null) for (Task task : state.tasks) {
            if (keepsRunningTask(task)) next.add(task);
            existing.put(task.slotId + "|" + task.plannedDepartureAt, task);
        }
        for (Slot slot : state.published) {
            if (slot == null || !slot.enabled || !validTime(slot.departureTime)) continue;
            LocalTime time = LocalTime.parse(slot.departureTime);
            long departure = today.atTime(time).atZone(zone).toInstant().toEpochMilli();
            if (departure < now) departure = tomorrow.atTime(time).atZone(zone).toInstant().toEpochMilli();
            String occurrence = slot.slotId + "|" + departure;
            Task previous = existing.get(occurrence);
            if (keepsRunningTask(previous)) continue;
            // Reloading or republishing in the departure minute must not replay a finished run.
            if (previous != null && previous.state != TaskState.SCHEDULED && previous.state != TaskState.WAITING_VEHICLE) {
                next.add(previous);
                continue;
            }
            Task task = new Task();
            task.taskId = state.dimension + "|" + state.depotId + "|" + occurrence;
            task.slotId = slot.slotId;
            task.outboundTrainNumber = slot.outboundTrainNumber;
            task.returnTrainNumber = slot.returnTrainNumber;
            task.sidingId = slot.sidingId;
            task.plannedDepartureAt = departure;
            next.add(task);
        }
        state.tasks = next;
    }
    private static <T> List<T> copy(List<T> value, Class<T> type) { return value == null ? new ArrayList<>() : JSON.fromJson(JSON.toJson(value), TypeToken.getParameterized(List.class, type).getType()); }

    private static DepotState state(String dimension, String depotId) { load(); String key = dimension + "|" + depotId; return STATES.computeIfAbsent(key, ignored -> { DepotState state = new DepotState(); state.dimension = dimension; state.depotId = depotId; return state; }); }
    private static void load() {
        synchronized (LOADED) {
            if (LOADED.contains("all")) return;
            LOADED.add("all");
            try {
                if (Files.isRegularFile(FILE)) STATES.putAll(JSON.fromJson(Files.readString(FILE), new TypeToken<Map<String, DepotState>>() { }.getType()));
                STATES.values().forEach(TimetableService::normalizeState);
            }
            catch (IOException | RuntimeException ignored) { STATES.clear(); }
        }
    }
    private static void persist() {
        try {
            Files.createDirectories(FILE.getParent()); Path temp = FILE.resolveSibling(FILE.getFileName() + ".tmp");
            Files.writeString(temp, JSON.toJson(STATES), StandardCharsets.UTF_8); Files.move(temp, FILE, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException error) { throw new IllegalStateException("无法保存车次运行计划", error); }
    }
}
