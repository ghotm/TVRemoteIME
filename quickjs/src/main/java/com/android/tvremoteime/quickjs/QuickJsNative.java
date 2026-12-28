package com.android.tvremoteime.quickjs;

/**
 * QuickJS-NG 原生桥（JNI）。所有方法除 create/destroy runtime 外都只在 quickjs-host 线程调用。
 * host 对象需要实现：
 * onHostCall(int, String, String, String)
 * onHostCallSync(int, String, String) -> String
 * onInvocationSettled(int, String, boolean, String)
 * onTimerSchedule(int, long, long, boolean)
 * onTimerCancel(int, long)
 * normalizeModule(int, String, String) -> String
 * loadModule(int, String) -> String
 */
public final class QuickJsNative {
    static {
        System.loadLibrary("quickjs_jni");
    }

    private QuickJsNative() { }

    public static native void nativeSetHost(Object host);
    public static native long nativeCreateRuntime();
    public static native void nativeDestroyRuntime(long runtime);
    public static native void nativeSetDeadline(long runtime, long durationMs);
    public static native long nativeCreateContext(long runtime, int contextId, String bootstrapJs);
    public static native void nativeDestroyContext(long context);
    public static native String nativeLoadEntry(long context, String moduleName);
    public static native void nativeCallExport(long context, String callId, String exportName,
                                               String argsJson, String envJson, String mode,
                                               String method, String group, String paramsJson);
    public static native void nativeResolveHostCall(long context, String callId, boolean ok, String payloadJson);
    public static native void nativeDeliverEvent(long context, String eventJson);
    public static native void nativeFireTimer(long context, long timerId);
}
