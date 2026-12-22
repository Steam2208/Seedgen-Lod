# Заметки для владельца (что проверить / что возможно мусор)

Файл для человека, не для агентов. Здесь то, что нельзя решить по коду и нужно проверить в игре или решить вам.
Формат: **Класс** — наблюдение — что проверить — статус.
Агенты дописывают сюда новые находки в конец своего раздела, ничего не удаляя без вашего решения.

## Возможный мусор / устаревшее

### `DirtyChunkRefreshQueue.VANILLA_INSTANCE`
- **Класс:** `compat/common/DirtyChunkRefreshQueue` (экземпляр `VANILLA_INSTANCE`), использование в `client/SeedgenLodClient` (drain каждый тик + при сбросе) и `mixin/ClientLevelBlockUpdateMixin`.
- **Наблюдение:** `INSTANCE` обслуживает рельсовые моды (Railways Untold / Infinite Railways) — это живая функция. `VANILLA_INSTANCE` получает вообще любые блок-апдейты клиента и перезагружает соответствующие чанки в LOD. После перехода на octree возможно, что он дублирует работу `LodQuadTree`.
- **Проверить в игре:** отключить `VANILLA_INSTANCE` (убрать `markVanillaBlockChanged` в миксине и drain в клиенте) и посмотреть: обновляются ли лоды после ломания/ставки блоков рядом с границей прогруженных чанков; не остаются ли «дыры».
- **Не мусор точно:** `INSTANCE` (рельсы).
- **Статус:** не проверено.

### `ClientLevelBlockUpdateMixin` — смешанная ответственность
- **Класс:** `mixin/ClientLevelBlockUpdateMixin`.
- **Наблюдение:** одновременно пишет в ванильную очередь и в рельсовую (по `CompatFlags.hasAnyRailwayMod()`). Если `VANILLA_INSTANCE` окажется ненужной, миксин станет чисто рельсовым и переедет в `compat/railways/mixin`.
- **Статус:** ждёт решения по `VANILLA_INSTANCE`.

### `LodColumnIngestor.pendingTrackVoxels` и `CreateTrackCompat.extractTrackVoxels`
- **Класс:** `lod/LodColumnIngestor` (`pendingTrackVoxels`, `applyTrackVoxelsToChunk`), `compat/create/CreateTrackCompat` (`extractTrackVoxels`, `TrackVoxel`).
- **Наблюдение:** в `LodColumnIngestor` мапа `pendingTrackVoxels` только читается/удаляется (`remove`, `clear`), но нигде не заполняется (`put`), а `CreateTrackCompat.extractTrackVoxels(...)` никем из runtime-кода не вызывается — вместо воксельного пути для кривых путей Create сейчас используется `extractCurvedTrackData(...)` и `pendingCurveQuads`.
- **Проверить в игре:** если воксельный фоллбэк для путей Create больше не нужен и рельсы рисуются только через `extractCurvedTrackData` (квады) + обычные блоки, этот мёртвый код можно будет удалить позже (аккуратно скорректировав unit-тест `createTrackBezierRasterizerSpansThreeWideAcrossChunks` в `WorldgenVerificationTest`, если тест завязан только на старый API).
- **Статус:** не проверено.

## Нужно проверить, что работает

### `StreamsReflowingRunner`
- **Класс:** `compat/streamsreflowing/StreamsReflowingRunner`.
- **Наблюдение:** используется (создаётся в `worldgen/scheduling/SeedgenManager`, влияет на уровень воды рек в `AutonomousWorldGenEngine`), но гейтится по наличию мода `streamsreflowing`.
- **Проверить в игре:** с модом и без: реки на дальних лодах корректны, нет вылетов/ошибок в логе при отсутствии мода.
- **Статус:** не проверено.

### Запуск мода после переноса миксинов
- **Класс:** `compat/iris/mixin/*` (+`IrisMixinPlugin`), `compat/dh/mixin/*` (+`DhMixinPlugin`), `compat/railways/mixin/*`, `render/mixin/*`, `worldgen/mixin/*`, конфиги `seedgenlod.{iris,dh,railways,render,worldgen}.mixins.json`. Старый общий `SeedgenMixinPlugin` удалён — если плагин не подхватится, будет `ClassNotFoundException` в логе на старте.
- **Наблюдение:** сборка и тесты проходят; применение миксинов проверено владельцем при запуске (jar `e598e5a`) — поведение прежнее. Остаются непроверенными конфигурации без Iris / с настоящим DH, если они не тестировались.
- **Проверить в игре:** запуск (а) без Iris, (б) с Iris + шейдерпак, (в) с Iris + Sodium, (г) с настоящим Distant Horizons, (д) с Railways Untold. Искать в логе `Mixin apply failed`, `InvalidMixinException`.
- **Статус:** не проверено.

### Исправленный сквозной проход `AFTER_LEVEL` (шаг 9d-2)
- **Класс:** `render/vanilla/LodRenderer.onRenderLevelStage` (`AFTER_LEVEL`).
- **Наблюдение:** раньше, когда `AFTER_CUTOUT_BLOCKS` успешно рендерил через `DH` или `Iris + SodiumHook`, в `AFTER_LEVEL` не срабатывал `return`, и кадр повторно запускал ванильный fallback-проход поверх финальной картинки. После перевода на `PipelineSelector` при успешном `cutoutRenderedThisFrame` стадия `AFTER_LEVEL` всегда завершается (предварительно нарисовав `RealChunkSunShadowOverlay`, если он нужен).
- **Проверить в игре:** с Iris + Sodium и в DH-compat режиме проверить, что дальние LOD не пропали и нет регрессий на границе чанков.
- **Статус:** не проверено.

## Решения за вами

### `LICENSE`
- Локальный `LICENSE` отличается от версии на GitHub (3 строки). В коммиты не включён.
- **Нужно решить:** какую версию оставить.

### `ARCHITECTURE_REFERENCE.md`
- Описывает Seedgen/Voxy, а не текущую архитектуру. Предлагается заменить схемой пайплайнов (шаг 14 плана).
- **Обновление:** актуальная схема пайплайнов уже обновлена (`92bdd4f` + синхронизация после `FIX_PLAN.md`); запись можно убрать при ревизии заметок.

### `logs/` в корне проекта
- Добавлен в `.gitignore`. Папку можно удалить, если логи не нужны.

### Резервная копия `seedgen-lod-src-backup-20261212/`
- Лежит рядом с проектом (вне репозитория). После нескольких успешных запусков игры можно удалить.


### Резервная копия старого jar
- Перед деплоем после шага 8 старый `mods/seedgenlod-0.1.0.jar` сохранён в `minecraft/seedgen-lod-jar-backup/seedgenlod-0.1.0.before-restructure.jar` (вне репозитория). Если игра не стартует из-за рефакторинга, верни его в `mods/`.
- Сборка jar: `./gradlew build` (без `--offline`: нужен `zstd-jni` для jarJar). Результат: `build/libs/seedgenlod-0.1.0.jar`.

### `ReTerraForgedCompat.erodeChunk()` — мёртвый вызов в активном worldgen
- **Класс:** `compat/reterraforged/ReTerraForgedCompat` (`erodeChunk`), единственный caller — неиспользуемый `FastLodColumnGenerator.generateExactLod0Column`.
- **Нужно решить:** подключать эрозию ReTerraForged в активный `DetailLodChunkGenerator`/`SeedTerrainGenerator` или удалить как мёртвый код.

### `VanillaChunkCoverage` GPU-маска для `renderDistance >= 32`
- **Класс:** `lod/VanillaChunkCoverage` (CPU-сетка уже динамически расширяется для `renderDistance >= 32` в `f5124b9`), GPU-маска `u_VanillaChunkMask[128]` во всех шейдерах остаётся `64×64` (до радиуса 31 чанк).
- **Нужно решить:** если нужна полная GPU-маска для `renderDistance >= 32` (32..64+ чанков), запланировать отдельный шаг по переводу `u_VanillaChunkMask` / `u_VanillaLoadedMask` из `uniform uint[128]` в SSBO во всех шейдерах.
