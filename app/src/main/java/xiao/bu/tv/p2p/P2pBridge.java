package xiao.bu.tv.p2p;

import android.content.Context;
import android.util.Log;

import com.forcetech.service.P2pPlayer;

import java.io.IOException;
import java.util.Locale;

/**
 * Bridges p2p://p3p://p4p://p5p://p6p:// channel URLs to the official ForceTV SDK
 * (tvbus-sdk.jar + armeabi-v7a libp2p.so / libp3p.so). P2pPlayer.prepare
 * binds P2PService (9906) or P3PService (9907), waits for the local proxy,
 * issues switch_chan and returns http://127.0.0.1:{port}/{id}.ts.
 */
public final class P2pBridge {
    private static final String TAG = "P2pBridge";

    private P2pBridge() {
    }

    public static boolean isP2pUrl(String url) {
        if (url == null) return false;
        String value = url.trim().toLowerCase(Locale.US);
        return value.startsWith("p2p://") || value.startsWith("p3p://")
                || value.startsWith("p4p://") || value.startsWith("p5p://")
                || value.startsWith("p6p://")
                // mitv:// 是 p2p:// 的伪装写法，仍走同一套 P2P 引擎。
                || value.startsWith("mitv://");
    }

    /**
     * mitv:// 只是伪装前缀（实际内容就是 p2p:// 地址），交给 SDK 前必须还原，
     * 否则 ForceTV 无法识别协议。
     */
    static String engineUrl(String url) {
        String trimmed = url == null ? "" : url.trim();
        if (trimmed.regionMatches(true, 0, MITV_PREFIX, 0, MITV_PREFIX.length()))
            return "p2p://" + trimmed.substring(MITV_PREFIX.length());
        return trimmed;
    }

    private static final String MITV_PREFIX = "mitv://";

    private static String protocolLabel(String url) {
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("(?i)^p([2-8])p://").matcher(url == null ? "" : url.trim());
        return matcher.find() ? "P" + matcher.group(1) + "P" : "P2P";
    }

    /**
     * Whether the ForceTV native engine for a scheme can actually be loaded.
     *
     * <p>The SDK's ForceTV.start(String scheme, ...) performs
     * System.loadLibrary(scheme); if that library is missing or has unresolved
     * dependencies the bind still "succeeds" but the Java object stays without a
     * native implementation. PxPService.onUnbind then calls ForceTV.stop() and
     * the resulting UnsatisfiedLinkError is thrown from ActivityThread and kills
     * the process. Loading the library ourselves first turns that hard crash into
     * a normal, catchable error.
     */
    private static boolean loadable(String library) {
        try {
            System.loadLibrary(library);
            return true;
        } catch (Throwable error) {
            Log.e(TAG, "ForceTV native library \"" + library + "\" unavailable", error);
            return false;
        }
    }

    /** Set once this process bound an engine service that really started. */
    private static volatile boolean sEngineBound;

    /**
     * Resolves a pXp:// URL to a local playback URL via the SDK.
     * Blocking; call from a background thread.
     */
    public static String resolve(Context context, String url) throws IOException {
        Context app = context.getApplicationContext();
        String label = protocolLabel(url);
        String trimmed = engineUrl(url);
        Log.i(TAG, "P2pPlayer.prepare: " + trimmed);
        // ForceTV maps p2p -> libp2p.so; fail early (and safely) when the ABI is
        // missing that library instead of letting onUnbind crash the app.
        if (!loadable("p2p")) {
            throw new IOException(label + " 引擎不可用：当前 ABI 缺少 P2P 原生库");
        }
        // Engine startup can be slow right after switching services (e.g. P2P 9906
        // stopping while P3P 9907 starts); retry once before reporting failure.
        String resolved = P2pPlayer.prepare(app, trimmed);
        if (resolved == null) {
            String reason = P2pPlayer.lastError;
            Log.w(TAG, "prepare failed (" + label + "), retrying once: " + reason);
            // Unbinding an engine that never started crashes inside onUnbind
            // (ForceTV.stop() without a native implementation), so only release
            // when a previous bind actually worked.
            if (sEngineBound && !isLinkFailure(reason)) {
                P2pPlayer.release(app);
            }
            try {
                Thread.sleep(500L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            resolved = P2pPlayer.prepare(app, trimmed);
        }
        if (resolved == null) {
            String reason = P2pPlayer.lastError;
            throw new IOException(label + " 解析失败" + (reason != null && reason.length() > 0
                    ? ": " + reason : "（引擎未就绪或切台失败）"));
        }
        sEngineBound = true;
        Log.i(TAG, "P2pPlayer resolved: " + resolved);
        return resolved;
    }

    /** True when the reported failure is a native-link problem, not a slow engine. */
    private static boolean isLinkFailure(String reason) {
        if (reason == null) return false;
        return reason.contains("UnsatisfiedLinkError")
                || reason.contains("dlopen failed")
                || reason.contains("library not found");
    }

    /** Releases the bound engine service, e.g. when playback stops. */
    public static void shutdown(Context context) {
        if (!sEngineBound) return;
        sEngineBound = false;
        try {
            P2pPlayer.release(context.getApplicationContext());
        } catch (Throwable error) {
            Log.w(TAG, "P2pPlayer release failed", error);
        }
    }
}
