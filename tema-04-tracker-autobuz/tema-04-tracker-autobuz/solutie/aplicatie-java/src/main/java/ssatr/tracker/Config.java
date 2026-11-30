package ssatr.tracker;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Setările aplicației. Se citesc din config.properties (ignorat de git, vezi
 * config.example.properties); orice cheie poate fi suprascrisă de o variabilă
 * de mediu TRACKER_CHEIE (de exemplu api.key -> TRACKER_API_KEY).
 */
public final class Config {

    public final String student;
    public final String apiUrl;
    public final String apiKey;
    public final String rabbitHost;
    public final int rabbitPort;
    public final String rabbitUser;
    public final String rabbitPass;
    public final String mqttBroker;

    /** exchange-ul fanout cu pozițiile vehiculelor (NU coada comună ctp.cluj.vehicles) */
    public static final String VEHICLES_EXCHANGE = "cluj.vehicles";

    /** perioada de evaluare și de trimitere a stării către placă */
    public static final long UPDATE_PERIOD_MS = 5000;

    /** o poziție mai veche de atât este ignorată, iar vehiculul este uitat */
    public static final long VEHICLE_STALE_S = 180;

    /** după cât timp fără HELLO este uitată o placă */
    public static final long DEVICE_STALE_MS = 120_000;

    private Config(Properties p) {
        student = get(p, "student", "karasz-benjamin");
        apiUrl = stripSlash(get(p, "api.url", "https://control.aut.utcluj.ro/publictransport"));
        apiKey = get(p, "api.key", null);
        rabbitHost = get(p, "rabbit.host", "control.aut.utcluj.ro");
        rabbitPort = Integer.parseInt(get(p, "rabbit.port", "11156"));
        rabbitUser = get(p, "rabbit.user", null);
        rabbitPass = get(p, "rabbit.pass", null);
        mqttBroker = get(p, "mqtt.broker", "tcp://control.aut.utcluj.ro:11188");
    }

    public static Config load(Path file) throws IOException {
        Properties p = new Properties();
        if (Files.exists(file)) {
            try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                p.load(r);
            }
        }
        return new Config(p);
    }

    /** Topic-ul pe care placa publică evenimente: ssatr/STUDENT/devices/ID/events. */
    public String eventsFilter() {
        return "ssatr/" + student + "/devices/+/events";
    }

    /** Topic-ul pe care aplicația trimite comenzi unei plăci. */
    public String commandsTopic(String deviceId) {
        return "ssatr/" + student + "/devices/" + deviceId + "/commands";
    }

    private static String get(Properties p, String key, String def) {
        String env = System.getenv("TRACKER_" + key.toUpperCase().replace('.', '_'));
        String v = (env != null && !env.isBlank()) ? env : p.getProperty(key);
        if (v == null || v.isBlank()) {
            if (def == null) {
                throw new IllegalStateException("lipsește setarea '" + key + "' (config.properties sau TRACKER_"
                        + key.toUpperCase().replace('.', '_') + ")");
            }
            return def;
        }
        return v.trim();
    }

    private static String stripSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }
}
