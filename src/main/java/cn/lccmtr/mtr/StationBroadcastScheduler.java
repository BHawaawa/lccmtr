package cn.lccmtr.mtr;

import java.util.*;

/** De-duplicates platform and door announcements while a train approaches a stop. */
public final class StationBroadcastScheduler {
    public enum Type { ARRIVAL, DOORS_CLOSING, DEPARTURE }
    public record Announcement(Type type, String station, String platform, long atMillis) { }
    private final Set<String> emitted = new HashSet<>();
    public List<Announcement> due(String station, String platform, long now, long arrivalAt, long closingAt, long departureAt) {
        List<Announcement> result = new ArrayList<>();
        emit(result, new Announcement(Type.ARRIVAL, station, platform, arrivalAt), now);
        emit(result, new Announcement(Type.DOORS_CLOSING, station, platform, closingAt), now);
        emit(result, new Announcement(Type.DEPARTURE, station, platform, departureAt), now);
        return result;
    }
    public void reset() { emitted.clear(); }
    private void emit(List<Announcement> out, Announcement item, long now) {
        String key = item.type()+"|"+item.station()+"|"+item.platform()+"|"+item.atMillis();
        if (now >= item.atMillis() && emitted.add(key)) out.add(item);
    }
}
