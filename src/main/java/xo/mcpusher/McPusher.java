package xo.mcpusher;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Server-side event source for the Kira assistant.
 *
 * <p>Two channels, both push-only:
 * <ul>
 *   <li>every log line after startup ("Done (…)! For help, type help") is sent immediately in its own HTTP request
 *       and posted to {@code /log}, so the assistant sees the live server stream
 *       instead of polling {@code latest.log};</li>
 *   <li>tick rhythm, heartbeat and lifecycle events go to {@code /event} the
 *       moment they happen, which catches stalls long before the vanilla
 *       "Can't keep up" warning appears.</li>
 * </ul>
 */
public final class McPusher implements ModInitializer {

    public static final org.slf4j.Logger LOG = LoggerFactory.getLogger("mc-pusher");
    private static final Gson GSON = new GsonBuilder().create();

    private Config config;
    private HttpClient http;
    private URI eventUri;
    private URI logUri;
    private long cooldownMs;
    private double spikeMs;

    private final Set<String> warnedRejections = ConcurrentHashMap.newKeySet();
    private long lastTickLagAt;
    private boolean inAlert;
    private int heartbeatTicks;

    /** Log lines are produced on the server thread and must never block on IO. */
    private static final int MAX_LOG_IN_FLIGHT = 256;
    private static final int LOG_RECOVERY_THRESHOLD = 128;
    private final AtomicInteger logInFlight = new AtomicInteger();
    private final AtomicLong droppedLogLines = new AtomicLong();
    private volatile boolean accepting;          // false until the server finished starting
    private AbstractAppender tap;

    @Override
    public void onInitialize() {
        config = Config.load();
        cooldownMs = Math.max(1, config.cooldown_seconds) * 1000L;
        spikeMs = Math.max(config.tick_threshold_ms, config.tick_threshold_ms * Math.max(1.0, config.spike_multiplier));
        http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.max(100, config.timeout_ms)))
                .build();
        try {
            URI base = URI.create(config.endpoint);
            String root = base.getScheme() + "://" + base.getHost() + ":" + base.getPort();
            eventUri = URI.create(root + "/event");
            logUri = URI.create(root + "/log");
        } catch (Exception e) {
            LOG.warn("[mc-pusher] invalid endpoint {}, pushing disabled", config.endpoint);
        }
        LOG.info("[mc-pusher] ready: {} (events) {} (logs) threshold={}ms heartbeat={}s",
                eventUri, logUri, config.tick_threshold_ms, config.heartbeat_seconds);

        if (eventUri == null || !config.enabled) {
            return;
        }

        installLogTap();
        // Only the JVM shutdown hook waits; the server and log threads never do.
        Runtime.getRuntime().addShutdownHook(new Thread(this::finishLogRequests, "mc-pusher-shutdown"));

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            inAlert = false;
            accepting = true;   // everything before this point is discarded on purpose
            push(event("server_started", server));
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            push(event("server_stopping", server));
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            push(event("server_stopped", server));
        });

        ServerTickEvents.END_SERVER_TICK.register(this::onTick);
    }

    // ---------------- log stream ----------------

    private void installLogTap() {
        PatternLayout layout = PatternLayout.newBuilder()
                .withPattern("[%d{HH:mm:ss}] [%t/%level]: %msg%n")
                .build();
        AbstractAppender appender = new AbstractAppender("mc-pusher-tap", null, layout, false, null) {
            @Override
            public void append(LogEvent event) {
                if (!accepting) {
                    return;
                }
                String rendered;
                try {
                    rendered = layout.toSerializable(event);
                } catch (Exception e) {
                    return;
                }
                if (rendered == null) {
                    return;
                }
                rendered = rendered.strip();
                if (rendered.isEmpty() || "mc-pusher".equals(event.getLoggerName())) {
                    return;     // never feed our own chatter back in
                }
                sendLog(rendered);
            }
        };
        appender.start();
        Logger root = (Logger) LogManager.getRootLogger();
        root.addAppender(appender);
        tap = appender;
    }

    private void sendLog(String line) {
        if (logUri == null) {
            return;
        }
        int current;
        do {
            current = logInFlight.get();
            if (current >= MAX_LOG_IN_FLIGHT) {
                droppedLogLines.incrementAndGet();
                reportDroppedLogs(); // also covers completion racing with this drop
                return;
            }
        } while (!logInFlight.compareAndSet(current, current + 1));
        if (!accepting) {
            completeLogRequest();
            return;
        }

        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("at_ms", System.currentTimeMillis());
            payload.put("lines", List.of(line));
            HttpRequest request = HttpRequest.newBuilder(logUri)
                    .timeout(Duration.ofMillis(Math.max(100, config.timeout_ms)))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("X-Mc-Pusher", "1")
                    .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(payload), StandardCharsets.UTF_8))
                    .build();
            http.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                    .whenComplete((response, error) -> {
                        try {
                            if (error != null) {
                                LOG.debug("[mc-pusher] log push failed: {}", error.toString());
                            } else if (response.statusCode() >= 300) {
                                String rejection = logUri.getPath() + ":" + response.statusCode();
                                if (response.statusCode() >= 400 && response.statusCode() < 500
                                        && warnedRejections.add(rejection)) {
                                    LOG.warn("[mc-pusher] push rejected: {} HTTP {}; check plugin version and intake routes",
                                            logUri.getPath(), response.statusCode());
                                } else {
                                    LOG.debug("[mc-pusher] log push rejected: {}", response.statusCode());
                                }
                            }
                        } finally {
                            completeLogRequest();
                        }
                    });
        } catch (Exception e) {
            completeLogRequest();
            LOG.debug("[mc-pusher] log push skipped: {}", e.toString());
        }
    }

    private void completeLogRequest() {
        logInFlight.decrementAndGet();
        reportDroppedLogs();
    }

    private void reportDroppedLogs() {
        if (logInFlight.get() <= LOG_RECOVERY_THRESHOLD) {
            long dropped = droppedLogLines.getAndSet(0);
            if (dropped > 0) {
                LOG.warn("[mc-pusher] log overload recovered: dropped {} lines (in-flight limit {})",
                        dropped, MAX_LOG_IN_FLIGHT);
            }
        }
    }

    private void finishLogRequests() {
        // Keep accepting through SERVER_STOPPED to capture the final shutdown logs.
        // At JVM exit, stop intake and give submitted requests a bounded grace period.
        accepting = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (logInFlight.get() > 0 && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        }
        reportDroppedLogs();
        if (logInFlight.get() > 0) {
            LOG.warn("[mc-pusher] shutdown grace period expired: {} log requests still in flight",
                    logInFlight.get());
        }
    }

    // ---------------- tick rhythm ----------------

    private void onTick(MinecraftServer server) {
        if (!accepting) {
            return;
        }
        long[] samples = server.getTickTimes();
        if (samples == null || samples.length == 0) {
            return;
        }
        long sum = 0L;
        long peak = 0L;
        for (long sample : samples) {
            sum += sample;
            if (sample > peak) {
                peak = sample;
            }
        }
        double average = sum / (double) samples.length / 1_000_000.0;
        double worst = peak / 1_000_000.0;
        long now = System.currentTimeMillis();

        if (config.heartbeat_seconds > 0) {
            heartbeatTicks++;
            if (heartbeatTicks >= config.heartbeat_seconds * 20) {
                heartbeatTicks = 0;
                Map<String, Object> payload = event("heartbeat", server);
                payload.put("avg_ms", round(average));
                payload.put("max_ms", round(worst));
                push(payload);
            }
        }

        boolean lagging = average >= config.tick_threshold_ms || worst >= spikeMs;
        if (lagging) {
            if (now - lastTickLagAt >= cooldownMs) {
                lastTickLagAt = now;
                inAlert = true;
                Map<String, Object> payload = event("tick_lag", server);
                payload.put("avg_ms", round(average));
                payload.put("max_ms", round(worst));
                push(payload);
            }
            return;
        }

        if (inAlert && average < config.tick_threshold_ms * 0.4) {
            inAlert = false;
            Map<String, Object> payload = event("tick_recovered", server);
            payload.put("avg_ms", round(average));
            payload.put("max_ms", round(worst));
            push(payload);
            return;
        }


    }

    private Map<String, Object> event(String type, MinecraftServer server) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", type);
        payload.put("at_ms", System.currentTimeMillis());
        payload.put("players", server.getPlayerManager().getCurrentPlayerCount());
        payload.put("online_names", server.getPlayerManager().getPlayerNames());
        payload.put("motd", server.getServerMotd());
        return payload;
    }

    private void push(Map<String, Object> payload) {
        if (eventUri == null) {
            return;
        }
        post(eventUri, GSON.toJson(payload));
    }

    private void post(URI target, String body) {
        try {
            HttpRequest request = HttpRequest.newBuilder(target)
                    .timeout(Duration.ofMillis(Math.max(100, config.timeout_ms)))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("X-Mc-Pusher", "1")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            http.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                    .whenComplete((response, error) -> {
                        if (error != null) {
                            LOG.debug("[mc-pusher] push failed: {}", error.toString());
                        } else if (response.statusCode() >= 300) {
                            String rejection = target.getPath() + ":" + response.statusCode();
                            if (response.statusCode() >= 400 && response.statusCode() < 500
                                    && warnedRejections.add(rejection)) {
                                LOG.warn("[mc-pusher] push rejected: {} HTTP {}; check plugin version and intake routes",
                                        target.getPath(), response.statusCode());
                            } else {
                                LOG.debug("[mc-pusher] push rejected: {}", response.statusCode());
                            }
                        }
                    });
        } catch (Exception e) {
            LOG.debug("[mc-pusher] push skipped: {}", e.toString());
        }
    }

    private static double round(double value) {
        return Math.round(value * 10.0) / 10.0;
    }
}
