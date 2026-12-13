# План оптимизации Seedgen LOD (без потери детализации)

Этот план объединяет безопасные оптимизации и переработку горячих узлов от простого к сложному с опорой на правила `GEMINI.md` (без хардкода границ/порогов, 1 логический шаг = 1 коммит, модульность по пакетам, прогон тестов после каждого шага).

Легенда статусов: `[ ]` ожидает · `[~]` в работе · `[x] (<hash>)` выполнено и закоммичено.

---

## [x] (82820f6) Шаг 1. Батчинг записи TOC в `.sreg` и мягкое вытеснение кэшей
**Цель:** убрать лишний дисковый I/O и периодические микрофризы от полного сброса кэшей.
- **Файлы:**
  - `src/main/java/dev/seedgenlod/lod/LodRegionStorage.java`, `src/main/java/dev/seedgenlod/lod/LodRegionFile.java`:
    - Вынести `flushTocAndHeader()` и `maybeCompactRegionLocked()` из каждой одиночной записи `saveColumn`/`deleteColumn` в единый сброс по завершении батча (`LodWorldPyramid.flushColumns()` -> `regionStorage.flushPendingTocs()`), чтобы TOC региона сжимался и дописывался 1 раз за батч вместо десятков перезаписей.
  - `src/main/java/dev/seedgenlod/bake/SurfaceRuleCompiler.java`, `src/main/java/dev/seedgenlod/bake/NoiseGraphCompiler.java`, `src/main/java/dev/seedgenlod/worldgen/terrain/SeedTerrainGenerator.java`, `src/main/java/dev/seedgenlod/worldgen/scheduling/SeedgenManager.java`:
    - Заменить резкое `.clear()` переполненных кэшей (`chunkHeightCache`, `providerChunkCache`, `surfaceCache`, `detailUpgradeCompleted`, `undergroundCavesCompleted`) на порционное FIFO/LRU-вытеснение (удалять старейшую долю, например ~25–30%, без обнуления горячего кэша целиком).
- **Проверка:** `./gradlew test --console=plain` (включая `LodPyramidAndQueueTest` и `WorldgenVerificationTest`).

## [x] (d6eb050) Шаг 2. Исправление очередей и выселения при дальних перелётах (>500 чанков)
**Цель:** устранить остановку генерации и накопление мёртвых секций при быстром перелёте на любые дистанции.
- **Файлы:**
  - `src/main/java/dev/seedgenlod/worldgen/scheduling/SpiralChunkQueue.java`:
    - Выполнять `pruneOutOfRangeFinePending(...)` на каждом `recenterIfMoved` при `moveDist >= 4` (а не только при телепортах `>= 16`), охватывая все уровни колец с динамическими границами от `Config.LOD_DISTANCE_CHUNKS` и удалением устаревших ключей из `knownTasks`.
  - `src/main/java/dev/seedgenlod/lod/LodWorldPyramid.java`, `src/main/java/dev/seedgenlod/lod/LodQuadTree.java`, `src/main/java/dev/seedgenlod/worldgen/scheduling/SeedgenManager.java`, `src/main/java/dev/seedgenlod/render/common/LodMeshWorker.java`:
    - Убрать жёсткое ограничение `if (sec.lodLevel > 3) continue;` в `evictDistantFineLodsLocked`: добавить динамическое выселение `LOD4..LOD7` за пределами `(radiusChunks + запас * scale)` и очистку освободившихся узлов `LodQuadTree`.
    - Для ушедших далеко за keep-радиус (`> 1.5 × keepRadius`) `LOD0..3` разрешить выгрузку в кэш без вечного ожидания `isParentGpuReady`; сбрасывать в `LodMeshWorker` устаревшие меши и ключи вне радиуса, чтобы очередь не захлёбывалась старым хвостом.
- **Проверка:** тест в `LodPyramidAndQueueTest` на перелёт на 600+ чанков с проверкой выселения `LOD0..7` и продолжения генерации.

## [x] (6533c28) Шаг 3. Пул свободных GPU-слотов в `LodGpuArena`
**Цель:** остановить бесконечный рост `sectionCount`, мета-буферов и холостых потоков `cull.comp` при длительном полёте.
- **Файлы:**
  - `src/main/java/dev/seedgenlod/render/common/LodGpuArena.java`:
    - Добавить free-list освобождённых индексов `SectionSlot` при `removeSection(...)`, удалять выселенные секции из `keyToSectionIdx` и `colToSlotIndices`, переиспользовать свободные слоты перед инкрементом `sectionCount` и сдвигать верхний активный предел для `cull.comp`.
- **Проверка:** unit-тест на повторное добавление/удаление секций без монотонного роста `sectionCount`.

## [x] (4a06458) Шаг 4. Дистанционное отсечение микро-детализации и ускорение мешинга `LOD2+` (Таблица п. 4)
**Цель:** снизить нагрузку на мешинг, VRAM и GPU-проход моделей без потери детализации вблизи и при зуме.
- **Файлы:**
  - `src/main/java/dev/seedgenlod/render/common/LodGreedyMesher.java`:
    - На уровнях `lodLevel >= 2` пропускать проверки `hasThin`/`hasSlab`/`hasCross`/моделей и BFS по `subBoxes`, оставляя быстрый проход полноразмерных вокселей и воды.
  - `src/main/resources/assets/seedgenlod/shaders/common/cull.comp`, `src/main/java/dev/seedgenlod/render/vanilla/LodRenderer.java`:
    - Ввести динамическую дистанцию отсечения `BakedQuad`-моделей (`modelCommands`) и/или мелких `shape != 0` на основе проекции вокселя и активного зума (`effectiveFocal` / `spyglassFocus`), чтобы вблизи ваниллы и при прицеливании биноклем/зумом рельсы Create, заборы и фонари оставались 1:1, а далеко за порогом видимости не тратили draw-вызовы.
- **Проверка:** `LodMesherVerificationTest`, `ShaderResourcesVerificationTest`, `RenderMathVerificationTest`.

## [x] (e46408c) Шаг 5. `ThreadLocal` scratch-буферы, отключение тяжёлого `NoiseChunk` на `LOD2` и пакетная пропагация
**Цель:** кратно ускорить среднее кольцо `LOD2` и снизить аллокации GC в генераторе и пирамиде.
- **Файлы:**
  - `src/main/java/dev/seedgenlod/worldgen/DetailLodChunkGenerator.java`:
    - Перенести рабочие массивы секций (`colors`, `uvs`, `subBoxes`, `blockIds`, палитры) в `ThreadLocal` scratch вместо выделения на каждый чанк.
  - `src/main/java/dev/seedgenlod/worldgen/CoarseLodColumnGenerator.java`:
    - Использовать лёгкий сэмплер `sampleFastCoarseSurfaceY` и `MacroSurfaceClassifier` на `LOD2` вместо массового создания ванильных `NoiseChunk` / `SurfaceRuleSession` по 25–36 чанков на колонку (оставив `NoiseChunk` на `LOD0..1`).
  - `src/main/java/dev/seedgenlod/lod/LodPyramidPropagator.java`, `src/main/java/dev/seedgenlod/lod/LodColumnIngestor.java`:
    - Агрегировать обновления для верхних уровней `LOD2..LOD7` (coalescing / отложенная пропагация по грязным колонкам вместо мгновенного пересчёта всей башни при каждом одиночном `LOD0`-чанке).
- **Проверка:** `./gradlew test --console=plain` (`WorldgenVerificationTest`, `LodPyramidAndQueueTest`).

## [x] Шаг 6. Динамическая трилинейная сетка плотности в `DetailLodChunkGenerator` (`46bbb83`)
**Цель:** ускорить генерацию 3D-оболочки и пещер `LOD0` в 3–8× с сохранением 100% точности ванили и датапаков.
- **Файлы:**
  - `src/main/java/dev/seedgenlod/bake/NoiseGraphCompiler.java`, `src/main/java/dev/seedgenlod/worldgen/DetailLodChunkGenerator.java`:
    - Читать размер ячейки шума динамически из `NoiseSettings` (`cellWidth`, `cellHeight`, без хардкода `4×8`), вычислять `finalDensity` только в узлах сетки и интерполировать трилинейно внутри ячеек в поверхностной оболочке `sampleShellVoxel` (по аналогии с `CoarseCaveCarver`).
    - Для генераторов без `NoiseSettings` (`Tier.CUSTOM` / `BASE_COLUMN`) сохраняется штатный фолбэк.
- **Проверка:** сравнительный тест точности поверхности и пещерного входа в `WorldgenVerificationTest`.

## [x] Шаг 7. Прямой мешинг `LOD0` из плотного буфера без лишнего SVDAG round-trip (Таблица п. 1) (`a2e8a43`)
**Цель:** убрать ~25–35% лишнего CPU на двойной паковке-распаковке `SvdagBrickPool` при потоковой генерации `LOD0`.
- **Файлы:**
  - `src/main/java/dev/seedgenlod/render/common/LodGreedyMesher.java`, `src/main/java/dev/seedgenlod/lod/LodSection.java`, `src/main/java/dev/seedgenlod/lod/LodColumnIngestor.java`, `src/main/java/dev/seedgenlod/render/common/LodMeshWorker.java`:
    - Вынести плотный мешер-вход для свежесгенерированных секций `LOD0` с сохранением компактных пограничных срезов (`16×16`) для пере-мешинга стыков при появлении соседа, а упаковку в `SvdagBrickPool` выполнять лениво для кэширования и сохранения на диск.
- **Проверка:** `LodMesherVerificationTest`, `LodPyramidAndQueueTest`, полная сборка.

## [x] Шаг 8. Умный дельта-ингест реальных чанков вместо полного пересчёта (Таблица п. 2)
**Цель:** убрать дублирующий переингест неизменённых ванильных чанков при движении игрока, сохранив данжи, постройки и точность для зума/бинокля.
- **Файлы:**
  - `src/main/java/dev/seedgenlod/client/events/ClientLifecycleHandler.java`, `src/main/java/dev/seedgenlod/lod/LodColumnIngestor.java`, `src/main/java/dev/seedgenlod/lod/LodWorldPyramid.java`:
    - Если секции `LOD0` уже сгенерированы как `ORIGIN_SEEDGEN`, при `ChunkEvent.Load` выполнять быструю проверку отличий (по структуре/высоте/наличию не-террейновых блоков данжей/построек, или при реальных изменениях через `DirtyChunkRefreshQueue`) вместо безусловной полной перезаливки и перепропагации всех секций до `LOD7`.
    - Чанки с постройками игрока, серверными данжами или несовпадениями полностью ингестятся как `ORIGIN_AUTHORED`, чтобы при отходе или зуме в бинокль они отображались точно.
- **Проверка:** `LodPyramidAndQueueTest` (сценарии: неизменённый сидген-чанк пропускает лишнюю пропагацию; чанк с добавленным данжем/постройкой обновляет `LOD0..7` и получает `ORIGIN_AUTHORED`).

