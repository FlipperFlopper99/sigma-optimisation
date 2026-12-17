package com.sigma.optimisation.config.gui;

import net.minecraft.world.inventory.ContainerInput;

/**
 * Normalized mouse click action for 54-slot Admin GUI slots.
 */
public enum AdminGuiClick {
    LEFT,
    RIGHT,
    SHIFT_LEFT,
    SHIFT_RIGHT;

    public boolean isShift() {
        return this == SHIFT_LEFT || this == SHIFT_RIGHT;
    }

    public boolean isRight() {
        return this == RIGHT || this == SHIFT_RIGHT;
    }

    public static AdminGuiClick fromContainerInput(int button, ContainerInput input) {
        if (input == ContainerInput.QUICK_MOVE) {
            return button == 1 ? SHIFT_RIGHT : SHIFT_LEFT;
        }
        return button == 1 ? RIGHT : LEFT;
    }
}
