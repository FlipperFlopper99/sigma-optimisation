package com.sigma.optimisation.client.macos;

import com.sigma.optimisation.network.SigmaPayloads;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.LocalTime;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Periodic 60-second client telemetry reporter capturing local wall-clock time,
 * macOS battery percentage/power source, and hardware FFM readiness.
 */
public final class ClientTelemetryScheduler {
    public static final long DEFAULT_INTERVAL_SECONDS = 60L;
    private static final Logger LOGGER = LoggerFactory.getLogger("SigmaOptimisation");
    private static final Pattern BATTERY_PERCENT_PATTERN = Pattern.compile("(\\d{1,3})%");

    private final MacNativeBridge macBridge;
    private final Clock clock;
    private final ScheduledExecutorService executor;
    private final boolean ownsExecutor;
    private final long intervalMillis;

    private ScheduledFuture<?> activeFuture;

    public ClientTelemetryScheduler(MacNativeBridge macBridge) {
        this(macBridge, Clock.systemDefaultZone(), createDefaultExecutor(), true, DEFAULT_INTERVAL_SECONDS * 1000L);
    }

    public ClientTelemetryScheduler(
            MacNativeBridge macBridge,
            Clock clock,
            ScheduledExecutorService executor,
            long intervalMillis
    ) {
        this(macBridge, clock, executor, false, Math.max(10L, intervalMillis));
    }

    private ClientTelemetryScheduler(
            MacNativeBridge macBridge,
            Clock clock,
            ScheduledExecutorService executor,
            boolean ownsExecutor,
            long intervalMillis
    ) {
        this.macBridge = macBridge;
        this.clock = clock != null ? clock : Clock.systemDefaultZone();
        this.executor = executor != null ? executor : createDefaultExecutor();
        this.ownsExecutor = ownsExecutor || executor == null;
        this.intervalMillis = Math.max(10L, intervalMillis);
    }

    private static ScheduledExecutorService createDefaultExecutor() {
        return Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "sigma-telemetry-scheduler");
            thread.setDaemon(true);
            return thread;
        });
    }

    public synchronized void start(Minecraft client) {
        start(payload -> {
            if (client == null) {
                return;
            }
            client.execute(() -> {
                if (ClientPlayNetworking.canSend(SigmaPayloads.ClientTelemetryPayload.TYPE)) {
                    ClientPlayNetworking.send(payload);
                    LOGGER.debug("[SigmaOptimisation] Sent client telemetry profile");
                }
            });
        });
    }

    public synchronized void start(Consumer<SigmaPayloads.ClientTelemetryPayload> sender) {
        stop();
        if (sender == null || executor.isShutdown()) {
            return;
        }
        activeFuture = executor.scheduleAtFixedRate(
                () -> {
                    try {
                        SigmaPayloads.ClientTelemetryPayload payload = collectTelemetrySnapshot();
                        sender.accept(payload);
                    } catch (Throwable t) {
                        LOGGER.debug("[SigmaOptimisation] Telemetry sample skipped: {}", t.getMessage());
                    }
                },
                0L,
                intervalMillis,
                TimeUnit.MILLISECONDS
        );
    }

    public synchronized void stop() {
        if (activeFuture != null) {
            activeFuture.cancel(false);
            activeFuture = null;
        }
    }

    public synchronized boolean isRunning() {
        return activeFuture != null && !activeFuture.isCancelled() && !activeFuture.isDone();
    }

    public synchronized void shutdown() {
        stop();
        if (ownsExecutor && !executor.isShutdown()) {
            executor.shutdownNow();
        }
    }

    public SigmaPayloads.ClientTelemetryPayload collectTelemetrySnapshot() {
        LocalTime now = LocalTime.now(clock);
        Optional<String> summaryOpt = macBridge != null ? macBridge.readBatterySummary() : Optional.empty();
        BatteryStatus battery = parseBatterySummary(summaryOpt.orElse(""));
        return new SigmaPayloads.ClientTelemetryPayload(
                now.getHour(),
                now.getMinute(),
                battery.percent(),
                battery.onBatteryPower(),
                macBridge != null && macBridge.isMacOs(),
                macBridge != null && macBridge.isFfmAvailable()
        );
    }

    public static BatteryStatus parseBatterySummary(String summary) {
        if (summary == null || summary.isBlank()) {
            return new BatteryStatus(-1, false);
        }
        String lower = summary.toLowerCase(Locale.ROOT);
        boolean onBattery = lower.contains("battery power")
                || (lower.contains("discharging") && !lower.contains("ac power"));
        Matcher matcher = BATTERY_PERCENT_PATTERN.matcher(summary);
        int percent = -1;
        if (matcher.find()) {
            try {
                percent = Math.max(0, Math.min(100, Integer.parseInt(matcher.group(1))));
            } catch (NumberFormatException ignored) {
                percent = -1;
            }
        }
        return new BatteryStatus(percent, onBattery);
    }

    public record BatteryStatus(int percent, boolean onBatteryPower) {
    }
}
