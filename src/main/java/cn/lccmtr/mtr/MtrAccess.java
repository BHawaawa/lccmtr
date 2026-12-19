package cn.lccmtr.mtr;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/** Access to non-public members of the bundled MTR 4.0.5 core. MTR symbols are not Minecraft mappings. */
final class MtrAccess {
    private record Member(Class<?> owner, String name, List<Class<?>> arguments) { }
    private static final ConcurrentHashMap<Member, Field> FIELDS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Member, Method> METHODS = new ConcurrentHashMap<>();

    private MtrAccess() { }

    static Class<?> type(String name) {
        try { return Class.forName(name, false, MtrAccess.class.getClassLoader()); }
        catch (ReflectiveOperationException e) { throw new IllegalStateException(name, e); }
    }

    static Field field(Class<?> owner, String name) {
        return FIELDS.computeIfAbsent(new Member(owner, name, List.of()), key -> {
            for (Class<?> cursor = key.owner(); cursor != null; cursor = cursor.getSuperclass()) {
                try {
                    Field field = cursor.getDeclaredField(key.name());
                    field.setAccessible(true);
                    return field;
                } catch (NoSuchFieldException ignored) { }
            }
            throw new IllegalStateException(key.owner().getName() + "." + key.name());
        });
    }

    static Object get(Object object, String name) {
        return get(object.getClass(), object, name);
    }

    static Object get(Class<?> owner, Object object, String name) {
        try { return field(owner, name).get(object); }
        catch (ReflectiveOperationException e) { throw new IllegalStateException(name, e); }
    }

    static void set(Object object, String name, Object value) {
        try { field(object.getClass(), name).set(object, value); }
        catch (ReflectiveOperationException e) { throw new IllegalStateException(name, e); }
    }

    static Object call(Object object, String name) {
        return call(object, name, new Class<?>[0]);
    }

    static Object call(Object object, String name, Class<?>[] types, Object... values) {
        Class<?> owner = object instanceof Class<?> cls ? cls : object.getClass();
        Method method = METHODS.computeIfAbsent(new Member(owner, name, List.copyOf(Arrays.asList(types))), key -> {
            for (Class<?> cursor = key.owner(); cursor != null; cursor = cursor.getSuperclass()) {
                try {
                    Method found = cursor.getDeclaredMethod(key.name(), types);
                    found.setAccessible(true);
                    return found;
                } catch (NoSuchMethodException ignored) { }
            }
            throw new IllegalStateException(key.owner().getName() + "." + key.name());
        });
        try { return method.invoke(object instanceof Class<?> ? null : object, values); }
        catch (ReflectiveOperationException e) { throw new IllegalStateException(name, e); }
    }

    static Object create(Class<?> type, Class<?>[] signature, Object... arguments) {
        try {
            Constructor<?> constructor = type.getConstructor(signature);
            return constructor.newInstance(arguments);
        } catch (ReflectiveOperationException e) { throw new IllegalStateException(type.getName(), e); }
    }

    static long id(Object object) { return ((Number) call(object, "getId")).longValue(); }
    static double number(Object object, String method) { return ((Number) call(object, method)).doubleValue(); }
    static double progress(Object vehicle) { return ((Number) get(vehicle, "railProgress")).doubleValue(); }
    static double speed(Object vehicle) { return ((Number) get(vehicle, "speed")).doubleValue(); }
    static boolean flag(Object object, String method) { return (Boolean) call(object, method); }
    static List<?> path(Object vehicle) { return (List<?>) get(get(vehicle, "vehicleExtraData"), "immutablePath"); }
}
