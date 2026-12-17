package com.sigma.optimisation.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.sigma.optimisation.config.PlayerDossier;
import com.sigma.optimisation.config.PlayerRegistry;
import com.sigma.optimisation.config.SettingsManager;
import com.sigma.optimisation.config.SigmaSettings;
import com.sigma.optimisation.config.gui.AdminGuiPage;
import com.sigma.optimisation.config.gui.SigmaConfigGui;
import com.sigma.optimisation.director.ActivePlayerEvaluator;
import com.sigma.optimisation.director.AiDirectorCoordinator;
import com.sigma.optimisation.director.DirectorTriggerRegistry;
import com.sigma.optimisation.director.HorrorAct;
import com.sigma.optimisation.director.HorrorSuppressionManager;
import com.sigma.optimisation.director.WorldHorrorState;
import com.sigma.optimisation.entity.DankSheepEntity;
import com.sigma.optimisation.entity.HerobrineEntity;
import com.sigma.optimisation.entity.SigmaEntities;
import com.sigma.optimisation.event.Act3CorruptionManager;
import com.sigma.optimisation.event.Act4BanishmentManager;
import com.sigma.optimisation.event.LongRangeProxyManager;
import com.sigma.optimisation.network.ServerNetworkHandler;
import com.sigma.optimisation.sound.SigmaSounds;
import com.sigma.optimisation.voice.SigmaVoicechatPlugin;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * OP-only (/sigma and /so) command tree. Root permission gate ensures non-operators
 * see zero commands and zero tab completions.
 */
public final class SigmaCommands {
    private static final SuggestionProvider<CommandSourceStack> ACT_SUGGESTIONS = (context, builder) -> {
        for (HorrorAct act : HorrorAct.values()) {
            builder.suggest(act.getId());
        }
        return builder.buildFuture();
    };

    private static final SuggestionProvider<CommandSourceStack> TRIGGER_SUGGESTIONS = (context, builder) -> {
        for (DirectorTriggerRegistry.TriggerId id : DirectorTriggerRegistry.TriggerId.values()) {
            builder.suggest(id.getId());
        }
        return builder.buildFuture();
    };

    private static final SuggestionProvider<CommandSourceStack> DOSSIER_TARGET_SUGGESTIONS = (context, builder) -> {
        Set<String> names = new LinkedHashSet<>();
        for (PlayerDossier d : PlayerRegistry.getInstance().getAllDossiers()) {
            if (d.username != null && !d.username.isBlank()) {
                names.add(d.username);
            } else if (!d.getPrimaryKey().isBlank()) {
                names.add(d.getPrimaryKey());
            }
        }
        MinecraftServer server = context.getSource().getServer();
        if (server != null) {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                names.add(player.getName().getString());
            }
        }
        return SharedSuggestionProvider.suggest(names, builder);
    };

    private static final SuggestionProvider<CommandSourceStack> ENTITY_KIND_SUGGESTIONS = (context, builder) ->
            SharedSuggestionProvider.suggest(List.of("stalking", "glitched", "dank_sheep"), builder);

    private SigmaCommands() {
    }

    public static void register() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            dispatcher.register(buildRootCommand("sigma"));
            dispatcher.register(buildRootCommand("so"));
        });
    }

    public static LiteralArgumentBuilder<CommandSourceStack> buildRootCommand(String rootName) {
        return Commands.literal(rootName)
                .requires(source -> source.permissions().hasPermission(Permissions.COMMANDS_MODERATOR))
                .executes(SigmaCommands::executeStatus)
                .then(Commands.literal("config")
                        .executes(SigmaCommands::executeConfigOpen)
                        .then(Commands.literal("reload").executes(SigmaCommands::executeReload))
                        .then(Commands.literal("save").executes(SigmaCommands::executeSave)))
                .then(Commands.literal("reload").executes(SigmaCommands::executeReload))
                .then(Commands.literal("state").executes(SigmaCommands::executeState))
                .then(Commands.literal("act")
                        .then(Commands.literal("set")
                                .then(Commands.argument("act", StringArgumentType.word())
                                        .suggests(ACT_SUGGESTIONS)
                                        .executes(SigmaCommands::executeActSet))))
                .then(Commands.literal("dossier")
                        .then(Commands.literal("list").executes(SigmaCommands::executeDossierList))
                        .then(Commands.literal("preseed")
                                .then(Commands.argument("username", StringArgumentType.word())
                                        .then(Commands.argument("realName", StringArgumentType.string())
                                                .executes(SigmaCommands::executeDossierPreseed))))
                        .then(Commands.literal("setname")
                                .then(Commands.argument("player", StringArgumentType.string())
                                        .suggests(DOSSIER_TARGET_SUGGESTIONS)
                                        .then(Commands.argument("realName", StringArgumentType.string())
                                                .executes(SigmaCommands::executeDossierSetName))))
                        .then(Commands.literal("addnick")
                                .then(Commands.argument("player", StringArgumentType.string())
                                        .suggests(DOSSIER_TARGET_SUGGESTIONS)
                                        .then(Commands.argument("nickname", StringArgumentType.string())
                                                .executes(SigmaCommands::executeDossierAddNick))))
                        .then(Commands.literal("removenick")
                                .then(Commands.argument("player", StringArgumentType.string())
                                        .suggests(DOSSIER_TARGET_SUGGESTIONS)
                                        .then(Commands.argument("nickname", StringArgumentType.string())
                                                .executes(SigmaCommands::executeDossierRemoveNick))))
                        .then(Commands.literal("exempt")
                                .then(Commands.argument("player", StringArgumentType.string())
                                        .suggests(DOSSIER_TARGET_SUGGESTIONS)
                                        .then(Commands.argument("enabled", BoolArgumentType.bool())
                                                .executes(SigmaCommands::executeDossierExempt))))
                        .then(Commands.literal("jumpscared")
                                .then(Commands.argument("player", StringArgumentType.string())
                                        .suggests(DOSSIER_TARGET_SUGGESTIONS)
                                        .then(Commands.argument("enabled", BoolArgumentType.bool())
                                                .executes(SigmaCommands::executeDossierJumpscared))))
                        .then(Commands.literal("forceact2")
                                .then(Commands.argument("player", StringArgumentType.string())
                                        .suggests(DOSSIER_TARGET_SUGGESTIONS)
                                        .then(Commands.argument("enabled", BoolArgumentType.bool())
                                                .executes(SigmaCommands::executeDossierForceAct2))))
                        .then(Commands.literal("keepsake")
                                .then(Commands.argument("player", StringArgumentType.string())
                                        .suggests(DOSSIER_TARGET_SUGGESTIONS)
                                        .then(Commands.argument("enabled", BoolArgumentType.bool())
                                                .executes(SigmaCommands::executeDossierKeepsake))))
                        .then(Commands.literal("note")
                                .then(Commands.argument("player", StringArgumentType.string())
                                        .suggests(DOSSIER_TARGET_SUGGESTIONS)
                                        .then(Commands.argument("note", StringArgumentType.greedyString())
                                                .executes(SigmaCommands::executeDossierNote)))))
                .then(Commands.literal("trigger")
                        .then(Commands.argument("triggerId", StringArgumentType.word())
                                .suggests(TRIGGER_SUGGESTIONS)
                                .executes(context -> executeTrigger(context, null))
                                .then(Commands.argument("player", EntityArgument.player())
                                        .executes(context -> executeTrigger(context, EntityArgument.getPlayer(context, "player"))))))
                .then(Commands.literal("entity")
                        .then(Commands.literal("spawn")
                                .then(Commands.argument("kind", StringArgumentType.word())
                                        .suggests(ENTITY_KIND_SUGGESTIONS)
                                        .executes(context -> executeEntitySpawn(context, null))
                                        .then(Commands.argument("player", EntityArgument.player())
                                                .executes(context -> executeEntitySpawn(context, EntityArgument.getPlayer(context, "player"))))))
                        .then(Commands.literal("clear")
                                .executes(SigmaCommands::executeEntityClear)))
                .then(Commands.literal("director")
                        .then(Commands.literal("status").executes(SigmaCommands::executeDirectorStatus))
                        .then(Commands.literal("wake")
                                .executes(context -> executeDirectorWake(context, "manual"))
                                .then(Commands.argument("reason", StringArgumentType.word())
                                        .executes(context -> executeDirectorWake(context, StringArgumentType.getString(context, "reason")))))
                        .then(Commands.literal("reconnect").executes(SigmaCommands::executeDirectorReconnect)))
                .then(Commands.literal("smoke")
                        .then(Commands.literal("svc")
                                .then(Commands.literal("status").executes(SigmaCommands::executeSvcStatus))
                                .then(Commands.literal("mute")
                                        .then(Commands.argument("player", EntityArgument.player())
                                                .then(Commands.argument("enabled", BoolArgumentType.bool())
                                                        .executes(SigmaCommands::executeSvcMute))))
                                .then(Commands.literal("tone").executes(SigmaCommands::executeSvcTone))));
    }

    private static int executeStatus(CommandContext<CommandSourceStack> context) {
        MinecraftServer server = context.getSource().getServer();
        SigmaSettings settings = SettingsManager.getInstance().get();
        String stateSuffix = "";
        if (server != null) {
            WorldHorrorState state = WorldHorrorState.get(server);
            stateSuffix = String.format(
                    Locale.ROOT,
                    " act=%s moon=%s paused=%s",
                    state.getCurrentAct().getId(),
                    state.getActiveMoon().getId(),
                    state.isDirectorPaused()
            );
        }
        String msg = String.format(
                Locale.ROOT,
                "[SigmaOptimisation] Active (master=%s, dossiers=%d%s). Subcommands: config | config reload | state | act set | dossier | trigger | director | smoke svc",
                settings.core.masterEnabled,
                PlayerRegistry.getInstance().getAllDossiers().size(),
                stateSuffix
        );
        context.getSource().sendSuccess(() -> Component.literal(msg), false);
        return Command.SINGLE_SUCCESS;
    }

    private static int executeConfigOpen(CommandContext<CommandSourceStack> context) {
        CommandSourceStack source = context.getSource();
        if (source.isPlayer()) {
            ServerPlayer player = source.getPlayer();
            if (player != null && SigmaConfigGui.openFor(player, AdminGuiPage.HUB)) {
                return Command.SINGLE_SUCCESS;
            }
        }
        SigmaSettings s = SettingsManager.getInstance().get();
        source.sendSuccess(() -> Component.literal(String.format(
                Locale.ROOT,
                "[SigmaOptimisation] Config summary (console mode): master=%s tier1=%s(%d%%) tier2=%s tier3=%s act3=%s mac=%s sawtoothMax=%.1fdBFS",
                s.core.masterEnabled,
                s.tier1.enabled,
                s.tier1.baseChancePercent,
                s.tier2.enabled,
                s.tier3.enabled,
                s.endgame.act3CorruptionEnabled,
                s.integration.macBridgeEnabled,
                s.integration.sawtoothMaxDbfs
        )), false);
        return Command.SINGLE_SUCCESS;
    }

    private static int executeReload(CommandContext<CommandSourceStack> context) {
        SigmaSettings reloaded = SettingsManager.getInstance().reload();
        PlayerRegistry.getInstance().reload();
        AiDirectorCoordinator.getInstance().onSettingsReloaded(reloaded);
        MinecraftServer server = context.getSource().getServer();
        if (server != null) {
            WorldHorrorState state = WorldHorrorState.get(server);
            ServerNetworkHandler.broadcastCorruptionState(server, state, reloaded);
        }
        context.getSource().sendSuccess(
                () -> Component.literal(String.format(
                        Locale.ROOT,
                        "[SigmaOptimisation] Hot-reloaded settings.json (tier1Base=%d%%) and players.json (%d dossiers).",
                        reloaded.tier1.baseChancePercent,
                        PlayerRegistry.getInstance().getAllDossiers().size()
                )),
                true
        );
        return Command.SINGLE_SUCCESS;
    }

    private static int executeSave(CommandContext<CommandSourceStack> context) {
        SettingsManager.getInstance().save();
        PlayerRegistry.getInstance().save();
        context.getSource().sendSuccess(
                () -> Component.literal("[SigmaOptimisation] Saved settings.json and players.json."),
                true
        );
        return Command.SINGLE_SUCCESS;
    }

    private static int executeState(CommandContext<CommandSourceStack> context) {
        MinecraftServer server = context.getSource().getServer();
        WorldHorrorState state = WorldHorrorState.get(server);
        SigmaSettings settings = SettingsManager.getInstance().get();
        Set<UUID> onlineUuids = new LinkedHashSet<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            onlineUuids.add(player.getUUID());
        }
        ActivePlayerEvaluator.GateEvaluation act3Gate = ActivePlayerEvaluator.evaluateAct3Gate(
                PlayerRegistry.getInstance().getAllDossiers(),
                onlineUuids,
                settings.core,
                state,
                System.currentTimeMillis()
        );
        ActivePlayerEvaluator.GateEvaluation act4Gate = ActivePlayerEvaluator.evaluateAct4KeepsakeGate(
                PlayerRegistry.getInstance().getAllDossiers(),
                onlineUuids,
                settings.core,
                state
        );
        context.getSource().sendSuccess(() -> Component.literal(String.format(
                Locale.ROOT,
                "[SigmaOptimisation] State: act=%s tension=%.1f moon=%s paused=%s banished=%s epiloguePending=%s sightings=%d chases=%d jumpscares=%d act3Gate=%s(%d/%d) act4Gate=%s(%d/%d)",
                state.getCurrentAct().getId(),
                state.getGlobalTension(),
                state.getActiveMoon().getId(),
                state.isDirectorPaused(),
                state.isShrineBanished(),
                state.isEpilogueWhisperPending(),
                state.getTotalSightingsTriggered(),
                state.getTotalChasesTriggered(),
                state.getTotalJumpscaresCompleted(),
                act3Gate.unlocked(),
                act3Gate.completedCount(),
                act3Gate.activeCount(),
                act4Gate.unlocked(),
                act4Gate.completedCount(),
                act4Gate.activeCount()
        )), false);
        return Command.SINGLE_SUCCESS;
    }

    private static int executeActSet(CommandContext<CommandSourceStack> context) {
        String raw = StringArgumentType.getString(context, "act");
        Optional<HorrorAct> actOpt = HorrorAct.fromString(raw);
        if (actOpt.isEmpty()) {
            context.getSource().sendFailure(Component.literal("[SigmaOptimisation] Unknown act: " + raw));
            return 0;
        }
        MinecraftServer server = context.getSource().getServer();
        WorldHorrorState state = WorldHorrorState.get(server);
        SigmaSettings settings = SettingsManager.getInstance().get();
        HorrorAct act = actOpt.get();
        if (act == HorrorAct.ACT_1_UNSETTLING || act == HorrorAct.ACT_2_ESCALATION) {
            state.setShrineBanished(false);
            state.setEpilogueWhisperPending(false, 0L);
            state.clearShrineActive();
            Act3CorruptionManager.getInstance().clearAll(server);
            Act4BanishmentManager.getInstance().cancelClimax(server);
        }
        state.setCurrentAct(act, System.currentTimeMillis());
        ServerNetworkHandler.broadcastCorruptionState(server, state, settings);
        if (act == HorrorAct.ACT_3_CORRUPTION) {
            state.setShrineBanished(false);
            Act3CorruptionManager.getInstance().onEnterAct3(server, state, settings);
        } else if (act == HorrorAct.ACT_4_BANISHMENT) {
            state.setShrineBanished(false);
            Act4BanishmentManager.getInstance().onEnterAct4(server, state, settings);
        }
        context.getSource().sendSuccess(
                () -> Component.literal("[SigmaOptimisation] Set current Act to " + act.getDisplayName()),
                true
        );
        return Command.SINGLE_SUCCESS;
    }

    private static int executeDossierList(CommandContext<CommandSourceStack> context) {
        List<PlayerDossier> list = PlayerRegistry.getInstance().getAllDossiers();
        if (list.isEmpty()) {
            context.getSource().sendSuccess(
                    () -> Component.literal("[SigmaOptimisation] Player dossiers: (empty)"),
                    false
            );
            return Command.SINGLE_SUCCESS;
        }
        StringBuilder sb = new StringBuilder("[SigmaOptimisation] Player dossiers (").append(list.size()).append("):");
        for (PlayerDossier d : list) {
            sb.append("\n - key=").append(d.getPrimaryKey())
                    .append(" user=").append(d.username.isBlank() ? "-" : d.username)
                    .append(" real=").append(d.realName.isBlank() ? "-" : d.realName)
                    .append(" nicks=").append(d.nicknames)
                    .append(" exempt=").append(d.exempt)
                    .append(" jumpscared=").append(d.jumpscared)
                    .append(" forceAct2=").append(d.forceCompleteAct2)
                    .append(" keepsake=").append(d.keepsakeCollected)
                    .append(" playtime=").append(d.totalPlaytimeSeconds).append("s");
        }
        context.getSource().sendSuccess(() -> Component.literal(sb.toString()), false);
        return Command.SINGLE_SUCCESS;
    }

    private static int executeDossierPreseed(CommandContext<CommandSourceStack> context) {
        String username = StringArgumentType.getString(context, "username");
        String realName = StringArgumentType.getString(context, "realName");
        PlayerDossier dossier = PlayerRegistry.getInstance().preseed(username, realName);
        context.getSource().sendSuccess(
                () -> Component.literal(String.format(
                        Locale.ROOT,
                        "[SigmaOptimisation] Pre-seeded player '%s' with realName='%s' (key=%s)",
                        dossier.username,
                        dossier.realName,
                        dossier.getPrimaryKey()
                )),
                true
        );
        return Command.SINGLE_SUCCESS;
    }

    private static int executeDossierSetName(CommandContext<CommandSourceStack> context) {
        String target = StringArgumentType.getString(context, "player");
        String realName = StringArgumentType.getString(context, "realName");
        PlayerDossier dossier = PlayerRegistry.getInstance()
                .setRealName(target, realName)
                .orElseGet(() -> PlayerRegistry.getInstance().preseed(target, realName));
        context.getSource().sendSuccess(
                () -> Component.literal(String.format(
                        Locale.ROOT,
                        "[SigmaOptimisation] Set realName for '%s' -> '%s'",
                        dossier.getPrimaryKey(),
                        dossier.realName
                )),
                true
        );
        return Command.SINGLE_SUCCESS;
    }

    private static int executeDossierAddNick(CommandContext<CommandSourceStack> context) {
        String target = StringArgumentType.getString(context, "player");
        String nick = StringArgumentType.getString(context, "nickname");
        Optional<PlayerDossier> updated = PlayerRegistry.getInstance().addNickname(target, nick);
        if (updated.isEmpty()) {
            context.getSource().sendFailure(Component.literal("[SigmaOptimisation] No dossier found for '" + target + "'."));
            return 0;
        }
        context.getSource().sendSuccess(
                () -> Component.literal("[SigmaOptimisation] Nicknames for '" + target + "': " + updated.get().nicknames),
                true
        );
        return Command.SINGLE_SUCCESS;
    }

    private static int executeDossierRemoveNick(CommandContext<CommandSourceStack> context) {
        String target = StringArgumentType.getString(context, "player");
        String nick = StringArgumentType.getString(context, "nickname");
        Optional<PlayerDossier> updated = PlayerRegistry.getInstance().removeNickname(target, nick);
        if (updated.isEmpty()) {
            context.getSource().sendFailure(Component.literal("[SigmaOptimisation] No dossier found for '" + target + "'."));
            return 0;
        }
        context.getSource().sendSuccess(
                () -> Component.literal("[SigmaOptimisation] Nicknames for '" + target + "': " + updated.get().nicknames),
                true
        );
        return Command.SINGLE_SUCCESS;
    }

    private static int executeDossierExempt(CommandContext<CommandSourceStack> context) {
        String target = StringArgumentType.getString(context, "player");
        boolean enabled = BoolArgumentType.getBool(context, "enabled");
        Optional<PlayerDossier> updated = PlayerRegistry.getInstance().setExempt(target, enabled);
        if (updated.isEmpty()) {
            context.getSource().sendFailure(Component.literal("[SigmaOptimisation] No dossier found for '" + target + "'."));
            return 0;
        }
        context.getSource().sendSuccess(
                () -> Component.literal("[SigmaOptimisation] Set exempt=" + enabled + " for " + updated.get().getEffectiveDisplayName()),
                true
        );
        return Command.SINGLE_SUCCESS;
    }

    private static int executeDossierJumpscared(CommandContext<CommandSourceStack> context) {
        String target = StringArgumentType.getString(context, "player");
        boolean enabled = BoolArgumentType.getBool(context, "enabled");
        Optional<PlayerDossier> updated = PlayerRegistry.getInstance().setJumpscared(target, enabled);
        if (updated.isEmpty()) {
            context.getSource().sendFailure(Component.literal("[SigmaOptimisation] No dossier found for '" + target + "'."));
            return 0;
        }
        context.getSource().sendSuccess(
                () -> Component.literal("[SigmaOptimisation] Set jumpscared=" + enabled + " for " + updated.get().getEffectiveDisplayName()),
                true
        );
        return Command.SINGLE_SUCCESS;
    }

    private static int executeDossierForceAct2(CommandContext<CommandSourceStack> context) {
        String target = StringArgumentType.getString(context, "player");
        boolean enabled = BoolArgumentType.getBool(context, "enabled");
        Optional<PlayerDossier> updated = PlayerRegistry.getInstance().setForceCompleteAct2(target, enabled);
        if (updated.isEmpty()) {
            context.getSource().sendFailure(Component.literal("[SigmaOptimisation] No dossier found for '" + target + "'."));
            return 0;
        }
        context.getSource().sendSuccess(
                () -> Component.literal("[SigmaOptimisation] Set forceCompleteAct2=" + enabled + " for " + updated.get().getEffectiveDisplayName()),
                true
        );
        return Command.SINGLE_SUCCESS;
    }

    private static int executeDossierKeepsake(CommandContext<CommandSourceStack> context) {
        String target = StringArgumentType.getString(context, "player");
        boolean enabled = BoolArgumentType.getBool(context, "enabled");
        Optional<PlayerDossier> updated = PlayerRegistry.getInstance().setKeepsakeCollected(target, enabled);
        if (updated.isEmpty()) {
            context.getSource().sendFailure(Component.literal("[SigmaOptimisation] No dossier found for '" + target + "'."));
            return 0;
        }
        context.getSource().sendSuccess(
                () -> Component.literal("[SigmaOptimisation] Set keepsakeCollected=" + enabled + " for " + updated.get().getEffectiveDisplayName()),
                true
        );
        return Command.SINGLE_SUCCESS;
    }

    private static int executeDossierNote(CommandContext<CommandSourceStack> context) {
        String target = StringArgumentType.getString(context, "player");
        String note = StringArgumentType.getString(context, "note");
        Optional<PlayerDossier> updated = PlayerRegistry.getInstance().addNote(target, note);
        if (updated.isEmpty()) {
            context.getSource().sendFailure(Component.literal("[SigmaOptimisation] No dossier found for '" + target + "'."));
            return 0;
        }
        context.getSource().sendSuccess(
                () -> Component.literal("[SigmaOptimisation] Added dossier note for " + updated.get().getEffectiveDisplayName()
                        + " (total=" + updated.get().notes.size() + ")"),
                true
        );
        return Command.SINGLE_SUCCESS;
    }

    private static int executeTrigger(CommandContext<CommandSourceStack> context, ServerPlayer explicitTarget) {
        String rawId = StringArgumentType.getString(context, "triggerId");
        Optional<DirectorTriggerRegistry.TriggerId> idOpt = DirectorTriggerRegistry.TriggerId.fromString(rawId);
        if (idOpt.isEmpty()) {
            context.getSource().sendFailure(Component.literal("[SigmaOptimisation] Unknown trigger ID: " + rawId));
            return 0;
        }
        MinecraftServer server = context.getSource().getServer();
        WorldHorrorState state = WorldHorrorState.get(server);
        ServerPlayer target = explicitTarget != null ? explicitTarget : context.getSource().getPlayer();
        DirectorTriggerRegistry.TriggerResult result = DirectorTriggerRegistry.getInstance().execute(
                idOpt.get(),
                server,
                target,
                state,
                SettingsManager.getInstance()
        );
        if (!result.executed()) {
            context.getSource().sendFailure(Component.literal("[SigmaOptimisation] " + result.message()));
            return 0;
        }
        context.getSource().sendSuccess(
                () -> Component.literal("[SigmaOptimisation] " + result.message()),
                true
        );
        return Command.SINGLE_SUCCESS;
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

    private static int executeDirectorStatus(CommandContext<CommandSourceStack> context) {
        AiDirectorCoordinator.StatusSnapshot status = AiDirectorCoordinator.getInstance().getStatusSnapshot();
        context.getSource().sendSuccess(
                () -> Component.literal(String.format(
                        Locale.ROOT,
                        "[SigmaOptimisation] Director sidecar: connected=%s running=%s tier=%s model=%s stt=%s(ready=%s, %.1fms) mimicryClips=%d/%d chunks=%d triggers=%d decisions=%d url=%s%s",
                        status.connected(),
                        status.clientRunning(),
                        status.activeTier().getWireId(),
                        status.activeModel(),
                        status.sttBackend(),
                        status.sttReady(),
                        status.lastSttMs(),
                        status.mimicryTotalClips(),
                        status.mimicryBufferedSpeakers(),
                        status.sentAudioChunks(),
                        status.receivedTriggers(),
                        status.receivedDecisions(),
                        status.url(),
                        status.lastError().isBlank() ? "" : " err=" + status.lastError()
                )),
                false
        );
        return Command.SINGLE_SUCCESS;
    }

    private static int executeDirectorWake(CommandContext<CommandSourceStack> context, String reason) {
        MinecraftServer server = context.getSource().getServer();
        String outcome = AiDirectorCoordinator.getInstance().triggerDirectorWake(server, reason, "command", false);
        context.getSource().sendSuccess(
                () -> Component.literal("[SigmaOptimisation] " + outcome),
                true
        );
        return Command.SINGLE_SUCCESS;
    }

    private static int executeDirectorReconnect(CommandContext<CommandSourceStack> context) {
        AiDirectorCoordinator.getInstance().requestReconnect();
        context.getSource().sendSuccess(
                () -> Component.literal("[SigmaOptimisation] Requested director sidecar WebSocket reconnect."),
                true
        );
        return Command.SINGLE_SUCCESS;
    }

    private static int executeEntitySpawn(CommandContext<CommandSourceStack> context, ServerPlayer explicitTarget)
            throws CommandSyntaxException {
        String kind = StringArgumentType.getString(context, "kind").trim().toLowerCase(Locale.ROOT);
        ServerPlayer target = explicitTarget != null ? explicitTarget : context.getSource().getPlayerOrException();
        ServerLevel level = target.level();
        Vec3 look = target.getLookAngle();
        double len = Math.hypot(look.x, look.z);
        double fx = len < 1.0E-4 ? 0.0 : look.x / len;
        double fz = len < 1.0E-4 ? 1.0 : look.z / len;
        Vec3 spawnPos = new Vec3(target.getX() + fx * 8.0, target.getY(), target.getZ() + fz * 8.0);
        float yaw = (float) (Math.toDegrees(Math.atan2(target.getZ() - spawnPos.z, target.getX() - spawnPos.x)) - 90.0);

        switch (kind) {
            case "stalking" -> {
                HerobrineEntity spawned = SigmaEntities.spawnHerobrine(
                        level, spawnPos, yaw, HerobrineEntity.BehaviorState.STALKING, target.getUUID(), 1200);
                if (spawned == null) {
                    context.getSource().sendFailure(Component.literal("[SigmaOptimisation] Failed to spawn stalking entity."));
                    return 0;
                }
                context.getSource().sendSuccess(
                        () -> Component.literal("[SigmaOptimisation] Spawned STALKING figure near " + target.getName().getString()),
                        true);
                return Command.SINGLE_SUCCESS;
            }
            case "glitched" -> {
                HerobrineEntity spawned = SigmaEntities.spawnHerobrine(
                        level, spawnPos, yaw, HerobrineEntity.BehaviorState.GLITCHED_CHASE, target.getUUID(), 600);
                if (spawned == null) {
                    context.getSource().sendFailure(Component.literal("[SigmaOptimisation] Failed to spawn glitched entity."));
                    return 0;
                }
                context.getSource().sendSuccess(
                        () -> Component.literal("[SigmaOptimisation] Spawned GLITCHED figure near " + target.getName().getString()),
                        true);
                return Command.SINGLE_SUCCESS;
            }
            case "dank_sheep" -> {
                DankSheepEntity spawned = SigmaEntities.spawnDankSheep(level, spawnPos, yaw);
                if (spawned == null) {
                    context.getSource().sendFailure(Component.literal("[SigmaOptimisation] Failed to spawn Dank Sheep."));
                    return 0;
                }
                level.playSound(null, spawnPos.x, spawnPos.y, spawnPos.z,
                        SigmaSounds.CALIB_CHIME_01, SoundSource.NEUTRAL, 1.0f, 1.0f);
                context.getSource().sendSuccess(
                        () -> Component.literal("[SigmaOptimisation] Spawned Dank Sheep near " + target.getName().getString()),
                        true);
                return Command.SINGLE_SUCCESS;
            }
            default -> {
                context.getSource().sendFailure(Component.literal("[SigmaOptimisation] Unknown entity kind: " + kind));
                return 0;
            }
        }
    }

    private static int executeEntityClear(CommandContext<CommandSourceStack> context) {
        MinecraftServer server = context.getSource().getServer();
        java.util.Set<Entity> toRemove = new java.util.LinkedHashSet<>();
        if (server != null) {
            for (ServerLevel level : server.getAllLevels()) {
                for (Entity entity : level.getAllEntities()) {
                    if (entity instanceof HerobrineEntity || entity instanceof DankSheepEntity) {
                        toRemove.add(entity);
                    }
                }
            }
        }
        for (HerobrineEntity tracked : HorrorSuppressionManager.getInstance().getActiveHerobrineEntities()) {
            if (tracked != null && !tracked.isRemoved()) {
                toRemove.add(tracked);
            }
        }
        int removed = 0;
        for (Entity entity : toRemove) {
            if (!entity.isRemoved()) {
                entity.discard();
                removed++;
            }
        }
        HorrorSuppressionManager.getInstance().reset();
        LongRangeProxyManager.getInstance().clearAll(server);
        com.sigma.optimisation.event.Tier2SightingManager.getInstance().clearAll(server);
        com.sigma.optimisation.event.AsymmetricParanoiaManager.getInstance().clearAll(server);
        com.sigma.optimisation.event.Tier3ChaseManager.getInstance().clearAll(server);
        com.sigma.optimisation.dimension.VoidPlaneManager.getInstance().returnAllPlayers(server);
        com.sigma.optimisation.event.Tier3PunishmentManager.getInstance().clearAll(server);
        Act3CorruptionManager.getInstance().clearAll(server);
        Act4BanishmentManager.getInstance().cancelClimax(server);
        int finalRemoved = removed;
        context.getSource().sendSuccess(
                () -> Component.literal("[SigmaOptimisation] Cleared " + finalRemoved + " calibration/companion entity(s)."),
                true);
        return Command.SINGLE_SUCCESS;
    }
}
