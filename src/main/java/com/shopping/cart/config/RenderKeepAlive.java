package com.shopping.cart.config;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Keeps a Render free-plan instance awake during active hours by calling its own public URL.
 * Render spins free instances down after 15 idle minutes. Outside the window the instance may
 * sleep, which saves free instance hours. The liveness probe does not touch the database, so
 * Neon can still suspend.
 */
@Component
public class RenderKeepAlive {
    private static final Logger log = LoggerFactory.getLogger(RenderKeepAlive.class);
    private static final long INTERVAL_MINUTES = 10;

    private final boolean enabled;
    private final String externalUrl;
    private final int startHour;
    private final int endHour;
    private final String zone;
    private ScheduledExecutorService executor;
    private HttpClient client;

    public RenderKeepAlive(
            @Value("${app.keepalive.enabled:true}") boolean enabled,
            @Value("${RENDER_EXTERNAL_URL:}") String externalUrl,
            @Value("${app.keepalive.start-hour:8}") int startHour,
            @Value("${app.keepalive.end-hour:24}") int endHour,
            @Value("${app.keepalive.zone:Asia/Yangon}") String zone) {
        this.enabled = enabled;
        this.externalUrl = externalUrl == null ? "" : externalUrl.trim().replaceAll("/+$", "");
        this.startHour = startHour;
        this.endHour = endHour;
        this.zone = zone;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!enabled || externalUrl.isEmpty()) return;
        final ZoneId zoneId;
        final HttpRequest request;
        try {
            zoneId = ZoneId.of(zone);
            request = HttpRequest.newBuilder(URI.create(externalUrl + "/actuator/health/liveness"))
                    .timeout(Duration.ofSeconds(20))
                    .GET()
                    .build();
        } catch (RuntimeException e) {
            log.warn("Keep-alive disabled, invalid configuration: {}", e.toString());
            return;
        }
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        executor = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "render-keep-alive");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(() -> ping(request, zoneId),
                INTERVAL_MINUTES, INTERVAL_MINUTES, TimeUnit.MINUTES);
        log.info("Keep-alive active {}:00-{}:00 {}", startHour, endHour, zoneId);
    }

    private void ping(HttpRequest request, ZoneId zoneId) {
        int hour = LocalTime.now(zoneId).getHour();
        if (hour < startHour || hour >= endHour) return;
        try {
            int status = client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (status >= 400) log.warn("Keep-alive ping returned {}", status);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.warn("Keep-alive ping failed: {}", e.toString());
        }
    }

    @PreDestroy
    public void stop() {
        if (executor != null) executor.shutdownNow();
    }
}
