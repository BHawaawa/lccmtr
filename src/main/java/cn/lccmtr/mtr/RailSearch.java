package cn.lccmtr.mtr;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.function.Predicate;

/** Search directed rails, including the incoming heading in the visited state. */
final class RailSearch {
    record Edge(Object rail, Object from, Object to, Object heading, Object arrival, double length, double speed) { }
    private record State(Object position, Object heading) { }
    private record Entry(State state, Edge edge, Entry previous, double cost, boolean goal) { }

    private RailSearch() { }

    static List<Edge> find(Edge incoming, java.util.function.Function<Edge, List<Edge>> connections, Predicate<Edge> destination) {
        Map<State, Double> distances = new HashMap<>();
        PriorityQueue<Entry> queue = new PriorityQueue<>(Comparator.comparingDouble(Entry::cost));
        State start = new State(incoming.to(), incoming.arrival());
        distances.put(start, 0.0);
        queue.add(new Entry(start, incoming, null, 0, false));
        int visited = 0;
        while (!queue.isEmpty()) {
            Entry current = queue.remove();
            if (current.goal()) {
                List<Edge> path = new ArrayList<>();
                for (Entry step = current; step.previous() != null; step = step.previous()) path.add(step.edge());
                Collections.reverse(path);
                return path;
            }
            if (current.cost() > distances.get(current.state())) continue;
            if (++visited > 30_000) break;
            for (Edge edge : connections.apply(current.edge())) {
                if (!(edge.speed() > 0) || !Double.isFinite(edge.speed()) || edge.length() < 0) continue;
                double cost = current.cost() + edge.length() / edge.speed();
                if (!Double.isFinite(cost)) continue;
                State next = new State(edge.to(), edge.arrival());
                if (destination.test(edge)) {
                    queue.add(new Entry(next, edge, current, cost, true));
                    continue;
                }
                if (cost >= distances.getOrDefault(next, Double.POSITIVE_INFINITY)) continue;
                distances.put(next, cost);
                queue.add(new Entry(next, edge, current, cost, false));
            }
        }
        return List.of();
    }
}
