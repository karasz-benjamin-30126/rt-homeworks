package ssatr.tracker;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Partea comună a aplicației, folosită și de consolă (TrackerApp), și de
 * interfața grafică (TrackerGui): datele (REST), pozițiile (RabbitMQ), plăcile
 * (MQTT), evaluarea periodică și confirmarea urcării.
 *
 * Thread-uri:
 *   RabbitMQ      pozițiile vehiculelor -> TrackerEngine.onVehicle()
 *   tracker-tick  la fiecare 5 s: evaluează ETA și trimite starea plăcilor
 *   mqtt-inbox    evenimentele plăcilor: HELLO, BOARDED
 *
 * Interfața (consola sau fereastra) primește totul prin Listener; metodele
 * listener-ului sunt apelate de pe thread-urile de mai sus.
 */
public class TrackerService {

    public interface Listener {
        /** o evaluare nouă (la 5 s) */
        void onStatus(TrackerEngine.Status status);

        /** un mesaj pentru jurnal */
        void onLog(String text);

        /** urcare confirmată (de pe placă sau din interfață) */
        void onBoarded(String source, String vehicle, TrackerEngine.Selection selection, long latencyMs);
    }

    public final Config cfg;
    public final TransitApi api;
    public final TrackerEngine engine = new TrackerEngine();
    private final VehicleFeed feed = new VehicleFeed();
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private final Map<Integer, List<Transit.RouteDirection>> routeCache = new ConcurrentHashMap<>();
    private DeviceLink link;
    private List<Transit.Line> lines;
    private volatile TrackerEngine.Status last = new TrackerEngine.Status(TrackerEngine.Mode.IDLE, null, 0,
            List.of());

    public TrackerService(Config cfg) {
        this.cfg = cfg;
        this.api = new TransitApi(cfg.apiUrl, cfg.apiKey);
    }

    public void addListener(Listener l) {
        listeners.add(l);
    }

    public void start() throws Exception {
        lines = api.lines();
        log(lines.size() + " linii citite din API");
        link = new DeviceLink(cfg, this::boardedFromDevice, this::log);
        link.start();
        feed.start(cfg, engine::onVehicle, this::log);

        ScheduledExecutorService tick = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "tracker-tick");
            t.setDaemon(true);
            return t;
        });
        tick.scheduleAtFixedRate(this::tick, 1000, Config.UPDATE_PERIOD_MS, TimeUnit.MILLISECONDS);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            link.broadcast("IDLE");
            feed.close();
            link.close();
        }));
    }

    public List<Transit.Line> lines() {
        return lines;
    }

    /** Traseele unei linii, citite o singură dată (date statice). */
    public List<Transit.RouteDirection> directions(int routeId) throws Exception {
        List<Transit.RouteDirection> d = routeCache.get(routeId);
        if (d == null) {
            d = api.line(routeId);
            routeCache.put(routeId, d);
        }
        return d;
    }

    public void select(TrackerEngine.Selection s) {
        engine.select(s);
        log(s == null ? "urmărire oprită" : "urmăresc: " + s);
        tick(); // starea nouă ajunge imediat la placă, nu după până la 5 s
    }

    public TrackerEngine.Status lastStatus() {
        return last;
    }

    public java.util.Set<String> devices() {
        return link.devices();
    }

    public long rabbitMessages() {
        return feed.received();
    }

    /** Job periodic: evaluează și trimite starea plăcilor. */
    private void tick() {
        try {
            TrackerEngine.Status st = engine.evaluate(Instant.now());
            last = st;
            link.broadcast(st.toCommand());
            for (Listener l : listeners) {
                l.onStatus(st);
            }
        } catch (Exception e) {
            // o excepție necaptată ar opri definitiv scheduleAtFixedRate
            log("eroare la evaluare: " + e);
        }
    }

    /** Urcare confirmată din interfață (fără placă). */
    public void boardedFromUi() {
        boarded(null, System.currentTimeMillis());
    }

    private void boardedFromDevice(String device, long ts) {
        boarded(device, ts);
    }

    /** BOARDED: confirmă plăcii (ACK) și oprește urmărirea; NACK dacă nu se urmărea nimic. */
    private synchronized void boarded(String device, long ts) {
        TrackerEngine.Selection sel = engine.selection();
        if (sel == null) {
            log((device != null ? device : "interfața") + ": am urcat, dar nu urmăresc nicio linie"
                    + (device != null ? " -> NACK" : ""));
            if (device != null) {
                link.send(device, "NACK");
            }
            return;
        }
        TrackerEngine.Status st = engine.evaluate(Instant.now());
        String vehicle = st.target() != null ? st.target().label() : "-";
        long latency = System.currentTimeMillis() - ts;
        engine.select(null);
        if (device != null) {
            link.send(device, "ACK;" + vehicle);
        }
        for (Listener l : listeners) {
            l.onBoarded(device != null ? device : "interfața", vehicle, sel, latency);
        }
        tick();
    }

    private void log(String text) {
        for (Listener l : listeners) {
            l.onLog(text);
        }
    }
}
