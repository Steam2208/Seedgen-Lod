# Архитектура SeedgenLOD (актуальная карта подсистем)

Мод разделён на модульные подсистемы под пакетом `dev.seedgenlod` (143 Java-класса, 20 GLSL-шейдеров, 6 mixin-конфигов, 196 JUnit 5 тестов). Целевой принцип — изолировать изменения в одной области (ванильный рендер, тени, Iris, DH-эмуляция, генерация мира, LOD-хранилище, клиентский UI) от соседних подсистем.

## Схема зависимостей

```mermaid
flowchart LR
    Client["client/ (events, commands, ui)"] --> Render["render/vanilla + render/common"]
    Client --> Worldgen["worldgen/ + lod/ + visual/client/"]
    Render --> Pipeline["LodRenderPipeline / PipelineSelector (render/common/)"]
    Pipeline --> VanillaPipe["VanillaLodPipeline (render/vanilla/)"]
    Pipeline --> IrisPipe["IrisLodRenderer (compat/iris/)"]
    Pipeline --> DhPipe["DhCompatPipeline + DhCrossFoliagePass (compat/dh/)"]
    Render --> Shadow["ShadowPipeline (render/shadow/)"]
    Render --> Common["render/common/ (FrustumHiZ, Mesher, Arena, Math)"]
    DhPipe <--> IrisPipe
    Compat["compat/{iris,dh,sodium,origeon,streamsreflowing,create,railways,reterraforged}"] --> CompatCommon["compat/common/ (ModCompat, ReflectLookup, CompatFlags)"]
    Worldgen --> Bake["bake/ + structure/ + visual/"]
    Worldgen <--> Lod["lod/ + memory/"]
    Worldgen --> WorldCompat["compat/{origeon,streamsreflowing,reterraforged,railways}"]
    Lod --> CreateCompat["compat/create/"]
    Common --> Lod
```

### Инварианты и фактические границы
- **Соблюдаемые инварианты:**
  - `render/common/` не импортирует классы из `compat/*` и `render/vanilla/`.
  - `render/shadow/` не импортирует классы из `compat/iris/` и `compat/dh/`.
  - `lod/`, `worldgen/`, `bake/`, `structure/`, `visual/`, `memory/` не импортируют классы рендера (`render/*`) и шейдерных мостов (`compat/iris`, `compat/dh`).
  - Опциональные моды не требуют compile-time зависимостей (всё через `CompatFlags` / `ReflectLookup` (`MethodHandle`) / `ConditionalMixinPlugin`, кроме `java.lang.reflect` в `CreateTrackCompat` и `@Pseudo` миксина `SodiumLightDataAccessMixin`).
- **Фактические связки, о которых важно помнить:**
  - `compat/dh/` и `compat/iris/` имеют взаимную зависимость (`DhCompatPipeline`/`DhCrossFoliagePass`/`DhShaderBridge`/`DhShadowBridge` → `IrisCompat`; `IrisLodRenderer` → `SeedgenDhCompatBridge`).
  - `render/vanilla/LodRenderer` напрямую оркестрирует `IrisLodRenderer`, `IrisSodiumShadowPatcher`, `IrisCompat`, `DhCompatPipeline`, `SeedgenDhCompatBridge` и `SodiumCompat` (FQN); `render/mixin/GameRendererDepthMixin` обращается к `IrisLodRenderer`.
  - `lod/` и `worldgen/` связаны двусторонне (`LodWorldPyramid` / `LodColumnIngestor` вызывают `AutonomousWorldGenEngine`, `SeedTerrainGenerator`, `NoiseGraphCompiler`, `WorldBakeManager`, `RegionWorldGenLevel`, `CreateTrackCompat`).
  - `mixin/SodiumLightDataAccessMixin` напрямую обращается к `lod/FloatingIslandSkyLight`, а `mixin/ClientLevelBlockUpdateMixin` — к `compat/common/{CompatFlags,DirtyChunkRefreshQueue}`.
  - `visual/BlockVisualResolver` и `worldgen/scheduling/{SeedgenManager,SeedStorage}` лежат в общих пакетах, но напрямую импортируют клиентские классы Minecraft (`Minecraft`, `ClientLevel`, `BakedModel`).

---

## Подсистемы и пайплайны

### 1. Построение мира, запекание и визуал (`worldgen/`, `bake/`, `structure/`, `visual/`)
- **`worldgen/scheduling/`**:
  - `SeedgenManager` — жизненный цикл сессии, пул воркеров, двухфазный LOD0 (`Pass 1` поверхность/фичи → `detailUpgradeQueue` пещеры/детали), вычитка `DetailRequestQueue` из `LodQuadTree`, `.sreg` disk-preload и healing пропусков.
  - `SpiralChunkQueue` — очереди приоритетов (demand из квадродерева, disk-preload, view-cone `pending` / `backPending`, `coarsePending`), спиральный обход колец `LOD0..LOD7`.
  - `SeedStorage` — хранение сидов по мирам/серверам и определение директорий кэша.
- **`worldgen/` (автономный движок)**:
  - `AutonomousWorldGenEngine` — координатор автономной генерации Overworld (`DetailPassMode`: `SURFACE_ONLY`, `SURFACE_FEATURES`, `FULL_WITH_CAVES`), держатель ссылок на `OrigeonCompat` и `StreamsReflowingRunner`.
  - `DetailLodChunkGenerator` — генерация `LOD0` (рельеф, `SurfaceRules`, реки, структуры, деревья, пещеры, освещение).
  - `Lod1ExactFeatureOverlay` — seed-exact генерация деревьев, рек, растительности, структур, замерзания холодной воды и твёрдых снежных блоков на `2×2` чанках для `LOD1` с даунсэмплингом через `LodVoxelDownsampler`.
  - `CoarseLodColumnGenerator` — генерация колонок `LOD1..LOD7` (макро-поверхность, Origeon-слои/аквиферы, StreamsReflowing-реки/озёра, кроны, грубые пещеры); на `LOD2+` пишет через `ColumnSpanBuffer` и `SpanSectionWriter`.
  - `MacroSurfaceClassifier`, `CoarseCanopyModel`, `CoarseCaveCarver` — макро-классификация почв, процедуральные кроны и разреженная оболочка пещер.
- **`worldgen/terrain/`**: `SeedTerrainGenerator`, `SeedTierDetector` (автовыбор стратегии `NOISE_ROUTER` / `BASE_COLUMN` / `PROTO_SURFACE`), `LodTerrainProvider`, `FastLodColumnGenerator` (включая legacy-пути).
- **`worldgen/{trees,structures,decoration,context}`**: `ExactSeedTreePlacer`, `ExactSeedStructurePlacer` (точный и макро-режимы для `LOD0..LOD3`), `DecorationFeatureSequence` (с blacklist упавших `PlacedFeature`), `RegionWorldGenLevel`, `VoxelRegionContext`, `ZeroLockPrng`.
- **`structure/`**: `BoxOctree`, `TemplatePoolDeduplicator` — ускорение Jigsaw-структур (используется также в `worldgen/mixin/JigsawPlacementPlacerMixin`).
- **`bake/`**:
  - `CompiledDensityField` — pure DAG-компилятор `DensityFunction` (канонический шеринг, Y-независимые `PerColumnNode`, 2-слотовые MRU `RememberedNode`, zero-alloc интервальные оценки границ); используется в `NoiseGraphCompiler` с fallback на прямой `DensityFunction.compute`.
  - `NoiseGraphCompiler` (координатор `DensityFunction` / `NoiseRouter`) + `SurfaceRuleCompiler`, `HeightStubChunk`, `FallbackTerrainProviders` (`BaseColumnTerrainProvider` / `ProtoSurfaceTerrainProvider`), `KarstCavesSampler` (интеграция Terra-Alpina, включая zero-alloc RLE-извлечение спанов).
  - `WorldBakeManager`, `FeatureSandboxBaker`, `BakedCacheStorage`, `BakedFingerprint`, `BakedTemplate` — запекание биомов, палитры и шаблонов деревьев с SHA-256 кэшированием.
- **`visual/` и `visual/client/`**: `BlockPalette`, `BlockShapeKind`, `BiomeColorMap`, `BlockVisualResolver`, `BakedQuadTemplate`; клиентский запекатель `ClientVisualBake` и `BakedModelQuadCache`.

### 2. Хранение LOD, освещение, квадродерево и память (`lod/`, `memory/`)
- **`lod/LodWorldPyramid`**: главный координатор пирамиды `LOD0..LOD7` (секционная карта, `colSyBounds`, эвикция, raycast, маски пещер/соседей, координация с диском) совместно с `LodColumnIngestor`, `LodPyramidPropagator`, `LodVoxelDownsampler`, `LodPyramidScratch`.
- **`lod/LodSection`**: `16×16×16` секция вокселей на off-heap SVDAG-корнях (`64` ссылки на `4×4×4` кирпичи), dense-staging, `SOLID_INTERIOR_SENTINEL` для схлопывания сплошного камня без выделения листьев, `meshRevision` для отсечения устаревших мешей, свет и кривые квады моделей.
- **`lod/ColumnSpanBuffer` и `lod/SpanSectionWriter`**: переиспользуемый zero-alloc `16×16` буфер вертикальных спанов (RLE-слияние, кламп к границам мира) и писатель в `LodSection` с 6-сторонним face culling и 64-слотовым LRU-кэшем секций.
- **`lod/SvdagBrickPool`**: in-memory контент-адресуемый off-heap пул `4×4×4` кирпичей (дедупликация, ref-counting, lock-striping) поверх `OffHeapSlabArena`, принадлежащий `LodWorldPyramid` / `LodSection`.
- **`lod/LodRegionStorage`**: дисковый кэш по `32×32`-чанковым `.sreg`-регионам (`LodRegionFile` + `LodColumnCodec` со сжатием Zstd, CRC32 и компактизацией).
- **`lod/LodSkyLightSolver`, `lod/LodBlockLightSolver` и `lod/FloatingIslandSkyLight`**: расчёт небесного (0..15) и блочного (3D BFS по `3×3×3` секциям) освещения; `FloatingIslandSkyLight` отслеживает открытые воздушные зазоры под парящими островами, снимает запечённый `TAG_CAVE_OPAQUE` и поднимает skyLight как в LOD-пирамиде (`LodColumnIngestor`), так и в Sodium (`mixin/SodiumLightDataAccessMixin`).
- **`lod/LodQuadTree`, `lod/DetailRequestQueue`, `lod/LodMemoryBudget`, `lod/CoarseBands`, `lod/LodDetailPreset`, `lod/GazeFocusTracker`, `lod/VanillaChunkCoverage`**:
  - `LodQuadTree` — атомарный top-down разрез `LOD7 → LOD0` по 3D SSE с гистерезисом, учётом `LodMemoryBudget.Snapshot` и постановкой задач в `DetailRequestQueue`.
  - `DetailRequestQueue` — потокобезопасная ограниченная дедуплицированная очередь упакованных ключей на уточнение деталей (вычитывается в `SeedgenManager`).
  - `LodMemoryBudget` — динамический расчёт лимитов секций и активных листьев (`Snapshot`) по фактической VRAM и EMA-замерам из `LodRenderer`.
  - `CoarseBands` — чистая математика дальних фиксированных колец LOD, вертикальных слоёв и отсечек теней/тумана (отдельный модуль с тестами; в `src/main` пока не подключён).
  - `LodDetailPreset` — пресеты детализации (`VERY_LOW..EXTREME`) для порогов SSE и радиусов удержания.
  - `GazeFocusTracker` — отслеживание точки фокуса и `ViewCone` при зуме / подзорной трубе.
  - `VanillaChunkCoverage` — `64×64` битовая маска загруженных ванильных чанков (`NONE`/`PARTIAL`/`FULL`) и вертикальный `verticalCutoffBlocks`, используемая в квадродереве, Hi-Z и шейдерах.
- **`memory/`**: `OffHeapSlabArena` (нативный buddy/slab-аллокатор 4 МБ через LWJGL `MemoryUtil`) и `OffHeapTracker` (телеметрия).

### 3. Рендер, тени и шейдеры (`render/`, `shaders/`)
- **`render/vanilla/`**:
  - `LodRenderer` — главный оркестратор кадра: собирает `FrameState` / `FrameContext`, обновляет `VanillaChunkCoverage`, `LodMemoryBudget` (по VRAM и EMA) и `ShadowPipeline`, запускает `FrustumHiZStage`, выбирает активный `LodRenderPipeline` через `PipelineSelector`.
  - `VanillaLodPipeline` — рендер LOD без шейдерпаков (включая `lod_depth_merge.frag` для репроекции глубины LOD в ванильный depth-буфер ради облаков).
- **`render/common/`**:
  - Пайплайн и кадр: `LodRenderPipeline`, `PipelineSelector`, `FrameState`, `FrameContext`, `FrustumHiZStage`, `FlightCutoffTracker`.
  - Мешинг и GPU-арены: `LodGreedyMesher`, `LodMeshWorker`, `LodGpuArena`, `ExpandedQuadArena`.
  - GL-утилиты и математика: `LodShaderProgram`, `LodGpuProfiler`, `GlTextureUtils`, `GlStateSnapshot`, `LodViewMath`, `DepthRangeMath`, `ProjectionMath`.
- **`render/shadow/`**: независимый пайплайн горных солнечных теней — `ShadowPipeline`, `TerrainSunShadowClipmap` (асинхронный 2-каскадный клипмап), `ShadowResources`, `RealChunkSunShadowOverlay`.
- **Шейдеры (`src/main/resources/assets/seedgenlod/shaders/`, 20 файлов)**:
  - `common/` (3): `cull.comp`, `hiz_downsample.comp`, `fullscreen.vert`.
  - `vanilla/` (5): `lod.vert`, `lod.frag`, `lod_model.vert`, `lod_model.frag`, `lod_depth_merge.frag`.
  - `shadow/` (2): `terrain_sun_shadow.comp`, `real_sun_shadow.frag`.
  - `iris/` (4): `expand_iris_terrain.comp`, `expand_iris_model.comp`, `iris_depth_mask.frag`, `iris_depth_transfer.frag`.
  - `dh/` (6): `expand_dh_terrain.comp`, `expand_dh_model.comp`, `expand_dh_cross.comp`, `expand_dh_cutout_model.comp`, `dh_depth_mask.frag`, `dh_cross_depth_merge.frag`.

### 4. Совместимость с модами (`compat/`) и миксины
Общие контракты в `compat/common/`:
- `ModCompat` (`modId()`, `isAvailable()`, `reset()`) — единый интерфейс адаптеров.
- `ReflectLookup` — поиск классов/методов/полей через `MethodHandle`.
- `CompatFlags`, `ConditionalMixinPlugin`, `DirtyChunkRefreshQueue`.

Адаптеры модов:
- **Iris (`compat/iris/`)**: `IrisCompat` (`ModCompat`), `IrisBridge`, `IrisTextureAccess`, `IrisShadowBridge`, `IrisTaaState`, `IrisLodRenderer` + `IrisDepthStage` (`LodRenderPipeline`), `IrisSodiumShadowPatcher` (патчинг GLSL для Sodium, ванильного террейна, воды, облаков в пещерах и композитных проходов). Миксины в `compat/iris/mixin/` + `IrisMixinPlugin` (`seedgenlod.iris.mixins.json`: `IrisCameraUniformsMixin`, `IrisCommonUniformsMixin`, `IrisCompositeRendererMixin`, `IrisSamplersMixin`, `IrisSamplersPipelineMixin`, `IrisShaderCreatorMixin`, `IrisSodiumProgramsMixin`).
- **Distant Horizons Compat (`compat/dh/`)**: встроенная эмуляция DH-пайплайна для шейдерпаков Iris при отсутствии настоящего DH — `SeedgenDhCompatBridge` (`ModCompat`), `DhCompatPipeline`, `DhCrossFoliagePass` (LOD0 крестовидная листва и cutout-модели через `TERRAIN_CUTOUT`/`SHADOW_TERRAIN_CUTOUT` + merge глубины), `DhDepthMaskPass`, `DhMacros`, `DhShaderBridge`, `DhShadowBridge`, `SeedgenDhShaderProgram` (включая `DepthPrepassProgram`), `SeedgenDhShadowSourceAdapter` (синтетические shadow-шейдеры). Миксины в `compat/dh/mixin/` + `DhMixinPlugin` (`seedgenlod.dh.mixins.json`: `IrisDHCompatMixin`, `IrisDHCompatInternalMixin`, `IrisShadowRendererMixin`, `IrisStandardMacrosMixin`).
- **Sodium (`compat/sodium/`)**: `SodiumCompat` (`ModCompat`) — интеграция через `ReflectLookup`.
- **Origeon (`compat/origeon/`)**: `OrigeonCompat` (`ModCompat`) — типизированный `MethodHandle`-мост (без боксинга/пер-воксельной рефлексии) к `WorldModel` для вулканических поверхностей, высокогорных озёр воды/лавы, террас, эпох и 3D-аквиферов на `LOD0..LOD7`.
- **StreamsReflowing (`compat/streamsreflowing/`)**: `StreamsReflowingRunner` (`ModCompat`) — шаги декораций и `MethodHandle`-мост к `RiverEngine` (`sampleRiverColumn`, `planLean`, `lakeAt`, `platesReadyNear`, макро-уровень рек для `LOD0..LOD7`, с отложенной асинхронной сборкой river plates вне LOD-воркеров).
- **Create (`compat/create/`)**: `CreateTrackCompat` (`ModCompat`) — извлечение геометрии кривых рельсов Create (кривые Bezier и частичные модели).
- **Railways (`compat/railways/`)**: `RailwayCompat` (`ModCompat`) + `compat/railways/mixin/ServerLevelBlockUpdateMixin` (`seedgenlod.railways.mixins.json`).
- **ReTerraForged (`compat/reterraforged/`)**: `ReTerraForgedCompat` (`ModCompat`) — мост эрозии склонов через `MethodHandle`.
- **Прочие миксины**: `render/mixin/{FogRendererMixin,GameRendererDepthMixin}` (`seedgenlod.render.mixins.json`), `worldgen/mixin/JigsawPlacementPlacerMixin` (`seedgenlod.worldgen.mixins.json`), `mixin/{ClientLevelBlockUpdateMixin,SodiumLightDataAccessMixin}` (`seedgenlod.mixins.json`; `SodiumLightDataAccessMixin` — `@Pseudo` миксин для `LightDataAccess` Sodium под `FloatingIslandSkyLight`).

### 5. Клиент (`client/`), точки входа и конфигурация
- `SeedgenLodMod` — common-точка входа мода (регистрация `Config` / `ServerConfig`, серверные слушатели для `RailwayCompat`).
- `Config` — 20 клиентских настроек мода.
- `ServerConfig` — 3 серверные настройки (зарегистрированы и показаны в UI, но сетевая синхронизация/серверный LOD-пайплайн ещё не реализованы, поэтому в runtime они пока не читаются).
- `client/SeedgenLodClient` — точка входа клиента, регистрация `IConfigScreenFactory` и слушателей.
- `client/events/ClientLifecycleHandler` — события тика, кадра, смены мира/измерения, чанков и перезагрузки ресурсов.
- `client/commands/SeedlodClientCommands` — клиентские команды `/seedlod`.
- `client/ui/DiagnosticOverlayRenderer` — диагностический HUD и секция F3.
- `client/ui/SeedgenConfigScreen` — экран настроек мода (вкладки `Основные / Тени и качество / Отладка / Сервер`).
- `client/ui/SeedlodPerfLogger` — профилировщик CPU/GPU/GC и периодический лог производительности (`/seedlod perf`).

### 6. Тесты (`src/test/java/dev/seedgenlod/`)
JUnit 5 набор разделён по доменам (**196 тестов**):
- `LodPyramidAndQueueTest` (74) — упаковка ключей, пирамида/SVDAG/`SOLID_INTERIOR_SENTINEL`, пропагация, эвикция, `.sreg` дисковый кэш, off-heap, `ColumnSpanBuffer`/`SpanSectionWriter`, `FloatingIslandSkyLight`, спиральная/view-cone и demand-очереди, блочный/небесный свет.
- `WorldgenVerificationTest` (46) — PRNG, компилятор шума/`CompiledDensityField`, биомы/кэш, структуры, деревья, пещеры/`KarstCavesSampler`, декорации, compat-флаги, Create/Origeon/StreamsReflowing.
- `RenderMathVerificationTest` (39) — математика проекции/дистанции, Hi-Z, `LodQuadTree`, `LodMemoryBudget`/`DetailRequestQueue`/`CoarseBands`, пресеты, подзорная труба/`ViewCone`, `meshRevision`, математика Iris/DH, `LodMeshWorker`, `FlightCutoffTracker` и UI-слайдеры.
- `LodMesherVerificationTest` (13) — `LodGreedyMesher`, шаблоны моделей и маски.
- `ShaderResourcesVerificationTest` (15) — контракты 20 шейдеров (включая `lod_depth_merge.frag`), `skyAtten`/масок, конфигов миксинов, shadow-адаптера и профайлера.
- `GlslPatchVerificationTest` (9) — инъекции и патчинг GLSL в `IrisSodiumShadowPatcher`.

---

## Быстрая навигация: где что редактировать
- **Тени на LOD / реальных чанках**: `render/shadow/*`, `shaders/shadow/*`, при инъекции в Iris — `compat/iris/IrisSodiumShadowPatcher` и `IrisShadowBridge`.
- **Рендер с шейдерпаками Iris (без DH)**: `compat/iris/{IrisLodRenderer,IrisDepthStage,IrisBridge,IrisTextureAccess,IrisTaaState}`, `shaders/iris/*`.
- **DH-совместимый режим под Iris (включая крестовидную листву и тени)**: `compat/dh/*`, `shaders/dh/*`.
- **Ванильный рендер без шейдеров**: `render/vanilla/*`, `shaders/vanilla/*`, общий cull/mesh/Hi-Z — `render/common/*`, `shaders/common/*`.
- **Пирамида LOD, SVDAG, освещение, квадродерево, `.sreg`-кэш**: `lod/*`, `memory/*`.
- **Рельеф, деревья, пещеры, структуры, запекание модпаков**: `worldgen/*`, `bake/*`, `structure/*`, `visual/*`.
- **Моды мира (Origeon, StreamsReflowing, Create, Railways, ReTerraForged)**: `compat/{origeon,streamsreflowing,create,railways,reterraforged}/*`.
- **Оверлей, экран настроек, профилировщик, команды, тики клиента**: `client/*`, `Config.java`.
