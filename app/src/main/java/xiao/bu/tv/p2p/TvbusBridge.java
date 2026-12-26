package xiao.bu.tv.p2p;

import android.content.Context;
import android.util.Log;

import xiao.bu.tv.tvbus.TvbusPlayer;

import java.io.IOException;
import java.util.Locale;

/**
 * Bridges tvbus:// channel URLs to the ORIGINAL author's TvbusPlayer
 * (bytecode extracted from the reference APK, packaged in
 * app/libs/ntv-tvbus-app.jar).
 *
 * TvbusPlayer replicates the reference behavior exactly:
 *   1. loadLibrary(tvcore) + loadLibrary(p2pcdn) + AccelEngine.ensureReady
 *   2. TVCore listener + AccelEngine.installTvbusHook + startService(TVService)
 *   3. TVService thread configures the engine the way the reference does:
 *      playPort=7892, servPort=0, runningMode=1
 *   4. resolveToSop decrypts tvbus:// and rewrites the broker address to a
 *      local TvbusBrokerProxy port (setBrokerMode/setVstMode); without this
 *      rewrite sop://127.0.0.1:53812 addresses have no listener.
 *   5. onPrepared returns a JSON; TvbusPlayer extracts the http/hls URL.
 */
public final class TvbusBridge {
    private static final String TAG = "TvbusBridge";

    private TvbusBridge() {
    }

    /**
     * Matches the SDK's TvbusAddr: tvbus:// with optional digit suffix
     * (tvbus1:// … tvbus9://), plus plain sop:// broker addresses.
     */
    public static boolean isTvbusUrl(String url) {
        if (url == null) return false;
        String value = url.trim();
        if (value.length() < 6) return false;
        // Plain sop:// broker addresses are resolved by the same original
        // TvbusPlayer flow (broker rewrite + engine start), so route them here.
        if (value.regionMatches(true, 0, "sop://", 0, 6)) return true;
        if (value.length() < 9) return false;
        if (!value.regionMatches(true, 0, "tvbus", 0, 5)) return false;
        int index = 5;
        while (index < value.length()
                && value.charAt(index) >= '0' && value.charAt(index) <= '9') {
            index++;
        }
        return value.regionMatches(true, index, "://", 0, 3);
    }

    /**
     * Resolves a tvbus:// URL to a local playback URL via the original
     * TvbusPlayer. Blocking (up to ~20 s); call from a background thread.
     */
    public static String resolve(Context context, String url) throws IOException {
        Context app = context.getApplicationContext();
        Log.i(TAG, "TvbusPlayer.prepare: " + url);
        String resolved = TvbusPlayer.prepare(app, url.trim());
        if (resolved == null) {
            String reason = TvbusPlayer.lastError;
            throw new IOException("TVBus 解析失败" + (reason != null && reason.length() > 0
                    ? ": " + reason : "（节点未返回播放地址）"));
        }
        Log.i(TAG, "TvbusPlayer resolved: " + resolved);
        return resolved;
    }

    /** Stops playback and shuts down the broker proxy. */
    public static void shutdown(Context context) {
        try {
            TvbusPlayer.release(context.getApplicationContext());
        } catch (Throwable error) {
            Log.w(TAG, "TvbusPlayer release failed", error);
        }
    }
}
