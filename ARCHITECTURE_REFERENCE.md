# Архитектура SeedgenLOD (модульные пайплайны)

Мод разделён на изолированные подсистемы и пайплайны под пакетом `dev.seedgenlod`, чтобы правки в одной области (тени, шейдеры Iris, DH-совместимость, генерация мира, LOD-хранилище или UI) не требовали изменений в соседних подсистемах.

## Схема зависимостей

```mermaid
flowchart LR
    Client["client/ (events, commands, ui)"] --> Render["render/vanilla + render/common"]
    Client --> Worldgen["worldgen/ + lod/"]
    Render --> Pipeline["LodRenderPipeline / PipelineSelector"]
    Pipeline --> VanillaPipe["VanillaLodPipeline (render/vanilla/)"]
    Pipeline --> IrisPipe["IrisLodRenderer (compat/iris/)"]
    Pipeline --> DhPipe["DhCompatPipeline (compat/dh/)"]
    Render --> Shadow["ShadowPipeline (render/shadow/)"]
    Render --> Common["render/common/ (FrustumHiZ, Mesher, Math)"]
    Compat["compat/{iris,dh,create,railways,reterraforged,streamsreflowing}"] --> CompatCommon["compat/common/ (ModCompat, ReflectLookup, CompatFlags)"]
    Worldgen --> Bake["bake/ + structure/ + visual/"]
    Worldgen --> Lod["lod/ + memory/"]
    Common --> Lod
```

### Инварианты зависимостей
- `render/common/` не импортирует классы из `compat/*`.
- `lod/` и `worldgen/` не импортируют классы рендера (`render/*`) или шейдерных мостов (`compat/iris`, `compat/dh`).
- `render/shadow/` не имеет обратных зависимостей на `compat/iris/`.
- Все опциональные моды изолированы в `compat/<mod>/`, защищены через `CompatFlags` / `ReflectLookup` (`MethodHandle`) / `ConditionalMixinPlugin` и не требуют compile-time зависимостей.

---

## Подсистемы и пайплайны

### 1. Построение мира и запекание (`worldgen/`, `bake/`, `structure/`, `visual/`)
- **`worldgen/scheduling/`**: `SeedgenManager` управляет очередями генерации (`SpiralChunkQueue`), кэшем (`SeedStorage`) и жизненным циклом планировщика.
- **`worldgen/terrain/`**:
  - `SeedTerrainGenerator` + `SeedTierDetector` + `FastLodColumnGenerator` — выбор режима генерации и быстрая генерация колонок LOD.
  - `LodTerrainProvider` — унифицированный доступ к рельефу.
- **`worldgen/` (автономный движок)**: `AutonomousWorldGenEngine` координирует `CoarseLodColumnGenerator`, `DetailLodChunkGenerator`, `MacroSurfaceClassifier`, `CoarseCanopyModel`, `CoarseCaveCarver`.
- **`worldgen/{trees,structures,decoration,context}`**: `ExactSeedTreePlacer`, `ExactSeedStructurePlacer`, `DecorationFeatureSequence`, `RegionWorldGenLevel`, `VoxelRegionContext`, `ZeroLockPrng`.
- **`structure/`**: `BoxOctree`, `TemplatePoolDeduplicator` — геометрия и дедупликация Jigsaw-структур.
- **`bake/`**:
  - `NoiseGraphCompiler` (координатор) + `HeightStubChunk`, `SurfaceRuleCompiler`, `FallbackTerrainProviders`, `KarstCavesSampler`.
  - `WorldBakeManager`, `FeatureSandboxBaker`, `BakedCacheStorage`, `BakedFingerprint`, `BakedTemplate` — запекание биомов и правил поверхности.
- **`visual/` и `visual/client/`**: `BlockPalette`, `BlockShapeKind`, `BiomeColorMap`, `BlockColorResolver`, `BlockVisualResolver`, `BakedQuadTemplate`; клиентский запекатель моделей `ClientVisualBake` и `BakedModelQuadCache`.

### 2. Хранение LOD и память (`lod/`, `memory/`)
- **`lod/LodWorldPyramid`**: координатор октри/пирамиды LOD0..LOD7 (`LodColumnIngestor`, `LodPyramidPropagator`, `LodVoxelDownsampler`, `LodPyramidScratch`).
- **`lod/LodRegionStorage`**: координатор дискового кэша по регионам (`LodRegionFile`, `LodColumnCodec` с zstd-сжатием и `SvdagBrickPool`).
- **`lod/LodSection`**: упаковка вокселей и метаданных секции (`16×16×16`).
- **`lod/LodQuadTree`, `lod/GazeFocusTracker`**: выбор среза детализации и приоритет зоны взгляда / подзорной трубы.
- **`memory/`**: `OffHeapSlabArena`, `OffHeapTracker` — управление off-heap буферами.

### 3. Рендер и тени (`render/`, `shaders/`)
- **`render/vanilla/LodRenderer`**: главный оркестратор кадра. Собирает `FrameState` / `FrameContext`, запускает `FrustumHiZStage`, выбирает активный пайплайн через `PipelineSelector` (`LodRenderPipeline`), при активных шейдерах обновляет тени.
- **`render/vanilla/VanillaLodPipeline`**: рендер LOD без сторонних шейдеров (`shaders/vanilla/lod.{vert,frag}`, `lod_model.{vert,frag}`).
- **`render/common/`**: общие GPU-компоненты и математика: `LodGreedyMesher`, `LodMeshWorker`, `LodGpuArena`, `ExpandedQuadArena`, `LodShaderProgram`, `LodGpuProfiler`, `GlTextureUtils`, `GlStateSnapshot`, `LodViewMath`, `DepthRangeMath`, `ProjectionMath`, `FrustumHiZStage` (`shaders/common/{cull.comp,hiz_downsample.comp,fullscreen.vert}`).
- **`render/shadow/`**: независимый пайплайн солнечных теней — `ShadowPipeline`, `TerrainSunShadowClipmap`, `ShadowResources`, `RealChunkSunShadowOverlay` (`shaders/shadow/{terrain_sun_shadow.comp,real_sun_shadow.frag}`).

### 4. Совместимость с модами (`compat/`) и миксины
Общие контракты в `compat/common/`:
- `ModCompat` (`modId()`, `isAvailable()`, `reset()`) — единый контракт интеграций.
- `ReflectLookup` — поиск классов и вызов методов/полей через `MethodHandle` с единообразным логированием.
- `CompatFlags`, `ConditionalMixinPlugin`, `DirtyChunkRefreshQueue`.

Отдельные адаптеры:
- **Iris (`compat/iris/`)**: `IrisBridge` (API/пайплайн), `IrisTextureAccess` (буферы глубины и шейдеры), `IrisShadowBridge` (регистрация uniform/sampler для теней), `IrisTaaState` (TAAU render scale), `IrisCompat` (фасад `ModCompat`), `IrisLodRenderer` + `IrisDepthStage` (`LodRenderPipeline`), `IrisSodiumShadowPatcher` (патч GLSL Sodium/Iris), миксины в `compat/iris/mixin/` + `IrisMixinPlugin` (`seedgenlod.iris.mixins.json`, шейдеры в `shaders/iris/`).
- **Distant Horizons Compat (`compat/dh/`)**: встроенная эмуляция DH-пайплайна для шейдерпаков Iris при отсутствии настоящего мода DH — `DhMacros`, `DhDepthMaskPass`, `DhShaderBridge`, `DhShadowBridge`, `SeedgenDhCompatBridge` (фасад `ModCompat`), `DhCompatPipeline`, `SeedgenDhShaderProgram`, миксины в `compat/dh/mixin/` + `DhMixinPlugin` (`seedgenlod.dh.mixins.json`, шейдеры в `shaders/dh/`).
- **Create (`compat/create/`)**: `CreateTrackCompat` (`ModCompat`) — геометрия рельсов Create и кривых Bezier.
- **Railways (`compat/railways/`)**: `RailwayCompat` (`ModCompat`) + `compat/railways/mixin/ServerLevelBlockUpdateMixin` (`seedgenlod.railways.mixins.json`).
- **ReTerraForged (`compat/reterraforged/`)**: `ReTerraForgedCompat` (`ModCompat`) — эрозия склонов через `MethodHandle`.
- **StreamsReflowing (`compat/streamsreflowing/`)**: `StreamsReflowingRunner` (`ModCompat`) — горные реки и шаги декораций.
- **Прочие миксины**: `render/mixin/` (`seedgenlod.render.mixins.json`), `worldgen/mixin/` (`seedgenlod.worldgen.mixins.json`), `mixin/ClientLevelBlockUpdateMixin` (`seedgenlod.mixins.json`).

### 5. Клиент (`client/`) и конфигурация
- `client/SeedgenLodClient` — точка входа клиента и регистрация слушателей.
- `client/events/ClientLifecycleHandler` — события кадра, мира и чанков.
- `client/commands/SeedlodClientCommands` — клиентские команды `/seedlod`.
- `client/ui/DiagnosticOverlayRenderer` — диагностический оверлей F3 / HUD.
- `Config`, `ServerConfig` — конфигурация мода в корне `dev.seedgenlod` (используется клиентскими, серверными и общими подсистемами).

### 6. Тесты (`src/test/java/dev/seedgenlod/`)
JUnit 5 проверка разделена по доменам (107 тестов):
- `WorldgenVerificationTest` — PRNG, компилятор шума, биомы/кэш, структуры, деревья, пещеры, compat-флаги.
- `LodPyramidAndQueueTest` — упаковка ключей, октри, пропагация, eviction, дисковый кэш, off-heap, спиральная и demand-очереди, распространение света.
- `LodMesherVerificationTest` — `LodGreedyMesher` и шаблоны моделей.
- `RenderMathVerificationTest` — математика проекции/дистанции, Hi-Z, `LodQuadTree`, подзорная труба, математика Iris/DH.
- `GlslPatchVerificationTest` — инъекции и патчинг GLSL в `IrisSodiumShadowPatcher`.
- `ShaderResourcesVerificationTest` — контракты ресурсов шейдеров и конфигов миксинов.

---

## Быстрая навигация: где что редактировать
- **Тени на LOD / реальных чанках**: `render/shadow/*`, `shaders/shadow/*`, при инъекции в Iris — `compat/iris/IrisSodiumShadowPatcher` и `IrisShadowBridge`.
- **Рендер с шейдерпаками Iris (без DH)**: `compat/iris/{IrisLodRenderer,IrisDepthStage,IrisBridge,IrisTextureAccess,IrisTaaState}`, `shaders/iris/*`.
- **DH-совместимый режим под Iris**: `compat/dh/*`, `shaders/dh/*`.
- **Ванильный рендер без шейдеров**: `render/vanilla/*`, `shaders/vanilla/*`, общий cull/mesh — `render/common/*`, `shaders/common/*`.
- **Дыры/артефакты данных LOD или сохранения на диск**: `lod/*`.
- **Рельеф, деревья, пещеры, структуры, запекание модпаков**: `worldgen/*`, `bake/*`, `structure/*`, `visual/*`.
- **Оверлей, команды, тики клиента**: `client/*`.
