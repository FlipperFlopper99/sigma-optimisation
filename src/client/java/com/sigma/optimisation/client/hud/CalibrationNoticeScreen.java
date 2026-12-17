package com.sigma.optimisation.client.hud;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * Minimal pitch-black session notice screen displayed briefly prior to client exit.
 */
public final class CalibrationNoticeScreen extends Screen {
    private final Component noticeMessage;

    public CalibrationNoticeScreen(String message) {
        this(Component.literal(message != null && !message.isBlank() ? message : "you failed"));
    }

    public CalibrationNoticeScreen(Component noticeMessage) {
        super(noticeMessage != null ? noticeMessage : Component.literal("you failed"));
        this.noticeMessage = this.title;
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTicks) {
        graphics.fill(0, 0, this.width, this.height, 0xFF000000);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTicks) {
        super.extractRenderState(graphics, mouseX, mouseY, partialTicks);
        graphics.centeredText(
                this.font,
                this.noticeMessage,
                this.width / 2,
                (this.height - 9) / 2,
                0xFFE0E0E0
        );
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return false;
    }
}
