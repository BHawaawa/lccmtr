package cn.lccmtr.mtr;

import java.util.Collection;
import java.util.Arrays;
import java.util.List;
import static cn.lccmtr.mtr.MtrAccess.*;

/** Live dashboard collections; only access on the simulator thread. */
public record DashboardNetwork(Collection<?> stations, Collection<?> platforms,
                               Collection<?> routes, Collection<?> rails) {
    public static DashboardNetwork read(Object simulator) {
        return new DashboardNetwork((Collection<?>) get(simulator, "stations"),
                (Collection<?>) get(simulator, "platforms"), (Collection<?>) get(simulator, "routes"),
                (Collection<?>) get(simulator, "rails"));
    }

    public record Stop(long platformId, String destination) { }
    public record TrainRoute(long id, String name, List<Stop> stops, int color,
                             boolean circular, String routeType) { }

    /** Same selection and stop order for the dashboard and route editing, including repeated calls. */
    public List<TrainRoute> trainRoutes() {
        return routes.stream().filter(route -> "TRAIN".equals(get(route, "transportMode").toString()))
                .map(DashboardNetwork::trainRoute).toList();
    }

    static TrainRoute trainRoute(Object route) {
        List<Stop> stops = ((Collection<?>) call(route, "getRoutePlatforms")).stream()
                .map(stop -> new Stop(((Number) get(stop, "platformId")).longValue(),
                        (String) call(stop, "getCustomDestination"))).toList();
        String state = optionalName(route, "getCircularState");
        return new TrainRoute(id(route), (String) call(route, "getName"), stops,
                ((Number) call(route, "getColor")).intValue() & 0xFFFFFF,
                state != null && !"NONE".equals(state), optionalName(route, "getRouteType"));
    }

    private static String optionalName(Object route, String method) {
        try {
            Object value = call(route, method);
            return value instanceof Enum<?> item ? item.name() : value == null ? null : value.toString();
        } catch (IllegalStateException unavailable) {
            return null;
        }
    }

    public record Curve(double[] xs, double[] zs, double startY, double endY) { }
    private static final Class<?>[] POSITION = {double.class, boolean.class};

    public static Curve curve(Object rail) {
        Object math = get(rail, "railMath");
        if (math == null) return null;
        double length = number(math, "getLength");
        if (!(length > 0) || !Double.isFinite(length)) return null;
        int steps = (int) Math.min(1023, Math.ceil(length));
        double[] xs = new double[steps + 1], zs = new double[steps + 1];
        double startY = 0, endY = 0;
        int size = 0;
        for (int i = 0; i <= steps; i++) {
            Object point = call(math, "getPosition", POSITION, i == steps ? length : length * i / steps, false);
            if (point == null) return null;
            double x = ((Number) get(point, "x")).doubleValue();
            double z = ((Number) get(point, "z")).doubleValue();
            if (!Double.isFinite(x) || !Double.isFinite(z)) return null;
            if (i == 0) startY = ((Number) get(point, "y")).doubleValue();
            if (i == steps) endY = ((Number) get(point, "y")).doubleValue();
            // Drop redundant straight samples, retaining endpoints and reversals.
            if (size >= 2) {
                double dx = x - xs[size-1], dz = z - zs[size-1];
                double ax = xs[size-1] - xs[size-2], az = zs[size-1] - zs[size-2];
                if (Math.abs(ax * dz - az * dx) < 1e-9 && ax * dx + az * dz > 0) size--;
            }
            xs[size] = x;
            zs[size++] = z;
        }
        return new Curve(Arrays.copyOf(xs, size), Arrays.copyOf(zs, size), startY, endY);
    }
}
