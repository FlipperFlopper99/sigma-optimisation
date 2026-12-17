package com.sigma.optimisation.director;

import com.google.gson.JsonObject;
import com.sigma.optimisation.SigmaOptimisationMod;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.voice.SigmaVoicechatPlugin;
import de.maxhenkel.voicechat.api.opus.OpusDecoder;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Non-blocking Java 25 HttpClient WebSocket bridge to the Python Proxmox Director sidecar.
 * Decodes SVC Opus frames into 48 kHz PCM16 batches strictly on daemon threads—never
 * touching Minecraft world/entity state on network or UDP threads.
 */
public final class SidecarWebSocketClient {
    private static final int MAX_INBOUND_JSON_CHARS = 4 * 1024 * 1024;
    private static final int AUDIO_CHUNK_FLUSH_BYTES = 9_600; // 100 ms @ 48 kHz mono PCM16
    private static final long SPEECH_END_IDLE_NS = TimeUnit.MILLISECONDS.toNanos(300);
    private static final long DECODER_EVICT_IDLE_NS = TimeUnit.SECONDS.toNanos(15);
    private static final long[] RECONNECT_BACKOFF_MS = {2_000L, 5_000L, 10_000L, 20_000L, 30_000L};

    public interface SidecarEventListener {
        default void onConnected(String url) {
        }

        default void onDisconnected(String reason) {
        }

        default void onSidecarStatus(SidecarProtocol.SidecarStatusSnapshot status) {
        }

        default void onVoiceTrigger(SidecarProtocol.VoiceTriggerEvent trigger) {
        }

        default void onDirectorDecision(SidecarProtocol.DecisionEnvelope envelope) {
        }

        default void onMimicryAudio(SidecarProtocol.MimicryAudioPayload audio) {
        }

        default void onFallbackNotice(SidecarProtocol.FallbackNotice notice) {
        }
    }

    private final SidecarEventListener listener;
    private final Supplier<SigmaSettings> settingsSupplier;
    private final Function<UUID, String> playerNameResolver;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final AtomicBoolean reconnectRequested = new AtomicBoolean(false);
    private final AtomicReference<String> targetUrl = new AtomicReference<>("ws://127.0.0.1:8765");
    private final AtomicReference<WebSocket> activeSocket = new AtomicReference<>();
    private final AtomicReference<SidecarProtocol.SidecarStatusSnapshot> lastStatus =
            new AtomicReference<>(SidecarProtocol.SidecarStatusSnapshot.empty());
    private final AtomicReference<SidecarProtocol.DirectorTier> activeTier =
            new AtomicReference<>(SidecarProtocol.DirectorTier.TIER_C);
    private final AtomicReference<String> activeModel = new AtomicReference<>("deterministic-java");
    private final AtomicReference<String> lastError = new AtomicReference<>("");

    private final AtomicLong sentAudioChunks = new AtomicLong();
    private final AtomicLong receivedTriggers = new AtomicLong();
    private final AtomicLong receivedDecisions = new AtomicLong();

    private final BlockingQueue<String> outboundQueue = new ArrayBlockingQueue<>(256);

    private volatile HttpClient httpClient;
    private volatile Thread connectionThread;
    private volatile Thread senderThread;
    private volatile Thread audioDrainThread;

    public SidecarWebSocketClient(
            SidecarEventListener listener,
            Supplier<SigmaSettings> settingsSupplier,
            Function<UUID, String> playerNameResolver
    ) {
        this.listener = listener != null ? listener : new SidecarEventListener() {
        };
        this.settingsSupplier = settingsSupplier != null ? settingsSupplier : SigmaSettings::new;
        this.playerNameResolver = playerNameResolver != null ? playerNameResolver : uuid -> uuid != null ? uuid.toString() : "";
    }

    public synchronized void start(String websocketUrl) {
        if (websocketUrl != null && !websocketUrl.isBlank()) {
            targetUrl.set(websocketUrl.trim());
        }
        if (running.get()) {
            return;
        }
        running.set(true);
        outboundQueue.clear();
        httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(4))
                .build();

        connectionThread = new Thread(this::connectionLoop, "sigma-sidecar-conn");
        connectionThread.setDaemon(true);
        connectionThread.start();

        senderThread = new Thread(this::senderLoop, "sigma-sidecar-sender");
        senderThread.setDaemon(true);
        senderThread.start();

        audioDrainThread = new Thread(this::audioDrainLoop, "sigma-sidecar-audio");
        audioDrainThread.setDaemon(true);
        audioDrainThread.start();
    }

    public synchronized void stop() {
        running.set(false);
        connected.set(false);
        outboundQueue.clear();
        closeActiveSocket("client shutdown");

        interruptAndJoin(connectionThread);
        interruptAndJoin(senderThread);
        interruptAndJoin(audioDrainThread);
        connectionThread = null;
        senderThread = null;
        audioDrainThread = null;
        httpClient = null;
        activeTier.set(SidecarProtocol.DirectorTier.TIER_C);
        activeModel.set("deterministic-java");
    }

    public void updateTargetUrl(String newUrl, SigmaSettings updatedSettings) {
        if (newUrl == null || newUrl.isBlank()) {
            return;
        }
        String clean = newUrl.trim();
        String prev = targetUrl.getAndSet(clean);
        if (!clean.equals(prev)) {
            requestReconnect();
        } else if (connected.get() && updatedSettings != null) {
            sendJson(SidecarProtocol.buildConfigSyncJson(updatedSettings));
        }
    }

    public void requestReconnect() {
        reconnectRequested.set(true);
        closeActiveSocket("reconnect requested");
        Thread t = connectionThread;
        if (t != null) {
            t.interrupt();
        }
    }

    public boolean sendJson(String json) {
        if (!running.get() || !connected.get() || json == null || json.isBlank()) {
            return false;
        }
        if (outboundQueue.offer(json)) {
            return true;
        }
        outboundQueue.poll();
        return outboundQueue.offer(json);
    }

    public boolean isRunning() {
        return running.get();
    }

    public boolean isConnected() {
        return connected.get();
    }

    public String getTargetUrl() {
        return targetUrl.get();
    }

    public SidecarProtocol.DirectorTier getActiveTier() {
        return activeTier.get();
    }

    public String getActiveModel() {
        return activeModel.get();
    }

    public SidecarProtocol.SidecarStatusSnapshot getLastStatus() {
        return lastStatus.get();
    }

    public long getSentAudioChunks() {
        return sentAudioChunks.get();
    }

    public long getReceivedTriggers() {
        return receivedTriggers.get();
    }

    public long getReceivedDecisions() {
        return receivedDecisions.get();
    }

    public String getLastError() {
        return lastError.get();
    }

    private void connectionLoop() {
        int backoffIdx = 0;
        while (running.get()) {
            reconnectRequested.set(false);
            String url = targetUrl.get();
            try {
                URI uri = URI.create(url);
                HttpClient client = this.httpClient;
                if (client == null) {
                    break;
                }
                InboundListener wsListener = new InboundListener(url);
                WebSocket ws = client.newWebSocketBuilder()
                        .connectTimeout(Duration.ofSeconds(4))
                        .buildAsync(uri, wsListener)
                        .get(5, TimeUnit.SECONDS);

                activeSocket.set(ws);
                connected.set(true);
                lastError.set("");
                backoffIdx = 0;

                SigmaOptimisationMod.LOGGER.info("[SigmaOptimisation] Connected to director sidecar at {}", url);
                sendJson(SidecarProtocol.buildConfigSyncJson(settingsSupplier.get()));
                listener.onConnected(url);

                wsListener.awaitClose();
            } catch (InterruptedException ex) {
                if (!running.get()) {
                    break;
                }
            } catch (Exception ex) {
                lastError.set(ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
            } finally {
                boolean wasConnected = connected.getAndSet(false);
                closeActiveSocket("disconnected");
                if (wasConnected) {
                    activeTier.set(SidecarProtocol.DirectorTier.TIER_C);
                    activeModel.set("deterministic-java");
                    listener.onDisconnected(lastError.get());
                }
            }

            if (!running.get()) {
                break;
            }
            if (reconnectRequested.getAndSet(false)) {
                backoffIdx = 0;
                continue;
            }

            long sleepMs = RECONNECT_BACKOFF_MS[Math.min(backoffIdx, RECONNECT_BACKOFF_MS.length - 1)];
            backoffIdx = Math.min(backoffIdx + 1, RECONNECT_BACKOFF_MS.length - 1);
            try {
                Thread.sleep(sleepMs);
            } catch (InterruptedException ex) {
                if (!running.get()) {
                    break;
                }
            }
        }
    }

    private void senderLoop() {
        while (running.get()) {
            try {
                String json = outboundQueue.poll(100, TimeUnit.MILLISECONDS);
                if (json == null) {
                    continue;
                }
                WebSocket ws = activeSocket.get();
                if (ws == null || !connected.get()) {
                    continue;
                }
                ws.sendText(json, true).get(3, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                if (!running.get()) {
                    break;
                }
            } catch (Exception ex) {
                lastError.set(ex.getMessage() != null ? ex.getMessage() : "send error");
                closeActiveSocket("send failure");
            }
        }
    }

    private void audioDrainLoop() {
        SigmaVoicechatPlugin svc = SigmaVoicechatPlugin.getInstance();
        Map<UUID, SpeakerDecodeBuffer> buffers = new HashMap<>();
        try {
            while (running.get()) {
                SigmaVoicechatPlugin.CapturedOpusFrame frame;
                try {
                    frame = svc.pollCapturedFrame(50);
                } catch (InterruptedException ex) {
                    if (!running.get()) {
                        break;
                    }
                    continue;
                }

                long nowNs = System.nanoTime();
                if (frame != null && connected.get() && svc.isCaptureEnabled()) {
                    SpeakerDecodeBuffer sbuf = buffers.computeIfAbsent(frame.speakerUuid(), SpeakerDecodeBuffer::new);
                    if (sbuf.decoder == null || sbuf.decoder.isClosed()) {
                        sbuf.decoder = svc.createOpusDecoder();
                    }
                    if (sbuf.decoder != null) {
                        try {
                            short[] pcm = sbuf.decoder.decode(frame.opusData());
                            if (pcm != null && pcm.length > 0) {
                                sbuf.appendPcm16(pcm, frame, nowNs);
                                if (sbuf.pcmBytes.size() >= AUDIO_CHUNK_FLUSH_BYTES) {
                                    flushAudioChunk(sbuf, frame.speakerUuid());
                                }
                            }
                        } catch (Exception ex) {
                            sbuf.decoder.resetState();
                        }
                    }
                }

                // End-of-speech idle flush & stale decoder cleanup
                Iterator<Map.Entry<UUID, SpeakerDecodeBuffer>> it = buffers.entrySet().iterator();
                while (it.hasNext()) {
                    Map.Entry<UUID, SpeakerDecodeBuffer> entry = it.next();
                    SpeakerDecodeBuffer sbuf = entry.getValue();
                    long idleNs = nowNs - sbuf.lastFrameMonoNs;
                    if (!sbuf.sentEndOfSpeech && idleNs >= SPEECH_END_IDLE_NS) {
                        if (sbuf.pcmBytes.size() > 0) {
                            flushAudioChunk(sbuf, entry.getKey());
                        }
                        if (connected.get()) {
                            sendJson(SidecarProtocol.buildAudioEndOfSpeechJson(
                                    entry.getKey().toString(),
                                    System.currentTimeMillis()
                            ));
                        }
                        sbuf.sentEndOfSpeech = true;
                    }
                    if (idleNs >= DECODER_EVICT_IDLE_NS) {
                        sbuf.close();
                        it.remove();
                    }
                }
            }
        } finally {
            for (SpeakerDecodeBuffer sbuf : buffers.values()) {
                sbuf.close();
            }
            buffers.clear();
        }
    }

    private void flushAudioChunk(SpeakerDecodeBuffer sbuf, UUID speakerUuid) {
        byte[] bytes = sbuf.pcmBytes.toByteArray();
        sbuf.pcmBytes.reset();
        if (bytes.length == 0 || !connected.get()) {
            return;
        }
        String speakerName = playerNameResolver.apply(speakerUuid);
        String json = SidecarProtocol.buildAudioChunkJson(
                speakerUuid.toString(),
                speakerName,
                bytes,
                sbuf.x,
                sbuf.y,
                sbuf.z,
                sbuf.whispering,
                System.currentTimeMillis()
        );
        if (sendJson(json)) {
            sentAudioChunks.incrementAndGet();
        }
    }

    private void handleInboundText(String rawJson) {
        JsonObject root = SidecarProtocol.parseObject(rawJson);
        if (root == null) {
            return;
        }
        String type = SidecarProtocol.getString(root, "type", "");
        switch (type) {
            case "sidecar_status" -> SidecarProtocol.parseSidecarStatus(root).ifPresent(status -> {
                lastStatus.set(status);
                activeTier.set(status.activeTier());
                if (!status.activeModel().isBlank()) {
                    activeModel.set(status.activeModel());
                }
                listener.onSidecarStatus(status);
            });
            case "voice_trigger" -> SidecarProtocol.parseVoiceTrigger(root).ifPresent(trigger -> {
                receivedTriggers.incrementAndGet();
                listener.onVoiceTrigger(trigger);
            });
            case "director_decision" -> SidecarProtocol.parseDecisionEnvelope(rawJson).ifPresent(env -> {
                receivedDecisions.incrementAndGet();
                activeTier.set(env.tier());
                if (!env.model().isBlank()) {
                    activeModel.set(env.model());
                }
                listener.onDirectorDecision(env);
            });
            case "voice_mimicry_audio" -> SidecarProtocol.parseMimicryAudio(root).ifPresent(listener::onMimicryAudio);
            case "fallback_notice" -> SidecarProtocol.parseFallbackNotice(root).ifPresent(notice -> {
                activeTier.set(notice.toTier());
                if (!notice.toModel().isBlank()) {
                    activeModel.set(notice.toModel());
                }
                listener.onFallbackNotice(notice);
            });
            default -> {
            }
        }
    }

    private void closeActiveSocket(String reason) {
        WebSocket ws = activeSocket.getAndSet(null);
        if (ws != null) {
            try {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, reason != null ? reason : "closing");
            } catch (Exception ignored) {
                try {
                    ws.abort();
                } catch (Exception ignored2) {
                }
            }
        }
    }

    private static void interruptAndJoin(Thread thread) {
        if (thread == null) {
            return;
        }
        thread.interrupt();
        try {
            thread.join(800);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private final class InboundListener implements WebSocket.Listener {
        private final String url;
        private final StringBuilder textBuffer = new StringBuilder();
        private final AtomicBoolean closed = new AtomicBoolean(false);

        InboundListener(String url) {
            this.url = url;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            activeSocket.set(webSocket);
            connected.set(true);
            lastError.set("");
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            if (textBuffer.length() + data.length() <= MAX_INBOUND_JSON_CHARS) {
                textBuffer.append(data);
            } else {
                textBuffer.setLength(0);
            }
            if (last) {
                String full = textBuffer.toString();
                textBuffer.setLength(0);
                if (!full.isBlank()) {
                    handleInboundText(full);
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onPing(WebSocket webSocket, ByteBuffer message) {
            webSocket.sendPong(message);
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            markClosed();
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            if (error != null) {
                lastError.set(error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName());
            }
            markClosed();
        }

        private synchronized void markClosed() {
            if (closed.compareAndSet(false, true)) {
                notifyAll();
            }
        }

        synchronized void awaitClose() throws InterruptedException {
            while (!closed.get() && running.get()) {
                wait(500);
            }
        }
    }

    private static final class SpeakerDecodeBuffer {
        final UUID speakerUuid;
        final ByteArrayOutputStream pcmBytes = new ByteArrayOutputStream(AUDIO_CHUNK_FLUSH_BYTES + 2048);
        OpusDecoder decoder;
        double x;
        double y;
        double z;
        boolean whispering;
        long lastFrameMonoNs;
        boolean sentEndOfSpeech = true;

        SpeakerDecodeBuffer(UUID speakerUuid) {
            this.speakerUuid = speakerUuid;
            this.lastFrameMonoNs = System.nanoTime();
        }

        void appendPcm16(short[] pcm, SigmaVoicechatPlugin.CapturedOpusFrame frame, long nowNs) {
            for (short s : pcm) {
                pcmBytes.write(s & 0xFF);
                pcmBytes.write((s >> 8) & 0xFF);
            }
            this.x = frame.x();
            this.y = frame.y();
            this.z = frame.z();
            this.whispering = frame.whispering();
            this.lastFrameMonoNs = nowNs;
            this.sentEndOfSpeech = false;
        }

        void close() {
            pcmBytes.reset();
            if (decoder != null && !decoder.isClosed()) {
                try {
                    decoder.close();
                } catch (Exception ignored) {
                }
            }
            decoder = null;
        }
    }
}
