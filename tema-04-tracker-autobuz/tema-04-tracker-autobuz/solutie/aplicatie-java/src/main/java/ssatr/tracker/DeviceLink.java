package ssatr.tracker;

import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.BiConsumer;

import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;

/**
 * Legătura MQTT cu plăcile.
 *
 *   placă -> aplicație  ssatr/STUDENT/devices/ID/events    "HELLO;ID;ts", "BOARDED;ID;ts"
 *   aplicație -> placă  ssatr/STUDENT/devices/ID/commands  "TRACK;...", "NOBUS;...", "IDLE", "ACK;...", "NACK"
 *
 * Plăcile se descoperă singure: fiecare publică HELLO la pornire și apoi
 * periodic. Mesajele primite nu se prelucrează pe thread-ul Paho: intră
 * într-o coadă, golită de un thread al aplicației (ca în temele anterioare).
 */
public class DeviceLink implements AutoCloseable {

    private final Config cfg;
    private final MqttClient client;
    private final BlockingQueue<String> inbox = new LinkedBlockingQueue<>();
    /** placa -> momentul ultimului mesaj primit de la ea */
    private final Map<String, Long> devices = new ConcurrentHashMap<>();
    private final BiConsumer<String, Long> onBoarded;
    private final java.util.function.Consumer<String> log;
    private Thread worker;

    /** onBoarded(deviceId, timestamp) este apelat pentru fiecare BOARDED. */
    public DeviceLink(Config cfg, BiConsumer<String, Long> onBoarded, java.util.function.Consumer<String> log)
            throws MqttException {
        this.log = log;
        this.cfg = cfg;
        this.onBoarded = onBoarded;
        String clientId = "tracker-" + cfg.student + "-" + System.currentTimeMillis();
        client = new MqttClient(cfg.mqttBroker, clientId, new MemoryPersistence());
    }

    public void start() throws MqttException {
        MqttConnectOptions o = new MqttConnectOptions();
        o.setCleanSession(true);
        o.setAutomaticReconnect(true);
        client.connect(o);
        // la reconectare automată, abonările se pierd cu cleanSession=true: le refacem
        client.setCallback(new org.eclipse.paho.client.mqttv3.MqttCallbackExtended() {
            @Override
            public void connectComplete(boolean reconnect, String uri) {
                if (reconnect) {
                    try {
                        subscribe();
                    } catch (MqttException e) {
                        log.accept("MQTT: reabonarea a eșuat: " + e.getMessage());
                    }
                }
            }

            @Override
            public void connectionLost(Throwable cause) {
                log.accept("MQTT: conexiune pierdută, reîncerc");
            }

            @Override
            public void messageArrived(String topic, MqttMessage message) {
            }

            @Override
            public void deliveryComplete(org.eclipse.paho.client.mqttv3.IMqttDeliveryToken token) {
            }
        });
        subscribe();
        log.accept("MQTT: conectat la " + cfg.mqttBroker + ", ascult " + cfg.eventsFilter());

        worker = new Thread(this::processInbox, "mqtt-inbox");
        worker.setDaemon(true);
        worker.start();
    }

    private void subscribe() throws MqttException {
        client.subscribe(cfg.eventsFilter(), 1, (topic, msg) -> inbox.put(new String(msg.getPayload())));
    }

    private void processInbox() {
        try {
            while (true) {
                handle(inbox.take());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void handle(String text) {
        String[] f = text.trim().split(";");
        if (f.length < 2) {
            log.accept("MQTT: mesaj necunoscut: " + text);
            return;
        }
        String device = f[1];
        long ts = f.length > 2 ? parseLong(f[2]) : System.currentTimeMillis();
        boolean isNew = devices.put(device, System.currentTimeMillis()) == null;
        if (isNew) {
            log.accept("placă nouă: " + device);
        }
        switch (f[0]) {
        case "HELLO":
            break;
        case "BOARDED":
            onBoarded.accept(device, ts);
            break;
        default:
            log.accept("MQTT: eveniment necunoscut: " + text);
        }
    }

    /** Trimite comanda tuturor plăcilor active; le uită pe cele care tac de mult. */
    public void broadcast(String command) {
        long now = System.currentTimeMillis();
        devices.entrySet().removeIf(e -> {
            boolean stale = now - e.getValue() > Config.DEVICE_STALE_MS;
            if (stale) {
                log.accept("placa " + e.getKey() + " nu mai răspunde");
            }
            return stale;
        });
        for (String d : devices.keySet()) {
            send(d, command);
        }
    }

    public void send(String device, String command) {
        try {
            MqttMessage m = new MqttMessage(command.getBytes());
            m.setQos(1);
            client.publish(cfg.commandsTopic(device), m);
        } catch (MqttException e) {
            log.accept("MQTT: publicarea către " + device + " a eșuat: " + e.getMessage());
        }
    }

    public java.util.Set<String> devices() {
        return devices.keySet();
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return System.currentTimeMillis();
        }
    }

    @Override
    public void close() {
        try {
            if (worker != null) {
                worker.interrupt();
            }
            if (client.isConnected()) {
                client.disconnect();
            }
            client.close();
        } catch (MqttException ignored) {
        }
    }
}
