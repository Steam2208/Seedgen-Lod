# План реструктуризации (источник правды для всех агентов)

Цель: каждая подсистема живёт в своём пакете/файлах. Правка теней, лодов, одного мода или UI не должна требовать правок в других областях.
Это отдельный документ от `PLAN.md` (тот про фичи и алгоритмы). Правила работы: `GEMINI.md`.

## Как работать по этому плану
1. Бери **первый незавершённый шаг** по порядку. Не перескакивай: шаги зависят друг от друга.
2. Перед правкой прочитай файл, посмотри `git log --oneline -- <файл>` и `git blame` нужного участка.
3. Перенос файлов = `git mv` + смена `package`/`import`, **без изменения логики**, отдельным коммитом. Разрезание файлов — отдельными коммитами.
4. После шага: `./gradlew compileJava compileTestJava test --offline`, затем коммит `refactor(<область>): ...` и `git push`.
5. Отметь шаг здесь (`[x]`, хеш коммита) и коммить это вместе с шагом. Не начинай шаг, если он уже отмечен или над ним работает другой агент (пометь `[~]` и своё имя в начале работы).
6. Если шаг оказался шире, чем описан, не расширяй его молча: допиши подшаги сюда.

## Целевая структура пакетов (`dev.seedgenlod`)
```
core/        Mod, Config, ServerConfig, memory/
worldgen/    terrain, trees, structures, decoration, scheduling  (объединённые seedgen/ + worldgen/)
bake/        noise, features, cache
visual/      palette, colors, quad templates, model quad cache  (из lod/, bake/, client/bake/)
lod/         quadtree, section, storage, pyramid, gaze
render/
  common/    gpu arena, cull, hiz, mesher, profiler, shader program
  vanilla/   LOD без шейдерпака
  shadow/    clipmap + ShadowResources
compat/
  api/       ModCompat, FrameContext
  iris/      reflection, shader patcher, render, mixin
  dh/        bridge, shader program, mixin
  create/  railways/  reterraforged/
client/      events, commands, ui, config
```
Ресурсы шейдеров: `assets/seedgenlod/shaders/{common,vanilla,iris,dh,shadow}/`.

## Таблица состояния

Легенда: ✅ готово · 🟡 почти (нужна подпапка / мелкая чистка) · 🔴 переделать

| Область | Сейчас | Статус | Шаг |
|---|---|---|---|
| Память (off-heap) | `memory/` | ✅ | — |
| Структуры (геометрия) | `structure/` | ✅ | — |
| Seed-хранилище | `seedgen/SeedStorage` | ✅ | войдёт в шаг 4 |
| Точка входа | `SeedgenLodMod` | ✅ | — |
| Шейдеры (ресурсы) | `shaders/{common,vanilla,iris,dh,shadow}` | ✅ | шаг 1 |
| Compat: Distant Horizons | `compat/dh/` (`DhMacros`, `DhDepthMaskPass`, `DhShaderBridge`, `DhShadowBridge`, `SeedgenDhCompatBridge`, `DhCompatPipeline`, `SeedgenDhShaderProgram`, `dh/mixin`) | ✅ | — |
| Compat: Iris | `compat/iris/` (`IrisBridge`, `IrisTextureAccess`, `IrisShadowBridge`, `IrisTaaState`, `IrisCompat`, `IrisLodRenderer`, `IrisDepthStage`, `IrisSodiumShadowPatcher`, `iris/mixin`) | ✅ | — |
| Compat: Create / Railways / ReTerraForged | `compat/{create,railways,reterraforged}/` (`CreateTrackCompat`, `RailwayCompat`, `ServerLevelBlockUpdateMixin`, `ReTerraForgedCompat`, `ModCompat` + `ReflectLookup`) | ✅ | — |
| Compat: общие | `compat/common/` (`ModCompat`, `ReflectLookup`, `CompatFlags`, `ConditionalMixinPlugin`, `DirtyChunkRefreshQueue`) + `compat/streamsreflowing/` (`StreamsReflowingRunner`) | ✅ | — |
| Mixin-ы | по подсистемам, плагин на мод | ✅ (остался `mixin/ClientLevelBlockUpdateMixin`) | — |
| Построение мира | `worldgen/{terrain,trees,structures,decoration,scheduling,context}` + разрезанный `AutonomousWorldGenEngine` + `FastLodColumnGenerator`/`SeedTierDetector` | ✅ | шаг 10 выполнен |
| Bake | `bake/` (`NoiseGraphCompiler` разделён на `HeightStubChunk`, `SurfaceRuleCompiler`, `FallbackTerrainProviders`, `KarstCavesSampler`) | ✅ | шаг 10 выполнен |
| Визуал блоков | `visual/`, `visual/client/` | ✅ | — |
| LOD данные | `lod/` (`LodRegionStorage` + `LodColumnCodec`/`LodRegionFile`, `LodWorldPyramid` + `LodPyramidScratch`/`LodVoxelDownsampler`/`LodPyramidPropagator`/`LodColumnIngestor`) | ✅ | шаг 10 выполнен |
| Рендер без шейдеров | `render/vanilla/VanillaLodPipeline` + оркестратор `LodRenderer` | ✅ (cull/Hi-Z вынесены в `render/common`) | — |
| Рендер с шейдерами (Iris) | `compat/iris/IrisLodRenderer` + `IrisDepthStage` (`LodRenderPipeline`) | ✅ | — |
| Общие GPU-части | `render/common/` | ✅ | — |
| Тени | `render/shadow/` (`ShadowPipeline`, `ShadowResources`, `TerrainSunShadowClipmap`, `RealChunkSunShadowOverlay`) | ✅ (без обратных зависимостей на `compat/iris`) | — |
| UI / команды / события | `client/SeedgenLodClient` + `client/events/` (`ClientLifecycleHandler`) + `client/commands/` (`SeedlodClientCommands`) + `client/ui/` (`DiagnosticOverlayRenderer`); `Config`/`ServerConfig` оставлены в корне `dev.seedgenlod` | ✅ | шаг 11 выполнен |
| Тесты | 6 классов (`WorldgenVerificationTest`, `LodPyramidAndQueueTest`, `LodMesherVerificationTest`, `RenderMathVerificationTest`, `GlslPatchVerificationTest`, `ShaderResourcesVerificationTest`) | ✅ | — |
| Документация | `ARCHITECTURE_REFERENCE.md` (+ `docs/RENDER_DEPENDENCY_MAP.md`) | ✅ | — |

## Шаги

### Фаза A. Переносы без изменения логики (шаги 1–8 проверены в игре владельцем 2026-12-12: поведение не изменилось, jar с коммита `e598e5a`)
- [x] **1. Шейдеры по подпапкам** — `f96fad3`
- [x] **2. DH в `compat/dh/`** — `b9d2780`
- [x] **3. Iris в `compat/iris/`** (выполнено; конфиги миксинов разделены на `seedgenlod.{iris,dh}.mixins.json`; эти же файлы использовать для шага 7): `IrisCompat`, `IrisSodiumShadowPatcher`, `IrisLodRenderer`, 9 `Iris*Mixin` (→ `compat/iris/mixin`). Обновить `seedgenlod.mixins.json` (`package` и список) или `SeedgenMixinPlugin`. DH-миксины (`IrisDHCompat*`) → `compat/dh/mixin`.
- [x] **4. Слить `seedgen/` и `worldgen/`** в `worldgen/`: `terrain`, `trees`, `structures`, `decoration`, `scheduling` (`SeedgenManager`, `SeedStorage`, `SpiralChunkQueue`), `context` (`RegionWorldGenLevel`, `VoxelRegionContext`, `ZeroLockPrng`); `AutonomousWorldGenEngine` пока в корне `worldgen/` (разрежется на шаге 10).
- [x] **5. Остальные compat по подпапкам** — `compat/{create,railways,reterraforged,streamsreflowing,common}`. `ServerLevelBlockUpdateMixin` → `compat/railways/mixin` (+ `seedgenlod.railways.mixins.json`). Остаток (отдельным шагом 5b): `ClientLevelBlockUpdateMixin` смешанный (vanilla-очередь + railway), `FogRendererMixin`, `GameRendererDepthMixin`, `JigsawPlacementPlacerMixin` ещё в `mixin/`; разнести по `render/mixin`, `worldgen/mixin`. `CompatFlags` и `DirtyChunkRefreshQueue` в `compat/common` до шага 13 (там флаги разъедутся по модам).
- [x] **6. Рендер на `render/common`, `render/vanilla`, `render/shadow`** — выполнено. Из `LodRenderer` вынесен `ProjectionMath.extendProjectionDepth` в `render/common` (DH-мост больше не зависит от `LodRenderer`). `IrisLodRenderer` и DH-мост тоже больше не импортируют `LodRenderer`. Остаётся `IrisShadowRendererMixin → LodRenderer.getActiveInstance` (уйдёт в шаге 9 с интерфейсами пайплайнов); также `compat.iris` ещё использует `TerrainSunShadowClipmap`.
- [x] **7. Миксин-конфиги и плагины по подсистемам** (включая 5b) — конфиги `seedgenlod.{iris,dh,railways,render,worldgen}.mixins.json` + общий `seedgenlod.mixins.json` (остался только `ClientLevelBlockUpdateMixin`, см. `NOTES_FOR_OWNER.md`). Общий `SeedgenMixinPlugin` удалён: `compat/common/ConditionalMixinPlugin` (база) + `IrisMixinPlugin` (iris) + `DhMixinPlugin` (dh). `IrisStandardMacrosMixin` и `IrisShadowRendererMixin` перенесены в `compat/dh/mixin` (они работают только когда настоящего DH нет и используют DH-мост). Новый мод-миксин: свой пакет `compat/<mod>/mixin`, свой `*.mixins.json`, строка в `neoforge.mods.toml`.
- [x] **8. Пакет `visual/`** — `visual/` (`BlockVisualResolver`, `BlockColorResolver`, `BakedQuadTemplate`, `BlockPalette`, `BiomeColorMap`, `BlockShapeKind`) и `visual/client` (клиентские `BakedModelQuadCache`, `ClientVisualBake`). В `bake/` остались `BakedCacheStorage`, `BakedFingerprint`, `BakedTemplate`, `FeatureSandboxBaker`, `NoiseGraphCompiler`, `WorldBakeManager`.

### Фаза B. Разрезание крупных файлов и контракты
- [x] **9. Рендер-пайплайны** — выполнен целиком: 9a карта `docs/RENDER_DEPENDENCY_MAP.md`; 9b `LodViewMath`/`DepthRangeMath` (`7bfc968`) + `FrameState` (`7ec5be8`); 9c `ShadowResources`/`GlStateSnapshot` (`311c5dd`) + `ShadowPipeline`/`RealChunkSunShadowOverlay` (`ff9490a`); 9d-1 `ExpandedQuadArena` + `DhCompatPipeline` (`89fea5b`); 9d-2 `FrameContext` + `LodRenderPipeline` + `PipelineSelector` + `VanillaLodPipeline` (`b35ea18`); 9e `FrustumHiZStage` (`render/common`) + `IrisDepthStage` (`compat/iris`).
- [x] **10. Разрезать god-классы данных и генерации**: `LodWorldPyramid`, `AutonomousWorldGenEngine`, `SeedTerrainGenerator`, `LodRegionStorage`, `NoiseGraphCompiler`:
  - [x] `10a` (`LodRegionStorage` → `LodColumnCodec` + `LodRegionFile` + координатор `LodRegionStorage`) — `cf4bd94`
  - [x] `10b` (`LodWorldPyramid` → `LodPyramidScratch` + `LodVoxelDownsampler` + `LodPyramidPropagator` + `LodColumnIngestor` + `LodWorldPyramid`) — `c17f5f8`
  - [x] `10c` (`SeedTerrainGenerator` → `SeedTierDetector` + `FastLodColumnGenerator` + `SeedTerrainGenerator`) — `3fee493`
  - [x] `10d` (`NoiseGraphCompiler` → `HeightStubChunk` + `SurfaceRuleCompiler` + `FallbackTerrainProviders` + `KarstCavesSampler` + `NoiseGraphCompiler`) — `7b6a842`
  - [x] `10e` (`AutonomousWorldGenEngine` → `CoarseCanopyModel` + `MacroSurfaceClassifier` + `CoarseCaveCarver` + `CoarseLodColumnGenerator` + `DetailLodChunkGenerator` + координатор `AutonomousWorldGenEngine`)
- [x] **11. Клиент**: `SeedgenLodClient` разрезан на `client/events/ClientLifecycleHandler`, `client/commands/SeedlodClientCommands`, `client/ui/DiagnosticOverlayRenderer`; `Config`/`ServerConfig` оставлены в корне `dev.seedgenlod` во избежание лишнего импорт-шума по всем модулям.
- [x] **12. Тесты**: разбить `SeedVerificationTest` по областям (worldgen, lod, render-math, glsl-patch, shaders-resources).
- [x] **13. Compat-слой**: интерфейс `ModCompat`, общий reflection-слой (`MethodHandle`, единое логирование), разрезать `IrisCompat` (reflection / texture access / shadow bridge / TAA) и DH-мост (макросы / шейдеры / тени).
- [x] **14. Документация**: заменить `ARCHITECTURE_REFERENCE.md` схемой текущих пайплайнов; обновить таблицу выше.

## Ловушки при переносах
- `SeedVerificationTest` читает исходники по путям вида `src/main/java/dev/seedgenlod/.../X.java` (поиск: `Files.readString(Path.of(`). После переноса файла обновляй эти пути, иначе упадут тесты.
- Ресурсы/конфиги (`*.mixins.json`, `neoforge.mods.toml`) ссылаются на пакеты текстом: проверяй их `grep` по старому имени пакета.
- Перед коммитом всегда: `./gradlew compileJava compileTestJava test --offline`.

## Выяснено про compat-классы (не удалять без проверки)
- `StreamsReflowingRunner` — **используется**: создаётся в `SeedgenManager`, участвует в оценке уровня воды рек в `AutonomousWorldGenEngine`. Не мусор.
- `DirtyChunkRefreshQueue` — **используется** клиентом (`SeedgenLodClient`: drain каждый тик, два экземпляра INSTANCE=railways и VANILLA_INSTANCE=любые блок-апдейты), `RailwayCompat` и `ClientLevelBlockUpdateMixin`. Это очередь перезагрузки изменённых чанков, а не регенерация дыр в лодах. Кандидат на удаление только после проверки, что VANILLA_INSTANCE больше не нужна при octree.
- `CompatFlags` — флаги railwaysuntold / infiniterailways / streamsreflowing; используются в `SeedgenLodMod`, `SeedgenLodClient`, миксинах, `RailwayCompat`.

## Файл для владельца
`NOTES_FOR_OWNER.md` — заметки для человека (что проверить в игре, что возможно мусор, что решить). Агенты дописывают туда находки, ничего не удаляя.

## Правила, чтобы не путаться
- Новая логика кладётся **сразу** в целевой пакет из схемы выше, даже если соседние файлы ещё не перенесены.
- Не создавай зависимости: `compat/<mod>` → `render/common` разрешено; `render/common` → `compat/*` запрещено; `lod` и `worldgen` не знают про `render` и `compat`.
- Не клади в один файл код двух мод-совместимостей или двух стадий рендера.
- Открытые вопросы: `LICENSE` локально отличается от GitHub (решает владелец репозитория).

