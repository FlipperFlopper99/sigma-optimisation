package com.sigma.optimisation.network;

import com.sigma.optimisation.SigmaOptimisationMod;
import io.netty.buffer.ByteBuf;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * S2C and C2S CustomPayload channel definitions and codecs for Sigma Optimisation.
 */
public final class SigmaPayloads {
    public static final int MAX_STRING_LEN = 512;

    public static final Identifier MAC_DIRECTIVE_ID = SigmaOptimisationMod.id("mac_directive");
    public static final Identifier CLIENT_TELEMETRY_ID = SigmaOptimisationMod.id("client_telemetry");
    public static final Identifier LONG_RANGE_SIGHTING_ID = SigmaOptimisationMod.id("long_range_sighting");
    public static final Identifier PARANOIA_HALLUCINATION_ID = SigmaOptimisationMod.id("paranoia_hallucination");
    public static final Identifier CHASE_OVERLAY_ID = SigmaOptimisationMod.id("chase_overlay");
    public static final Identifier CORRUPTION_STATE_ID = SigmaOptimisationMod.id("corruption_state");
    public static final Identifier SAWTOOTH_FLASH_ID = SigmaOptimisationMod.id("sawtooth_jumpscare");
    public static final Identifier FORCED_EXIT_ID = SigmaOptimisationMod.id("forced_exit");

    private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);

    private SigmaPayloads() {
    }

    public static void registerPayloadTypes() {
        if (!REGISTERED.compareAndSet(false, true)) {
            return;
        }
        PayloadTypeRegistry.clientboundPlay().register(MacDirectivePayload.TYPE, MacDirectivePayload.STREAM_CODEC);
        PayloadTypeRegistry.serverboundPlay().register(ClientTelemetryPayload.TYPE, ClientTelemetryPayload.STREAM_CODEC);
        PayloadTypeRegistry.clientboundPlay().register(LongRangeSightingPayload.TYPE, LongRangeSightingPayload.STREAM_CODEC);
        PayloadTypeRegistry.clientboundPlay().register(ParanoiaHallucinationPayload.TYPE, ParanoiaHallucinationPayload.STREAM_CODEC);
        PayloadTypeRegistry.clientboundPlay().register(ChaseOverlayPayload.TYPE, ChaseOverlayPayload.STREAM_CODEC);
        PayloadTypeRegistry.clientboundPlay().register(CorruptionStatePayload.TYPE, CorruptionStatePayload.STREAM_CODEC);
        PayloadTypeRegistry.clientboundPlay().register(SawtoothFlashPayload.TYPE, SawtoothFlashPayload.STREAM_CODEC);
        PayloadTypeRegistry.clientboundPlay().register(ForcedExitPayload.TYPE, ForcedExitPayload.STREAM_CODEC);
    }

    private static String clampString(String value) {
        if (value == null) {
            return "";
        }
        return value.length() <= MAX_STRING_LEN ? value : value.substring(0, MAX_STRING_LEN);
    }

    private static void writeBoundedUtf(ByteBuf buf, String value) {
        FriendlyByteBuf fbuf = buf instanceof FriendlyByteBuf existing ? existing : new FriendlyByteBuf(buf);
        fbuf.writeUtf(clampString(value), MAX_STRING_LEN);
    }

    private static String readBoundedUtf(ByteBuf buf) {
        FriendlyByteBuf fbuf = buf instanceof FriendlyByteBuf existing ? existing : new FriendlyByteBuf(buf);
        return fbuf.readUtf(MAX_STRING_LEN);
    }

    private static void writeUuid(ByteBuf buf, UUID value) {
        UUID safe = value != null ? value : new UUID(0L, 0L);
        FriendlyByteBuf.writeUUID(buf, safe);
    }

    private static UUID readUuid(ByteBuf buf) {
        return FriendlyByteBuf.readUUID(buf);
    }

    private static <E extends Enum<E>> E readEnumOrdinal(ByteBuf buf, E[] values, E fallback) {
        int ordinal = buf.readInt();
        if (ordinal < 0 || ordinal >= values.length) {
            return fallback;
        }
        return values[ordinal];
    }

    public record MacDirectivePayload(
            Action action,
            float floatParam,
            int intParam,
            String textParam
    ) implements CustomPacketPayload {
        public static final CustomPacketPayload.Type<MacDirectivePayload> TYPE =
                new CustomPacketPayload.Type<>(MAC_DIRECTIVE_ID);

        public static final StreamCodec<FriendlyByteBuf, MacDirectivePayload> STREAM_CODEC = StreamCodec.of(
                (buf, payload) -> {
                    buf.writeInt(payload.action().ordinal());
                    buf.writeFloat(payload.floatParam());
                    buf.writeInt(payload.intParam());
                    writeBoundedUtf(buf, payload.textParam());
                },
                buf -> new MacDirectivePayload(
                        readEnumOrdinal(buf, Action.values(), Action.RESTORE_ALL),
                        buf.readFloat(),
                        buf.readInt(),
                        readBoundedUtf(buf)
                )
        );

        public MacDirectivePayload {
            action = action != null ? action : Action.RESTORE_ALL;
            textParam = clampString(textParam);
        }

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }

        public enum Action {
            SET_BRIGHTNESS,
            PULSE_BRIGHTNESS,
            RESTORE_BRIGHTNESS,
            DIP_VOLUME,
            RESTORE_VOLUME,
            SET_WINDOW_TITLE,
            RESET_WINDOW_TITLE,
            WHISPER_TTS,
            RESTORE_ALL
        }
    }

    public record ClientTelemetryPayload(
            int localHour,
            int localMinute,
            int batteryPercent,
            boolean onBatteryPower,
            boolean macOs,
            boolean ffmAvailable
    ) implements CustomPacketPayload {
        public static final CustomPacketPayload.Type<ClientTelemetryPayload> TYPE =
                new CustomPacketPayload.Type<>(CLIENT_TELEMETRY_ID);

        public static final StreamCodec<FriendlyByteBuf, ClientTelemetryPayload> STREAM_CODEC = StreamCodec.of(
                (buf, payload) -> {
                    buf.writeInt(payload.localHour());
                    buf.writeInt(payload.localMinute());
                    buf.writeInt(payload.batteryPercent());
                    buf.writeBoolean(payload.onBatteryPower());
                    buf.writeBoolean(payload.macOs());
                    buf.writeBoolean(payload.ffmAvailable());
                },
                buf -> new ClientTelemetryPayload(
                        buf.readInt(),
                        buf.readInt(),
                        buf.readInt(),
                        buf.readBoolean(),
                        buf.readBoolean(),
                        buf.readBoolean()
                )
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record LongRangeSightingPayload(
            boolean active,
            int sightingId,
            double x,
            double y,
            double z,
            float yaw,
            float pitch,
            byte variant,
            int durationTicks
    ) implements CustomPacketPayload {
        public static final CustomPacketPayload.Type<LongRangeSightingPayload> TYPE =
                new CustomPacketPayload.Type<>(LONG_RANGE_SIGHTING_ID);

        public static final StreamCodec<FriendlyByteBuf, LongRangeSightingPayload> STREAM_CODEC = StreamCodec.of(
                (buf, payload) -> {
                    buf.writeBoolean(payload.active());
                    buf.writeInt(payload.sightingId());
                    buf.writeDouble(payload.x());
                    buf.writeDouble(payload.y());
                    buf.writeDouble(payload.z());
                    buf.writeFloat(payload.yaw());
                    buf.writeFloat(payload.pitch());
                    buf.writeByte(payload.variant());
                    buf.writeInt(payload.durationTicks());
                },
                buf -> new LongRangeSightingPayload(
                        buf.readBoolean(),
                        buf.readInt(),
                        buf.readDouble(),
                        buf.readDouble(),
                        buf.readDouble(),
                        buf.readFloat(),
                        buf.readFloat(),
                        buf.readByte(),
                        buf.readInt()
                )
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record ParanoiaHallucinationPayload(
            Kind kind,
            int blockX,
            int blockY,
            int blockZ,
            UUID subjectPlayerUuid,
            String text,
            int durationTicks
    ) implements CustomPacketPayload {
        public static final CustomPacketPayload.Type<ParanoiaHallucinationPayload> TYPE =
                new CustomPacketPayload.Type<>(PARANOIA_HALLUCINATION_ID);

        public static final StreamCodec<FriendlyByteBuf, ParanoiaHallucinationPayload> STREAM_CODEC = StreamCodec.of(
                (buf, payload) -> {
                    buf.writeInt(payload.kind().ordinal());
                    buf.writeInt(payload.blockX());
                    buf.writeInt(payload.blockY());
                    buf.writeInt(payload.blockZ());
                    writeUuid(buf, payload.subjectPlayerUuid());
                    writeBoundedUtf(buf, payload.text());
                    buf.writeInt(payload.durationTicks());
                },
                buf -> new ParanoiaHallucinationPayload(
                        readEnumOrdinal(buf, Kind.values(), Kind.CLEAR_ALL),
                        buf.readInt(),
                        buf.readInt(),
                        buf.readInt(),
                        readUuid(buf),
                        readBoundedUtf(buf),
                        buf.readInt()
                )
        );

        public ParanoiaHallucinationPayload {
            kind = kind != null ? kind : Kind.CLEAR_ALL;
            subjectPlayerUuid = subjectPlayerUuid != null ? subjectPlayerUuid : new UUID(0L, 0L);
            text = clampString(text);
        }

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }

        public enum Kind {
            PHANTOM_SIGN,
            PHANTOM_TORCH,
            FAKE_WHISPER,
            FAKE_LEAVE,
            TWISTED_NECK_STARE,
            CLEAR_ALL
        }
    }

    public record ChaseOverlayPayload(
            boolean active,
            float redVignetteIntensity,
            float staticNoiseIntensity,
            float fovMultiplier,
            boolean hideHud,
            int durationTicks
    ) implements CustomPacketPayload {
        public static final CustomPacketPayload.Type<ChaseOverlayPayload> TYPE =
                new CustomPacketPayload.Type<>(CHASE_OVERLAY_ID);

        public static final StreamCodec<FriendlyByteBuf, ChaseOverlayPayload> STREAM_CODEC = StreamCodec.of(
                (buf, payload) -> {
                    buf.writeBoolean(payload.active());
                    buf.writeFloat(payload.redVignetteIntensity());
                    buf.writeFloat(payload.staticNoiseIntensity());
                    buf.writeFloat(payload.fovMultiplier());
                    buf.writeBoolean(payload.hideHud());
                    buf.writeInt(payload.durationTicks());
                },
                buf -> new ChaseOverlayPayload(
                        buf.readBoolean(),
                        buf.readFloat(),
                        buf.readFloat(),
                        buf.readFloat(),
                        buf.readBoolean(),
                        buf.readInt()
                )
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record CorruptionStatePayload(
            int actNumber,
            float cameraRollDegrees,
            long itemTextureSwapSeed,
            float deepFryIntensity,
            float moonScale,
            byte moonMode
    ) implements CustomPacketPayload {
        public static final CustomPacketPayload.Type<CorruptionStatePayload> TYPE =
                new CustomPacketPayload.Type<>(CORRUPTION_STATE_ID);

        public static final StreamCodec<FriendlyByteBuf, CorruptionStatePayload> STREAM_CODEC = StreamCodec.of(
                (buf, payload) -> {
                    buf.writeInt(payload.actNumber());
                    buf.writeFloat(payload.cameraRollDegrees());
                    buf.writeLong(payload.itemTextureSwapSeed());
                    buf.writeFloat(payload.deepFryIntensity());
                    buf.writeFloat(payload.moonScale());
                    buf.writeByte(payload.moonMode());
                },
                buf -> new CorruptionStatePayload(
                        buf.readInt(),
                        buf.readFloat(),
                        buf.readLong(),
                        buf.readFloat(),
                        buf.readFloat(),
                        buf.readByte()
                )
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record SawtoothFlashPayload(
            float startFreqHz,
            float endFreqHz,
            int durationMs,
            float gainScale,
            boolean maxBrightnessFlash,
            byte variant
    ) implements CustomPacketPayload {
        public static final CustomPacketPayload.Type<SawtoothFlashPayload> TYPE =
                new CustomPacketPayload.Type<>(SAWTOOTH_FLASH_ID);

        public static final StreamCodec<FriendlyByteBuf, SawtoothFlashPayload> STREAM_CODEC = StreamCodec.of(
                (buf, payload) -> {
                    buf.writeFloat(payload.startFreqHz());
                    buf.writeFloat(payload.endFreqHz());
                    buf.writeInt(payload.durationMs());
                    buf.writeFloat(payload.gainScale());
                    buf.writeBoolean(payload.maxBrightnessFlash());
                    buf.writeByte(payload.variant());
                },
                buf -> new SawtoothFlashPayload(
                        buf.readFloat(),
                        buf.readFloat(),
                        buf.readInt(),
                        buf.readFloat(),
                        buf.readBoolean(),
                        buf.readByte()
                )
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record ForcedExitPayload(
            String disconnectMessage,
            boolean writeCacheFlag,
            String postExitWhisper
    ) implements CustomPacketPayload {
        public static final CustomPacketPayload.Type<ForcedExitPayload> TYPE =
                new CustomPacketPayload.Type<>(FORCED_EXIT_ID);

        public static final StreamCodec<FriendlyByteBuf, ForcedExitPayload> STREAM_CODEC = StreamCodec.of(
                (buf, payload) -> {
                    writeBoundedUtf(buf, payload.disconnectMessage());
                    buf.writeBoolean(payload.writeCacheFlag());
                    writeBoundedUtf(buf, payload.postExitWhisper());
                },
                buf -> new ForcedExitPayload(
                        readBoundedUtf(buf),
                        buf.readBoolean(),
                        readBoundedUtf(buf)
                )
        );

        public ForcedExitPayload {
            disconnectMessage = clampString(disconnectMessage);
            postExitWhisper = clampString(postExitWhisper);
        }

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }
}
