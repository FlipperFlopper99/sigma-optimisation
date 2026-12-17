package com.sigma.optimisation;

import com.google.gson.JsonObject;
import com.sigma.optimisation.config.PlayerDossier;
import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SettingsManager;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.director.AiDirectorCoordinator;
import com.sigma.optimisation.director.DeterministicDirectorEngine;
import com.sigma.optimisation.director.DirectorTriggerRegistry;
import com.sigma.optimisation.director.HorrorAct;
import com.sigma.optimisation.director.HorrorSuppressionManager;
import com.sigma.optimisation.director.SidecarProtocol;
import com.sigma.optimisation.director.SidecarWebSocketClient;
import com.sigma.optimisation.director.WorldHorrorState;
import com.sigma.optimisation.voice.VoiceMimicryManager;
import net.minecraft.SharedConstants;
import net.minecraft.core.component.DataComponentInitializers;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Milestone6Test {

    @BeforeAll
    static void bootstrapMinecraftRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        BuiltInRegistries.DATA_COMPONENT_INITIALIZERS
                .build(VanillaRegistries.createWorldLookup())
                .forEach(DataComponentInitializers.PendingComponents::apply);
    }

    @AfterEach
    void cleanup() {
        HorrorSuppressionManager.getInstance().reset();
        VoiceMimicryManager.getInstance().reset();
        AiDirectorCoordinator.getInstance().reset();
    }

    @Test
    void sidecarProtocolSerializesAndStrictlyValidatesDecisions() {
        SigmaSettings settings = new SigmaSettings();
        String configJson = SidecarProtocol.buildConfigSyncJson(settings);
        JsonObject configObj = SidecarProtocol.parseObject(configJson);
        assertNotNull(configObj);
        assertEquals("config_sync", SidecarProtocol.getString(configObj, "type", ""));
        assertTrue(configObj.get("voice_mimicry_enabled").getAsBoolean());

        String wakeJson = SidecarProtocol.buildDirectorWakeJson(
                "wake-42",
                "routine_cadence",
                "test",
                false,
                new SidecarProtocol.WakeWorldState("act2", "dual_moon", 42.5, true, false, false),
                List.of(new SidecarProtocol.WakePlayerState(
                        UUID.randomUUID().toString(),
                        "PlayerOne",
                        "Alex",
                        List.of("Al"),
                        25,
                        1,
                        false,
                        false,
                        true,
                        true,
                        -20,
                        "23:30",
                        19,
                        List.of("Mining alone")
                ))
        );
        JsonObject wakeObj = SidecarProtocol.parseObject(wakeJson);
        assertNotNull(wakeObj);
        assertEquals("director_wake", SidecarProtocol.getString(wakeObj, "type", ""));
        assertEquals(1, wakeObj.getAsJsonArray("players").size());

        String validEnvelope = """
                {
                  "type": "director_decision",
                  "request_id": "req-1",
                  "tier": "tier_a",
                  "model": "gemini-4-hydrogen-medium",
                  "wall_seconds": 1.25,
                  "fallback_to_java": false,
                  "error": "",
                  "decision": {
                    "action": "ambient_whisper",
                    "target_player": "PlayerOne",
                    "whisper_text": "Behind you.",
                    "mimicry_source_player": null,
                    "intensity_delta": 0.2,
                    "cooldown_seconds": 180,
                    "dossier_updates": [{"player": "PlayerOne", "note": "Heard footsteps."}],
                    "reasoning_summary": "Routine Act 2 tension whisper."
                  }
                }
                """;
        var parsed = SidecarProtocol.parseDecisionEnvelope(validEnvelope);
        assertTrue(parsed.isPresent());
        assertEquals(SidecarProtocol.DirectorTier.TIER_A, parsed.get().tier());
        assertEquals("ambient_whisper", parsed.get().decision().action());
        assertEquals(1, parsed.get().decision().dossierUpdates().size());

        // Reject invalid enum action / out-of-range cooldown / bad delta
        String badEnvelope = validEnvelope
                .replace("ambient_whisper", "launch_nukes")
                .replace("180", "9999");
        assertTrue(SidecarProtocol.parseDecisionEnvelope(badEnvelope).isEmpty());
    }

    @Test
    void voiceMimicryClampsToMinus6DbfsAndLiveTriggerIsWired(@TempDir Path tempDir) {
        // Full-scale +0 dBFS PCM bytes must be brickwall clamped strictly <= -6.0 dBFS (16422)
        ByteBuffer buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort(Short.MAX_VALUE);
        buf.putShort(Short.MIN_VALUE);
        buf.putShort((short) 25_000);
        buf.putShort((short) -25_000);
        short[] clamped = VoiceMimicryManager.decodeAndClampPcm16(buf.array(), 0.0);
        assertEquals(4, clamped.length);
        for (short s : clamped) {
            assertTrue(Math.abs((int) s) <= VoiceMimicryManager.MAX_ABS_PCM16_MINUS_6_DBFS,
                    "Sample exceeded -6 dBFS ceiling: " + s);
        }

        short[] probe = VoiceMimicryManager.synthesizeLocalWhisperProbe(1.2);
        assertTrue(probe.length >= 48_000);
        int maxAbs = 0;
        for (short s : probe) {
            maxAbs = Math.max(maxAbs, Math.abs((int) s));
        }
        assertTrue(maxAbs > 100);
        assertTrue(maxAbs <= VoiceMimicryManager.MAX_ABS_PCM16_MINUS_6_DBFS);

        // Verify VOICE_MIMICRY_TEST is live-wired (not a Milestone 6 pending stub)
        SettingsManager settingsManager = new SettingsManager(tempDir.resolve("settings.json"));
        settingsManager.loadOrCreate();
        WorldHorrorState state = new WorldHorrorState();
        DirectorTriggerRegistry.TriggerResult res = DirectorTriggerRegistry.getInstance().execute(
                DirectorTriggerRegistry.TriggerId.VOICE_MIMICRY_TEST,
                null,
                null,
                state,
                settingsManager
        );
        assertFalse(res.executed());
        assertTrue(res.message().contains("requires an online target player"),
                "Unexpected trigger message: " + res.message());
    }

    @Test
    void deterministicEnginePhoneticTriggersCooldownAndTierCFallbackHold(@TempDir Path tempDir) {
        // Phonetic & contraction matching + false positive rejection
        var ds = DeterministicDirectorEngine.classifyChatOrTranscript("Wait did you see that dank sheep?");
        assertEquals(1, ds.size());
        assertEquals("dank_sheep", ds.get(0).triggerKind());

        var hb = DeterministicDirectorEngine.classifyChatOrTranscript("hero brine isn't real, I dare you!");
        assertTrue(hb.stream().anyMatch(m -> m.triggerKind().equals("herobrine_named")));
        assertTrue(hb.stream().anyMatch(m -> m.triggerKind().equals("dare_candidate")));

        var heroine = DeterministicDirectorEngine.classifyChatOrTranscript("the heroine saved the town");
        assertTrue(heroine.isEmpty(), "Must reject 'heroine' false positive");

        // Per-player 60s Dank Sheep cooldown
        DeterministicDirectorEngine engine = new DeterministicDirectorEngine();
        UUID p1 = UUID.randomUUID();
        long t0 = 1_760_000_000_000L;
        assertTrue(engine.canTriggerDankSheep(p1, t0));
        engine.recordDankSheepTriggered(p1, t0);
        assertFalse(engine.canTriggerDankSheep(p1, t0 + 30_000L));
        assertTrue(engine.canTriggerDankSheep(p1, t0 + 61_000L));

        // Tier C offline deterministic decision scoring & Act 2 -> Act 3 72h gate safety
        PlayerRegistry registry = new PlayerRegistry(tempDir.resolve("players.json"));
        registry.loadOrCreate();
        UUID u1 = UUID.randomUUID();
        UUID u2 = UUID.randomUUID();
        PlayerDossier d1 = registry.onPlayerJoin(u1, "SafeFriend", t0);
        d1.exempt = true;
        PlayerDossier d2 = registry.onPlayerJoin(u2, "IsolatedMiner", t0);
        d2.realName = "Jordan";
        d2.paranoiaScore = 45;
        d2.jumpscared = false;
        d2.lastTelemetry = new PlayerDossier.TelemetrySnapshot(23, 50, 12, true, true, true, t0);

        WorldHorrorState state = new WorldHorrorState();
        state.setCurrentAct(HorrorAct.ACT_2_ESCALATION, t0);
        SigmaSettings settings = new SigmaSettings();

        SidecarProtocol.DirectorDecision tierCDecision = DeterministicDirectorEngine.buildTierCFallbackDecision(
                state,
                registry.getAllDossiers(),
                Set.of(u1, u2),
                Map.of(u2, true),
                Map.of(u2, true),
                settings
        );
        assertEquals("IsolatedMiner", tierCDecision.targetPlayer());
        assertEquals("trigger_chase", tierCDecision.action());

        // AI/Tier C act_transition must NEVER bypass the 72h Act 2 -> Act 3 gate when u2 isn't jumpscared
        SidecarProtocol.DirectorDecision actTransition = new SidecarProtocol.DirectorDecision(
                "act_transition",
                "IsolatedMiner",
                null,
                null,
                0.25,
                120,
                List.of(new SidecarProtocol.DossierUpdate("IsolatedMiner", "Deep cave isolation noted.")),
                "Attempt transition"
        );
        boolean changedLocked = AiDirectorCoordinator.applyDecisionMetadataAndActGate(
                actTransition, state, registry, settings, Set.of(u1, u2), t0
        );
        assertFalse(changedLocked);
        assertEquals(HorrorAct.ACT_2_ESCALATION, state.getCurrentAct());
        assertTrue(registry.findByUuid(u2).orElseThrow().notes.contains("Deep cave isolation noted."));

        // Once u2 completes Signature Chase (jumpscared=true), Act 2 -> Act 3 unlocks
        registry.setJumpscared(u2.toString(), true);
        boolean changedUnlocked = AiDirectorCoordinator.applyDecisionMetadataAndActGate(
                actTransition, state, registry, settings, Set.of(u1, u2), t0 + 1000L
        );
        assertTrue(changedUnlocked);
        assertEquals(HorrorAct.ACT_3_CORRUPTION, state.getCurrentAct());
    }

    @Test
    void crossProcessJavaToPythonLoopbackWebSocketMimicryAndQuotaFallbackHold() throws Exception {
        int port1 = findFreePort();
        Process proc1 = startPythonSidecar(port1, "none");
        try {
            CountDownLatch statusLatch = new CountDownLatch(1);
            CountDownLatch mimicryLatch = new CountDownLatch(1);
            CountDownLatch decisionLatch = new CountDownLatch(1);
            List<SidecarProtocol.MimicryAudioPayload> receivedAudio = new CopyOnWriteArrayList<>();
            List<SidecarProtocol.DecisionEnvelope> receivedDecisions = new CopyOnWriteArrayList<>();
            List<SidecarProtocol.SidecarStatusSnapshot> receivedStatuses = new CopyOnWriteArrayList<>();

            SidecarWebSocketClient client = new SidecarWebSocketClient(
                    new SidecarWebSocketClient.SidecarEventListener() {
                        @Override
                        public void onSidecarStatus(SidecarProtocol.SidecarStatusSnapshot status) {
                            receivedStatuses.add(status);
                            statusLatch.countDown();
                        }

                        @Override
                        public void onMimicryAudio(SidecarProtocol.MimicryAudioPayload audio) {
                            receivedAudio.add(audio);
                            mimicryLatch.countDown();
                        }

                        @Override
                        public void onDirectorDecision(SidecarProtocol.DecisionEnvelope envelope) {
                            receivedDecisions.add(envelope);
                            decisionLatch.countDown();
                        }
                    },
                    SigmaSettings::new,
                    uuid -> "FriendVoice"
            );

            client.start("ws://127.0.0.1:" + port1);
            try {
                assertTrue(statusLatch.await(8, TimeUnit.SECONDS), "Timed out waiting for sidecar_status");
                assertTrue(client.isConnected());
                assertEquals(SidecarProtocol.DirectorTier.TIER_A, client.getActiveTier());

                // Stream 2.5s of 48kHz speech-like PCM16 chunks + end_of_speech
                UUID friendUuid = UUID.randomUUID();
                byte[] speechPcm = synthesizeSpeechPcm48k(2.5);
                int chunkSize = 9600; // 100 ms
                for (int offset = 0; offset < speechPcm.length; offset += chunkSize) {
                    int len = Math.min(chunkSize, speechPcm.length - offset);
                    byte[] slice = new byte[len];
                    System.arraycopy(speechPcm, offset, slice, 0, len);
                    assertTrue(client.sendJson(SidecarProtocol.buildAudioChunkJson(
                            friendUuid.toString(),
                            "FriendVoice",
                            slice,
                            12.0, 64.0, -8.0,
                            false,
                            System.currentTimeMillis()
                    )));
                }
                assertTrue(client.sendJson(SidecarProtocol.buildAudioEndOfSpeechJson(
                        friendUuid.toString(),
                        System.currentTimeMillis()
                )));
                assertTrue(client.sendJson(SidecarProtocol.buildChatMessageJson(
                        friendUuid.toString(),
                        "FriendVoice",
                        "did you hear that",
                        System.currentTimeMillis()
                )));

                // Wait until STT worker ingests the 2.5s buffered mimicry clip
                long deadline = System.currentTimeMillis() + 5_000L;
                while (System.currentTimeMillis() < deadline) {
                    client.sendJson(SidecarProtocol.buildStatusRequestJson());
                    if (client.getLastStatus().mimicryTotalClips() >= 1) {
                        break;
                    }
                    Thread.sleep(100);
                }
                assertTrue(client.getLastStatus().mimicryTotalClips() >= 1,
                        "Expected sidecar mimicry ring buffer to ingest 2.5s clip");

                // Request non-synthetic DSP mimicry clip over WebSocket
                assertTrue(client.sendJson(SidecarProtocol.buildMimicryRequestJson(
                        "TargetPlayer",
                        UUID.randomUUID().toString(),
                        "FriendVoice",
                        false
                )));
                assertTrue(mimicryLatch.await(8, TimeUnit.SECONDS), "Timed out waiting for voice_mimicry_audio");
                SidecarProtocol.MimicryAudioPayload audio = receivedAudio.get(0);
                assertFalse(audio.synthetic());
                assertEquals("FriendVoice", audio.sourcePlayer());
                short[] clamped = VoiceMimicryManager.decodeAndClampPcm16(
                        audio.pcm16Bytes(), SigmaSettings.MAX_ALLOWED_SAWTOOTH_DBFS
                );
                assertTrue(clamped.length > 48_000);
                for (short s : clamped) {
                    assertTrue(Math.abs((int) s) <= VoiceMimicryManager.MAX_ABS_PCM16_MINUS_6_DBFS);
                }

                // Trigger AI Director wake -> assert valid Tier A mock decision
                assertTrue(client.sendJson(SidecarProtocol.buildDirectorWakeJson(
                        "java-wake-1",
                        "lone_underground",
                        "y=-20",
                        false,
                        new SidecarProtocol.WakeWorldState("act1", "none", 15.0, true, false, false),
                        List.of(new SidecarProtocol.WakePlayerState(
                                UUID.randomUUID().toString(),
                                "TargetPlayer",
                                "Alex",
                                List.of(),
                                10, 0, false, false, true, true, -20, "23:45", 22, List.of()
                        ))
                )));
                assertTrue(decisionLatch.await(8, TimeUnit.SECONDS), "Timed out waiting for director_decision");
                SidecarProtocol.DecisionEnvelope env = receivedDecisions.get(0);
                assertEquals(SidecarProtocol.DirectorTier.TIER_A, env.tier());
                assertFalse(env.fallbackToJava());
                assertNotNull(env.decision());
                assertEquals("voice_mimicry", env.decision().action());
            } finally {
                client.stop();
            }
        } finally {
            proc1.destroyForcibly();
            proc1.waitFor(5, TimeUnit.SECONDS);
        }

        // Pass 2: Simulate all-bucket quota exhaustion -> Tier A -> Tier B -> Tier C fallback
        int port2 = findFreePort();
        Process proc2 = startPythonSidecar(port2, "all");
        try {
            CountDownLatch statusLatch = new CountDownLatch(1);
            CountDownLatch decisionLatch = new CountDownLatch(1);
            List<SidecarProtocol.FallbackNotice> notices = new CopyOnWriteArrayList<>();
            List<SidecarProtocol.DecisionEnvelope> decisions = new CopyOnWriteArrayList<>();

            SidecarWebSocketClient client2 = new SidecarWebSocketClient(
                    new SidecarWebSocketClient.SidecarEventListener() {
                        @Override
                        public void onSidecarStatus(SidecarProtocol.SidecarStatusSnapshot status) {
                            statusLatch.countDown();
                        }

                        @Override
                        public void onFallbackNotice(SidecarProtocol.FallbackNotice notice) {
                            notices.add(notice);
                        }

                        @Override
                        public void onDirectorDecision(SidecarProtocol.DecisionEnvelope envelope) {
                            decisions.add(envelope);
                            decisionLatch.countDown();
                        }
                    },
                    SigmaSettings::new,
                    uuid -> "Player"
            );

            client2.start("ws://127.0.0.1:" + port2);
            try {
                assertTrue(statusLatch.await(8, TimeUnit.SECONDS));
                assertTrue(client2.sendJson(SidecarProtocol.buildDirectorWakeJson(
                        "java-wake-2",
                        "routine_cadence",
                        "",
                        false,
                        new SidecarProtocol.WakeWorldState("act2", "none", 30.0, true, false, false),
                        List.of()
                )));
                assertTrue(decisionLatch.await(8, TimeUnit.SECONDS));
                assertEquals(2, notices.size(), "Expected Tier A->B and Tier B->C fallback notices");
                assertEquals(SidecarProtocol.DirectorTier.TIER_B, notices.get(0).toTier());
                assertEquals(SidecarProtocol.DirectorTier.TIER_C, notices.get(1).toTier());
                assertTrue(decisions.get(0).fallbackToJava());
                assertEquals(SidecarProtocol.DirectorTier.TIER_C, decisions.get(0).tier());
            } finally {
                client2.stop();
            }
        } finally {
            proc2.destroyForcibly();
            proc2.waitFor(5, TimeUnit.SECONDS);
        }
    }

    private static int findFreePort() throws Exception {
        try (ServerSocket ss = new ServerSocket(0)) {
            return ss.getLocalPort();
        }
    }

    private static Process startPythonSidecar(int port, String simQuota) throws Exception {
        Path sidecarSrc = Path.of("director-sidecar/src").toAbsolutePath();
        ProcessBuilder pb = new ProcessBuilder(
                "python3",
                "-m",
                "sigma_director.main",
                "--host", "127.0.0.1",
                "--port", String.valueOf(port),
                "--stt-backend", "stub",
                "--agy-mode", "mock",
                "--simulate-quota-exhaustion", simQuota
        );
        pb.environment().put("PYTHONPATH", sidecarSrc.toString());
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        BufferedReader reader = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
        long deadline = System.currentTimeMillis() + 8_000L;
        StringBuilder bootLog = new StringBuilder();
        while (System.currentTimeMillis() < deadline) {
            if (reader.ready()) {
                String line = reader.readLine();
                if (line != null) {
                    bootLog.append(line).append('\n');
                    if (line.contains("Listening on ws://")) {
                        Thread drain = new Thread(() -> {
                            try {
                                while (reader.readLine() != null) {
                                    // drain stdout/stderr so pipe never blocks
                                }
                            } catch (Exception ignored) {
                            }
                        }, "sigma-python-drain");
                        drain.setDaemon(true);
                        drain.start();
                        return proc;
                    }
                }
            } else if (!proc.isAlive()) {
                throw new IllegalStateException("Python sidecar exited prematurely:\n" + bootLog);
            } else {
                Thread.sleep(30);
            }
        }
        proc.destroyForcibly();
        throw new IllegalStateException("Timed out waiting for Python sidecar boot:\n" + bootLog);
    }

    private static byte[] synthesizeSpeechPcm48k(double durationSec) {
        int totalSamples = (int) Math.round(48_000.0 * durationSec);
        ByteBuffer buf = ByteBuffer.allocate(totalSamples * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < totalSamples; i++) {
            double t = i / 48_000.0;
            double env = 0.65 + 0.35 * Math.sin(2.0 * Math.PI * 3.0 * t);
            double sig = (0.65 * Math.sin(2.0 * Math.PI * 175.0 * t)
                    + 0.35 * Math.sin(2.0 * Math.PI * 520.0 * t)) * env * 0.45;
            short sample = (short) Math.max(-32767, Math.min(32767, Math.round(sig * 32767.0)));
            buf.putShort(sample);
        }
        return buf.array();
    }
}
