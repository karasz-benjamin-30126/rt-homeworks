package ssatr.tracker;

import java.nio.file.Path;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Scanner;

/**
 * Varianta de consolă a aplicației (interfața grafică este TrackerGui).
 *
 * Pornire: mvn -q compile exec:java -Dexec.mainClass=ssatr.tracker.TrackerApp
 * Fără întrebări: ... -Dexec.args="--line 24B --dir 0 --stop 5 --walk 4"
 */
public class TrackerApp implements TrackerService.Listener {

    private static final DateTimeFormatter HMS = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final TrackerService service;
    private String lastPrinted = "";

    TrackerApp(TrackerService service) {
        this.service = service;
    }

    public static void main(String[] args) throws Exception {
        Config cfg = Config.load(Path.of("config.properties"));
        System.out.println("=== Tracker autobuz, student " + cfg.student + " ===");
        TrackerService service = new TrackerService(cfg);
        TrackerApp app = new TrackerApp(service);
        service.addListener(app);
        service.start();
        app.run(args);
    }

    void run(String[] args) throws Exception {
        Scanner in = new Scanner(System.in, "UTF-8");
        Console console = new Console(in, service.lines(), service.api);
        TrackerEngine.Selection initial = console.fromArgs(args);
        service.select(initial != null ? initial : console.choose());
        help();

        while (in.hasNextLine()) {
            String cmd = in.nextLine().trim();
            if (cmd.isEmpty()) {
                continue;
            }
            String[] p = cmd.split("\\s+");
            switch (p[0].toLowerCase()) {
            case "s":
                printDetails();
                break;
            case "n":
                service.select(null);
                service.select(console.choose());
                break;
            case "w":
                if (p.length > 1) {
                    service.engine.setWalk(Math.round(Double.parseDouble(p[1].replace(',', '.')) * 60));
                    System.out.println("Urmăresc: " + service.engine.selection());
                }
                break;
            case "b":
                service.boardedFromUi();
                break;
            case "q":
                System.exit(0);
                break;
            default:
                help();
            }
        }
    }

    private static void help() {
        System.out.println("comenzi: s = detalii, n = altă linie/stație, w <min> = timpul de mers până la stație,"
                + " b = am urcat (fără placă), q = ieșire");
    }

    @Override
    public void onStatus(TrackerEngine.Status st) {
        String summary = summary(st);
        if (!summary.equals(lastPrinted)) {
            lastPrinted = summary;
            System.out.println(LocalTime.now().format(HMS) + "  " + summary);
        }
    }

    @Override
    public void onLog(String text) {
        System.out.println(text);
    }

    @Override
    public void onBoarded(String source, String vehicle, TrackerEngine.Selection sel, long latencyMs) {
        System.out.printf("%s  AI URCAT în linia %s (vehiculul %s), stația %s. Confirmat de %s, latență %d ms%n",
                LocalTime.now().format(HMS), sel.line.line(), vehicle, sel.stop().name(), source, latencyMs);
        System.out.println("Urmărire oprită. Comanda n pentru o nouă linie.");
    }

    static String summary(TrackerEngine.Status st) {
        switch (st.mode()) {
        case IDLE:
            return "nicio linie urmărită";
        case NO_BUS:
            return "niciun autobuz de prins deocamdată (" + st.approaching().size() + " se apropie, dar prea aproape)";
        default:
            TrackerEngine.Approach a = st.target();
            return String.format("vehiculul %s: ~%d min (%d m), pleci în %d min -> LED %s", a.label(),
                    Math.round(a.etaSeconds() / 60.0), a.distanceMeters(),
                    Math.max(0, Math.round(st.slackSeconds() / 60.0)), st.ledName());
        }
    }

    private void printDetails() {
        TrackerEngine.Status st = service.lastStatus();
        System.out.println("Urmăresc: " + service.engine.selection());
        System.out.println("Plăci: " + service.devices() + ", mesaje RabbitMQ primite: " + service.rabbitMessages());
        if (st.approaching().isEmpty()) {
            System.out.println("  niciun vehicul pe sens înaintea stației (fluxul se adună în ~1 min după pornire)");
        }
        for (TrackerEngine.Approach a : st.approaching()) {
            System.out.printf("  %-6s ETA %4d s  %5d m  poziție veche de %d s%s%n", a.label(), a.etaSeconds(),
                    a.distanceMeters(), a.ageSeconds(), a == st.target() ? "  <- de prins" : "");
        }
    }
}
