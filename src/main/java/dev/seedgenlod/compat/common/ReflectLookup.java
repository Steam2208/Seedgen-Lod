package dev.seedgenlod.compat.common;

import dev.seedgenlod.SeedgenLodMod;

import javax.annotation.Nullable;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Shared {@link MethodHandle}-based reflection helper and unified logging utilities
 * for optional compat bridges. Missing optional classes log at DEBUG; unexpected
 * linkage/invocation failures log cleanly without spamming per-frame logs.
 */
public final class ReflectLookup {
    private static final MethodHandles.Lookup LOOKUP = MethodHandles.lookup();

    private ReflectLookup() {
    }

    @Nullable
    public static Class<?> findClass(String className) {
        try {
            return Class.forName(className);
        } catch (ClassNotFoundException e) {
            SeedgenLodMod.LOGGER.debug("Optional compat class not present: {}", className);
            return null;
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.debug("Failed loading optional compat class {}: {}", className, t.toString());
            return null;
        }
    }

    @Nullable
    public static Class<?> findClass(String className, boolean initialize, ClassLoader loader) {
        try {
            return Class.forName(className, initialize, loader);
        } catch (ClassNotFoundException e) {
            SeedgenLodMod.LOGGER.debug("Optional compat class not present: {}", className);
            return null;
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.debug("Failed loading optional compat class {}: {}", className, t.toString());
            return null;
        }
    }

    @Nullable
    public static MethodHandle findStatic(Class<?> owner, String name, Class<?>... params) {
        try {
            Method m = owner.getMethod(name, params);
            m.setAccessible(true);
            return toGeneric(LOOKUP.unreflect(m));
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.debug("Missing compat static method {}.{}: {}", owner.getName(), name, t.toString());
            return null;
        }
    }

    @Nullable
    public static MethodHandle findVirtual(Class<?> owner, String name, Class<?>... params) {
        try {
            Method m = owner.getMethod(name, params);
            m.setAccessible(true);
            return toGeneric(LOOKUP.unreflect(m));
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.debug("Missing compat virtual method {}.{}: {}", owner.getName(), name, t.toString());
            return null;
        }
    }

    @Nullable
    public static MethodHandle findDeclaredMethod(Class<?> owner, String name, Class<?>... params) {
        try {
            Method m = owner.getDeclaredMethod(name, params);
            m.setAccessible(true);
            return toGeneric(LOOKUP.unreflect(m));
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.debug("Missing compat declared method {}.{}: {}", owner.getName(), name, t.toString());
            return null;
        }
    }

    @Nullable
    public static MethodHandle findConstructor(Class<?> owner, Class<?>... params) {
        try {
            Constructor<?> c = owner.getConstructor(params);
            c.setAccessible(true);
            return toGeneric(LOOKUP.unreflectConstructor(c));
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.debug("Missing compat constructor {}: {}", owner.getName(), t.toString());
            return null;
        }
    }

    @Nullable
    public static MethodHandle findFieldGetter(Class<?> owner, String name) {
        try {
            Field f = owner.getDeclaredField(name);
            f.setAccessible(true);
            return toGeneric(LOOKUP.unreflectGetter(f));
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.debug("Missing compat field {}.{}: {}", owner.getName(), name, t.toString());
            return null;
        }
    }

    @Nullable
    public static Object readStaticField(Class<?> owner, String name) {
        try {
            Field f = owner.getField(name);
            f.setAccessible(true);
            return f.get(null);
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.debug("Missing compat static field {}.{}: {}", owner.getName(), name, t.toString());
            return null;
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Nullable
    public static Object readEnum(Class<?> enumClass, String constant) {
        if (!enumClass.isEnum()) {
            return null;
        }
        try {
            return Enum.valueOf((Class<Enum>) enumClass, constant);
        } catch (Throwable t) {
            SeedgenLodMod.LOGGER.debug("Missing compat enum constant {}.{}: {}", enumClass.getName(), constant, t.toString());
            return null;
        }
    }

    public static void warnOnce(AtomicBoolean warnedFlag, String message, Throwable t) {
        if (warnedFlag.compareAndSet(false, true)) {
            SeedgenLodMod.LOGGER.warn(message, t);
        }
    }

    public static void warnThrottled(AtomicInteger counter, int limit, String message, Object... args) {
        if (counter.incrementAndGet() <= limit) {
            SeedgenLodMod.LOGGER.warn(message, args);
        }
    }

    private static MethodHandle toGeneric(MethodHandle handle) {
        MethodHandle fixed = handle.asFixedArity();
        return fixed.asType(MethodType.genericMethodType(fixed.type().parameterCount()));
    }
}

