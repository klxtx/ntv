package xiao.bu.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;
import android.view.KeyEvent;
import android.widget.Toast;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.zip.ZipFile;

/** Checks release manifests, downloads a compatible APK, and opens the system installer. */
final class AutoUpdater {
    private static final String TAG = "AutoUpdater";
    private static final String IMPORTANT_VERSION_URL = "https://github.com/klxtx/ntv/"
            + "releases/latest/download/version.json";
    private static final String LITE_VERSION_URL = "https://github.com/klxtx/ntv/"
            + "releases/latest/download/version-lite.json";
    private static final int CONNECT_TIMEOUT_MS = 30000;
    // GitHub release 大包在国内链路慢，30s 无数据就中断会导致反复从头下载。
    private static final int READ_TIMEOUT_MS = 120000;
    /** 检查更新整体兜底：超过该时长仍无结果即视为卡死，允许重新发起。 */
    private static final long CHECK_STALL_TIMEOUT_MS = 90000L;
    private static final int MAX_MANIFEST_BYTES = 64 * 1024;
    private static final long MAX_APK_BYTES = 256L * 1024L * 1024L;

    private final Activity activity;
    private volatile boolean destroyed;
    private volatile Runnable liteListener;
    void setLiteListener(Runnable listener){liteListener=listener;}
    private void notifyLite(){notifyLite(null);}
    private void notifyLite(String message){activity.runOnUiThread(()->{
        if(destroyed||activity.isFinishing())return;
        Runnable value=liteListener;if(value!=null)value.run();
        if(message!=null)UiToast.makeText(activity,message,Toast.LENGTH_LONG).show();
    });}
    private volatile boolean importantChecking;
    private volatile boolean liteChecking;
    /** 最近一次检查更新的开始时间；用于识别卡死的检查并允许重新发起。 */
    private volatile long liteCheckStartedAt;
    private volatile int liteCheckToken;
    private volatile String liteState = "idle";
    private volatile String liteMessage = BuildConfig.FINAL_BUILD
            ? "最终版（该架构不再提供更新）" : "点击检查更新";
    private volatile int liteVersionCode;
    private volatile String liteVersionName = "";
    private volatile boolean liteArchitectureUpgrade;
    private volatile UpdateInfo liteUpdate;
    private volatile boolean downloadActive;
    /** 等待用户开启「安装未知应用」后重试的更新包。 */
    private volatile File pendingInstall;
    private static final String INSTALL_PREFS = "update_install";
    private static final String KEY_PENDING_PATH = "pending_apk";
    private static final String KEY_PENDING_TIME = "pending_at";
    /** 待安装记录的有效期：超过这个时间就不再自动续装，避免装到很旧的包。 */
    private static final long PENDING_TTL_MS = 12L * 60L * 60L * 1000L;
    private AlertDialog installDialog;
    private boolean permissionPromptShown;
    private int installLaunchToken;
    private boolean promptShowing;
    private AlertDialog promptDialog;
    private ProgressDialog progressDialog;
    /** 启动强制更新弹窗当前展示的版本；下载失败后据此重新弹出。 */
    private volatile UpdateInfo forcedUpdate;

    AutoUpdater(Activity activity) {
        this.activity = activity;
    }

    void checkForUpdates() {
        // 32 位 / x86 最终版：后续发布只出 64 位包，这里不再联网检查，
        // 否则会提示一个本架构根本不存在的更新。
        if (BuildConfig.FINAL_BUILD) {
            return;
        }
        if (importantChecking || downloadActive || promptShowing || destroyed) {
            return;
        }
        importantChecking = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final UpdateInfo update = loadUpdateInfo(IMPORTANT_VERSION_URL, false);
                    if (update.versionCode <= BuildConfig.VERSION_CODE || destroyed) {
                        return;
                    }
                    Log.i(TAG, "Update available: " + update.versionName + ", asset="
                            + update.apkAsset);
                    activity.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            showUpdatePrompt(update);
                        }
                    });
                } catch (Exception error) {
                    // Startup checks are intentionally silent when the device is offline.
                    Log.w(TAG, "Update check failed", error);
                } finally {
                    importantChecking = false;
                }
            }
        }, "update-check").start();
    }

    synchronized String checkLiteForUpdates() {return checkLiteForUpdates(false);}

    synchronized String checkLiteForUpdates(final boolean showResult) {
        if (BuildConfig.FINAL_BUILD) {
            liteState = "current";
            liteVersionCode = BuildConfig.VERSION_CODE;
            liteVersionName = BuildConfig.VERSION_NAME;
            liteMessage = "已是最终版（" + BuildConfig.VERSION_NAME
                    + "），该架构不再提供更新；如需新功能请改用 64 位安装包。";
            notifyLite(showResult ? liteMessage : null);
            return stateResponse(true, liteMessage);
        }
        if (destroyed) return stateResponse(false, "更新服务已关闭");
        if (downloadActive || "downloading".equals(liteState)) return stateResponse(true, "正在下载更新");
        if (liteChecking) {
            long startedAt = liteCheckStartedAt;
            boolean stalled = startedAt > 0L
                    && System.currentTimeMillis() - startedAt > CHECK_STALL_TIMEOUT_MS;
            if (!stalled) return stateResponse(true, "正在检查更新");
            // GitHub 直连 + 多路由回退在网络受限时可能长时间无响应，
            // 允许重新发起；旧线程返回时用 token 丢弃其结果。
            Log.w(TAG, "Previous update check stalled; restarting");
            liteChecking = false;
        }
        liteUpdate = null;
        liteChecking = true;
        final int token = ++liteCheckToken;
        liteCheckStartedAt = System.currentTimeMillis();
        liteState = "checking";
        liteMessage = "正在检查更新…";
        liteVersionCode = 0;
        liteVersionName = "";
        liteArchitectureUpgrade = false;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    final UpdateInfo update = loadUpdateInfo(LITE_VERSION_URL, true);
                    if (token != liteCheckToken) return;
                    boolean newer = update.versionCode > BuildConfig.VERSION_CODE;
                    boolean architectureUpgrade = update.architectureUpgrade
                            && update.versionCode >= BuildConfig.VERSION_CODE;
                    liteVersionCode = update.versionCode;
                    liteVersionName = update.versionName;
                    liteArchitectureUpgrade = architectureUpgrade;
                    if (!newer && !architectureUpgrade) {
                        liteState = "current";
                        liteMessage = "已是最新版本";
                        return;
                    }
                    liteUpdate = update;
                    liteState = "available";
                    liteMessage = architectureUpgrade
                            ? (update.hasAlt()
                                    ? "可升级：" + update.versionName + "（32 位版保留 P2P/TVBus，64 位版性能更好）"
                                    : "可升级到 64 位版本")
                            : "发现新版本 " + update.versionName;
                } catch (Exception error) {
                    if (token != liteCheckToken) return;
                    liteState = "error";
                    liteMessage = "检查失败：" + readableMessage(error);
                    Log.w(TAG, "Lightweight update check failed", error);
                } finally {
                    if (token == liteCheckToken) {
                        liteChecking = false;
                        liteCheckStartedAt = 0L;
                        notifyLite(showResult ? liteMessage : null);
                    }
                }
            }
        }, "update-lite-check").start();
        notifyLite();return stateResponse(true, "正在检查更新");
    }

    synchronized String installLiteUpdate() {
        return installLiteUpdate("");
    }

    /**
     * Downloads the pending update. {@code architecture} "64" takes the 64-bit
     * APK; anything else keeps the 32-bit build (P2P/TVBus engine intact).
     */
    synchronized String installLiteUpdate(String architecture) {
        if (BuildConfig.FINAL_BUILD) return stateResponse(false, "最终版不再提供更新下载");
        if (destroyed) return stateResponse(false, "更新服务已关闭");
        if (downloadActive || "downloading".equals(liteState)) return stateResponse(true, "正在下载更新");
        final UpdateInfo pending = liteUpdate;
        if (liteChecking || pending == null || !("available".equals(liteState) || "ready".equals(liteState)))
            return stateResponse(false, "请先检查更新");
        final boolean want64 = "64".equals(architecture == null ? "" : architecture.trim());
        // 清单里没有 64 位包时，"安装 64 位"不能静默退化成 32 位包，
        // 否则用户会以为升级成功，实际装的还是 32 位。
        if (want64 && !pending.architectureUpgrade && !is64BitBuild()) {
            return stateResponse(false, "当前发布没有 64 位安装包，请先上传后重试");
        }
        final UpdateInfo update = want64 || !pending.hasAlt() ? pending : pending.asAlt();
        liteState = "downloading";
        liteMessage = "正在下载" + archLabel(update) + "更新…";
        activity.runOnUiThread(new Runnable() {
            @Override public void run() {
                if (destroyed || activity.isFinishing()) return;
                // The system-information page owns confirmation and progress for manual updates.
                downloadUpdate(update, false);
            }
        });
        return stateResponse(true, liteMessage);
    }

    private static String archLabel(UpdateInfo update) {
        return update.architectureUpgrade || "arm64".equals(BuildConfig.FLAVOR)
                ? "64 位" : "32 位";
    }

    /**
     * Manual update from the TV menu / settings page: when the pending release
     * can be installed either way, ask the user which architecture to download
     * instead of silently replacing the 32-bit build with the 64-bit one.
     */
    synchronized String promptInstallLiteUpdate() {
        if (BuildConfig.FINAL_BUILD) return stateResponse(false, "最终版不再提供更新下载");
        if (destroyed) return stateResponse(false, "更新服务已关闭");
        if (downloadActive || "downloading".equals(liteState)) return stateResponse(true, "正在下载更新");
        final UpdateInfo pending = liteUpdate;
        if (liteChecking || pending == null
                || !("available".equals(liteState) || "ready".equals(liteState)))
            return stateResponse(false, "请先检查更新");
        activity.runOnUiThread(new Runnable() {
            @Override public void run() {
                if (destroyed || activity.isFinishing() || promptShowing) return;
                if (!pending.hasAlt()) {
                    downloadUpdate(pending);
                    return;
                }
                promptShowing = true;
                String notes = pending.releaseNotes.length() == 0 ? "包含功能改进和问题修复。"
                        : pending.releaseNotes;
                String message = activity.getString(R.string.update_available_message,
                        BuildConfig.VERSION_NAME, pending.versionName, notes)
                        + "\n\n" + activity.getString(R.string.update_arch_notice);
                AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                        .setTitle(activity.getString(
                                R.string.update_available_title, pending.versionName))
                        .setMessage(message)
                        .setPositiveButton(R.string.update_use_64bit,
                                new DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(DialogInterface dialogInterface, int which) {
                                        promptShowing = false;
                                        downloadUpdate(pending);
                                    }
                                })
                        .setNegativeButton(R.string.cancel,
                                new DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(DialogInterface dialogInterface, int which) {
                                        promptShowing = false;
                                    }
                                });
                // 版本号相同（纯架构切换）时，32 位包就是当前已装的，无需重复下载。
                if (pending.versionCode > BuildConfig.VERSION_CODE) {
                    builder.setNeutralButton(R.string.update_keep_32bit,
                            new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface dialogInterface, int which) {
                                    promptShowing = false;
                                    downloadUpdate(pending.asAlt());
                                }
                            });
                }
                builder.show();
            }
        });
        return stateResponse(true, "请选择要安装的版本");
    }

    JSONObject stateJson() {
        JSONObject result = new JSONObject();
        try {
            result.put("state", liteState);
            result.put("checking", liteChecking);
            result.put("message", liteMessage);
            result.put("versionCode", liteVersionCode);
            result.put("versionName", liteVersionName);
            result.put("architectureUpgrade", liteArchitectureUpgrade);
            result.put("installed64Bit", is64BitBuild());
            result.put("supports64Bit", supports64Bit());
            result.put("canChooseArchitecture",
                    liteUpdate != null && liteUpdate.architectureUpgrade && liteUpdate.hasAlt());
        } catch (JSONException ignored) {
        }
        return result;
    }

    private String stateResponse(boolean ok, String message) {
        JSONObject result = new JSONObject();
        try {
            result.put("ok", ok);
            result.put("message", message);
            result.put("update", stateJson());
        } catch (JSONException ignored) {
        }
        return result.toString();
    }

    void destroy() {
        destroyed = true;liteListener=null;
        if (installDialog != null) {
            installDialog.dismiss();
            installDialog = null;
        }
        if (promptDialog != null) {
            promptDialog.dismiss();
            promptDialog = null;
        }
        if (progressDialog != null) {
            progressDialog.dismiss();
            progressDialog = null;
        }
    }

    private UpdateInfo loadUpdateInfo(String manifestUrl, boolean allowArchitectureUpgrade)
            throws IOException, JSONException {
        String json = readManifest(manifestUrl);

        JSONObject object = new JSONObject(json);
        return parseUpdateInfo(object, allowArchitectureUpgrade);
    }

    String readManifest(String manifestUrl) throws IOException {
        try {
            return readManifestOnce(manifestUrl);
        } catch (HttpStatusException error) {
            if (error.status != HttpURLConnection.HTTP_NOT_FOUND) throw error;
            URL original = new URL(manifestUrl.trim());
            if (!original.getPath().endsWith("/version-lite.json")) throw error;
            // Older releases only publish version.json. Keep the same release
            // path and caller query; never treat other HTTP failures as absence.
            String query = original.getQuery();
            String fallback = new URL(original, "version.json"
                    + (query == null ? "" : "?" + query)).toExternalForm();
            return readManifestOnce(fallback);
        }
    }

    private String readManifestOnce(String manifestUrl) throws IOException {
        // Keep the canonical URL here. NetworkClient owns accelerator selection
        // and failover; query parameters must never be appended to an empty route.
        HttpURLConnection connection = openConnection(
                manifestRequestUrl(manifestUrl, System.currentTimeMillis()));
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("Cache-Control", "no-cache");
        try {
            requireSuccessful(connection);
            InputStream input = new BufferedInputStream(connection.getInputStream());
            try {
                return readUtf8(input, MAX_MANIFEST_BYTES);
            } finally {
                input.close();
            }
        } finally {
            connection.disconnect();
        }

    }

    static String manifestRequestUrl(String manifestUrl, long timestamp) throws IOException {
        String address = manifestUrl == null ? "" : manifestUrl.trim();
        if (address.length() == 0) throw new IOException("更新地址为空，无法检查更新");
        if (!(address.regionMatches(true, 0, "https://", 0, 8)
                || address.regionMatches(true, 0, "http://", 0, 7))) {
            throw new IOException("更新地址无效，需要完整的 HTTP/HTTPS 地址");
        }
        try {
            URL parsed = new URL(address);
            if (parsed.getHost().length() == 0 || parsed.getUserInfo() != null
                    || parsed.getPort() == 0 || parsed.getPort() > 65535) {
                throw new IOException("更新地址无效");
            }
            parsed.toURI();
        } catch (java.net.MalformedURLException | java.net.URISyntaxException error) {
            throw new IOException("更新地址格式不正确", error);
        }
        int fragment = address.indexOf('#');
        if (fragment >= 0) address = address.substring(0, fragment);
        String separator = address.endsWith("?") || address.endsWith("&") ? ""
                : address.indexOf('?') >= 0 ? "&" : "?";
        return address + separator + "_=" + timestamp;
    }

    private UpdateInfo parseUpdateInfo(JSONObject object, boolean allowArchitectureUpgrade)
            throws JSONException {
        int versionCode = object.getInt("versionCode");
        String versionName = object.getString("versionName").trim();
        boolean architectureUpgrade = allowArchitectureUpgrade
                && isArm32Build() && supports64Bit();
        String urlField = architectureUpgrade ? "apk64Url" : BuildConfig.UPDATE_APK_URL_FIELD;
        String shaField = architectureUpgrade ? "sha25664" : BuildConfig.UPDATE_SHA256_FIELD;
        String apkAsset = architectureUpgrade ? "kzb64.apk" : BuildConfig.UPDATE_APK_ASSET;
        String apkUrl = object.optString(urlField, "").trim();
        if (architectureUpgrade && apkUrl.length() == 0) {
            // Release only ships the arm32 APK; keep update checks working on
            // 64-bit-capable devices by falling back to the arm32 asset — and
            // do not advertise it as a 64-bit upgrade since it is not one.
            architectureUpgrade = false;
            apkAsset = BuildConfig.UPDATE_APK_ASSET;
            apkUrl = object.optString(BuildConfig.UPDATE_APK_URL_FIELD, "").trim();
            shaField = BuildConfig.UPDATE_SHA256_FIELD;
        }
        String sha256 = object.optString(shaField, "")
                .trim().toLowerCase(Locale.US);
        String releaseNotes = object.optString("releaseNotes", "").trim();
        if (versionCode < 1 || versionName.length() == 0) {
            throw new JSONException("Invalid version metadata");
        }
        if (apkUrl.length() == 0) {
            throw new JSONException("Missing APK URL for " + apkAsset);
        }
        apkUrl = validatedGithubUrl(apkUrl);
        String displayAsset = architectureUpgrade || "arm64".equals(BuildConfig.FLAVOR)
                ? "网页电视64位.apk" : "x86".equals(BuildConfig.FLAVOR)
                ? "网页电视x86.apk" : "网页电视32位.apk";
        apkAsset = validatedApkFilename(apkUrl, apkAsset, displayAsset);
        if (sha256.length() > 0 && !sha256.matches("[0-9a-f]{64}")) {
            throw new JSONException("Invalid APK SHA-256");
        }
        // 32 位包在 64 位设备上检查更新时，同时准备 32 位备选包，
        // 让用户自己决定升级到哪个架构（64 位包不含 P2P/TVBus 引擎）。
        String altUrl = "", altSha = "", altAsset = "";
        if (architectureUpgrade) {
            String candidate = object.optString("apk32Url", "").trim();
            if (candidate.length() > 0) {
                try {
                    candidate = validatedGithubUrl(candidate);
                    altAsset = validatedApkFilename(candidate, "kzb.apk", "网页电视32位.apk");
                    String candidateSha = object.optString("sha25632", "").trim();
                    if (candidateSha.length() == 0) {
                        candidateSha = object.optString("sha256", "").trim();
                    }
                    candidateSha = candidateSha.toLowerCase(Locale.US);
                    if (candidateSha.length() > 0 && !candidateSha.matches("[0-9a-f]{64}")) {
                        candidateSha = "";
                    }
                    altUrl = candidate;
                    altSha = candidateSha;
                } catch (JSONException ignored) {
                    altUrl = "";
                    altSha = "";
                    altAsset = "";
                }
            }
        }
        return new UpdateInfo(versionCode, versionName, apkUrl, sha256, releaseNotes,
                apkAsset, architectureUpgrade, altUrl, altSha, altAsset);
    }

    static String validatedApkFilename(String apkUrl, String expected, String displayAsset)
            throws JSONException {
        try {
            String path = new URL(apkUrl).getPath();
            String file = java.net.URLDecoder.decode(path.substring(path.lastIndexOf('/') + 1), "UTF-8");
            if (!file.equalsIgnoreCase(expected) && !file.equals(displayAsset)) {
                throw new JSONException("Wrong APK URL for " + expected);
            }
            // Preserve the manifest's case: GitHub asset paths are case-sensitive.
            return file;
        } catch (IOException | IllegalArgumentException error) {
            throw new JSONException("Invalid APK filename");
        }
    }

    private static boolean isArm32Build() {
        return "arm32".equals(BuildConfig.FLAVOR);
    }

    private static boolean is64BitBuild() {
        return "arm64".equals(BuildConfig.FLAVOR);
    }

    private static boolean supports64Bit() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP
                && Build.SUPPORTED_64_BIT_ABIS != null
                && Build.SUPPORTED_64_BIT_ABIS.length > 0;
    }

    private void showUpdatePrompt(final UpdateInfo update) {
        if (destroyed || promptShowing || downloadActive || activity.isFinishing()) {
            return;
        }
        promptShowing = true;
        String notes = update.releaseNotes.length() == 0 ? "包含功能改进和问题修复。"
                : update.releaseNotes;
        // 32 位包 + 64 位设备：让用户自己选装哪个架构，而不是默默换成 64 位包。
        final boolean chooseArchitecture = update.architectureUpgrade && update.hasAlt();
        final UpdateInfo arm32Update = chooseArchitecture ? update.asAlt() : null;
        String title;
        if (chooseArchitecture) {
            title = update.versionCode > BuildConfig.VERSION_CODE
                    ? activity.getString(R.string.update_available_title, update.versionName)
                    : activity.getString(R.string.update_arch_title);
        } else if (update.architectureUpgrade
                && update.versionCode == BuildConfig.VERSION_CODE) {
            title = activity.getString(R.string.update_64bit_title);
        } else {
            title = activity.getString(R.string.update_available_title, update.versionName);
        }
        String message = activity.getString(R.string.update_available_message,
                BuildConfig.VERSION_NAME, update.versionName, notes);
        if (chooseArchitecture) {
            message += "\n\n" + activity.getString(R.string.update_arch_notice);
        } else if (update.architectureUpgrade) {
            message += "\n\n" + activity.getString(R.string.update_64bit_notice);
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle(title)
                .setMessage(message);
        if (chooseArchitecture) {
            // 默认按钮放在"升级到 64 位"上：电视遥控器一进弹窗就聚焦 positive，
            // 原来默认落在"保持 32 位"，用户直接按确认就会装成 32 位包。
            builder.setPositiveButton(R.string.update_use_64bit,
                    new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialogInterface, int which) {
                            promptShowing = false;
                            forcedUpdate = update;
                            downloadUpdate(update);
                        }
                    });
            builder.setNeutralButton(R.string.update_keep_32bit,
                    new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialogInterface, int which) {
                            promptShowing = false;
                            forcedUpdate = arm32Update;
                            downloadUpdate(arm32Update);
                        }
                    });
        } else {
            builder.setPositiveButton(R.string.update_now,
                    new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialogInterface, int which) {
                            promptShowing = false;
                            downloadUpdate(update);
                        }
                    });
        }
        final AlertDialog dialog = builder
                .setNegativeButton("退出应用", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialogInterface, int which) {
                        promptShowing = false;
                        forcedUpdate = null;
                        activity.finish();
                    }
                })
                .create();
        promptDialog = dialog;
        // 强制更新：不可取消、返回键无效，只能立即更新或退出应用
        forcedUpdate = update;
        dialog.setCancelable(false);
        dialog.setCanceledOnTouchOutside(false);
        dialog.setOnKeyListener(new DialogInterface.OnKeyListener() {
            @Override
            public boolean onKey(DialogInterface dialogInterface, int keyCode,
                    KeyEvent event) {
                // 吞掉返回键，不允许绕过更新
                return keyCode == KeyEvent.KEYCODE_BACK;
            }
        });
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dialogInterface) {
                promptShowing = false;
                if (promptDialog == dialog) {
                    promptDialog = null;
                }
            }
        });
        dialog.show();
    }

    private void downloadUpdate(final UpdateInfo update) {
        downloadUpdate(update, true);
    }

    private void downloadUpdate(final UpdateInfo update, boolean showProgress) {
        if (downloadActive) return;
        downloadActive = true;
        if (showProgress) {
        progressDialog = new ProgressDialog(activity);
        progressDialog.setTitle(activity.getString(R.string.update_downloading)
                + "（" + archLabel(update) + "）");
        progressDialog.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
        progressDialog.setIndeterminate(true);
        progressDialog.setCancelable(false);
        progressDialog.setMax(100);
        progressDialog.show();
        }

        new Thread(new Runnable() {
            @Override
            public void run() {
                File partial = null;
                try {
                    File directory = ApkFileProvider.updateDirectory(activity);
                    if (directory == null || (!directory.isDirectory() && !directory.mkdirs())) {
                        throw new IOException("无法创建更新目录");
                    }
                    File apk = new File(directory, update.apkAsset
                            .replace(".apk", "-" + update.versionCode + ".apk"));
                    if (apk.isFile() && verifySha256(apk, update.sha256) && isApk(apk)
                            && architectureMismatch(apk, update) == null) {
                        finishDownload(apk);
                        return;
                    }
                    partial = new File(directory, apk.getName() + ".part");
                    // 保留未完成的 .part 供断点续传；仅当内容损坏（sha 不符）时才删除重下。
                    download(update.apkUrl, partial);
                    if (!verifySha256(partial, update.sha256)) {
                        if (partial.exists() && !partial.delete()) {
                            Log.w(TAG, "Unable to remove corrupt partial APK " + partial);
                        }
                        throw new IOException("APK 完整性校验失败");
                    }
                    if (!isApk(partial)) {
                        throw new IOException("下载内容不是有效的 APK");
                    }
                    String mismatch = architectureMismatch(partial, update);
                    if (mismatch != null) {
                        throw new IOException(mismatch);
                    }
                    if (apk.exists() && !apk.delete()) {
                        throw new IOException("无法替换旧的更新文件");
                    }
                    if (!partial.renameTo(apk)) {
                        copyFile(partial, apk);
                        if (!partial.delete()) {
                            Log.w(TAG, "Unable to remove partial APK " + partial);
                        }
                    }
                    finishDownload(apk);
                } catch (final Exception error) {
                    downloadActive = false;
                    if ("downloading".equals(liteState)) {
                        liteState = "error";
                        liteMessage = "下载失败：" + readableMessage(error);
                    }
                    Log.e(TAG, "Update download failed", error);
                    // 网络中断时保留 .part 断点；只有内容损坏（sha 校验失败分支已删）
                    // 才没有可续传文件。存在可续传断点时不再自动弹更新提示，避免
                    // "没下完又提示更新 → 点更新又重下"的循环。
                    final boolean resumable = partial != null && partial.isFile()
                            && partial.length() > 0L;
                    activity.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            dismissProgress();
                    if (!destroyed) {
                        UiToast.makeText(activity, resumable
                                        ? "下载中断，已保留进度，点击更新可继续"
                                        : activity.getString(R.string.update_download_failed,
                                                readableMessage(error)),
                                Toast.LENGTH_LONG).show();
                        UpdateInfo retry = forcedUpdate;
                        if (retry != null && !resumable) {
                            // 无可续传内容（校验失败/损坏）：重新弹提示重试
                            showUpdatePrompt(retry);
                        }
                    }
                        }
                    });
                }
            }
        }, "update-download").start();
    }

    private void download(String url, File destination) throws IOException {
        // 断点续传：若上次留下未完成的 .part，从已下载字节处继续，避免慢网下反复从头开始。
        final long already = destination.isFile() ? destination.length() : 0L;
        if (already >= MAX_APK_BYTES) {
            throw new IOException("APK 文件过大");
        }
        HttpURLConnection connection = openConnection(url);
        try {
            if (already > 0L) {
                connection.setRequestProperty("Range", "bytes=" + already + "-");
            }
            int status = connection.getResponseCode();
            if (status == 416 && already > 0L) {
                // 本地 .part 已覆盖全部内容（或服务端不认该偏移）：删掉从头重下。
                connection.disconnect();
                if (destination.exists() && !destination.delete()) {
                    throw new IOException("无法重置损坏的临时文件");
                }
                download(url, destination);
                return;
            }
            if (status < 200 || status >= 300) {
                throw new HttpStatusException(status);
            }
            final boolean resumed = status == HttpURLConnection.HTTP_PARTIAL && already > 0L;
            // 服务器不支持 Range 时会返回 200（全量），此时必须以覆盖模式重写。
            final long base = resumed ? already : 0L;
            final long length = contentLength(connection);
            final long total = resumed ? base + length : length;
            if (total > MAX_APK_BYTES) {
                throw new IOException("APK 文件过大");
            }
            activity.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (progressDialog != null) {
                        progressDialog.setIndeterminate(length <= 0L);
                    }
                }
            });
            InputStream input = new BufferedInputStream(connection.getInputStream());
            FileOutputStream output = new FileOutputStream(destination, resumed);
            try {
                byte[] buffer = new byte[64 * 1024];
                long totalRead = base;
                int lastProgress = -1;
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (destroyed) {
                        throw new IOException("下载已取消");
                    }
                    totalRead += count;
                    if (totalRead > MAX_APK_BYTES) {
                        throw new IOException("APK 文件过大");
                    }
                    output.write(buffer, 0, count);
                    if (total > 0L) {
                        final int progress = (int) Math.min(100L, totalRead * 100L / total);
                        if (progress != lastProgress) {
                            lastProgress = progress;
                            if ("downloading".equals(liteState)) liteMessage = "正在下载更新 " + progress + "%";
                            activity.runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    if (progressDialog != null) {
                                        progressDialog.setProgress(progress);
                                    }
                                }
                            });
                        }
                    }
                }
                output.getFD().sync();
            } finally {
                try {
                    output.close();
                } finally {
                    input.close();
                }
            }
        } finally {
            connection.disconnect();
        }
    }

    private void finishDownload(final File apk) {
        downloadActive = false;
        if ("downloading".equals(liteState)) {
            liteState = "ready";
            liteMessage = "下载完成，请在设备上完成安装";
        }
        // 下载一完成就先记录待安装，避免下载期间 Activity 被回收后 APK 成孤儿：
        // 下次进入 App 由 onActivityResumed 接着补拉安装。
        rememberPendingInstall(apk);
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                dismissProgress();
                if (!destroyed) {
                    install(apk);
                }
            }
        });
    }

    private void install(final File apk) {
        // 不再预检查「安装未知应用」权限：部分 ROM 上 canRequestPackageInstalls()
        // 会在开关已打开时仍然返回 false（实测 Android 9 模拟器即如此），预检查
        // 会把明明能装的更新永久拦住——表现为「授权了、按返回却什么都不弹」。
        // 现在直接拉系统安装器，未授权/被拦由系统自己引导，失败后再进对话框。
        // 待安装路径同时写进 SharedPreferences：进入系统设置时 Activity 有可能
        // 被回收重建，只靠成员变量会丢失，回来后就什么都不会发生。
        rememberPendingInstall(apk);
        permissionPromptShown = false;
        launchInstaller(apk);
    }

    private void requestInstallPermission(final File apk) {
        rememberPendingInstall(apk);
        // 每次进授权页都允许下一次回来时重新提示，否则用户点了“稍后”后再去
        // 设置里开权限，回来仍会被去重标志挡住、看不到任何反馈。
        permissionPromptShown = false;
        UiToast.makeText(activity, "请在设置中允许“安装未知应用”，返回后自动继续安装",
                Toast.LENGTH_LONG).show();
        Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + activity.getPackageName()));
        try {
            activity.startActivity(intent);
        } catch (Exception error) {
            Log.w(TAG, "Unknown-sources page unavailable", error);
            try {
                activity.startActivity(new Intent(Settings.ACTION_SECURITY_SETTINGS));
            } catch (Exception ignored) {
                // 少数盒子没有这两个页面：直接试着拉起安装器，由系统决定能否安装。
                launchInstaller(apk);
            }
        }
    }

    /**
     * 从授权页返回后继续安装。
     *
     * <p>之前这里只查一次 canRequestPackageInstalls，一旦 ROM 的授权状态是异步
     * 生效的（或返回瞬间 Activity 被重建导致 pendingInstall 丢失），就会静默
     * 返回：用户明明开了权限，按返回却什么都不弹。现在直接拉起安装器；
     * 拉不起来（startActivity 抛异常或 2.5 秒后仍在前台）时弹出可见的对话框
     * 给出「重试 / 去设置」，不再无提示地退出。
     */
    void onActivityResumed() {
        if (destroyed) return;
        File apk = pendingInstall != null ? pendingInstall : restorePendingInstall();
        if (apk == null) return;
        pendingInstall = apk;
        boolean installed = installedVersionAtLeast(apk);
        Log.i(TAG, "onActivityResumed pending=" + apk.getName() + " installedAtLeast=" + installed);
        // 已经装上（或比当前版本还旧）就不再拉安装器，避免装完回来反复弹。
        if (installed) {
            forgetPendingInstall();
            return;
        }
        scheduleInstall(apk);
    }

    /** 延迟一点再拉安装器：窗口刚恢复焦点时立刻 startActivity 可能被系统拦截。 */
    private void scheduleInstall(final File apk) {
        if (destroyed) return;
        activity.getWindow().getDecorView().postDelayed(new Runnable() {
            @Override
            public void run() {
                if (destroyed || activity.isFinishing()) return;
                if (!apk.isFile()) {
                    forgetPendingInstall();
                    UiToast.makeText(activity, "更新包已不存在，请重新检查更新",
                            Toast.LENGTH_LONG).show();
                    return;
                }
                launchInstaller(apk);
            }
        }, 150L);
    }

    private void launchInstaller(final File apk) {
        // 关键：区分「前台发起」与「后台下载完成后发起」。
        // 前台点“立即更新”时 startActivity 正常拉起安装器，维持原有逻辑（清 pending）。
        // 后台（用户点完更新去看视频）下载完成后，Android 10+ 会静默拦截后台
        // startActivity（不抛异常），此时若也清掉 pending，用户回到 App 就再也
        // 补拉不了——这正是“下载完不拉起安装”的根因。后台必须保留 pending，
        // 交给 onActivityResumed 在回到前台时补拉。
        final boolean foreground = activity.hasWindowFocus();
        try {
            ApkTransferInstaller.launchInstaller(activity, apk);
            if (foreground) {
                forgetPendingInstall();
            } else {
                Log.i(TAG, "Installer launched from background; keep pending for resume");
            }
        } catch (Exception error) {
            Log.e(TAG, "Unable to launch package installer", error);
            String reason = error.getMessage();
            String message = activity.getString(R.string.update_install_failed);
            if (reason != null && reason.trim().length() > 0) message += "：" + reason.trim();
            UiToast.makeText(activity, message, Toast.LENGTH_LONG).show();
            showInstallDialog(apk, message);
            return;
        }
        watchInstallerLaunched(apk);
    }

    /**
     * 安装器正常拉起时本页会立刻 pause/失去焦点。若 2.5 秒后我们还在前台，
     * 说明 startActivity 被系统静默拦截（后台启动限制、安装器被禁用等），
     * 这正是「点完没反应」的另一种表现，这里给出重试入口。
     */
    private void watchInstallerLaunched(final File apk) {
        final int token = ++installLaunchToken;
        activity.getWindow().getDecorView().postDelayed(new Runnable() {
            @Override
            public void run() {
                if (destroyed || token != installLaunchToken) return;
                if (!activity.hasWindowFocus()) return; // 安装器已在前台
                Log.w(TAG, "Package installer did not come to front");
                showInstallDialog(apk,
                        "安装界面没有打开，可能是系统拦截了启动、安装器被禁用，"
                                + "或还没允许“安装未知应用”。可以点“重试”，"
                                + "或点“去设置”检查安装权限。");
            }
        }, 2500L);
    }

    private void showInstallDialog(final File apk, String message) {
        if (destroyed || activity.isFinishing()) return;
        if (installDialog != null && installDialog.isShowing()) return;
        // 一次更新流程里只自动弹一次，避免每次回到应用都骚扰；
        // 用户点了“稍后”后仍可从“检查更新”重新走一遍。
        if (permissionPromptShown) return;
        permissionPromptShown = true;
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("无法自动安装更新")
                .setMessage(message)
                .setPositiveButton("重试", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialogInterface, int which) {
                        rememberPendingInstall(apk);
                        permissionPromptShown = false;
                        scheduleInstall(apk);
                    }
                })
                .setNeutralButton("去设置", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialogInterface, int which) {
                        requestInstallPermission(apk);
                    }
                })
                .setNegativeButton("稍后", null)
                .create();
        installDialog = dialog;
        dialog.show();
    }

    // ---- 待安装 APK 的持久化：Activity 重建后仍能接着装 ----

    private void rememberPendingInstall(File apk) {
        pendingInstall = apk;
        try {
            prefs().edit()
                    .putString(KEY_PENDING_PATH, apk.getAbsolutePath())
                    .putLong(KEY_PENDING_TIME, System.currentTimeMillis())
                    .apply();
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to persist pending install", error);
        }
    }

    private void forgetPendingInstall() {
        pendingInstall = null;
        try {
            prefs().edit().remove(KEY_PENDING_PATH).remove(KEY_PENDING_TIME).apply();
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to clear pending install", error);
        }
    }

    private File restorePendingInstall() {
        try {
            SharedPreferences store = prefs();
            String path = store.getString(KEY_PENDING_PATH, null);
            if (path == null || path.length() == 0) return null;
            long savedAt = store.getLong(KEY_PENDING_TIME, 0L);
            if (savedAt <= 0L || System.currentTimeMillis() - savedAt > PENDING_TTL_MS) {
                forgetPendingInstall();
                return null;
            }
            File apk = new File(path);
            if (!apk.isFile()) {
                forgetPendingInstall();
                return null;
            }
            return apk;
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to restore pending install", error);
            return null;
        }
    }

    /** APK 的版本号是否已不高于当前已安装版本（即已装好，避免重复拉起安装器）。 */
    private boolean installedVersionAtLeast(File apk) {
        try {
            android.content.pm.PackageInfo info = activity.getPackageManager()
                    .getPackageArchiveInfo(apk.getAbsolutePath(), 0);
            return info != null && info.versionCode <= BuildConfig.VERSION_CODE;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private SharedPreferences prefs() {
        return activity.getSharedPreferences(INSTALL_PREFS, Context.MODE_PRIVATE);
    }

    private void dismissProgress() {
        if (progressDialog != null) {
            progressDialog.dismiss();
            progressDialog = null;
        }
    }

    private static HttpURLConnection openConnection(String url) throws IOException {
        HttpURLConnection connection = NetworkClient.open(new URL(url));
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(READ_TIMEOUT_MS);
        connection.setInstanceFollowRedirects(true);
        connection.setUseCaches(false);
        connection.setRequestProperty("Accept-Encoding", "identity");
        connection.setRequestProperty("User-Agent", "kzb/" + BuildConfig.VERSION_NAME
                + " Android/" + Build.VERSION.RELEASE);
        return connection;
    }

    private static void requireSuccessful(HttpURLConnection connection) throws IOException {
        int status = connection.getResponseCode();
        if (status < 200 || status >= 300) {
            throw new HttpStatusException(status);
        }
    }

    private static final class HttpStatusException extends IOException {
        final int status;
        HttpStatusException(int status) {
            super("HTTP " + status);
            this.status = status;
        }
    }

    private static long contentLength(HttpURLConnection connection) {
        String value = connection.getHeaderField("Content-Length");
        if (value == null) {
            return -1L;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    private String validatedGithubUrl(String url) throws JSONException {
        try {
            URL parsed = new URL(url);
            String host = parsed.getHost().toLowerCase(Locale.US);
            if (!"https".equalsIgnoreCase(parsed.getProtocol())
                    || !("github.com".equals(host)
                    || "raw.githubusercontent.com".equals(host))) {
                throw new JSONException("APK URL must be an HTTPS GitHub URL");
            }
            return url; // NetworkClient applies the current GitHub route at request time.
        } catch (IOException error) {
            throw new JSONException("Invalid APK URL");
        }
    }

    private static String readUtf8(InputStream input, int limit) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(input, "UTF-8"));
        StringBuilder text = new StringBuilder();
        char[] buffer = new char[2048];
        int count;
        while ((count = reader.read(buffer)) != -1) {
            if (text.length() + count > limit) {
                throw new IOException("版本文件过大");
            }
            text.append(buffer, 0, count);
        }
        return text.toString();
    }

    private static boolean verifySha256(File file, String expected)
            throws IOException, NoSuchAlgorithmException {
        if (expected.length() == 0) {
            Log.w(TAG, "Update manifest has no SHA-256; APK authenticity is not pinned");
            return true;
        }
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        InputStream input = new BufferedInputStream(new FileInputStream(file));
        try {
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) {
                digest.update(buffer, 0, count);
            }
        } finally {
            input.close();
        }
        byte[] hash = digest.digest();
        StringBuilder actual = new StringBuilder(hash.length * 2);
        for (byte value : hash) {
            actual.append(String.format(Locale.US, "%02x", value & 0xff));
        }
        return expected.equals(actual.toString());
    }

    private static boolean isApk(File file) {
        ZipFile zip = null;
        try {
            zip = new ZipFile(file);
            return zip.getEntry("AndroidManifest.xml") != null;
        } catch (IOException error) {
            return false;
        } finally {
            if (zip != null) {
                try {
                    zip.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    /** 这份更新按清单应当是 32 位还是 64 位安装包。 */
    private static String wantedArchitecture(UpdateInfo update) {
        return update.architectureUpgrade || is64BitBuild() ? "64" : "32";
    }

    /**
     * 直接从 APK 里的 lib/ 目录判断架构。发布端把两个包传反、或者清单里的
     * apk64Url 指向了 32 位文件时，只有这一步能发现——否则安装完才发现
     * "选了 64 位装的还是 32 位包"。
     *
     * @return "64" / "32" / ""（无 native 库或读不出来，x86 或纯 Java 包）
     */
    private static String apkArchitecture(File apk) {
        ZipFile zip = null;
        try {
            zip = new ZipFile(apk);
            boolean arm64 = false, arm32 = false;
            java.util.Enumeration<? extends java.util.zip.ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                if (!name.startsWith("lib/")) continue;
                if (name.startsWith("lib/arm64-v8a/")) arm64 = true;
                else if (name.startsWith("lib/armeabi-v7a/") || name.startsWith("lib/armeabi/"))
                    arm32 = true;
            }
            if (arm64 && !arm32) return "64";
            if (arm32 && !arm64) return "32";
            return "";
        } catch (Exception error) {
            return "";
        } finally {
            if (zip != null) {
                try {
                    zip.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    /** 架构不符时返回可直接展示的错误，相符或无 native 库时返回 null。 */
    private static String architectureMismatch(File apk, UpdateInfo update) {
        String wanted = wantedArchitecture(update);
        String actual = apkArchitecture(apk);
        if (actual.length() == 0 || actual.equals(wanted)) return null;
        return "安装包与所选架构不符：需要 " + wanted + " 位，下载到的是 " + actual
                + " 位包（请检查发布文件与 version.json 里的下载地址）";
    }

    private static void copyFile(File source, File destination) throws IOException {
        InputStream input = new BufferedInputStream(new FileInputStream(source));
        FileOutputStream output = new FileOutputStream(destination);
        try {
            byte[] buffer = new byte[64 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) {
                output.write(buffer, 0, count);
            }
            output.getFD().sync();
        } finally {
            try {
                output.close();
            } finally {
                input.close();
            }
        }
    }

    private static String readableMessage(Exception error) {
        String message = error.getMessage();
        return message == null || message.length() == 0
                ? error.getClass().getSimpleName() : message;
    }

    private static final class UpdateInfo {
        final int versionCode;
        final String versionName;
        final String apkUrl;
        final String sha256;
        final String releaseNotes;
        final String apkAsset;
        final boolean architectureUpgrade;
        /** 32 位备选包（arm32 包在 64 位设备上检查更新时才会填充）。 */
        final String altApkUrl;
        final String altSha256;
        final String altApkAsset;

        UpdateInfo(int versionCode, String versionName, String apkUrl,
                String sha256, String releaseNotes, String apkAsset,
                boolean architectureUpgrade) {
            this(versionCode, versionName, apkUrl, sha256, releaseNotes, apkAsset,
                    architectureUpgrade, "", "", "");
        }

        UpdateInfo(int versionCode, String versionName, String apkUrl,
                String sha256, String releaseNotes, String apkAsset,
                boolean architectureUpgrade, String altApkUrl, String altSha256,
                String altApkAsset) {
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.apkUrl = apkUrl;
            this.sha256 = sha256;
            this.releaseNotes = releaseNotes;
            this.apkAsset = apkAsset;
            this.architectureUpgrade = architectureUpgrade;
            this.altApkUrl = altApkUrl;
            this.altSha256 = altSha256;
            this.altApkAsset = altApkAsset;
        }

        /** True when the same release can also be installed as the 32-bit build. */
        boolean hasAlt() {
            return altApkUrl != null && altApkUrl.length() > 0;
        }

        /** Same release as the 32-bit APK, which still carries the P2P/TVBus engine. */
        UpdateInfo asAlt() {
            return new UpdateInfo(versionCode, versionName, altApkUrl, altSha256,
                    releaseNotes, altApkAsset, false);
        }
    }
}
