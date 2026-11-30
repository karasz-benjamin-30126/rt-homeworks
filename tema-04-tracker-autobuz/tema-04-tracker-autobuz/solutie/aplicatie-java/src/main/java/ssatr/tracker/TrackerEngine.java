package ssatr.tracker;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Logica trackerului: păstrează ultima poziție a fiecărui vehicul de pe linia
 * aleasă și estimează când ajunge fiecare în stația aleasă.
 *
 * Pozițiile vin de pe thread-ul RabbitMQ (onVehicle), evaluarea de pe
 * thread-ul periodic (evaluate), selecția de pe thread-ul consolei: toate
 * metodele publice sunt synchronized.
 *
 * Estimarea sosirii (sursa nu oferă orare sau estimări):
 *   - poziția vehiculului și a stației se proiectează pe traseu -> metri parcurși;
 *   - distanța rămasă = along(stație) - along(vehicul), extrapolată de la
 *     momentul raportării până acum;
 *   - viteza = media exponențială a vitezei observate între raportări succesive
 *     (include opririle în stații și la semafoare), limitată la un interval realist;
 *   - ETA = distanța rămasă / viteză.
 */
public class TrackerEngine {

    /** viteza medie presupusă până la a doua observație: ~16 km/h, cu opriri */
    static final double DEFAULT_SPEED = 4.5;
    static final double MIN_SPEED = 2.5;
    static final double MAX_SPEED = 12.0;
    static final double SPEED_ALPHA = 0.3;
    /** abaterea maximă de la traseu: cu trip_id confirmat, respectiv fără trip_id */
    static final double MAX_OFFSET_TRIP = 150;
    static final double MAX_OFFSET_NO_TRIP = 60;
    /** un vehicul mai departe de atât după stație a trecut deja */
    static final double PASSED_MARGIN = 30;
    /** extrapolarea poziției se oprește după atât (vehiculul poate sta la semafor) */
    static final long MAX_EXTRAPOLATION_S = 120;
    /** un autobuz care sosește cu cel mult atât înainte să ajungeți în stație mai poate fi prins */
    static final long CATCH_MARGIN_S = 30;

    /** Ce urmărește utilizatorul. */
    public static final class Selection {
        public final Transit.Line line;
        public final Transit.RouteDirection direction;
        public final int stopIndex;
        public final long walkSeconds;
        final Polyline path;
        final double stopAlong;

        public Selection(Transit.Line line, Transit.RouteDirection direction, int stopIndex, long walkSeconds) {
            this.line = line;
            this.direction = direction;
            this.stopIndex = stopIndex;
            this.walkSeconds = walkSeconds;
            this.path = new Polyline(direction.shape());
            // stațiile sunt în ordine: fiecare se proiectează lângă precedenta (contează la bucle)
            double along = Double.NaN;
            for (int i = 0; i <= stopIndex; i++) {
                Transit.Stop s = direction.stops().get(i);
                along = path.project(s.lat(), s.lon(), i == 0 ? 0 : along).along();
            }
            this.stopAlong = along;
        }

        public Transit.Stop stop() {
            return direction.stops().get(stopIndex);
        }

        public Selection withWalk(long seconds) {
            return new Selection(line, direction, stopIndex, seconds);
        }

        @Override
        public String toString() {
            return "linia " + line.line() + " spre " + direction.headsign() + ", stația " + stop().name()
                    + ", mers pe jos " + walkSeconds / 60 + " min";
        }
    }

    /** Ultima stare cunoscută a unui vehicul de pe linia aleasă. */
    static final class Track {
        final int id;
        String label;
        String tripId;
        Instant timestamp;
        double along = Double.NaN;
        double offset;
        double speed = DEFAULT_SPEED;
        int samples;
        boolean forward;

        double lat;
        double lon;

        Track(int id) {
            this.id = id;
        }
    }

    /** Un vehicul care se apropie de stație. */
    public record Approach(String label, long etaSeconds, long distanceMeters, long ageSeconds) {
    }

    /** Poziția unui vehicul de pe linia aleasă, pentru hartă. */
    public record VehicleDot(String label, double lat, double lon, String tripId) {
    }

    /** Ultimele poziții ale vehiculelor de pe linia aleasă (pentru hartă). */
    public synchronized List<VehicleDot> vehicles() {
        List<VehicleDot> out = new ArrayList<>();
        for (Track t : tracks.values()) {
            out.add(new VehicleDot(t.label, t.lat, t.lon, t.tripId));
        }
        return out;
    }

    public enum Mode {
        IDLE, NO_BUS, TRACK
    }

    /** Rezultatul unei evaluări: ce se trimite plăcii. */
    public record Status(Mode mode, Approach target, long walkSeconds, List<Approach> approaching) {

        public long slackSeconds() {
            return target == null ? 0 : target.etaSeconds() - walkSeconds;
        }

        /** Mesajul MQTT pentru placă (vezi README.md, "Mesaje MQTT"). */
        public String toCommand() {
            switch (mode) {
            case TRACK:
                return "TRACK;" + target.etaSeconds() + ";" + walkSeconds + ";" + target.label();
            case NO_BUS:
                return "NOBUS;" + walkSeconds;
            default:
                return "IDLE";
            }
        }

        /** Aceleași praguri ca pe placă; aici doar pentru afișarea în consolă. */
        public String ledName() {
            if (mode == Mode.IDLE) {
                return "stins";
            }
            if (mode == Mode.NO_BUS) {
                return "fără autobuz";
            }
            long s = slackSeconds();
            if (s > 300) {
                return "DEPARTE";
            }
            if (s > 120) {
                return "PREGĂTEȘTE-TE";
            }
            if (s > 0) {
                return "PLEACĂ ACUM";
            }
            return "GRĂBEȘTE-TE";
        }
    }

    private Selection selection;
    private final Map<Integer, Track> tracks = new HashMap<>();

    public synchronized void select(Selection s) {
        selection = s;
        tracks.clear();
    }

    public synchronized Selection selection() {
        return selection;
    }

    public synchronized void setWalk(long seconds) {
        if (selection != null) {
            selection = selection.withWalk(seconds);
        }
    }

    /** O poziție nouă din RabbitMQ. Ignoră vehiculele de pe alte linii sau alt sens. */
    public synchronized void onVehicle(Transit.VehicleReport r) {
        Selection sel = selection;
        if (sel == null || r.routeId() != sel.line.routeId()) {
            return;
        }
        if (r.tripId() != null && !r.tripId().equals(sel.direction.tripId())) {
            tracks.remove(r.id()); // pe celălalt sens (sau a trecut capătul și s-a întors)
            return;
        }
        Track t = tracks.computeIfAbsent(r.id(), Track::new);
        if (t.timestamp != null && !r.timestamp().isAfter(t.timestamp)) {
            return; // poziție veche sau repetată
        }
        Polyline.Projection p = sel.path.project(r.lat(), r.lon(), t.along);
        if (!Double.isNaN(t.along) && t.timestamp != null) {
            double dt = Duration.between(t.timestamp, r.timestamp()).toMillis() / 1000.0;
            double moved = p.along() - t.along;
            if (dt >= 5) {
                double observed = Math.max(0, Math.min(MAX_SPEED, moved / dt));
                t.speed = SPEED_ALPHA * observed + (1 - SPEED_ALPHA) * t.speed;
                t.speed = Math.max(MIN_SPEED, Math.min(MAX_SPEED, t.speed));
            }
            t.forward = moved > 5 || (t.forward && moved > -20);
        }
        t.label = r.label();
        t.lat = r.lat();
        t.lon = r.lon();
        t.tripId = r.tripId();
        t.timestamp = r.timestamp();
        t.along = p.along();
        t.offset = p.offset();
        t.samples++;
    }

    public synchronized Status evaluate(Instant now) {
        Selection sel = selection;
        if (sel == null) {
            return new Status(Mode.IDLE, null, 0, List.of());
        }
        List<Approach> list = new ArrayList<>();
        for (Iterator<Track> it = tracks.values().iterator(); it.hasNext();) {
            Track t = it.next();
            long age = Duration.between(t.timestamp, now).getSeconds();
            if (age > Config.VEHICLE_STALE_S) {
                it.remove(); // nu mai raportează: probabil a ieșit din circulație
                continue;
            }
            boolean onTrip = t.tripId != null;
            if (t.offset > (onTrip ? MAX_OFFSET_TRIP : MAX_OFFSET_NO_TRIP)) {
                continue;
            }
            if (!onTrip && !(t.samples >= 2 && t.forward)) {
                continue; // fără sens de mers: îl acceptăm doar dacă îl vedem mergând înainte pe traseu
            }
            double est = t.along + t.speed * Math.min(Math.max(age, 0), MAX_EXTRAPOLATION_S);
            double remaining = sel.stopAlong - est;
            if (sel.stopAlong - t.along < -PASSED_MARGIN) {
                continue; // a trecut de stație
            }
            remaining = Math.max(0, remaining);
            list.add(new Approach(t.label, Math.round(remaining / t.speed), Math.round(remaining), age));
        }
        list.sort(Comparator.comparingLong(Approach::etaSeconds));
        Approach target = null;
        for (Approach a : list) {
            if (a.etaSeconds() + CATCH_MARGIN_S >= sel.walkSeconds) {
                target = a;
                break;
            }
        }
        return new Status(target == null ? Mode.NO_BUS : Mode.TRACK, target, sel.walkSeconds, list);
    }
}
