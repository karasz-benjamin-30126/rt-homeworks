package ssatr.tracker;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Clientul API-ului REST: liniile și traseul unei linii. Sunt date statice,
 * deci se citesc o singură dată (la alegerea liniei), nu periodic.
 */
public class TransitApi {

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectMapper json = new ObjectMapper();
    private final String baseUrl;
    private final String apiKey;

    public TransitApi(String baseUrl, String apiKey) {
        this.baseUrl = baseUrl;
        this.apiKey = apiKey;
    }

    public List<Transit.Line> lines() throws IOException, InterruptedException {
        return Transit.parseLines(get("/api/lines"));
    }

    public List<Transit.RouteDirection> line(int routeId) throws IOException, InterruptedException {
        return Transit.parseLine(get("/api/line?route_id=" + routeId));
    }

    /** GET cu cheia în X-API-Key; la 502/503 (sursă indisponibilă) reîncearcă de câteva ori. */
    private JsonNode get(String path) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + path)).header("X-API-Key", apiKey)
                .timeout(Duration.ofSeconds(20)).GET().build();
        for (int attempt = 1;; attempt++) {
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            int code = resp.statusCode();
            if (code == 200) {
                return json.readTree(resp.body());
            }
            if ((code == 502 || code == 503) && attempt < 4) {
                System.out.println("API " + path + ": " + code + ", reîncerc în 3 s");
                Thread.sleep(3000);
                continue;
            }
            String hint = code == 401 ? " (cheia API lipsește sau e greșită)" : "";
            throw new IOException("API " + path + ": HTTP " + code + hint + ": " + resp.body());
        }
    }
}
