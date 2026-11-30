package ssatr.tracker;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Path2D;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import javax.swing.JPanel;

/**
 * Harta liniei urmărite, desenată fără hărți externe: traseul sensului ales,
 * stațiile (cea aleasă evidențiată) și vehiculele de pe linie, după ultima
 * poziție primită din RabbitMQ.
 *
 * Culori: portocaliu = autobuzul de prins, albastru = se apropie de stație,
 * gri = pe linie, dar nu se apropie (a trecut de stație, prea departe de traseu
 * sau fără sens de mers confirmat).
 */
public class MapPanel extends JPanel {

    private static final Color BG = new Color(0xf2f2f7);
    private static final Color ROUTE = new Color(0x5e5ce6);
    private static final Color ROUTE_DONE = new Color(0xc7c7cc);
    private static final Color STOP = new Color(0xffffff);
    private static final Color MY_STOP = new Color(0xff3b30);
    private static final Color TARGET = new Color(0xff9500);
    private static final Color APPROACH = new Color(0x0a84ff);
    private static final Color OTHER = new Color(0x8e8e93);

    private TrackerEngine.Selection selection;
    private List<TrackerEngine.VehicleDot> vehicles = List.of();
    private String target;
    private Set<String> approaching = new HashSet<>();

    // proiecția curentă (lat/lon -> pixeli)
    private double minLat;
    private double minLon;
    private double scale;
    private double cosLat;
    private int offX;
    private int offY;
    private int mapH;

    public MapPanel() {
        setPreferredSize(new Dimension(720, 520));
        setBackground(BG);
    }

    public void setSelection(TrackerEngine.Selection s) {
        selection = s;
        vehicles = List.of();
        repaint();
    }

    public void setVehicles(List<TrackerEngine.VehicleDot> v, TrackerEngine.Status st) {
        vehicles = v;
        target = st.target() != null ? st.target().label() : null;
        approaching = new HashSet<>();
        for (TrackerEngine.Approach a : st.approaching()) {
            approaching.add(a.label());
        }
        repaint();
    }

    private void fit(List<double[]> shape) {
        double maxLat = -90;
        double maxLon = -180;
        minLat = 90;
        minLon = 180;
        for (double[] p : shape) {
            minLat = Math.min(minLat, p[0]);
            maxLat = Math.max(maxLat, p[0]);
            minLon = Math.min(minLon, p[1]);
            maxLon = Math.max(maxLon, p[1]);
        }
        cosLat = Math.cos(Math.toRadians((minLat + maxLat) / 2));
        int pad = 50;
        double wDeg = Math.max((maxLon - minLon) * cosLat, 1e-6);
        double hDeg = Math.max(maxLat - minLat, 1e-6);
        int w = getWidth() - 2 * pad;
        int h = getHeight() - 2 * pad - 30; // loc pentru legendă
        scale = Math.min(w / wDeg, h / hDeg);
        offX = pad + (int) ((w - wDeg * scale) / 2);
        offY = pad + (int) ((h - hDeg * scale) / 2);
        mapH = (int) (hDeg * scale);
    }

    private double px(double lon) {
        return offX + (lon - minLon) * cosLat * scale;
    }

    private double py(double lat) {
        return offY + mapH - (lat - minLat) * scale;
    }

    @Override
    protected void paintComponent(Graphics g0) {
        super.paintComponent(g0);
        Graphics2D g = (Graphics2D) g0;
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

        if (selection == null) {
            g.setColor(OTHER);
            g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 18));
            center(g, "Alege linia, sensul și stația, apoi apasă Urmărește", getWidth() / 2, getHeight() / 2);
            return;
        }
        List<double[]> shape = selection.direction.shape();
        fit(shape);

        // traseul: partea de după stația aleasă, mai pal (along = metri parcurși de la capăt)
        Path2D before = new Path2D.Double();
        Path2D after = new Path2D.Double();
        boolean crossed = false;
        double[] prev = null;
        double along = 0;
        for (double[] p : shape) {
            if (prev != null) {
                double dy = Math.toRadians(p[0] - prev[0]) * 6_371_000;
                double dx = Math.toRadians(p[1] - prev[1]) * 6_371_000 * cosLat;
                along += Math.hypot(dx, dy);
            }
            Path2D path = crossed ? after : before;
            if (prev == null) {
                before.moveTo(px(p[1]), py(p[0]));
            } else {
                path.lineTo(px(p[1]), py(p[0]));
                if (!crossed && along >= selection.stopAlong) {
                    crossed = true;
                    after.moveTo(px(p[1]), py(p[0]));
                }
            }
            prev = p;
        }
        g.setStroke(new BasicStroke(6, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.setColor(ROUTE_DONE);
        g.draw(after);
        g.setColor(ROUTE);
        g.draw(before);

        // capetele
        double[] first = shape.get(0);
        double[] last = shape.get(shape.size() - 1);
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12));
        g.setColor(ROUTE);
        // sub punct: deasupra stau etichetele vehiculelor
        tag(g, "START", px(first[1]), py(first[0]) + 26);
        tag(g, "capăt: " + selection.direction.headsign(), px(last[1]), py(last[0]) + 26);

        // stațiile
        g.setStroke(new BasicStroke(2));
        List<Transit.Stop> stops = selection.direction.stops();
        for (int i = 0; i < stops.size(); i++) {
            Transit.Stop s = stops.get(i);
            int x = (int) px(s.lon());
            int y = (int) py(s.lat());
            if (i == selection.stopIndex) {
                continue;
            }
            g.setColor(STOP);
            g.fillOval(x - 5, y - 5, 10, 10);
            g.setColor(ROUTE);
            g.drawOval(x - 5, y - 5, 10, 10);
        }
        Transit.Stop my = selection.stop();
        int mx = (int) px(my.lon());
        int my2 = (int) py(my.lat());
        g.setColor(new Color(255, 59, 48, 60));
        g.fillOval(mx - 18, my2 - 18, 36, 36);
        g.setColor(MY_STOP);
        g.fillOval(mx - 9, my2 - 9, 18, 18);
        g.setColor(Color.WHITE);
        g.fillOval(mx - 4, my2 - 4, 8, 8);
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 13));
        g.setColor(MY_STOP);
        tag(g, "stația ta: " + my.name(), mx, my2 + 30);

        // vehiculele: întâi cele gri, apoi cele care se apropie, ultimul cel de prins
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 11));
        for (int pass = 0; pass < 3; pass++) {
            for (TrackerEngine.VehicleDot v : vehicles) {
                boolean isTarget = v.label().equals(target);
                boolean isApproach = approaching.contains(v.label());
                int kind = isTarget ? 2 : isApproach ? 1 : 0;
                if (kind != pass) {
                    continue;
                }
                Color c = kind == 2 ? TARGET : kind == 1 ? APPROACH : OTHER;
                int x = (int) px(v.lon());
                int y = (int) py(v.lat());
                int r = kind == 2 ? 11 : 8;
                g.setColor(Color.WHITE);
                g.fillOval(x - r - 2, y - r - 2, 2 * r + 4, 2 * r + 4);
                g.setColor(c);
                g.fillOval(x - r, y - r, 2 * r, 2 * r);
                g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 11));
                g.setColor(c.darker());
                tag(g, v.label(), x, y - r - 9);
            }
        }

        legend(g);
    }

    private void legend(Graphics2D g) {
        int y = getHeight() - 22;
        int x = 20;
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
        x = legendItem(g, x, y, TARGET, "autobuzul de prins");
        x = legendItem(g, x, y, APPROACH, "se apropie");
        x = legendItem(g, x, y, OTHER, "pe linie, nu vine spre tine");
        x = legendItem(g, x, y, MY_STOP, "stația ta");
        g.setColor(OTHER);
        g.drawString("linia " + selection.line.line() + " · " + vehicles.size() + " vehicule văzute", x + 10, y + 5);
    }

    private static int legendItem(Graphics2D g, int x, int y, Color c, String text) {
        g.setColor(c);
        g.fillOval(x, y - 5, 12, 12);
        g.setColor(new Color(0x3a3a3c));
        g.drawString(text, x + 17, y + 5);
        return x + 17 + g.getFontMetrics().stringWidth(text) + 22;
    }

    /** Text centrat pe un fundal alb, ca să se citească peste traseu. */
    private static void tag(Graphics2D g, String text, double cx, double cy) {
        FontMetrics fm = g.getFontMetrics();
        int w = fm.stringWidth(text);
        int x = (int) cx - w / 2;
        int y = (int) cy;
        Color c = g.getColor();
        g.setColor(new Color(255, 255, 255, 220));
        g.fillRoundRect(x - 4, y - fm.getAscent(), w + 8, fm.getHeight(), 8, 8);
        g.setColor(c);
        g.drawString(text, x, y);
    }

    private static void center(Graphics2D g, String text, int cx, int cy) {
        FontMetrics fm = g.getFontMetrics();
        g.drawString(text, cx - fm.stringWidth(text) / 2, cy + (fm.getAscent() - fm.getDescent()) / 2);
    }
}
