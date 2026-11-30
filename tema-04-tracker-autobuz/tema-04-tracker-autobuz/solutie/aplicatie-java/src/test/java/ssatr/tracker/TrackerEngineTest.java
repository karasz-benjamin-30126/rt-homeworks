package ssatr.tracker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

class TrackerEngineTest {

    // un traseu drept spre est, de ~3 km, pe latitudinea Clujului
    static final double LAT = 46.77;
    static final double LON0 = 23.55;
    static final double M_PER_DEG_LON = Math.toRadians(1) * 6_371_000 * Math.cos(Math.toRadians(LAT));

    static double lonAt(double meters) {
        return LON0 + meters / M_PER_DEG_LON;
    }

    static TrackerEngine.Selection selection(long walkS) {
        List<double[]> shape = new ArrayList<>();
        for (int m = 0; m <= 3000; m += 100) {
            shape.add(new double[] { LAT, lonAt(m) });
        }
        List<Transit.Stop> stops = List.of(new Transit.Stop(1, "Capăt", LAT, lonAt(0)),
                new Transit.Stop(2, "Mijloc", LAT, lonAt(1500)), new Transit.Stop(3, "Final", LAT, lonAt(3000)));
        Transit.Line line = new Transit.Line(7, "7", "Test", "autobuz",
                List.of(new Transit.Direction("7_0", 0, "Final")));
        return new TrackerEngine.Selection(line, new Transit.RouteDirection("7_0", "Final", shape, stops), 2 - 1,
                walkS);
    }

    static Transit.VehicleReport at(int id, String trip, double meters, Instant ts) {
        return new Transit.VehicleReport(id, "B" + id, 7, trip, "7", LAT, lonAt(meters), 20, ts);
    }

    @Test
    void projectionGivesDistanceAlongRoute() {
        Polyline p = new Polyline(List.of(new double[] { LAT, lonAt(0) }, new double[] { LAT, lonAt(1000) }));
        Polyline.Projection pr = p.project(LAT + 30 / 111_000.0, lonAt(400)); // 30 m la nord
        assertEquals(400, pr.along(), 2);
        assertEquals(30, pr.offset(), 2);
        assertEquals(1000, p.length(), 2);
    }

    @Test
    void idleWithoutSelection() {
        TrackerEngine e = new TrackerEngine();
        assertEquals("IDLE", e.evaluate(Instant.now()).toCommand());
    }

    @Test
    void etaFromObservedSpeed() {
        TrackerEngine e = new TrackerEngine();
        e.select(selection(60));
        Instant t0 = Instant.parse("2026-11-30T08:00:00Z");
        e.onVehicle(at(1, "7_0", 0, t0));
        e.onVehicle(at(1, "7_0", 100, t0.plusSeconds(20))); // 5 m/s observat
        TrackerEngine.Status st = e.evaluate(t0.plusSeconds(20));
        assertEquals(TrackerEngine.Mode.TRACK, st.mode());
        // viteza: 0.3*5 + 0.7*4.5 = 4.65 m/s; rămân 1400 m
        assertEquals(1400, st.target().distanceMeters(), 3);
        assertEquals(Math.round(1400 / 4.65), st.target().etaSeconds(), 2);
        assertTrue(st.toCommand().startsWith("TRACK;"));
        assertTrue(st.toCommand().endsWith(";60;B1"));
    }

    @Test
    void ignoresOtherDirectionPassedAndStale() {
        TrackerEngine e = new TrackerEngine();
        e.select(selection(0));
        Instant now = Instant.parse("2026-11-30T08:00:00Z");
        e.onVehicle(at(1, "7_1", 500, now)); // celălalt sens
        e.onVehicle(at(2, "7_0", 2000, now)); // a trecut de stație
        e.onVehicle(at(3, "7_0", 500, now.minusSeconds(600))); // poziție veche
        assertEquals(TrackerEngine.Mode.NO_BUS, e.evaluate(now).mode());
    }

    @Test
    void picksFirstBusThatCanStillBeCaught() {
        TrackerEngine e = new TrackerEngine();
        e.select(selection(300)); // 5 minute până la stație
        Instant now = Instant.parse("2026-11-30T08:00:00Z");
        e.onVehicle(at(1, "7_0", 1400, now)); // ~22 s: prea aproape, nu-l mai prindem
        e.onVehicle(at(2, "7_0", 0, now)); // ~333 s
        TrackerEngine.Status st = e.evaluate(now);
        assertEquals("B2", st.target().label());
        assertEquals(2, st.approaching().size());
    }

    @Test
    void vehicleWithoutTripAcceptedOnlyWhenMovingForwardOnRoute() {
        TrackerEngine e = new TrackerEngine();
        e.select(selection(0));
        Instant t0 = Instant.parse("2026-11-30T08:00:00Z");
        e.onVehicle(at(5, null, 200, t0));
        assertEquals(TrackerEngine.Mode.NO_BUS, e.evaluate(t0).mode());
        e.onVehicle(at(5, null, 300, t0.plusSeconds(20)));
        assertEquals(TrackerEngine.Mode.TRACK, e.evaluate(t0.plusSeconds(20)).mode());
    }

    @Test
    void parsesVehicleMessagesWithMissingFields() throws Exception {
        ObjectMapper m = new ObjectMapper();
        Instant now = Instant.now();
        Transit.VehicleReport r = Transit.parseVehicle(m.readTree(
                "{\"id\":8,\"label\":\"848\",\"route_id\":84,\"trip_id\":null,\"timestamp\":\"2026-11-10T07:40:59.000Z\","
                        + "\"lat\":46.77,\"lon\":23.61,\"speed\":0,\"age\":29,\"line\":\"M45\"}"),
                now);
        assertNotNull(r);
        assertNull(r.tripId());
        assertEquals(Instant.parse("2026-11-10T07:40:59Z"), r.timestamp());
        assertNull(Transit.parseVehicle(m.readTree("{\"id\":8,\"lat\":46.77,\"lon\":23.61}"), now));
        Transit.VehicleReport noTs = Transit.parseVehicle(m.readTree(
                "{\"id\":9,\"route_id\":1,\"lat\":46.7,\"lon\":23.5,\"age\":10,\"fetched_at\":\"2026-11-10T07:41:28.353624+00:00\"}"),
                now);
        assertEquals(Instant.parse("2026-11-10T07:41:18.353624Z"), noTs.timestamp());
    }
}
