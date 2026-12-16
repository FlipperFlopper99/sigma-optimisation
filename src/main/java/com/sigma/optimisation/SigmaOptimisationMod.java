package com.sigma.optimisation;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.sigma.optimisation.voice.SigmaVoicechatPlugin;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class SigmaOptimisationMod implements ModInitializer {
    public static final String MOD_ID = "sigma_optimisation";
    public static final Logger LOGGER = LoggerFactory.getLogger("SigmaOptimisation");

    public static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath(MOD_ID, path);
    }

    @Override
    public void onInitialize() {
        LOGGER.info("[SigmaOptimisation] Initializing common runtime modules (MC 26.3)");

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            dispatcher.register(buildRootCommand("sigma"));
            dispatcher.register(buildRootCommand("so"));
        });
    }

    private static LiteralArgumentBuilder<CommandSourceStack> buildRootCommand(String rootName) {
        return Commands.literal(rootName)
                .requires(source -> source.permissions().hasPermission(Permissions.COMMANDS_MODERATOR))
                .executes(context -> {
                    context.getSource().sendSuccess(
                            () -> Component.literal("[SigmaOptimisation] Active. Subcommands: smoke svc status | mute <player> <enabled> | tone"),
                            false
                    );
                    return Command.SINGLE_SUCCESS;
                })
                .then(Commands.literal("smoke")
                        .then(Commands.literal("svc")
                                .then(Commands.literal("status").executes(SigmaOptimisationMod::executeSvcStatus))
                                .then(Commands.literal("mute")
                                        .then(Commands.argument("player", EntityArgument.player())
                                                .then(Commands.argument("enabled", BoolArgumentType.bool())
                                                        .executes(SigmaOptimisationMod::executeSvcMute))))
                                .then(Commands.literal("tone").executes(SigmaOptimisationMod::executeSvcTone))));
    }

    private static int executeSvcStatus(CommandContext<CommandSourceStack> context) {
        SigmaVoicechatPlugin.Stats stats = SigmaVoicechatPlugin.getInstance().getStats();
        context.getSource().sendSuccess(
                () -> Component.literal(String.format(
                        "[SigmaOptimisation] Voice pipeline: ready=%s queue=%d/%d captured=%d dropped=%d cancelled=%d muted=%d",
                        stats.apiReady(),
                        stats.queueDepth(),
                        SigmaVoicechatPlugin.CAPTURE_QUEUE_CAPACITY,
                        stats.capturedPackets(),
                        stats.droppedPackets(),
                        stats.cancelledPackets(),
                        stats.mutedCount()
                )),
                false
        );
        return Command.SINGLE_SUCCESS;
    }

    private static int executeSvcMute(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
        ServerPlayer target = EntityArgument.getPlayer(context, "player");
        boolean enabled = BoolArgumentType.getBool(context, "enabled");
        SigmaVoicechatPlugin.getInstance().setSpeakerMuted(target.getUUID(), enabled);
        context.getSource().sendSuccess(
                () -> Component.literal(String.format(
                        "[SigmaOptimisation] Voice buffer suppression for %s set to %s",
                        target.getName().getString(),
                        enabled
                )),
                true
        );
        return Command.SINGLE_SUCCESS;
    }

    private static int executeSvcTone(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
        ServerPlayer player = context.getSource().getPlayerOrException();
        boolean started = SigmaVoicechatPlugin.getInstance().playLocationalTestTone(player, 6.0);
        if (!started) {
            context.getSource().sendFailure(Component.literal("[SigmaOptimisation] Voice API is not ready on server."));
            return 0;
        }
        context.getSource().sendSuccess(
                () -> Component.literal("[SigmaOptimisation] Playing spatial calibration tone 6 blocks behind player."),
                false
        );
        return Command.SINGLE_SUCCESS;
    }
}
