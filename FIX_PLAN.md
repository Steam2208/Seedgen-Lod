# План исправлений SeedgenLOD: оптимизация RAM, GC и VRAM

Документ составлен по результатам анализа профиля Spark (`CWu3HZ5Hhk`), логов `[SeedgenLOD-Perf]` и аудита кодовой базы (см. [ARCHITECTURE_REFERENCE.md](ARCHITECTURE_REFERENCE.md)).

## Правила выполнения (`GEMINI.md`)
1. Работать строго по порядку: брать первый незавершённый шаг `[ ]`.
2. За один проход править **не более 1–2 целевых файлов** (плюс профильный тест).
3. Перед правкой читать целевой файл и проверять историю (`git log -5 --oneline -- <файл>`).
4. Один логический шаг = один коммит в стиле `perf(<область>): ...` или `fix(<область>): ...`. Не включать чужие несвязанные правки.
5. После каждого шага запускать `.\gradlew.bat compileJava test --no-daemon`, добавлять целевой JUnit-тест, и отмечать шаг `[x] (<hash>)`.
6. Без хардкода и искусственных лимитов (`GEMINI.md` #11): размеры кэшей, порогов и буферов выводить динамически из фактических параметров (`Runtime.getRuntime().maxMemory()`, числа потоков, VRAM драйвера, конфигурации).
7. По завершении — поднять версию в `gradle.properties`, обновить `ARCHITECTURE_REFERENCE.md` при необходимости и выполнить `.\gradlew.bat deployToMods --no-daemon`.

---

## Шаги исправлений

- [x] (914c73d) **1.1. Устранить по-колонковые аллокации в `LodColumnCodec`**
  - **Файлы:** `src/main/java/dev/seedgenlod/lod/LodColumnCodec.java`, `src/test/java/dev/seedgenlod/LodPyramidAndQueueTest.java`
  - **Проблема:** `serializeColumnSections` и `deserializeColumnSections` на каждую сохраняемую/загружаемую колонку заново выделяют массивы `int[4096]`, `long[4096]`, `short[4096]`, `byte[2048/4096]`, `HashMap`, `ByteArrayOutputStream` и `byte[]` под Zstd.
  - **Что сделать:**
    - Вынести переиспользуемый `ThreadLocal<CodecScratch>` (массивы секции, палитры, `Long2IntOpenHashMap`, `ByteArrayOutputStream` с мягким капом реюза, буферы упаковки и Zstd `compressBuf`).
    - Сохранить потокобезопасность и корректность байтового формата/CRC32 без изменения дискового формата `FORMAT_VERSION`.
  - **Тест:** Проверить сериализацию/десериализацию (в т.ч. `bpv = 0, 4, 8, 16`, `subBoxes`, `blockIds`, `skyLights`, `blockLights`, `curveQuads`) в `LodPyramidAndQueueTest`.

- [x] (49632ed) **1.2. Устранить утечку `columnSuppressedQuadMask` в `LodGpuArena` и сжимать GPU-буферы при смене мира**
  - **Файлы:** `src/main/java/dev/seedgenlod/render/common/LodGpuArena.java`, `src/main/java/dev/seedgenlod/render/common/ExpandedQuadArena.java`, `src/test/java/dev/seedgenlod/RenderMathVerificationTest.java`
  - **Проблема:**
    - В `LodGpuArena.releaseSlotBuffers` удаляется `columnCutDrawState`, но не удаляется `columnSuppressedQuadMask`, и в `clearAll()` он тоже не чистится.
    - При смене мира/выходе (`clearWorld`) разросшиеся в `ExpandedQuadArena` (до 8.38M квадов / ~1.74 ГБ под Iris) и `LodGpuArena` буферы не сбрасываются к начальному размеру, удерживая VRAM и провоцируя выгрузку в системную RAM/Swap.
  - **Что сделать:**
    - Удалять `colKey` из `columnSuppressedQuadMask` в `releaseSlotBuffers` и очищать его в `clearAll()`.
    - Добавить `resetToInitialCapacity()` (или сжатие при `clearWorld` через `LodRenderer.clearWorld()` — на следующем шаге или через `clearAll` / `destroy`-подобный реаллок в `ExpandedQuadArena`), а также динамически ограничивать верхний потолок расширения `ExpandedQuadArena` по `LodGpuArena.queryAvailableVramBytes()`, когда драйвер его сообщает.
  - **Тест:** Юнит-тест на вычисление динамического потолка квадов по доступной VRAM и чистку трекинговых структур.

- [x] (6cb8843) **1.3. Динамически ограничить память `ExactSeedStructurePlacer` и убрать лишние `CompletableFuture` / `ProtoChunk`**
  - **Файлы:** `src/main/java/dev/seedgenlod/worldgen/structures/ExactSeedStructurePlacer.java`, `src/test/java/dev/seedgenlod/WorldgenVerificationTest.java`
  - **Проблема:**
    - `16 * 1024 = 16,384` записей `CompletableFuture<List<StructureStart>>` удерживают гигантские графы модпаковых структур (CTOV/Structurify/Lithostitched) в Old Gen; на пустых чанках (где `placement` сработал, но биом/условия отсекли старт) всё равно хранятся отдельные `CompletableFuture`.
    - `tileMaskCache.clear()` сбрасывает весь индекс сразу при превышении порога.
  - **Что сделать:**
    - Вычислять вместимость шардов `ExactSeedStructurePlacer` динамически от `Runtime.getRuntime().maxMemory()` (с разумным масштабированием для лёгких и тяжёлых модпаков) вместо жёсткого `16,384`.
    - Хранить общий синглтон `EMPTY_STARTS_FUTURE = CompletableFuture.completedFuture(Collections.emptyList())` после завершения пустых чанков, чтобы не удерживать тысячи пустых списков/фьючерсов.
    - В `tileMaskCache` делать частичную подрезку старых записей вместо полного `clear()`.
  - **Тест:** Юнит-тест на динамический расчёт вместимости кэша структур по бюджету heap.

- [x] (0ac79bd) **1.4. Снизить давление `SurfaceRuleCompiler` на кучу и Young Gen**
  - **Файлы:** `src/main/java/dev/seedgenlod/bake/SurfaceRuleCompiler.java`, `src/test/java/dev/seedgenlod/WorldgenVerificationTest.java`
  - **Проблема:**
    - `chunkHeightCache` фиксирован на `16,384` записей без учёта доступного heap.
    - `getOrComputeChunkHeights` и `openChunkSession` каждый раз создают новый `HeightStubChunk`, `NoiseChunk.forChunk(...)` и `SurfaceRules.Context` даже при последовательной обработке чанков одним воркером.
  - **Что сделать:**
    - Масштабировать лимит `chunkHeightCache` динамически от `Runtime.getRuntime().maxMemory()`.
    - В `openChunkSession` и `getOrComputeChunkHeights` снизить повторные аллокации: переиспользовать `biomeGetter` лямбду (вынести на уровень экземпляра, без захвата новой на каждый чанк) и при наличии кэша высот не создавать лишний `HeightStubChunk`/`NoiseChunk` сверх необходимого для `SurfaceRules.Context`.
  - **Тест:** Юнит-тест на динамический расчёт размера `chunkHeightCache`.

- [x] (56eedf7) **1.5. Убрать накопление `DenseStaging` на Java Heap (уводить в off-heap SVDAG при заторах мешинга)**
  - **Файлы:** `src/main/java/dev/seedgenlod/lod/LodSection.java`, `src/main/java/dev/seedgenlod/lod/LodColumnIngestor.java`, `src/test/java/dev/seedgenlod/LodPyramidAndQueueTest.java`
  - **Проблема:** `ingestAutonomousColumnLocked` всегда вызывает `fillFromArrayDeferred(..., takeOwnership=true)`, оставляя ~52–88 КБ массивов на каждую секцию `LOD0` в Heap до завершения мешинга. При росте очереди `dirty` до нескольких тысяч секций сотни мегабайт попадают в Old Gen.
  - **Что сделать:**
    - Использовать `fillFromArrayDeferred` только пока число секций в `DenseStaging` / очереди мешинга ниже динамического порога (вычисляемого из `Runtime.getRuntime().maxMemory()` и `dirtyMeshCount`), а выше порога — паковать в off-heap SVDAG сразу при инжесте (`fillFromArray`), плюс немедленно сбрасывать `denseStaging` и при ручном `commitDenseToSvdag()`.
    - Вести лёгкий счётчик секций в `DenseStaging` для O(1) проверки без сканирования карты секций.
  - **Тест:** Юнит-тест в `LodPyramidAndQueueTest`, проверяющий, что при превышении порога отложенного стейджинга секции сразу коммитятся в off-heap SVDAG (`!hasDenseStaging()`).

- [x] (44553b9) **1.6. Разблокировать эвикцию `LodWorldPyramid`, добавить backpressure генерации и сброс `LodRenderer` при смене мира**
  - **Файлы:** `src/main/java/dev/seedgenlod/lod/LodWorldPyramid.java`, `src/main/java/dev/seedgenlod/worldgen/scheduling/SeedgenManager.java`, `src/test/java/dev/seedgenlod/LodPyramidAndQueueTest.java`
  - **Проблема:**
    - При активной генерации `dirtyMesh` и `dirtyDisk` блокируют `evictDistantFineLods`, а `flushDirtyBatch(256)` раз в 25 тиков не успевает за генератором (`Sec` растёт бесконечно, `dirty` доходит до `7,532`).
    - `SeedgenManager` продолжает гнать фоновые `Pass 1` / `Pass 2` задачи, даже когда очередь мешинга или сброса на диск перегружена.
  - **Что сделать:**
    - В `SeedgenManager.tick`: ввести динамический backpressure по `dirtyMeshCount` / `dirtyDiskCount` (рассчитывается из числа потоков мешера и генерации), замедляя фоновую генерацию (без блокировки `demandPending` перед камерой) и масштабируя размер пачки `flushDirtyBatch` при росте `dirtyDiskCount`.
    - В `LodWorldPyramid`: разрешить принудительный `commitDenseToSvdag()` и эвикцию далёких `LOD1..LOD3` при высоком давлении по секциям/памяти, как только их родитель покрыт на GPU (с корректным сбросом на диск перед удалением из RAM), и чистить пустые записи `colPendingMeshKeys`.
  - **Тест:** Юнит-тест на backpressure и освобождение далёких секций при заполненной очереди.

- [x] (a424ea0) **1.7. Снизить аллокации `LodSkyLightSolver` и `DetailLodChunkGenerator` на горячем пути**
  - **Файлы:** `src/main/java/dev/seedgenlod/lod/LodSkyLightSolver.java`, `src/main/java/dev/seedgenlod/worldgen/DetailLodChunkGenerator.java`, `src/test/java/dev/seedgenlod/LodPyramidAndQueueTest.java`
  - **Проблема:**
    - `LodSkyLightSolver.solveColumnSkyLight` на каждую секцию выделяет `new byte[4096]` и для каждой колонки `new int[256]`, `new IntArrayList(256)`.
    - `DetailLodChunkGenerator` выделяет `new int[4096]`, `new long[4096]` на каждую секцию даже когда она схлопывается в off-heap SVDAG или имеет однородный свет.
  - **Что сделать:**
    - В `LodSkyLightSolver` переиспользовать `ThreadLocal`-scratch для `colSky[256]` и BFS `IntArrayList` очереди, а если все воксели секции имеют одинаковый skyLight (например `0` или `15`), сразу возвращать общий/компактный признак или избегать лишних аллокаций в `LodSection.setSkyLightGrid` (или пропустить секции, где не нужна копия).
    - В `DetailLodChunkGenerator` сократить лишние временные аллокации при формировании `resultSections` / `colorSections`.
  - **Тест:** Юнит-тест в `LodPyramidAndQueueTest` на корректность расчёта `LodSkyLightSolver` при повторных вызовах (отсутствие протекания состояния `ThreadLocal`).

- [x] (4dd7b7c) **1.8. Подключить сброс GPU-арен в `LodRenderer.clearWorld()`, обновить `ARCHITECTURE_REFERENCE.md`, поднять версию и задеплоить**
  - **Файлы:** `src/main/java/dev/seedgenlod/render/vanilla/LodRenderer.java`, `gradle.properties`, `ARCHITECTURE_REFERENCE.md`, `FIX_PLAN.md`
  - **Что сделать:**
    - В `LodRenderer.clearWorld()` вызывать сброс/сжатие `ExpandedQuadArena` / `LodGpuArena` к начальной ёмкости при смене мира.
    - Обновить `mod_version` в `gradle.properties` (`0.1.0` -> `0.1.1`) согласно `GEMINI.md` #13.
    - Сверить `ARCHITECTURE_REFERENCE.md`, прогнать `.\gradlew.bat compileJava test --no-daemon` и выполнить `.\gradlew.bat deployToMods --no-daemon`.
