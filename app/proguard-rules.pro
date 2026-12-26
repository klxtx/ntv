# Preserve the classes looked up by libijkplayer/libsdl and their JNI signatures.
# The unused AndroidMediaPlayer/TextureMediaPlayer wrappers and Java-only helpers
# may be shrunk normally; keeping the entire dependency prevented their removal.
-keep class tv.danmaku.ijk.media.player.IjkMediaPlayer { *; }
-keep class tv.danmaku.ijk.media.player.IjkMediaPlayer$* { *; }

# TVBus/ForceTV SDK：libtvcore/libp2p/libp3p 通过 JNI 按精确类名/方法名
# 回调 Java（TVCore native 方法、TVListener 回调、ForceTV 加解密入口），
# 清单里也按名字注册了 TVService/P2PService/P3PService，不能混淆改名。
-keep class com.tvbus.** { *; }
-keep class com.forcetech.** { *; }
-keep class xiao.bu.tv.tvbus.** { *; }
# Downloaded JARs call loadLibrariesOnce(IjkLibLoader); its parameter is part of the ABI.
-keep interface tv.danmaku.ijk.media.player.IjkLibLoader { *; }
-keep class tv.danmaku.ijk.media.player.exceptions.IjkMediaException { *; }
-keep class tv.danmaku.ijk.media.player.ffmpeg.FFmpegApi { *; }
-keep interface tv.danmaku.ijk.media.player.misc.IAndroidIO { *; }
-keep interface tv.danmaku.ijk.media.player.misc.IMediaDataSource { *; }
-keep class xiao.bu.tv.DolbyAudioOutput { public *; }
-keep class xiao.bu.tv.IjkCodecPerformance { public *; }

# Bugly reflection/JNI entry points and retraceable crash source locations.
-keep class com.tencent.bugly.** { *; }
-dontwarn com.tencent.bugly.**
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Internal names may be shortened; preserve dynamically invoked entry points below.
-keep class xiao.bu.tv.PlayerRootLayout { public <init>(...); }
-keep interface xiao.bu.tv.radio.RadioUi { *; }

# Ku9, web resolvers and the in-app remote invoke these methods from JavaScript.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Android 4.x calls this undocumented WebChromeClient callback reflectively.
-keepclassmembers class * extends android.webkit.WebChromeClient {
    public void openFileChooser(...);
}

-keep class xiao.bu.tv.NativeQuickJs { *; }
-keep class xiao.bu.tv.LegacyTlsSocket { *; }
-keep interface xiao.bu.tv.NativeQuickJs$Host { *; }
-keepclassmembers class * implements xiao.bu.tv.NativeQuickJs$Host {
    public java.lang.String invoke(int, java.lang.String[]);
    public boolean isCancelled();
}

# OkHttp 3.12 uses optional annotations and probes Conscrypt before loading it.
# Keep the package-relative publicsuffixes.gz lookup working after obfuscation.
-dontwarn javax.annotation.**
-dontwarn org.codehaus.mojo.animal_sniffer.IgnoreJRERequirement
-dontwarn org.conscrypt.**
-keepnames class okhttp3.internal.publicsuffix.PublicSuffixDatabase

# Called from the native MediaCodec output bridge.
-keep class xiao.bu.tv.NativeHdrOutput { public *; }

# ABI shared with downloaded channel DEX JARs.
-keep interface xiao.bu.tv.jar.ChannelPlugin { *; }
-keep interface xiao.bu.tv.jar.ChannelPlugin$Host { *; }
-keep interface xiao.bu.tv.jar.ChannelPlugin$BrowserHost { *; }
-keep interface xiao.bu.tv.jar.ChannelPlugin$DirectoryHost { *; }
-keep interface xiao.bu.tv.jar.ChannelPlugin$NativeHost { *; }
-keep interface xiao.bu.tv.jar.ChannelPlugin$NativePage { *; }
-keepclassmembers class * implements xiao.bu.tv.jar.ChannelPlugin$Host { public *; }

# Downloaded native channels call these public APIs outside the host's reachability graph.
-keep class okhttp3.** { public protected *; }
-keep interface okhttp3.** { *; }
-keep class okio.** { public protected *; }
-keep interface okio.** { *; }
-keep class tv.danmaku.ijk.media.player.AbstractMediaPlayer { *; }
-keep interface tv.danmaku.ijk.media.player.IMediaPlayer { *; }
-keep interface tv.danmaku.ijk.media.player.IMediaPlayer$* { *; }
-keep class tv.danmaku.ijk.media.player.MediaInfo { *; }
-keep class tv.danmaku.ijk.media.player.IjkTimedText { *; }
-keep interface tv.danmaku.ijk.media.player.misc.ITrackInfo { *; }
-keep interface tv.danmaku.ijk.media.player.misc.IMediaFormat { *; }

# PY 点播（arm64 pyVod 构建）：PyVodRuntime 全部用反射调用 Chaquopy，
# 类名与方法名一旦被 R8 重命名，运行时会 NoSuchMethod / ClassNotFound。
-keep class com.chaquo.python.** { *; }
-keep class com.chaquo.python.android.** { *; }
-dontwarn com.chaquo.python.**

# VST 668 引擎（:vst 独立进程）：JNI 符号名写死为
# Java_com_tvbus_engine_TVCore_xxx，类名和所有 native 方法名必须原样保留，
# 否则 UnsatisfiedLinkError。Service/Client/Loader 按类名跨进程查找，同样不能改名。
-keep class com.tvbus.engine.TVCore { *; }
-keep interface com.tvbus.engine.TVListener { *; }
-keep class com.tvbus.engine.TVService { *; }
-keep class xiao.bu.tv.vst.** { *; }

# libmpvplayer.so 按固定 JNI 名回调 is.xyz.mpv.MPV 的 event/eventProperty/logMessage，
# 一旦 R8 重命名或裁剪这些回调方法，native 侧会直接 abort（SIGSEGV）。
-keep class is.xyz.mpv.MPV { *; }
-keep class is.xyz.mpv.MPVLib { *; }
-keep class is.xyz.mpv.MPVLib$* { *; }
