package dev.seedgenlod.visual.client;

import dev.seedgenlod.visual.BlockPalette;
import dev.seedgenlod.visual.BakedQuadTemplate;
import dev.seedgenlod.visual.BlockVisualResolver;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.BlockModelShaper;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.client.model.data.ModelData;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Client-only lazy Baker for exact BakedModel geometry in LOD0.
 * ensureBaked() must run on the client/render thread; get() is lock-free and safe on mesher threads.
 */
public final class BakedModelQuadCache {
    private static final int I_STRIDE = 8; // DefaultVertexFormat.BLOCK: 8 ints/vertex

    private final ConcurrentHashMap<Integer, BakedQuadTemplate> byBlockId = new ConcurrentHashMap<>();

    public void clear() {
        byBlockId.clear();
    }

    @Nullable
    public BakedQuadTemplate get(int blockId) {
        if (blockId <= 0) {
            return null;
        }
        return byBlockId.get(blockId);
    }

    /**
     * Extracts immutable BakedQuadTemplate for blockId on the client thread if not yet cached.
     */
    public BakedQuadTemplate ensureBaked(int blockId, BlockPalette palette) {
        if (blockId <= 0 || palette == null) {
            return null;
        }
        BakedQuadTemplate cached = byBlockId.get(blockId);
        if (cached != null) {
            return cached;
        }

        BlockState state = palette.toBlockState(blockId);
        if (state == null || state.isAir() || !BlockPalette.usesCustomModel(state)) {
            byBlockId.putIfAbsent(blockId, BakedQuadTemplate.EMPTY_SKIP_SUBBOX);
            return BakedQuadTemplate.EMPTY_SKIP_SUBBOX;
        }
        if (state.getRenderShape() == RenderShape.INVISIBLE) {
            byBlockId.putIfAbsent(blockId, BakedQuadTemplate.EMPTY_SKIP_SUBBOX);
            return BakedQuadTemplate.EMPTY_SKIP_SUBBOX;
        }

        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.getBlockRenderer() == null) {
            return null;
        }

        BlockModelShaper shaper = mc.getBlockRenderer().getBlockModelShaper();
        BakedModel model = shaper.getBlockModel(state);
        if (model == null) {
            byBlockId.putIfAbsent(blockId, BakedQuadTemplate.EMPTY_KEEP_SUBBOX);
            return BakedQuadTemplate.EMPTY_KEEP_SUBBOX;
        }

        // Key strictly by blockId (unique BlockState) because MultiPartBakedModel shares one instance across all fence/wall/pane variants
        BakedQuadTemplate built = extractFromModel(model, state);
        byBlockId.putIfAbsent(blockId, built);
        return built;
    }

    public static BakedQuadTemplate extractFromModel(BakedModel model, BlockState state) {
        if (model.isCustomRenderer() || state.getRenderShape() == RenderShape.ENTITYBLOCK_ANIMATED) {
            return BakedQuadTemplate.EMPTY_KEEP_SUBBOX;
        }

        RandomSource rand = RandomSource.create(42L);
        List<BakedQuad> quads = new ArrayList<>(16);
        List<Byte> cullFaceList = new ArrayList<>(16);

        collectQuadsWithFallback(model, state, rand, quads, cullFaceList);

        if (quads.isEmpty()) {
            // RenderShape.MODEL with zero quads (e.g. create:track[shape=none]) is genuinely invisible
            return BakedQuadTemplate.EMPTY_SKIP_SUBBOX;
        }

        int n = quads.size();
        float[] coords = new float[n * BakedQuadTemplate.FLOATS_PER_QUAD];
        byte[] cullFaces = new byte[n];
        byte[] shades = new byte[n];
        byte[] tinted = new byte[n];
        int valid = 0;

        for (int qIdx = 0; qIdx < n; qIdx++) {
            BakedQuad q = quads.get(qIdx);
            int[] v = q.getVertices();
            if (v == null || v.length < 4 * I_STRIDE) {
                continue;
            }
            int base = valid * BakedQuadTemplate.FLOATS_PER_QUAD;
            float x0 = Float.intBitsToFloat(v[0]);
            float y0 = Float.intBitsToFloat(v[1]);
            float z0 = Float.intBitsToFloat(v[2]);
            float u0 = Float.intBitsToFloat(v[4]);
            float tv0 = Float.intBitsToFloat(v[5]);

            float x1 = Float.intBitsToFloat(v[I_STRIDE]);
            float y1 = Float.intBitsToFloat(v[I_STRIDE + 1]);
            float z1 = Float.intBitsToFloat(v[I_STRIDE + 2]);
            float u1 = Float.intBitsToFloat(v[I_STRIDE + 4]);
            float tv1 = Float.intBitsToFloat(v[I_STRIDE + 5]);

            float x2 = Float.intBitsToFloat(v[2 * I_STRIDE]);
            float y2 = Float.intBitsToFloat(v[2 * I_STRIDE + 1]);
            float z2 = Float.intBitsToFloat(v[2 * I_STRIDE + 2]);
            float u2 = Float.intBitsToFloat(v[2 * I_STRIDE + 4]);
            float tv2 = Float.intBitsToFloat(v[2 * I_STRIDE + 5]);

            float x3 = Float.intBitsToFloat(v[3 * I_STRIDE]);
            float y3 = Float.intBitsToFloat(v[3 * I_STRIDE + 1]);
            float z3 = Float.intBitsToFloat(v[3 * I_STRIDE + 2]);
            float u3 = Float.intBitsToFloat(v[3 * I_STRIDE + 4]);
            float tv3 = Float.intBitsToFloat(v[3 * I_STRIDE + 5]);

            coords[base] = x0; coords[base + 1] = y0; coords[base + 2] = z0; coords[base + 3] = u0; coords[base + 4] = tv0;
            coords[base + 5] = x1; coords[base + 6] = y1; coords[base + 7] = z1; coords[base + 8] = u1; coords[base + 9] = tv1;
            coords[base + 10] = x2; coords[base + 11] = y2; coords[base + 12] = z2; coords[base + 13] = u2; coords[base + 14] = tv2;
            coords[base + 15] = x3; coords[base + 16] = y3; coords[base + 17] = z3; coords[base + 18] = u3; coords[base + 19] = tv3;

            cullFaces[valid] = cullFaceList.get(qIdx);
            tinted[valid] = (byte) (q.isTinted() ? 1 : 0);

            float shade = 1.0f;
            if (q.isShade()) {
                float ax = x1 - x0, ay = y1 - y0, az = z1 - z0;
                float bx = x2 - x0, by = y2 - y0, bz = z2 - z0;
                float nx = ay * bz - az * by;
                float ny = az * bx - ax * bz;
                float nz = ax * by - ay * bx;
                float lenSq = nx * nx + ny * ny + nz * nz;
                if (lenSq < 1e-10f) {
                    bx = x3 - x0; by = y3 - y0; bz = z3 - z0;
                    nx = ay * bz - az * by;
                    ny = az * bx - ax * bz;
                    nz = ax * by - ay * bx;
                    lenSq = nx * nx + ny * ny + nz * nz;
                }
                if (lenSq < 1e-10f && q.getDirection() != null) {
                    nx = q.getDirection().getStepX();
                    ny = q.getDirection().getStepY();
                    nz = q.getDirection().getStepZ();
                }
                shade = BakedQuadTemplate.computeDirectionalShade(nx, ny, nz);
            }
            shades[valid] = (byte) Math.max(1, Math.min(255, Math.round(shade * 255.0f)));
            valid++;
        }

        if (valid == 0) {
            return BakedQuadTemplate.EMPTY_KEEP_SUBBOX;
        }
        if (valid < n) {
            coords = java.util.Arrays.copyOf(coords, valid * BakedQuadTemplate.FLOATS_PER_QUAD);
            cullFaces = java.util.Arrays.copyOf(cullFaces, valid);
            shades = java.util.Arrays.copyOf(shades, valid);
            tinted = java.util.Arrays.copyOf(tinted, valid);
        }
        return new BakedQuadTemplate(coords, cullFaces, shades, tinted, true);
    }

    private static void collectQuadsWithFallback(
            BakedModel model,
            BlockState state,
            RandomSource rand,
            List<BakedQuad> quads,
            List<Byte> cullFaceList
    ) {
        try {
            for (Direction dir : Direction.values()) {
                addValidQuads(model.getQuads(state, dir, rand), mapDirectionToFace(dir), quads, cullFaceList);
            }
            addValidQuads(model.getQuads(state, null, rand), (byte) -1, quads, cullFaceList);
            if (quads.isEmpty()) {
                for (Direction dir : Direction.values()) {
                    addValidQuads(model.getQuads(state, dir, rand, ModelData.EMPTY, null), mapDirectionToFace(dir), quads, cullFaceList);
                }
                addValidQuads(model.getQuads(state, null, rand, ModelData.EMPTY, null), (byte) -1, quads, cullFaceList);
            }
            if (quads.isEmpty()) {
                RenderType cutout = RenderType.cutoutMipped();
                for (Direction dir : Direction.values()) {
                    addValidQuads(model.getQuads(state, dir, rand, ModelData.EMPTY, cutout), mapDirectionToFace(dir), quads, cullFaceList);
                }
                addValidQuads(model.getQuads(state, null, rand, ModelData.EMPTY, cutout), (byte) -1, quads, cullFaceList);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void addValidQuads(
            @Nullable List<BakedQuad> src,
            byte face,
            List<BakedQuad> quads,
            List<Byte> cullFaceList
    ) {
        if (src == null || src.isEmpty()) {
            return;
        }
        for (BakedQuad q : src) {
            if (q != null && !BlockVisualResolver.isMissingSprite(q.getSprite())) {
                quads.add(q);
                cullFaceList.add(face);
            }
        }
    }

    public static byte mapDirectionToFace(Direction dir) {
        return switch (dir) {
            case EAST -> 0;
            case WEST -> 1;
            case UP -> 2;
            case DOWN -> 3;
            case SOUTH -> 4;
            case NORTH -> 5;
        };
    }
}

