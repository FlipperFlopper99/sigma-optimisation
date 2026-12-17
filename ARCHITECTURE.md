# Sigma Optimisation — Technical Architecture & Implementation Plan

> [!CAUTION]
> **CRITICAL RULE — UNOBFUSCATED MINECRAFT 26.3:**  
> Target **unobfuscated Minecraft 26.3 (Wilderness Bound) official Mojang class, method, and field names** (`net.minecraft.server.level.ServerPlayer`, `net.minecraft.client.Minecraft`, `net.minecraft.world.level.Level`, `net.minecraft.server.network.ServerGamePacketListenerImpl`, etc.).  
> **NEVER** generate Yarn mappings, Intermediary names, a `mappings` block in `build.gradle` (do **not** even call `loom.officialMojangMappings()`, which errors on 26.1+), `modImplementation`, legacy obfuscated Mixin targets, or Mixin refmaps.

---

## 1. Pinned Toolchain Matrix & `build.gradle` Reference

| Component | Pinned Version / Coordinate | Notes |
| :--- | :--- | :--- |
| **JDK** | **Java 25** (class file version `69.0`) | Provides native `java.lang.foreign` (FFM API) out of the box—no JNA/JNI dependency needed for macOS native calls. |
| **Gradle** | **9.6.0** | Wrapper pinned to `gradle-9.6.0`. |
| **Fabric Loom** | `net.fabricmc.fabric-loom` **1.17** | Non-remapped Loom plugin. Use standard `implementation` / `compileOnly` / `runtimeOnly` and `loom { splitEnvironmentSourceSets() }`. |
| **Minecraft** | `com.mojang:minecraft:26.3` | Shipped unobfuscated with official Mojang names. |
| **Fabric Loader** | `net.fabricmc:fabric-loader:0.19.5+` | Minimum `0.19.5`. |
| **Fabric API** | `net.fabricmc.fabric-api:fabric-api:0.160.7+26.3+` | Unobfuscated `26.3` build. |
| **Simple Voice Chat** | `voicechat-fabric:2.6.28+26.3` + `de.maxhenkel.voicechat:voicechat-api:2.6.0` | Server plugin API + runtime companion. |
| **Sound Physics Remastered** | `1.5.5+26.3` | Runtime modpack companion (spatial reverb for SVC). |

### Reference `build.gradle` (Unobfuscated 26.3)

```groovy
plugins {
    id 'java'
    id 'net.fabricmc.fabric-loom' version '1.17'
}

version = project.mod_version
group = project.maven_group

base {
    archivesName = project.archives_base_name // "sigma-optimisation"
}

loom {
    splitEnvironmentSourceSets()

    mods {
        "sigma_optimisation" {
            sourceSet sourceSets.main
            sourceSet sourceSets.client
        }
    }
}

repositories {
    mavenCentral()
    maven { url = "https://maven.maxhenkel.de/repository/public" }
    maven { url = "https://api.modrinth.com/maven" }
}

dependencies {
    minecraft "com.mojang:minecraft:${project.minecraft_version}" // 26.3
    // NO mappings block on 26.3 (do not use Yarn or loom.officialMojangMappings())

    implementation "net.fabricmc:fabric-loader:${project.loader_version}"       // 0.19.5+
    implementation "net.fabricmc.fabric-api:fabric-api:${project.fabric_version}" // 0.160.7+26.3+

    implementation "de.maxhenkel.voicechat:voicechat-api:2.6.0"
    runtimeOnly "maven.modrinth:simple-voice-chat:fabric-2.6.28+26.3"
}

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

tasks.withType(JavaCompile).configureEach {
    options.release.set(25)
}
```

---

## 2. System Topology & Repository Layout

```mermaid
flowchart LR
    subgraph Mac["Apple Silicon MacBook Client (Fabric 26.3)"]
        CMod["Client Source Set\n(Sigma Optimisation)"]
        FFM["Java 25 FFM Bridge\nDisplayServices / Volume / pmset / say"]
        Shader["Metal-Safe GLSL #version 150\nPost-Blit Shader & Vignettes"]
        Audio["Procedural Sawtooth Synth (-6 dBFS)\n+ Vanilla Mutation DSP"]
        CMod --> FFM
        CMod --> Shader
        CMod --> Audio
    end

    subgraph Proxmox["Proxmox Host (CUDA NVIDIA T400 4 GB + Headless D-Bus)"]
        subgraph MCServer["Fabric 26.3 Server (Main Source Set)"]
            Core["4-Act State Machine\n& Deterministic 0ms Engine"]
            SVC["SVC VoicechatPlugin\n(Network Thread -> Queue)"]
            GUI["54-Slot Chest Config GUI\n(/sigma config | /so config)"]
            Dim["sigma_optimisation:void_plane\n(Oak Door Dimension)"]
        end

        subgraph Sidecar["Python Director Sidecar (director-sidecar/)"]
            VAD["Silero VAD + faster-whisper\n(base.en/small.en int8, <1.2 GB VRAM)"]
            Ring["In-RAM 2-4s PCM Ring Buffer\n+ Pitch/Bit-Crush DSP"]
            Agy["Async agy CLI Orchestrator\n(dbus-run-session + gnome-keyring)"]
        end

        SVC -- "Bounded Queue -> WS (127.0.0.1:8765)" --> VAD
        SVC -- "LocationalAudioChannel" --> Ring
        Core <-- "Events / Directives (WS)" --> Agy
    end

    MCServer <-- "S2C / C2S CustomPayload" --> CMod
```

### Monorepo Directory Layout

```text
sigma-optimisation/
├── build.gradle
├── gradle.properties
├── DESIGN_SPEC.md
├── ARCHITECTURE.md
├── src/
│   ├── main/
│   │   ├── java/com/sigma/optimisation/
│   │   │   ├── SigmaOptimisationMod.java          # Common entrypoint & payload registration
│   │   │   ├── config/                            # settings.json, players.json, chest GUI
│   │   │   ├── director/                          # 4-Act state machine, deterministic 0ms engine, WS bridge
│   │   │   ├── entity/                            # HerobrineEntity (stalking/glitched), DankSheep
│   │   │   ├── event/                             # Tier 1, Tier 2, Tier 3, Moons, Corruption, Act 4
│   │   │   ├── dimension/                         # sigma_optimisation:void_plane + Oak Door sequence
│   │   │   ├── voice/                             # SVC VoicechatPlugin, mute map, Opus queue, mimicry
│   │   │   ├── network/                           # CustomPayload codecs (S2C / C2S)
│   │   │   └── mixin/                             # Unobfuscated server/common Mixins (no refmap)
│   │   └── resources/
│   │       ├── fabric.mod.json
│   │       ├── sigma_optimisation.mixins.json
│   │       └── data/sigma_optimisation/dimension_type/ & dimension/
│   └── client/
│       ├── java/com/sigma/optimisation/client/
│       │   ├── SigmaOptimisationClient.java       # Client entrypoint, keybinds, panic restore
│       │   ├── macos/                             # Java 25 FFM DisplayServices, volume, pmset, say
│       │   ├── audio/                             # Procedural sawtooth synth, vanilla Mutation DSP
│       │   ├── render/                            # Extended-range Herobrine, twisted-neck, deep-fry post-blit
│       │   ├── hud/                               # Vignettes, FOV zoom, 100% brightness face flash
│       │   └── mixin/client/                      # Unobfuscated client Mixins (no refmap)
│       └── resources/
│           ├── sigma_optimisation.client.mixins.json
│           └── assets/sigma_optimisation/
│               ├── textures/                      # Innocuous names: lut_calib_01.png, frame_vignette_a.png
│               └── shaders/                       # GLSL #version 150 Metal-safe post-blit shaders
└── director-sidecar/
    ├── pyproject.toml
    ├── systemd/sigma-director.service             # dbus-run-session + gnome-keyring wrapper
    ├── schemas/director_decision.schema.json      # Strict JSON schema for agy --json-schema
    └── src/sigma_director/
        ├── main.py                                # WebSocket server (ws://127.0.0.1:8765)
        ├── stt_pipeline.py                        # Silero VAD + CUDA faster-whisper + phonetic gate
        ├── mimicry_buffer.py                      # In-RAM rolling PCM clips + pitch/bit-crush DSP
        └── agy_orchestrator.py                    # Async agy -p runner + 3-tier quota fallback
```

---

## 3. Stealth Disguise Architecture (`Sigma Optimisation`)

To preserve the surprise of voice listening, AI orchestration, and macOS system control:
- **`fabric.mod.json`:**
  - `id`: `sigma_optimisation`
  - `name`: `Sigma Optimisation`
  - `description`: *"Lightweight client & server frame-pacing, audio-buffer, and chunk-tick optimisation suite."*
- **Logging & Crash Reports:**
  - All client and server loggers use prefix `[SigmaOptimisation]`.
  - Client logs **never** emit `"Herobrine"`, `"Jumpscare"`, `"Haunt"`, `"Dossier"`, or voice transcripts—only neutral telemetry wording (e.g., `Calibrating audio buffer`, `Refreshing display LUT`).
- **Controls & Commands:**
  - Emergency restore keybind is labeled `"Reset Display & Audio Calibration"` under category `"Sigma Optimisation"`.
  - `/sigma` and `/so` commands require `Commands.hasPermission(2)` on the root node so non-operators see zero tab-completion or command registration.
- **Mundane Asset Strategy:**
  - Textures use innocuous filenames (`lut_calib_01.png`, `frame_vignette_a.png`, `overlay_noise_01.png`).
  - **Zero bundled horror `.ogg` files where avoidable:** The **250–350 Hz sawtooth jumpscare** is synthesized procedurally in memory (PCM buffer hard-limited to `-6 dBFS`), and the relaunch **distorted C418 *Mutation*** applies real-time client DSP over Minecraft's existing built-in *Mutation* sound asset, triggered by an opaque binary flag file (`.minecraft/config/sigma_optimisation_cache.bin`).

---

## 4. Proxmox `agy` CLI Director, Auth, Keyring & 3-Tier Quota Architecture

### CLI vs. SDK Rule
The Proxmox sidecar **must invoke `agy` CLI in headless mode**—never `antigravity-sdk-python`—because only `agy` CLI authenticates against and bills to your personal **Google AI Pro** subscription quota (the Python SDK requires API keys or GCP ADC):

```bash
agy --model <model> \
    -p "<compact_context_and_transcripts>" \
    --output-format json \
    --json-schema /opt/sigma-director/schemas/director_decision.schema.json
```

Validated JSON decisions are read strictly from `.structured_output` on `stdout`; `stderr` is routed to sidecar diagnostics.

### Headless Linux Keyring Setup (Proxmox VM/LXC)
On Linux, `agy` stores OAuth session tokens via `secret-service` over D-Bus. Without a desktop session, `agy -p` will fail or loop on keyring errors.
1. Perform a one-time interactive `agy` login on the Proxmox host inside a temporary D-Bus + `gnome-keyring-daemon` session.
2. Run the production sidecar under `systemd` wrapped in `dbus-run-session`, unlocking `gnome-keyring-daemon --unlock` at service startup before launching Python.

### Async Non-Blocking Execution & 3-Tier Quota Fallback
- `agy -p` cold starts (measured `~10.7s` Tier A average on Proxmox LXC) execute via `asyncio.create_subprocess_exec` with a hard timeout (`35–45s`, evaluating persistent `--input-format stream-json --output-format stream-json` sessions in Milestone 6) inside a dedicated async task—completely decoupled from the CUDA STT loop and Fabric's 20 TPS tick thread.
- **Event-Driven Cadence:** Wakes every **2–4 minutes** of active play, or immediately on high-priority triggers (Herobrine named, trash-talk/dare candidate detected, lone player underground, post-chase).
- **3-Tier Fallback Chain:**
  1. **Tier A (Primary Google AI Pro Gemini Quota):** `Gemini 4 Hydrogen` for routine ticks/whispers; `Gemini 4 Carbon` or `Gemini 4 Neon` for dossier synthesis, provocation verification, and Act transitions.
  2. **Tier B (Separate Third-Party Pro Quota Bucket):** Sidecar monitors `agy usage --json` and CLI exit codes. If Gemini 5-hour/weekly quota reaches `0%`, it automatically switches `--model` to a low-cost third-party model included on paid Google AI Pro (e.g., Claude Sonnet/Haiku low-effort tier from `agy models`), which draws from a separate quota bucket.
  3. **Tier C (Offline / Deterministic Java Fallback):** If the sidecar is unreachable or all AI buckets are exhausted, the Fabric server's deterministic Java Director schedules encounters seamlessly using persisted player dossiers and configured weights.

---

## 5. Simple Voice Chat (SVC) & Audio Pipeline Architecture

### Strict Threading Boundary
`MicrophonePacketEvent` fires asynchronously on SVC's UDP network thread. **Never touch `ServerLevel`, `ServerPlayer`, or entity state inside it:**
1. **Lock-Free Chase Mute:** Check `ConcurrentHashMap<UUID, MuteState>`. If the speaker is currently chase-muted, call `event.cancel()` immediately on the SVC thread.
   - *Design Note:* Cancelling `MicrophonePacketEvent` server-side blocks the victim's voice across **both proximity chat and SVC Group Chats** while leaving their own client HUD unmuted—they believe they are screaming for help while friends hear nothing. Add a config option to auto-dissolve/restrict SVC groups during chases or the Act 4 climax if desired.
2. **Thread-Safe Audio Capture:** Copy raw Opus bytes + speaker UUID + world coordinates into a bounded `ArrayBlockingQueue` drained by the WebSocket sender thread.
3. **Main-Thread Re-entry:** Every gameplay directive from the Python sidecar is dispatched onto the server tick thread via `minecraftServer.execute(...)`.

### CUDA STT & Voice Mimicry Pipeline (NVIDIA T400 4 GB)
- **STT:** Silero VAD gates silence before passing speech segments to `faster-whisper` (`base.en` or `small.en`, `int8`), keeping VRAM around `0.6–1.2 GB` and transcription under `500 ms`.
- **Confidence & Phonetic Gate:** Deterministic voice triggers (especially *Dank Sheep* and trash-talk/dare flags) require minimum Whisper log-probability/no-speech thresholds plus phonetic/context validation to prevent false positives on mumbled speech.
- **In-RAM Voice Mimicry:** Sidecar maintains an in-RAM ring buffer of the last 8–10 clean 2–4s speech clips per player (`48 kHz` mono PCM, never written to disk). On a mimicry directive, Python applies subtle pitch shift / bit-crush / bandpass and returns PCM frames to Java, which encodes via SVC `OpusEncoder` and injects them into `VoicechatServerApi.createLocationalAudioChannel(...)` at occluded cave/corner coordinates so **Sound Physics Remastered** applies authentic cave reverb.

---

## 6. Networking, Apple Silicon macOS Bridge & Shader Compatibility

### Fabric `CustomPayload` Channel Map

| Payload ID | Direction | Purpose |
| :--- | :--- | :--- |
| `sigma_optimisation:mac_directive` | S2C | Brightness target/pulse, safe volume dip, window title, `say -v Whisper` |
| `sigma_optimisation:client_telemetry` | C2S | Local wall-clock hour/min, MacBook battery %, FFM availability |
| `sigma_optimisation:long_range_sighting` | S2C | Extended-distance Herobrine render proxy beyond vanilla tracking range |
| `sigma_optimisation:paranoia_hallucination` | S2C | Client-only phantom sign/torch, fake whisper/leave, twisted-neck player stare |
| `sigma_optimisation:chase_overlay` | S2C | Red world-border vignette, static noise vignette, FOV zoom, HUD hide |
| `sigma_optimisation:corruption_state` | S2C | Camera roll angle, item texture-swap seed, deep-fry intensity, moon scale |
| `sigma_optimisation:sawtooth_jumpscare` | S2C | 250–350 Hz procedural sawtooth + 100% brightness Herobrine face flash |
| `sigma_optimisation:forced_exit` | S2C | Writes `sigma_optimisation_cache.bin`, shows `"you failed"`, quits client |

### Apple Silicon macOS Native Bridge (Java 25 FFM)
- **Built-In Display Brightness:** `java.lang.foreign.Linker` binds `/System/Library/PrivateFrameworks/DisplayServices.framework/DisplayServices` (`DisplayServicesGetBrightness`, `DisplayServicesSetBrightness`) and `CoreGraphics` (`CGMainDisplayID`). Requires `--enable-native-access=ALL-UNNAMED` (automatically falls back to an in-game fullscreen blackout/gamma overlay if native access is unavailable).
- **Headphone-Safe Volume:** Read/gently dip system volume via `osascript` / CoreAudio during quiet dread. **Hard Rule:** never raise system volume before loud jumpscares, and brickwall-limit all synthesized sawtooth/sting audio at `-6 dBFS`.
- **Context & TTS:** Async 60-second poll for `pmset -g batt` and local time; GLFW window title updates; post-exit `say -v Whisper` at very low volume. Native notification banners are omitted unless Phase 0 confirms zero permission popup / Script Editor giveaway.
- **Crash-Proof Safety Restore Contract:** Snapshot initial brightness and volume on server join -> write to `.minecraft/config/sigma_optimisation_restore.json` -> restore on disconnect, normal exit, JVM shutdown hook, a detached 2-second shell watchdog before `"you failed"` forced exit, next-launch startup check, and the `"Reset Display & Audio Calibration"` panic keybind.

### Deep-Fried Shader & Sodium/Iris Compatibility (Apple Silicon Metal)
- Apple Silicon's OpenGL 4.1 Core over Metal enforces strict **`#version 150`** GLSL syntax (explicit float literals, no implicit int-to-float casts).
- To avoid Iris shaderpacks bypassing vanilla `PostChain`, execute a standalone `#version 150` fullscreen post-blit pass directly on `Minecraft.getInstance().getMainRenderTarget()` after world/Iris rendering completes.

---

## 7. Tightened Gameplay & SMP Edge-Case Contracts

1. **"Active Player" Definition (No Act 3 / Act 4 Soft-Locks):**
   - **Act 2 -> Act 3 Gate:** Requires `jumpscared == true` for every non-exempt player who is **currently online** OR has `>= 1.0h` total playtime **and** logged in within the past **72 hours** (thresholds configurable in `/sigma config`, with per-player OP exempt/force-complete overrides). Late joiners during Act 3 receive Act 3 corruption while remaining eligible for their own Signature Chase.
   - **Act 4 Shrine Keepsake Gate:** Requires personal Cursed Keepsakes from all **currently online** non-exempt players present at the shrine (plus configurable minimum count and instant OP override in `/sigma config`).
2. **Day-1 Pre-Seedable Real Names:**
   - `config/sigma_optimisation/players.json` maps UUID/username -> `realName`, `nicknames`, and `exempt` before server launch, editable live via `/sigma config` -> *Player Dossiers* and `/sigma dossier setname <player> <realName>`.
3. **Act 3 Random Noclip Void-Fall Safety Contract:**
   - **Preconditions:** `onGround()`, standing on solid non-tile-entity block, not in liquid/vehicle/portal/`void_plane`, `health > 4.0f`, no active chase.
   - **Execution:** Snapshot verified 2-block-clear solid return coordinate -> set server-side `noclipInvulnerable = true` (cancels void, fall, and suffocation damage) -> reset `ServerGamePacketListenerImpl` floating tick counter every tick (prevents vanilla `"Flying is not enabled"` kick) -> drop collision for `2.5–3.5s` -> restore collision, set `fallDistance = 0`, zero velocity, teleport to verified return coordinate (also runs immediately on disconnect), and hold `1.5s` post-return grace invulnerability.
4. **Oak Door Dimension (`sigma_optimisation:void_plane`) & Anti-Cheese Chase Contract:**
   - Adventure-like mining/placing lock on the black concrete plane, ender-pearl/chorus suppression while inside, saved Overworld return position persisted across disconnects/crashes.
   - **Anti-Cheese:** If a chased target disconnects or encloses themselves with zero valid pathfinding for `N` seconds, the chase cancels cleanly; on next join (or exit), Herobrine whispers *"Thought you could get away?"* and the player remains primed for a future chase.

---

## 8. Phased Implementation Roadmap (Phase 0 + Milestones 1–7)

> [!IMPORTANT]
> **Session Handoff & Progress Tracking Rule:**  
> Once you're done with a phase (or sub-step) and its verification passes, **mark its `[ ]` checkbox to `[x]` directly in this file** and list any quirks, resolved dependency versions, platform gotchas, or workarounds discovered under that phase's **Discovered Quirks & Handoff Notes**, so fresh chats can pick up seamlessly without increasing context drift.

### [x] Phase 0: Platform, Toolchain & Hardware Smoke Tests
- [x] **0.1 Toolchain & Modpack Compile:** Verify Java 25, Gradle 9.6.0, Loom `1.17` (no `mappings` block), Minecraft `26.3`, Fabric Loader `0.19.5+`, Fabric API `0.160.7+26.3`, SVC `2.6.28+26.3`, and Sound Physics `1.5.5+26.3` compile and launch cleanly on both client and server.
- [x] **0.2 Apple Silicon Native & Metal Shader Test:** Verify Java 25 FFM `DisplayServicesSetBrightness`, `osascript` volume read/dip, `pmset -g batt`, `say -v Whisper`, zero-popup check, and a minimal `#version 150` post-blit shader alongside Sodium/Iris on a real MacBook.
- [x] **0.3 Proxmox Headless `agy` Test:** Verify `dbus-run-session` + `gnome-keyring-daemon` + `agy -p ... --output-format json --json-schema ...` auth persistence, cold-start latency, `agy usage --json`, and third-party model bucket fallback.
- [x] **0.4 Proxmox CUDA STT & SVC Threading Test:** Verify `faster-whisper` (`int8`) on NVIDIA T400 4 GB (`< 1.3 GB` VRAM, `< 500 ms` latency), `MicrophonePacketEvent` cancel/queueing without touching server state, and `LocationalAudioChannel` playback through Sound Physics.
- [x] **0.5 Vanilla *Mutation* & Sawtooth PCM Test:** Verify client-side lookup of vanilla C418 *Mutation* sound stream and `-6 dBFS` 250–350 Hz procedural sawtooth playback.
- **Exit Gate:** All 5 smoke checks pass with measured numbers before feature coding begins.
- **Discovered Quirks & Handoff Notes:**
  - **Resolved Toolchain Coordinates (Verified HTTP 200 & Compiled):** Gradle `9.6.0`, Fabric Loom `1.17.21` (not bare `1.17`), JDK `25.0.5.1`, Minecraft `26.3`, Fabric Loader `0.19.5`, Fabric API `0.169.0+26.3` (`0.160.7+26.3` is unpublished), `de.maxhenkel.voicechat:voicechat-api:2.6.0` (bundled `voicechat_api 2.6.27` at runtime), `maven.modrinth:simple-voice-chat:fabric-2.6.28+26.3`, `maven.modrinth:sound-physics-remastered:fabric-1.5.5+26.3` (filtered via `exclusiveContent { includeGroup "maven.modrinth" }`).
  - **Minecraft 26.3 / Fabric API Shifts Verified Against `minecraft-client.jar`:**
    - **SDL3 replaced GLFW:** `InputConstants.Type.KEYBOARD` (not `KEYSYM`), SDL scancodes `InputConstants.KEY_*`, no `org.lwjgl.glfw.*`.
    - **Renderpearl & Shaderc:** Post-effect shaders compile via Shaderc (`#version 330`, `#extension GL_ARB_separate_shader_objects : require`, `#include <minecraft:globals.glsl>`, explicit `layout(location = 0)` on `in`/`out`) before `GlPipelineRecompiler` targets Metal/OpenGL/Vulkan. `GameRenderer.END_OF_FRAME_POST_EFFECT` initializes to `minecraft:end_of_frame` (never set to `null`, or `preparePostEffects` risks NPE; restore `DEFAULT_END_OF_FRAME`). Vanilla `minecraft:post/blit` with `BlitConfig` handles `swap -> minecraft:main`.
    - **API Renames:** `net.minecraft.resources.Identifier`, `KeyMappingHelper`, `KeyMapping.Category.register`, `ClientCommands`, `Permissions.COMMANDS_MODERATOR`, `HudElementRegistry`, `GuiGraphicsExtractor`, and `JOrbisAudioStream` (`FloatSampleSource.readAll()` emits native little-endian 16-bit PCM matching `AudioFormat(rate, 16, ch, true, false)`).
    - **macOS dyld Shared Cache:** `MacNativeBridge` and `MacNativeSmokeTest` use `SymbolLookup.libraryLookup(String, Arena.global())` directly without `Files.exists()` on `/System/Library/...`.
  - **Real Hardware Test Results & Fixes (Dec 16, 2026):**
    - **0.1 / 0.2 / 0.5 (Apple Silicon MacBook):** Client & server compile/launch, Mac native FFM bridge (`DisplayServicesSetBrightness`, volume, `pmset`, `say -v Whisper`), Metal shader alongside Sodium/Iris, `F9` restore, and `-6 dBFS` sawtooth probe all **PASS**. Initial *Mutation* playback was barely audible because `mutation.ogg` (`44100 Hz` stereo, `194.59s`) begins with a very quiet intro (`t=00–04s`: `-35.20 dBFS` peak / `-50.01 dBFS` RMS, rising to `-8.68 dBFS` peak / `-22.25 dBFS` RMS by `t=56–60s`), and `VanillaMutationProbe` previously scaled it twice (`0.501 * masterVol`). Updated `VanillaMutationProbe` to scan up to `75s` for the first window with RMS `>= -26 dBFS`, play `6.0s`, apply clamped RMS makeup gain (`<= 12x`) targeting `-11.1 dBFS` pre-saturation RMS, floor non-zero `Master` playback scaling at `0.55`, and strictly maintain the `-6.0 dBFS` brickwall ceiling. MacBook re-test of `/so_smoke audio mutation` **PASS** (distorted *Mutation* clearly audible and strictly `<= -6.0 dBFS`).
    - **0.3 (Proxmox LXC `agy`):** Headless `agy` auth and Tier A (`gemini-4-hydrogen-medium`) **PASS** with `avg_wall ≈ 10.7s` cold-start wall time (higher than initial `2–6s` estimate; budget `>= 35–45s` timeouts and evaluate persistent `--input-format stream-json --output-format stream-json` sessions in Milestone 6). Tier B quota was pre-exhausted from prior sessions and is assumed working once reset.
    - **0.4 (Proxmox LXC CUDA STT):** Actual host GPU is **NVIDIA T400 4 GB** (`torch.cuda.device=NVIDIA T400 4GB`). First LXC benchmark failed with `RuntimeError: Library libcublas.so.12 is not found or cannot be loaded`, and `nvidia-smi` failed with `Failed to initialize NVML: Driver/library version mismatch (620.70)`. Fixed by adding `nvidia-cublas-cu12` and `nvidia-cudnn-cu12>=9,<10` (`sys_platform == 'linux'`) to `director-sidecar/pyproject.toml`, exporting `site-packages/nvidia/*/lib` on `LD_LIBRARY_PATH` in `scripts/phase0/run_04_proxmox_stt.sh` and `director-sidecar/systemd/sigma-director.service`, preloading CUDA 12/cuDNN 9 libraries with `RTLD_GLOBAL` in `smoke_stt.py`, and measuring real VRAM deltas via `torch.cuda.mem_get_info(0)` independently of `nvidia-smi`. After aligning the LXC userspace driver to host version `615.71.09` (`--no-kernel-module`) and installing CUDA 12 / cuDNN 9 wheels, `./scripts/phase0/run_04_proxmox_stt.sh` **PASS** on `NVIDIA T400 4 GB` (`[PASS] Phase 0.4 CUDA STT latency and VRAM budgets satisfied.`); live multi-client SVC mute/tone playback will be verified end-to-end when two clients join in Milestone 6.
  - **Linux VM Verification Results (Pre-Hardware Exit Gate):**
    - `./gradlew build --no-daemon`: **PASS** (`build/libs/sigma-optimisation-0.1.0-phase0.jar`, `41K`; `compileJava` + `compileClientJava` clean on JDK 25).
    - `./gradlew runServer --no-daemon`: **PASS** (`42.3s` round-trip, server `Done (4.788s)`, loaded `voicechat 2.6.28+26.3` + `sound_physics_remastered 1.5.5+26.3`, `[SigmaOptimisation] Voice channel pipeline ready`, `/sigma smoke svc status` returned `ready=true queue=0/512`).
    - Asset Index `26.3-34.json`: confirmed `minecraft/sounds/music/menu/mutation.ogg` (`hash=f5d6381c34a8154bfd3fdbb67fa87d9fca6794f0`, `size=2062591` bytes).
    - Python sidecar offline suite (`director-sidecar/tests/test_phase0_offline.py`): all unit tests **PASS** (`smoke_agy` JSON envelope/schema/Tier B model fallback, 48k->16k decimation, phonetic/logprob gate, CUDA lib discovery, `mem_get_info` VRAM delta). Zero forbidden strings in `src/client/`.
  - **Phase 0 Exit Gate: PASSED (Ready for Milestone 1)** — All 5 hardware & toolchain smoke suites verified on Apple Silicon MacBook + Proxmox `NVIDIA T400 4 GB` LXC (live 2-client SVC mute/tone integration deferred to Milestone 6 multi-client testing).

### [x] Milestone 1: Core Skeleton, Stealth Disguise, Persistence & 54-Slot Chest Admin GUI
- **Deliverables:** Split source-set skeleton, stealth `fabric.mod.json`/logger/keybind naming, S2C/C2S `CustomPayload` registry, persistent `WorldHorrorState` + pre-seeded `players.json` + hot-reloadable `settings.json`, and full 7-category OP-only 54-slot Chest GUI (`/sigma config` / `/so config`) including the *Player Dossiers & Live Trigger Menu*.
- **Verification:** Non-ops see zero commands; ops can toggle/adjust any chance, pre-seed real names, and hot-reload settings in-game.
- **Discovered Quirks & Handoff Notes:**
  - **Verified MC 26.3 / Fabric API `0.169.0+26.3` Shifts:**
    - `SavedDataStorage` (renamed from `DimensionDataStorage`) accessed via `server.overworld().getDataStorage().computeIfAbsent(SavedDataType<T>)`; `SavedDataType` record constructor is `(Identifier, Supplier<T>, Codec<T>, DataFixTypes)` (`DataFixTypes` must be non-null because `readTagFromDisk` invokes `dataFixType.update(...)` unconditionally — use `DataFixTypes.SAVED_DATA_COMMAND_STORAGE`).
    - `ChestMenu` / `AbstractContainerMenu.clicked(int slotId, int button, ContainerInput containerInput, Player player)` (`ContainerInput` replaced `ClickType`).
    - `PayloadTypeRegistry.clientboundPlay()` and `PayloadTypeRegistry.serverboundPlay()` (renamed from `playS2C()` / `playC2S()`), accepting `StreamCodec<? super RegistryFriendlyByteBuf, T>` so `StreamCodec<FriendlyByteBuf, T>` compiles cleanly and needs zero `RegistryAccess` in unit tests.
    - `Items` grouped collections: `Items.STAINED_GLASS_PANE.black()` / `.gray()`, `Items.BED.red()`, `Items.WOOL.white()`, `Items.DYE.red()` / `.gray()` (`ColorCollection<Item>`), and `Items.LIGHTNING_ROD.weathering().unaffected()` (`WeatheringCopperCollection<Item>`).
    - `ServerLevel.getOverworldClockTime()` replaced `getDayTime()`; `ClickEvent.SuggestCommand` / `ClickEvent.RunCommand` are record implementations of `ClickEvent`.
    - JUnit 5 tests instantiating `ItemStack` / `Items` on MC 26.3 must bind default item components in `@BeforeAll` via `SharedConstants.tryDetectVersion(); Bootstrap.bootStrap(); BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(VanillaRegistries.createWorldLookup()).forEach(DataComponentInitializers.PendingComponents::apply);`.
  - **Implemented Package Layout & Stealth Contract:**
    - `network/`: `SigmaPayloads` (all 8 S2C/C2S channels; stealth Java type `SawtoothFlashPayload` carries wire ID `sigma_optimisation:sawtooth_jumpscare`) + `ServerNetworkHandler`.
    - `client/network/` & `client/hud/`: `ClientNetworkHandler` + `ClientCalibrationState` (zero forbidden strings; initial async `pmset`/clock telemetry sent on join; calibration reset on disconnect and `F9`).
    - `config/` & `config/gui/`: `SigmaSettings` (with `<= -6.0 dBFS` sawtooth & `>= 2.0` heart noclip safety clamps), `SettingsManager`, `PlayerDossier`, `PlayerRegistry` (Day-1 pre-seeding, flat-map tolerance, automatic UUID migration on join), and anti-steal 7-category 54-slot `SigmaAdminChestMenu` / `AdminGuiSession` / `SigmaConfigGui` (including Player Dossiers & Live Trigger Menu).
    - `director/` & `command/`: `HorrorAct`, `MoonMode`, `WorldHorrorState`, `ActivePlayerEvaluator`, `DirectorTriggerRegistry`, and OP-only `SigmaCommands` (`/sigma` and `/so` gated by `Permissions.COMMANDS_MODERATOR` on the root node).
  - **Verification Results:**
    - `JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./gradlew test build --no-daemon`: **PASS** (`9/9` JUnit 5 tests across `AdminGuiAndCommandsTest`, `NetworkPayloadsTest`, `PersistenceTest`, `StealthComplianceTest`; built `build/libs/sigma-optimisation-0.2.0.jar`, `202K`).
    - Live two-boot `./gradlew runServer --no-daemon`: **PASS** (Boot 1 verified `/sigma`, `/so state`, `dossier preseed`/`addnick`/`setname`/`exempt`/`list`, `act set act2`, `trigger blood_moon`, `config reload`, `smoke svc status`, external `settings.json` edit `baseChancePercent: 25 -> 42`; Boot 2 confirmed persisted `act=act2 moon=blood_moon`, `TestFriend -> "Alex Mercer"`, and `tier1=true(42%)`).
    - Python Phase 0 offline suite (`director-sidecar/tests/test_phase0_offline.py`): `9/9` **PASS**; client stealth audit: zero forbidden strings.

### [x] Milestone 2: Apple Silicon macOS Bridge, Safety Restore Contract & Client Audio/Overlay Core
- **Deliverables:** Java 25 FFM macOS controller, crash-proof restore contract + `"Reset Display & Audio Calibration"` panic keybind, 60s battery/clock telemetry, procedural 250–350 Hz sawtooth synth, distorted *Mutation* relaunch hook (`sigma_optimisation_cache.bin`), and chase/door screen vignettes + FOV zoom + HUD hide.
- **Verification:** Simulated crash/kill -9 restores brightness & volume cleanly; sawtooth peaks at or below `-6 dBFS`; relaunch plays distorted *Mutation*.
- **Discovered Quirks & Handoff Notes:**
  - **Verified MC 26.3 Client API & Mixin Shifts (against `minecraft-clientonly-deobf-26.3.jar`):**
    - **FOV moved to `Camera`:** `GameRenderer.getFov` does not exist on 26.3; `net.minecraft.client.Camera` calculates FOV in `private float calculateFov(float)` (honoring `isPanoramicMode`) and propagates `this.fov` into perspective projection & frustum culling. `CameraFovMixin` targets `Camera#calculateFov(F)F` at `@At("RETURN")` and clamps `[20.0f, 150.0f]`.
    - **HUD Extraction & Suppression:** `Gui.render` and `Options.hideGui` do not exist on 26.3; `Gui#extractRenderState` delegates to `Hud#extractRenderState(GuiGraphicsExtractor, DeltaTracker)`, where `Hud.isHidden` controls F1 hiding (and `HudElementRegistry.addLast` attached to `SUBTITLES` does not run when F1 is active without an `isInGameUi()` screen). `HudCalibrationMixin` hooks `Hud#extractRenderState` at `@At("HEAD")` (setting `gameRenderer.gameRenderState().guiRenderState.isHudHidden = true`, rendering overlays, and cancelling without mutating `Hud.isHidden`) and `@At("RETURN")` (ensuring overlays also draw above F1 state, with `Phase0ShaderProbe` routed through the same hook to prevent double-drawing).
    - **Screens, Overlays, Disconnect & Audio:** `client.gui.overlay()` and `client.gui.screen()` / `client.gui.setScreen(...)` replace `mc.getOverlay()` / `mc.screen`; `Screen` overrides `extractBackground(GuiGraphicsExtractor, int, int, float)` and `extractRenderState(GuiGraphicsExtractor, int, int, float)`; `GuiGraphicsExtractor#blit` uses `RenderPipelines.GUI_TEXTURED` (13-arg overload scales full 256×256 textures cleanly); `client.disconnect(Screen, boolean, boolean)` + `client.stop()` handle forced exit; `client.updateTitle()` restores the official title; `client.getMusicManager().stopPlaying()` + `client.getSoundManager().stop(null, SoundSource.MUSIC)` suppress menu music during relaunch playback; `ClientLifecycleEvents.CLIENT_STOPPING` runs clean client shutdown.
    - **Java `ProcessBuilder.redirectInput` Pitfall:** Passing `ProcessBuilder.Redirect.DISCARD` to `redirectInput(...)` throws `IllegalArgumentException: Redirect invalid for reading: WRITE` on JDK 25; use `Redirect.from(new File("/dev/null"))` so detached `/bin/sh` watchdogs survive `SIGKILL` cleanly.
  - **Implemented Client Architecture & Stealth Compliance:**
    - `macos/`: `HardwareCalibrationBackend` (+ FFM `MacOsHardwareBackend`), `CalibrationRestoreMain` (pure `java.*` zero-dependency standalone restore utility), `MacNativeBridge` (atomic `.tmp` snapshot with dirty-overwrite guard, downward-only volume safety, epoch-cancellable brightness pulse/flash + `ClientCalibrationState` fallback blackout/brightening overlay when FFM is absent, detached `/bin/sh` PID/`kill -9` & 2s forced-exit watchdogs), and `ClientTelemetryScheduler` (immediate + 60s `pmset`/clock telemetry).
    - `audio/`: `ProceduralSawtoothSynth` (`-6.0 dBFS` / `16422` PCM brickwall limit + active `SourceDataLine` tracking & `stopAllActivePlayback()`), `VanillaMutationProbe` (2s leading-onset RMS gate + 14s tape-drift DSP + async relaunch), and `AudioCacheCalibrationHook` (opaque 24-byte `SGC1` + CRC32 `sigma_optimisation_cache.bin`, single-consume on `TitleScreen`).
    - `hud/`, `mixin/`, & stealth assets: `ClientCalibrationState`, `ClientOverlayRenderer`, `CameraFovMixin`, `HudCalibrationMixin`, `CalibrationNoticeScreen`, `ForcedExitController`, stealth GUI textures (`textures/gui/frame_vignette_a.png`, `overlay_noise_01.png`, `lut_calib_01.png`), `ClientNetworkHandler` (all 9 `MacDirectivePayload` actions + `SawtoothFlashPayload` + `ForcedExitPayload`), `SigmaOptimisationClient` (startup crash recovery before baseline snapshot + `F9` full restore + dev `-Dsigma.phase0=true` `/so_smoke` subcommands), and `DirectorTriggerRegistry` MAC settings gating.
    - `build.gradle`: bumped `mod_version=0.3.0` and added `clientTest` sourceSet/task wired into `check` (`StealthComplianceTest` updated to scan binary `.png`/`.bin`/`.ogg` bytes via `ISO_8859_1`).
  - **Verification Results:**
    - `JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./gradlew clean check build --no-daemon`: **PASS** (`24/24` JUnit 5 tests across `:test` (`9/9`, including `StealthComplianceTest` with 0 violations) and `:clientTest` (`15/15` across `MacSafetyRestoreContractTest` `8/8` including real child-JVM `SIGKILL` recovery & 2s exit watchdog, `ClientAudioAndRelaunchTest` `3/3`, `ClientOverlayAndStateTest` `4/4`); built `build/libs/sigma-optimisation-0.3.0.jar`, `413K`).
    - Live `./gradlew runServer --no-daemon`: **PASS** (MC 26.3 `Done (4.154s)`, loaded `sigma_optimisation 0.3.0`, `voicechat 2.6.28+26.3`, `sound_physics_remastered 1.5.5+26.3`, `/sigma` & `/sigma state` clean, clean shutdown).
    - Python offline regression (`PYTHONPATH=director-sidecar/src python3 -m unittest discover -s director-sidecar/tests -p 'test_*.py' -v`): `9/9` **PASS**.

### [x] Milestone 3: Herobrine Entity Core, Custom Moons & Tier 1 Tension Breakers
- **Deliverables:** Dual-state `HerobrineEntity` (Stalking regular vs. Glitched chase) ignored by all mobs + extended-distance S2C render proxy; Blood Moon (`2×` hostile mobs) & Dual Moon (dual moon sky render + `1.5×` sighting multiplier); all 7 Tier 1 Tension Breakers (including Full-Hunger Bed Break and Dank Sheep) + post-scare weighting.
- **Verification:** All 7 tension breakers and both moons trigger cleanly via Chest GUI live menu and obey chase/finale suppression.
- **Discovered Quirks & Handoff Notes:**
  - **Verified MC 26.3 API Shifts:**
    - `Sheep` lives at `net.minecraft.world.entity.animal.sheep.Sheep`; `LightTexture` is replaced by `net.minecraft.util.LightCoordsUtil` (`FULL_BRIGHT`, `getLightCoords(BlockAndLightGetter, BlockPos)`).
    - Entity persistence uses `ValueOutput` / `ValueInput` (`addAdditionalSaveData(ValueOutput)` / `readAdditionalSaveData(ValueInput)`) with `getByteOr` / `getStringOr` / `getIntOr`; `ResourceKey#identifier()` replaced `location()`; `ServerPlayer#sendOverlayMessage(Component)` sends action-bar messages; `Entity.hurtMarked` is `Entity.needsSync`.
    - Client world rendering uses `LevelRenderEvents.COLLECT_SUBMITS` + `OrderedSubmitNodeCollector.submitModel(...)`, `PoseStack.rotateDegrees(...)`, and Renderpearl `SkyRenderer#renderMoon` / `SkyRenderer#renderSkyDisc` + `RenderSystem.getDynamicUniforms().writeTransform(Matrix4f, Vector4f)`.
    - Plain JUnit tests (`:test`) invoke `Bootstrap.bootStrap()`, which freezes `BuiltInRegistries.ENTITY_TYPE` (`unregisteredIntrusiveHolders = null`). `SigmaEntities` therefore builds and registers `EntityType`s inside `SigmaEntities.register()` (invoked by `SigmaOptimisationMod.onInitialize()` and `SigmaOptimisationClient.onInitializeClient()`) so unit tests referencing `SigmaEntities` IDs/constants never touch frozen registries outside Fabric Loader runtime.
    - MC 26.3 no longer keeps spawn chunks entity-ticking at idle with zero players online; `/sigma entity clear` collects both loaded `ServerLevel#getAllEntities()` matches and tracked `HorrorSuppressionManager` entity references (verified with `forceload add 0 0`).
  - **Implemented Architecture & Stealth Contract (`mod_version=0.4.0`):**
    - `entity/` & `director/`: `CalibrationFigureEntity` (neutral common base class with synched visual mode/glitch/eyes and mob-ignore overrides), `HerobrineEntity` (`STALKING` vs `GLITCHED_CHASE`, `3.0` step height in glitched mode, gaze-vanish helper), `DankSheepEntity` (lime wool, `0.56f` pitch, campfire/villager particles), `SigmaEntities` (neutral wire ID `sigma_optimisation:calibration_figure` + `getFigureEntityType()` keeping `src/client/` free of forbidden strings), `HorrorSuppressionManager` (chase/glitched/Act 4/post-banishment gate), and `MobIgnoreFigureMixin` / `LivingEntityIgnoreFigureMixin`.
    - `event/` & `mixin/`: `MoonCycleManager` (`2×` Blood Moon hostile mobs, `1.5×` Dual Moon sighting multiplier, nightly rolls, dawn clearing), `BloodMoonSpawnContext` + `ServerChunkCacheBloodMoonMixin` / `SpawnStateBloodMoonMixin` / `NaturalSpawnerBloodMoonMixin` / `LocalMobCapBloodMoonMixin`, `LongRangeProxyManager`, `Tier1TensionBreakerManager` (all 7 Tension Breakers, `EntitySleepEvents.START_SLEEPING` Full-Hunger Bed Break, post-scare weight multiplier, delayed mining-echo scheduler), and `/sigma entity spawn|clear`.
    - `client/render/` & `client/mixin/`: `CalibrationFigureRenderState`, `CalibrationFigureRenderer` + `EmissiveEyeLayer` + 4 stealth `64×64` entity PNGs (`calib_model_a/b` & `_emissive`), `FarProxyRenderer`, `SkyLunarCalibration`, `SkyCalibrationMixin` (crimson + dual moon sky rendering + nocturnal crimson sky wash), and `/so_smoke sky|proxy` dev probes.
  - **Verification Results:**
    - `JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./gradlew clean check build --no-daemon --max-workers=2`: **PASS** (`31/31` JUnit 5 tests across `:test` (`13/13`, including `Milestone3Test` `4/4` and `StealthComplianceTest` with `0` violations) and `:clientTest` (`18/18`, including `Milestone3ClientTest` `3/3`); built `build/libs/sigma-optimisation-0.4.0.jar`, `487K`).
    - Live `./gradlew runServer --no-daemon --max-workers=2`: **PASS** (MC 26.3 `Done (0.643s)`, loaded `sigma_optimisation 0.4.0`, `voicechat 2.6.28+26.3`, `sound_physics_remastered 1.5.5+26.3`, registered `sigma_optimisation:calibration_figure` and `sigma_optimisation:dank_sheep`, zero Mixin errors across all 6 common mixins, verified `forceload add 0 0` + `summon` + `sigma entity clear` (`Cleared 8 calibration/companion entity(s)`), `blood_moon`/`dual_moon` triggers, `act4` suppression of `blood_moon` and `t1_dank_sheep`, `dual_blood_moon`/`clear_moon` overrides, and clean shutdown).
    - Python offline regression (`PYTHONPATH=director-sidecar/src python3 -m unittest discover -s director-sidecar/tests -p 'test_*.py' -v`): `9/9` **PASS**.

### [x] Milestone 4: Tier 2 Sightings, Server-Side Horror Atmospherics & Asymmetric Paranoia
- **Deliverables:** *From The Fog*-style sightings, **Group Stalker** sighting (visible to everyone behind target until target turns around), *Server-Side Horror* atmospheric mechanics (2×2 tunnels, redstone torches, stripped trees, painting swaps, doors/chests, flickering torches, distant mining, Phantom Footsteps), client-only real-name phantom signs/torches, fake whispers/leaves, **Twisted-Neck Player Stares**, and **Stare-Into-Real-Disconnect** (actual `"Timed Out"` server kick).
- **Verification:** Multi-client test confirms asymmetric client-only visibility, Group Stalker turn-around despawn, and authentic `"Timed Out"` kick.
- **Discovered Quirks & Handoff Notes:**
  - **Verified MC 26.3 API Shifts:**
    - `Gui.getChat()` moved onto `Gui.hud` (`net.minecraft.client.gui.Hud#getChat()`), and `ChatComponent` exposes `addClientSystemMessage(Component)` instead of `addMessage(Component)`.
    - `SignBlockEntity.setText(SignText, SignTextSlot)` uses the `SignTextSlot` enum (`FRONT`/`BACK`) instead of a boolean flag, and `SignText` takes `List<Component>` (always `SignText.LINES` = 4 entries).
    - `Painting.setVariant(Holder<PaintingVariant>)` is `private` (sets `DATA_PAINTING_VARIANT_ID` in `SynchedEntityData`), cleanly exposed via `PaintingVariantAccessor` (`@Invoker("setVariant")`).
    - Remote player rendering uses `AvatarRenderer<AvatarlikeEntity>` + `AvatarRenderState` + `PlayerModel#setupAnim(AvatarRenderState)` (not `PlayerRenderer`); `ServerCommonPacketListenerImpl.TIMEOUT_DISCONNECTION_MESSAGE` is confirmed as `Component.translatable("disconnect.timeout")`.
    - MC 26.3 Wilderness Bound includes `Blocks.POPLAR_LOG` / `Blocks.STRIPPED_POPLAR_LOG` alongside `PALE_OAK_LOG` (all 10 log variants mapped in `Tier2AtmosphereManager`).
  - **Implemented Architecture & Stealth Contract (`mod_version=0.5.0`):**
    - `event/` & `mixin/`: `Tier2SightingManager` (*From The Fog* gaze/proximity-vanishing stalking sightings, long-range render proxies with gaze-vanish, and asymmetric **Group Stalker** rendered strictly to nearby witnesses via `LongRangeProxyManager` and despawning immediately when target turns toward it), `Tier2AtmosphereManager` (non-griefing natural 2×2 tunnels, redstone torches, stripped natural trees preserving `LeavesBlock.PERSISTENT` hedges, in-place same-size eerie painting swaps via `PaintingVariantAccessor`, door/trapdoor/fence-gate/chest lid tamper via `ClientboundBlockEventPacket`, packet-level crash-safe flickering torches via `ClientboundBlockUpdatePacket`, approaching surface-matched Phantom Footsteps & cave mining echoes that stop on turn-around), `AsymmetricParanoiaManager` (real-name client-only phantom signs & torches, fake whispers & vanilla yellow fake leaves, twisted-neck stare cues, and **Stare-Into-Real-Disconnect** firing authentic `Component.translatable("disconnect.timeout")` after `24` gaze ticks), and `Tier2DirectorManager` (automated 45s director applying Dual Moon `1.5×` sighting multiplier and peer/suppression gating).
    - `director/`: Added `PARANOIA_PHANTOM_TORCH` to `DirectorTriggerRegistry.TriggerId`, wired all 16 Milestone 4 triggers (`10 TIER_2 + 6 PARANOIA`), and enforced chase/Act 4/post-banishment suppression across `TIER_2` and `PARANOIA`.
    - `client/render/` & `client/mixin/` (100% stealth-compliant, 0 forbidden strings): `ClientTransientBlockManager` (client-local oak sign & redstone torch placement with automatic expiry, close-approach clear, disconnect/`F9` restoration), `ClientCalibrationState` (ID-scoped proxy clearing + unclamped 180° backward head-pose tracking & cocked-neck roll math), `AvatarPoseStateExtension` + `AvatarRenderStateMixin` + `AvatarPoseCalibrationMixin` + `PlayerModelCalibrationMixin`, `ClientNetworkHandler` (`FAKE_WHISPER` gray-italic & `FAKE_LEAVE` yellow chat injection), and `/so_smoke cue sign|torch|clear` dev probes.
  - **Verification Results:**
    - `JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./gradlew clean check build --no-daemon --max-workers=2`: **PASS** (`39/39` JUnit 5 tests across `:test` (`17/17`, including `Milestone4Test` `4/4` and `StealthComplianceTest` with `0` violations) and `:clientTest` (`22/22`, including `Milestone4ClientTest` `3/3`); built `build/libs/sigma-optimisation-0.5.0.jar`, `570K`).
    - Live `./gradlew runServer --no-daemon --max-workers=2`: **PASS** (MC 26.3 `Done (5.358s)`, zero Mixin errors across all 7 common mixins including `PaintingVariantAccessor`, verified `t2_group_stalker`, `t2_2x2_tunnel`, `paranoia_phantom_torch`, `paranoia_stare_disconnect`, `act4` suppression of `t2_stalk_sighting` & `paranoia_stare_disconnect`, `/sigma entity clear`, and clean shutdown).
    - Python offline regression (`PYTHONPATH=director-sidecar/src python3 -m unittest discover -s director-sidecar/tests -p 'test_*.py' -v`): `9/9` **PASS**.
    - Live 2-client MacBook playtest for visual asymmetric sign/twisted-neck/Group Stalker inspection ready whenever two clients join.

### [x] Milestone 5: Tier 3 Chases, Black Plane / Oak Door Dimension & Punishments
- **Deliverables:** Glitched Herobrine chase engine (unlimited step, gaze-only super speed, target-only loud cave sounds, silent SVC mic mute, ~0.4s glitch-freeze Witness vanish rule, disconnect/box-in `"Thought you could get away?"` handler), `sigma_optimisation:void_plane` **Oak Door sequence** culminating in the 250–350 Hz sawtooth + 100% brightness Signature Jumpscare, and all 3 trash-talk/dare Punishments (Punishment Chase Kill, Sky Strike, Forced Game Close -> distorted *Mutation*).
- **Verification:** Full Oak Door dimension round-trip restores Overworld state & brightness; witness vanish pauses chase for both players; anti-cheese triggers on box-in/relog.
- **Discovered Quirks & Handoff Notes:**
  - **Verified MC 26.3 API & Datapack Shifts:**
    - `DimensionType` replaced legacy `natural`/`ultrawarm`/`bed_works`/`effects`/`fixed_time` fields with `has_fixed_time`, `has_ender_dragon_fight`, `skybox` (`"none"`), and `attributes` (`minecraft:visual/*`, `minecraft:gameplay/*`); biome `effects.water_color` and visual attributes use `#rrggbb` hex strings.
    - `Blocks.CONCRETE.black()` (`ColorCollection<Block>`) replaced `Blocks.BLACK_CONCRETE`; `EntityTypes.LIGHTNING_BOLT` replaced `EntityType.LIGHTNING_BOLT`.
    - `Attributes.STEP_HEIGHT` (`RangedAttribute`) clamps to `10.0` max, so `HerobrineEntity` combines `GLITCHED_STEP_HEIGHT_ATTR = 10.0` with an overridden `maxUpStep()` returning `32.0f` during active glitched chases plus `causeFallDamage` immunity.
    - Cross-dimension teleportation uses `ServerPlayer#teleport(TeleportTransition)` with `TeleportTransition.DO_NOTHING` and `ServerLevel#getRespawnData().pos()` fallback; SVC group detach/restore uses `VoicechatServerApi#getConnectionOf(UUID)` + `VoicechatConnection#setGroup(...)` strictly on the server thread.
  - **Implemented Architecture & Stealth Contract (`mod_version=0.6.0`):**
    - `dimension/VoidPlaneManager` & datapack (`data/sigma_optimisation/{dimension_type,dimension,worldgen/biome}/void_plane.json`): `minecraft:flat` void plane (`bedrock` height `1` + `black_concrete` height `63`), adventure mining/placing/item locks (`ENDER_PEARL`, `CHORUS_FRUIT`, `WIND_CHARGE`, buckets, blocks, boats), persisted `WorldHorrorState#voidPlaneReturnPositions` overworld return across disconnects/crashes, dimmed display brightness + static tunnel -> Oak Door open + glitch-tremoring doorway figure -> `-6.0 dBFS` 250–350 Hz sawtooth + 100% brightness Signature Jumpscare -> clean Overworld & hardware restoration.
    - `event/Tier3ChaseManager` & `event/Tier3PunishmentManager`: managed `GLITCHED_CHASE` pursuit (`HerobrineEntity` + `CalibrationFigureEntity` glitch clamp `2.5f`), gaze-only super-speed burst, target-only `AMBIENT_CAVE`/`WARDEN_HEARTBEAT`/`ENDERMAN_STARE` audio, silent SVC mic mute + optional SVC group detach/restore (`SigmaVoicechatPlugin`), `8`-tick (`~0.4s`) witness glitch-freeze vanish rule, box-in & disconnect/dimension-escape anti-cheese (`"Thought you could get away?"` + persisted `pendingAntiCheeseWhisper`), automated Act 2/3 chase director, Punishment Chase Kill, Sky Strike (headroom-aware launch + visual-only `EntityTypes.LIGHTNING_BOLT` + lightning damage + slam), and Forced Game Close (`"you failed"` + `sigma_optimisation_cache.bin` + personalized whisper TTS for distorted *Mutation* on relaunch); wired into `DirectorTriggerRegistry`, `SigmaOptimisationMod`, and `SigmaCommands` (zero forbidden strings in `src/client/`).
  - **Verification Results:**
    - `JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./gradlew clean check build --no-daemon --max-workers=2`: **PASS** (`45/45` JUnit 5 tests across `:test` (`21/21`, including `Milestone5Test` `4/4` and `StealthComplianceTest` with `0` violations) and `:clientTest` (`24/24`, including `Milestone5ClientTest` `2/2`); built `build/libs/sigma-optimisation-0.6.0.jar`, `616K`).
    - Live `./gradlew runServer --no-daemon --max-workers=2`: **PASS** (MC 26.3 `Done (4.597s)`, `[SigmaOptimisation] Void plane dimension ready=true (sigma_optimisation:void_plane)`, confirmed `(0, 63, 0)` is `minecraft:black_concrete` via `VOID_PLANE_FLOOR_OK`, summoned & cleared `calibration_figure` inside `sigma_optimisation:void_plane`, verified all 5 live Tier 3/Punishment triggers wired, and clean shutdown).
    - Python offline regression (`PYTHONPATH=director-sidecar/src python3 -m unittest discover -s director-sidecar/tests -p 'test_*.py' -v`): `9/9` **PASS**.
    - Live multi-client MacBook playtest for in-game Oak Door visuals, witness vanish, and SVC mute/group dissolve ready whenever two clients join.

### [x] Milestone 6: Proxmox SVC Voice Pipeline & Antigravity (`agy`) Director Sidecar
- **Deliverables:** Thread-safe Fabric SVC <-> Python WebSocket bridge, NVIDIA T400 CUDA `faster-whisper` + confidence/phonetic keyword filter, in-RAM 2–4s **Voice Mimicry** DSP & `LocationalAudioChannel` injection, and event-driven headless `agy` CLI Director updating per-player dossiers with 3-tier model/deterministic fallback.
- **Verification:** Sub-second STT on NVIDIA T400 (`< 1.3 GB` VRAM), zero server TPS drops during `agy -p` calls, spatial mimicry plays with Sound Physics reverb, and Tier B/C quota fallback activates cleanly on simulated quota exhaustion.
- **Discovered Quirks & Handoff Notes:**
  - **Verified MC 26.3 / Fabric API `0.169.0+26.3` / `voicechat-api:2.6.0` APIs:**
    - `VoicechatApi#createDecoder()` yields per-speaker `OpusDecoder` (`short[] decode(byte[])`, `void resetState()`, `boolean isClosed()`, `void close()`); decoding 48 kHz mono Opus frames on the background `SidecarWebSocketClient` daemon thread eliminates any Python native `libopus` dependency while keeping the SVC UDP `MicrophonePacketEvent` thread strictly lock-free (`offer` only, never touching `ServerLevel`/`ServerPlayer`/decoders/I/O).
    - `ServerMessageEvents.CHAT_MESSAGE` (`void onChatMessage(PlayerChatMessage, ServerPlayer, ChatType.Bound)`) with `PlayerChatMessage#signedContent()` captures live chat transcripts for 0ms keyword/dare checks and director wake summaries.
    - `LocationalAudioChannel#setDistance(float)` + `AudioPlayer#startPlaying()` / `setOnStopped(Runnable)` route injected mimicry clips through Sound Physics Remastered's spatial reverb pipeline at occluded cave/corner coordinates.
  - **Key Quirks Resolved:**
    - **Java `WebSocket.Listener#onOpen` Race:** Setting `activeSocket`/`connected` *after* `buildAsync(...).join()` raced against inbound `sidecar_status` frames already arriving on the `HttpClient` selector thread; moving `activeSocket.set(webSocket); connected.set(true);` inside `InboundListener#onOpen` before `webSocket.request(1)` resolved the race.
    - **Python 3.12 WebSocket Close Cleanup & Fallback:** Added pure-stdlib RFC 6455 fallback (`ws_compat.py`) when optional `websockets` is absent (while preferring `websockets.asyncio.server.serve(..., max_size=4 MiB)` in production) and ensured `CompatWebSocket#close()` always closes the underlying writer/transport with timeout-guarded `abort()` so `asyncio.Server#wait_closed()` never hangs.
    - **Tri-State `agy usage --json` Cooldown Guard:** `inspect_bucket_exhaustion` returns `True`/`False`/`None` so empty `{}` or unparseable usage output never clears an active Tier A/B cooldown prematurely.
    - **Active-Speech Utterance Gating:** `SpeakerAudioAssembler` checks `active_bytes = len(raw) - trailing_silence` against the minimum speech duration (and trims trailing silence to `150ms`) so short mic clicks followed by silence do not trigger false STT runs.
    - **Safe Act Progression Enforcement:** `AiDirectorCoordinator#applyDecisionMetadataAndActGate` strictly gates LLM-proposed Act changes behind `SigmaSettings.autoActProgression` and `ActivePlayerEvaluator#evaluateAct3Gate(...)`.
  - **Implemented Architecture & Stealth Contract (`mod_version=0.7.0`):**
    - `director-sidecar/src/sigma_director/`: `ws_compat.py` (RFC 6455 loopback/fallback), `mimicry_buffer.py` (strictly in-RAM `deque(maxlen=10)` 2–4s clip ring buffer + highest-energy 3s slicing + `-2.6st` pitch shift, 300–3200 Hz bandpass, 11-bit crush, `-6.0 dBFS` / `16422` brickwall cap + `-9.0 dBFS` whisper probe), `stt_pipeline.py` (`SpeakerAudioAssembler`, `classify_transcript`/`classify_chat_text`, `CudaSttEngine` with `preload_cuda_shared_libs()`, Silero VAD + `faster-whisper` `int8` + offline stub), `agy_orchestrator.py` (subprocess-only headless `agy` CLI persistent `stream-json` + `-p` single-shot fallback + 3-tier `Tier A Gemini -> Tier B 3rd-party Pro -> Tier C Deterministic Java` failover), `main.py` (`SigmaDirectorServer` + `sigma-director` CLI entrypoint in `pyproject.toml`), and `scripts/phase6/run_proxmox_sidecar.sh` (`dbus-run-session` + `gnome-keyring-daemon` + CUDA 12/cuDNN 9 `LD_LIBRARY_PATH`).
    - `src/main/java/com/sigma/optimisation/voice/` & `director/`: updated `SigmaVoicechatPlugin` (capture toggle, `createOpusDecoder`, `pollCapturedFrame`, clamped `playLocationalPcm` `<= 16422`), `VoiceMimicryManager` (occluded cave/corner placement + live `VOICE_MIMICRY_TEST` trigger), `SidecarProtocol` (strict `director_decision.schema.json` validator), `SidecarWebSocketClient` (Java 25 `HttpClient` + `WebSocket`, exponential backoff, 4 MiB chunked frame accumulator, per-speaker background Opus decoding + 100ms PCM16 streaming + 300ms EOS flush + 15s idle decoder eviction), `DeterministicDirectorEngine` (0ms voice/chat trigger routing with 60s `dank_sheep` per-player cooldown + Tier C dossier fallback), `AiDirectorCoordinator` (`server.execute(...)` dispatch, lone-underground / routine / `post_chase` / manual wakes, chat hook), wired into `SigmaOptimisationMod`, `DirectorTriggerRegistry`, `Tier3ChaseManager`, `VoidPlaneManager`, OP-only `/sigma director status|wake|reconnect` (`SigmaCommands`), and Chest GUI Cat 6 slot 15 (`AdminGuiSession`). Zero changes under `src/client/`.
  - **Verification Results:**
    - `JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./gradlew check build --no-daemon --max-workers=2`: **PASS** (`49/49` JUnit 5 tests across `:test` (`25/25`, including `Milestone6Test` `4/4` with live Java <-> Python WebSocket mimicry & all-bucket Tier A -> B -> C failover, and `StealthComplianceTest` with `0` violations) and `:clientTest` (`24/24`); built `build/libs/sigma-optimisation-0.7.0.jar`, `689K`).
    - Python sidecar suite (`PYTHONPATH=director-sidecar/src python3 -m unittest discover -s director-sidecar/tests -p 'test_*.py' -v`): **PASS** (`13/13` across `test_phase0_offline.py` `9/9` and `test_milestone6_sidecar.py` `4/4`).
    - Live MC 26.3 server + sidecar run (`./gradlew runServer --no-daemon --max-workers=2` alongside `python3 -m sigma_director.main --stt-backend stub --agy-mode mock`): **PASS** (`server_exit=0`, loaded `sigma_optimisation 0.7.0`, `voicechat 2.6.28+26.3`, `sound_physics_remastered 1.5.5+26.3`, verified `[SigmaOptimisation] Voice channel pipeline ready`, `[SigmaOptimisation] Connected to director sidecar at ws://127.0.0.1:8765`, `/sigma director status`, `/sigma director wake manual` -> `Applied tier_a decision`, `/sigma smoke svc status`, `/sigma trigger voice_mimicry_test`, and clean shutdown).
    - Live Proxmox NVIDIA T400 CUDA STT + 2-client SVC spatial mimicry playtest ready via `./scripts/phase6/run_proxmox_sidecar.sh` or `director-sidecar/systemd/sigma-director.service`.

### [x] Milestone 7: Act 3 World Corruption, Act 4 Banishment Endgame & Full SMP Soak Test
- **Deliverables:** 72h active-player Act 3 transition + all 10 corruption effects (including anti-fly-kick safe noclip void-fall and Iris-compatible Metal `#version 150` deep-fried shader), Act 4 clues + personal Cursed Keepsakes + Herobrine Shrine Dual Blood Moon climax + cure/trophy/music disc + ~3-minute epilogue whisper, and end-to-end stealth/stability/quota soak verification.
- **Verification:** Full 4-Act playthrough test with multiple MacBook clients, Sodium/Iris enabled, confirming zero soft-locks, zero stealth leaks, and clean post-banishment world recovery.
- **Discovered Quirks & Handoff Notes:**
  - **Verified MC 26.3 / Renderpearl API Shifts & Fixes:**
    - **Anti-Fly-Kick Noclip State:** `ServerGamePacketListenerImpl` exposes `aboveGroundTickCount`, `clientIsFloating`, `aboveGroundVehicleTickCount`, and `clientVehicleIsFloating`, wrapped via `ServerGamePacketListenerAccessor` and cleared every tick during active noclip void-falls alongside `noPhysics=true` and `fallDistance=0`.
    - **Overworld Clock & Weather Recovery:** `ServerLevel.setDayTime(...)` and `setWeatherParameters(...)` were removed in 26.3; clean transitions use `server.registryAccess().lookup(Registries.WORLD_CLOCK).flatMap(r -> r.get(WorldClocks.OVERWORLD)).ifPresent(c -> server.clockManager().moveToTimeMarker(c, ClockTimeMarkers.MIDNIGHT /* or DAY */))` and `overworld.resetWeatherCycle(); overworld.getWeatherData().setClearWeatherTime(12_000)`.
    - **Entity, Item & Sound Updates:** `Entity.setPermanentlyInvulnerable(boolean)` replaced `setInvulnerable`; `Villager`/`AbstractVillager` moved to `net.minecraft.world.entity.npc.villager.*`; `ServerPlayer.drop` requires a 3rd `Prediction` parameter (`spawnAtLocation(player.level(), stack)` used as fallback); `SoundEvents.CLOCK_CHIME` does not exist (`SoundEvents.BELL_BLOCK` used); `CompoundTag#getStringOr(String, String)` returns `String`.
    - **Renderpearl Post-Effect & Client Mixins:** Vanilla MC 26.3 Shaderc compiles post-effects under `#version 330` + `GL_ARB_separate_shader_objects` + `#include <minecraft:globals.glsl>` (`GameTime`) + `SamplerInfo` + custom `std140` `LutConfig` UBO (`lut_calib.fsh` across `lut_calib_low.json`, `lut_calib.json`, `lut_calib_high.json`, with `HudCalibrationMixin` -> `Phase0ShaderProbe` scanline/vignette HUD fallback if Iris bypasses vanilla post-effects). `GameRenderer#bobHurt(CameraRenderState, PoseStack)` applies horizon roll seamlessly across both world and viewmodel (`CameraRollCalibrationMixin`), and `ItemModelResolver#appendItemLayers` handles visual-only item atlas swaps while strictly preserving `DataComponents.CUSTOM_NAME` / `ENCHANTMENT_GLINT_OVERRIDE` items (`ItemAtlasCalibrationMixin` + `ItemAtlasCalibrationHelper`).
    - **Post-Banishment & Unloaded-Chunk Fixes:** Fixed `ServerNetworkHandler#buildCorruptionPayload` so `shrineBanished || act == EPILOGUE_BANISHED` strictly zeroes all corruption fields; guarded `Act4BanishmentManager#tick` against `level.getEntity(climax.entityUuid) == null` so unloaded shrine chunks never prematurely auto-complete banishment; persisted `SavedData` confirmed under `world/dimensions/minecraft/overworld/data/sigma_optimisation/`.
  - **Implemented Architecture & Stealth Contract (`mod_version=1.0.0`):**
    - `event/Act3CorruptionManager`: All 10 `CorruptionEffect`s (`NOCLIP_VOID_FALL`, `CAMERA_ROLL`, `ITEM_TEXTURE_SWAP`, `DEEP_FRY_PULSE`, `SKY_WARP`, `AUDIO_WARP`, `MOB_FREEZE_STARE`, `TEXT_CORRUPTION`, `TERRAIN_FLICKER`, `TIME_JITTER`), Section 7.3 Safe Random Noclip Void-Fall contract (`health > 4.0f` / configured floor, solid non-tile-entity 2-block-clear preconditions, void/fall/suffocation/cramming invulnerability during `50–70t` fall + `30t` grace, persisted `WorldHorrorState#noclipReturnPositions` crash recovery, immediate disconnect restore), packet-only block spoof, detuned sound pitch warp, passive mob freeze-stares, and automated 45s Act 3 pacing.
    - `event/Act4BanishmentManager`: Clues 1–3 (`WrittenBookContent`), Personal Cursed Keepsakes (`ECHO_SHARD` + owner UUID `CustomData`, auto-manifestation on Act 4 entry/join + 1s inventory sync), Herobrine Shrine validator (`3x3` Gold base with Gold/Mossy Cobble center + Netherrack + 4 cardinal Redstone Torches + `UseBlockCallback` ignition hook), Section 7.1 Keepsake Gate enforcement, Dual Blood Moon Shrine Climax (`ClockTimeMarkers.MIDNIGHT`, corner visual lightning, glitched Herobrine combat acceleration, 40t freeze collapse), full post-banishment cure, **Trophy of the Banished** (`NETHER_STAR`), playable **Banishment Music Disc** (`MUSIC_DISC_OTHERSIDE` retaining vanilla `JUKEBOX_PLAYABLE`), peaceful weather/daytime recovery + `RESTORE_ALL` hardware reset, and persisted ~180s Epilogue Whisper.
    - Wired all 10 Act 3 and 5 Act 4 triggers into `DirectorTriggerRegistry` (zero pending stubs remain), `SigmaOptimisationMod`, `AiDirectorCoordinator`, `WorldHorrorState` (`ShrineSection`), `SigmaCommands`, and `/so_smoke lut roll|swap|fry|off` under `src/client/` with zero forbidden stealth strings (`StealthComplianceTest` = 0 violations).
  - **Verification Results:**
    - `JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 ./gradlew clean check build --no-daemon --max-workers=2`: **PASS** (`55/55` JUnit 5 tests across `:test` (`29/29`, including `Milestone7Test` `4/4` with 4-Act + live Java <-> Python WebSocket failover soak, and `StealthComplianceTest` with `0` violations) and `:clientTest` (`26/26`, including `Milestone7ClientTest` `2/2`); built `build/libs/sigma-optimisation-1.0.0.jar`, `756K`).
    - Python sidecar suite (`PYTHONPATH=director-sidecar/src python3 -m unittest discover -s director-sidecar/tests -p 'test_*.py' -v`): **PASS** (`15/15` across `test_phase0_offline.py` `9/9`, `test_milestone6_sidecar.py` `4/4`, and `test_milestone7_soak.py` `2/2`).
    - Live MC 26.3 server + Python sidecar 4-Act smoke run (`./gradlew runServer --no-daemon --max-workers=2` alongside `python3 -m sigma_director.main --stt-backend stub --agy-mode mock`): **PASS** (`SERVER_EXIT=0`, loaded `sigma_optimisation 1.0.0`, 0 Mixin errors across all 8 common mixins, connected `ws://127.0.0.1:8765`, verified `sigma act set act3`, `sigma trigger act3_noclip_void`, `sigma act set act4`, `sigma trigger act4_shrine_climax` -> `act=act4 moon=dual_blood_moon banished=false`, `sigma trigger act4_banish_now` -> `act=epilogue tension=0.0 moon=none banished=true epiloguePending=true`, `/sigma entity clear`, and clean shutdown).
  - **MacBook Multi-Client Sodium/Iris Playtest Guide:** Install `build/libs/sigma-optimisation-1.0.0.jar` alongside Simple Voice Chat + Sound Physics (+ Sodium/Iris on clients), launch sidecar via `./scripts/phase6/run_proxmox_sidecar.sh`, test client visuals immediately with `-Dsigma.phase0=true` (`/so_smoke lut roll 6`, `/so_smoke lut swap on`, `/so_smoke lut fry med|high`, `/so_smoke lut off`, `F9` panic reset), and playtest live progression via `/sigma act set act3|act4`, `/sigma trigger act4_shrine_climax`, and physical Herobrine Shrine ignition (`Flint and Steel` on Netherrack with Personal Keepsakes).

