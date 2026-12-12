# Карта зависимостей рендера (шаг 9a)

Снимок на коммите после шага 8. Код не менялся. Цель: понять швы для шагов 9b–9e.

## Участники
`LodRenderer` (vanilla, оркестратор кадра) · `IrisLodRenderer` (Iris G-buffer + вода + DH-путь + тень реальных чанков) · `SeedgenDhCompatBridge` (DH-мост) · `IrisSodiumShadowPatcher` (патч GLSL + состояние кадра теней) · `IrisCompat` (reflection в Iris) · `TerrainSunShadowClipmap` (клипмап теней) · миксины.

## Вызовы между классами (A → B: что вызывает, ×раз)
| A → B | Что именно |
|---|---|
| `LodRenderer → IrisLodRenderer` | `setUniversalGbufferActiveThisFrame` ×5, `wasFrameRenderedViaDh` ×3, `prepareAndRenderOpaque`, `renderTranslucentWater`, `renderRealChunkSunShadowOverlay`, `renderDhShadowPassFromArena` |
| `LodRenderer → IrisSodiumShadowPatcher` | `clearFrameState` ×4, `updateFrameState`, `isSodiumHookActive` |
| `LodRenderer → IrisCompat` | `isShaderPackInUse` ×2, `isRenderingShadowPass`, `isUniversalGbufferSupported`, `getActiveTaaRenderScale` |
| `LodRenderer → SeedgenDhCompatBridge` | `isActive`, `hasShadowProgram` |
| `LodRenderer → TerrainSunShadowClipmap` | `shouldRunSunShadows` ×2, константы `NEAR_SPAN`, `FAR_SPAN` |
| `IrisLodRenderer → SeedgenDhCompatBridge` | `isActive` ×4, `updateFrameMatrices`, `renderOpaquePass`, `renderWaterPass`, `renderShadowPassDirect`, `hasShadowProgram` (**DH-путь вызывается изнутри Iris-рендерера**) |
| `IrisLodRenderer → IrisCompat` | 13 разных вызовов (depth-текстуры Iris, терраин-шейдеры, формат вершин, id блок-сущностей, TAA) |
| `IrisLodRenderer → TerrainSunShadowClipmap` | `NEAR_SPAN`, `FAR_SPAN` ×3 |
| `SeedgenDhCompatBridge → IrisCompat` | `areShadersConfiguredAndPresent` |
| `IrisSodiumShadowPatcher → IrisCompat` | `getActiveTaaRenderScale` |
| `IrisSodiumShadowPatcher → TerrainSunShadowClipmap` | `NEAR_SPAN`, `FAR_SPAN` (значения по умолчанию) |
| `IrisCompat → IrisSodiumShadowPatcher` | `resetPipelineHooks` (**цикл Iris-классов**) |
| `TerrainSunShadowClipmap → IrisCompat` | `getSunPathRotation` (**тень зависит от Iris**) |

Миксины вызывают: `IrisCameraUniformsMixin → IrisLodRenderer.computeEffectiveIrisFarBlocks` (чистая математика, но лежит в Iris-рендерере); `IrisShadowRendererMixin → LodRenderer.getActiveInstance` + `SeedgenDhCompatBridge.renderShadowPassIfActive`; остальные миксины ходят в `IrisCompat`, `IrisSodiumShadowPatcher`, `SeedgenDhCompatBridge`.

## Скрытое статическое состояние (источник «чиню одно — ломается другое»)
| Где | Поля | Кто пишет → кто читает |
|---|---|---|
| `IrisLodRenderer` | `universalGbufferActiveThisFrame` | пишет `LodRenderer` (5 мест), читают миксины/статические хелперы (`shouldExtendShaderProjection`) |
| `IrisSodiumShadowPatcher` | `sodiumHookActive`, `sodiumShadowFragActive`, `compositeShadowHookActive`, `shadowEnabled`, `visNearTexId`, `visFarTexId`, `nearSpan`, `farSpan`, `taaRenderScale`, `caveFactor` | `LodRenderer.updateFrameState/clearFrameState` → читают GLSL-uniform-провайдеры (миксины Iris) = **ShadowResources де-факто** |
| `SeedgenDhCompatBridge` | ~50 полей: near/far планы, проекция, framebuffer-ы, depth-текстуры, шейдер-программы, reflection-методы, `lastOpaque*` | `IrisLodRenderer` и миксины DH |
| `IrisCompat` | ~40 полей reflection/кеша (Iris классы, TAA, shader pack options) | все Iris-классы |
| `LodRenderer` | `activeInstance` | читает `IrisShadowRendererMixin` |

## Швы, по которым резать
1. **Чистая математика в «грязных» классах.** `IrisLodRenderer`: `computeExtendedShaderDepthFar`, `computeCompressedMaxDist/StartDist`, `computeEffectiveIrisFarBlocks`, `computeNextBufferCapacity`, `reprojectLodDepthToVanilla`. `LodRenderer`: `computeAdaptiveLodNearPlane`, `computeFovRingScale`, `computeRingHalfExtents`, `isBoxOccludedByHiZSample`. Не зависят от GL и состояния → безопасно в `render/common/RenderMath`-классы (9b-1). Убирает зависимость миксина от Iris-рендерера и упрощает тесты.
2. **Константы теней** `NEAR_SPAN` / `FAR_SPAN` читают три чужих класса → отдельный `render/shadow/ShadowConstants` (9b-2).
3. **Флаг кадра** `universalGbufferActiveThisFrame` и **теневое состояние** в `IrisSodiumShadowPatcher` → один объект кадра (`FrameContext` / `ShadowResources`) (9b-3, 9c).
4. **DH-путь внутри `IrisLodRenderer`** (`isActive`×4, `renderOpaquePass`, …): выбор пайплайна должен происходить выше, в `PipelineSelector` (9d). Сейчас `LodRenderer` и `IrisLodRenderer` оба решают, кто рисует.
5. **Тень знает про Iris** (`TerrainSunShadowClipmap → IrisCompat.getSunPathRotation`): передавать угол через параметр/`FrameContext`, а не вызовом Iris (9c).
6. **Цикл `IrisCompat ↔ IrisSodiumShadowPatcher`** (`resetPipelineHooks`): разорвать выносом состояния в `ShadowResources` (9c/13).

## План подшагов 9b–9e (уточнённый)
- **9b-1** математика → `render/common` (RenderMath-классы). Риск низкий.
- **9b-2** `ShadowConstants`. Риск низкий.
- **9b-3** `FrameContext` вместо `universalGbufferActiveThisFrame`. Риск средний.
- **9c** `ShadowResources` вместо статического состояния в `IrisSodiumShadowPatcher`; `ShadowPipeline` (клипмап + overlay реальных чанков из `IrisLodRenderer`). Риск высокий (проверять с шейдерпаком).
- **9d** `LodRenderPipeline` + `PipelineSelector`, DH-ветка выносится из `IrisLodRenderer`. Риск высокий.
- **9e** разрезание `IrisLodRenderer` / `LodRenderer` на стадии. Риск высокий.
