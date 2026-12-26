package xiao.bu.tv;

import android.content.Context;
import java.io.File;
import java.util.Locale;

/**
 * Reports whether this installation ships the P2P/TVBus native engine.
 *
 * 32 位 (armeabi-v7a) 包带 libp2p/libtvcore；64 位 (arm64-v8a) 包历史上两者都不带。
 * 现在 64 位包补上了 arm64 版 libtvcore.so（来自第三方 TVBus SDK，JNI 类名一致），
 * 因此 P2P 与 TVBus 必须分开判定：64 位包可以播 tvbus://、sop://，但仍不能播
 * p2p://…p6p://、mitv://（那些依赖 libp2p/libtvcore 的 P2P 通道）。
 *
 * 频道列表据此过滤，缓存指纹也包含该状态，升级后会自动按可播协议重建目录。
 */
public final class EngineProtocolSupport {
    private static volatile Boolean cachedTvbus;
    private static volatile Boolean cachedP2p;
    private static volatile Boolean cachedP3p;

    private EngineProtocolSupport() {
    }

    /** True when libtvcore.so ships with this ABI (arm32 and arm64 builds). */
    public static boolean hasTvbusEngine(Context context) {
        Boolean cachedValue = cachedTvbus;
        if (cachedValue != null) {
            return cachedValue.booleanValue();
        }
        synchronized (EngineProtocolSupport.class) {
            if (cachedTvbus == null) {
                cachedTvbus = Boolean.valueOf(libraryExists(context, "libtvcore.so"));
            }
            return cachedTvbus.booleanValue();
        }
    }

    /**
     * True when libp2p.so ships with this ABI. Since 2.4.6 the arm64 package
     * ships a clean-room 64-bit libp2p.so, so both ABI flavors can play
     * p2p:// and mitv://.
     */
    public static boolean hasP2pEngine(Context context) {
        Boolean cachedValue = cachedP2p;
        if (cachedValue != null) {
            return cachedValue.booleanValue();
        }
        synchronized (EngineProtocolSupport.class) {
            if (cachedP2p == null) {
                cachedP2p = Boolean.valueOf(libraryExists(context, "libp2p.so"));
            }
            return cachedP2p.booleanValue();
        }
    }

    /** True when the p3p…p6p family libraries ship with this ABI (arm32 only). */
    public static boolean hasP3pFamilyEngine(Context context) {
        Boolean cachedValue = cachedP3p;
        if (cachedValue != null) {
            return cachedValue.booleanValue();
        }
        synchronized (EngineProtocolSupport.class) {
            if (cachedP3p == null) {
                cachedP3p = Boolean.valueOf(libraryExists(context, "libp3p.so"));
            }
            return cachedP3p.booleanValue();
        }
    }

    private static boolean libraryExists(Context context, String name) {
        android.content.pm.ApplicationInfo info;
        try {
            info = context.getApplicationInfo();
        } catch (Throwable ignored) {
            return false;
        }
        if (info == null) {
            return false;
        }
        // 1) 传统打包（minSdk < 23）：.so 在安装时解压到 nativeLibraryDir。
        try {
            String dir = info.nativeLibraryDir;
            if (dir != null && dir.length() > 0 && new File(dir, name).isFile()) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        // 2) minSdk >= 23 的包默认 android:extractNativeLibs="false"：.so 原样
        //    留在 APK 里，由动态链接器直接 mmap，nativeLibraryDir 是空目录。
        //    这时必须查 APK（以及 split APK）里的 lib/<abi>/<name>，否则会误判
        //    成"没有 P2P/TVBus 引擎"，把 tvbus://、sop://、p2p://、169 源全部过滤掉。
        for (String apk : apkPaths(info)) {
            if (apkContainsLibrary(apk, name)) {
                return true;
            }
        }
        return false;
    }

    private static java.util.List<String> apkPaths(android.content.pm.ApplicationInfo info) {
        java.util.List<String> paths = new java.util.ArrayList<String>(2);
        if (info.sourceDir != null && info.sourceDir.length() > 0) {
            paths.add(info.sourceDir);
        }
        if (info.splitSourceDirs != null) {
            for (String split : info.splitSourceDirs) {
                if (split != null && split.length() > 0) paths.add(split);
            }
        }
        return paths;
    }

    private static boolean apkContainsLibrary(String apkPath, String name) {
        java.util.zip.ZipFile zip = null;
        try {
            zip = new java.util.zip.ZipFile(apkPath);
            String suffix = "/" + name;
            java.util.Enumeration<? extends java.util.zip.ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                String entryName = entries.nextElement().getName();
                if (entryName.startsWith("lib/") && entryName.endsWith(suffix)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (zip != null) {
                try {
                    zip.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return false;
    }

    /** True when the URL needs the TVBus engine (libtvcore.so). */
    public static boolean needsTvbusEngine(String url) {
        if (url == null) {
            return false;
        }
        String value = url.trim().toLowerCase(Locale.US);
        return isTvbusScheme(value) || value.startsWith("sop://");
    }

    /** True when the URL needs the P2P engine (libp2p 的 p2p:// 通道)。 */
    public static boolean needsP2pEngine(String url) {
        if (url == null) {
            return false;
        }
        String value = url.trim().toLowerCase(Locale.US);
        return value.startsWith("p2p://")
                // mitv:// 只是 p2p:// 的伪装前缀，同样依赖 P2P 引擎。
                || value.startsWith("mitv://");
    }

    /** True when the URL uses the p3p…p6p family (separate / 32-bit only libs). */
    public static boolean needsP3pFamilyEngine(String url) {
        if (url == null) {
            return false;
        }
        String value = url.trim().toLowerCase(Locale.US);
        return value.startsWith("p3p://") || value.startsWith("p4p://")
                || value.startsWith("p5p://") || value.startsWith("p6p://");
    }

    /** True when the URL needs any native engine. */
    public static boolean needsEngine(String url) {
        return needsTvbusEngine(url) || needsP2pEngine(url) || needsP3pFamilyEngine(url);
    }

    /** False when the channel must be hidden (engine missing on this ABI). */
    public static boolean supported(Context context, String url) {
        if (needsTvbusEngine(url)) {
            return hasTvbusEngine(context);
        }
        if (needsP2pEngine(url)) {
            return hasP2pEngine(context);
        }
        if (needsP3pFamilyEngine(url)) {
            return hasP3pFamilyEngine(context);
        }
        return true;
    }

    /** tvbus:// 及带数字后缀的 tvbus1:// … tvbus9://。 */
    private static boolean isTvbusScheme(String value) {
        if (!value.startsWith("tvbus")) {
            return false;
        }
        int index = 5;
        while (index < value.length() && Character.isDigit(value.charAt(index))) {
            index++;
        }
        return value.startsWith("://", index);
    }
}
