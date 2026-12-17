package com.sigma.optimisation.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sigma.optimisation.client.hud.ClientCalibrationState;
import com.sigma.optimisation.client.render.ItemAtlasCalibrationHelper;
import com.sigma.optimisation.client.render.Phase0ShaderProbe;
import com.sigma.optimisation.client.render.SkyLunarCalibration;
import com.sigma.optimisation.network.SigmaPayloads;
import net.minecraft.SharedConstants;
import net.minecraft.core.component.DataComponentInitializers;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Milestone7ClientTest {
    private static final List<String> FORBIDDEN_TERMS = List.of(
            "herobrine",
            "jumpscare",
            "haunt",
            "dossier"
    );

    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        BuiltInRegistries.DATA_COMPONENT_INITIALIZERS
                .build(VanillaRegistries.createWorldLookup())
                .forEach(DataComponentInitializers.PendingComponents::apply);
    }

    @AfterEach
    void resetClientState() {
        ClientCalibrationState.resetAll();
    }

    @Test
    void renderpearlPostEffectShaderAndJsonProfilesAreValidAndStealthCompliant() throws IOException {
        Path shaderPath = Path.of("src/client/resources/assets/sigma_optimisation/shaders/post/lut_calib.fsh");
        assertTrue(Files.exists(shaderPath), "Missing lut_calib.fsh");
        String shaderText = Files.readString(shaderPath, StandardCharsets.UTF_8);
        assertTrue(shaderText.contains("#version 330"));
        assertTrue(shaderText.contains("GL_ARB_separate_shader_objects"));
        assertTrue(shaderText.contains("#include <minecraft:globals.glsl>"));
        assertTrue(shaderText.contains("SamplerInfo"));
        assertTrue(shaderText.contains("LutConfig"));
        assertTrue(shaderText.contains("GameTime"));
        assertStealthClean("lut_calib.fsh", shaderText);

        Path postDir = Path.of("src/client/resources/assets/sigma_optimisation/post_effect");
        double lowIntensity = parseAndValidatePostEffectProfile(postDir.resolve("lut_calib_low.json"));
        double medIntensity = parseAndValidatePostEffectProfile(postDir.resolve("lut_calib.json"));
        double highIntensity = parseAndValidatePostEffectProfile(postDir.resolve("lut_calib_high.json"));
        assertTrue(lowIntensity > 0.0 && lowIntensity < medIntensity && medIntensity < highIntensity,
                "Expected strictly increasing LUT intensities across low/med/high profiles");

        assertEquals("minecraft:end_of_frame", Phase0ShaderProbe.DEFAULT_END_OF_FRAME.toString());
        assertEquals(Phase0ShaderProbe.DEFAULT_END_OF_FRAME, Phase0ShaderProbe.selectPostEffectForContrast(0.0f));
        assertEquals(Phase0ShaderProbe.DEFAULT_END_OF_FRAME, Phase0ShaderProbe.selectPostEffectForContrast(0.01f));
        assertEquals(Phase0ShaderProbe.DEFAULT_END_OF_FRAME, Phase0ShaderProbe.selectPostEffectForContrast(Float.NaN));
        assertEquals(Phase0ShaderProbe.LUT_CALIB_LOW_ID, Phase0ShaderProbe.selectPostEffectForContrast(0.25f));
        assertEquals(Phase0ShaderProbe.LUT_CALIB_ID, Phase0ShaderProbe.selectPostEffectForContrast(0.55f));
        assertEquals(Phase0ShaderProbe.LUT_CALIB_HIGH_ID, Phase0ShaderProbe.selectPostEffectForContrast(0.90f));
    }

    @Test
    void cameraRollItemAtlasSwapAndLoomingSkyCalibrationHold() {
        // Default state starts zeroed
        assertEquals(0.0f, ClientCalibrationState.getEffectiveCameraRollDegrees(10_000L), 1e-6f);
        assertFalse(ClientCalibrationState.isItemAtlasGlitchActive());

        // Act 3 camera roll sway stays non-zero and clamped within [-12, 12] degrees
        ClientCalibrationState.updateDisplayLut(new SigmaPayloads.CorruptionStatePayload(
                3, 25.0f, 0L, 0.55f, 1.45f, SkyLunarCalibration.SKY_NORMAL
        ));
        float clampedRoll = ClientCalibrationState.getEffectiveCameraRollDegrees(12_345L);
        assertTrue(clampedRoll > 5.0f && clampedRoll <= 12.0f, "Expected clamped roll in (5,12], got " + clampedRoll);

        // Post-banishment zeroed payload resets roll and atlas seed cleanly
        ClientCalibrationState.updateDisplayLut(new SigmaPayloads.CorruptionStatePayload(
                5, 0.0f, 0L, 0.0f, 1.0f, SkyLunarCalibration.SKY_NORMAL
        ));
        assertEquals(0.0f, ClientCalibrationState.getEffectiveCameraRollDegrees(12_345L), 1e-6f);
        assertFalse(ClientCalibrationState.isItemAtlasGlitchActive());

        // Client-only item texture swap deterministically permutes standard items without mutating originals
        List<ItemStack> standardItems = List.of(
                new ItemStack(Items.DIAMOND_SWORD),
                new ItemStack(Items.IRON_PICKAXE),
                new ItemStack(Items.BREAD),
                new ItemStack(Items.TORCH),
                new ItemStack(Items.COBBLESTONE),
                new ItemStack(Items.OAK_LOG),
                new ItemStack(Items.APPLE),
                new ItemStack(Items.COAL),
                new ItemStack(Items.STICK),
                new ItemStack(Items.SHIELD),
                new ItemStack(Items.BOW),
                new ItemStack(Items.ARROW)
        );
        for (ItemStack orig : standardItems) {
            assertSame(orig, ItemAtlasCalibrationHelper.resolveVisualStack(orig, 0L, 8_000L));
        }

        int swapCount = 0;
        long activeSeed = 0x51A09C4BL;
        for (ItemStack orig : standardItems) {
            var expectedOrigItem = orig.getItem();
            ItemStack visual = ItemAtlasCalibrationHelper.resolveVisualStack(orig, activeSeed, 16_000L);
            assertEquals(expectedOrigItem, orig.getItem(), "Original ItemStack must never be mutated");
            if (visual.getItem() != orig.getItem()) {
                swapCount++;
            }
        }
        assertTrue(swapCount >= 1, "Expected deterministic decoy visual swaps for non-zero atlas seed");

        // Special custom-named & glint-overridden stacks must NEVER swap across any seed/bucket
        ItemStack keepsakeLike = new ItemStack(Items.ECHO_SHARD);
        keepsakeLike.set(DataComponents.CUSTOM_NAME, Component.literal("Alex's Cursed Keepsake"));
        ItemStack trophyLike = new ItemStack(Items.NETHER_STAR);
        trophyLike.set(DataComponents.CUSTOM_NAME, Component.literal("Trophy of the Banished"));
        ItemStack discLike = new ItemStack(Items.MUSIC_DISC_OTHERSIDE);
        discLike.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, Boolean.TRUE);
        for (int i = 0; i < 100; i++) {
            long seed = 1_000L + i * 7919L;
            long ms = i * 4_000L;
            assertSame(keepsakeLike, ItemAtlasCalibrationHelper.resolveVisualStack(keepsakeLike, seed, ms));
            assertSame(trophyLike, ItemAtlasCalibrationHelper.resolveVisualStack(trophyLike, seed, ms));
            assertSame(discLike, ItemAtlasCalibrationHelper.resolveVisualStack(discLike, seed, ms));
        }

        // Sky calibration: vanilla untouched at 1.0f, Act 3 looming normal moon, Act 4 Dual Blood Moon
        SkyLunarCalibration.LunarBodySpec vanilla = SkyLunarCalibration.computeSpec(SkyLunarCalibration.SKY_NORMAL, 1.0f);
        assertFalse(vanilla.customActive());
        assertFalse(vanilla.hasSecondary());

        SkyLunarCalibration.LunarBodySpec loomingAct3 = SkyLunarCalibration.computeSpec(SkyLunarCalibration.SKY_NORMAL, 1.45f);
        assertTrue(loomingAct3.customActive());
        assertTrue(loomingAct3.primarySize() > 25.0f);
        assertFalse(loomingAct3.hasSecondary());

        SkyLunarCalibration.LunarBodySpec dualBloodAct4 = SkyLunarCalibration.computeSpec(SkyLunarCalibration.SKY_DUAL_CRIMSON, 2.0f);
        assertTrue(dualBloodAct4.customActive());
        assertTrue(dualBloodAct4.hasSecondary());
        assertTrue(dualBloodAct4.primarySize() > 30.0f);
        assertTrue(dualBloodAct4.secondarySize() > 15.0f);
    }

    private static double parseAndValidatePostEffectProfile(Path path) throws IOException {
        assertTrue(Files.exists(path), "Missing post effect profile: " + path);
        String raw = Files.readString(path, StandardCharsets.UTF_8);
        assertStealthClean(path.getFileName().toString(), raw);

        JsonObject root = JsonParser.parseString(raw).getAsJsonObject();
        assertTrue(root.getAsJsonObject("targets").has("swap"), path + " missing swap target");
        JsonArray passes = root.getAsJsonArray("passes");
        assertEquals(2, passes.size(), path + " expected 2 passes (lut_calib -> blit)");

        JsonObject lutPass = passes.get(0).getAsJsonObject();
        assertEquals("sigma_optimisation:post/lut_calib", lutPass.get("fragment_shader").getAsString());
        assertEquals("swap", lutPass.get("output").getAsString());
        JsonArray lutUniforms = lutPass.getAsJsonObject("uniforms").getAsJsonArray("LutConfig");
        double intensity = -1.0;
        for (JsonElement el : lutUniforms) {
            JsonObject u = el.getAsJsonObject();
            if ("Intensity".equals(u.get("name").getAsString())) {
                intensity = u.get("value").getAsDouble();
            }
        }
        assertTrue(intensity > 0.0, path + " missing positive Intensity uniform");

        JsonObject blitPass = passes.get(1).getAsJsonObject();
        assertEquals("minecraft:post/blit", blitPass.get("fragment_shader").getAsString());
        assertEquals("minecraft:main", blitPass.get("output").getAsString());
        return intensity;
    }

    private static void assertStealthClean(String label, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        for (String term : FORBIDDEN_TERMS) {
            assertFalse(lower.contains(term), label + " leaked forbidden term: " + term);
        }
    }
}
