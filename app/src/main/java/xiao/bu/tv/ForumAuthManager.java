package xiao.bu.tv;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Discuz 论坛登录与会话管理。
 *
 * 服务端接口由 Discuz 根目录下的 ntv_api.php 提供（见 ntv_server/ 目录）：
 *   login / check / logout / backup / restore
 *
 * 登录成功后本地保存：token、uid、用户名、groupid、用户组名、权限
 * （maxSources：允许的自定义在线源数，0=仅内置，-1=不限；backup/sync 布尔）。
 */
public final class ForumAuthManager {
    private static final String TAG = "ForumAuth";
    private static final String PREFS = "forum_auth";

    // TODO: 部署 ntv_api.php 后改成你的论坛地址，并保持与 ntv_config.php 中
    //       $NTV_API_SECRET 一致
    static final String API_URL = "https://XXXXXXX/ntv_api.php";
    // 必须与服务端 ntv_config.php 的 $NTV_API_SECRET 一致
    static final String API_SECRET = "XXXXXXXXXXXXX";

    public interface Callback {
        void onResult(boolean ok, String message, JSONObject data);
    }

    private ForumAuthManager() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean isLoggedIn(Context context) {
        return prefs(context).getString("token", "").length() > 0;
    }

    /** 当前登录 token；未登录返回空串。供内置在线源（ntv_playlist.php）鉴权。 */
    public static String token(Context context) {
        return prefs(context).getString("token", "");
    }

    public static String username(Context context) {
        return prefs(context).getString("username", "");
    }

    public static String groupTitle(Context context) {
        return prefs(context).getString("grouptitle", "");
    }

    /** 允许的自定义在线源数量；0=仅内置在线源；-1=不限。未登录按 0 处理。 */
    public static int maxSources(Context context) {
        return prefs(context).getInt("max_sources", 0);
    }

    public static boolean canBackup(Context context) {
        return prefs(context).getBoolean("backup", false);
    }

    public static boolean canSync(Context context) {
        return prefs(context).getBoolean("sync", false);
    }

    private static void saveSession(Context context, JSONObject data) throws JSONException {
        SharedPreferences.Editor editor = prefs(context).edit();
        // check 响应不含 token，保留本地已有 token，避免把登录态抹掉
        if (data.has("token")) {
            editor.putString("token", data.optString("token", ""));
        }
        String deviceMessage = data.optString("device_message", "");
        editor.putInt("uid", data.optInt("uid", 0))
                .putString("username", data.optString("username", ""))
                .putInt("groupid", data.optInt("groupid", 0))
                .putString("grouptitle", data.optString("grouptitle", ""))
                .putBoolean("device_blocked", data.optBoolean("device_blocked", false))
                .putString("device_message", deviceMessage)
                .putInt("max_sources", data.optJSONObject("perms") == null
                        ? 0 : data.optJSONObject("perms").optInt("max_sources", 0))
                .putBoolean("backup", data.optJSONObject("perms") != null
                        && data.optJSONObject("perms").optBoolean("backup"))
                .putBoolean("sync", data.optJSONObject("perms") != null
                        && data.optJSONObject("perms").optBoolean("sync"))
                .apply();
    }

    /** 当前设备指纹；供内置在线源（ntv_playlist.php）附加 did 参数。 */
    public static String deviceId(Context context) {
        return DeviceIdentity.id(context);
    }

    /** 服务端判定本机未绑定/超出设备上限时为 true（不影响登录，只影响能否拉到源）。 */
    public static boolean deviceBlocked(Context context) {
        return prefs(context).getBoolean("device_blocked", false);
    }

    public static String deviceMessage(Context context) {
        return prefs(context).getString("device_message", "");
    }

    public static void logout(Context context) {
        final String token = prefs(context).getString("token", "");
        final String deviceId = DeviceIdentity.id(context);
        prefs(context).edit().clear().apply();
        if (token.length() > 0) {
            new Thread(() -> {
                try {
                    JSONObject body = new JSONObject()
                            .put("action", "logout")
                            .put("token", token);
                    // 同时释放本机的设备名额：换手机时"先在旧设备退出登录"才真的有效
                    if (deviceId.length() > 0) body.put("device_id", deviceId);
                    post(API_URL, body.toString());
                } catch (Exception ignored) {
                }
            }).start();
        }
    }

    public static void login(Context context, String username, String password, Callback callback) {
        exec(() -> {
            JSONObject body = new JSONObject()
                    .put("action", "login")
                    .put("username", username)
                    .put("password", password)
                    .put("device_id", DeviceIdentity.id(context))
                    .put("device_info", DeviceIdentity.info(context));
            JSONObject response = post(API_URL, body.toString());
            if (!response.optBoolean("ok")) {
                return new Object[]{false, response.optString("message", "登录失败"), response};
            }
            saveSession(context, response);
            String warning = response.optString("device_message", "");
            return new Object[]{true, warning.length() > 0 ? warning : "登录成功", response};
        }, callback);
    }

    /**
     * 同步校验登录态并从服务器刷新用户组权限；仅允许在后台线程调用。
     * 返回 true 表示登录仍有效（或网络异常时保守地保留本地登录态）。
     */
    public static boolean checkSync(Context context) {
        try {
            String token = prefs(context).getString("token", "");
            if (token.length() == 0) return false;
            JSONObject body = new JSONObject().put("action", "check").put("token", token)
                    .put("device_id", DeviceIdentity.id(context))
                    .put("device_info", DeviceIdentity.info(context));
            JSONObject response = post(API_URL, body.toString());
            if (!response.optBoolean("ok")) {
                prefs(context).edit().clear().apply();
                return false;
            }
            saveSession(context, response);
            return true;
        } catch (Exception error) {
            Log.w(TAG, "checkSync failed; keeping local session", error);
            return isLoggedIn(context);
        }
    }

    /** 启动时校验登录态，同时刷新用户组权限（用户组调整即时生效）。 */
    public static void check(Context context, Callback callback) {        exec(() -> {
            String token = prefs(context).getString("token", "");
            if (token.length() == 0) return new Object[]{false, "未登录", null};
            JSONObject body = new JSONObject().put("action", "check").put("token", token)
                    .put("device_id", DeviceIdentity.id(context))
                    .put("device_info", DeviceIdentity.info(context));
            JSONObject response = post(API_URL, body.toString());
            if (!response.optBoolean("ok")) {
                prefs(context).edit().clear().apply();
                return new Object[]{false, response.optString("message", "登录已过期"), response};
            }
            saveSession(context, response);
            return new Object[]{true, "已登录", response};
        }, callback);
    }

    /** 备份配置 JSON 到论坛服务器（覆盖式）。 */
    public static void backup(Context context, String payload, Callback callback) {
        exec(() -> {
            JSONObject body = new JSONObject()
                    .put("action", "backup")
                    .put("token", prefs(context).getString("token", ""))
                    .put("payload", payload);
            JSONObject response = post(API_URL, body.toString());
            return new Object[]{response.optBoolean("ok"),
                    response.optString("message", "备份失败"), response};
        }, callback);
    }

    /** 从论坛服务器下载配置 JSON。返回 data.payload / data.updated。 */
    public static void restore(Context context, Callback callback) {
        exec(() -> {
            JSONObject body = new JSONObject()
                    .put("action", "restore")
                    .put("token", prefs(context).getString("token", ""));
            JSONObject response = post(API_URL, body.toString());
            return new Object[]{response.optBoolean("ok"),
                    response.optString("message", "同步失败"), response};
        }, callback);
    }

    // ---------- HTTP ----------

    /** 同步调用服务端接口；仅允许在后台线程使用（控制面板请求线程内）。 */
    public static JSONObject postSync(JSONObject body) throws Exception {
        return post(API_URL, body.toString());
    }

    private interface Task {
        Object[] run() throws Exception;
    }

    private static void exec(final Task task, final Callback callback) {
        new Thread(() -> {
            Object[] result;
            try {
                result = task.run();
            } catch (Exception error) {
                Log.w(TAG, "forum api failed", error);
                result = new Object[]{false, "网络错误: " + error.getMessage(), null};
            }
            final Object[] frozen = result;
            if (callback != null) {
                android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
                main.post(() -> callback.onResult(
                        Boolean.TRUE.equals(frozen[0]),
                        frozen[1] == null ? "" : frozen[1].toString(),
                        (JSONObject) frozen[2]));
            }
        }).start();
    }

    private static JSONObject post(String url, String json) throws IOException, JSONException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        try {
            connection.setRequestMethod("POST");
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(15000);
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            try (OutputStream out = connection.getOutputStream()) {
                out.write(bytes);
            }
            int status = connection.getResponseCode();
            InputStream input = status >= 400
                    ? connection.getErrorStream() : connection.getInputStream();
            String text = readAll(input);
            if (status >= 400) {
                // 401/403 时服务端仍返回 JSON message
                try {
                    return new JSONObject(text);
                } catch (JSONException ignored) {
                    throw new IOException("HTTP " + status);
                }
            }
            return new JSONObject(text);
        } finally {
            connection.disconnect();
        }
    }

    private static String readAll(InputStream input) throws IOException {
        if (input == null) return "";
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = input.read(buffer)) != -1) {
            output.write(buffer, 0, read);
        }
        input.close();
        return new String(output.toByteArray(), StandardCharsets.UTF_8);
    }
}
