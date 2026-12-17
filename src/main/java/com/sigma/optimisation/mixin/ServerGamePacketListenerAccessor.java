package com.sigma.optimisation.mixin;

import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes vanilla ServerGamePacketListenerImpl floating counters so safe
 * Act 3 noclip void-fall resets anti-fly-kick state every tick.
 */
@Mixin(ServerGamePacketListenerImpl.class)
public interface ServerGamePacketListenerAccessor {
    @Accessor("aboveGroundTickCount")
    void sigma$setAboveGroundTickCount(int value);

    @Accessor("clientIsFloating")
    void sigma$setClientIsFloating(boolean value);

    @Accessor("aboveGroundVehicleTickCount")
    void sigma$setAboveGroundVehicleTickCount(int value);

    @Accessor("clientVehicleIsFloating")
    void sigma$setClientVehicleIsFloating(boolean value);
}
