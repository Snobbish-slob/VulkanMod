# VulkanMod port to Minecraft 26.3: status report

Scope: what is in this repository (branch `port-26.3`, HEAD `1421f3c`) and what was done in the
session that produced it. Anything not verifiable from those is marked **unknown**.

Testing note up front: the author of the code (Claude) had no GPU. Every runtime observation below
comes from logs and screenshots the repository owner sent back from their own machine. See section 6.

## 1. Base

| Item | Value |
|---|---|
| Upstream | xCollateral/VulkanMod, via the fork Snobbish-slob/VulkanMod |
| Starting commit | `087ef24e58e5522dec5ccb44f279768786bfb6da` "Refactor PipelineState" (2026-08-10) |
| Base target | Minecraft 1.21.11, Loader 0.18.4, Fabric API 0.140.0+1.21.11, mod version `0.6.8+1.21.11-dev`, Loom `1.14-SNAPSHOT`, Java release 21 |
| Port target | Minecraft **26.3** (version id `26.3`, release; not a snapshot). The client jar used for cross-checking was downloaded from Mojang's version manifest and its SHA-1 matched the manifest. |
| Mappings | None. `build.gradle` has no `mappings` line; the base used `loom.officialMojangMappings()`. 26.3 is unobfuscated, so classes are referenced by their Mojang names directly. |
| Loader | Fabric Loader `0.20.1` (`gradle.properties`); `fabric.mod.json` requires `>=0.19.5` |
| Loom / Gradle | Loom `1.18.4` (plugin id `net.fabricmc.fabric-loom`), Gradle `9.7.1` |
| Fabric API | `0.165.0+26.3`, bundled as nested modules |
| Java | release 25 (`it.options.release = 25`); `fabric.mod.json` requires `java >=25` |
| Mod version | `0.6.8+26.3-dev` |
| Declared range | `"minecraft": "~26.3"` |
| LWJGL | 3.4.3 (from the launcher log, not pinned by this repo) |
| Commits on top of base | 24 (listed in section 5 of `git log 087ef24..HEAD`) |

## 2. Files changed, grouped by reason

Totals against the base: 100 modified, 19 added, 76 deleted (source and resources). Added/modified
files are listed individually; deleted files are summarized by group.

### A. Package/class moves and signature changes (mechanical, commit `0b2f1e3` and parts of `044d0e1`)
- `render/vertex/CustomVertexFormat.java`, `render/vertex/TerrainBufferBuilder.java`, `render/vertex/TerrainBuilder.java`, `render/vertex/TerrainRenderType.java`, `render/vertex/QuadSorter.java`: vertex format and index type now carry `GpuFormat`; `VertexFormat.Mode/IndexType` replaced.
- `render/VBO.java`, `render/util/DrawUtil.java`, `vulkan/util/DrawUtil.java`, `render/sky/CloudRenderer.java`, `render/shader/CustomRenderPipelines.java`, `render/shader/PipelineManager.java`, `render/shader/ShaderLoadUtil.java`: `Tesselator` removed, `com.mojang.blaze3d` GPU classes moved to `com.mojang.renderpearl`.
- `render/chunk/ChunkStatusMap.java`, `mixin/chunk/ClientChunkCacheM.java`, `mixin/chunk/ClientPacketListenerM.java`: `ChunkPos` is a record, `replaceWithPacketData` signature changed.
- `render/chunk/build/light/**` (6 files), `render/chunk/build/RenderRegion.java`, `render/chunk/build/RenderRegionBuilder.java`: `LightTexture` statics moved to `LightCoordsUtil`, `isLightPermeable`/`canOcclude` replaced old queries.
- `render/chunk/build/renderer/BlockRenderer.java`, `render/chunk/build/renderer/FluidRenderer.java`: `BakedQuad` is a record with `MaterialInfo`; fluids read sprite, layer and tint from `FluidModel`.
- `mixin/render/block/BakedQuadM.java`, `mixin/render/particle/QuadParticleRenderStateM.java`, `mixin/render/vertex/BufferBuilderM.java`, `mixin/render/RenderTypeM.java`, `mixin/vertex/SpriteCoordinateExpanderM.java` (now a record with `UvMapping`), `mixin/texture/update/MTextureManager.java`: signature/field changes.
- `mixin/debug/*` (3 files), `mixin/profiling/KeyboardHandlerM.java`, `mixin/profiling/LevelRendererMixin.java`: renamed targets, SDL key events.
- `render/profiling/BuildTimeProfiler.java`, `render/profiling/ProfilerOverlay.java`, `config/gui/render/GuiRenderer.java`, `config/gui/render/PolygonRenderState.java`, `config/gui/widget/ModIconWidget.java`: GUI extraction API (`GuiGraphicsExtractor`), `GuiRenderState` moved.
- `render/chunk/frustum/VFrustum.java`, `mixin/chunk/FrustumMixin.java`: `calculateFrustum(Matrix4fc, Matrix4f)` descriptor.
- `Initializer.java`, `resources/fabric.mod.json`, `resources/vulkanmod.accesswidener`: metadata and removed access-widener entries (see section 3).

### B. Fabric Renderer API redesign (commit `2cd69ed`)
- `render/chunk/build/frapi/VulkanModRenderer.java`, `frapi/mesh/{EncodingFormat,MeshImpl,MeshViewImpl,MutableMeshImpl,MutableQuadViewImpl,QuadViewImpl}.java`, `frapi/helper/{GeometryHelper,NormalHelper,TextureHelper}.java`, `frapi/render/{AbstractBlockRenderContext,AbstractRenderContext}.java`: refreshed from Indigo 26.3 (Apache-2.0 lineage, stated in the commit; exact upstream commit of Indigo: **unknown**). Block tints use `BlockTintSource` lists.
- Added: `frapi/mesh/{ItemGlintRenderType,ItemGlintSpecialRenderType,ItemRenderType}.java`, `frapi/render/{AltModelBlockRendererImpl,ExtendedBlockModelFeatureRenderer,ExtendedItemFeatureRenderer,ItemSheetedDecalTextureGenerator}.java`, `mixin/render/frapi/ItemFeatureRendererAccessor.java`.

### C. SDL3 windowing and input (commit `a0c6e97`)
- `config/Platform.java`, `config/video/VideoModeManager.java`, `config/option/Options.java`, `vulkan/Vulkan.java`, `vulkan/device/Device.java`, `vulkan/device/DeviceManager.java`, `vulkan/framebuffer/SwapChain.java`: SDL3 Vulkan surface/extension calls instead of GLFW.
- `mixin/debug/KeyboardHandlerM.java`, `mixin/wayland/KeyboardHandlerM.java`, `config/gui/VOptionList.java`, `config/gui/VOptionScreen.java`, `config/gui/widget/{VAbstractWidget,RangeOptionWidget,VTextInputWidget}.java`: SDL key constants, left mouse button is `1` instead of `0`.

### D. New GPU backend interface (commit `e45f757` and later)
All of `render/engine/` is the 26.3 `com.mojang.renderpearl.backend.api` implementation:
- Added: `VkBackend`, `VkGpuSurface`, `VkFence`, `VkQueryPool`, `VkRenderPipeline`, `VkTransientMemory`.
- Rewritten: `VkGpuDevice`, `VkCommandEncoder`, `VkRenderPass`, `VkGpuBuffer`, `VkGpuTexture`, `VkSampler`, `VkTextureView`, `VkConst`.
- Vulkan layer reworked to fit: `vulkan/Renderer.java` (lazy frame start, serial fences, resumable pass), `vulkan/Drawer.java`, `vulkan/VRenderSystem.java`, `vulkan/framebuffer/{Framebuffer,RenderPass}.java`, `vulkan/shader/{DescriptorSets,GraphicsPipeline,Pipeline,PipelineState}.java`, `vulkan/texture/{ImageUtil,VTextureSelector,VulkanImage}.java`, `render/texture/ImageUploadHelper.java`.

### E. Chunk renderer hooks for the split extract/render pipeline
- Added: `mixin/chunk/LevelExtractorM.java`, `mixin/render/backend/PreferredGraphicsApiM.java`, `mixin/render/CameraMixin.java` (infinite far plane moved here), `mixin/render/clouds/CloudRendererM.java`, `mixin/profiling/HudMixin.java`.
- Modified: `mixin/chunk/LevelRendererMixin.java`, `render/chunk/WorldRenderer.java`, `mixin/render/MinecraftMixin.java`, `mixin/render/FogRendererMixin.java`, `mixin/profiling/GuiMixin.java`, `mixin/screen/OptionsScreenM.java`, `mixin/chunk/SectionBufferBuilderPoolM.java` (re-added, handler changed to `argsOnly`).

### F. Crash fixes found by running on real hardware
- Mixin handler signatures: `FrustumMixin`, `ClientChunkCacheM`.
- `@Local` captures removed: `FogRendererMixin`, `GuiMixin` (moved to `HudMixin`).
- `LevelRendererMixin`: `repositionCamera` overwritten (null `ViewArea`).
- `GraphicsPipeline.java`/`PipelineState.java`: front face now taken from pipeline state; decoder shift/mask fixed.

### G. Performance changes (not required for the port)
`render/engine/VkCommandEncoder.java`, `VkRenderPass.java`, `VkRenderPipeline.java`, `VkGpuSurface.java`, `VkGpuDevice.java`, `vulkan/Renderer.java`, `vulkan/framebuffer/RenderPass.java`, `vulkan/texture/{VulkanImage,ImageUtil}.java`, `vulkan/shader/DescriptorSets.java`, `vulkan/device/DeviceManager.java`: transfer batching, descriptor reuse, bind skipping, fixed general layout, clear folding, pipeline precompile, push descriptors.

### H. Deleted
- 7 files in `gl/` (OpenGL emulation) and `mixin/compatibility/` (GL11/14/15/30, PostPass): 26.3 has a backend interface.
- `mixin/window/*`, `mixin/wayland/{InputConstantsM,MinecraftMixin}`: GLFW window code; SDL3 window is vanilla's.
- `mixin/render/{GlStateManagerM,RenderSystemMixin,GuiRendererMixin,PictureInPictureRendererM,RenderSetupAccessor,GameRendererMixin}`, `mixin/render/frame/*`, `mixin/render/target/*`, `mixin/render/shader/*`, `mixin/util/ScreenshotMixin`, `vulkan/pass/*`, `vulkan/util/ScreenshotUtil`: old OpenGL-era frame/target/shader/screenshot hooks.
- `mixin/render/frapi/*` (old), `render/chunk/build/frapi/accessor/*`, `render/chunk/build/frapi/render/{BlockRenderContext,ItemRenderContext,MeshItemCommand,QuadToPosPipe,SimpleBlockRenderContext}`: replaced by the new Renderer API.
- `mixin/vertex/{DefaultVertexFormatM,EntityOutlineGeneratorM,VertexMultiConsumersM}`, `mixin/render/vertex/{VertexConsumerM,VertexFormatMixin,IndexTypeMixin}`, `mixin/render/buffer/VertexFormatMixin`, `interfaces/VertexFormatMixed`: target classes/methods gone or behavior now in vanilla.
- `mixin/render/color/BlockColorsM`, `render/chunk/build/color/BlockColorRegistry`, `interfaces/color/BlockColorsExtended`: `BlockTintSource` replaced `BlockColor`.
- `mixin/texture/{SpriteContentsAnimatedTextureM,TextureAtlasSpriteMixin}`, `mixin/texture/update/MLightTexture`, `render/texture/SpriteUpdateUtil`: workarounds for the old flipped viewport / disabled code.
- `mixin/chunk/{SectionRenderDispatcherM,ViewAreaM}`, `mixin/profiling/TimerQueryM`, `mixin/render/entity/LevelRendererM`, `mixin/render/clouds/LevelRendererM`, `mixin/screen/ScreenM`: see section 3.
- `render/engine/{EGlProgram,VkDebugLabel,VkFbo}`, `interfaces/shader/ExtendedRenderPipeline`.

Shader files under `src/main/resources/assets/vulkanmod/shaders/`: **no changes** versus the base (empty diff).

## 3. Incomplete, disabled, stubbed, swallowed, removed

**Disabled / forced off**
- Order-independent ("improved") transparency: `MinecraftMixin` forces `improvedTransparency` off at startup; the option's UI block in `Options.java` is commented out (`// TODO: improved transparency`). `LevelRendererMixin` also redirects the OIT terrain draw (`ChunkSectionsToRender.renderOit`) to a no-op, so translucent terrain is only drawn by the classic pass.
- "Fabulous" graphics preset: forced to Fancy.
- Vanilla's chunk renderer is replaced: `LevelRendererMixin` overwrites `prepareChunkRenders`, `prepareChunkRendersIndirect`, `compileSections`, `isSectionCompiledAndVisible`, `hasRenderedAllSections`, `repositionCamera`, `invalidateCompiledGeometry`, `resetLevelRenderData`; `LevelExtractorM` overwrites `extractVisibleBlockEntities`, `applyFrustum`, `setSectionDirty`, `countRenderedSections`, `sectionStatistics`. Vanilla-side chunk statistics and the chunk-visibility debug renderers therefore show nothing meaningful: **unknown** whether any of them throws.
- Single color attachment only: `VkCommandEncoder.createRenderPass` throws `UnsupportedOperationException` for more than one. `VkGpuDevice` reports `maxColorAttachments 1`. The game's own passes in use at the time of testing never hit this; whether any 26.3 feature does is **unknown**.
- Draw-indirect/multi-draw features: the device reports `maxDrawIndirectDrawCount 0` and no multi-draw, so vanilla's multi-draw-indirect terrain path is off (VulkanMod's own indirect draw is separate and still used).
- Mipmapped array/cube texture copies are only partly handled: clears of textures with more than one mip level or layer are not deferred; whether every copy path is correct for cubemaps is **unknown**.
- `ImageUtil.java:148` `// TODO: implement blit` (upstream, untouched).
- Access widener: entries for classes removed in 26.3 were dropped; only `ModelPart$Polygon/$Vertex` and `SpriteContents$FrameInfo/$AnimatedTexture` remain.
- `profiling.GameLoadTimeEventM` exists in the source tree but is not listed in the mixin config (pre-existing; unknown why).
- Unused shader override files remain under `assets/vulkanmod/shaders/core` and `post` (they produce "Invalid path in mod resource-pack" errors in the log for `terrain_earlyZ`).

**Removed to get it working**
- Entity batching (`render/entity/LevelRendererM`), lightmap rewrite (`MLightTexture`), `SectionRenderDispatcherM`: were fully commented out upstream already.
- `IndexTypeMixin` (forced 16-bit indices): removed because it would corrupt batches over 65,535 vertices on 26.3.
- Fast-path vertex wrappers for `VertexMultiConsumer`, `OutlineBufferSource`: target classes no longer exist; those consumers fall back to vanilla writing.
- `VertexConsumerM.putBulkData` fast path: target method gone; not rewritten against `putBakedQuad`. Gain/loss: **unknown** (not measured).
- Screenshot override (`ScreenshotMixin`, `ScreenshotUtil`): removed; whether screenshots work: **unknown** (not tested).
- Precompilation of `CustomRenderPipelines` at shader load (`ShaderManagerM`): removed.

**Error handling that swallows or downgrades errors**
- `VkGpuDevice.compilePipeline`: catches `Exception`, logs, returns `Pending.NULL` (the pipeline then silently fails to exist).
- `VkRenderPipeline.precompile`: catches `RuntimeException`, logs a warning, compiles on first use instead.
- `VkBackend.loadLibrary`/`createDevice`: catch and rethrow as `BackendCreationException` (not swallowed, but converted).
- `VkGpuSurface.configure`: catches `RuntimeException` and rethrows as `SurfaceException`.
- Texture-to-texture copy throws `IllegalStateException` if a texture is not in the fixed general layout; textures created elsewhere than `VkGpuDevice.createTexture` would hit it (none known).

**Other TODO/FIXME markers in the tree** (27, mostly upstream): `Options.java:293`, `DebugEntryMemoryM.java:29`, `RenderSection.java:230/371`, `AreaBuffer.java:183` ("moving only used segments causes corruption"), `TerrainBuilder.java:36/120/135`, `FluidRenderer.java:436`, `DeviceManager.java:191/235`, `Framebuffer.java:298` ("multi color attachments"), `SpirvPipeline.java:226`, and others. Which ones the port introduced: **unknown** (not separated).

## 4. Known and suspected bugs

**Seen on the owner's machine (all fixed in later commits unless noted)**
1. Crash at startup: mixin descriptor mismatch in `FrustumMixin`.
2. Crash at startup: `@Local FogData` could not be resolved in `FogRendererMixin`.
3. Crash entering a world: null `ViewArea` in `LevelRenderer.repositionCamera`.
4. Terrain looked hollow (front/back faces swapped).
5. VulkanMod settings screen ignored clicks (hover worked): SDL button numbering.
6. Black window before the first frame during the first crashes (expected: crash happened before rendering).

**Not fixed / unconfirmed**
- Errors in the launcher log unrelated to rendering: narrator fails to load `libflite` on the owner's Arch install.
- "Invalid path in mod resource-pack vulkanmod: shaders/basic/terrain_earlyZ/…" logged twice at every start (cosmetic, cause unverified beyond the path being rejected by the resource loader).
- The log line "Detected unexpected shutdown during last game startup: forcing preferred graphics API to OpenGL" is vanilla reacting to earlier crashes; the mixin ignores it.
- After the performance commits the owner reported it "works and runs smoother"; no visual glitch was reported, but not every code path was exercised (section 6).

**Suspected, not observed**
- Fixed general layout (`e086951`), clear folding (`3d183c8`), push descriptors (`86f3a21`): glitches would show as flicker, one-frame-late effects, wrong textures. None reported.
- Mip-level/cubemap/array texture paths, anything using more than one color attachment, screenshots, resizing/minimizing/fullscreen toggling, swapchain recreation: not exercised, outcome **unknown**.
- Multi-GPU, non-NVIDIA drivers, Wayland native (the test ran under XWayland/x11): **unknown**.
- Order-independent transparency being forced off may leave translucent sorting differences versus vanilla.
- The pipeline precompile guesses depth format `D32_SFLOAT`; a pipeline drawn to a differently formatted target just compiles on first use.

## 5. Build and run

Requirements: JDK 25, internet access for Gradle to fetch Minecraft 26.3 and libraries.

```
git clone https://github.com/Snobbish-slob/VulkanMod.git
cd VulkanMod
git checkout port-26.3
export JAVA_HOME=/path/to/jdk-25
./gradlew build
```

Output: `build/libs/VulkanMod-0.6.8+26.3-dev.jar` (plus a `-sources.jar`). A prebuilt copy is committed at
`dist/VulkanMod-0.6.8+26.3-dev.jar`.

Notes from this session: Maven Central once returned HTTP 429 mid-build; retrying with
`--max-workers=2` succeeded. The build prints about 15 warnings (Unsafe deprecation and unchecked
operations). A development client with `./gradlew runClient`: **unknown** (never run in this session).

To run the jar: Fabric Loader >= 0.19.5 (tested with 0.20.1), Minecraft 26.3, Java 25, drop the jar in
`mods/`. Fabric API modules are bundled; a separate Fabric API install is not required (the
launcher log listed the bundled modules).

## 6. What was tested and what was not

**How testing happened.** The code was written and built in a cloud container with no GPU and no
display. "Builds" was the only thing verified there (`./gradlew build` succeeded after each commit).
Mixin correctness was additionally checked with scripts comparing handler descriptors, `@At` targets,
shadow fields and accessors against the 26.3 client jar's bytecode, which caught several errors
before they reached the owner. Those scripts live outside the repo and are not committed.

**Tested by the owner on real hardware** (Arch Linux, RTX 3070, NVIDIA 615.78.08, Vulkan 1.4.351,
XWayland/x11, Prism Launcher, Java 25.0.1, Loader 0.20.1), reported through logs and screenshots:
- Game launches with the VulkanMod backend selected; device and window created; title screen renders.
- Resource loading, texture atlases, sound engine start.
- Creating and loading a singleplayer world; terrain, entities, hand and HUD render.
- VulkanMod settings screen responds to clicks after the fix.
- After each performance round the owner reported it worked and felt smoother (rounds 1, 2, and the
  four-change round). No measurements were taken; "smoother" is the owner's impression.

**Not tested / unknown**
- Anything quantitative: no FPS, frame-time or GPU-utilization numbers exist. The GPU timer queries
  (`VkQueryPool`) have never been read on real hardware.
- Multiplayer, nether/end, rain/weather, night, underwater/fog types, clouds, particles, translucent
  blocks, map items, enchant glint, dropped items, GUI blur, entity outlines/glowing, spectator
  views, F3 overlays and the VulkanMod profiler overlay: not specifically exercised or reported.
- Window resize, minimize, fullscreen and video-mode changes, vsync toggle, frame-queue-size change.
- Screenshots, resource pack reload, world switch without restart, long sessions, memory leaks.
- Other GPUs/vendors/platforms (Windows, macOS, AMD, Intel, Wayland-native).
- The restored `SectionBufferBuilderPoolM` was verified only by build and bytecode signature check; the
  owner's confirmation after that commit was about later performance commits, so its in-game effect
  on memory is **unknown**.
- No automated tests exist or were added.

## 7. 26.3 rendering changes: handled and not handled

**Handled**
- New GPU backend interface (`com.mojang.renderpearl`): `GpuBackend`, `GpuDeviceBackend`,
  `CommandEncoderBackend`, `RenderPassBackend`, `GpuSurfaceBackend`, `BackendRenderPipeline`
  implemented in `render/engine/` (device, buffers, textures, views, samplers, fences, timestamp
  query pools, transient memory, surfaces, pipelines).
- Frame flow: configure surface, acquire, render, blit from the main target, submit, present.
- SDL3 windowing/input and Vulkan surface creation, including a hidden probe window for device
  selection before the real window exists.
- Reversed depth (clear 0.0, greater-or-equal), non-flipped viewport, clockwise front face, vertical
  flip in the swapchain blit (bottom-up render-target layout).
- Split `LevelExtractor`/`LevelRenderer`: extraction hooks and render-side redirects as described in
  section 3.
- Fabric Renderer API redesign, `BlockTintSource`, `GuiGraphicsExtractor`, `BakedQuad` record,
  `FluidModel`, `Camera` projection moved (infinite far plane re-hooked in `CameraMixin`).
- Vanilla pipelines compiled by the game: the backend receives already-compiled SPIR-V plus
  reflection and assigns nothing itself (the game's frontend sets descriptor bindings equal to the
  uniform index in set 0 and attribute locations before calling the backend). `VkRenderPipeline`
  builds its layout from those bindings. Dynamic uniform buffers, texel buffers (`CloudFaces`,
  `R8_SINT`) and push constants are mapped.

**Not handled / left as is**
- **Order-independent transparency:** not implemented. Forced off at startup, option hidden, OIT
  terrain call no-opped (section 3). Vanilla's OIT passes themselves (depth-bounds, transmittance
  targets, `OitRenderPassProvider`) exist in the game but are never enabled, so whether they would
  work through this backend (multiple color attachments are unsupported) is **unknown** and
  untested.
- **ShaderC / `#include` / location shader changes:** VulkanMod's own shaders (terrain, clouds,
  blit under `assets/vulkanmod/shaders`) were **not modified** and still go through VulkanMod's
  existing SPIR-V pipeline (`vulkan/shader/SpirvCompiler`, `converter/*`, `ShaderLoadUtil`), whose
  behavior against 26.3's shader include/location handling was not audited. They compiled and ran on
  the owner's machine for terrain and clouds (terrain was reported rendering; clouds not
  specifically reported). Vanilla's own shaders go through vanilla's `GlslCompiler`/`PipelineBuilder`
  in the game, not through this mod, so ShaderC/`#include`/location behavior there is vanilla's. Whether
  any VulkanMod shader uses a construct that conflicts with 26.3's include or location rules:
  **unknown**.
- `VulkanMod` pipelines for GUI polygons (`CustomRenderPipelines`) were ported to the new pipeline
  description; their shader sources were not changed. Behavior across all GUI screens: **unknown**.
- Vanilla's new multi-draw/indirect terrain path is not used (features reported off).
- Vanilla's chunk occlusion graph, section dispatcher, compile/upload pipeline: bypassed, not ported.
- Vanilla-side chunk debug visualizations: see section 3.
- Anything in 26.3 not touched by the code paths listed above: **unknown**; no systematic diff of 26.3
  rendering changes was performed beyond what compile errors, crash logs and the targeted bytecode checks
  revealed.

## 8. Vulkan validation layers

- **Never enabled.** `Vulkan.ENABLE_VALIDATION_LAYERS` is `false` in the committed code (a commented
  `true` line sits next to it), and no run in this session set it to `true`.
- Therefore the validation layer has reported nothing, and the absence of validation errors is not
  evidence of correctness. All synchronization work (general layout, merged barriers, clear folding,
  push descriptors, transfer batching, wait stage change on the acquire semaphore) is unvalidated.
- The owner's logs show only the extensions the device enabled (`VK_KHR_swapchain`,
  `VK_EXT_multi_draw`, `VK_KHR_synchronization2`, `VK_AMD_buffer_marker`, `VK_KHR_dynamic_rendering`)
  before the push-descriptor change; whether `VK_KHR_push_descriptor` was enabled on their device after
  it is **unknown** (no log from after that commit was provided).
- Recommended next step (not done): set the flag to `true`, run with the Khronos validation layer
  installed (and synchronization validation), and play through the list in section 6.
