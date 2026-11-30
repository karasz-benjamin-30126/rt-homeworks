package ssatr.tracker;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;

/** Datele CTP Cluj folosite de aplicație (records) și citirea lor din JSON. */
public final class Transit {

    private Transit() {
    }

    /** Un sens al unei linii, așa cum apare în /api/lines. */
    public record Direction(String tripId, int directionId, String headsign) {
    }

    /** O linie din /api/lines. line nu este unic: legăturile se fac prin routeId. */
    public record Line(int routeId, String line, String name, String type, List<Direction> directions) {
    }

    public record Stop(int id, String name, double lat, double lon) {
    }

    /** Traseul (shape) și stațiile unui sens, din /api/line?route_id=N. Stațiile sunt în ordinea parcurgerii. */
    public record RouteDirection(String tripId, String headsign, List<double[]> shape, List<Stop> stops) {
    }

    /** Un mesaj din exchange-ul cluj.vehicles: o poziție a unui vehicul. */
    public record VehicleReport(int id, String label, int routeId, String tripId, String line, double lat,
            double lon, double speed, Instant timestamp) {
    }

    static List<Line> parseLines(JsonNode root) {
        List<Line> out = new ArrayList<>();
        for (JsonNode l : root.path("lines")) {
            List<Direction> dirs = new ArrayList<>();
            for (JsonNode d : l.path("directions")) {
                dirs.add(new Direction(d.path("trip_id").asText(), d.path("direction_id").asInt(),
                        d.path("headsign").asText("")));
            }
            out.add(new Line(l.path("route_id").asInt(), l.path("line").asText("?"), l.path("name").asText(""),
                    l.path("type").asText(""), dirs));
        }
        return out;
    }

    static List<RouteDirection> parseLine(JsonNode root) {
        List<RouteDirection> out = new ArrayList<>();
        for (JsonNode d : root.path("directions")) {
            List<double[]> shape = new ArrayList<>();
            for (JsonNode pt : d.path("shape")) {
                shape.add(new double[] { pt.get(0).asDouble(), pt.get(1).asDouble() });
            }
            List<Stop> stops = new ArrayList<>();
            for (JsonNode s : d.path("stops")) {
                stops.add(new Stop(s.path("id").asInt(), s.path("name").asText(""), s.path("lat").asDouble(),
                        s.path("lon").asDouble()));
            }
            out.add(new RouteDirection(d.path("trip_id").asText(), d.path("headsign").asText(""), shape, stops));
        }
        return out;
    }

    /**
     * Citește un vehicul dintr-un mesaj RabbitMQ. Datele reale au câmpuri lipsă:
     * întoarce null dacă lipsește ceva esențial (id, route_id, poziție); trip_id
     * poate fi null. Fără timestamp, momentul se estimează din fetched_at - age.
     */
    static VehicleReport parseVehicle(JsonNode v, Instant now) {
        if (!v.hasNonNull("id") || !v.hasNonNull("route_id") || !v.hasNonNull("lat") || !v.hasNonNull("lon")) {
            return null;
        }
        double lat = v.get("lat").asDouble();
        double lon = v.get("lon").asDouble();
        if (lat == 0 && lon == 0) {
            return null;
        }
        Instant ts = parseInstant(v.path("timestamp").asText(null));
        if (ts == null) {
            Instant fetched = parseInstant(v.path("fetched_at").asText(null));
            ts = (fetched != null ? fetched : now).minusSeconds(v.path("age").asLong(0));
        }
        String trip = v.hasNonNull("trip_id") && !v.get("trip_id").asText().isBlank() ? v.get("trip_id").asText()
                : null;
        return new VehicleReport(v.get("id").asInt(), v.path("label").asText("?"), v.get("route_id").asInt(), trip,
                v.path("line").asText("?"), lat, lon, v.path("speed").asDouble(0), ts);
    }

    private static Instant parseInstant(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            return java.time.OffsetDateTime.parse(s).toInstant();
        } catch (Exception e) {
            try {
                return Instant.parse(s);
            } catch (Exception e2) {
                return null;
            }
        }
    }
}
