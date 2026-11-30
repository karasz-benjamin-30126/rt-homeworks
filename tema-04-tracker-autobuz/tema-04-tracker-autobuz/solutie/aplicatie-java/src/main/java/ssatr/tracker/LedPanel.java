package ssatr.tracker;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.GradientPaint;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RadialGradientPaint;
import java.awt.RenderingHints;

import javax.swing.JPanel;

/**
 * LED-ul plăcii, simulat în interfață cu ACELEAȘI reguli ca în
 * esp32_tracker.ino (choose_pattern): tiparul se alege din slack, iar slack-ul
 * scade local între două evaluări, exact ca pe placă.
 *
 * Sub LED: starea în cuvinte, timpul până trebuie să pleci și autobuzul urmărit.
 */
public class LedPanel extends JPanel {

    /** segmente alternante aprins/stins, în ms, începând cu aprins (ca Pattern în .ino) */
    record Pattern(String name, String hint, Color color, int... seg) {
        int length() {
            int s = 0;
            for (int x : seg) {
                s += x;
            }
            return s;
        }

        boolean on(long t) {
            int len = length();
            if (len == 0) {
                return false;
            }
            t %= len;
            for (int i = 0; i < seg.length; i++) {
                if (t < seg[i]) {
                    return i % 2 == 0;
                }
                t -= seg[i];
            }
            return false;
        }
    }

    static final Color GRAY = new Color(0x8e8e93);
    static final Color GREEN = new Color(0x248a3d);
    static final Color BLUE = new Color(0x0a84ff);
    static final Color ORANGE = new Color(0xff9500);
    static final Color RED = new Color(0xff3b30);

    static final Pattern P_OFF = new Pattern("NICIO LINIE", "alege linia și stația", GRAY);
    static final Pattern P_NODATA = new Pattern("FĂRĂ AUTOBUZ", "aștept date sau un autobuz de prins", GRAY, 100,
            150, 100, 2650);
    static final Pattern P_FAR = new Pattern("DEPARTE", "mai ai timp", GREEN, 100, 1900);
    static final Pattern P_SOON = new Pattern("PREGĂTEȘTE-TE", "pleci în curând", BLUE, 500, 500);
    static final Pattern P_GO = new Pattern("PLEACĂ ACUM", "e timpul să ieși", ORANGE, 125, 125);
    static final Pattern P_LATE = new Pattern("GRĂBEȘTE-TE", "doar dacă alergi îl prinzi", RED, 1000, 0);
    static final Pattern P_CONFIRM = new Pattern("AI URCAT", "urcare confirmată", GREEN, 600, 300, 600, 300, 600,
            300);

    /** pragurile din config.h */
    static final long SLACK_FAR_S = 300;
    static final long SLACK_SOON_S = 120;
    static final long STALE_MS = 60_000;

    private TrackerEngine.Status status = new TrackerEngine.Status(TrackerEngine.Mode.IDLE, null, 0,
            java.util.List.of());
    private long statusAt = System.currentTimeMillis();
    private long confirmAt = -1;
    private String confirmedVehicle = "";

    public LedPanel() {
        setPreferredSize(new Dimension(300, 290));
        setBackground(new Color(0x1c1f22));
    }

    /** O evaluare nouă (pe EDT). */
    public void update(TrackerEngine.Status st) {
        status = st;
        statusAt = System.currentTimeMillis();
    }

    /** Urcarea confirmată: 3 impulsuri lungi, ca pe placă (pe EDT). */
    public void confirm(String vehicle) {
        confirmAt = System.currentTimeMillis();
        confirmedVehicle = vehicle;
    }

    /** slack-ul curent, cu timpul scurs de la evaluare scăzut local */
    long slackNow(long now) {
        return status.slackSeconds() - (now - statusAt) / 1000;
    }

    Pattern pattern(long now) {
        if (confirmAt >= 0 && now - confirmAt < P_CONFIRM.length()) {
            return P_CONFIRM;
        }
        switch (status.mode()) {
        case IDLE:
            return P_OFF;
        case NO_BUS:
            return P_NODATA;
        default:
            if (now - statusAt > STALE_MS) {
                return P_NODATA;
            }
            long s = slackNow(now);
            if (s > SLACK_FAR_S) {
                return P_FAR;
            }
            if (s > SLACK_SOON_S) {
                return P_SOON;
            }
            if (s > 0) {
                return P_GO;
            }
            return P_LATE;
        }
    }

    @Override
    protected void paintComponent(Graphics g0) {
        super.paintComponent(g0);
        Graphics2D g = (Graphics2D) g0;
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        int w = getWidth();
        long now = System.currentTimeMillis();
        Pattern p = pattern(now);
        long ref = p == P_CONFIRM ? confirmAt : 0;
        boolean on = p.on(now - ref);

        // placa, cu LED-ul albastru (ca pe ESP32-C3 Super Mini)
        int bw = 120;
        int bh = 90;
        int bx = w / 2 - bw / 2;
        int by = 18;
        g.setPaint(new GradientPaint(bx, by, new Color(0x2c3e50), bx, by + bh, new Color(0x1a252f)));
        g.fillRoundRect(bx, by, bw, bh, 14, 14);
        g.setColor(new Color(0xb0b0b0));
        g.fillRoundRect(bx + bw / 2 - 16, by - 6, 32, 14, 4, 4); // conectorul USB-C
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 10));
        g.setColor(new Color(0x9aa5b1));
        g.drawString("ESP32-C3", bx + 10, by + bh - 10);
        g.drawString("BOOT", bx + bw - 40, by + bh - 10);

        int cx = bx + bw / 2;
        int cy = by + 44;
        int r = 16;
        if (on) {
            g.setPaint(new RadialGradientPaint(cx, cy, 70, new float[] { 0f, 1f },
                    new Color[] { new Color(80, 160, 255, 170), new Color(80, 160, 255, 0) }));
            g.fillOval(cx - 70, cy - 70, 140, 140);
            g.setColor(new Color(0x64b5ff));
        } else {
            g.setColor(new Color(0x1d3557));
        }
        g.fillOval(cx - r, cy - r, 2 * r, 2 * r);
        g.setColor(new Color(0, 0, 0, 120));
        g.drawOval(cx - r, cy - r, 2 * r, 2 * r);

        // starea
        g.setColor(p.color());
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 26));
        center(g, p.name(), w / 2, 150);
        g.setColor(new Color(0xc8c8c8));
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 13));
        center(g, p.hint(), w / 2, 174);

        // detalii
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 15));
        g.setColor(Color.WHITE);
        if (p == P_CONFIRM) {
            center(g, "vehiculul " + confirmedVehicle, w / 2, 210);
        } else if (status.mode() == TrackerEngine.Mode.TRACK && status.target() != null) {
            long slack = slackNow(now);
            long eta = status.target().etaSeconds() - (now - statusAt) / 1000;
            g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 30));
            center(g, slack > 0 ? "pleci în " + mmss(slack) : "pleacă imediat", w / 2, 212);
            g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 14));
            g.setColor(new Color(0xc8c8c8));
            center(g, "autobuzul " + status.target().label() + " ajunge în ~" + mmss(Math.max(0, eta)) + " ("
                    + status.target().distanceMeters() + " m)", w / 2, 244);
            center(g, "mers pe jos: " + mmss(status.walkSeconds()), w / 2, 266);
        }
        g.setFont(new Font(Font.SANS_SERIF, Font.ITALIC, 11));
        g.setColor(new Color(0x7a7a7a));
        center(g, "simulare: aceleași reguli ca LED-ul plăcii", w / 2, getHeight() - 10);
    }

    static String mmss(long s) {
        return String.format("%d:%02d", s / 60, s % 60);
    }

    private static void center(Graphics2D g, String text, int cx, int cy) {
        FontMetrics fm = g.getFontMetrics();
        g.drawString(text, cx - fm.stringWidth(text) / 2, cy + (fm.getAscent() - fm.getDescent()) / 2);
    }
}
