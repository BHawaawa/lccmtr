package cn.lccmtr.mtr;

import java.lang.reflect.Method;

/** Optional reflection calls keep the dashboard alive across supported MTR patch versions. */
final class MtrOptional {
    private MtrOptional() { }
    static Object call(Object target, String method) {
        if (target == null) return null;
        try { return MtrAccess.call(target, method); }
        catch (RuntimeException ignored) { return null; }
    }
    static double number(Object target, String method, double fallback) {
        Object value = call(target, method);
        return value instanceof Number n ? n.doubleValue() : fallback;
    }
    static String string(Object target, String method, String fallback) {
        Object value = call(target, method);
        return value instanceof String s ? s : fallback;
    }
}
