package com.payshield.e2e;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * The REAL simulator (the jar the reactor built before this module: simulator precedes app in the parent POM), run as a
 * child process. It signs, delays, duplicates and reorders webhooks exactly as in a demo, so these tests exercise the
 * wire contract (JSON shape, HMAC vector, headers, timeouts) instead of hand-written WireMock stubs.
 * Test-only secrets: the same values application-test.yml gives the app.
 */
final class RealSimulator implements AutoCloseable {
    static final String API_KEY = "test-sim-api-key-000000000000000000";
    static final String WEBHOOK_SECRET = "whsec_test_primary_00000000000000000";
    private static final Path JAR = Path.of("..", "simulator", "target", "simulator-0.1.0-SNAPSHOT-exec.jar");
    private static final Path LOG = Path.of("target", "simulator-e2e.log");

    final int port;
    private final Process process;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    private RealSimulator(int port, Process process) { this.port = port; this.process = process; }

    /** Skips (never fails) when the simulator jar was not built, e.g. a lone {@code -pl app} run without {@code -am simulator}. */
    static RealSimulator start(int port, String webhookUrl) throws IOException, InterruptedException {
        assumeTrue(Files.isRegularFile(JAR), "real simulator jar not built: run the full reactor (./mvnw verify)");
        String java = ProcessHandle.current().info().command().orElse("java");               // the toolchain JDK running these tests
        var process = new ProcessBuilder(List.of(java, "-Xmx256m", "-jar", JAR.toString(),
                "--server.port=" + port, "--sim.api-key=" + API_KEY, "--sim.admin-token=test-sim-admin-token-0000000000000000",
                "--sim.webhook-url=" + webhookUrl, "--sim.webhook-secret=" + WEBHOOK_SECRET,
                "--sim.seed=42", "--sim.delay-scale=0.2", "--sim.chaos-horizon=0s"))
            .redirectErrorStream(true).redirectOutput(LOG.toFile()).start();
        var sim = new RealSimulator(port, process);
        Runtime.getRuntime().addShutdownHook(new Thread(sim::close));
        sim.awaitHealthy(Duration.ofSeconds(90));
        return sim;
    }

    static int freePort() throws IOException {
        try (var s = new ServerSocket(0)) { s.setReuseAddress(true); return s.getLocalPort(); }
    }

    /** The provider's own record of a payment (status + recovery), straight from its API. */
    String lookup(String merchantReference) throws IOException, InterruptedException {
        var res = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/sim/v1/payments/" + merchantReference))
            .header("Authorization", "Bearer " + API_KEY).timeout(Duration.ofSeconds(3)).build(), HttpResponse.BodyHandlers.ofString());
        return res.statusCode() == 200 ? res.body() : "HTTP " + res.statusCode();
    }

    private void awaitHealthy(Duration within) throws IOException, InterruptedException {
        var deadline = Instant.now().plus(within);
        while (Instant.now().isBefore(deadline)) {
            if (!process.isAlive()) throw new IllegalStateException("simulator exited early:\n" + logTail());
            try {
                var res = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/health"))
                    .timeout(Duration.ofSeconds(2)).build(), HttpResponse.BodyHandlers.ofString());
                if (res.statusCode() == 200 && res.body().contains("UP")) return;
            } catch (IOException e) { /* not listening yet */ }
            Thread.sleep(250);
        }
        close();
        throw new IllegalStateException("simulator not healthy within " + within + ":\n" + logTail());
    }

    String logTail() {
        try {
            var lines = Files.readAllLines(LOG);
            return String.join("\n", lines.subList(Math.max(0, lines.size() - 30), lines.size()));
        } catch (IOException e) { return "(no simulator log)"; }
    }

    @Override public void close() {
        if (!process.isAlive()) return;
        process.destroy();
        try { if (!process.waitFor(10, TimeUnit.SECONDS)) process.destroyForcibly(); }
        catch (InterruptedException e) { process.destroyForcibly(); Thread.currentThread().interrupt(); }
    }
}
