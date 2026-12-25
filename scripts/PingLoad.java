import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * How many rider pings per second the server takes. Each of the parallel clients sends as fast as it is answered.
 *
 *   java scripts/PingLoad.java http://localhost:8080 [clients] [seconds]
 */
public class PingLoad {
    public static void main(String[] args) throws Exception {
        String base = args[0];
        int clients = args.length > 1 ? Integer.parseInt(args[1]) : 64;
        int seconds = args.length > 2 ? Integer.parseInt(args[2]) : 20;
        HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

        String actors = send(http, base + "/api/eval/actors", null,
                "{\"riders\":500,\"restaurants\":0,\"customers\":0,\"near\":{\"lat\":-20,\"lng\":-120}}").body();
        List<String[]> riders = new ArrayList<>();
        var found = Pattern.compile("\"id\":\"([^\"]+)\",\"token\":\"([^\"]+)\"").matcher(actors);
        while (found.find()) riders.add(new String[] {found.group(1), found.group(2)});

        long end = System.nanoTime() + seconds * 1_000_000_000L;
        AtomicInteger failed = new AtomicInteger();
        List<List<Long>> times = new ArrayList<>();
        List<Thread> threads = new ArrayList<>();
        for (int c = 0; c < clients; c++) {
            List<Long> mine = new ArrayList<>();
            times.add(mine);
            threads.add(Thread.startVirtualThread(() -> {
                while (System.nanoTime() < end) {
                    String[] rider = riders.get(ThreadLocalRandom.current().nextInt(riders.size()));
                    String at = "{\"lat\":" + (-20 + Math.random() / 10) + ",\"lng\":" + (-120 + Math.random() / 10) + "}";
                    long start = System.nanoTime();
                    try {
                        if (send(http, base + "/api/riders/" + rider[0] + "/location", rider[1], at).statusCode() != 200) {
                            failed.incrementAndGet();
                        }
                    } catch (Exception e) {
                        failed.incrementAndGet();
                    }
                    mine.add(System.nanoTime() - start);
                }
            }));
        }
        for (Thread t : threads) t.join();
        long[] all = times.stream().flatMap(List::stream).mapToLong(Long::longValue).sorted().toArray();
        System.out.printf("%d pings/s, p50 %.1f ms, p99 %.1f ms, failed %d%n", all.length / seconds,
                all[all.length / 2] / 1e6, all[(int) (all.length * 0.99)] / 1e6, failed.get());
    }

    private static HttpResponse<String> send(HttpClient http, String url, String token, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (token != null) request.header("Authorization", "Bearer " + token);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
