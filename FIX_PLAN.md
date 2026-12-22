# План исправлений SeedgenLOD (для агентов)

Документ составлен по результатам полного аудита кодовой базы (`135` Java-классов, `19` шейдеров, `6` mixin-конфигов, `149` тестов). Все позиции подтверждены по исходникам.

## Правила выполнения для агентов
1. **Работай строго по порядку**: бери первый незавершённый шаг `[ ]` (если пользователь не указал другой).
2. **Ограничение файлов (`GEMINI.md` #2–4)**: за один шаг правь **1–2 файла** (кроме шагов, где прямо указано больше из-за общего контракта). Перед правкой обязательно прочитай целевой файл целиком/нужный блок и выполни `git log -5 --oneline -- <файл>` / `git blame`.
3. **Один шаг = один коммит (`GEMINI.md` #7)**: формат `fix(<область>): ...`, `refactor(<область>): ...`, `test(<область>): ...`. Не включай чужие несвязанные правки в коммит.
4. **Проверка после каждого шага (`GEMINI.md` #8)**:
   - `.\gradlew.bat compileJava test --no-daemon` — должно проходить без ошибок.
   - На новых/исправленных багах добавляй целевой JUnit-тест в соответствующий `*Test.java` (если фикс покрывается без OpenGL-контекста).
   - Деплой в `..\mods` (`.\gradlew.bat deployToMods --no-daemon`) выполняй по завершении фазы или по запросу пользователя.
5. **Отметка прогресса**: после коммита меняй `[ ]` на `[x]` в этом файле и дописывай короткий хеш коммита, например `[x] (abc1234)`.
6. **Запрещено без явного разрешения**: `git push`, `git reset --hard`, `git clean`, force-операции.

---

## Фаза 0. Фиксация базового состояния
- [x] (92bdd4f, e25860a) **0.1. Зафиксировать обновлённую документацию и очистить рабочий tree**
  - **Файлы:** `ARCHITECTURE_REFERENCE.md`, `src/main/java/dev/seedgenlod/compat/iris/IrisLodRenderer.java`, `src/main/java/dev/seedgenlod/compat/origeon/OrigeonCompat.java`
  - **Что сделать:**
    - Закоммитить актуальный `ARCHITECTURE_REFERENCE.md` отдельным коммитом `docs(arch): update ARCHITECTURE_REFERENCE.md`.
    - Согласовать с владельцем судьбу незакоммиченных форматных правок в `IrisLodRenderer.java` и лишней пустой строки в `OrigeonCompat.java` (либо откатить их перед Фазой 1/2, либо закоммитить отдельно как `style(...)`, чтобы не смешивать с багфиксами).

---

## Фаза 1 (P0). Критические краши, Native UAF, дедлок генерации и порча `.sreg`

- [x] (d1bd164) **1.1. Устранить вечную утечку `inFlight` и гонку устаревшего генератора в `SeedgenManager`**
  - **Файлы:** `src/main/java/dev/seedgenlod/worldgen/scheduling/SeedgenManager.java`
  - **Проблема:**
    - `tick()` увеличивает `inFlight` (`L297, L320`) перед `executor.execute(...)`, а `resetSession()` (`L525`) вызывает `executor.getQueue().clear()`, выбрасывая задачи без вызова `finally` (`inFlight.decrementAndGet()`). Счётчик `inFlight` необратимо растёт и останавливает генерацию.
    - `runTask()` (`L819-L880`) не перепроверяет `generator == this.activeGenerator` перед записью результатов в `lodPyramid` (проверка есть только в `catch`/`finally`), поэтому воркеры старого мира/измерения пишут в новую пирамиду.
    - `taskFailures`, `avgLod0Pass1Ms`, `avgLod0UpgradeMs`, `avgCoarseMs` не сбрасываются в `resetSession()`; `detailUpgradeQueue` не очищается от ушедших вдаль ключей.
  - **Как исправить:**
    - В `resetSession()` сохранять `int drained = executor.getQueue().drainTo(...)` (или использовать `List<Runnable>` и `inFlight.addAndGet(-drained)` / epoch-счётчик с корректным `decrementAndGet` только для реально запущенных задач). Безопаснее: перенести `inFlight.incrementAndGet()` либо внутрь `try` вокруг `execute` с учётом `List<Runnable> dropped = new ArrayList<>(); executor.getQueue().drainTo(dropped); inFlight.addAndGet(-dropped.size());`, гарантировав, что `inFlight` никогда не уходит `< 0`.
    - Ввести `AtomicLong sessionEpoch` (инкремент в `resetSession()` и `startSession()`), передавать `epoch` в `runTask` и проверять `epoch == sessionEpoch.get() && generator == this.activeGenerator` **непосредственно перед** вызовом `autoCons`/`fastConsumer`/`resultConsumer`/`consumer`.
    - В `resetSession()` очищать `taskFailures` и сбрасывать `avgLod0Pass1Ms`, `avgLod0UpgradeMs`, `avgCoarseMs`; обновить их через `AtomicReference`/`synchronized` или `DoubleAdder`.
    - Добавить ограничение/прунинг `detailUpgradeQueue` относительно текущей позиции игрока.
  - **Проверка:** юнит-тест на повторные `resetSession()` с полной очередью: `inFlight` возвращается к `0`, новые задачи продолжают запускаться.

- [x] (c14aad9) **1.2. Добавить epoch-фильтрацию и ожидание остановки воркеров в `LodMeshWorker`**
  - **Файлы:** `src/main/java/dev/seedgenlod/render/common/LodMeshWorker.java`, `src/main/java/dev/seedgenlod/render/vanilla/LodRenderer.java`
  - **Проблема:**
    - `LodMeshWorker.clearQueue()` (`L118-L205`) не ведёт `worldEpoch`: уже выполняющиеся потоки `SeedgenLOD-Mesher-*` после смены мира/измерения дописывают меши старого мира в `readyMeshes`, и `drainReadyMeshesWithinBudget` заливает их в GPU нового мира.
    - При `lodPyramid.clear()` потоки мешинга продолжают обращаться к нативной памяти `LodSection` без барьера завершения (Native UAF).
  - **Как исправить:**
    - Добавить `AtomicLong worldEpoch` и `AtomicInteger activeWorkers` (с монитором/условием завершения) в `LodMeshWorker`.
    - При постановке задачи захватывать `long epoch = worldEpoch.get()`; при завершении отбрасывать результат, если `epoch != worldEpoch.get()`.
    - Добавить метод `clearQueueAndQuiesce(long timeoutMs)` (инкрементит `worldEpoch`, чистит `executor.getQueue()`, `readyMeshes`, `queuedKeys` и ждёт `activeWorkers == 0` до таймаута).
    - Вызывать его из `LodRenderer.clearWorld()`.
  - **Проверка:** юнит-тест на `clearQueue()` во время активного мешинга (ни один результат старой эпохи не попадает в `readyMeshes`).

- [x] (5899daa, c27b9af) **1.3. Исправить порядок смены измерения/выхода и кросс-измерительную порчу в `ClientLifecycleHandler` и `RailwayCompat`**
  - **Файлы:** `src/main/java/dev/seedgenlod/client/events/ClientLifecycleHandler.java`, `src/main/java/dev/seedgenlod/compat/railways/RailwayCompat.java`
  - **Проблема:**
    - При смене измерения (`L125-L139`) `lodPyramid.clear()` вызывается **без** предварительного `lodPyramid.flushDirtyToDisk()`, **до** `seedgenManager.resetSession()` и **до** `lodRenderer.clearWorld()` (провоцируя UAF, потерю кэша и запись чанков Оверворлда в Незер/Энд).
    - `RailwayCompat.drainServerChunks(server)` (`L145-L156`) всегда читает `server.overworld()` и пишет в `activePyramid`, даже когда игрок в Незере/Энде, а `ClientLifecycleHandler` не вызывает `RailwayCompat.clearActivePyramid()`.
    - В `enqueueChunkIngest` (`L238-L253`), если чанк уже в `pendingChunkIngests`, новое изменение блока из `DirtyChunkRefreshQueue` молча теряется.
    - При наличии railway-модов `ClientLevelBlockUpdateMixin` пишет в обе очереди (`INSTANCE` и `VANILLA_INSTANCE`), вызывая двойной инджест.
  - **Как исправить:**
    - При смене `combined` (`cacheWorldKey + "|" + dimKey`):
      1. `seedgenManager.resetSession();`
      2. `RailwayCompat.clearActivePyramid();`
      3. `lodRenderer.clearWorld();` (включая quiesce `meshWorker`)
      4. Очистить `pendingChunkIngests` и дождаться/отбросить устаревшие инджесты по `worldEpoch`.
      5. `lodPyramid.flushDirtyToDisk();`
      6. `lodPyramid.clear();`
      7. При смене `cacheWorldKey` сбросить биомные кэши `clientVisualBake` (см. шаг 3.6).
      8. Подключить новый `LodRegionStorage`.
    - В `RailwayCompat` привязывать `activePyramid` вместе с `ResourceKey<Level>` (или принимать только `Level.OVERWORLD`), а в `drainServerChunks` проверять совпадение измерения.
    - В `ClientLifecycleHandler` добавить `ConcurrentHashMap.newKeySet()` `reingestPending` для чанков, изменившихся во время активного инджеста (после завершения текущего инджеста перепоставить в очередь).
    - Убрать дублирование: если `CompatFlags.hasAnyRailwayMod()`, не дублировать запись в `VANILLA_INSTANCE` или дедуплицировать при drain на logout.
  - **Проверка:** `compileJava test`, проверка отсутствия двойной записи и корректного сброса при смене измерения.

- [x] (67360c1) **1.4. Закрыть UAF-гонки, потерю `.sreg` при `flushColumns()` и data races в `LodWorldPyramid` и `LodSection`**
  - **Файлы:** `src/main/java/dev/seedgenlod/lod/LodWorldPyramid.java`, `src/main/java/dev/seedgenlod/lod/LodSection.java`
  - **Проблема:**
    - `flushColumns()` (`LodWorldPyramid.java:1467-1531`) и вызовы со стороны `LodMeshWorker` (`computeCaveCoveredColumnMask`, `computeNeighborBorderCaveMask`, `computeTopSkyLightBorder`) не берут `lifecycleLock.readLock()` и не проверяют `closed`.
    - Если колонка в `dirtyDiskQueue` была вытеснена из RAM до сброса (например, `markColumnRefined`/`setSkyLightGrid` не выставили `sec.dirtyDisk = true`), `flushColumns()` получает `colSections.isEmpty()` и вызывает `regionStorage.deleteColumnDeferred(...)`, **удаляя валидные данные с диска**.
    - В `evictDistantFineLodsLocked` / `evictBeyondRenderDistance` (`L1066-L1255`) `colSyBounds.remove(colKey)` может снести границы при параллельной вставке секции, а проверка `sec.isDirtyMesh()` имеет TOCTOU с `LodMeshWorker` (который сбрасывает `dirtyMesh` в начале мешинга). `minWorldY`/`maxWorldY` обновляются неатомарно.
    - В `LodSection` поля `nonEmptyCount`, `hasSubBoxes`, `hasBlockIds`, `denseStaging`, `curveModelQuads`, `refinedCols`, `refinedColCount` не `volatile` и читаются/меняются (`markColumnRefined`) без `synchronized`. `fillFromArray` не откатывает кирпичи при исключении в середине цикла; `fillCoarseColumns` не проверяет `closed || pool.isClosed()`.
  - **Как исправить:**
    - Защитить `flushColumns()` и все методы чтения пирамиды из `LodMeshWorker` через `lifecycleLock.readLock()` + `if (closed) return ...;`.
    - В `LodSection.markColumnRefined()` и `setSkyLightGrid()` (при фактическом изменении) выставлять `this.dirtyDisk = true` под `synchronized (this)`.
    - В `flushColumns()` **не вызывать** `deleteColumnDeferred` просто потому, что `colSyBounds.get(colKey) == null` (колонка могла быть вытеснена из RAM); вызывать удаление на диске только если колонка реально присутствует в RAM и все её секции стали пустыми (либо по явному множеству `explicitlyDeletedDiskColumns`).
    - В `LodSection` сделать `nonEmptyCount`, `hasSubBoxes`, `hasBlockIds`, `denseStaging`, `curveModelQuads`, `refinedColCount` `volatile`, синхронизировать `markColumnRefined`/`isColumnRefined`, добавить проверку `closed || pool.isClosed()` в `fillCoarseColumns` и rollback в `fillFromArray`.
    - В `LodWorldPyramid` заменить `minWorldY`/`maxWorldY` на `AtomicInteger` (`accumulateAndGet`), а при эвикции удалять `colSyBounds` только если все секции колонки успешно удалены и не находятся в активном мешинге (`meshInFlight` флаг/счётчик).
  - **Проверка:** юнит-тест в `LodPyramidAndQueueTest`: колонка сохранена на диск → помечена `markColumnRefined` → вытеснена из RAM → `flushDirtyToDisk()` **не** удаляет её из `.sreg`.

- [x] (37ef733, da36a23) **1.5. Устранить нативные гонки и утечки в `OffHeapSlabArena`, `SvdagBrickPool` и `OffHeapTracker`**
  - **Файлы:** `src/main/java/dev/seedgenlod/memory/OffHeapSlabArena.java`, `src/main/java/dev/seedgenlod/lod/SvdagBrickPool.java`, `src/main/java/dev/seedgenlod/memory/OffHeapTracker.java` *(разбить на 1.5a: `OffHeapSlabArena` + `OffHeapTracker`, 1.5b: `SvdagBrickPool`)*
  - **Проблема:**
    - `OffHeapSlabArena.addressOf()` (`L155-L169`) читает `slabs[slabId]` без синхронизации, конфликтуя с `allocateSlabLocked` / `releaseSlabLocked` (`nmemFree`).
    - `OffHeapTracker.recordFree()` (`L28-L32`) может увести `ALLOCATED_BYTES` в минус.
    - `SvdagBrickPool.retain()` / `release()` (`L113-L179`) читают `OFF_HASH` из нативной памяти до захвата `stripeLocks[stripeIdx]`.
    - `SvdagBrickPool.close()` (`L412`) не вызывает `arena.free(e.arenaHandle)` когда `ownsArena == false`, навсегда утекая кирпичи.
    - `SvdagBrickPool.uniqueBrickCount` — обычный `int`, изменяемый под 256 разными stripe-локами.
  - **Как исправить:**
    - **1.5a:** В `OffHeapSlabArena` хранить `slabs` в `AtomicReferenceArray<Slab>` (или читать под `ReentrantReadWriteLock` / не освобождать `Slab` нативно до `close()` при активных читателях, либо возвращать slab-base через volatile-слот с поколением); в `OffHeapTracker.recordFree()` использовать `updateAndGet(cur -> Math.max(0L, cur - bytes))`.
    - **1.5b:** В `SvdagBrickPool` кодировать stripe-индекс прямо в handle (или синхронизировать чтение `OFF_HASH` так, чтобы нативный блок не мог быть освобождён до завершения `retain`/`release`); в `close()` освобождать `e.arenaHandle` **всегда** (а `arena.close()` вызывать только если `ownsArena == true`); перевести `uniqueBrickCount` на `AtomicInteger`.
  - **Проверка:** юнит-тесты в `LodPyramidAndQueueTest` на `SvdagBrickPool` с внешним `OffHeapSlabArena` (`ownsArena == false`, 0 утечек после `pool.close()`), многопоточный stress-тест `acquire`/`release` без рассинхрона `uniqueBrickCount`.

- [x] (de98b1b) **1.6a. Исправить dual-open гонку в `LodRegionStorage` и неатомарный `compact()` в `LodRegionFile`**
  - **Файлы:** `src/main/java/dev/seedgenlod/lod/LodRegionFile.java`, `src/main/java/dev/seedgenlod/lod/LodRegionStorage.java`
  - **Проблема:**
    - `LodRegionStorage` вытесняет старый `LodRegionFile` из `openRegions` и закрывает его, после чего другой поток со ссылкой на вытесненный объект вызывает `region.reopen(...)` параллельно с новым `LodRegionFile` в `openRegions` на тот же `.sreg`-файл.
    - `deleteColumn` (`L151`) и ветка пустой записи `saveColumn` (`L214`) не проверяют `region.channel == null` → NPE. `compactionCount` не потокобезопасен.
    - `LodRegionFile.compact()` (`L277-L295`) мутирует `this.toc`, `dataEnd`, `liveBytes`, `deadBytes` **до** `writeTocAndHeaderTo`, `force`, `Files.move` и `FileChannel.open`. При ошибке I/O или блокировке на Windows состояние в памяти расходится с файлом на диске.
    - `LodRegionFile.tryLoadHeaderAndToc()` (`L173`): `entryCount * 38` переполняет 32-битный `int` на повреждённом файле.
  - **Как исправить:**
    - В `LodRegionStorage`: не вытеснять `LodRegionFile`, который сейчас занят (`inUse` refcount под `regionsLock`), либо пометить вытесненный объект флагом `evicted = true` и при обнаружении `evicted` в `saveColumn`/`loadColumnWithMeta`/`deleteColumn` заново брать актуальный экземпляр через `getOrOpenRegion` (никогда не вызывать `reopen` на отсоединённом экземпляре). Перевести `compactionCount` на `AtomicLong`.
    - В `LodRegionFile.compact()`: собирать новую `newToc` и `newDataEnd` в локальные переменные, писать во временный файл, делать `force`, `closeQuietly()`, `Files.move`, открывать новый канал — и только после успеха атомарно подменять `this.toc = newToc`, `this.dataEnd = newDataEnd`, `this.liveBytes`, `this.deadBytes`. При ошибке переоткрывать исходный файл без порчи `this.toc`.
    - В `tryLoadHeaderAndToc()` проверять `(long) entryCount * 38L > tb.remaining()`.
  - **Проверка:** юнит-тесты в `LodPyramidAndQueueTest`: `entryCount = 0x10000000` безопасно отклоняется без `BufferUnderflowException`; многопоточная работа с >48 регионами не вызывает NPE/порчу.

- [x] (e5ed5fa) **1.6b. Устранить утечку секций и OOB при десериализации в `LodColumnCodec`**
  - **Файлы:** `src/main/java/dev/seedgenlod/lod/LodColumnCodec.java`, `src/main/java/dev/seedgenlod/lod/LodRegionStorage.java`
  - **Проблема:**
    - `deserializeColumnSections()` (`L244-L397`) при возврате `null` или исключении на N-й секции не вызывает `sec.close()` у уже созданных `0..N-1` секций (утечка off-heap памяти и refcount кирпичей).
    - Для `bpv == 4, 8, 16` (`L303-L328`) нет проверки `p < palSize` → `ArrayIndexOutOfBoundsException` на битом потоке.
    - `serializeColumnSections()` (`L116`) сбрасывает `sec.clearDirtyDisk()` **до** фактической записи на диск.
  - **Как исправить:**
    - Обернуть цикл десериализации в `try` с `boolean ok = false` и в `finally { if (!ok) for (LodSection s : loaded) s.close(); }`; добавить проверки `p >= 0 && p < palSize` (при нарушении возвращать `null`).
    - Убрать `sec.clearDirtyDisk()` из `serializeColumnSections()` и вызывать очистку `dirtyDisk` только в `LodRegionStorage` после успешного `writeFully` / `flushPendingTocs`.
  - **Проверка:** юнит-тест на битый буфер с невалидным палеттным индексом: возвращается `null`, `OffHeapTracker` показывает 0 утечек.

---

## Фаза 2 (P1). Рендер, OpenGL-состояние, Iris/DH-мосты и шейдеры

- [x] (dfb1d70) **2.1. Исправить порчу FBO в `IrisLodRenderer` / `IrisDepthStage` и утечку `projUniformScratch`**
  - **Файлы:** `src/main/java/dev/seedgenlod/compat/iris/IrisLodRenderer.java`, `src/main/java/dev/seedgenlod/compat/iris/IrisDepthStage.java`
  - **Проблема:**
    - `depthStage.ensureTargets(...)` (`IrisLodRenderer.java:193`) вызывается до `GlStateSnapshot.capture()` (`L213`) и внутри (`IrisDepthStage.java:55-60`) сбрасывает `GL_FRAMEBUFFER` в `0`. В итоге на первом кадре или после ресайза окна `saved.restore(...)` привязывает FBO `0` вместо G-buffer FBO Iris.
    - `projUniformScratch` (`MemoryUtil.memAllocFloat(16)`) не освобождается в `IrisLodRenderer.destroy()`.
  - **Как исправить:**
    - В `IrisDepthStage.ensureTargets` сохранять и восстанавливать `prevDrawFbo`/`prevReadFbo` (и `prevTex2D`), а также вызывать `ensureTargets` внутри защищённого блока.
    - В `IrisLodRenderer.destroy()` добавить освобождение `projUniformScratch` (с защитой от double-free и пересозданием при повторном `init()`).

- [x] (7d748d3) **2.2. Исправить восстановление `far` uniform и `GL_TEXTURE3` в `DhCrossFoliagePass` и `GlStateSnapshot`**
  - **Файлы:** `src/main/java/dev/seedgenlod/compat/dh/DhCrossFoliagePass.java`, `src/main/java/dev/seedgenlod/render/common/GlStateSnapshot.java`
  - **Проблема:**
    - `DhCrossFoliagePass.render` (`L269-L306`) восстанавливает `far` uniform в `mc.gameRenderer.getDepthFar()` (4× дистанции) вместо исходного значения Iris `far` (1×), из-за чего кэш Iris оставляет `TERRAIN_CUTOUT` с 4× завышенным `far`; `cutoutShader.clear()` стоит вне `try/finally`.
    - `runDepthMergePass` (`L536-L539`) биндит `GL_TEXTURE3`, который `GlStateSnapshot` не сохраняет (он сохраняет только `0..2`).
    - `GlStateSnapshot` жёстко делает `colorMask(true,true,true,true)` вместо сохранения исходной маски `GL_COLOR_WRITEMASK`.
    - `DhCrossFoliagePass.renderShadow` (`L465-L483`) не выбирает `GL_TEXTURE0` перед `bindTexture(prevTex0)` и не восстанавливает `GL_COLOR_WRITEMASK`/`GL_DRAW_INDIRECT_BUFFER` в `finally`.
  - **Как исправить:**
    - В `GlStateSnapshot` добавить сохранение/восстановление `GL_TEXTURE3` и `GL_COLOR_WRITEMASK` (`glGetBooleanv`).
    - В `DhCrossFoliagePass.render` считывать исходный `prevFar = GL20C.glGetUniformf(cutoutProgId, farLoc)` перед перезаписью и восстанавливать его и `cutoutShader.clear()` в `finally`.
    - В `renderShadow` перенести восстановление `GL_TEXTURE0`, `GL_COLOR_WRITEMASK`, `GL_DRAW_INDIRECT_BUFFER` и `shadowCutout.clear()` в `finally`.

- [x] (10b8f45) **2.3. Исправить сброс `sodiumHookActive` и гейтинг миксинов Iris без Sodium**
  - **Файлы:** `src/main/java/dev/seedgenlod/compat/iris/IrisSodiumShadowPatcher.java`, `src/main/java/dev/seedgenlod/compat/iris/mixin/IrisMixinPlugin.java`
  - **Проблема:**
    - `IrisSodiumShadowPatcher.resetPipelineHooks()` (`L316-L322`) не сбрасывает `sodiumHookActive = false`.
    - `IrisMixinPlugin` (`L10-L14`) гейтит `IrisCommonUniformsMixin` и `IrisSamplersPipelineMixin` на наличие `"sodium"`, хотя `IrisCompositeRendererMixin` и `IrisShaderCreatorMixin` активны и без Sodium.
  - **Как исправить:**
    - Добавить `sodiumHookActive = false;` в `resetPipelineHooks()`.
    - В `IrisMixinPlugin` требовать `"sodium"` только для `IrisSodiumProgramsMixin`, а `IrisCommonUniformsMixin` и `IrisSamplersPipelineMixin` требовать при наличии `"iris"`.
  - **Проверка:** юнит-тест в `GlslPatchVerificationTest` проверяет, что `resetPipelineHooks()` сбрасывает `isSodiumHookActive()` в `false`.

- [x] (d7e9fe3) **2.4a. Исправить восстановление GL-состояния в `DhShadowBridge` и `DhDepthMaskPass`**
  - **Файлы:** `src/main/java/dev/seedgenlod/compat/dh/DhShadowBridge.java`, `src/main/java/dev/seedgenlod/compat/dh/DhDepthMaskPass.java`
  - **Проблема:**
    - `DhShadowBridge.renderShadowPassDirect` (`L174-L255`) не сохраняет/не восстанавливает `GL_TEXTURE2` (перезаписанный `SeedgenDhShaderProgram`), `GL_COLOR_WRITEMASK`, `GL_DEPTH_TEST`, `GL_DEPTH_FUNC`, `GL_DEPTH_WRITEMASK`, `GL_CULL_FACE` и `GL_DRAW_INDIRECT_BUFFER` в `finally`.
    - `DhDepthMaskPass.runDhDepthMaskPass` (`L109-L136`) не восстанавливает исходные `GL_DEPTH_TEST`, `GL_DEPTH_WRITEMASK`, `GL_COLOR_WRITEMASK` (жёстко ставит `glColorMask(true,...)`).
  - **Как исправить:** сохранять предыдущие значения перед проходом и гарантированно восстанавливать в `finally`.

- [x] (2ed8b8d, 789b258) **2.4b. Исправить `DhShaderBridge`, `SeedgenDhShaderProgram` и `SeedgenDhShadowSourceAdapter`**
  - **Файлы:** `src/main/java/dev/seedgenlod/compat/dh/DhShaderBridge.java`, `src/main/java/dev/seedgenlod/compat/dh/SeedgenDhShaderProgram.java`, `src/main/java/dev/seedgenlod/compat/dh/SeedgenDhShadowSourceAdapter.java` *(разбить на 2 подшага: `DhShaderBridge`+`SeedgenDhShaderProgram`, затем `SeedgenDhShadowSourceAdapter`)*
  - **Проблема:**
    - `DhShaderBridge` (`L320-L360, L422-L436`) не использует `finally` при разбиндинге буферов/шейдера; в `renderWaterPass` ошибочный лог `"Iris DH opaque pass active"`.
    - `SeedgenDhShaderProgram.destroy()` (`L988-L994`) безусловно вызывает `MemoryUtil.memFree(mat4Scratch/mat3Scratch)` — риск double-free при повторном вызове.
    - `SeedgenDhShadowSourceAdapter.neutralizeImageWrites()` (`L183-L188`) заменяет `uint prev = imageAtomicAdd(...);` на знаковый `0` вместо `0u`.
  - **Как исправить:**
    - Обернуть draw-проходы `DhShaderBridge` в `try/finally`, поправить текст лога.
    - В `SeedgenDhShaderProgram` завести `boolean buffersFreed` (или обнулять не-`final` поля после `memFree`).
    - В `SeedgenDhShadowSourceAdapter` проверять контекст выражения (есть ли перед вызовом `=`, `(`, `+`, `,` и т. п. — тогда это не standalone-инструкция; для `imageAtomic*` в выражении подставлять `0u` для unsigned-типов или `uint(0)`/проверять тип объявления). Добавить регрессионный юнит-тест в `ShaderResourcesVerificationTest` или `GlslPatchVerificationTest`.

- [x] (075adf6) **2.5. Исправить GL-утечки и восстановление FBO/текстур в `VanillaLodPipeline` и `FrustumHiZStage`**
  - **Файлы:** `src/main/java/dev/seedgenlod/render/vanilla/VanillaLodPipeline.java`, `src/main/java/dev/seedgenlod/render/common/FrustumHiZStage.java`
  - **Проблема:**
    - В обоих классах `mat4Scratch` (`memAllocFloat(16)`) не освобождается в `destroy()`.
    - В `VanillaLodPipeline.renderOpaque` нет `try/finally`; `copyMainDepthToScratch` (`L361-L371`) сбрасывает FBO в `0` вместо `prevReadFbo`/`prevDrawFbo`.
    - В `FrustumHiZStage`: `runFrustumCullForPlanes` (`L253-L260`) не сохраняет `prevActive`/`prevTex3`; `buildHiZPyramid` вызывает `ensureHiZTarget` (`L274`) до сохранения `prevActive`/`prevTex0` (`L280`).
  - **Как исправить:** обернуть проходы в `try/finally`, восстанавливать сохранённые FBO/текстурные юниты, освобождать `mat4Scratch` в `destroy()` с защитой от повторного освобождения.

- [x] (b61b1be) **2.6a. Добавить `LodRenderer.destroy()` и клиентский shutdown-хук**
  - **Файлы:** `src/main/java/dev/seedgenlod/render/vanilla/LodRenderer.java`, `src/main/java/dev/seedgenlod/client/events/ClientLifecycleHandler.java`
  - **Проблема:** нет `LodRenderer.destroy()` и нет `GameShuttingDownEvent` — при закрытии клиента/выходе GPU-ресурсы, поток `SeedgenLOD-SunShadow`, `chunkIngestExecutor`, `SeedgenManager.executor`, `LodMeshWorker.executor` и грязный кэш `.sreg` не закрываются корректно.
  - **Как исправить:** реализовать `LodRenderer.destroy()` (освобождает все арены, профайлер, Hi-Z, пайплайны, `ShadowPipeline`), подписаться на `GameShuttingDownEvent` (сброс диска, `shutdown()` всех пулов, `lodPyramid.close()`, `lodRenderer.destroy()`).

- [x] (1534e3a, 899af75) **2.6b. Исправить partial-init утечки, overflow в `LodGpuArena` и `texture()` в compute-шейдере**
  - **Файлы:** `src/main/java/dev/seedgenlod/render/common/LodShaderProgram.java`, `src/main/java/dev/seedgenlod/compat/dh/DhCompatPipeline.java`, `src/main/java/dev/seedgenlod/render/common/LodGpuArena.java`, `src/main/resources/assets/seedgenlod/shaders/dh/expand_dh_model.comp` *(разбить на 2 подшага по 2 файла)*
  - **Как исправить:**
    - В `LodShaderProgram`: удалять `vert` через `glDeleteShader(vert)` при ошибке компиляции `frag`.
    - В `DhCompatPipeline`: в `catch` при ошибке `crossPass.init(...)` вызывать `crossPass.destroy()`.
    - В `LodGpuArena`: защитить циклы `newCap *= 2` (`L346-L375`) от signed-int переполнения (`if (newCap > MAX_CAPACITY / 2) ...`).
    - В `shaders/dh/expand_dh_model.comp` (`L77, L83, L90`): заменить `texture(...)` на `textureLod(..., 0.0)`.

---

## Фаза 3 (P1). Worldgen, Compat-адаптеры, Очереди и Освещение

- [x] (748c8ba) **3.1. Исправить пропуск кольца LOD7 и дубликаты в `SpiralChunkQueue`**
  - **Файлы:** `src/main/java/dev/seedgenlod/worldgen/scheduling/SpiralChunkQueue.java`
  - **Проблема:** `coarseCursor` инициализируется значением `3` (`L83, L99`), из-за чего `pickNextCoarseRing()` (`L662-L671`) проверяет `r = 4, 4, 5, 6` и пропускает `r = 7` (LOD7). `forceEnqueuePriority` не проверяет `backPending`/`demandPending`/`diskPreloadPending`.
  - **Как исправить:** инициализировать `coarseCursor = 4` (и сбрасывать в `4`), поправить арифметику индекса кольца; в `forceEnqueuePriority` вести единый `Set` или проверять все очереди без O(N) скана.
  - **Проверка:** юнит-тест в `LodPyramidAndQueueTest`, проверяющий, что `pickNextCoarseRing` стабильно доходит до кольца `7`, когда `4..6` завершены.

- [x] (a9905ab) **3.2. Убрать двойной запуск `StreamsReflowing` и баги в `ExactSeedTreePlacer`**
  - **Файлы:** `src/main/java/dev/seedgenlod/worldgen/trees/ExactSeedTreePlacer.java`, `src/main/java/dev/seedgenlod/compat/streamsreflowing/StreamsReflowingRunner.java`
  - **Проблема:**
    - `ExactSeedTreePlacer.buildVisualMask()` (`L147-L167`) не исключает `streamsreflowing:*` из `LOCAL_MOD_STEP`, хотя `StreamsReflowingRunner.runPreStructureSteps()` уже выполнил их.
    - Опечатка `path.contains(" moss")` (`L535`) с ведущим пробелом.
    - Зашитый `BuiltinDimensionTypes.OVERWORLD` (`L107-L108`) вместо `serverLevel.dimensionType()`.
  - **Как исправить:** исключить namespace `streamsreflowing` из `LOCAL_MOD_STEP` (если `StreamsReflowingRunner` активен), поправить `" moss"` → `"moss"`, использовать реальный `dimensionType()`.

- [x] (5a98786, 74dc3d6, 5899daa, 5964a9a, e359165) **3.3. Устранить гонки ленивой reflection-инициализации в compat-адаптерах**
  - Разбить на 4 маленьких коммита (по 2–3 файла):
    - [x] (5a98786) **3.3a:** `compat/origeon/OrigeonCompat.java`, `compat/streamsreflowing/StreamsReflowingRunner.java`
    - [x] (74dc3d6) **3.3b:** `compat/reterraforged/ReTerraForgedCompat.java`, `compat/create/CreateTrackCompat.java` *(в `CreateTrackCompat` дополнительно: синхронизировать `PARTIAL_QUAD_CACHE.clear()` в `reset()`, убрать вызов клиентского `Minecraft.getInstance()` с не-клиентских потоков, убрать хардкод `sy < -2` на `L475`)*
    - [x] (5899daa, 5964a9a) **3.3c:** `compat/railways/RailwayCompat.java`, `compat/dh/DhMacros.java`
    - [x] (5964a9a, e359165) **3.3d:** `compat/iris/IrisBridge.java`, `compat/iris/IrisTaaState.java`, `compat/iris/IrisShadowBridge.java`
  - **Как исправить:** в каждом адаптере делать ленивую инициализацию через `synchronized` double-checked locking и выставлять `volatile boolean *Attempted = true` строго **в самом конце** инициализации (после записи всех `MethodHandle` / `Class<?>` полей).

- [x] (e874056) **3.4. Исправить баги Origeon, снежных шапок и пула массивов в `CoarseLodColumnGenerator` и `Lod1ExactFeatureOverlay`**
  - **Файлы:** `src/main/java/dev/seedgenlod/worldgen/CoarseLodColumnGenerator.java`, `src/main/java/dev/seedgenlod/worldgen/Lod1ExactFeatureOverlay.java`
  - **Проблема:**
    - Запись снежной шапки на `canopyTop + 1` (`L820-L874`) не выставляет `any = true` (теряется секция при переходе через границу `ly == 15 -> 0`), а `maxCanopyReach` на LOD3 (`scaleY=4`) равен `2`, тогда как шапка требует `3`.
    - Для Origeon-спанов не считается `minOrigeonSpanVY` (глубокие аквиферы обрезаются), а `origeon.sampleColumn` вызывается заново на каждую `secY`.
    - На Tier 2/3 (`terrainProvider != null`) `providerGridH` для соседей не учитывает врезку рек `StreamsReflowing`.
    - `Lod1ExactFeatureOverlay` не запрашивает `OrigeonCompat` и не возвращает заимствованные `int[4096]` в `DetailChunkScratch.int4096Pool`.
  - **Как исправить:** выставлять `any = true` при записи снега и учитывать `+1` в `maxCanopyReach`; кешировать сэмпл Origeon на колонку и считать `minOrigeonSpanVY`; передавать вырезанную высоту реки в сетку соседей Tier 2/3; подключить Origeon-сэмплинг и возврат `int[4096]` в `finally` в `Lod1ExactFeatureOverlay`.

- [x] (3230efe, 914b066) **3.5. Исправить рассинхрон `HeightStubChunk`, инвертированный `solveColumnSkyLight` и off-thread `getChunkNow`**
  - **Файлы:** `src/main/java/dev/seedgenlod/worldgen/DetailLodChunkGenerator.java`, `src/main/java/dev/seedgenlod/worldgen/structures/ExactSeedStructurePlacer.java`, `src/main/java/dev/seedgenlod/worldgen/terrain/SeedTierDetector.java` *(разбить на 3.5a: `DetailLodChunkGenerator` + `SeedTierDetector`, 3.5b: `ExactSeedStructurePlacer`)*
  - **Как исправить:**
    - **3.5a:** В `DetailLodChunkGenerator` при клонировании/модификации `surfaceYs` (грейдинг структур, врезка рек) обновлять высоты и в `SurfaceRuleSession`'s `HeightStubChunk` (или открывать `SurfaceRuleSession` после модификации `surfaceYs`); перед `LodSkyLightSolver.solveColumnSkyLight` проверять `!colorSections.isEmpty()`; в `SeedTierDetector.detectCustomTier` проверять не только `getBaseHeight`, но и непустой `getBaseColumn`.
    - **3.5b:** В `ExactSeedStructurePlacer.getOrGenerateStarts()` убрать небезопасный вызов `serverLevel.getChunkSource().getChunkNow(...)` с воркер-потоков (полагаться на детерминированный `Structure.generate` / кеш стартов).

- [x] (6eaab26) **3.6. Исправить кэши биомов и tint-зонд в `ClientVisualBake` и `BlockVisualResolver`**
  - **Файлы:** `src/main/java/dev/seedgenlod/visual/client/ClientVisualBake.java`, `src/main/java/dev/seedgenlod/visual/BlockVisualResolver.java`
  - **Проблема:**
    - `customBiomeTintCache` (`int[]`) читается/пишется с воркеров без синхронизации, а `directBiomeTintCache` и `customBiomeTintCache` не очищаются при смене мира.
    - `ProbeBlockTintGetter.getBlockState(pos)` возвращает `AIR` для всех `pos != BlockPos.ZERO`, хотя tint вызывается с `new BlockPos(wx, 64, wz)`; `TINT_WATER` перезаписывает `shapeTag`.
    - `BlockVisualResolver.resolveAtlasUv()` при любом `Throwable` навсегда кэширует `0L`.
  - **Как исправить:**
    - Добавить метод `ClientVisualBake.clearWorldBiomeCaches()` (вызывать при смене мира в `ClientLifecycleHandler`); защитить запись в `customBiomeTintCache`; в `ProbeBlockTintGetter` хранить `currentPos` (или возвращать `currentState` для `pos.equals(currentPos)`); в `TINT_WATER` сохранять `shapeTag`.
    - В `BlockVisualResolver.resolveAtlasUv()` не записывать `0L` в `ATLAS_UV_CACHE` внутри `catch (Throwable)`.

- [x] (cd291bf) **3.7. Исправить баги инджеста, `Config.SPEC.isLoaded()` и `TAG_CROSS` в `LodColumnIngestor` и `LodVoxelDownsampler`**
  - **Файлы:** `src/main/java/dev/seedgenlod/lod/LodColumnIngestor.java`, `src/main/java/dev/seedgenlod/lod/LodVoxelDownsampler.java`
  - **Как исправить:**
    - В `LodColumnIngestor`: добавить `Config.SPEC.isLoaded()` в `recomputeSectionColumnSkyLight` (`L750`) + помечать диск грязным; заменить `addDirtyMeshKeyOnly` на `markSectionMeshDirty` в `ingestDirectLodColumnLocked` (`L268`); брать `overhangLock` вокруг `pendingCurveQuads` в `ingestSectionsInternal` (`L1170-L1178`) и ограничить размер `pendingCurveQuads`/`pendingOverhangs`; вызывать `markDirtyDiskColumn` в `applyCurveQuadsToChunk` и `applyOverhangBlocksToChunk`.
    - В `LodVoxelDownsampler.downsampleUvBoxArrayForTag` (`L510`): заменить `a == LodSection.TAG_CROSS` на `LodSection.baseShapeTag(a) == LodSection.TAG_CROSS`.

- [x] (968d19a) **3.8. Исправить гонки освещения и пропагации в `LodBlockLightSolver` и `LodPyramidPropagator`**
  - **Файлы:** `src/main/java/dev/seedgenlod/lod/LodBlockLightSolver.java`, `src/main/java/dev/seedgenlod/lod/LodPyramidPropagator.java`
  - **Как исправить:**
    - В `LodBlockLightSolver`: проверять `!sec.isClosed()` перед коммитом и передачей в `propagator.propagateUpward`, убрать мёртвую ветку `step >= 15` (`L96-L99`), сериализовать перекрывающиеся 3×3×3 записи (например, по полосам/ключам секций или merge при записи).
    - В `LodPyramidPropagator`: расширить `clearStaleParentSkyQuadrants` с `LOD1..4` до `LOD1..MAX_LEVEL` (как указано в javadoc), передавать динамический `seaLevel` вместо `63` (`L159, L434`), и устранить рассинхрон порядка записи `child -> parent` (проверять `revision` или держать порядок обновления).
    - В `LodWorldPyramid.tryLoadColumnFromDisk` (`L858-L878`): при слиянии грубых секций с диска переносить также `skyLight`/`blockLight`.

---

## Фаза 4 (P1/P2). Клиент, UI, команды и профайлер

- [x] (9d493f0) **4.1. Исправить `/seedlod seed`, защиту `DiagnosticOverlayRenderer` и F5-raycast**
  - **Файлы:** `src/main/java/dev/seedgenlod/client/commands/SeedlodClientCommands.java`, `src/main/java/dev/seedgenlod/client/ui/DiagnosticOverlayRenderer.java`
  - **Как исправить:**
    - В `/seedlod seed <value>` и `clear`: выполнять полную переинициализацию сессии (сброс `seedgenManager`, `lodRenderer.clearWorld()`, `lodPyramid.clear()`, обновление `expectedContentStamp` с новым сидом); при `key == null` в `clear` возвращать ошибку (`0`). Заменить магические `0xD4` и `24` на `LodSection.TAG_PARTIAL` и `BakedQuadTemplate.INTS_PER_PACKED_MODEL_QUAD`.
    - В `DiagnosticOverlayRenderer.onDebugText`: `if (!Config.SPEC.isLoaded() || !Config.DEBUG_F3_OVERLAY.get()) return;`.
    - В обоих файлах использовать направление камеры (`camera.getLookVector()`) вместо `mc.player.getViewVector(1.0f)`.

- [x] (ee934c2) **4.2. Исправить двойной подсчёт `CpuPhase.SHADOW` и синхронизацию в `SeedlodPerfLogger`**
  - **Файлы:** `src/main/java/dev/seedgenlod/client/ui/SeedlodPerfLogger.java`, `src/main/java/dev/seedgenlod/render/vanilla/LodRenderer.java`
  - **Как исправить:** не суммировать `SHADOW` поверх `TOTAL`, когда `SHADOW` измерялся внутри интервала `TOTAL` (либо вычитать вложенное время, либо фиксировать фазы без перекрытия); синхронизировать `sampleGcDelta()` в `setPeriodicLogging`; в `/seedlod perf` использовать кэшированное асинхронное значение CPU, чтобы не блокировать render-поток.

- [x] (e098e6f) **4.3. Исправить валидацию, `DoubleSlider` и вкладку Server в `SeedgenConfigScreen`**
  - **Файлы:** `src/main/java/dev/seedgenlod/client/ui/SeedgenConfigScreen.java`
  - **Как исправить:**
    - Вкладку Server разрешать редактировать только в одиночной игре / с правами оператора (и пометить серверные опции как experimental/preview до реализации сетевого протокола).
    - Отслеживать состояние невалидного `EditBox` и блокировать кнопку `Done` (или не применять невалидное поле) вместо тихого сохранения старого префикса.
    - В `DoubleSlider` округлять через `BigDecimal` / `Math.round(val * scale) / scale` без IEEE-754 хвостов.
    - При изменении `RENDER_SMALL_PLANTS` вызывать `ClientVisualBake.invalidate()`.
    - Пересоздавать `HeaderAndFooterLayout` в `init()`, чтобы при повторном вызове не дублировались кнопки в футере.

---

## Фаза 5 (P2). Устранение хардкод-лимитов (Правило 11 `GEMINI.md`)

Выполнять строго по 1–2 файла на коммит, пробрасывая фактические `minBuildY`, `maxBuildY`, `seaLevel` и `renderDistance` из уровня/конфига:

- [ ] **5.1a. Динамический `minSectionY` в `AutonomousWorldGenEngine` и `VoxelRegionContext`**
  - Заменить `SECTION_SY_MIN = -4` на вычисляемый `minSy = SectionPos.blockToSectionCoord(minBuildY)`.
- [ ] **5.1b. Динамический `minSectionY` в `DetailLodChunkGenerator` и `Lod1ExactFeatureOverlay`**
  - Убрать все зашитые `-4`, заменить на `minSy` из генератора/уровня.
- [ ] **5.1c. Динамический `minFloorVY` в `CoarseLodColumnGenerator` и `CoarseCaveCarver`**
  - Заменить `-48`, `-60` и `-4` на `Math.floorDiv(terrain.getMinY(), scaleY)`.
- [ ] **5.1d. Динамический `minSy` и границы в `LodColumnIngestor` и `NoiseGraphCompiler`**
  - Убрать `sy < -4` в `LodColumnIngestor`, убрать проверку `y == 320` и `wy < -54` в `NoiseGraphCompiler` (использовать `maxY` и `lavaLevel`/конфигурацию шума).
- [ ] **5.2a. Динамические границы Y и дальности в `LodQuadTree` и `GazeFocusTracker`**
  - Убрать хардкод `-64..128`, `rootSpan <= 8`, `8192.0`, `ry < -64.0`, `[-60.0, 256.0]`; вычислять из `pyramid.getMinWorldY()/getMaxWorldY()` и `Config.LOD_DISTANCE_CHUNKS`.
- [ ] **5.2b. Динамический `dhOriginY` в `DhCompatPipeline` и расширение `VanillaChunkCoverage`**
  - Вычислять `dhOriginY` из `level.getMinBuildHeight()`; заменить `out256[colIdx] > -1500.0f` в `LodWorldPyramid` на `!= Float.NEGATIVE_INFINITY`; проработать расширение `VanillaChunkCoverage` (или динамический размер сетки для `renderDistance >= 32`).
- [ ] **5.3. Устойчивость `DecorationFeatureSequence` и решение по `ReTerraForgedCompat`**
  - В `DecorationFeatureSequence` банить `PlacedFeature` только после серии последовательных ошибок (например, `>= 3`), а не после первого сбоя.
  - Согласовать с владельцем `ReTerraForgedCompat.erodeChunk()`: либо подключить его в `DetailLodChunkGenerator`/`SeedTerrainGenerator`, либо удалить мёртвый код.

---

## Фаза 6 (P3). Очистка мёртвого кода, тесты и синхронизация документации

- [ ] **6.1a. Удалить подтверждённый мёртвый код в `visual/`, `client/`, `render/common/` и `build.gradle`**
  - Удалить `visual/BlockColorResolver.java`, `ClientLifecycleHandler.onRenderFog` (перекрыт `FogRendererMixin`), `LodGpuArena.FreeQuadBlock`, устаревшие неиспользуемые импорты (`DepthRangeMath`, `LodViewMath`, `AutonomousWorldGenEngine`, дубликаты в `GameRendererDepthMixin` и `IrisCameraUniformsMixin`), неиспользуемый `compileOnly` jar Sodium в `build.gradle`.
  - *(Не трогать `DirtyChunkRefreshQueue.VANILLA_INSTANCE` и `CreateTrackCompat.extractTrackVoxels` без отдельной проверки в игре из `NOTES_FOR_OWNER.md`.)*
- [ ] **6.1b. Почистить неиспользуемые uniform/буферы в шейдерах**
  - Удалить мёртвые объявления в `lod.frag` (`u_ZoomScale`, `u_VanillaLoadedMask`), `cull.comp` (`u_VanillaLoadedMask`), `expand_dh_cross.comp` (`SubBoxBuffer`), `expand_dh_terrain.comp` (неиспользуемые helper-функции), `expand_iris_terrain.comp` (`u_VanillaLoadedMask` и недостижимую ветку `L496-L515`).
- [ ] **6.2. Привести в порядок набор юнит-тестов (`src/test/java/dev/seedgenlod/`)**
  - Закрывать все `new LodWorldPyramid()` через `try-with-resources` в `LodMesherVerificationTest` и `LodPyramidAndQueueTest` (9 мест).
  - Добавить `@AfterEach` сброс глобального состояния в `GlslPatchVerificationTest` (`IrisSodiumShadowPatcher`, `ShadowResources`) и `ShaderResourcesVerificationTest` (`SeedgenDhCompatBridge`).
  - Убрать дублирующиеся неиспользуемые импорты (65 строк в каждом из 6 тест-файлов).
  - Усилить `commonEntrypointHasZeroClientClassReferences` (проверять типы параметров и транзитивные ссылки).
- [ ] **6.3. Финальная синхронизация документации**
  - Обновить `GEMINI.md` (правило 10: заменить ссылку на несуществующий `RESTRUCTURE_PLAN.md` на `FIX_PLAN.md`), актуализировать `NOTES_FOR_OWNER.md` (убрать решённый пункт про `ARCHITECTURE_REFERENCE.md` и устаревшее упоминание `SeedgenLodClient`), перепроверить `ARCHITECTURE_REFERENCE.md` и сделать контрольный прогон `.\gradlew.bat clean test deployToMods --no-daemon`.

