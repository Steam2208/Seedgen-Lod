# Подробный разбор архитектуры Seedgen и Voxy

Документ составлен на основе:
1. **Прямого анализа исходного кода Seedgen** (`lyuwenhan/minecraft-java-edition-mods`, лицензия MIT: `SeedgenGenerationService.java`, `SeedgenWorldgenRules.java`, `WorldgenSeedContext.java`, `VoxyChunkReceiver.java`).
2. **Анализа точек интеграции с Voxy**, видимых через `VoxyChunkReceiver.java` (`WorldEngine`, `WorldSection`, `VoxelizedSection`, `WorldConversionFactory`, `WorldUpdater`, `Mapper`), а также общих публичных архитектурных принципов GPU-driven LOD-рендеринга.

---

## Часть 1. Как устроен Seedgen (генератор мира на клиенте)

Главная задача Seedgen — **быстро сгенерировать правдоподобную поверхность мира (включая деревья, биомы и наземные структуры) по известному сиду на стороне клиента**, не нагружая сервер и не записывая регионы `.mca` на диск.

### 1.1. Упрощение правил генерации (`SeedgenWorldgenRules`)
Вместо того чтобы считать 100% ванильной генерации (большая часть которой уходит на невидимые под землёй пещеры, руды и лавовые озёра), `SeedgenWorldgenRules.simplifyGenerator(...)` модифицирует `NoiseGeneratorSettings` на лету:
- **Вырезание 3D-пещер из `NoiseRouter` (`withoutNoiseCaves`):**
  Плотности шума, отвечающие за пещеры, заменяются на заглушку/константу, поэтому `fillFromNoise` тратит время только на рельеф поверхности, океаны и наземные формы.
- **Очистка `MaterialRules` (`stripUndergroundMaterialRules`):**
  Убираются сложные подземные правила смены пород, остаётся только поверхность + фиксированный слой бедрока и дипслейта.
- **Отключение подземных `PlacedFeature` и `Feature`:**
  Через чёрные списки (`DISABLED_CAVE_FEATURES`, `DISABLED_PLACED_FEATURES`) и миксины (`PlacedFeatureMixin`, `UndergroundFeatureMixin`, `FossilFeatureMixin`, `MonsterRoomFeatureMixin`) отключаются:
  - руды, жеоды, сокровищницы, ископаемые останки,
  - подземные озёра лавы/воды и источники,
  - растительность пышных пещер (спороцветы, светящиеся лианы, мох).
  При этом **наземные деревья, кусты и поверхностные структуры остаются** и генерируются штатно.

### 1.2. Подмена `ServerLevel` без настоящего сервера (`WorldgenSeedContext` + Mixin'ы)
Ванильный `ChunkPyramid` / `ChunkStatusTasks` требует `ServerLevel` (которого нет на клиенте в мультиплеере). Seedgen решает это двумя механизмами:
1. **`ThreadLocal`-контекст (`WorldgenSeedContext`):**
   Каждый рабочий поток хранит свои `SEED`, `StructureTemplateManager` и `ChunkGenerator`.
2. **Виртуальные заглушки и миксины:**
   - Создаётся `vanillaWorldgenRegistries` через `RegistryLayer.createRegistryAccess()` + `RegistryDataLoader.load(...)` из ресурсов ванильного пака.
   - `VirtualStructureState` и пачка миксинов (`ChunkGeneratorStructureStateMixin`, `StructureTemplateManagerMixin`, `NoiseBasedChunkGeneratorMixin`, `ProtoChunkMixin` и др.) перехватывают вызовы, которые в ванилле лезут в `ServerLevel`, и подставляют данные из `WorldgenSeedContext` или пустые заглушки (например, отключают спавн сущностей внутри структур).

### 1.3. Пайплайн генерации и отдачи (`SeedgenGenerationService`)
- **Многопоточность:** пул `ThreadPoolExecutor` до 32 потоков.
- **Цели генерации (`GenerationTarget`):**
  - вокруг игрока (`PlayerGenerationTargetProvider`),
  - вокруг камеры фрикама (`FreecamGenerationTargetProvider`),
  - вокруг центра открытой карты мира (`XaeroWorldMapGenerationTargetProvider`, `JourneyMapGenerationTargetProvider`).
- **Порядок работы:**
  1. Проверка через `receiver.hasData(...)`, нет ли уже данных для этого чанка в Voxy (чтобы не перезаписывать и не делать лишнюю работу).
  2. Прогон упрощённой пирамиды статусов (`ChunkPyramid`) с формированием `ProtoChunk` (биомы, рельеф, поверхность, **деревья/фичи**).
  3. Передача `ProtoChunk` + `LevelLightEngine` в `VoxyChunkReceiver.receive(...)`.
  4. **Немедленное удаление `ProtoChunk` из памяти** — Seedgen не хранит чанки у себя.

---

## Часть 2. Как устроен Voxy (хранение и GPU-рендеринг LOD)

По вызовам из `VoxyChunkReceiver.java` и публичной архитектуре Voxy видно, как устроена его внутренняя «магия».

### 2.1. Входной буфер и секции `32×32×32` (`WorldEngine`, `VoxelizedSection`)
- В `VoxyChunkReceiver.receive(ProtoChunk, LevelLightEngine)` видно, что Voxy не хранит ванильные `BlockState` напрямую.
- Через `Mapper` каждая комбинация `(BlockState, Biome, Light)` преобразуется в **компактный числовой ID (mapping)** — 64-битное значение, упакованное в массив.
- Внутренняя единица мира в Voxy (`WorldSection`) имеет размер **`32×32×32` вокселя** (это видно в `VoxyChunkReceiver.hasData`: `chunkX >> 1`, `sectionY >> 1`, `chunkZ >> 1`, смещение `(startY + y) << 10 | (startZ + z) << 5 | startX` — ровно `32 × 32 × 32 = 32768`).
- `WorldConversionFactory.convert(...)` переводит чанк-секцию `16×16×16` в `VoxelizedSection`, а `WorldUpdater` вставляет её в `WorldEngine`.

### 2.2. Иерархия LOD и Мип-генерация (`WorldVoxilizedSectionMipper`)
- В `WorldEngine` хранится октри/пирамида уровней детализации (`level = 0, 1, 2, 3, 4...`).
- Когда обновляется секция уровня `0` (`1×1×1` блок на воксель), специальный миппер (`WorldVoxilizedSectionMipper`) **асинхронно обновляет родительские уровни** (`2×2×2`, `4×4×4`, `8×8×8`, `16×16×16`), выбирая репрезентативный блок и сохраняя цвет/свет.
- **Хранение на диске и выгрузка из RAM:**
  Секции сжимаются и сохраняются в собственную высокоскоростную базу/кэш на диске, а в RAM держатся только горячие секции. За счёт этого Java Heap не раздувается на сотни мегабайт/гигабайт при дистанциях в тысячи чанков.

### 2.3. Почему у Voxy каждый блок выглядит «как блок», а не цветной меш
В отличие от простых цветных кубов (как в ранних версиях DH), Voxy сохраняет **идентификатор типа блока и грани**:
- На близких и средних LOD-уровнях в фрагментном шейдере/мешере используется **текстурный атлас / запечённые цвета граней** с учётом света неба (`skyLight`) и факелов (`blockLight`) — именно эти 4+4 бита света `((block << 4) | sky)` передаются в `WorldConversionFactory.convert(...)`.
- При объединении соседних одинаковых граней (Greedy Meshing) UV-координаты тайлятся по размеру прямоугольника (`fract(uv)`), благодаря чему даже объединённый квад `16×16` выглядит как `256` отдельных текстурированных блоков.

### 2.4. GPU-Driven рендеринг (почему CPU отдыхает на 28 000 чанках)
*Архитектурный принцип:*
1. **Единые буферы в VRAM (SSBO / VBO-арена):** все меши секций лежат в видеопамяти едиными большими буферами, без тысяч мелких `glBindBuffer` на каждую секцию.
2. **Отсечение на видеокарте (Compute Shader Frustum + Hi-Z Occlusion Culling):**
   Вместо того чтобы на CPU в цикле проверять десятки тысяч секций, видеокарта сама в Compute Shader проверяет видимость секций (в том числе отсекает то, что закрыто горами спереди — *Occlusion Culling*!) и формирует буфер команд рисования.
3. **Multi-Draw Indirect (`glMultiDrawElementsIndirect` / `Count`):**
   CPU отправляет буквально один-два вызова рисования на весь горизонт, а видеокарта сама рисует все видимые LOD-секции.

---

## Часть 3. Как мы можем перенести лучшие идеи Seedgen + Voxy в наш мод (`seedgenlod`)

1. **Настоящие деревья и структуры без тормозов:**
   Вместо тяжёлых `fillFromNoise` на все 384 блока можно:
   - либо использовать подход `SeedgenWorldgenRules` (убрать 3D-пещеры из `NoiseRouter`) только для ближних колец `lod0` (`0..20` чанков), чтобы там работали реальные ванильные деревья и постройки,
   - а для дальних колец (`lod1..lod4`) оставить наш сверхбыстрый `generateFastLodColumn` с процедурными деревьями.
2. **Освещение и текстуры:**
   Как и в Voxy, добавить базовое затенение по высоте/окружению (AO) и правильные боковые/верхние текстуры блоков (например, для `grass_block` — `grass_block_top` сверху и `grass_block_side` / `dirt` сбоку).
3. **Выгрузка холодных секций из RAM:**
   Выгружать неиспользуемые секции `lod0` из `ConcurrentHashMap` в наш LZ4-кэш `.slod` на диске, чтобы при долгих полётах оперативная память не росла бесконечно.

