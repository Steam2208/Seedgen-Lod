package dev.seedgenlod.compat.dh;

import dev.seedgenlod.SeedgenLodMod;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves and adapts a shaderpack's vanilla {@code shadow_solid} / {@code shadow} program
 * into a DH-compatible shadow vertex/fragment pair when {@code dhShadow.enabled = false}
 * or {@code dh_shadow} is absent (e.g. Complementary, Photon, Sildur's, default Bliss).
 *
 * <p>Preserves the shaderpack's exact shadow projection and distortion math
 * ({@code shadowMapBias}, {@code distort_shadow_space}, {@code BiasShadowProjection}, etc.)
 * so near-ring LODs align 1:1 with vanilla chunks in {@code shadowtex0}/{@code shadowtex1}.</p>
 */
public final class SeedgenDhShadowSourceAdapter {
    private static final Pattern CUSTOM_ATTR_DECL = Pattern.compile(
            "(?m)^([ \\t]*)(?:layout\\s*\\([^)]*\\)\\s*)?(?:attribute|in)\\s+"
                    + "(float|int|uint|[iu]?vec[234])\\s+"
                    + "(mc_Entity|mc_midTexCoord|at_midBlock|at_tangent|at_velocity)\\s*;([ \\t]*)$"
    );

    private static final Pattern IMAGE_WRITE_CALL = Pattern.compile(
            "\\b(imageStore|imageAtomic(?:Max|Min|Add|Or|And|Xor|Exchange|CompSwap))\\s*\\("
    );

    private static final Pattern SIGNED_IMAGE_DECL = Pattern.compile(
            "\\biimage\\w*\\s+([A-Za-z_]\\w*)\\b"
    );

    private static final Pattern UNSIGNED_IMAGE_DECL = Pattern.compile(
            "\\buimage\\w*\\s+([A-Za-z_]\\w*)\\b"
    );

    private static final Pattern VERSION_LINE = Pattern.compile("(?m)^[ \\t]*#version\\s+([^\\r\\n]+)$");

    private static boolean resolverReflectInit = false;
    private static Field resolverField;
    private static Method resolveMethod;
    private static Object programIdShadowSolid;
    private static Object programIdShadow;
    private static Method psGetName;
    private static Method psGetVert;
    private static Method psGetDirectives;

    private SeedgenDhShadowSourceAdapter() {
    }

    /**
     * Holds an adapted shadow program candidate paired with its original Iris {@code ProgramSource}
     * (used only for {@code ProgramDirectives} and {@code createDHFramebufferShadow}).
     */
    public record AdaptedShadowSource(
            Object baseProgramSource,
            Object directives,
            String name,
            String vertexSource,
            String fragmentSource
    ) {
    }

    @Nullable
    public static AdaptedShadowSource resolveFallbackShadowSource(Object pipeline) {
        if (pipeline == null || !ensureReflection(pipeline.getClass())) {
            return null;
        }
        try {
            Object resolver = resolverField.get(pipeline);
            if (resolver == null) {
                return null;
            }
            @SuppressWarnings("unchecked")
            Optional<Object> srcOpt = (Optional<Object>) resolveMethod.invoke(resolver, programIdShadowSolid);
            if (srcOpt == null || srcOpt.isEmpty()) {
                @SuppressWarnings("unchecked")
                Optional<Object> baseOpt = (Optional<Object>) resolveMethod.invoke(resolver, programIdShadow);
                srcOpt = baseOpt;
            }
            if (srcOpt == null || srcOpt.isEmpty()) {
                return null;
            }
            Object src = srcOpt.get();
            @SuppressWarnings("unchecked")
            Optional<String> vertOpt = (Optional<String>) psGetVert.invoke(src);
            if (vertOpt == null || vertOpt.isEmpty()) {
                return null;
            }
            String origName = String.valueOf(psGetName.invoke(src));
            Object directives = psGetDirectives.invoke(src);
            String adaptedVert = adaptShadowVertexSource(vertOpt.get());
            String synthFrag = buildSyntheticShadowFragmentShader(adaptedVert);
            return new AdaptedShadowSource(
                    src,
                    directives,
                    "seedgen_dh_shadow_from_" + origName,
                    adaptedVert,
                    synthFrag
            );
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.warn("Failed resolving vanilla shadow fallback shader for near-ring LODs", t);
            return null;
        }
    }

    /**
     * Replaces vanilla/Iris custom vertex attributes unavailable in DH geometry with zeroed globals
     * and strips colored-lighting image writes so LOD geometry cannot corrupt voxel light maps.
     */
    public static String adaptShadowVertexSource(String rawVert) {
        if (rawVert == null || rawVert.isEmpty()) {
            return "";
        }
        String withoutAttrs = replaceCustomAttributes(rawVert);
        return neutralizeImageWrites(withoutAttrs);
    }

    /**
     * Builds a minimal opaque depth-only fragment shader compatible with the GLSL profile
     * declared at the top of {@code adaptedVert}.
     */
    public static String buildSyntheticShadowFragmentShader(String adaptedVert) {
        String versionTag = extractVersionTag(adaptedVert);
        boolean useCoreOut = isCoreProfileOrGlsl330WithoutCompat(versionTag);
        String header = versionTag != null ? ("#version " + versionTag) : "#version 120";
        if (useCoreOut) {
            return header + "\n"
                    + "/* DRAWBUFFERS:0 */\n"
                    + "layout(location = 0) out vec4 seedgenShadowColor0;\n"
                    + "void main() {\n"
                    + "    seedgenShadowColor0 = vec4(0.0, 0.0, 0.0, 1.0);\n"
                    + "}\n";
        }
        return header + "\n"
                + "/* DRAWBUFFERS:0 */\n"
                + "void main() {\n"
                + "    gl_FragData[0] = vec4(0.0, 0.0, 0.0, 1.0);\n"
                + "}\n";
    }

    private static String replaceCustomAttributes(String source) {
        Matcher m = CUSTOM_ATTR_DECL.matcher(source);
        StringBuilder sb = new StringBuilder(source.length());
        while (m.find()) {
            String indent = m.group(1);
            String type = m.group(2);
            String name = m.group(3);
            String trailing = m.group(4);
            String init = defaultLiteralForAttribute(type, name);
            m.appendReplacement(sb, Matcher.quoteReplacement(indent + type + " " + name + " = " + init + ";" + trailing));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String defaultLiteralForAttribute(String type, String name) {
        if ("at_tangent".equals(name) && "vec4".equals(type)) {
            return "vec4(1.0, 0.0, 0.0, 1.0)";
        }
        if (type.startsWith("i")) {
            return type.equals("int") ? "0" : (type + "(0)");
        }
        if (type.startsWith("u")) {
            return type.equals("uint") ? "0u" : (type + "(0u)");
        }
        return type.equals("float") ? "0.0" : (type + "(0.0)");
    }

    private static String neutralizeImageWrites(String source) {
        Matcher m = IMAGE_WRITE_CALL.matcher(source);
        if (!m.find()) {
            return source;
        }
        StringBuilder out = new StringBuilder(source.length());
        int cursor = 0;
        m.reset();
        while (m.find()) {
            int start = m.start();
            if (start < cursor) {
                continue;
            }
            int openParen = m.end() - 1;
            int closeParen = findMatchingParen(source, openParen);
            if (closeParen < 0) {
                continue;
            }
            out.append(source, cursor, start);
            String fn = m.group(1);
            boolean standaloneStmt = isFollowedBySemicolon(source, closeParen + 1)
                    && !isPrecededByExpressionContext(source, start);
            if ("imageStore".equals(fn) || standaloneStmt) {
                // Leave trailing ';' so it compiles cleanly even inside an unbraced if (...) branch.
                out.append("0");
            } else {
                out.append(isSignedAtomicContext(source, start, openParen, closeParen) ? "0" : "0u");
            }
            cursor = closeParen + 1;
        }
        out.append(source, cursor, source.length());
        return out.toString();
    }

    private static boolean isPrecededByExpressionContext(String s, int start) {
        int i = start - 1;
        while (i >= 0 && Character.isWhitespace(s.charAt(i))) {
            i--;
        }
        if (i < 0) {
            return false;
        }
        char c = s.charAt(i);
        if (c == '=' || c == '(' || c == ',' || c == '?' || c == ':'
                || c == '+' || c == '-' || c == '*' || c == '/' || c == '%'
                || c == '&' || c == '|' || c == '^' || c == '<' || c == '>'
                || c == '!' || c == '~' || c == '[') {
            return true;
        }
        if (Character.isJavaIdentifierPart(c)) {
            int wordEnd = i + 1;
            int wordStart = i;
            while (wordStart > 0 && Character.isJavaIdentifierPart(s.charAt(wordStart - 1))) {
                wordStart--;
            }
            String word = s.substring(wordStart, wordEnd);
            return "return".equals(word);
        }
        return false;
    }

    private static boolean isSignedAtomicContext(String source, int callStart, int openParen, int closeParen) {
        String args = source.substring(openParen + 1, closeParen);
        int comma = args.indexOf(',');
        String firstArg = (comma >= 0 ? args.substring(0, comma) : args).trim();
        if (!firstArg.isEmpty()) {
            Matcher uMatcher = UNSIGNED_IMAGE_DECL.matcher(source);
            while (uMatcher.find()) {
                if (firstArg.equals(uMatcher.group(1))) {
                    return false;
                }
            }
            Matcher iMatcher = SIGNED_IMAGE_DECL.matcher(source);
            while (iMatcher.find()) {
                if (firstArg.equals(iMatcher.group(1))) {
                    return true;
                }
            }
        }
        int lineStart = source.lastIndexOf('\n', Math.max(0, callStart - 1)) + 1;
        String prefix = source.substring(lineStart, callStart).trim();
        return prefix.startsWith("int ") || prefix.startsWith("int\t");
    }

    private static int findMatchingParen(String s, int openIdx) {
        int depth = 0;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    private static boolean isFollowedBySemicolon(String s, int idx) {
        int i = idx;
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
            i++;
        }
        return i < s.length() && s.charAt(i) == ';';
    }

    @Nullable
    private static String extractVersionTag(String src) {
        Matcher m = VERSION_LINE.matcher(src);
        return m.find() ? m.group(1).trim() : null;
    }

    private static boolean isCoreProfileOrGlsl330WithoutCompat(@Nullable String versionTag) {
        if (versionTag == null) {
            return false;
        }
        String lower = versionTag.toLowerCase(Locale.ROOT);
        if (lower.contains("compatibility")) {
            return false;
        }
        if (lower.contains("core")) {
            return true;
        }
        int numEnd = 0;
        while (numEnd < lower.length() && Character.isDigit(lower.charAt(numEnd))) {
            numEnd++;
        }
        if (numEnd == 0) {
            return false;
        }
        try {
            return Integer.parseInt(lower.substring(0, numEnd)) >= 330;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static synchronized boolean ensureReflection(Class<?> pipeClass) {
        if (resolverReflectInit) {
            return resolverField != null && resolveMethod != null;
        }
        resolverReflectInit = true;
        try {
            Class<?> irisPipeClass = Class.forName("net.irisshaders.iris.pipeline.IrisRenderingPipeline");
            if (!irisPipeClass.isAssignableFrom(pipeClass)) {
                return false;
            }
            resolverField = irisPipeClass.getDeclaredField("resolver");
            resolverField.setAccessible(true);
            Class<?> pfrClass = Class.forName("net.irisshaders.iris.shaderpack.programs.ProgramFallbackResolver");
            Class<Enum> pidClass = (Class<Enum>) Class.forName("net.irisshaders.iris.shaderpack.loading.ProgramId");
            resolveMethod = pfrClass.getMethod("resolve", pidClass);
            programIdShadowSolid = Enum.valueOf(pidClass, "ShadowSolid");
            programIdShadow = Enum.valueOf(pidClass, "Shadow");

            Class<?> psClass = Class.forName("net.irisshaders.iris.shaderpack.programs.ProgramSource");
            psGetName = psClass.getMethod("getName");
            psGetVert = psClass.getMethod("getVertexSource");
            psGetDirectives = psClass.getMethod("getDirectives");
            return true;
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.warn("Failed initializing fallback shadow reflection handles", t);
            resolverField = null;
            resolveMethod = null;
            return false;
        }
    }
}

