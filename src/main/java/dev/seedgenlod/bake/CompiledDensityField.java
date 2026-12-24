package dev.seedgenlod.bake;

import net.minecraft.core.Holder;
import net.minecraft.util.CubicSpline;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * Pure DAG compiler for Minecraft {@link DensityFunction} graphs with:
 * <ul>
 *   <li>Reference-counted canonical DAG sharing via {@link IdentityHashMap}</li>
 *   <li>Y-independent ({@code isFlat}) subtree detection wrapped in zero-alloc {@code PerColumnNode}s</li>
 *   <li>2-slot inline MRU {@code RememberedNode} caching for shared multi-ref 3D nodes</li>
 *   <li>Zero-allocation interval bound propagation ({@link #boundOf} / {@link #evaluateVerticalSign})</li>
 * </ul>
 * Thread-safe: the compiled DAG is immutable and per-thread cache slots live in a compact flat
 * {@link ThreadLocal} {@code EvalState} indexed by integer slot IDs (no locks, no HashMap on hot path).
 */
public final class CompiledDensityField {
    private static final int MAX_DEPTH = 256;
    private static final int MAX_UNWRAP_STEPS = 64;

    // Reflection handles for package-private DensityFunctions inner record types in MC 1.21.1.
    // All lookups use public factory return types to avoid hardcoded class names where possible,
    // and degrade safely to null (LeafNode fallback) if unavailable.
    private static final ReflectionHandles HANDLES = ReflectionHandles.init();

    private final DensityFunction root;
    private final Node rootNode;
    private final IdentityHashMap<DensityFunction, Boolean> flatMemo;
    private final int totalNodeCount;
    private final int flatNodeCount;
    private final int rememberedNodeCount;
    private final ThreadLocal<EvalState> evalState;

    private CompiledDensityField(
            DensityFunction root,
            Node rootNode,
            IdentityHashMap<DensityFunction, Boolean> flatMemo,
            int totalNodeCount,
            int flatNodeCount,
            int rememberedNodeCount
    ) {
        this.root = root;
        this.rootNode = rootNode;
        this.flatMemo = flatMemo;
        this.totalNodeCount = totalNodeCount;
        this.flatNodeCount = flatNodeCount;
        this.rememberedNodeCount = rememberedNodeCount;
        this.evalState = ThreadLocal.withInitial(() -> new EvalState(flatNodeCount, rememberedNodeCount));
    }

    public static CompiledDensityField compile(DensityFunction root) {
        if (root == null) {
            throw new IllegalArgumentException("root DensityFunction must not be null");
        }
        CompilerState cs = new CompilerState();
        DensityFunction canonicalRoot = unwrapTransparent(root);
        cs.countRefs(canonicalRoot, 0);
        cs.computeFlat(canonicalRoot, 0);
        Node compiledRoot = cs.compileNode(canonicalRoot, 0);
        return new CompiledDensityField(
                root,
                compiledRoot,
                cs.flatMemo,
                cs.compiledNodes.size(),
                cs.nextFlatSlot,
                cs.nextRemSlot
        );
    }

    public DensityFunction getRoot() {
        return root;
    }

    public int getTotalNodeCount() {
        return totalNodeCount;
    }

    public int getFlatNodeCount() {
        return flatNodeCount;
    }

    public int getRememberedNodeCount() {
        return rememberedNodeCount;
    }

    public boolean isFlat(@Nullable DensityFunction fn) {
        if (fn == null) {
            return false;
        }
        DensityFunction canonical = unwrapTransparent(fn);
        Boolean cached = flatMemo.get(canonical);
        if (cached != null) {
            return cached;
        }
        return computeFlatStandalone(
                canonical,
                Collections.newSetFromMap(new IdentityHashMap<>()),
                new IdentityHashMap<>(),
                0
        );
    }

    public double compute(int x, int y, int z) {
        EvalState state = evalState.get();
        state.ctx.set(x, y, z);
        return rootNode.eval(state.ctx, state);
    }

    public double compute(DensityFunction.FunctionContext ctx) {
        return rootNode.eval(ctx, evalState.get());
    }

    /**
     * Propagates interval bounds across the compiled DAG for {@code y in [yMin, yMax]} at the
     * {@code (x, z)} given by {@code ctx}, storing the resulting conservative interval in {@code out}.
     */
    public Range boundOf(DensityFunction.FunctionContext ctx, int yMin, int yMax, Range out) {
        if (yMin > yMax) {
            int tmp = yMin;
            yMin = yMax;
            yMax = tmp;
        }
        EvalState state = evalState.get();
        rootNode.bound(ctx, yMin, yMax, out, state, 0);
        return out;
    }

    /**
     * Evaluates a conservative vertical sign for {@code y in [yMin, yMax]} at {@code (x, z)}:
     * <ul>
     *   <li>{@code +1}: definitely solid ({@code density > 0.0} for all {@code y} in range)</li>
     *   <li>{@code -1}: definitely air/fluid ({@code density <= 0.0} for all {@code y} in range)</li>
     *   <li>{@code  0}: mixed or unknown (caller must evaluate exact samples)</li>
     * </ul>
     */
    public int evaluateVerticalSign(int x, int yMin, int yMax, int z) {
        if (yMin > yMax) {
            int tmp = yMin;
            yMin = yMax;
            yMax = tmp;
        }
        EvalState state = evalState.get();
        state.ctx.set(x, yMin, z);
        Range range = state.boundStack[0];
        rootNode.bound(state.ctx, yMin, yMax, range, state, 1);
        return range.sign();
    }

    /**
     * Mutable closed interval {@code [lo, hi]} for zero-allocation bound propagation.
     */
    public static final class Range {
        public double lo;
        public double hi;

        public Range() {
        }

        public Range(double lo, double hi) {
            this.lo = lo;
            this.hi = hi;
        }

        public void set(double lo, double hi) {
            this.lo = lo;
            this.hi = hi;
        }

        public void setUnbounded() {
            this.lo = Double.NEGATIVE_INFINITY;
            this.hi = Double.POSITIVE_INFINITY;
        }

        public boolean isFinite() {
            return Double.isFinite(lo) && Double.isFinite(hi);
        }

        /**
         * Returns {@code +1} if strictly positive (solid), {@code -1} if non-positive (air),
         * or {@code 0} if straddling zero / NaN.
         */
        public int sign() {
            if (lo > 0.0) {
                return 1;
            }
            if (hi <= 0.0) {
                return -1;
            }
            return 0;
        }

        @Override
        public String toString() {
            return "[" + lo + ", " + hi + "]";
        }
    }

    // -------------------------------------------------------------------------
    // Thread-local flat evaluation state (zero allocations, zero locks)
    // -------------------------------------------------------------------------

    private static final class MutableCtx implements DensityFunction.FunctionContext {
        private int x;
        private int y;
        private int z;

        void set(int x, int y, int z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }

        @Override
        public int blockX() {
            return x;
        }

        @Override
        public int blockY() {
            return y;
        }

        @Override
        public int blockZ() {
            return z;
        }
    }

    private static final class EvalState {
        final MutableCtx ctx = new MutableCtx();

        final int[] flatX;
        final int[] flatZ;
        final boolean[] flatValid;
        final double[] flatVal;

        final int[] remX0;
        final int[] remY0;
        final int[] remZ0;
        final boolean[] remValid0;
        final double[] remVal0;

        final int[] remX1;
        final int[] remY1;
        final int[] remZ1;
        final boolean[] remValid1;
        final double[] remVal1;

        final Range[] boundStack;

        EvalState(int flatCount, int remCount) {
            this.flatX = new int[flatCount];
            this.flatZ = new int[flatCount];
            this.flatValid = new boolean[flatCount];
            this.flatVal = new double[flatCount];

            this.remX0 = new int[remCount];
            this.remY0 = new int[remCount];
            this.remZ0 = new int[remCount];
            this.remValid0 = new boolean[remCount];
            this.remVal0 = new double[remCount];

            this.remX1 = new int[remCount];
            this.remY1 = new int[remCount];
            this.remZ1 = new int[remCount];
            this.remValid1 = new boolean[remCount];
            this.remVal1 = new double[remCount];

            int stackLen = MAX_DEPTH + 16;
            this.boundStack = new Range[stackLen];
            for (int i = 0; i < stackLen; i++) {
                this.boundStack[i] = new Range();
            }
        }
    }

    // -------------------------------------------------------------------------
    // Compiled DAG nodes
    // -------------------------------------------------------------------------

    private interface Node {
        double eval(DensityFunction.FunctionContext ctx, EvalState state);

        void bound(DensityFunction.FunctionContext ctx, int yMin, int yMax, Range out, EvalState state, int sp);
    }

    private static final class ConstNode implements Node {
        final double value;

        ConstNode(double value) {
            this.value = value;
        }

        @Override
        public double eval(DensityFunction.FunctionContext ctx, EvalState state) {
            return value;
        }

        @Override
        public void bound(DensityFunction.FunctionContext ctx, int yMin, int yMax, Range out, EvalState state, int sp) {
            if (Double.isNaN(value)) {
                out.setUnbounded();
            } else {
                out.set(value, value);
            }
        }
    }

    private static final class PerColumnNode implements Node {
        final int slot;
        final Node inner;

        PerColumnNode(int slot, Node inner) {
            this.slot = slot;
            this.inner = inner;
        }

        @Override
        public double eval(DensityFunction.FunctionContext ctx, EvalState state) {
            int x = ctx.blockX();
            int z = ctx.blockZ();
            int s = this.slot;
            if (state.flatValid[s] && state.flatX[s] == x && state.flatZ[s] == z) {
                return state.flatVal[s];
            }
            double v = inner.eval(ctx, state);
            state.flatX[s] = x;
            state.flatZ[s] = z;
            state.flatVal[s] = v;
            state.flatValid[s] = true;
            return v;
        }

        @Override
        public void bound(DensityFunction.FunctionContext ctx, int yMin, int yMax, Range out, EvalState state, int sp) {
            double v = eval(ctx, state);
            if (Double.isNaN(v)) {
                out.setUnbounded();
            } else {
                out.set(v, v);
            }
        }
    }

    private static final class RememberedNode implements Node {
        final int slot;
        final Node inner;

        RememberedNode(int slot, Node inner) {
            this.slot = slot;
            this.inner = inner;
        }

        @Override
        public double eval(DensityFunction.FunctionContext ctx, EvalState state) {
            int x = ctx.blockX();
            int y = ctx.blockY();
            int z = ctx.blockZ();
            int s = this.slot;
            if (state.remValid0[s] && state.remX0[s] == x && state.remY0[s] == y && state.remZ0[s] == z) {
                return state.remVal0[s];
            }
            if (state.remValid1[s] && state.remX1[s] == x && state.remY1[s] == y && state.remZ1[s] == z) {
                double hit = state.remVal1[s];
                // Promote slot 1 -> slot 0 (MRU swap)
                int tx = state.remX0[s];
                int ty = state.remY0[s];
                int tz = state.remZ0[s];
                boolean tv = state.remValid0[s];
                double tval = state.remVal0[s];
                state.remX0[s] = x;
                state.remY0[s] = y;
                state.remZ0[s] = z;
                state.remValid0[s] = true;
                state.remVal0[s] = hit;
                state.remX1[s] = tx;
                state.remY1[s] = ty;
                state.remZ1[s] = tz;
                state.remValid1[s] = tv;
                state.remVal1[s] = tval;
                return hit;
            }
            double v = inner.eval(ctx, state);
            state.remX1[s] = state.remX0[s];
            state.remY1[s] = state.remY0[s];
            state.remZ1[s] = state.remZ0[s];
            state.remValid1[s] = state.remValid0[s];
            state.remVal1[s] = state.remVal0[s];
            state.remX0[s] = x;
            state.remY0[s] = y;
            state.remZ0[s] = z;
            state.remValid0[s] = true;
            state.remVal0[s] = v;
            return v;
        }

        @Override
        public void bound(DensityFunction.FunctionContext ctx, int yMin, int yMax, Range out, EvalState state, int sp) {
            inner.bound(ctx, yMin, yMax, out, state, sp);
        }
    }

    private static final class AddNode implements Node {
        final Node a;
        final Node b;

        AddNode(Node a, Node b) {
            this.a = a;
            this.b = b;
        }

        @Override
        public double eval(DensityFunction.FunctionContext ctx, EvalState state) {
            return a.eval(ctx, state) + b.eval(ctx, state);
        }

        @Override
        public void bound(DensityFunction.FunctionContext ctx, int yMin, int yMax, Range out, EvalState state, int sp) {
            if (sp >= state.boundStack.length) {
                out.setUnbounded();
                return;
            }
            Range tmp = state.boundStack[sp];
            a.bound(ctx, yMin, yMax, out, state, sp + 1);
            double aLo = out.lo;
            double aHi = out.hi;
            b.bound(ctx, yMin, yMax, tmp, state, sp + 1);
            double lo = aLo + tmp.lo;
            double hi = aHi + tmp.hi;
            if (Double.isNaN(lo) || Double.isNaN(hi)) {
                out.setUnbounded();
            } else {
                out.set(lo, hi);
            }
        }
    }

    private static final class AddConstNode implements Node {
        final Node a;
        final double c;

        AddConstNode(Node a, double c) {
            this.a = a;
            this.c = c;
        }

        @Override
        public double eval(DensityFunction.FunctionContext ctx, EvalState state) {
            return a.eval(ctx, state) + c;
        }

        @Override
        public void bound(DensityFunction.FunctionContext ctx, int yMin, int yMax, Range out, EvalState state, int sp) {
            a.bound(ctx, yMin, yMax, out, state, sp);
            double lo = out.lo + c;
            double hi = out.hi + c;
            if (Double.isNaN(lo) || Double.isNaN(hi)) {
                out.setUnbounded();
            } else {
                out.set(lo, hi);
            }
        }
    }

    private static final class MulNode implements Node {
        final Node a;
        final Node b;

        MulNode(Node a, Node b) {
            this.a = a;
            this.b = b;
        }

        @Override
        public double eval(DensityFunction.FunctionContext ctx, EvalState state) {
            double v1 = a.eval(ctx, state);
            // Matches DensityFunctions.Ap2.compute: short-circuits when argument1 == 0.0
            return v1 == 0.0 ? 0.0 : v1 * b.eval(ctx, state);
        }

        @Override
        public void bound(DensityFunction.FunctionContext ctx, int yMin, int yMax, Range out, EvalState state, int sp) {
            if (sp >= state.boundStack.length) {
                out.setUnbounded();
                return;
            }
            a.bound(ctx, yMin, yMax, out, state, sp + 1);
            double aLo = out.lo;
            double aHi = out.hi;
            if (aLo == 0.0 && aHi == 0.0) {
                out.set(0.0, 0.0);
                return;
            }
            Range tmp = state.boundStack[sp];
            b.bound(ctx, yMin, yMax, tmp, state, sp + 1);
            double bLo = tmp.lo;
            double bHi = tmp.hi;
            double p1 = aLo * bLo;
            double p2 = aLo * bHi;
            double p3 = aHi * bLo;
            double p4 = aHi * bHi;
            if (Double.isNaN(p1) || Double.isNaN(p2) || Double.isNaN(p3) || Double.isNaN(p4)) {
                out.setUnbounded();
            } else {
                out.set(
                        Math.min(Math.min(p1, p2), Math.min(p3, p4)),
                        Math.max(Math.max(p1, p2), Math.max(p3, p4))
                );
            }
        }
    }

    private static final class MulConstNode implements Node {
        final Node a;
        final double c;

        MulConstNode(Node a, double c) {
            this.a = a;
            this.c = c;
        }

        @Override
        public double eval(DensityFunction.FunctionContext ctx, EvalState state) {
            return a.eval(ctx, state) * c;
        }

        @Override
        public void bound(DensityFunction.FunctionContext ctx, int yMin, int yMax, Range out, EvalState state, int sp) {
            a.bound(ctx, yMin, yMax, out, state, sp);
            if (!Double.isFinite(out.lo) || !Double.isFinite(out.hi)) {
                if (c == 0.0 || !Double.isFinite(c)) {
                    out.setUnbounded();
                    return;
                }
            }
            if (c == 0.0) {
                out.set(0.0, 0.0);
            } else if (c > 0.0) {
                double lo = out.lo * c;
                double hi = out.hi * c;
                if (Double.isNaN(lo) || Double.isNaN(hi)) {
                    out.setUnbounded();
                } else {
                    out.set(lo, hi);
                }
            } else {
                double lo = out.hi * c;
                double hi = out.lo * c;
                if (Double.isNaN(lo) || Double.isNaN(hi)) {
                    out.setUnbounded();
                } else {
                    out.set(lo, hi);
                }
            }
        }
    }

    private static final class MinNode implements Node {
        final Node a;
        final Node b;
        final double bMinValue;

        MinNode(Node a, Node b, double bMinValue) {
            this.a = a;
            this.b = b;
            this.bMinValue = bMinValue;
        }

        @Override
        public double eval(DensityFunction.FunctionContext ctx, EvalState state) {
            double v1 = a.eval(ctx, state);
            return v1 < bMinValue ? v1 : Math.min(v1, b.eval(ctx, state));
        }

        @Override
        public void bound(DensityFunction.FunctionContext ctx, int yMin, int yMax, Range out, EvalState state, int sp) {
            if (sp >= state.boundStack.length) {
                out.setUnbounded();
                return;
            }
            Range tmp = state.boundStack[sp];
            a.bound(ctx, yMin, yMax, out, state, sp + 1);
            double aLo = out.lo;
            double aHi = out.hi;
            b.bound(ctx, yMin, yMax, tmp, state, sp + 1);
            if (Double.isNaN(aLo) || Double.isNaN(aHi) || Double.isNaN(tmp.lo) || Double.isNaN(tmp.hi)) {
                out.setUnbounded();
            } else {
                out.set(Math.min(aLo, tmp.lo), Math.min(aHi, tmp.hi));
            }
        }
    }

    private static final class MaxNode implements Node {
        final Node a;
        final Node b;
        final double bMaxValue;

        MaxNode(Node a, Node b, double bMaxValue) {
            this.a = a;
            this.b = b;
            this.bMaxValue = bMaxValue;
        }

        @Override
        public double eval(DensityFunction.FunctionContext ctx, EvalState state) {
            double v1 = a.eval(ctx, state);
            return v1 > bMaxValue ? v1 : Math.max(v1, b.eval(ctx, state));
        }

        @Override
        public void bound(DensityFunction.FunctionContext ctx, int yMin, int yMax, Range out, EvalState state, int sp) {
            if (sp >= state.boundStack.length) {
                out.setUnbounded();
                return;
            }
            Range tmp = state.boundStack[sp];
            a.bound(ctx, yMin, yMax, out, state, sp + 1);
            double aLo = out.lo;
            double aHi = out.hi;
            b.bound(ctx, yMin, yMax, tmp, state, sp + 1);
            if (Double.isNaN(aLo) || Double.isNaN(aHi) || Double.isNaN(tmp.lo) || Double.isNaN(tmp.hi)) {
                out.setUnbounded();
            } else {
                out.set(Math.max(aLo, tmp.lo), Math.max(aHi, tmp.hi));
            }
        }
    }

    private static final class ClampNode implements Node {
        final Node input;
        final double min;
        final double max;

        ClampNode(Node input, double min, double max) {
            this.input = input;
            this.min = min;
            this.max = max;
        }

        @Override
        public double eval(DensityFunction.FunctionContext ctx, EvalState state) {
            return Mth.clamp(input.eval(ctx, state), min, max);
        }

        @Override
        public void bound(DensityFunction.FunctionContext ctx, int yMin, int yMax, Range out, EvalState state, int sp) {
            input.bound(ctx, yMin, yMax, out, state, sp);
            if (Double.isNaN(out.lo) || Double.isNaN(out.hi)) {
                out.set(min, max);
            } else {
                out.set(Mth.clamp(out.lo, min, max), Mth.clamp(out.hi, min, max));
            }
        }
    }

    private enum MappedOp {
        ABS,
        SQUARE,
        CUBE,
        HALF_NEGATIVE,
        QUARTER_NEGATIVE,
        SQUEEZE;

        @Nullable
        static MappedOp fromEnumName(String name) {
            return switch (name) {
                case "ABS" -> ABS;
                case "SQUARE" -> SQUARE;
                case "CUBE" -> CUBE;
                case "HALF_NEGATIVE" -> HALF_NEGATIVE;
                case "QUARTER_NEGATIVE" -> QUARTER_NEGATIVE;
                case "SQUEEZE" -> SQUEEZE;
                default -> null;
            };
        }

        double apply(double v) {
            return switch (this) {
                case ABS -> Math.abs(v);
                case SQUARE -> v * v;
                case CUBE -> v * v * v;
                case HALF_NEGATIVE -> v > 0.0 ? v : v * 0.5;
                case QUARTER_NEGATIVE -> v > 0.0 ? v : v * 0.25;
                case SQUEEZE -> {
                    double c = Mth.clamp(v, -1.0, 1.0);
                    yield c / 2.0 - c * c * c / 24.0;
                }
            };
        }

        void applyBound(double lo, double hi, Range out) {
            if (Double.isNaN(lo) || Double.isNaN(hi)) {
                out.setUnbounded();
                return;
            }
            switch (this) {
                case ABS -> {
                    if (lo >= 0.0) {
                        out.set(lo, hi);
                    } else if (hi <= 0.0) {
                        out.set(-hi, -lo);
                    } else {
                        out.set(0.0, Math.max(-lo, hi));
                    }
                }
                case SQUARE -> {
                    if (lo >= 0.0) {
                        out.set(lo * lo, hi * hi);
                    } else if (hi <= 0.0) {
                        out.set(hi * hi, lo * lo);
                    } else {
                        out.set(0.0, Math.max(lo * lo, hi * hi));
                    }
                }
                case CUBE, HALF_NEGATIVE, QUARTER_NEGATIVE, SQUEEZE ->
                        out.set(apply(lo), apply(hi));
            }
        }
    }

    private static final class MappedNode implements Node {
        final Node input;
        final MappedOp op;

        MappedNode(Node input, MappedOp op) {
            this.input = input;
            this.op = op;
        }

        @Override
        public double eval(DensityFunction.FunctionContext ctx, EvalState state) {
            return op.apply(input.eval(ctx, state));
        }

        @Override
        public void bound(DensityFunction.FunctionContext ctx, int yMin, int yMax, Range out, EvalState state, int sp) {
            input.bound(ctx, yMin, yMax, out, state, sp);
            op.applyBound(out.lo, out.hi, out);
        }
    }

    private static final class YClampedGradientNode implements Node {
        final int fromY;
        final int toY;
        final double fromValue;
        final double toValue;

        YClampedGradientNode(int fromY, int toY, double fromValue, double toValue) {
            this.fromY = fromY;
            this.toY = toY;
            this.fromValue = fromValue;
            this.toValue = toValue;
        }

        @Override
        public double eval(DensityFunction.FunctionContext ctx, EvalState state) {
            return Mth.clampedMap((double) ctx.blockY(), (double) fromY, (double) toY, fromValue, toValue);
        }

        @Override
        public void bound(DensityFunction.FunctionContext ctx, int yMin, int yMax, Range out, EvalState state, int sp) {
            if (fromY < toY) {
                double v0 = Mth.clampedMap((double) yMin, (double) fromY, (double) toY, fromValue, toValue);
                double v1 = Mth.clampedMap((double) yMax, (double) fromY, (double) toY, fromValue, toValue);
                out.set(Math.min(v0, v1), Math.max(v0, v1));
            } else {
                out.set(Math.min(fromValue, toValue), Math.max(fromValue, toValue));
            }
        }
    }

    private static final class RangeChoiceNode implements Node {
        final Node input;
        final double minInclusive;
        final double maxExclusive;
        final Node whenInRange;
        final Node whenOutOfRange;

        RangeChoiceNode(Node input, double minInclusive, double maxExclusive, Node whenInRange, Node whenOutOfRange) {
            this.input = input;
            this.minInclusive = minInclusive;
            this.maxExclusive = maxExclusive;
            this.whenInRange = whenInRange;
            this.whenOutOfRange = whenOutOfRange;
        }

        @Override
        public double eval(DensityFunction.FunctionContext ctx, EvalState state) {
            double v = input.eval(ctx, state);
            return (v >= minInclusive && v < maxExclusive)
                    ? whenInRange.eval(ctx, state)
                    : whenOutOfRange.eval(ctx, state);
        }

        @Override
        public void bound(DensityFunction.FunctionContext ctx, int yMin, int yMax, Range out, EvalState state, int sp) {
            if (sp >= state.boundStack.length) {
                out.setUnbounded();
                return;
            }
            Range tmp = state.boundStack[sp];
            input.bound(ctx, yMin, yMax, tmp, state, sp + 1);
            if (!Double.isNaN(tmp.lo) && !Double.isNaN(tmp.hi)) {
                if (tmp.hi < minInclusive || tmp.lo >= maxExclusive) {
                    whenOutOfRange.bound(ctx, yMin, yMax, out, state, sp + 1);
                    return;
                }
                if (tmp.lo >= minInclusive && tmp.hi < maxExclusive) {
                    whenInRange.bound(ctx, yMin, yMax, out, state, sp + 1);
                    return;
                }
            }
            whenInRange.bound(ctx, yMin, yMax, out, state, sp + 1);
            double rLo = out.lo;
            double rHi = out.hi;
            whenOutOfRange.bound(ctx, yMin, yMax, tmp, state, sp + 1);
            if (Double.isNaN(rLo) || Double.isNaN(rHi) || Double.isNaN(tmp.lo) || Double.isNaN(tmp.hi)) {
                out.setUnbounded();
            } else {
                out.set(Math.min(rLo, tmp.lo), Math.max(rHi, tmp.hi));
            }
        }
    }

    private static final class ShiftedNoiseNode implements Node {
        final Node shiftX;
        final Node shiftY;
        final Node shiftZ;
        final double xzScale;
        final double yScale;
        final DensityFunction.NoiseHolder noise;
        final double minVal;
        final double maxVal;

        ShiftedNoiseNode(
                Node shiftX,
                Node shiftY,
                Node shiftZ,
                double xzScale,
                double yScale,
                DensityFunction.NoiseHolder noise,
                double minVal,
                double maxVal
        ) {
            this.shiftX = shiftX;
            this.shiftY = shiftY;
            this.shiftZ = shiftZ;
            this.xzScale = xzScale;
            this.yScale = yScale;
            this.noise = noise;
            this.minVal = minVal;
            this.maxVal = maxVal;
        }

        @Override
        public double eval(DensityFunction.FunctionContext ctx, EvalState state) {
            double x = ctx.blockX() * xzScale + shiftX.eval(ctx, state);
            double y = ctx.blockY() * yScale + shiftY.eval(ctx, state);
            double z = ctx.blockZ() * xzScale + shiftZ.eval(ctx, state);
            return noise.getValue(x, y, z);
        }

        @Override
        public void bound(DensityFunction.FunctionContext ctx, int yMin, int yMax, Range out, EvalState state, int sp) {
            setFallbackBound(minVal, maxVal, out);
        }
    }

    private static final class WeirdScaledSamplerNode implements Node {
        final Node input;
        final DensityFunction sampler;
        final MethodHandle transformHandle;
        final double minVal;
        final double maxVal;

        WeirdScaledSamplerNode(
                Node input,
                DensityFunction sampler,
                MethodHandle transformHandle,
                double minVal,
                double maxVal
        ) {
            this.input = input;
            this.sampler = sampler;
            this.transformHandle = transformHandle;
            this.minVal = minVal;
            this.maxVal = maxVal;
        }

        @Override
        public double eval(DensityFunction.FunctionContext ctx, EvalState state) {
            double v = input.eval(ctx, state);
            try {
                return (double) transformHandle.invoke(sampler, ctx, v);
            } catch (Throwable t) {
                return sampler.compute(ctx);
            }
        }

        @Override
        public void bound(DensityFunction.FunctionContext ctx, int yMin, int yMax, Range out, EvalState state, int sp) {
            setFallbackBound(minVal, maxVal, out);
        }
    }

    private static final class BlendDensityNode implements Node {
        final Node input;
        final double minVal;
        final double maxVal;

        BlendDensityNode(Node input, double minVal, double maxVal) {
            this.input = input;
            this.minVal = minVal;
            this.maxVal = maxVal;
        }

        @Override
        public double eval(DensityFunction.FunctionContext ctx, EvalState state) {
            return ctx.getBlender().blendDensity(ctx, input.eval(ctx, state));
        }

        @Override
        public void bound(DensityFunction.FunctionContext ctx, int yMin, int yMax, Range out, EvalState state, int sp) {
            if (ctx.getBlender() == Blender.empty()) {
                input.bound(ctx, yMin, yMax, out, state, sp);
            } else {
                setFallbackBound(minVal, maxVal, out);
            }
        }
    }

    private static final class LeafNode implements Node {
        final DensityFunction fn;
        final double minVal;
        final double maxVal;

        LeafNode(DensityFunction fn, double minVal, double maxVal) {
            this.fn = fn;
            this.minVal = minVal;
            this.maxVal = maxVal;
        }

        @Override
        public double eval(DensityFunction.FunctionContext ctx, EvalState state) {
            return fn.compute(ctx);
        }

        @Override
        public void bound(DensityFunction.FunctionContext ctx, int yMin, int yMax, Range out, EvalState state, int sp) {
            setFallbackBound(minVal, maxVal, out);
        }
    }

    private static void setFallbackBound(double minVal, double maxVal, Range out) {
        if (Double.isFinite(minVal) && Double.isFinite(maxVal) && minVal <= maxVal) {
            out.set(minVal, maxVal);
        } else {
            out.setUnbounded();
        }
    }

    // -------------------------------------------------------------------------
    // Unwrapping & flatness helpers
    // -------------------------------------------------------------------------

    private static DensityFunction unwrapTransparent(DensityFunction fn) {
        DensityFunction cur = fn;
        for (int i = 0; i < MAX_UNWRAP_STEPS; i++) {
            if (cur instanceof DensityFunctions.HolderHolder hh) {
                Holder<DensityFunction> holder = hh.function();
                if (holder.isBound()) {
                    DensityFunction next = holder.value();
                    if (next != cur) {
                        cur = next;
                        continue;
                    }
                }
                break;
            }
            if (cur instanceof DensityFunctions.MarkerOrMarked marker) {
                if (!isFlatCacheMarker(marker)) {
                    DensityFunction next = marker.wrapped();
                    if (next != null && next != cur) {
                        cur = next;
                        continue;
                    }
                }
            }
            break;
        }
        return cur;
    }

    private static boolean isFlatCacheMarker(DensityFunctions.MarkerOrMarked marker) {
        String name = HANDLES.markerTypeName(marker);
        return "FlatCache".equals(name) || "Cache2D".equals(name);
    }

    private static double safeMin(DensityFunction fn) {
        try {
            return fn.minValue();
        } catch (Throwable t) {
            return Double.NEGATIVE_INFINITY;
        }
    }

    private static double safeMax(DensityFunction fn) {
        try {
            return fn.maxValue();
        } catch (Throwable t) {
            return Double.POSITIVE_INFINITY;
        }
    }

    private static boolean isSplineFlat(
            CubicSpline<DensityFunctions.Spline.Point, DensityFunctions.Spline.Coordinate> spline,
            Set<Object> splineVisited,
            int depth,
            FlatCheckCallback childCheck
    ) {
        if (depth >= MAX_DEPTH || spline == null) {
            return false;
        }
        if (spline instanceof CubicSpline.Constant<?, ?>) {
            return true;
        }
        if (spline instanceof CubicSpline.Multipoint<DensityFunctions.Spline.Point, DensityFunctions.Spline.Coordinate> mp) {
            if (!splineVisited.add(mp)) {
                return false;
            }
            try {
                DensityFunctions.Spline.Coordinate coord = mp.coordinate();
                Holder<DensityFunction> holder = coord.function();
                if (!holder.isBound() || !childCheck.isFlat(holder.value(), depth + 1)) {
                    return false;
                }
                List<CubicSpline<DensityFunctions.Spline.Point, DensityFunctions.Spline.Coordinate>> values = mp.values();
                for (int i = 0; i < values.size(); i++) {
                    if (!isSplineFlat(values.get(i), splineVisited, depth + 1, childCheck)) {
                        return false;
                    }
                }
                return true;
            } finally {
                splineVisited.remove(mp);
            }
        }
        return false;
    }

    @FunctionalInterface
    private interface FlatCheckCallback {
        boolean isFlat(DensityFunction fn, int depth);
    }

    private static boolean computeFlatStandalone(
            DensityFunction fn,
            Set<DensityFunction> inProgress,
            IdentityHashMap<DensityFunction, Boolean> memo,
            int depth
    ) {
        DensityFunction canonical = unwrapTransparent(fn);
        Boolean cached = memo.get(canonical);
        if (cached != null) {
            return cached;
        }
        if (depth >= MAX_DEPTH || !inProgress.add(canonical)) {
            return false;
        }
        try {
            boolean flat = evalIsFlat(
                    canonical,
                    depth,
                    (child, d) -> computeFlatStandalone(child, inProgress, memo, d)
            );
            memo.put(canonical, flat);
            return flat;
        } finally {
            inProgress.remove(canonical);
        }
    }

    private static boolean evalIsFlat(DensityFunction fn, int depth, FlatCheckCallback childCheck) {
        if (HANDLES.isConstant(fn)
                || HANDLES.isBlendAlpha(fn)
                || HANDLES.isBlendOffset(fn)
                || HANDLES.isBeardifierMarker(fn)
                || HANDLES.isEndIsland(fn)
                || HANDLES.isShiftA(fn)
                || HANDLES.isShiftB(fn)) {
            return true;
        }
        if (HANDLES.isShift(fn)
                || HANDLES.isWeirdScaledSampler(fn)
                || HANDLES.isYClampedGradient(fn)
                || HANDLES.isBlendDensity(fn)) {
            return false;
        }
        if (fn instanceof DensityFunctions.MarkerOrMarked marker) {
            if (isFlatCacheMarker(marker)) {
                return true;
            }
            return childCheck.isFlat(marker.wrapped(), depth + 1);
        }
        if (fn instanceof DensityFunctions.HolderHolder hh) {
            return hh.function().isBound() && childCheck.isFlat(hh.function().value(), depth + 1);
        }
        if (HANDLES.isNoise(fn)) {
            return HANDLES.noiseYScale(fn) == 0.0;
        }
        if (HANDLES.isShiftedNoise(fn)) {
            DensityFunction sx = HANDLES.shiftedNoiseX(fn);
            DensityFunction sy = HANDLES.shiftedNoiseY(fn);
            DensityFunction sz = HANDLES.shiftedNoiseZ(fn);
            return HANDLES.shiftedNoiseYScale(fn) == 0.0
                    && sx != null && sy != null && sz != null
                    && childCheck.isFlat(sx, depth + 1)
                    && childCheck.isFlat(sy, depth + 1)
                    && childCheck.isFlat(sz, depth + 1);
        }
        if (HANDLES.isClamp(fn)) {
            DensityFunction in = HANDLES.clampInput(fn);
            return in != null && childCheck.isFlat(in, depth + 1);
        }
        if (HANDLES.isMapped(fn)) {
            DensityFunction in = HANDLES.mappedInput(fn);
            return in != null && childCheck.isFlat(in, depth + 1);
        }
        if (HANDLES.isMulOrAdd(fn)) {
            DensityFunction in = HANDLES.mulOrAddInput(fn);
            return in != null && childCheck.isFlat(in, depth + 1);
        }
        if (HANDLES.isAp2(fn)) {
            DensityFunction a1 = HANDLES.ap2Arg1(fn);
            DensityFunction a2 = HANDLES.ap2Arg2(fn);
            return a1 != null && a2 != null
                    && childCheck.isFlat(a1, depth + 1)
                    && childCheck.isFlat(a2, depth + 1);
        }
        if (HANDLES.isRangeChoice(fn)) {
            DensityFunction in = HANDLES.rangeInput(fn);
            DensityFunction wIn = HANDLES.rangeWhenIn(fn);
            DensityFunction wOut = HANDLES.rangeWhenOut(fn);
            return in != null && wIn != null && wOut != null
                    && childCheck.isFlat(in, depth + 1)
                    && childCheck.isFlat(wIn, depth + 1)
                    && childCheck.isFlat(wOut, depth + 1);
        }
        if (fn instanceof DensityFunctions.Spline spline) {
            return isSplineFlat(
                    spline.spline(),
                    Collections.newSetFromMap(new IdentityHashMap<>()),
                    depth + 1,
                    childCheck
            );
        }
        // Conservative fallback for unknown / modded DensityFunction implementations
        return false;
    }

    // -------------------------------------------------------------------------
    // Compiler state (Pass 1 ref-count, Pass 2 flatness, Pass 3 DAG codegen)
    // -------------------------------------------------------------------------

    private static final class CompilerState {
        final IdentityHashMap<DensityFunction, Integer> refCount = new IdentityHashMap<>();
        final IdentityHashMap<DensityFunction, Boolean> flatMemo = new IdentityHashMap<>();
        final Set<DensityFunction> flatInProgress = Collections.newSetFromMap(new IdentityHashMap<>());
        final IdentityHashMap<DensityFunction, Node> compiledNodes = new IdentityHashMap<>();
        final Set<DensityFunction> compiling = Collections.newSetFromMap(new IdentityHashMap<>());
        int nextFlatSlot;
        int nextRemSlot;

        void countRefs(DensityFunction fn, int depth) {
            if (fn == null || depth >= MAX_DEPTH) {
                return;
            }
            DensityFunction canonical = unwrapTransparent(fn);
            int prev = refCount.getOrDefault(canonical, 0);
            refCount.put(canonical, prev + 1);
            if (prev > 0) {
                return;
            }
            int nextDepth = depth + 1;
            if (canonical instanceof DensityFunctions.MarkerOrMarked marker) {
                countRefs(marker.wrapped(), nextDepth);
            } else if (HANDLES.isShiftedNoise(canonical)) {
                countRefs(HANDLES.shiftedNoiseX(canonical), nextDepth);
                countRefs(HANDLES.shiftedNoiseY(canonical), nextDepth);
                countRefs(HANDLES.shiftedNoiseZ(canonical), nextDepth);
            } else if (HANDLES.isClamp(canonical)) {
                countRefs(HANDLES.clampInput(canonical), nextDepth);
            } else if (HANDLES.isMapped(canonical)) {
                countRefs(HANDLES.mappedInput(canonical), nextDepth);
            } else if (HANDLES.isWeirdScaledSampler(canonical)) {
                countRefs(HANDLES.weirdInput(canonical), nextDepth);
            } else if (HANDLES.isMulOrAdd(canonical)) {
                countRefs(HANDLES.mulOrAddInput(canonical), nextDepth);
            } else if (HANDLES.isAp2(canonical)) {
                countRefs(HANDLES.ap2Arg1(canonical), nextDepth);
                countRefs(HANDLES.ap2Arg2(canonical), nextDepth);
            } else if (HANDLES.isRangeChoice(canonical)) {
                countRefs(HANDLES.rangeInput(canonical), nextDepth);
                countRefs(HANDLES.rangeWhenIn(canonical), nextDepth);
                countRefs(HANDLES.rangeWhenOut(canonical), nextDepth);
            } else if (HANDLES.isBlendDensity(canonical)) {
                countRefs(HANDLES.blendDensityInput(canonical), nextDepth);
            } else if (canonical instanceof DensityFunctions.Spline spline) {
                countSplineRefs(spline.spline(), Collections.newSetFromMap(new IdentityHashMap<>()), nextDepth);
            }
        }

        private void countSplineRefs(
                CubicSpline<DensityFunctions.Spline.Point, DensityFunctions.Spline.Coordinate> spline,
                Set<Object> visited,
                int depth
        ) {
            if (depth >= MAX_DEPTH || !(spline instanceof CubicSpline.Multipoint<DensityFunctions.Spline.Point, DensityFunctions.Spline.Coordinate> mp)) {
                return;
            }
            if (!visited.add(mp)) {
                return;
            }
            Holder<DensityFunction> holder = mp.coordinate().function();
            if (holder.isBound()) {
                countRefs(holder.value(), depth + 1);
            }
            List<CubicSpline<DensityFunctions.Spline.Point, DensityFunctions.Spline.Coordinate>> values = mp.values();
            for (int i = 0; i < values.size(); i++) {
                countSplineRefs(values.get(i), visited, depth + 1);
            }
        }

        boolean computeFlat(DensityFunction fn, int depth) {
            if (fn == null || depth >= MAX_DEPTH) {
                return false;
            }
            DensityFunction canonical = unwrapTransparent(fn);
            Boolean cached = flatMemo.get(canonical);
            if (cached != null) {
                return cached;
            }
            if (!flatInProgress.add(canonical)) {
                return false;
            }
            try {
                boolean flat = evalIsFlat(canonical, depth, this::computeFlat);
                flatMemo.put(canonical, flat);
                return flat;
            } finally {
                flatInProgress.remove(canonical);
            }
        }

        Node compileNode(DensityFunction fn, int depth) {
            DensityFunction canonical = unwrapTransparent(fn);
            Node existing = compiledNodes.get(canonical);
            if (existing != null) {
                return existing;
            }
            if (depth >= MAX_DEPTH || !compiling.add(canonical)) {
                return new LeafNode(canonical, safeMin(canonical), safeMax(canonical));
            }
            try {
                int nextDepth = depth + 1;
                boolean forceFlat = false;
                Node core;

                if (HANDLES.isConstant(canonical)) {
                    core = new ConstNode(HANDLES.constantValue(canonical));
                } else if (HANDLES.isBlendAlpha(canonical)) {
                    core = new ConstNode(1.0);
                } else if (HANDLES.isBlendOffset(canonical)
                        || HANDLES.isBeardifierMarker(canonical)) {
                    core = new ConstNode(0.0);
                } else if (HANDLES.isYClampedGradient(canonical)) {
                    core = new YClampedGradientNode(
                            HANDLES.yGradFromY(canonical),
                            HANDLES.yGradToY(canonical),
                            HANDLES.yGradFromVal(canonical),
                            HANDLES.yGradToVal(canonical)
                    );
                } else if (canonical instanceof DensityFunctions.MarkerOrMarked marker) {
                    // Only FlatCache / Cache2D survive unwrapTransparent
                    forceFlat = isFlatCacheMarker(marker);
                    core = compileNode(marker.wrapped(), nextDepth);
                } else if (HANDLES.isClamp(canonical)) {
                    DensityFunction inFn = HANDLES.clampInput(canonical);
                    if (inFn != null) {
                        core = new ClampNode(
                                compileNode(inFn, nextDepth),
                                HANDLES.clampMin(canonical),
                                HANDLES.clampMax(canonical)
                        );
                    } else {
                        core = new LeafNode(canonical, safeMin(canonical), safeMax(canonical));
                    }
                } else if (HANDLES.isMapped(canonical)) {
                    DensityFunction inFn = HANDLES.mappedInput(canonical);
                    String typeName = HANDLES.mappedTypeName(canonical);
                    MappedOp op = typeName != null ? MappedOp.fromEnumName(typeName) : null;
                    if (inFn != null && op != null) {
                        core = new MappedNode(compileNode(inFn, nextDepth), op);
                    } else {
                        core = new LeafNode(canonical, safeMin(canonical), safeMax(canonical));
                    }
                } else if (HANDLES.isMulOrAdd(canonical)) {
                    String typeName = HANDLES.mulOrAddTypeName(canonical);
                    DensityFunction inFn = HANDLES.mulOrAddInput(canonical);
                    double arg = HANDLES.mulOrAddArg(canonical);
                    if (inFn != null && "MUL".equals(typeName)) {
                        core = new MulConstNode(compileNode(inFn, nextDepth), arg);
                    } else if (inFn != null && "ADD".equals(typeName)) {
                        core = new AddConstNode(compileNode(inFn, nextDepth), arg);
                    } else {
                        core = new LeafNode(canonical, safeMin(canonical), safeMax(canonical));
                    }
                } else if (HANDLES.isAp2(canonical)) {
                    String opName = HANDLES.ap2TypeName(canonical);
                    DensityFunction a1 = HANDLES.ap2Arg1(canonical);
                    DensityFunction a2 = HANDLES.ap2Arg2(canonical);
                    if (opName != null && a1 != null && a2 != null) {
                        Node n1 = compileNode(a1, nextDepth);
                        Node n2 = compileNode(a2, nextDepth);
                        core = switch (opName) {
                            case "ADD" -> new AddNode(n1, n2);
                            case "MUL" -> new MulNode(n1, n2);
                            case "MIN" -> new MinNode(n1, n2, safeMin(a2));
                            case "MAX" -> new MaxNode(n1, n2, safeMax(a2));
                            default -> new LeafNode(canonical, safeMin(canonical), safeMax(canonical));
                        };
                    } else {
                        core = new LeafNode(canonical, safeMin(canonical), safeMax(canonical));
                    }
                } else if (HANDLES.isRangeChoice(canonical)) {
                    DensityFunction inFn = HANDLES.rangeInput(canonical);
                    DensityFunction wIn = HANDLES.rangeWhenIn(canonical);
                    DensityFunction wOut = HANDLES.rangeWhenOut(canonical);
                    if (inFn != null && wIn != null && wOut != null) {
                        core = new RangeChoiceNode(
                                compileNode(inFn, nextDepth),
                                HANDLES.rangeMinInc(canonical),
                                HANDLES.rangeMaxExc(canonical),
                                compileNode(wIn, nextDepth),
                                compileNode(wOut, nextDepth)
                        );
                    } else {
                        core = new LeafNode(canonical, safeMin(canonical), safeMax(canonical));
                    }
                } else if (HANDLES.isShiftedNoise(canonical)) {
                    DensityFunction sx = HANDLES.shiftedNoiseX(canonical);
                    DensityFunction sy = HANDLES.shiftedNoiseY(canonical);
                    DensityFunction sz = HANDLES.shiftedNoiseZ(canonical);
                    DensityFunction.NoiseHolder noise = HANDLES.shiftedNoiseHolder(canonical);
                    if (sx != null && sy != null && sz != null && noise != null) {
                        core = new ShiftedNoiseNode(
                                compileNode(sx, nextDepth),
                                compileNode(sy, nextDepth),
                                compileNode(sz, nextDepth),
                                HANDLES.shiftedNoiseXzScale(canonical),
                                HANDLES.shiftedNoiseYScale(canonical),
                                noise,
                                safeMin(canonical),
                                safeMax(canonical)
                        );
                    } else {
                        core = new LeafNode(canonical, safeMin(canonical), safeMax(canonical));
                    }
                } else if (HANDLES.isWeirdScaledSampler(canonical)) {
                    DensityFunction inFn = HANDLES.weirdInput(canonical);
                    if (inFn != null && HANDLES.weirdTransform != null) {
                        core = new WeirdScaledSamplerNode(
                                compileNode(inFn, nextDepth),
                                canonical,
                                HANDLES.weirdTransform,
                                safeMin(canonical),
                                safeMax(canonical)
                        );
                    } else {
                        core = new LeafNode(canonical, safeMin(canonical), safeMax(canonical));
                    }
                } else if (HANDLES.isBlendDensity(canonical)) {
                    DensityFunction inFn = HANDLES.blendDensityInput(canonical);
                    if (inFn != null) {
                        core = new BlendDensityNode(
                                compileNode(inFn, nextDepth),
                                safeMin(canonical),
                                safeMax(canonical)
                        );
                    } else {
                        core = new LeafNode(canonical, safeMin(canonical), safeMax(canonical));
                    }
                } else {
                    core = new LeafNode(canonical, safeMin(canonical), safeMax(canonical));
                }

                // Ensure flatness is computed even for nodes reached only during compilation
                boolean flat = forceFlat || Boolean.TRUE.equals(flatMemo.get(canonical));
                boolean isConst = core instanceof ConstNode;
                boolean isBlend = core instanceof BlendDensityNode;
                if (!isConst && !isBlend && flat) {
                    if (!(core instanceof PerColumnNode)) {
                        core = new PerColumnNode(nextFlatSlot++, core);
                    }
                } else if (!isConst && !isBlend && refCount.getOrDefault(canonical, 0) > 1) {
                    if (!(core instanceof PerColumnNode) && !(core instanceof RememberedNode)) {
                        core = new RememberedNode(nextRemSlot++, core);
                    }
                }

                compiledNodes.put(canonical, core);
                return core;
            } finally {
                compiling.remove(canonical);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Safe one-time reflection binding for protected / package-private DensityFunctions
    // -------------------------------------------------------------------------

    private static final class ReflectionHandles {
        private static final String DF_PREFIX = "net.minecraft.world.level.levelgen.DensityFunctions$";

        @Nullable final MethodHandle markerType;

        @Nullable final Class<?> constantClass;
        @Nullable final MethodHandle constantValue;

        @Nullable final Class<?> blendAlphaClass;
        @Nullable final Class<?> blendOffsetClass;
        @Nullable final Class<?> beardifierMarkerClass;
        @Nullable final Class<?> endIslandClass;
        @Nullable final Class<?> shiftAClass;
        @Nullable final Class<?> shiftBClass;
        @Nullable final Class<?> shiftClass;

        @Nullable final Class<?> noiseClass;
        @Nullable final MethodHandle noiseYScale;

        @Nullable final Class<?> shiftedNoiseClass;
        @Nullable final MethodHandle snShiftX;
        @Nullable final MethodHandle snShiftY;
        @Nullable final MethodHandle snShiftZ;
        @Nullable final MethodHandle snXzScale;
        @Nullable final MethodHandle snYScale;
        @Nullable final MethodHandle snNoise;

        @Nullable final Class<?> clampClass;
        @Nullable final MethodHandle clampInput;
        @Nullable final MethodHandle clampMin;
        @Nullable final MethodHandle clampMax;

        @Nullable final Class<?> mappedClass;
        @Nullable final MethodHandle mappedType;
        @Nullable final MethodHandle mappedInput;

        @Nullable final Class<?> weirdClass;
        @Nullable final MethodHandle weirdInput;
        @Nullable final MethodHandle weirdTransform;

        @Nullable final Class<?> yGradClass;
        @Nullable final MethodHandle yGradFromY;
        @Nullable final MethodHandle yGradToY;
        @Nullable final MethodHandle yGradFromVal;
        @Nullable final MethodHandle yGradToVal;

        @Nullable final Class<?> ap2Class;
        @Nullable final MethodHandle ap2Type;
        @Nullable final MethodHandle ap2Arg1;
        @Nullable final MethodHandle ap2Arg2;

        @Nullable final Class<?> mulOrAddClass;
        @Nullable final MethodHandle mulOrAddSpecificType;
        @Nullable final MethodHandle mulOrAddInput;
        @Nullable final MethodHandle mulOrAddArg;

        @Nullable final Class<?> rangeChoiceClass;
        @Nullable final MethodHandle rangeInput;
        @Nullable final MethodHandle rangeMinInc;
        @Nullable final MethodHandle rangeMaxExc;
        @Nullable final MethodHandle rangeWhenIn;
        @Nullable final MethodHandle rangeWhenOut;

        @Nullable final Class<?> blendDensityClass;
        @Nullable final MethodHandle blendDensityInput;

        private ReflectionHandles(
                @Nullable MethodHandle markerType,
                @Nullable Class<?> constantClass, @Nullable MethodHandle constantValue,
                @Nullable Class<?> blendAlphaClass, @Nullable Class<?> blendOffsetClass,
                @Nullable Class<?> beardifierMarkerClass, @Nullable Class<?> endIslandClass,
                @Nullable Class<?> shiftAClass, @Nullable Class<?> shiftBClass, @Nullable Class<?> shiftClass,
                @Nullable Class<?> noiseClass, @Nullable MethodHandle noiseYScale,
                @Nullable Class<?> shiftedNoiseClass,
                @Nullable MethodHandle snShiftX, @Nullable MethodHandle snShiftY, @Nullable MethodHandle snShiftZ,
                @Nullable MethodHandle snXzScale, @Nullable MethodHandle snYScale, @Nullable MethodHandle snNoise,
                @Nullable Class<?> clampClass, @Nullable MethodHandle clampInput,
                @Nullable MethodHandle clampMin, @Nullable MethodHandle clampMax,
                @Nullable Class<?> mappedClass, @Nullable MethodHandle mappedType, @Nullable MethodHandle mappedInput,
                @Nullable Class<?> weirdClass, @Nullable MethodHandle weirdInput, @Nullable MethodHandle weirdTransform,
                @Nullable Class<?> yGradClass, @Nullable MethodHandle yGradFromY, @Nullable MethodHandle yGradToY,
                @Nullable MethodHandle yGradFromVal, @Nullable MethodHandle yGradToVal,
                @Nullable Class<?> ap2Class, @Nullable MethodHandle ap2Type,
                @Nullable MethodHandle ap2Arg1, @Nullable MethodHandle ap2Arg2,
                @Nullable Class<?> mulOrAddClass, @Nullable MethodHandle mulOrAddSpecificType,
                @Nullable MethodHandle mulOrAddInput, @Nullable MethodHandle mulOrAddArg,
                @Nullable Class<?> rangeChoiceClass, @Nullable MethodHandle rangeInput,
                @Nullable MethodHandle rangeMinInc, @Nullable MethodHandle rangeMaxExc,
                @Nullable MethodHandle rangeWhenIn, @Nullable MethodHandle rangeWhenOut,
                @Nullable Class<?> blendDensityClass, @Nullable MethodHandle blendDensityInput
        ) {
            this.markerType = markerType;
            this.constantClass = constantClass;
            this.constantValue = constantValue;
            this.blendAlphaClass = blendAlphaClass;
            this.blendOffsetClass = blendOffsetClass;
            this.beardifierMarkerClass = beardifierMarkerClass;
            this.endIslandClass = endIslandClass;
            this.shiftAClass = shiftAClass;
            this.shiftBClass = shiftBClass;
            this.shiftClass = shiftClass;
            this.noiseClass = noiseClass;
            this.noiseYScale = noiseYScale;
            this.shiftedNoiseClass = shiftedNoiseClass;
            this.snShiftX = snShiftX;
            this.snShiftY = snShiftY;
            this.snShiftZ = snShiftZ;
            this.snXzScale = snXzScale;
            this.snYScale = snYScale;
            this.snNoise = snNoise;
            this.clampClass = clampClass;
            this.clampInput = clampInput;
            this.clampMin = clampMin;
            this.clampMax = clampMax;
            this.mappedClass = mappedClass;
            this.mappedType = mappedType;
            this.mappedInput = mappedInput;
            this.weirdClass = weirdClass;
            this.weirdInput = weirdInput;
            this.weirdTransform = weirdTransform;
            this.yGradClass = yGradClass;
            this.yGradFromY = yGradFromY;
            this.yGradToY = yGradToY;
            this.yGradFromVal = yGradFromVal;
            this.yGradToVal = yGradToVal;
            this.ap2Class = ap2Class;
            this.ap2Type = ap2Type;
            this.ap2Arg1 = ap2Arg1;
            this.ap2Arg2 = ap2Arg2;
            this.mulOrAddClass = mulOrAddClass;
            this.mulOrAddSpecificType = mulOrAddSpecificType;
            this.mulOrAddInput = mulOrAddInput;
            this.mulOrAddArg = mulOrAddArg;
            this.rangeChoiceClass = rangeChoiceClass;
            this.rangeInput = rangeInput;
            this.rangeMinInc = rangeMinInc;
            this.rangeMaxExc = rangeMaxExc;
            this.rangeWhenIn = rangeWhenIn;
            this.rangeWhenOut = rangeWhenOut;
            this.blendDensityClass = blendDensityClass;
            this.blendDensityInput = blendDensityInput;
        }

        static ReflectionHandles init() {
            MethodHandles.Lookup lookup = MethodHandles.lookup();

            MethodHandle markerType = null;
            try {
                markerType = unreflect(lookup, DensityFunctions.MarkerOrMarked.class, "type");
            } catch (Throwable ignored) {
                markerType = null;
            }

            Class<?> constCls = null;
            MethodHandle constVal = null;
            try {
                DensityFunction sample = DensityFunctions.constant(0.0);
                constCls = sample.getClass();
                constVal = unreflect(lookup, constCls, "value");
            } catch (Throwable ignored) {
                constCls = null;
                constVal = null;
            }

            Class<?> blendAlphaCls = safeGetClass(DensityFunctions::blendAlpha);
            Class<?> blendOffsetCls = safeGetClass(DensityFunctions::blendOffset);
            Class<?> beardifierCls = safeForName(DF_PREFIX + "BeardifierMarker");
            Class<?> endIslandCls = safeForName(DF_PREFIX + "EndIslandDensityFunction");
            Class<?> shiftACls = safeForName(DF_PREFIX + "ShiftA");
            Class<?> shiftBCls = safeForName(DF_PREFIX + "ShiftB");
            Class<?> shiftCls = safeForName(DF_PREFIX + "Shift");

            Class<?> noiseCls = safeForName(DF_PREFIX + "Noise");
            MethodHandle noiseYS = null;
            if (noiseCls != null) {
                try {
                    noiseYS = unreflect(lookup, noiseCls, "yScale");
                } catch (Throwable ignored) {
                    noiseCls = null;
                    noiseYS = null;
                }
            }

            Class<?> snCls = safeForName(DF_PREFIX + "ShiftedNoise");
            MethodHandle snX = null, snY = null, snZ = null, snXZ = null, snYS = null, snN = null;
            if (snCls != null) {
                try {
                    snX = unreflect(lookup, snCls, "shiftX");
                    snY = unreflect(lookup, snCls, "shiftY");
                    snZ = unreflect(lookup, snCls, "shiftZ");
                    snXZ = unreflect(lookup, snCls, "xzScale");
                    snYS = unreflect(lookup, snCls, "yScale");
                    snN = unreflect(lookup, snCls, "noise");
                } catch (Throwable ignored) {
                    snCls = null;
                    snX = snY = snZ = snXZ = snYS = snN = null;
                }
            }

            Class<?> clampCls = null;
            MethodHandle clampIn = null, clampMn = null, clampMx = null;
            try {
                DensityFunction sample = DensityFunctions.zero().clamp(0.0, 1.0);
                clampCls = sample.getClass();
                clampIn = unreflect(lookup, clampCls, "input");
                clampMn = unreflect(lookup, clampCls, "minValue");
                clampMx = unreflect(lookup, clampCls, "maxValue");
            } catch (Throwable ignored) {
                clampCls = null;
                clampIn = clampMn = clampMx = null;
            }

            Class<?> mappedCls = null;
            MethodHandle mappedT = null, mappedIn = null;
            try {
                DensityFunction sample = DensityFunctions.zero().abs();
                mappedCls = sample.getClass();
                mappedT = unreflect(lookup, mappedCls, "type");
                mappedIn = unreflect(lookup, mappedCls, "input");
            } catch (Throwable ignored) {
                mappedCls = null;
                mappedT = mappedIn = null;
            }

            Class<?> weirdCls = safeForName(DF_PREFIX + "WeirdScaledSampler");
            MethodHandle weirdIn = null, weirdTr = null;
            if (weirdCls != null) {
                try {
                    weirdIn = unreflect(lookup, weirdCls, "input");
                    Method m = weirdCls.getDeclaredMethod("transform", DensityFunction.FunctionContext.class, double.class);
                    m.setAccessible(true);
                    weirdTr = lookup.unreflect(m);
                } catch (Throwable ignored) {
                    weirdCls = null;
                    weirdIn = weirdTr = null;
                }
            }

            Class<?> yCls = null;
            MethodHandle yFY = null, yTY = null, yFV = null, yTV = null;
            try {
                DensityFunction sample = DensityFunctions.yClampedGradient(0, 1, 0.0, 1.0);
                yCls = sample.getClass();
                yFY = unreflect(lookup, yCls, "fromY");
                yTY = unreflect(lookup, yCls, "toY");
                yFV = unreflect(lookup, yCls, "fromValue");
                yTV = unreflect(lookup, yCls, "toValue");
            } catch (Throwable ignored) {
                yCls = null;
                yFY = yTY = yFV = yTV = null;
            }

            Class<?> ap2Cls = null;
            MethodHandle ap2T = null, ap2A1 = null, ap2A2 = null;
            try {
                DensityFunction sample = DensityFunctions.add(
                        DensityFunctions.yClampedGradient(0, 1, 0.0, 1.0),
                        DensityFunctions.yClampedGradient(0, 2, 0.0, 1.0)
                );
                if (sample.getClass().getSimpleName().equals("Ap2")) {
                    ap2Cls = sample.getClass();
                    ap2T = unreflect(lookup, ap2Cls, "type");
                    ap2A1 = unreflect(lookup, ap2Cls, "argument1");
                    ap2A2 = unreflect(lookup, ap2Cls, "argument2");
                }
            } catch (Throwable ignored) {
                ap2Cls = null;
                ap2T = ap2A1 = ap2A2 = null;
            }

            Class<?> maCls = null;
            MethodHandle maT = null, maIn = null, maArg = null;
            try {
                DensityFunction sample = DensityFunctions.add(
                        DensityFunctions.yClampedGradient(0, 1, 0.0, 1.0),
                        DensityFunctions.constant(1.0)
                );
                if (sample.getClass().getSimpleName().equals("MulOrAdd")) {
                    maCls = sample.getClass();
                    maT = unreflect(lookup, maCls, "specificType");
                    maIn = unreflect(lookup, maCls, "input");
                    maArg = unreflect(lookup, maCls, "argument");
                }
            } catch (Throwable ignored) {
                maCls = null;
                maT = maIn = maArg = null;
            }

            Class<?> rcCls = null;
            MethodHandle rcIn = null, rcMin = null, rcMax = null, rcWI = null, rcWO = null;
            try {
                DensityFunction sample = DensityFunctions.rangeChoice(
                        DensityFunctions.zero(), 0.0, 1.0, DensityFunctions.zero(), DensityFunctions.zero()
                );
                rcCls = sample.getClass();
                rcIn = unreflect(lookup, rcCls, "input");
                rcMin = unreflect(lookup, rcCls, "minInclusive");
                rcMax = unreflect(lookup, rcCls, "maxExclusive");
                rcWI = unreflect(lookup, rcCls, "whenInRange");
                rcWO = unreflect(lookup, rcCls, "whenOutOfRange");
            } catch (Throwable ignored) {
                rcCls = null;
                rcIn = rcMin = rcMax = rcWI = rcWO = null;
            }

            Class<?> bdCls = null;
            MethodHandle bdIn = null;
            try {
                DensityFunction sample = DensityFunctions.blendDensity(DensityFunctions.zero());
                bdCls = sample.getClass();
                bdIn = unreflect(lookup, bdCls, "input");
            } catch (Throwable ignored) {
                bdCls = null;
                bdIn = null;
            }

            return new ReflectionHandles(
                    markerType,
                    constCls, constVal,
                    blendAlphaCls, blendOffsetCls, beardifierCls, endIslandCls,
                    shiftACls, shiftBCls, shiftCls,
                    noiseCls, noiseYS,
                    snCls, snX, snY, snZ, snXZ, snYS, snN,
                    clampCls, clampIn, clampMn, clampMx,
                    mappedCls, mappedT, mappedIn,
                    weirdCls, weirdIn, weirdTr,
                    yCls, yFY, yTY, yFV, yTV,
                    ap2Cls, ap2T, ap2A1, ap2A2,
                    maCls, maT, maIn, maArg,
                    rcCls, rcIn, rcMin, rcMax, rcWI, rcWO,
                    bdCls, bdIn
            );
        }

        @Nullable
        private static Class<?> safeGetClass(java.util.function.Supplier<DensityFunction> factory) {
            try {
                DensityFunction df = factory.get();
                return df != null ? df.getClass() : null;
            } catch (Throwable ignored) {
                return null;
            }
        }

        @Nullable
        private static Class<?> safeForName(String name) {
            try {
                return Class.forName(name, false, DensityFunctions.class.getClassLoader());
            } catch (Throwable ignored) {
                return null;
            }
        }

        private static MethodHandle unreflect(MethodHandles.Lookup lookup, Class<?> cls, String name) throws ReflectiveOperationException {
            Method m = cls.getDeclaredMethod(name);
            m.setAccessible(true);
            return lookup.unreflect(m);
        }

        @Nullable
        String markerTypeName(DensityFunctions.MarkerOrMarked marker) {
            if (markerType == null) {
                return null;
            }
            try {
                Object t = markerType.invoke(marker);
                return (t instanceof Enum<?> e) ? e.name() : null;
            } catch (Throwable t) {
                return null;
            }
        }

        boolean isConstant(DensityFunction fn) {
            return constantClass != null && constantValue != null && fn.getClass() == constantClass;
        }

        double constantValue(DensityFunction fn) {
            try {
                return (double) constantValue.invoke(fn);
            } catch (Throwable t) {
                return fn.minValue();
            }
        }

        boolean isBlendAlpha(DensityFunction fn) {
            return blendAlphaClass != null && fn.getClass() == blendAlphaClass;
        }

        boolean isBlendOffset(DensityFunction fn) {
            return blendOffsetClass != null && fn.getClass() == blendOffsetClass;
        }

        boolean isBeardifierMarker(DensityFunction fn) {
            return beardifierMarkerClass != null && fn.getClass() == beardifierMarkerClass;
        }

        boolean isEndIsland(DensityFunction fn) {
            return endIslandClass != null && fn.getClass() == endIslandClass;
        }

        boolean isShiftA(DensityFunction fn) {
            return shiftAClass != null && fn.getClass() == shiftAClass;
        }

        boolean isShiftB(DensityFunction fn) {
            return shiftBClass != null && fn.getClass() == shiftBClass;
        }

        boolean isShift(DensityFunction fn) {
            return shiftClass != null && fn.getClass() == shiftClass;
        }

        boolean isNoise(DensityFunction fn) {
            return noiseClass != null && noiseYScale != null && fn.getClass() == noiseClass;
        }

        double noiseYScale(DensityFunction fn) {
            try {
                return (double) noiseYScale.invoke(fn);
            } catch (Throwable t) {
                return Double.NaN;
            }
        }

        boolean isShiftedNoise(DensityFunction fn) {
            return shiftedNoiseClass != null && snShiftX != null && snShiftY != null && snShiftZ != null
                    && snXzScale != null && snYScale != null && snNoise != null
                    && fn.getClass() == shiftedNoiseClass;
        }

        @Nullable
        DensityFunction shiftedNoiseX(DensityFunction fn) {
            try {
                return (DensityFunction) snShiftX.invoke(fn);
            } catch (Throwable t) {
                return null;
            }
        }

        @Nullable
        DensityFunction shiftedNoiseY(DensityFunction fn) {
            try {
                return (DensityFunction) snShiftY.invoke(fn);
            } catch (Throwable t) {
                return null;
            }
        }

        @Nullable
        DensityFunction shiftedNoiseZ(DensityFunction fn) {
            try {
                return (DensityFunction) snShiftZ.invoke(fn);
            } catch (Throwable t) {
                return null;
            }
        }

        double shiftedNoiseXzScale(DensityFunction fn) {
            try {
                return (double) snXzScale.invoke(fn);
            } catch (Throwable t) {
                return Double.NaN;
            }
        }

        double shiftedNoiseYScale(DensityFunction fn) {
            try {
                return (double) snYScale.invoke(fn);
            } catch (Throwable t) {
                return Double.NaN;
            }
        }

        @Nullable
        DensityFunction.NoiseHolder shiftedNoiseHolder(DensityFunction fn) {
            try {
                return (DensityFunction.NoiseHolder) snNoise.invoke(fn);
            } catch (Throwable t) {
                return null;
            }
        }

        boolean isClamp(DensityFunction fn) {
            return clampClass != null && clampInput != null && clampMin != null && clampMax != null
                    && fn.getClass() == clampClass;
        }

        @Nullable
        DensityFunction clampInput(DensityFunction fn) {
            try {
                return (DensityFunction) clampInput.invoke(fn);
            } catch (Throwable t) {
                return null;
            }
        }

        double clampMin(DensityFunction fn) {
            try {
                return (double) clampMin.invoke(fn);
            } catch (Throwable t) {
                return Double.NEGATIVE_INFINITY;
            }
        }

        double clampMax(DensityFunction fn) {
            try {
                return (double) clampMax.invoke(fn);
            } catch (Throwable t) {
                return Double.POSITIVE_INFINITY;
            }
        }

        boolean isMapped(DensityFunction fn) {
            return mappedClass != null && mappedType != null && mappedInput != null
                    && fn.getClass() == mappedClass;
        }

        @Nullable
        String mappedTypeName(DensityFunction fn) {
            try {
                Object t = mappedType.invoke(fn);
                return (t instanceof Enum<?> e) ? e.name() : null;
            } catch (Throwable t) {
                return null;
            }
        }

        @Nullable
        DensityFunction mappedInput(DensityFunction fn) {
            try {
                return (DensityFunction) mappedInput.invoke(fn);
            } catch (Throwable t) {
                return null;
            }
        }

        boolean isWeirdScaledSampler(DensityFunction fn) {
            return weirdClass != null && weirdInput != null && weirdTransform != null
                    && fn.getClass() == weirdClass;
        }

        @Nullable
        DensityFunction weirdInput(DensityFunction fn) {
            try {
                return (DensityFunction) weirdInput.invoke(fn);
            } catch (Throwable t) {
                return null;
            }
        }

        boolean isYClampedGradient(DensityFunction fn) {
            return yGradClass != null && yGradFromY != null && yGradToY != null
                    && yGradFromVal != null && yGradToVal != null
                    && fn.getClass() == yGradClass;
        }

        int yGradFromY(DensityFunction fn) {
            try {
                return (int) yGradFromY.invoke(fn);
            } catch (Throwable t) {
                return 0;
            }
        }

        int yGradToY(DensityFunction fn) {
            try {
                return (int) yGradToY.invoke(fn);
            } catch (Throwable t) {
                return 1;
            }
        }

        double yGradFromVal(DensityFunction fn) {
            try {
                return (double) yGradFromVal.invoke(fn);
            } catch (Throwable t) {
                return Double.NEGATIVE_INFINITY;
            }
        }

        double yGradToVal(DensityFunction fn) {
            try {
                return (double) yGradToVal.invoke(fn);
            } catch (Throwable t) {
                return Double.POSITIVE_INFINITY;
            }
        }

        boolean isAp2(DensityFunction fn) {
            return ap2Class != null && ap2Type != null && ap2Arg1 != null && ap2Arg2 != null
                    && fn.getClass() == ap2Class;
        }

        @Nullable
        String ap2TypeName(DensityFunction fn) {
            try {
                Object t = ap2Type.invoke(fn);
                return (t instanceof Enum<?> e) ? e.name() : null;
            } catch (Throwable t) {
                return null;
            }
        }

        @Nullable
        DensityFunction ap2Arg1(DensityFunction fn) {
            try {
                return (DensityFunction) ap2Arg1.invoke(fn);
            } catch (Throwable t) {
                return null;
            }
        }

        @Nullable
        DensityFunction ap2Arg2(DensityFunction fn) {
            try {
                return (DensityFunction) ap2Arg2.invoke(fn);
            } catch (Throwable t) {
                return null;
            }
        }

        boolean isMulOrAdd(DensityFunction fn) {
            return mulOrAddClass != null && mulOrAddSpecificType != null && mulOrAddInput != null && mulOrAddArg != null
                    && fn.getClass() == mulOrAddClass;
        }

        @Nullable
        String mulOrAddTypeName(DensityFunction fn) {
            try {
                Object t = mulOrAddSpecificType.invoke(fn);
                return (t instanceof Enum<?> e) ? e.name() : null;
            } catch (Throwable t) {
                return null;
            }
        }

        @Nullable
        DensityFunction mulOrAddInput(DensityFunction fn) {
            try {
                return (DensityFunction) mulOrAddInput.invoke(fn);
            } catch (Throwable t) {
                return null;
            }
        }

        double mulOrAddArg(DensityFunction fn) {
            try {
                return (double) mulOrAddArg.invoke(fn);
            } catch (Throwable t) {
                return Double.NaN;
            }
        }

        boolean isRangeChoice(DensityFunction fn) {
            return rangeChoiceClass != null && rangeInput != null && rangeMinInc != null
                    && rangeMaxExc != null && rangeWhenIn != null && rangeWhenOut != null
                    && fn.getClass() == rangeChoiceClass;
        }

        @Nullable
        DensityFunction rangeInput(DensityFunction fn) {
            try {
                return (DensityFunction) rangeInput.invoke(fn);
            } catch (Throwable t) {
                return null;
            }
        }

        double rangeMinInc(DensityFunction fn) {
            try {
                return (double) rangeMinInc.invoke(fn);
            } catch (Throwable t) {
                return Double.NaN;
            }
        }

        double rangeMaxExc(DensityFunction fn) {
            try {
                return (double) rangeMaxExc.invoke(fn);
            } catch (Throwable t) {
                return Double.NaN;
            }
        }

        @Nullable
        DensityFunction rangeWhenIn(DensityFunction fn) {
            try {
                return (DensityFunction) rangeWhenIn.invoke(fn);
            } catch (Throwable t) {
                return null;
            }
        }

        @Nullable
        DensityFunction rangeWhenOut(DensityFunction fn) {
            try {
                return (DensityFunction) rangeWhenOut.invoke(fn);
            } catch (Throwable t) {
                return null;
            }
        }

        boolean isBlendDensity(DensityFunction fn) {
            return blendDensityClass != null && blendDensityInput != null && fn.getClass() == blendDensityClass;
        }

        @Nullable
        DensityFunction blendDensityInput(DensityFunction fn) {
            try {
                return (DensityFunction) blendDensityInput.invoke(fn);
            } catch (Throwable t) {
                return null;
            }
        }
    }
}

