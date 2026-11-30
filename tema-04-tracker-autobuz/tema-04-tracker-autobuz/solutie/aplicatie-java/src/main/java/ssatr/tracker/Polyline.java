package ssatr.tracker;

import java.util.List;

/**
 * Traseul unei linii ca linie poligonală, cu coordonatele trecute în metri
 * (proiecție echirectangulară locală, suficient de precisă la scara unui oraș).
 *
 * Operația principală este project(): pentru o poziție GPS dă distanța de-a
 * lungul traseului ("cât a parcurs vehiculul") și abaterea de la traseu.
 */
public class Polyline {

    private static final double EARTH_R = 6_371_000;

    /** Rezultatul proiecției: along = metri de la începutul traseului, offset = metri până la traseu. */
    public record Projection(double along, double offset) {
    }

    private final double refLat;
    private final double refLon;
    private final double cosRef;
    private final double[] xs;
    private final double[] ys;
    private final double[] cum;

    public Polyline(List<double[]> latLon) {
        if (latLon.size() < 2) {
            throw new IllegalArgumentException("traseul are mai puțin de 2 puncte");
        }
        refLat = latLon.get(0)[0];
        refLon = latLon.get(0)[1];
        cosRef = Math.cos(Math.toRadians(refLat));
        int n = latLon.size();
        xs = new double[n];
        ys = new double[n];
        cum = new double[n];
        for (int i = 0; i < n; i++) {
            xs[i] = x(latLon.get(i)[1]);
            ys[i] = y(latLon.get(i)[0]);
            if (i > 0) {
                cum[i] = cum[i - 1] + Math.hypot(xs[i] - xs[i - 1], ys[i] - ys[i - 1]);
            }
        }
    }

    public double length() {
        return cum[cum.length - 1];
    }

    private double x(double lon) {
        return Math.toRadians(lon - refLon) * EARTH_R * cosRef;
    }

    private double y(double lat) {
        return Math.toRadians(lat - refLat) * EARTH_R;
    }

    public Projection project(double lat, double lon) {
        return project(lat, lon, Double.NaN);
    }

    /**
     * Proiectează punctul pe traseu. Un traseu poate trece de două ori pe lângă
     * același loc (bucle, dus-întors pe aceeași stradă); atunci hint (along-ul
     * anterior al aceluiași vehicul, sau NaN) alege dintre segmentele apropiate
     * pe cel mai apropiat de poziția anterioară.
     */
    public Projection project(double lat, double lon, double hint) {
        double px = x(lon);
        double py = y(lat);
        double bestOff = Double.MAX_VALUE;
        double bestAlong = 0;
        double[] offs = new double[xs.length - 1];
        double[] alongs = new double[xs.length - 1];
        for (int i = 0; i < xs.length - 1; i++) {
            double dx = xs[i + 1] - xs[i];
            double dy = ys[i + 1] - ys[i];
            double len2 = dx * dx + dy * dy;
            double t = len2 == 0 ? 0 : ((px - xs[i]) * dx + (py - ys[i]) * dy) / len2;
            t = Math.max(0, Math.min(1, t));
            double cx = xs[i] + t * dx;
            double cy = ys[i] + t * dy;
            offs[i] = Math.hypot(px - cx, py - cy);
            alongs[i] = cum[i] + t * Math.sqrt(len2);
            if (offs[i] < bestOff) {
                bestOff = offs[i];
                bestAlong = alongs[i];
            }
        }
        if (!Double.isNaN(hint)) {
            // dintre segmentele aproape la fel de apropiate, cel mai apropiat de poziția anterioară
            double limit = Math.max(bestOff + 40, 60);
            double bestDelta = Double.MAX_VALUE;
            for (int i = 0; i < offs.length; i++) {
                if (offs[i] <= limit && Math.abs(alongs[i] - hint) < bestDelta) {
                    bestDelta = Math.abs(alongs[i] - hint);
                    bestOff = offs[i];
                    bestAlong = alongs[i];
                }
            }
        }
        return new Projection(bestAlong, bestOff);
    }
}
