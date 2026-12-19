package cn.lccmtr.mtr;

import org.mtr.core.data.Siding;
import org.mtr.core.data.Vehicle;
import org.mtr.core.simulation.Simulator;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/** Fixed, per-duty timetable. Only the progress and deviation change between dashboard snapshots. */
final class DutySchedule {
    record Stop(String number, String route, String station, String platform, String arrival, String departure,
                String routeId, String platformId, String departureRouteId, String departureNumber) { }
    record View(String departure, List<Stop> stops, int nextStopIndex) { }
    record Line(String name, String number, String origin, String direction, int color) { }
    record Running(String number, View duty, Long deviationMs, Line line) {
        Running(String number, View duty, Long deviationMs) { this(number, duty, deviationMs, null); }
    }
    static final Running NONE = new Running("", null, null);
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final String departure;
    private final List<Siding.DutyStop> times;
    private final List<Stop> stops;
    private final List<Line> lines;

    private DutySchedule(String departure, List<Siding.DutyStop> times, List<Stop> stops, List<Line> lines) {
        this.departure = departure;
        this.times = List.copyOf(times);
        this.stops = List.copyOf(stops);
        this.lines = List.copyOf(lines);
    }

    static DutySchedule create(Simulator sim, Siding path, TimetableService.Task task, ZoneId zone) {
        var times = path.dutyStops();
        if (times.isEmpty() || path.area == null) return null;
        var routes = path.area.routes;
        var start = Instant.ofEpochMilli(task.plannedDepartureAt).atZone(zone);
        var stops = new ArrayList<Stop>();
        var lines = new ArrayList<Line>();
        for (var time : times) {
            int index = time.routeIndex();
            if (index < 0 || index >= routes.size()) return null;
            var route = routes.get(index);
            if (task.group != null && (index >= task.group.numbers.size() || index >= task.group.routeIds.size()
                    || !Long.toString(route.getId()).equals(task.group.routeIds.get(index)))) return null;
            // MTR assigns a shared platform to the departing trip. Keep both numbers on one dwell.
            boolean shared = time.shared();
            int arrivalIndex = shared ? index - 1 : index;
            var arriving = routes.get(arrivalIndex);
            var platform = sim.platformIdMap.get(time.platformId());
            String platformId = Long.toString(time.platformId());
            String name = platform == null ? "" : platform.getName();
            String station = platform == null ? "" : platform.getStationName();
            if (name.isBlank()) name = platformId;
            if (station.isBlank()) station = name;
            if (index == lines.size()) {
                lines.add(new Line(route.getName(), route.getRouteNumber(), station, route.getDestination(0), route.getColor()));
            }
            stops.add(new Stop(number(task, arrivalIndex), arriving.getName(), station, name,
                    clock(start, time.arrival()), clock(start, time.departure()), Long.toString(arriving.getId()), platformId,
                    shared ? Long.toString(route.getId()) : null, shared ? number(task, index) : null));
        }
        return new DutySchedule(CLOCK.format(start), times, stops, lines);
    }

    private static String number(TimetableService.Task task, int index) {
        if (task.group != null) return task.group.numbers.get(index);
        return index == 0 ? task.outboundTrainNumber : task.returnTrainNumber;
    }

    private static String clock(ZonedDateTime start, long offset) {
        var time = start.plus(offset, ChronoUnit.MILLIS);
        long days = ChronoUnit.DAYS.between(start.toLocalDate(), time.toLocalDate());
        return CLOCK.format(time) + (days == 0 ? "" : " +" + days);
    }

    Running running(Vehicle train, TimetableService.Task task, long now, boolean dashboard) {
        double progress = train.dutyProgress();
        int next = 0;
        while (next < times.size() && progress > times.get(next).distance()) next++;
        View view = dashboard ? new View(departure, stops, next) : null;
        if (next == times.size()) return new Running("", view, null);
        var stop = times.get(next);
        int index = task.group == null ? stop.routeIndex() : task.index;
        if (task.group == null && stop.shared() && progress < stop.distance()) index--;
        String number = task.group == null ? number(task, index) : task.currentNumber;
        if (!dashboard) return new Running(number, null, null);
        // A late release must remain late. Do not shift the timetable to the actual launch or wrap by a day.
        long elapsed;
        if (progress == stop.distance()) {
            elapsed = Math.min(stop.departure(), stop.arrival() + train.dutyDwell());
        } else {
            long previous = next == 0 ? 0 : times.get(next - 1).departure();
            elapsed = Math.max(previous, Math.min(stop.arrival(), train.dutyElapsed()));
        }
        // The task enters RETURNING as it arrives, but the terminus still has a scheduled dwell.
        int line = Math.min(index, lines.size() - 1);
        return new Running(number, view, now - task.plannedDepartureAt - elapsed, line < 0 ? null : lines.get(line));
    }
}
