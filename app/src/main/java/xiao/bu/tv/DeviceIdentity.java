package xiao.bu.tv;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * 设备指纹（仅用于服务端判断"是不是同一台机器"）。
 *
 * 组成：ANDROID_ID + 机身标识（FINGERPRINT/BRAND/DEVICE/BOARD/HARDWARE/MODEL 等）
 *       + 屏幕分辨率与密度，整体做 SHA-256，取前 32 位十六进制。
 *
 * 刻意【不】包含：App 版本、系统语言、时区、登录账号、时间。
 * 这些一变就会算成新设备，用户会被误判成换机而拿不到源。
 *
 * 局限（必须清楚）：
 *   - Android 8+ 的 ANDROID_ID 按「设备 + 签名」派生，同签名的重装不变，换签名会变。
 *   - 恢复出厂 / 换 ROM / 改机工具（Xposed 改 ANDROID_ID）都会让指纹变化。
 *     这是"抬高门槛"，不是不可伪造的身份凭证。
 *   - 真正的身份仍是服务端发的 token，指纹只做附加校验。
 */
public final class DeviceIdentity {
    private static final String PREFS = "device_identity";
    private static final String KEY_ID = "id";
    private static final String KEY_INFO = "info";

    private static volatile String cachedId;

    private DeviceIdentity() {
    }

    /** 32 位十六进制设备指纹；任何异常都返回空串（服务端会按"未上报"处理）。 */
    public static String id(Context context) {
        if (context == null) return "";
        String local = cachedId;
        if (local != null) return local;
        SharedPreferences prefs = prefs(context);
        String saved = prefs.getString(KEY_ID, "");
        if (saved.length() >= 8) {
            cachedId = saved;
            return saved;
        }
        String computed;
        try {
            computed = compute(context);
        } catch (Exception error) {
            return "";
        }
        if (computed.length() > 0) {
            prefs.edit().putString(KEY_ID, computed).apply();
            cachedId = computed;
        }
        return computed;
    }

    /** 给人看的机型摘要，例如 “Xiaomi MI 8 / Android 10”，服务端只用于人工辨识。 */
    public static String info(Context context) {
        if (context == null) return "";
        SharedPreferences prefs = prefs(context);
        String saved = prefs.getString(KEY_INFO, "");
        if (saved.length() > 0) return saved;
        String text;
        try {
            text = summarize();
        } catch (Exception error) {
            return "";
        }
        prefs.edit().putString(KEY_INFO, text).apply();
        return text;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String summarize() {
        String brand = safe(Build.MANUFACTURER);
        String model = safe(Build.MODEL);
        String name = model.length() == 0 ? brand
                : (brand.length() == 0 || model.toLowerCase(Locale.US).startsWith(brand.toLowerCase(Locale.US))
                ? model : brand + " " + model);
        String text = name + " / Android " + safe(Build.VERSION.RELEASE);
        return text.length() > 100 ? text.substring(0, 100) : text;
    }

    private static String compute(Context context) throws Exception {
        StringBuilder raw = new StringBuilder(160);
        raw.append("android_id=").append(androidId(context)).append('|');
        raw.append("fp=").append(safe(Build.FINGERPRINT)).append('|');
        raw.append("brand=").append(safe(Build.BRAND)).append('|');
        raw.append("device=").append(safe(Build.DEVICE)).append('|');
        raw.append("board=").append(safe(Build.BOARD)).append('|');
        raw.append("hardware=").append(safe(Build.HARDWARE)).append('|');
        raw.append("model=").append(safe(Build.MODEL)).append('|');
        raw.append("screen=").append(screen(context));

        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] bytes = digest.digest(raw.toString().getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            hex.append(Character.forDigit((value >> 4) & 0x0f, 16));
            hex.append(Character.forDigit(value & 0x0f, 16));
        }
        return hex.substring(0, 32);
    }

    private static String androidId(Context context) {
        try {
            String value = Settings.Secure.getString(
                    context.getContentResolver(), Settings.Secure.ANDROID_ID);
            return safe(value);
        } catch (Exception error) {
            return "";
        }
    }

    private static String screen(Context context) {
        try {
            WindowManager manager = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
            if (manager == null) return "";
            DisplayMetrics metrics = new DisplayMetrics();
            manager.getDefaultDisplay().getMetrics(metrics);
            return metrics.widthPixels + "x" + metrics.heightPixels + "@" + metrics.densityDpi;
        } catch (Exception error) {
            return "";
        }
    }

    private static String safe(String value) {
        return value == null ? "" : value.trim();
    }
}
