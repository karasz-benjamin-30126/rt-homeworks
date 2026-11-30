package ssatr.tracker;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.nio.file.Path;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import javax.swing.BorderFactory;
import javax.swing.DefaultListCellRenderer;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JSplitPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.Timer;
import javax.swing.UIManager;
import javax.swing.table.DefaultTableModel;

/**
 * Interfața grafică a trackerului de autobuz (în stilul dashboard-ului de la
 * tema 03).
 *
 * Rulare: mvn -q compile exec:java
 *
 *   stânga   alegerea liniei, sensului, stației și a timpului de mers pe jos;
 *            LED-ul plăcii, simulat cu aceleași reguli; plăcile conectate
 *   centru   harta liniei: traseul, stațiile, vehiculele în timp real
 *   jos      autobuzele care se apropie (ETA) și jurnalul
 *
 * Logica (REST, RabbitMQ, MQTT, ETA) este în TrackerService, aceeași ca la
 * varianta de consolă. Toate actualizările interfeței se fac pe EDT.
 */
public class TrackerGui implements TrackerService.Listener {

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final TrackerService service;

    private final JComboBox<Transit.Line> lineBox = new JComboBox<>();
    private final JComboBox<Transit.RouteDirection> dirBox = new JComboBox<>();
    private final JComboBox<Transit.Stop> stopBox = new JComboBox<>();
    private final JSpinner walkSpinner = new JSpinner(new SpinnerNumberModel(5.0, 0.5, 60.0, 0.5));
    private final JButton trackButton = new JButton("Urmărește");
    private final JButton stopButton = new JButton("Oprește");
    private final JButton boardButton = new JButton("Am urcat (fără placă)");
    private final JLabel selectionLabel = new JLabel(" ");
    private final JLabel devicesLabel = new JLabel(" ");
    private final JLabel feedLabel = new JLabel(" ");
    private final LedPanel led = new LedPanel();
    private final MapPanel map = new MapPanel();
    private final DefaultTableModel approachModel = new DefaultTableModel(
            new Object[] { "Vehicul", "Ajunge în", "Distanță", "Poziție veche de", "" }, 0) {
        @Override
        public boolean isCellEditable(int r, int c) {
            return false;
        }
    };
    private final JTextArea log = new JTextArea(8, 50);

    public TrackerGui(TrackerService service) {
        this.service = service;
    }

    public static void main(String[] args) throws Exception {
        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
        } catch (Exception ignored) {
        }
        Config cfg = Config.load(Path.of("config.properties"));
        TrackerService service = new TrackerService(cfg);
        TrackerGui gui = new TrackerGui(service);
        service.addListener(gui);
        SwingUtilities.invokeAndWait(gui::createWindow);
        try {
            service.start();
        } catch (Exception e) {
            SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(null,
                    "Nu mă pot conecta: " + e.getMessage() + "\nVerificați config.properties.", "Tracker autobuz",
                    JOptionPane.ERROR_MESSAGE));
            return;
        }
        SwingUtilities.invokeLater(gui::fillLines);
    }

    // ---------------------------------------------------------------- fereastra

    private void createWindow() {
        JFrame frame = new JFrame("Tracker autobuz – " + service.cfg.student);
        frame.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);

        // stânga: alegere + LED + plăci
        JPanel form = new JPanel(new GridBagLayout());
        form.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));
        GridBagConstraints c = new GridBagConstraints();
        c.gridx = 0;
        c.fill = GridBagConstraints.HORIZONTAL;
        c.weightx = 1;
        c.insets = new Insets(2, 0, 2, 0);

        lineBox.setRenderer(renderer(o -> {
            Transit.Line l = (Transit.Line) o;
            return l.line() + "  –  " + l.name();
        }));
        dirBox.setRenderer(renderer(o -> "spre " + ((Transit.RouteDirection) o).headsign()));
        stopBox.setRenderer(renderer(o -> {
            Transit.Stop s = (Transit.Stop) o;
            int i = currentStops().indexOf(s);
            return (i + 1) + ". " + s.name();
        }));
        for (JComboBox<?> b : List.of(lineBox, dirBox, stopBox)) {
            b.setPrototypeDisplayValue(null);
            b.setPreferredSize(new Dimension(280, 26));
            b.setMaximumRowCount(20);
        }
        lineBox.addActionListener(e -> loadDirections());
        dirBox.addActionListener(e -> fillStops());

        form.add(title("Ce urmărești"), c);
        form.add(new JLabel("Linia"), c);
        form.add(lineBox, c);
        form.add(new JLabel("Sensul"), c);
        form.add(dirBox, c);
        form.add(new JLabel("Stația ta"), c);
        form.add(stopBox, c);
        form.add(new JLabel("Mers pe jos până la stație (minute)"), c);
        form.add(walkSpinner, c);
        walkSpinner.addChangeListener(e -> {
            if (service.engine.selection() != null) {
                service.engine.setWalk(walkSeconds());
                selectionLabel.setText(html(service.engine.selection().toString()));
            }
        });

        JPanel buttons = new JPanel(new java.awt.GridLayout(1, 2, 6, 0));
        buttons.add(trackButton);
        buttons.add(stopButton);
        c.insets = new Insets(10, 0, 2, 0);
        form.add(buttons, c);
        c.insets = new Insets(2, 0, 2, 0);
        form.add(boardButton, c);
        selectionLabel.setForeground(new Color(0x3a3a3c));
        form.add(selectionLabel, c);

        trackButton.addActionListener(e -> track());
        stopButton.addActionListener(e -> {
            service.select(null);
            map.setSelection(null);
            selectionLabel.setText(" ");
        });
        boardButton.addActionListener(e -> service.boardedFromUi());
        trackButton.setEnabled(false);

        c.insets = new Insets(14, 0, 4, 0);
        form.add(title("LED-ul plăcii"), c);
        c.insets = new Insets(2, 0, 2, 0);
        form.add(led, c);

        c.insets = new Insets(14, 0, 4, 0);
        form.add(title("Conexiuni"), c);
        c.insets = new Insets(2, 0, 2, 0);
        form.add(devicesLabel, c);
        form.add(feedLabel, c);
        c.weighty = 1;
        form.add(new JPanel(), c); // umple spațiul rămas

        JScrollPane formScroll = new JScrollPane(form);
        formScroll.setBorder(BorderFactory.createMatteBorder(0, 0, 0, 1, new Color(0xd1d1d6)));
        formScroll.setPreferredSize(new Dimension(330, 700));

        // jos: tabelul și jurnalul
        JTable table = new JTable(approachModel);
        table.setRowHeight(22);
        table.getColumnModel().getColumn(4).setPreferredWidth(140);
        JScrollPane tableScroll = new JScrollPane(table);
        tableScroll.setBorder(BorderFactory.createTitledBorder("Autobuzele care se apropie de stația ta"));

        log.setEditable(false);
        log.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        JScrollPane logScroll = new JScrollPane(log);
        logScroll.setBorder(BorderFactory.createTitledBorder("Jurnal"));

        JSplitPane bottom = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, tableScroll, logScroll);
        bottom.setResizeWeight(0.5);
        bottom.setPreferredSize(new Dimension(900, 210));

        JSplitPane right = new JSplitPane(JSplitPane.VERTICAL_SPLIT, map, bottom);
        right.setResizeWeight(1);

        frame.add(formScroll, BorderLayout.WEST);
        frame.add(right, BorderLayout.CENTER);
        frame.setSize(1300, 860);
        frame.setLocationRelativeTo(null);
        frame.setVisible(true);

        // ceasul interfeței: LED-ul la 50 ms (ca taskul LED al plăcii), harta și conexiunile la 1 s
        new Timer(50, e -> led.repaint()).start();
        new Timer(1000, e -> refreshSlow()).start();

        log("pornesc: citesc liniile, mă conectez la RabbitMQ și MQTT...");
    }

    private static JLabel title(String text) {
        JLabel l = new JLabel(text);
        l.setFont(l.getFont().deriveFont(Font.BOLD, 14f));
        return l;
    }

    private interface Text {
        String of(Object o);
    }

    private static DefaultListCellRenderer renderer(Text text) {
        return new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean sel,
                    boolean focus) {
                super.getListCellRendererComponent(list, value, index, sel, focus);
                setText(value == null ? "" : text.of(value));
                return this;
            }
        };
    }

    private static String html(String s) {
        return "<html><body style='width:240px'>" + s + "</body></html>";
    }

    // ---------------------------------------------------------------- alegerea

    /** Liniile, sortate după număr (1, 3, 4, ..., 24B, ..., M26). */
    private void fillLines() {
        List<Transit.Line> lines = new ArrayList<>(service.lines());
        lines.sort(Comparator.comparing((Transit.Line l) -> l.line().replaceAll("\\d", "").isEmpty() ? 0 : 1)
                .thenComparingInt(l -> leadingNumber(l.line())).thenComparing(Transit.Line::line));
        for (Transit.Line l : lines) {
            lineBox.addItem(l);
        }
        log(lines.size() + " linii; alege linia, sensul și stația");
    }

    private static int leadingNumber(String s) {
        String digits = s.replaceAll("^\\D*(\\d*).*$", "$1");
        return digits.isEmpty() ? 9999 : Integer.parseInt(digits);
    }

    /** Traseele liniei alese, citite din API în fundal (nu pe EDT). */
    private void loadDirections() {
        Transit.Line line = (Transit.Line) lineBox.getSelectedItem();
        dirBox.removeAllItems();
        stopBox.removeAllItems();
        trackButton.setEnabled(false);
        if (line == null) {
            return;
        }
        new SwingWorker<List<Transit.RouteDirection>, Void>() {
            @Override
            protected List<Transit.RouteDirection> doInBackground() throws Exception {
                return service.directions(line.routeId());
            }

            @Override
            protected void done() {
                if (lineBox.getSelectedItem() != line) {
                    return; // între timp s-a ales altă linie
                }
                try {
                    for (Transit.RouteDirection d : get()) {
                        if (d.shape().size() >= 2 && !d.stops().isEmpty()) {
                            dirBox.addItem(d);
                        }
                    }
                    if (dirBox.getItemCount() == 0) {
                        log("linia " + line.line() + " nu are trasee cu stații în API");
                    }
                } catch (Exception e) {
                    log("nu pot citi traseul liniei " + line.line() + ": " + e.getMessage());
                }
            }
        }.execute();
    }

    private List<Transit.Stop> currentStops() {
        Transit.RouteDirection d = (Transit.RouteDirection) dirBox.getSelectedItem();
        return d == null ? List.of() : d.stops();
    }

    private void fillStops() {
        stopBox.removeAllItems();
        for (Transit.Stop s : currentStops()) {
            stopBox.addItem(s);
        }
        trackButton.setEnabled(stopBox.getItemCount() > 0);
    }

    private long walkSeconds() {
        return Math.round(((Number) walkSpinner.getValue()).doubleValue() * 60);
    }

    private void track() {
        Transit.Line line = (Transit.Line) lineBox.getSelectedItem();
        Transit.RouteDirection dir = (Transit.RouteDirection) dirBox.getSelectedItem();
        int stop = stopBox.getSelectedIndex();
        if (line == null || dir == null || stop < 0) {
            return;
        }
        TrackerEngine.Selection s = new TrackerEngine.Selection(line, dir, stop, walkSeconds());
        map.setSelection(s);
        selectionLabel.setText(html(s.toString()));
        approachModel.setRowCount(0);
        service.select(s);
        log("pozițiile autobuzelor se adună în ~1 minut după pornire");
    }

    // ---------------------------------------------------------------- actualizări

    private void refreshSlow() {
        if (service.lines() == null) {
            return; // încă pornește
        }
        if (service.engine.selection() != null) {
            map.setVehicles(service.engine.vehicles(), service.lastStatus());
        }
        var devices = service.devices();
        devicesLabel.setText(devices.isEmpty() ? "plăci: niciuna (așteptăm HELLO, cel mult 30 s)"
                : "plăci: " + String.join(", ", devices));
        devicesLabel.setForeground(devices.isEmpty() ? new Color(0xd70015) : new Color(0x248a3d));
        feedLabel.setText("RabbitMQ: " + service.rabbitMessages() + " poziții primite");
    }

    @Override
    public void onStatus(TrackerEngine.Status st) {
        SwingUtilities.invokeLater(() -> {
            led.update(st);
            approachModel.setRowCount(0);
            for (TrackerEngine.Approach a : st.approaching()) {
                boolean target = st.target() != null && a.label().equals(st.target().label());
                boolean late = a.etaSeconds() + TrackerEngine.CATCH_MARGIN_S < st.walkSeconds();
                approachModel.addRow(new Object[] { a.label(), LedPanel.mmss(a.etaSeconds()),
                        a.distanceMeters() + " m", a.ageSeconds() + " s",
                        target ? "← de prins" : late ? "prea aproape" : "" });
            }
        });
    }

    @Override
    public void onLog(String text) {
        SwingUtilities.invokeLater(() -> log(text));
    }

    @Override
    public void onBoarded(String source, String vehicle, TrackerEngine.Selection sel, long latencyMs) {
        SwingUtilities.invokeLater(() -> {
            led.confirm(vehicle);
            map.setSelection(null);
            selectionLabel.setText(" ");
            approachModel.setRowCount(0);
            log(String.format("AI URCAT în linia %s (vehiculul %s), stația %s. Confirmat de %s, latență %d ms",
                    sel.line.line(), vehicle, sel.stop().name(), source, latencyMs));
        });
    }

    private void log(String text) {
        log.append(LocalTime.now().format(CLOCK) + "  " + text + "\n");
        log.setCaretPosition(log.getDocument().getLength());
    }
}
