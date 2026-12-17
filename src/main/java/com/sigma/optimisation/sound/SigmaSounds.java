package com.sigma.optimisation.sound;

import com.sigma.optimisation.SigmaOptimisationMod;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvent;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Custom SoundEvent registrations for Sigma Optimisation.
 */
public final class SigmaSounds {
    public static final Identifier CALIB_CHIME_01_ID = SigmaOptimisationMod.id("calib_chime_01");
    public static final SoundEvent CALIB_CHIME_01 = SoundEvent.createVariableRangeEvent(CALIB_CHIME_01_ID);

    private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);

    private SigmaSounds() {
    }

    public static void register() {
        if (!REGISTERED.compareAndSet(false, true)) {
            return;
        }
        if (!BuiltInRegistries.SOUND_EVENT.containsKey(CALIB_CHIME_01_ID)) {
            Registry.register(BuiltInRegistries.SOUND_EVENT, CALIB_CHIME_01_ID, CALIB_CHIME_01);
        }
        SigmaOptimisationMod.LOGGER.info("[SigmaOptimisation] Registered sound event {}", CALIB_CHIME_01_ID);
    }
}
