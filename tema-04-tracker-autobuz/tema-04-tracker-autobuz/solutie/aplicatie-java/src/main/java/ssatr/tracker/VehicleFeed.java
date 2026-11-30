package ssatr.tracker;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;

/**
 * Consumatorul RabbitMQ. Își creează propria coadă temporară (exclusivă,
 * ștearsă la deconectare) legată de exchange-ul fanout cluj.vehicles, deci
 * primește toate pozițiile, independent de colegi. Nu folosește coada comună
 * ctp.cluj.vehicles, unde mesajele s-ar împărți între consumatori.
 */
public class VehicleFeed implements AutoCloseable {

    private final ObjectMapper json = new ObjectMapper();
    private Connection connection;
    private Channel channel;
    private volatile long received;

    public void start(Config cfg, Consumer<Transit.VehicleReport> sink, Consumer<String> log)
            throws IOException, TimeoutException {
        ConnectionFactory f = new ConnectionFactory();
        f.setHost(cfg.rabbitHost);
        f.setPort(cfg.rabbitPort);
        f.setUsername(cfg.rabbitUser);
        f.setPassword(cfg.rabbitPass);
        f.setAutomaticRecoveryEnabled(true); // refacere conexiune + coadă după o cădere de rețea
        connection = f.newConnection("tracker-" + cfg.student);
        channel = connection.createChannel();

        // exact ca pe server: fanout, nedurabil (altfel PRECONDITION_FAILED)
        channel.exchangeDeclare(Config.VEHICLES_EXCHANGE, "fanout");
        String queue = channel.queueDeclare().getQueue();
        channel.queueBind(queue, Config.VEHICLES_EXCHANGE, "");

        channel.basicConsume(queue, true, (tag, msg) -> {
            received++;
            try {
                Transit.VehicleReport r = Transit.parseVehicle(
                        json.readTree(new String(msg.getBody(), StandardCharsets.UTF_8)), Instant.now());
                if (r != null) {
                    sink.accept(r);
                }
            } catch (Exception e) {
                // un mesaj stricat nu trebuie să oprească consumatorul
                log.accept("mesaj RabbitMQ ignorat: " + e.getMessage());
            }
        }, tag -> log.accept("consumatorul RabbitMQ a fost anulat"));
        log.accept("RabbitMQ: coada " + queue + " legată de " + Config.VEHICLES_EXCHANGE);
    }

    /** Numărul total de mesaje primite (toate liniile), pentru afișare. */
    public long received() {
        return received;
    }

    @Override
    public void close() {
        try {
            if (channel != null && channel.isOpen()) {
                channel.close();
            }
            if (connection != null && connection.isOpen()) {
                connection.close();
            }
        } catch (Exception ignored) {
        }
    }
}
