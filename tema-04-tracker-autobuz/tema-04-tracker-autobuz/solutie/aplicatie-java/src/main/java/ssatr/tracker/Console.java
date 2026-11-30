package ssatr.tracker;

import java.util.ArrayList;
import java.util.List;
import java.util.Scanner;

/** Alegerea liniei, a sensului și a stației, din consolă sau din argumente. */
class Console {

    private final Scanner in;
    private final List<Transit.Line> lines;
    private final TransitApi api;

    Console(Scanner in, List<Transit.Line> lines, TransitApi api) {
        this.in = in;
        this.lines = lines;
        this.api = api;
    }

    /** --line 24B [--route 23] --dir 0|1 --stop 5 (de la 1) --walk 4 (minute); null dacă lipsesc argumentele. */
    TrackerEngine.Selection fromArgs(String[] args) throws Exception {
        String line = null;
        Integer route = null;
        int dir = 0;
        int stop = -1;
        double walk = 5;
        for (int i = 0; i + 1 < args.length; i += 2) {
            switch (args[i]) {
            case "--line" -> line = args[i + 1];
            case "--route" -> route = Integer.parseInt(args[i + 1]);
            case "--dir" -> dir = Integer.parseInt(args[i + 1]);
            case "--stop" -> stop = Integer.parseInt(args[i + 1]);
            case "--walk" -> walk = Double.parseDouble(args[i + 1]);
            default -> System.out.println("argument necunoscut: " + args[i]);
            }
        }
        if ((line == null && route == null) || stop < 1) {
            return null;
        }
        Transit.Line l = null;
        for (Transit.Line c : lines) {
            if ((route != null && c.routeId() == route) || (route == null && c.line().equalsIgnoreCase(line))) {
                l = c;
                break;
            }
        }
        if (l == null) {
            System.out.println("linia nu există: " + (route != null ? route : line));
            return null;
        }
        List<Transit.RouteDirection> dirs = api.line(l.routeId());
        Transit.RouteDirection d = dirs.get(Math.min(dir, dirs.size() - 1));
        // --stop numără de la 1, ca în lista afișată în consolă
        return new TrackerEngine.Selection(l, d, Math.min(stop - 1, d.stops().size() - 1), Math.round(walk * 60));
    }

    TrackerEngine.Selection choose() throws Exception {
        while (true) {
            System.out.print("Linia (de exemplu 24B, M26): ");
            String text = in.nextLine().trim();
            List<Transit.Line> matches = new ArrayList<>();
            for (Transit.Line l : lines) {
                if (l.line().equalsIgnoreCase(text)) {
                    matches.add(l);
                }
            }
            if (matches.isEmpty()) {
                System.out.println("nu există linia " + text);
                continue;
            }
            // numărul liniei nu este unic (de exemplu două linii 12)
            Transit.Line line = matches.size() == 1 ? matches.get(0)
                    : matches.get(pick(matches.stream().map(l -> l.line() + " " + l.name() + " (" + l.type() + ")")
                            .toList(), "Varianta"));
            List<Transit.RouteDirection> dirs = api.line(line.routeId());
            if (dirs.isEmpty()) {
                System.out.println("linia nu are trasee în API");
                continue;
            }
            Transit.RouteDirection dir = dirs
                    .get(pick(dirs.stream().map(d -> "spre " + d.headsign()).toList(), "Sensul"));
            if (dir.stops().isEmpty() || dir.shape().size() < 2) {
                System.out.println("sensul nu are stații sau traseu");
                continue;
            }
            int stop = pick(dir.stops().stream().map(Transit.Stop::name).toList(), "Stația");
            System.out.print("Câte minute mergi pe jos până la stație? [5]: ");
            String w = in.nextLine().trim();
            double walk = w.isEmpty() ? 5 : Double.parseDouble(w.replace(',', '.'));
            return new TrackerEngine.Selection(line, dir, stop, Math.round(walk * 60));
        }
    }

    private int pick(List<String> options, String what) {
        for (int i = 0; i < options.size(); i++) {
            System.out.printf("  %2d. %s%n", i + 1, options.get(i));
        }
        while (true) {
            System.out.print(what + " (1-" + options.size() + "): ");
            try {
                int n = Integer.parseInt(in.nextLine().trim());
                if (n >= 1 && n <= options.size()) {
                    return n - 1;
                }
            } catch (NumberFormatException ignored) {
            }
        }
    }
}
