# План работ: Автономный Seedgen + Clean-Room GPU LOD Renderer (NeoForge 1.21.1)

**Платформа:** Minecraft `1.21.1` · NeoForge `21.1.264` · Java `21` · Sodium `0.8.13+mc1.21.1`  
**Целевой деплой:** `..\mods` (`.\gradlew.bat deployToMods --no-daemon`)

**Архитектурные решения и лицензии:**
- Весь код LOD-рендера, off-heap хранения, компиляции рельефа и мешинга пишется **с нуля** (Clean-Room, без кода/ассетов ARR-модов).
- Математическая репликация PRNG/сида (Seedgen, **MIT**) и оптимизации сборки структур (`BoxOctree`, дедупликация `TemplatePool` из Structure Layout Optimizer от TelepathicGrunt, **MIT**).
- Генератор выносится в **автономный движок на примитивах** (без обращений к `Level`, `BlockPos`, `BlockState` в горячем конвейере).
- **Двусторонний мод (Client + Server):**
  - Сервер **только генерирует, кэширует и раздаёт** LOD-данные (никакого OpenGL/рендера на сервере);
  - Клиент **отрисовывает** LOD, при необходимости помогает генерировать отсутствующие секции по сиду и при разрешении сервера выгружает их на сервер для остальных игроков.
- **Интеграция модов мира (`StreamsReflowing`, `Railways Untold`, `ReTerraForged`, `Better Trees`):** включается в текущий этап для 1:1 совпадения рек, деревьев, структур и железных дорог.

---

## Базовый прототип v1 (уже реализовано и работает)
- [x] Каркас NeoForge 1.21.1 + Sodium `compileOnly` + `lz4-java` + автодеплой `deployToMods`.
- [x] Переопределение тумана ([FogRendererMixin.java](src/main/java/dev/seedgenlod/mixin/FogRendererMixin.java)) под горизонт LOD.
- [x] Compute Frustum/Distance Culling ([cull.comp](src/main/resources/assets/seedgenlod/shaders/cull.comp)) + GPU Indirect Multi-Draw (`LodGpuArena`, `LodGreedyMesher`, `lod.vert`/`lod.frag`).
- [x] Первичный порт сидгена, палитры, `BLOCK_ATLAS` UV, теги форм (`TAG_CROSS`/`TAG_THIN`/`TAG_SLAB`) и перезапись реальными чанками (`ChunkEvent.Load`).

---

## Этап 0. Тестовый контур и отладочный HUD-оверлей
> Цель: сначала зафиксировать измеримость (числа + визуал), чтобы каждый следующий этап проверялся без догадок.

- [x] **Разделение Common / Server / Client (NeoForge 1.21.1):**
  - Снято ограничение `Dist.CLIENT` в [SeedgenLodMod.java](src/main/java/dev/seedgenlod/SeedgenLodMod.java), добавлен [ServerConfig.java](src/main/java/dev/seedgenlod/ServerConfig.java), `neoforge.mods.toml` переведён на `side="BOTH"`, клиент изолирован в [SeedgenLodClient.java](src/main/java/dev/seedgenlod/client/SeedgenLodClient.java). (Проверено модульным тестом на отсутствие клиентских ссылок в common entrypoint; живой `runServer` проверим вместе с серверным сервисом на Этапе 8).
- [x] **JUnit 5 стенд верификации сида:** подключён `junit-jupiter` в [build.gradle](build.gradle), создан [SeedVerificationTest.java](src/test/java/dev/seedgenlod/SeedVerificationTest.java) (базовые тесты PRNG, упаковки ключей, `OffHeapTracker`, raycast; сверка `surfaceY`, биомов и пещер расширится на Этапах 1–2).
- [x] **Диагностический экранный HUD-оверлей:**
  - `FPS`, скорость и среднее время генерации 1 чанка (`ms/chunk`), счётчик попаданий в дисковый кэш (`SeedgenManager`).
  - Объём **off-heap** ([OffHeapTracker.java](src/main/java/dev/seedgenlod/memory/OffHeapTracker.java)), **VRAM** и JVM heap (`MB`).
  - Текущий уровень `N` (`LOD0..4`, `N=1..16`) и координаты сектора **под прицелом** (`LodWorldPyramid.raycastTarget`), плюс переключатели `debugHudOverlay` (`/seedlod hud on|off`) и `shareGenerationWithServer` (`/seedlod upload on|off`).

---

## Этап 1. Инициализация и запекание (Baking / Data Extraction)
> Выполняется один раз при загрузке мира/клиента и при смене ресурспаков (`ResourceManagerReloadListener`). После этого runtime-генератор не трогает тяжёлые объекты Minecraft.

- [x] **Палитра блоков ([BlockPalette.java](src/main/java/dev/seedgenlod/bake/BlockPalette.java) + [ClientVisualBake.java](src/main/java/dev/seedgenlod/client/bake/ClientVisualBake.java)):**
  - Все `BlockState` отмаплены в компактный `int` ID (`0 = воздух`, O(1) lookup), запечён средний RGBA цвет спрайтов для грубых LOD.
- [x] **Геометрия для первого кольца (`N = 1`):**
  - Классификация в [BlockShapeKind.java](src/main/java/dev/seedgenlod/bake/BlockShapeKind.java) (`FULL_CUBE`, `CROSS_MODEL`, `PARTIAL_BOX`), извлечение `BakedQuad` (UV из `BLOCK_ATLAS`, `tintIndex`) и `AABB` границ.
- [x] **Карта цветов биомов ([BiomeColorMap.java](src/main/java/dev/seedgenlod/bake/BiomeColorMap.java)):**
  - Цвета травы, листвы, воды и климат всех биомов выгружены в плоские примитивные массивы.
- [x] **Dynamic Noise Compiler ([NoiseGraphCompiler.java](src/main/java/dev/seedgenlod/bake/NoiseGraphCompiler.java)):**
  - Читает `NoiseGeneratorSettings`, `NoiseRouter` и `DensityFunction` из реестров мира (`Terralith`/`Tectonic`/датапаки), даёт zero-allocation `DensitySampler` с обрезкой пещер глубже `surfaceY - 16`.
- [x] **Feature Sandbox Baker ([FeatureSandboxBaker.java](src/main/java/dev/seedgenlod/bake/FeatureSandboxBaker.java) + [BakedTemplate.java](src/main/java/dev/seedgenlod/bake/BakedTemplate.java)):**
  - Запекает деревья из `VEGETAL_DECORATION` (`PlacedFeature`) каждого биома в мини-песочнице `32×64×32` и `.nbt`-структуры (`fromStructureNbt`) в смещения `(dx, dy, dz, internalBlockId)` без воздуха, сущностей и лута, с пометкой фолбэков.
- [x] **Персистентный кэш и автоинвалидация ([BakedCacheStorage.java](src/main/java/dev/seedgenlod/bake/BakedCacheStorage.java) + [BakedFingerprint.java](src/main/java/dev/seedgenlod/bake/BakedFingerprint.java)):**
  - Кэш на диск с `SHA-256` отпечатком списка модов (`ModList`), биомов/фич и ресурспаков (`ResourceManagerReloadListener`). (Интеграция `paletteHash` в заголовок регион-файлов мира — в Этапе 3).

---

## Этап 2. Автономный конвейер генерации мира (Runtime WorldGen Engine)
> Работает в фоновых пулах потоков без единого вызова `Level`, `BlockPos` и `BlockState`.

- [x] **2.1 N-Sized Worldgen ([AutonomousWorldGenEngine.java](src/main/java/dev/seedgenlod/worldgen/AutonomousWorldGenEngine.java) + [SpiralChunkQueue.java](src/main/java/dev/seedgenlod/seedgen/SpiralChunkQueue.java)):**
  - Дальние кольца (`N = 2, 4, 8, 16`) вычисляются напрямую по карте высот `sampleSurfaceY` + `BiomeColorMap` без 3D-пещер и мелких растений.
  - Реализовано уточнение в `N = 1` (`lod0`) при приближении и вдоль луча обзора / зума подзорной трубы (`updateCameraFocus`) с автоматическим обновлением родительских уровней (`ingestAutonomousColumn`).
- [x] **2.2 Поверхностная корка пещер (`Surface Shell`):**
  - 3D-плотность вычисляется только в корке `[surfaceY - 16 .. surfaceY]`; глубже возвращается сплошной камень/глубокий сланец за O(1). Проверено JUnit-тестом.
- [x] **2.3 Прямая математическая репликация PRNG (`Zero Locks` — [ZeroLockPrng.java](src/main/java/dev/seedgenlod/worldgen/ZeroLockPrng.java)) + модовый фолбэк:**
  - Автономный `3×3` перебор соседних стартовых позиций деревьев по детерминированному PRNG (с отсечением по AABB шаблона), вставка запечённых шаблонов напрямую над `surfaceY`, фолбэк с цветами из `BiomeColorMap` и дефолтными деревьями без единого лока.
- [x] **2.4 Быстрая сборка структур ([BoxOctree.java](src/main/java/dev/seedgenlod/structure/BoxOctree.java) + [TemplatePoolDeduplicator.java](src/main/java/dev/seedgenlod/structure/TemplatePoolDeduplicator.java), MIT):**
  - Реализованы пространственное дерево `BoxOctree` (AABB без `VoxelShape`), дедупликация `TemplatePool` и ранний отсев заблокированных стыков (проверено JUnit).

### Этап 2.5 (выполнен): Модовые структуры 1:1, StreamsReflowing и Railways Untold
- [x] **2.5.1 Подключение аналога Structure Layout Optimizer + структуры 1:1 в LOD:**
  - Внедрён `JigsawPlacementPlacerMixin` (`BoxOctree` + `TemplatePoolDeduplicator`) в ванильный `JigsawPlacement$Placer` (ускорение генерации структур игры и LOD без рассинхрона).
  - Добавлен `ExactSeedStructurePlacer` (`ChunkGeneratorStructureState` + `Structure.generate` + `StructureStart.placeInChunk` поверх общего `VoxelRegionContext`), размещающий `SURFACE_STRUCTURES` до деревьев, чтобы деревни и модовые постройки (`ctov`, `structurify`) совпадали 1:1.
- [x] **2.5.2 Опциональная интеграция `StreamsReflowing` (`streamsreflowing`):**
  - Добавлен опциональный runner (`StreamsReflowingRunner`, активен только при `CompatFlags.HAS_STREAMS_REFLOWING`), выполняющий `streamsreflowing` `PlacedFeature` (`LAKES`, `LOCAL_MODIFICATIONS`, `VEGETAL_DECORATION`, `TOP_LAYER_MODIFICATION`) в общем `VoxelRegionContext` до `ExactSeedTreePlacer` и автоматически отключающийся при отсутствии мода.
- [x] **2.5.3 Опциональная интеграция `Railways Untold` (`railwaysuntold` / `infiniterailways`):**
  - Добавлен опциональный перехватчик пост-генерационных правок чанков (`ClientLevelBlockUpdateMixin` + `DirtyChunkRefreshQueue`, активен только при `CompatFlags.hasAnyRailwayMod()`), дебаунсящий динамическую укладку путей/мостов/станций и автоматически отключающийся без жёстких зависимостей.

---

## Этап 3. Off-Heap хранение, SVDAG, Region DB и синхронизация (Storage & Sync)
> Минимум нагрузки на Garbage Collector + сжатая древовидная модель вокселей + надёжный дисковый кэш без тысяч мелких файлов.

- [x] **3.1 Off-heap менеджер памяти (`LWJGL MemoryUtil` Slab/Buddy Arena):**
  - Новый [OffHeapSlabArena.java](src/main/java/dev/seedgenlod/memory/OffHeapSlabArena.java): пул нативных 4 МБ slab-блоков (`MemoryUtil.nmemAllocChecked` / `nmemFree`) с buddy-аллокатором по степеням двойки (`64 B .. 64 KB`), O(1) coalescing и возвратом простаивающих overflow slab-ов без по-секционных системных аллокаций.
  - Расширен [OffHeapTracker.java](src/main/java/dev/seedgenlod/memory/OffHeapTracker.java) (`allocated`, `used`, `peak`, `slabCount`, `svdagUniqueBricks`, `svdagDedupHits`, `fragmentationRatio`) с выводом в HUD [SeedgenLodClient.java](src/main/java/dev/seedgenlod/client/SeedgenLodClient.java) и тестом на 0 утечек после `close()` в [SeedVerificationTest.java](src/test/java/dev/seedgenlod/SeedVerificationTest.java).
- [x] **3.2 SVDAG (Sparse Voxel Directed Acyclic Graph) и схлопывание недр:**
  - Новый [SvdagBrickPool.java](src/main/java/dev/seedgenlod/lod/SvdagBrickPool.java): контент-адресуемое хранилище `4×4×4` кирпичей (битовая упаковка `0/1/2/4/8` bpp, FNV/Murmur 64-бит хэш + byte-level сверка, lock-striped бакеты, ref-counting).
  - Переведён [LodSection.java](src/main/java/dev/seedgenlod/lod/LodSection.java) на off-heap SVDAG-корни (512 B `brickRef[64]`), inline-кодирование пустых и нетекстурированных однородных кирпичей и `collapseInterior()` (*Interior Rock Collapsing* внутри `(1..14)^3`); ускорен [LodGreedyMesher.java](src/main/java/dev/seedgenlod/render/LodGreedyMesher.java) через пакетную распаковку `extractToScratch` / `extractBoundarySlice`.
- [x] **3.3 Единый Region-контейнер / БД со сжатием Zstd (вместо тысяч `.slod`):**
  - Переписан [LodRegionStorage.java](src/main/java/dev/seedgenlod/lod/LodRegionStorage.java) на упакованные `32×32`-чанковые контейнеры `regions/r.<rx>.<rz>.sreg` (`FORMAT_VERSION = 36`, `LOD0..LOD7` в одном файле) со сжатием **Zstd** (`zstd-jni`) + детерминированным словарём, `CRC32`, палеттной сериализацией, append-only + TOC-commit, автоматической компактизацией при фрагментации `> 25%` (`> 256 KB`) и инвалидацией по `expectedContentStamp`.
- [x] **3.4 Бесшовная перезапись реальными чанками и инкрементальный dirty-проброс:**
  - В [LodWorldPyramid.java](src/main/java/dev/seedgenlod/lod/LodWorldPyramid.java): владение `SvdagBrickPool`, освобождение нативной памяти при эвикте/очистке, метаданные `ORIGIN_AUTHORED` и `revision`, восстановление `authoredChunks` при чтении из `.sreg`, запрет эвикта грязных `AUTHORED` секций до сброса на диск.
  - В [DirtyChunkRefreshQueue.java](src/main/java/dev/seedgenlod/compat/DirtyChunkRefreshQueue.java), [ClientLevelBlockUpdateMixin.java](src/main/java/dev/seedgenlod/mixin/ClientLevelBlockUpdateMixin.java) и [SeedgenLodClient.java](src/main/java/dev/seedgenlod/client/SeedgenLodClient.java): добавлена очередь `VANILLA_INSTANCE` для автоматического переинжеста загруженных чанков при любых ванильных изменениях блоков.

---

## Этап 4. Рендер, сглаживание стыков и 3D Mipmapping материалов (Render Pipeline)
> Доведение визуального стыка «ваниль ↔ LOD0..LOD7» и отказ от «пластиковых» дальних прямоугольников.

- [x] **4.1 Клиппинг границы ванили и проекция:** отсечение LOD-секций внутри `vanillaCutoffBlocks` и расширенная проекция глубины (`extendProjectionDepth`) с учётом FOV/подзорной трубы в [LodRenderer.java](src/main/java/dev/seedgenlod/render/LodRenderer.java) и [cull.comp](src/main/resources/assets/seedgenlod/shaders/cull.comp).
- [x] **4.2 Разделение проходов ближних LOD и интеграция с Iris:**
  - Раздельные буферы и draw-проходы в [LodGreedyMesher.java](src/main/java/dev/seedgenlod/render/LodGreedyMesher.java) и [LodRenderer.java](src/main/java/dev/seedgenlod/render/LodRenderer.java) для `FULL_CUBE`/`PARTIAL_BOX` (с `GL_CULL_FACE` и запечёнными `BakedQuad` UV) и `CROSS_MODEL` (отключённый `GL_CULL_FACE`, `alpha-test discard`, биомный `tintIndex`), плюс G-buffer экспансия для шейдерпаков в [IrisLodRenderer.java](src/main/java/dev/seedgenlod/render/IrisLodRenderer.java).
- [x] **4.3 Плавный переход на границе ванили (`Stochastic / Bayer Dither Crossfade`):**
  - В [lod.frag](src/main/resources/assets/seedgenlod/shaders/lod.frag), [lod_model.frag](src/main/resources/assets/seedgenlod/shaders/lod_model.frag), [LodRenderer.java](src/main/java/dev/seedgenlod/render/LodRenderer.java) и [Config.java](src/main/java/dev/seedgenlod/Config.java) (`VANILLA_BORDER_DITHER_BLOCKS = 16`): добавлен экранный 4×4 Ordered Bayer Dither на внутренней переходной полосе вокруг `vanillaCutoffBlocks` и anti-banding дитеринг дальнего тумана.
- [x] **4.4 Реальный 3D/Атласный Mipmapping материалов и PBR-свойств (`LOD1..LOD7`):**
  - В [LodWorldPyramid.java](src/main/java/dev/seedgenlod/lod/LodWorldPyramid.java): downsampling `downsampleBox` переведён на физическое линейное смешение света (`sRGB -> linear -> average -> sRGB` через LUT `SRGB_TO_LINEAR`), а `downsampleUvBox` — на мажоритарное голосование доминантной текстуры.
  - В [lod.frag](src/main/resources/assets/seedgenlod/shaders/lod.frag) и [expand_iris_terrain.comp](src/main/resources/assets/seedgenlod/shaders/expand_iris_terrain.comp): выбор mip-уровня атласа (`targetMip` в безопасном внутреннем окне спрайта без bleeding) + процедурный world-space micro-grain на крупных квадах `LOD2..LOD7` и subquad grain/clamp для Iris-шейдерпаков.
- [x] **4.5 Устранение микро-щелей на границах уровней (Crack Sealing & Depth Precision):**
  - В [lod.vert](src/main/resources/assets/seedgenlod/shaders/lod.vert) и [expand_iris_terrain.comp](src/main/resources/assets/seedgenlod/shaders/expand_iris_terrain.comp): добавлен дистанционно-адаптивный tangent `seamPad` на грубых `LOD1..LOD7` квадах от T-junction трещин.
  - В [LodRenderer.java](src/main/java/dev/seedgenlod/render/LodRenderer.java): `computeAdaptiveLodNearPlane` поднимает `nearPlane` до `12.0` при `vanillaCutoff >= 48` (+12× точности глубины на горизонте `> 10 000` блоков) и добавлен `glPolygonOffset(-0.5f, -2.0f)` для воды против Z-fighting со дном.
- [ ] **4.6 Контрольный прогон оверлеем и скриншотами:**
  - Профилирование проходов `Cull / Expand / Opaque / Water / Depth` через [LodGpuProfiler.java](src/main/java/dev/seedgenlod/render/LodGpuProfiler.java) и визуальная приёмка стыков в ванили и с Iris-шейдерами (юнит-проверки Stage 4 пройдены, требуется визуальный осмотр в игре).

---

## Этап 5. Архитектура уровня id Tech (GPU Hi-Z Culling, Telemetry, Zero-GC, Frame Budgets)
> Подход id Tech 6/7: минимум аллокаций на CPU/GPU, жёсткий бюджет кадра, консервативное отсечение невидимой геометрии на GPU и полная наблюдаемость каждого прохода.

- [x] **Бэкап исходников и рабочего билда:** сохранён снимок в `seedgen-lod-backups/seedgen-lod-pre-idtech-20261206-1233.zip`.
- [x] **5.1 Screen-Space LOD и адаптивные кольца (`FOV` / Zoom-aware):**
  - [LodRenderer.java](src/main/java/dev/seedgenlod/render/LodRenderer.java): пересчёт радиусов переключения колец по угловому разрешению (`tan(fov/2)`), чтобы при зуме (подзорная труба) детализация росла, а на широком FOV лишние дальние квады переходили в более грубый LOD раньше.
- [x] **5.2 Two-Pass GPU Hi-Z Occlusion Culling:**
  - Новый compute-шейдер [hiz_downsample.comp](src/main/resources/assets/seedgenlod/shaders/hiz_downsample.comp): построение консервативной `MAX`-пирамиды глубины из непрозрачного depth-буфера предыдущего кадра (`lodSolidDepthTex` / depth без воды, с заменой масок ванили `<= 1e-6` на `1.0`).
  - В [cull.comp](src/main/resources/assets/seedgenlod/shaders/cull.comp): репроекция 8 углов AABB секции в `u_PrevViewProj` предыдущего кадра, выбор mip-уровня Hi-Z по экранному размеру и отбрасывание секций, полностью скрытых за ближним рельефом (`minZ > maxDepth + eps`), с безопасным fallback при появлении углов за краем экрана или телепорте.
- [x] **5.3 Zero-Allocation Hot Path & Time-Budgeted Frame Scheduler:**
  - [LodGreedyMesher.java](src/main/java/dev/seedgenlod/render/LodGreedyMesher.java): `ThreadLocal` пул scratch-буферов (`maskColor`, `maskUv`, `maskAtten`, плоскости соседей, `QuadOut`, `ModelQuadOut`) для устранения GC-аллокаций на потоках мешинга.
  - [LodGpuArena.java](src/main/java/dev/seedgenlod/render/LodGpuArena.java): переиспользуемый off-heap staging-буфер вместо `memAlloc`/`memFree` на каждую секцию при загрузке в SSBO.
  - [LodMeshWorker.java](src/main/java/dev/seedgenlod/render/LodMeshWorker.java) и [LodRenderer.java](src/main/java/dev/seedgenlod/render/LodRenderer.java): загрузка/выгрузка мешей по жёсткому наносекундному бюджету на кадр (`1.5 мс`) для стабильного frame pacing.
- [x] **5.4 Неблокирующая GPU/CPU телеметрия (`r_speeds` в HUD):**
  - Новый [LodGpuProfiler.java](src/main/java/dev/seedgenlod/render/LodGpuProfiler.java): тройная буферизация `GL_TIME_ELAPSED` запросов без ожидания GPU (тайминги `Cull`, `Expand`, `Opaque`, `Water`, `Depth`), плюс неблокирующее чтение счётчиков `frustumCulled` / `hizOccluded` / `visibleQuads` через fence sync в диагностическом HUD [SeedgenLodClient.java](src/main/java/dev/seedgenlod/client/SeedgenLodClient.java).
- [x] **5.5 Верификация тестами:**
  - Модульные тесты Hi-Z AABB репроекции/консервативного отсечения, FOV-масштабирования колец и мешинга с `ThreadLocal` scratch-буферами в [SeedVerificationTest.java](src/test/java/dev/seedgenlod/SeedVerificationTest.java).

---

## Этап 6. Единое GPU-дерево и динамический разрез LOD (`Voxy-style Tree Cut Selection`)
> Полный переход от статичных квадратных колец `Box(0..6)` и ручных fallback-эвристик к монолитной иерархии `LOD0..LOD7` с математической гарантией отсутствия дыр.

- [x] **6.1 Отказ от жёстких коробок колец (`u_RingMin/Max`) и `childMask` эвристик:**
  - Введён единый [LodQuadTree.java](src/main/java/dev/seedgenlod/lod/LodQuadTree.java) (`LOD0..LOD7`) со строгой по-колоночной готовностью мешей на GPU (`colPendingMeshKeys` в [LodWorldPyramid.java](src/main/java/dev/seedgenlod/lod/LodWorldPyramid.java) + `LodMeshWorker.java` + `LodGpuArena.java`).
  - Из [cull.comp](src/main/resources/assets/seedgenlod/shaders/cull.comp) и [LodRenderer.java](src/main/java/dev/seedgenlod/render/LodRenderer.java) удалены статичные `u_RingMin/u_RingMax` и ручной ancestor-обход.
- [x] **6.2 Инвариант «Строгий разрез дерева» (Atomic Tree Cut):**
  - Верхнеуровневый top-down разрез `LOD7 -> LOD0` включает узел `LOD_{k-1}` только если все 4 дочерние колонки целиком загружены на GPU (либо перекрыты ванилью внутри `vanillaCutoffBlocks`); иначе родитель `LOD_k` остаётся активным (бит `0x10u` в `modelDrawInfo.z`). Проверено тестом `unifiedQuadTreeAtomicCutHasFullCoverageAndZeroOverlap` на 100% покрытие без дыр и дублей.
- [x] **6.3 Выбор разреза по Screen-Space Error (`SSE`) с гистерезисом:**
  - Расчёт `SSE = (voxelSize * effectiveFocal) / max(distToAabb, 16)` от `projM11` (автомасштабирование при зуме/FOV) с гистерезисом `DEFAULT_SPLIT_SSE = 5.8` / `DEFAULT_MERGE_SSE = 4.2` в [LodQuadTree.java](src/main/java/dev/seedgenlod/lod/LodQuadTree.java).
- [x] **6.4 Demand-driven приоритет генерации и безопасная эвикция:**
  - `LodQuadTree.evaluateCut` формирует приоритетный список недостающих узлов во фрустуме (`enqueueDemandPriority` в [SpiralChunkQueue.java](src/main/java/dev/seedgenlod/seedgen/SpiralChunkQueue.java) + [SeedgenManager.java](src/main/java/dev/seedgenlod/seedgen/SeedgenManager.java)), а эвикция `LOD0..LOD3` (`evictDistantFineLods`) разрешается только после подтверждения `isColumnGpuReady` родителя.

---

## Этап 7. Точность поверхности, структур и биомов на дальних уровнях (`LOD2..LOD7`)
> Сокращение визуального разрыва между детализацией ближнего `Seedgen` (`LOD0..1`) и дальними уровнями (`LOD2..7`) без потери производительности.

- [x] **7.1 Аналитические макро-правила поверхности (`Macro SurfaceRules`) для `LOD2..LOD7`:**
  - Расширить [AutonomousWorldGenEngine.java](src/main/java/dev/seedgenlod/worldgen/AutonomousWorldGenEngine.java) быстрой классификацией верхнего слоя и подводного дна по биому, высоте `Y` и уклону: подзол, мицелий, грубая земля, терракотовые полосы по `Y` в Badlands, красный песок, грязь мангр, каменистые/гравийные берега и высотный снег — без тяжёлого по-блокового прогона `NoiseChunk`.
- [x] **7.2 Макро-проекция структур и рек на средние и дальние уровни (`LOD2..LOD5`):**
  - Добавить облегчённый режим для [ExactSeedStructurePlacer.java](src/main/java/dev/seedgenlod/worldgen/ExactSeedStructurePlacer.java): отпечатки крупных структур (деревни, особняки, аванпосты, памятники, крупные мосты) проецируются в `LOD2..LOD4` в виде грубого силуэта крыш/стен/дорог без генерации внутренних комнат и декора.
  - Интегрировать данные речных/высотных перепадов из [StreamsReflowingRunner.java](src/main/java/dev/seedgenlod/compat/StreamsReflowingRunner.java) в сэмплинг воды для `LOD2..LOD5`, чтобы горные реки оставались непрерывными вплоть до горизонта.
- [x] **7.3 Гармонизация деревьев и наземного полога (`LOD0..LOD7`):**
  - Откалибровать цветовые веса и плотность макро-крон между точным размещением в [ExactSeedTreePlacer.java](src/main/java/dev/seedgenlod/worldgen/ExactSeedTreePlacer.java) (`LOD0..1`), многослойными стволами+кронами (`LOD1..2`), ступенчатыми шапками (`LOD3..4`) и лесным ковром (`LOD5..7`), сохраняя лёгкий рельеф крон `±1` воксель для естественного контраста при низком солнце.

---

## Этап 8. Высотная деградация LOD и прицельная детализация через подзорную трубу (Altitude & Spyglass Zoom)
> Адаптация принципов **SeedGen + Vulkanite / Voxy**: истинный 3D Screen-Space Error (с учётом высоты `camY`), точечный `GenerationTarget` для луча зрения при зуме и защита сфокусированной области от фонового вытеснения.

- [x] **8.1 3D-метрика расстояния и высотная деградация LOD под камерой (`3D SSE & Altitude Degrade`):**
  - **Почему сейчас не работает на высоте:** в [LodQuadTree.java](src/main/java/dev/seedgenlod/lod/LodQuadTree.java) функции `computeNodeDistXZ` и `computeNodeSse` считают дистанцию только по горизонтали (`XZ`) без `camY`, а `isColumnApproxInFrustum` использует грубый бокс `-64..320`. Из-за этого на высоте `Y=500..2000` колонки прямо под игроком дают `distXZ = 0` и принудительно грузят `LOD0..1`, хотя 1 блок там меньше 1 пикселя.
  - **Точные Y-границы колонки в Quadtree:** хранить в `ColumnNode` реальный диапазон высот поверхности `[minSurfaceY..maxSurfaceY]` (обновляется при вставке в [LodWorldPyramid.java](src/main/java/dev/seedgenlod/lod/LodWorldPyramid.java) и инициализируется грубой оценкой рельефа).
  - **Истинный 3D AABB-distance и 3D SSE (как в Vulkanite / Voxy):** перевести расчёт в `computeNodeDist3D(camX, camY, camZ, node)` до реального 3D-бокса `[minX..maxX, minY..maxY, minZ..maxZ]`, чтобы вертикальный подъём на `+ΔY` естественно увеличивал знаменатель `SSE` и сворачивал землю под камерой до `LOD2..LOD5`.
  - **Усиленная высотная экономия (`AltitudeBias`):** добавить в [Config.java](src/main/java/dev/seedgenlod/Config.java) настраиваемый коэффициент деградации при взгляде сверху вниз / большой высоте над рельефом (мягкое понижение `effectiveFocal` или повышение `minLod` для зон с `camY - groundY > threshold`, чтобы при полётах на элитрах/ракетах экономить VRAM и генерацию `LOD0`).
  - **Подавление лишнего `LOD0..1` в очереди и вытеснении:**
    - В [SpiralChunkQueue.java](src/main/java/dev/seedgenlod/seedgen/SpiralChunkQueue.java) учитывать `minAltitudeLod` (по высоте игрока над землёй `Y - surfY`): не докидывать слепо ближние кольца `LOD0..1` при перецентровке, если на такой высоте они всё равно не проходят `SSE`-срез.
    - В [SeedgenManager.java](src/main/java/dev/seedgenlod/seedgen/SeedgenManager.java) и `LodWorldPyramid.evictDistantFineLods` учитывать 3D-высоту камеры, позволяя безопасно выгружать `LOD0..1` из-под высоко летящего игрока после подтверждения готовности родителя `LOD2+` в GPU (`isColumnGpuReady`).
    - Синхронизировать проверку `radialDist` в [cull.comp](src/main/resources/assets/seedgenlod/shaders/cull.comp) (переход к 3D-дистанции до центра/AABB секции, чтобы на большой высоте корректно отсекался ближний срез).

- [x] **8.2 Прицельная детализация в точку фокуса при зуме / подзорной трубе (`Spyglass Focus Target`):**
  - **Снятие потолка фокусного масштаба и учёт реального FOV:** в [LodQuadTree.java](src/main/java/dev/seedgenlod/lod/LodQuadTree.java) убрать жёсткий кап `4000.0f` в `computeEffectiveFocal` (поднять лимит до `16000+ px`, используя реальную высоту экрана и `projM11`, чтобы `10x` ванильной трубы и зум-моды давали честный масштаб пикселя). Дополнительно распознавать состояние `player.isScoping()` (подзорная труба) и резкое падение FOV (`projM11 / BASE_M11 >= threshold`).
  - **Определение 3D-точки фокуса (`Gaze Target Raycast`):** по центру экрана `(0.5, 0.5)` определять мировую точку `focusPos(tx, ty, tz)` — быстро через чтение центрального пикселя `Hi-Z`/глубины предыдущего кадра с обратной проекцией в мир, с fallback на шаговый DDA/heightmap-raymarch вдоль `camLookDir` до пересечения с поверхностью рельефа.
  - **Узкоконусный срез Quadtree + буст приоритета взгляда (подход SeedGen `GenerationTarget` + Vulkanite Gaze SSE):**
    - В `evaluateSubtree` считать угол колонки к оси взгляда `camLookDir` и расстояние до `focusPos`: узлы внутри узкого фокусного конуса и радиуса вокруг `focusPos` получают высокий вес `focusSseBoost` (локальное дробление до `LOD0`/`LOD1` даже на дистанции `1.5–4 км`), тогда как периферия за пределами узкого FOV остаётся грубой или отсекается фрустумом.
    - Расширить/пересортировать `latestDemandKeys` так, чтобы недостающие узлы вокруг `focusPos` (в порядке `крупный родитель -> точный LOD0 в центре прицела`) вытесняли обычную фоновую спираль и немедленно ставились в очередь `SpiralChunkQueue.enqueueDemandPriority(...)` как отдельный высокоприоритетный `SpyglassFocusTarget` (аналогично цели фрикама/карты в архитектуре SeedGen).
  - **Защита фокусной точки от преждевременной выгрузки (`Focus Eviction Pin`):**
    - Передавать активную `(focusChunkX, focusChunkZ, focusRadiusChunks)` и таймер остывания (`zoomPinGraceTicks`) в `LodWorldPyramid.evictDistantFineLods(...)`, чтобы `SeedgenManager` не выгружал только что сгенерированный `LOD0` вдали `1500+ м` от игрока, пока игрок смотрит в трубу (и плавно освобождал память после закрытия трубы).
  - **Стриминг-бюджет и плавный возврат:** при активном зуме временно отдавать больше воркер-слотов `SeedgenManager` под `SpyglassFocusTarget` и повышать лимит VRAM-загрузки на кадр, а после отпускания трубы опираться на гистерезис [LodQuadTree.java](src/main/java/dev/seedgenlod/lod/LodQuadTree.java) без резкого мигания мешей.

- [x] **8.3 Оптимизация `ExactSeedStructurePlacer` и отклика бинокля (`Spyglass Latency & 357ms/ch Fix`):**
  - **Eliminate $O(R^2)$ structure scans & lock contention:** ограничить макро-проекцию `collectMacroFootprints` уровнями `LOD1..LOD3` (убрать 1024-чанковый скан на `LOD4`), кэшировать `anyPlacementHit` в 64-битных `long`-масках `8×8` тайлов (`numberOfTrailingZeros` без лишних аллокаций) и перевести `startCache` на 16-шардовый кэш на `16384` чанков без единой блокировки потоков.
  - **Сужение и приоритизация конуса бинокля:** разрешать `LOD0` во внешнем фрустуме зума до `900` м (далее `LOD1` до `1500` м), оставляя дальний `LOD0 <= 1400` м только для центрального конуса/точки прицела; сортировать задачи фрустума по расстоянию до точки прицела, подавлять фон `coarsePending` во время активного зума и расширить pin от эвикции на видимый участок.

- [x] **8.4 Универсальный 3-уровневый пайплайн `LodTerrainProvider`, поддержка кастомных `ChunkGenerator`, `applyBiomeDecoration` и Blacklist фич:**
  - **Публичный SPI-интерфейс [`LodTerrainProvider.java`](src/main/java/dev/seedgenlod/worldgen/LodTerrainProvider.java) + реестр:** плоские примитивные буферы сетки (`outHeights`, `outTopBlockIds`, `outBiomeIds`) без аллокаций в горячем цикле.
  - **Автоматический выбор 3 уровней стратегии в [`SeedTerrainGenerator.java`](src/main/java/dev/seedgenlod/seedgen/SeedTerrainGenerator.java) и [`NoiseGraphCompiler.java`](src/main/java/dev/seedgenlod/bake/NoiseGraphCompiler.java):**
    - *Уровень 1 (`NOISE_ROUTER`):* `NoiseBasedChunkGenerator` с непереопределённым `fillFromNoise` — прямой быстрый путь через `NoiseRouter` + `SurfaceRules`.
    - *Уровень 2 (`BASE_COLUMN`):* кастомные `ChunkGenerator` (Terra, Terrano, Realistic Tectonics, Alpina, Big Globe) — `getBaseHeight` + `getBaseColumn` + `BiomeSource.getNoiseBiome`.
    - *Уровень 3 (`PROTO_SURFACE`):* универсальный fallback через облегчённый виртуальный `ProtoChunk` (`createBiomes` -> `fillFromNoise` -> `buildSurface` до `ChunkStatus.SURFACE`), если `getBaseHeight` возвращает `minY`/заглушку.
  - **Интеллектуальный адаптер декораций и живучесть:** сессионный `PlacedFeature`-blacklist в [`DecorationFeatureSequence.java`](src/main/java/dev/seedgenlod/worldgen/DecorationFeatureSequence.java), фильтрация мелкой растительности и подземных блоков (`y < surfaceY - 2`) при `setBlock` в [`RegionWorldGenLevel.java`](src/main/java/dev/seedgenlod/seedgen/RegionWorldGenLevel.java), а также вызов переопределённого `ChunkGenerator.applyBiomeDecoration(...)` через виртуальный `WorldGenLevel` для модов с кастомными декораторами.

- [x] **8.5 Изотропные кубические воксели (`Cubic scaleY`) и id-гипердетализация текстур в шейдере (`Zero-Cost Detail`):**
  - **Кубический вертикальный масштаб в [`LodWorldPyramid.java`](src/main/java/dev/seedgenlod/lod/LodWorldPyramid.java) и [`LodRegionStorage.java`](src/main/java/dev/seedgenlod/lod/LodRegionStorage.java):**
    - Перейти от плоских «плиток» (`scaleY = 1, 1, 1, 2, 2, 4, 8, 8`) к изотропным кубам **`scaleY = 1, 2, 4, 8, 8, 16, 16, 16`** (`LOD1 = 2×2×2`, `LOD2 = 4×4×4`, `LOD3 = 8×8×8`, `LOD4 = 16×8×16`, `LOD5..7 = 32..128×16`), уменьшая число вертикальных квадов на склонах в `2–4×` и повышая FPS/экономию VRAM.
    - Поднять `FORMAT_VERSION` в `LodRegionStorage` (`36 -> 37`), чтобы старые сплюснутые `.sreg`-кэши сбрасывались чисто и без артефактов высот.
  - **Экспонированная верхняя поверхность при даунсэмплинге (`downsampleBoxArray` / `downsampleUvBoxArray`) и масштабирование деревьев/породы (`AutonomousWorldGenEngine.java`):**
    - При вертикальном сжатии `2:1` верхний слой куба получает приоритет голосования UV и вес цвета `3:1` над подземной землёй/камнем, чтобы зелёные холмы не серели при переходе `LOD0 -> LOD1 -> LOD2`.
    - Масштабировать толщину подповерхностного слоя (`subId`) и высоты крон/стволов деревьев в [`AutonomousWorldGenEngine.java`](src/main/java/dev/seedgenlod/worldgen/AutonomousWorldGenEngine.java) пропорционально `scaleY` (`LOD1: 2m`, `LOD2: 4m`, `LOD3..4: 8m`).
  - **id-гипердетализация в [`lod.frag`](src/main/resources/assets/seedgenlod/shaders/lod.frag) (максимум чёткости без доп. геометрии и без падения FPS):**
    - Заменить принудительное замазывание `LOD1..3` (`lodSmooth` от `v_ScaleXZ`) на честный экранный критерий по `dFdx/dFdy(v_LocalUV)`: вблизи и в подзорной трубе кубы `LOD1..3` рендерятся с чёткой 16×16 текстурой блоков (`smoothAmt = 0`), а на горизонте плавно миппируются через `targetMip` без муара.
    - Добавить стохастическое зеркалирование тайлов по хэшу `floor(v_LocalUV)` (убирает повторяемость на `4×4` / `8×8` гранях, сохраняя верх/низ текстуры травы и стен), плюс микро-рельеф (`microBump` из яркости текселя относительно мип-среднего) и 1–4% фаску на швах блоков для объёмности.

- [x] **8.6 Генерация стенок полостей колоссальных пещер (`4×8×4 Sparse Cavity Shell`) и отсечение генерации за кадром (`View-Cone Scheduling`):**
  - **1. Почему не генерировать толщу, а только тонкую оболочку полости (`0` работы для глухого камня и чистого воздуха):**
    - Полная генерация 3D-пещер по блокам (`16×384×16 = 98 304` вызовов `finalDensity` на чанк) в основном тратится на миллионы абсолютно глухих каменных или пустых воздушных вокселей, которые `collapseInterior` всё равно потом сжимает, а `LodGreedyMesher` никогда не рисует.
    - Вместо по-блочного сканирования используется разреженная сетка угловых сэмплов `finalDensity` с шагом `4×8×4` (5×5 по XZ и 1 узел каждые 8 блоков по `Y`, итого ~`1200` вызовов на весь чанк до 384 блоков высоты вместо `98 304`, или переиспользование углов прямо из `NoiseChunk` с `cellWidth = 4`, `cellHeight = 8`).
  - **2. Трёхфазный алгоритм `Sparse Cavity Shell Extractor` ([`AutonomousWorldGenEngine.java`](src/main/java/dev/seedgenlod/worldgen/AutonomousWorldGenEngine.java), [`NoiseGraphCompiler.java`](src/main/java/dev/seedgenlod/bake/NoiseGraphCompiler.java)):**
    - *Фаза A — классификация макро-ячеек `4×8×4` по знакам 8 углов (`d000..d111`):*
      - **Все 8 углов `> +ε_solid`** (глухая порода без полости рядом): ячейка мгновенно пропускается — воксели в глубине горы не сэмплируются и не аллоцируются (`0` блоков, `0` SVDAG-листьев).
      - **Все 8 углов `< -ε_air`** (внутренность гигантского пещерного зала): ячейка также не создаёт геометрии (остаётся пустой/воздушной полостью, кроме уровня подземных озёр/лавы при необходимости).
      - **Смешанные знаки (`min < 0 && max > 0`)** или пограничный коридор `|d| <= ε_grad`: ячейка пересекает **реальную поверхность стены, пола или свода пещеры**!
    - *Фаза B — трилинейная реконструкция поверхности внутри активной ячейки `4×8×4`:* для каждой пересекающей ячейки трилинейно интерполируем 8 угловых значений `finalDensity` на `4×8×4 = 128` вокселей (без единого дополнительного вызова `NoiseRouter` для дальних `LOD1..2` и с точным до-сэмплом только на граничных блоках в ближнем `LOD0`!). Там, где 6-сосед проверяет переход `solid (> 0) <-> air (<= 0)`, выставляется оболочка стенки толщиной **1–2 вокселя** (`stone`/`deepslate`/`moss_block`/`dripstone_block`) плюс 1-слойная заглушка на границе со следующими непересекающимися ячейками; внутри глухого камня за спиной оболочки ничего не хранится.
    - *Фаза C — фильтр «колоссальных пещер» (Macro Cavern Gate):* на `LOD0` (`<= 18` чанков) строятся все открытые полости, связанные с поверхностью/входами или имеющие высоту просвета `>= 4` блоков; на `LOD1..LOD2` (дальние входы и огромные гроты в каньонах) отсекаются узкие трещины/«спагетти» с вертикальным просветом `< 6–8` блоков (`max(airSpanY) < minGap`), чтобы мешить только гигантские залы, каньоны и подземные биомы.
  - **3. Герметичность краёв, подземные биомы, вода и отсутствие просветов неба из глубины пещеры:**
    - **Запечатывание торцов и дальнобойная заглушка (`Cavity Closure`):** любая `LOD0` пещерная секция, не доходящая до чанка за кадром, прикрывает дальние открытые торцы или рендерится со строгим подземным затуханием `skyAtten = 14` в пещерный туман/темноту, чтобы туннель не светил белым небом на границе сгенерированных чанков. На входах в пещеру (`cave mouth`, в пределах `32–48` блоков от дневной поверхности) включается общая страховка задней стенки до `shellMinY`, чтобы проём никогда не превращался в сквозное окно через гору.
    - **Подземные биомы и освещение:** для поверхностных вокселей полости опрашивается 3D `BiomeSource.getNoiseBiome(qx, qy, qz)` (`lush_caves` -> мох/глина, `dripstone_caves` -> травертин, `deep_dark` -> скалк/глубинный сланец) и выставляется `skyAtten = 14` (или градиент `0 -> 14` от входа в пещеру на первых 12–16 блоках) в [`LodGreedyMesher.java`](src/main/java/dev/seedgenlod/render/LodGreedyMesher.java).
    - **SVDAG-бюджет и защита памяти:** не выделять `blockIds` и `subBoxes` для чисто пещерных секций ниже `surfaceMinY - 16`, а при превышении лимита пула автоматически понижать детализацию пещер за пределами `256 м` до `LOD1` / `LOD2`.
  - **4. Отсечение генерации за кадром игрока (`View-Cone CPU Scheduling` в [`SpiralChunkQueue.java`](src/main/java/dev/seedgenlod/lod/SpiralChunkQueue.java) и [`LodQuadTree.java`](src/main/java/dev/seedgenlod/lod/LodQuadTree.java)):**
    - **Двухзонная схема (без провалов при резком развороте камеры):**
      - *Защитное ближнее 360°-кольцо (`<= 80–96 м`):* `LOD0` генерируется всегда по кругу независимо от направления взгляда, чтобы резкий разворот мышью на `180°` не открывал пустоту.
      - *Фокусный конус взгляда (`> 96 м`):* в приоритетной очереди [`SpiralChunkQueue.java`](src/main/java/dev/seedgenlod/lod/SpiralChunkQueue.java) и спросе [`LodQuadTree.java`](src/main/java/dev/seedgenlod/lod/LodQuadTree.java) для каждой задачи вычисляется косинус угла до `lookVec` с запасом на FOV + угловую скорость поворота (`coneMargin ~ 25°`). Пока в конусе кадра есть хотя бы одна неготовая секция, **100% потоков генерации** работают строго на то, что впереди на экране; задачи строго за спиной (`dot < cos(halfFov + 25°)`) замораживаются или допускают только дешёвый грубый `LOD3+` каркас на простаивающих потоках (и предзагружаются из `.sreg`-кэша с диска в фоне только при простое фронтальной очереди).
    - **Мгновенный пересчёт при повороте:** при изменении `yaw` больше `12°` или `pitch` больше `15°` очередь переупорядочивается на лету по актуальному `lookVec` с отменой ещё не начатых задач вне нового кадра.

- [x] **8.7 Дальние мягкие тени от гор и ближний Iris Shadow Pass (`id Tech Clipmap Horizon Sun-Shadow`):**
  - **1. Двухкаскадный Toroidal GPU Heightfield Clipmap ([`TerrainSunShadowClipmap.java`](src/main/java/dev/seedgenlod/render/TerrainSunShadowClipmap.java), [`LodWorldPyramid.java`](src/main/java/dev/seedgenlod/lod/LodWorldPyramid.java)):**
    - Использование уже посчитанных высот поверхности (`surfaceYs` при генерации колонок и `sampleColumnSurfaceYRange` пирамиды) без повторного расчёта шума на CPU:
      - *Ближний/средний каскад (`512×512`, `R16F`, `2 м/тексель` = `1024×1024 м`):* ловит отдельные скалы, хребты и каньоны.
      - *Дальний каскад (`512×512`, `R16F`, `16 м/тексель` = `8192×8192 м`):* ловит гигантские горные цепи до горизонта при общем бюджете ~`2.5 МБ` VRAM.
    - Инкрементальное обновление: заливка новых/обновлённых тайлов при сдвиге игрока или поступлении новых колонок без тормозов.
  - **2. Амортизированный GPU Compute Raymarch (`terrain_sun_shadow.comp`):**
    - 16-шаговый экспоненциальный марш вдоль `-sunDir` (шаг растёт по мере удаления: `1, 2, 4, 8…` текселей с бесшовным переходом от ближнего каскада в дальний).
    - Физичная мягкая полутень (`soft penumbra` через `min_k((rayY - h) / (k * dist))`), записываемая в `R8` текстуры видимости солнца (`sunShadowNear` / `sunShadowFar`).
    - Пересчёт только при изменении угла солнца (`> 0.15°`), сдвиге камеры или поступлении новых чанков (почти `0 мс/кадр` в статике и `< 0.15 мс` при обновлении).
  - **3. Универсальная интеграция в оба рендера (`expand_iris_terrain.comp` и `lod.frag`):**
    - **Iris-режим ([`expand_iris_terrain.comp`](src/main/resources/assets/seedgenlod/shaders/expand_iris_terrain.comp)):** выборка затенения по `worldPos.xz` мягко приглушает прямой свет/яркость (`vertex color` + `skyLight` в тени), благодаря чему дальние горы на `1–4+ км` отбрасывают длинные тени на долины **в любом шейдерпаке Iris без его модификации**.
    - **Ванильный режим ([`lod.frag`](src/main/resources/assets/seedgenlod/shaders/lod.frag)):** выборка `sunVis` с прохладно-голубым рассеянным светом неба в тени гор и коротким контактным затенением у стыков.

---

## Этап 9. Серверная генерация и распределённый обмен (Client <-> Server Sync)
> Сервер — единый источник истины по миру и постройкам; мощный клиент может помогать генерировать дальние LOD-секции.

- [ ] **9.1 Серверный headless LOD-сервис (Dedicated / Integrated Server):**
  - Выделить headless-инициализацию палитры, биомов и структурного бэйка без OpenGL/текстур, поднимаемую на старте сервера.
  - Сервер поддерживает собственную [LodWorldPyramid.java](src/main/java/dev/seedgenlod/lod/LodWorldPyramid.java) + Zstd Region DB (Этап 3), запускает фоновый пул предгенерации вокруг онлайн-игроков с лимитом CPU-бюджета на тик.
- [ ] **9.2 Отслеживание изменений, `revision` и журнал дельт (`Delta Log`):**
  - Пометить каждую колонку/секцию метаданными `(long revision, byte originFlags)` (`SEEDGEN=0`, `SERVER_GENERATED=1`, `SERVER_AUTHORED=2`).
  - Подписаться на загрузку `LevelChunk` и изменения блоков (стройка игроков, взрывы, поршни, рост деревьев, вода/лава): атомарно обновлять серверную пирамиду, инкрементировать `revision`, выставлять `SERVER_AUTHORED` и складывать изменение в кольцевой буфер дельт для рассылки подписчикам.
- [ ] **9.3 Сетевой протокол (`NeoForge CustomPacketPayload`):**
  - **Рукопожатие (`Handshake`):** обмен версией протокола, `paletteHash`, `worldFingerprint`, политикой сервера (`allowClientUploads`, политика выдачи сида, макс. радиус, лимит трафика KB/s).
  - **Подписка и запрос дельт (`Client -> Server`):** клиент передаёт позицию, вектор взгляда и компактную маску/хэши ревизий имеющихся секций вокруг себя, чтобы сервер отдавал только недостающие или обновившиеся секции (`serverRevision > clientRevision`).
  - **Потоковая отдача (`Server -> Client`):** приоритетная отправка Zstd-пакетов (сначала ближние кольца и конус камеры `frustum`), разбитая на чанки payload-а (`<= 256–512 KB`) с квотированием полосы по тикам.
  - **Распределённая догенерация (`Client -> Server`):** если сервер разрешает (`allowClientUploads`), клиент в простое генерирует дальние недостающие секции и отправляет батчами на сервер; другие игроки получают их с сервера без пересчёта.
- [ ] **9.4 Клиентский переключатель (Opt-out):**
  - Настройка в клиентском конфиге + кнопка в экране настроек мода / паузы (`Помогать серверу с генерацией LOD: ВКЛ/ВЫКЛ`) + команда `/seedlod upload on|off`, позволяющая отключить отдачу CPU и исходящего трафика (только приём LOD с сервера).
- [ ] **9.5 Защита целостности, анти-спам и Fallback без мода на сервере:**
  - Запретить перезапись клиентским аплоадом секций со статусом `SERVER_AUTHORED` или уже готовых серверных секций.
  - На сервере валидировать `paletteHash`, допустимые координаты и `lodLevel`, `CRC32`, верхний лимит размера после распаковки Zstd (защита от zip-bomb) и token-bucket `rate limit` KB/с на игрока.
  - Автоматический fallback клиента на локальный [SeedgenManager.java](src/main/java/dev/seedgenlod/seedgen/SeedgenManager.java), если на сервере мод отсутствует (с привязкой локального кэша к `worldFingerprint` / адресу сервера).

---

## Долгий ящик / Backlog (Отложено)
> Функциональность уровня **Vulkanite (Аппаратный Ray Tracing)** отложена до полной готовности и стабилизации Этапов 3–9.

- [ ] **OpenGL ↔ Vulkan External Memory & Semaphore Interop:**
  - Выделение общих GPU-ресурсов через `GL_EXT_memory_object_win32` / `GL_EXT_memory_object_fd` и `GL_EXT_semaphore`, чтобы передавать воксельную пирамиду [LodGpuArena.java](src/main/java/dev/seedgenlod/render/LodGpuArena.java) и буферы глубины/G-buffer в Vulkan без пересылки данных через CPU/PCIe.
- [ ] **Акселерационные структуры (`BLAS` / `TLAS`):**
  - Асинхронная сборка `BLAS` по кластерам/секциям `LOD0..LOD7` (треугольные меши или AABB-примитивы для DDA/воксельной трассировки) с бюджетированным обновлением `TLAS` на каждый кадр.
- [ ] **Аппаратный Ray Tracing (тени, отражения, GI / Path Tracing):**
  - RT-тени от солнца/луны и отражения на воде на всю дальность `LOD0..LOD7` без артефактов каскадных теневых карт и SSR.
  - Многоотскоковое глобальное освещение (`Texel-Grid Radiance Cache` / `ReSTIR-GI`) с временной стабилизацией и денойзером для единой сцены «ваниль + LOD» и интеграцией с пайплайном шейдерпаков (Iris).

