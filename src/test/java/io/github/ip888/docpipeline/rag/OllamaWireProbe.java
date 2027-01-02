package io.github.ip888.docpipeline.rag;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Disposable loopback probe; successful responses originate only from real Ollama.
 * No bodies, credentials or document text logged. The gate measures client HTTP
 * lifetimes, not physical provider concurrency. */
final class OllamaWireProbe implements AutoCloseable {
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final Set<String> INFERENCE = Set.of("/api/chat", "/api/embed", "/api/embeddings");
    private static final Set<String> METADATA = Set.of("/api/tags", "/api/show", "/api/version");
    private final HttpServer server;
    private final ExecutorService executor = Executors.newFixedThreadPool(4);
    private final HttpClient upstream = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private volatile Wave wave;

    OllamaWireProbe() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        server.createContext("/", this::handle);
        server.setExecutor(executor);
        server.start();
    }

    URI endpoint() { return URI.create("http://127.0.0.1:" + server.getAddress().getPort()); }

    Wave arm(int expected, boolean reject) {
        if (wave != null) throw new IllegalStateException("previous wave not cleared");
        Wave next = new Wave(expected, reject);
        wave = next;
        return next;
    }

    void clear(Wave expected) {
        if (wave != expected || expected.active.get() != 0)
            throw new IllegalStateException("cannot clear active or mismatched wave");
        wave = null;
    }

    static final class Wave {
        final CountDownLatch arrived, finished;
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger attempts = new AtomicInteger(), active = new AtomicInteger(),
                peak = new AtomicInteger(), chat = new AtomicInteger(), embedding = new AtomicInteger(),
                forwarded = new AtomicInteger(), successful = new AtomicInteger();
        final boolean reject;

        Wave(int expected, boolean reject) {
            arrived = new CountDownLatch(expected);
            finished = new CountDownLatch(expected);
            this.reject = reject;
            if (reject) release.countDown();
        }

        void enter(String path) {
            attempts.incrementAndGet();
            peak.accumulateAndGet(active.incrementAndGet(), Math::max);
            if (path.equals("/api/chat")) chat.incrementAndGet();
            else embedding.incrementAndGet();
            arrived.countDown();
        }

        void leave() {
            active.decrementAndGet();
            finished.countDown();
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        boolean inference = INFERENCE.contains(path);
        Wave current = inference ? wave : null;
        if (current != null) current.enter(path);
        try {
            if (exchange.getRequestURI().getRawQuery() != null
                    || (!inference && !METADATA.contains(path))
                    || (!method.equals("POST") && !method.equals("GET"))
                    || (inference && !method.equals("POST"))) {
                reply(exchange, 400, new byte[0]);
                return;
            }
            byte[] body = exchange.getRequestBody().readNBytes(MAX_BYTES + 1);
            if (body.length > MAX_BYTES) {
                reply(exchange, 413, new byte[0]);
                return;
            }
            if (current != null) {
                if (!current.release.await(30, TimeUnit.SECONDS)) {
                    reply(exchange, 504, new byte[0]);
                    return;
                }
                if (current.reject) {
                    // Deliberate fault before forwarding: no provider work started.
                    reply(exchange, 503, "{\"error\":\"synthetic pre-forward transport fault\"}"
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    return;
                }
                current.forwarded.incrementAndGet();
            }
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:11434" + path))
                    .timeout(Duration.ofSeconds(220))
                    .header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofByteArray(body)).build();
            var response = upstream.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var stream = response.body()) {
                byte[] payload = stream.readNBytes(MAX_BYTES + 1);
                if (payload.length > MAX_BYTES) {
                    reply(exchange, 502, new byte[0]);
                    return;
                }
                reply(exchange, response.statusCode(), payload);
                if (current != null && response.statusCode() == 200) current.successful.incrementAndGet();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            exchange.close();
            if (current != null) current.leave();
        }
    }

    private static void reply(HttpExchange exchange, int status, byte[] payload) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, payload.length);
        try (var output = exchange.getResponseBody()) { output.write(payload); }
    }

    @Override public void close() {
        Wave current = wave;
        if (current != null) current.release.countDown();
        server.stop(0);
        executor.shutdownNow();
    }
}
