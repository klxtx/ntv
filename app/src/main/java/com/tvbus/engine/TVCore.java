package com.tvbus.engine;

import android.content.Context;
import android.util.Log;

/**
 * TVCore 封装：32 位老 TVBUS/SOP 链路（{@code lib/armeabi-v7a/libtvcore.so}），
 * 供 tvbus-sdk.jar 中的 {@code TvbusPlayer} / {@code TVService} 调用。
 * JNI 名称写死为 Java_com_tvbus_engine_TVCore_xxx，故类名/方法名不可改。
 */
public final class TVCore {
    public static final String TAG = "TVCore";

    private static TVCore inst;
    private static long nativeHandle;
    /** 实例 handle：配置/鉴权/init/run/start 用（真 App 一致）。 */
    private long handle;
    private TVListener tvListener;

    static {
        // 32 位最终版：仅加载 APK 自带 armeabi-v7a/libtvcore.so（老 TVBUS/SOP 链路）。
        try {
            System.loadLibrary("tvcore");
            Log.i(TAG, "loadLibrary(tvcore) OK（32位老引擎）");
        } catch (Throwable error) {
            Log.e(TAG, "loadLibrary(tvcore) FAILED", error);
        }
    }

    private TVCore() {
        handle = initialise();
        Log.i(TAG, "ctor initialise() -> handle=" + handle);
    }

    public static synchronized TVCore getInstance() {
        if (inst == null) {
            TVCore core = new TVCore();
            inst = core;
            nativeHandle = core.initialise();
            Log.i(TAG, "getInstance() nativeHandle=" + nativeHandle);
        }
        return inst;
    }

    // ---- native 声明：与 668 so 的 29 个导出一一对应，签名不可改 ----
    private native long initialise();
    private native int init(long handle, Context context);
    private native int run(long handle);
    private native void quit(long handle);
    private native void setPlayPort(long handle, int port);
    private native int getPlayPort(long handle);
    private native void setServPort(long handle, int port);
    private native void setRunningMode(long handle, int mode);
    private native String getVersion(long handle);
    private native void setListener(long handle, TVListener listener);
    private native void start(long handle, String url);
    private native void start2(long handle, String url, String extra);
    private native void stop(long handle);
    private native void stop2(long handle);
    private native void setOption(long handle, String key, String value);
    private native String description(long handle);
    private native String diagnose(long handle);
    private native void setAuthUrl(long handle, String authUrl);
    private native void setUsername(long handle, String name);
    private native void setPassword(long handle, String password);
    private native void setMKBroker(long handle, String broker);
    private native String err2String(long handle, int code);
    private native void setSockPath(long handle, String path);
    private native String getSockPath(long handle);
    private native void setDomainSuffix(long handle, String suffix);
    private native void setTCPOnly(long handle, int on);
    private native void setTotalConns(long handle, int n);
    private native void setInboundConns(long handle, int n);
    private native void setUrl(long handle, String url);

    // ---- 老 TVCore 兼容 API（TvbusPlayer / TVService 依赖）----
    public String err2String(int code) {
        try { return err2String(nativeHandle, code); }
        catch (Throwable e) { return "ERR " + e; }
    }

    public int init(Context context) {
        try { return init(handle, context.getApplicationContext()); }
        catch (Throwable e) { Log.w(TAG, "init failed", e); return -1; }
    }

    public void quit() {
        try { quit(nativeHandle); } catch (Throwable ignored) {}
    }

    public int run() {
        try { return run(handle); } catch (Throwable e) { Log.w(TAG, "run failed", e); return -1; }
    }

    public void setPlayPort(int port) {
        try { setPlayPort(nativeHandle, port); } catch (Throwable ignored) {}
    }

    public void setRunningMode(int mode) {
        try { setRunningMode(nativeHandle, mode); } catch (Throwable ignored) {}
    }

    public void setServPort(int port) {
        try { setServPort(nativeHandle, port); } catch (Throwable ignored) {}
    }

    public void setTVListener(TVListener l) {
        this.tvListener = l;
        try { setListener(handle, l); } catch (Throwable ignored) {}
    }

    public void start(String url) {
        try { start(handle, url); } catch (Throwable e) { Log.w(TAG, "start failed", e); }
    }

    public void start(String url, String extra) {
        try { start2(handle, url, extra); } catch (Throwable e) { Log.w(TAG, "start2 failed", e); }
    }

    public void stop() {
        try { stop(handle); } catch (Throwable ignored) {}
    }

}
