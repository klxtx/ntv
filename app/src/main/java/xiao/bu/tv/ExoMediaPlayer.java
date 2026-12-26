package xiao.bu.tv;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import android.view.SurfaceHolder;

import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;

import tv.danmaku.ijk.media.player.AbstractMediaPlayer;
import tv.danmaku.ijk.media.player.IMediaPlayer;
import tv.danmaku.ijk.media.player.MediaInfo;
import tv.danmaku.ijk.media.player.misc.IMediaFormat;
import tv.danmaku.ijk.media.player.misc.ITrackInfo;

/**
 * Media3 ExoPlayer backend implementing IJK's {@link IMediaPlayer} contract.
 *
 * It lets MainActivity drive ExoPlayer through the same lifecycle, Surface,
 * loading and error callbacks as IJK. {@code setEnableDecoderFallback(true)}
 * is the key difference: when another app still holds a MediaCodec instance
 * after moving to background, Media3 tries the next suitable decoder instead
 * of leaving a black video surface with working audio.
 */
final class ExoMediaPlayer extends AbstractMediaPlayer {
    private final ExoPlayer player;
    private final Context appContext;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final java.util.Map<String, String> requestHeaders = new java.util.HashMap<>();
    private String dataSource = "";
    private int videoWidth, videoHeight;
    private boolean prepared, playWhenReady, looping, released;
    private float volume = 1f;
    private SurfaceHolder surfaceHolder;
    private volatile ITrackInfo[] trackInfo = new ITrackInfo[0];
    private final boolean preferSoftwareVideo;
    private volatile String actualVideoDecoderName = "";
    private volatile boolean actualVideoDecoderSoftware;

    ExoMediaPlayer(Context context) {
        this(context, false);
    }

    /** softwareVideo=true 时只给视频选软件 MediaCodec（EXO软解）；否则优先硬件解码器。 */
    ExoMediaPlayer(Context context, boolean softwareVideo) {
        appContext = context instanceof android.app.Activity
                ? context.getApplicationContext() : context;
        preferSoftwareVideo = softwareVideo;
        actualVideoDecoderSoftware = softwareVideo;
        DefaultRenderersFactory renderers = new DefaultRenderersFactory(context)
                .setEnableDecoderFallback(true)
                .forceEnableMediaCodecAsynchronousQueueing()
                .setMediaCodecSelector(new MediaCodecSelector() {
                    @Override
                    public java.util.List<MediaCodecInfo> getDecoderInfos(
                            String mimeType, boolean requiresSecureDecoder,
                            boolean requiresTunnelingDecoder)
                            throws androidx.media3.exoplayer.mediacodec.MediaCodecUtil.DecoderQueryException {
                        java.util.List<MediaCodecInfo> all = MediaCodecSelector.DEFAULT.getDecoderInfos(
                                mimeType, requiresSecureDecoder, requiresTunnelingDecoder);
                        if (mimeType == null || !mimeType.startsWith("video/")) return all;
                        // 只做优先级排序，不删掉另一类解码器：硬解失败时仍允许
                        // setEnableDecoderFallback 回退，避免部分 SoC/模拟器上无可用解码器。
                        java.util.ArrayList<MediaCodecInfo> ordered = new java.util.ArrayList<>();
                        java.util.ArrayList<MediaCodecInfo> fallback = new java.util.ArrayList<>();
                        for (MediaCodecInfo info : all) {
                            boolean preferred = softwareVideo ? info.softwareOnly : info.hardwareAccelerated;
                            (preferred ? ordered : fallback).add(info);
                        }
                        ordered.addAll(fallback);
                        return ordered.isEmpty() ? all : ordered;
                    }
                });
        DefaultLoadControl loadControl = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(2000, 6000, 1000, 1500)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build();
        player = new ExoPlayer.Builder(context, renderers)
                .setLoadControl(loadControl)
                // Audio focus and audio-becoming-noisy are managed by MainActivity.
                .setAudioAttributes(AudioAttributes.DEFAULT, false)
                .setHandleAudioBecomingNoisy(false)
                .setWakeMode(C.WAKE_MODE_NONE)
                .build();
        player.addListener(new Player.Listener() {
            @Override public void onPlaybackStateChanged(int state) {
                if (released) return;
                if (state == Player.STATE_READY && !prepared) {
                    prepared = true;
                    notifyOnPrepared();
                } else if (state == Player.STATE_ENDED) {
                    notifyOnCompletion();
                }
            }

            @Override public void onLoadingChanged(boolean isLoading) {
                if (released) return;
                notifyOnInfo(isLoading
                        ? IMediaPlayer.MEDIA_INFO_BUFFERING_START
                        : IMediaPlayer.MEDIA_INFO_BUFFERING_END, 0);
            }

            @Override public void onVideoSizeChanged(VideoSize size) {
                if (released) return;
                videoWidth = size.width;
                videoHeight = size.height;
                notifyOnVideoSizeChanged(size.width, size.height,
                        Math.max(1, Math.round(size.pixelWidthHeightRatio * 1000f)), 1000);
            }

            @Override public void onTracksChanged(Tracks tracks) {
                if (released) return;
                trackInfo = buildTrackInfo(tracks);
                notifyOnInfo(IMediaPlayer.MEDIA_INFO_METADATA_UPDATE, 0);
            }

            @Override public void onRenderedFirstFrame() {
                if (released) return;
                notifyOnInfo(IMediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START, 0);
            }

            @Override public void onPlayerError(PlaybackException error) {
                if (released) return;
                notifyOnError(-1004, error.errorCode);
            }
        });
        player.addAnalyticsListener(new androidx.media3.exoplayer.analytics.AnalyticsListener() {
            @Override public void onVideoDecoderInitialized(
                    androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime eventTime,
                    String decoderName, long initializedTimestampMs, long initializationDurationMs) {
                if (released) return;
                actualVideoDecoderName = decoderName == null ? "" : decoderName;
                String lower = actualVideoDecoderName.toLowerCase(java.util.Locale.US);
                // c2.android / OMX.google 等属于软解；其余 OMX.qcom/c2.qti 等为硬解。
                actualVideoDecoderSoftware = !lower.isEmpty() && (lower.contains("c2.android")
                        || lower.contains("google") || lower.contains("software")
                        || lower.contains("ffmpeg") || lower.contains("avcodec"));
                android.util.Log.i("ExoMediaPlayer", "video decoder initialized: "
                        + actualVideoDecoderName + " software=" + actualVideoDecoderSoftware);
            }
        });
    }

    /** 当前实际初始化的视频解码器名，未拿到时为空。 */
    String getActualVideoDecoderName() { return actualVideoDecoderName; }

    /** 当前实际用于输出视频的解码器是否为软解。 */
    boolean isSoftwareDecoderActive() {
        if (!actualVideoDecoderName.isEmpty()) return actualVideoDecoderSoftware;
        return preferSoftwareVideo;
    }

    @Override public void setDisplay(SurfaceHolder holder) {
        if (surfaceHolder != null) player.clearVideoSurfaceHolder(surfaceHolder);
        player.clearVideoSurface();
        surfaceHolder = holder;
        if (holder != null) player.setVideoSurfaceHolder(holder);
    }

    @Override public void setSurface(Surface surface) {
        if (surfaceHolder != null) player.clearVideoSurfaceHolder(surfaceHolder);
        surfaceHolder = null;
        if (surface == null) player.clearVideoSurface();
        else player.setVideoSurface(surface);
    }

    /** 换台/释放前必须立即解绑视频输出，否则旧 MediaCodec 会继续往新频道的 Surface 出帧。 */
    void detachSurface() {
        try {
            player.setPlayWhenReady(false);
            player.stop();
            if (surfaceHolder != null) player.clearVideoSurfaceHolder(surfaceHolder);
            player.clearVideoSurface();
            surfaceHolder = null;
        } catch (RuntimeException ignored) {
        }
    }

    /** 点播直链请求头（Referer/User-Agent/Cookie），需在 setDataSource 前设置。 */
    void setRequestHeaders(java.util.Map<String, String> headers) {
        requestHeaders.clear();
        if (headers == null) return;
        for (java.util.Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) continue;
            requestHeaders.put(entry.getKey(), entry.getValue());
        }
    }

    @Override public void setDataSource(String path) {
        dataSource = path == null ? "" : path;
        MediaItem item = MediaItem.fromUri(Uri.parse(dataSource));
        if (requestHeaders.isEmpty()) {
            player.setMediaItem(item);
            return;
        }
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setDefaultRequestProperties(new java.util.HashMap<>(requestHeaders));
        player.setMediaSource(new DefaultMediaSourceFactory(http,
                new androidx.media3.extractor.DefaultExtractorsFactory())
                .createMediaSource(item), true);
    }

    @Override public void setDataSource(Context context, Uri uri) {
        setDataSource(uri == null ? "" : uri.toString());
    }

    @Override public void setDataSource(Context context, Uri uri,
            java.util.Map<String, String> headers) {
        setRequestHeaders(headers);
        setDataSource(uri == null ? "" : uri.toString());
    }

    @Override public void setDataSource(java.io.FileDescriptor fd) {
        throw new UnsupportedOperationException("ExoMediaPlayer requires a network media URL");
    }

    @Override public String getDataSource() { return dataSource; }

    @Override public void prepareAsync() {
        prepared = false;
        player.prepare();
        player.setPlayWhenReady(playWhenReady);
    }

    @Override public void start() {
        playWhenReady = true;
        player.setPlayWhenReady(true);
    }

    @Override public void pause() {
        playWhenReady = false;
        player.setPlayWhenReady(false);
    }

    @Override public void stop() { player.stop(); }

    @Override public boolean isPlaying() {
        return player.getPlayWhenReady() && player.getPlaybackState() == Player.STATE_READY;
    }

    @Override public void seekTo(long msec) {
        player.seekTo(msec);
        main.post(() -> { if (!released) notifyOnSeekComplete(); });
    }

    @Override public long getCurrentPosition() { return player.getCurrentPosition(); }

    @Override public long getDuration() {
        long duration = player.getDuration();
        return duration == C.TIME_UNSET ? 0L : duration;
    }

    @Override public void release() {
        if (released) return;
        released = true;
        // MainActivity 在 PLAYER_RELEASE_WORKER 后台线程释放旧播放器，而 Media3
        // 强制要求主线程访问；必须同步切回主线程解绑 Surface 并 release，
        // 否则会抛 "Player is accessed on the wrong thread" 且旧 producer 残留。
        final Runnable shutdown = () -> {
            detachSurface();
            resetListeners();
            player.release();
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            shutdown.run();
        } else {
            final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            main.post(() -> {
                try {
                    shutdown.run();
                } finally {
                    done.countDown();
                }
            });
            try {
                done.await(3L, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override public void reset() {
        prepared = false;
        player.stop();
        player.clearMediaItems();
        resetListeners();
    }

    @Override public void setVolume(float left, float right) {
        volume = Math.max(0f, Math.min(1f, (left + right) / 2f));
        player.setVolume(volume);
    }

    /** 点播倍速（IMediaPlayer 契约无此方法，由 MainActivity 直接调用）。 */
    void setPlaybackSpeed(float speed) {
        if (released) return;
        player.setPlaybackSpeed(speed);
    }

    @Override public int getAudioSessionId() { return player.getAudioSessionId(); }

    @Override public MediaInfo getMediaInfo() { return new MediaInfo(); }

    @Override public void setLogEnabled(boolean enable) { }

    @Override public boolean isPlayable() { return true; }

    @Override public void setAudioStreamType(int streamtype) { }

    @Override public void setKeepInBackground(boolean keepInBackground) { }

    @Override public int getVideoWidth() { return videoWidth; }

    @Override public int getVideoHeight() { return videoHeight; }

    @Override public int getVideoSarNum() { return 1; }

    @Override public int getVideoSarDen() { return 1; }

    @Override public void setScreenOnWhilePlaying(boolean screenOn) { }

    @Override public void setWakeMode(Context context, int mode) { }

    @Override public void setLooping(boolean looping) {
        this.looping = looping;
        player.setRepeatMode(looping ? Player.REPEAT_MODE_ONE : Player.REPEAT_MODE_OFF);
    }

    @Override public boolean isLooping() { return looping; }

    @Override public ITrackInfo[] getTrackInfo() { return trackInfo; }

    /** Selected track index in {@link #getTrackInfo()} order, or -1. */
    int getSelectedTrack(int ijkTrackType) {
        ITrackInfo[] snapshot = trackInfo;
        for (int i = 0; i < snapshot.length; i++) {
            if (snapshot[i] instanceof ExoTrackInfo) {
                ExoTrackInfo t = (ExoTrackInfo) snapshot[i];
                if (t.getTrackType() == ijkTrackType && t.selected) return i;
            }
        }
        return -1;
    }

    /** Select a track by {@link #getTrackInfo()} index; returns true if applied. */
    boolean selectTrack(int index) {
        ITrackInfo[] snapshot = trackInfo;
        if (index < 0 || index >= snapshot.length || !(snapshot[index] instanceof ExoTrackInfo)) {
            return false;
        }
        ExoTrackInfo t = (ExoTrackInfo) snapshot[index];
        TrackSelectionParameters.Builder b = player.getTrackSelectionParameters().buildUpon();
        b.setOverrideForType(new TrackSelectionOverride(t.group, t.groupIndex));
        player.setTrackSelectionParameters(b.build());
        return getSelectedTrack(t.getTrackType()) == index;
    }

    /** Disable subtitle/text tracks (IJK deselectTrack equivalent). */
    void deselectTrack(int index) {
        ITrackInfo[] snapshot = trackInfo;
        if (index < 0 || index >= snapshot.length || !(snapshot[index] instanceof ExoTrackInfo)) return;
        ExoTrackInfo t = (ExoTrackInfo) snapshot[index];
        if (t.getTrackType() != ITrackInfo.MEDIA_TRACK_TYPE_SUBTITLE
                && t.getTrackType() != ITrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT) return;
        TrackSelectionParameters.Builder b = player.getTrackSelectionParameters().buildUpon();
        b.clearOverridesOfType(t.media3Type);
        java.util.Set<Integer> disabled = new java.util.HashSet<>(
                player.getTrackSelectionParameters().disabledTrackTypes);
        disabled.add(t.media3Type);
        b.setDisabledTrackTypes(disabled);
        player.setTrackSelectionParameters(b.build());
    }

    private static ITrackInfo[] buildTrackInfo(Tracks tracks) {
        java.util.ArrayList<ITrackInfo> out = new java.util.ArrayList<>();
        for (Tracks.Group group : tracks.getGroups()) {
            int media3Type = group.getType();
            int ijkType = media3Type == C.TRACK_TYPE_AUDIO ? ITrackInfo.MEDIA_TRACK_TYPE_AUDIO
                    : media3Type == C.TRACK_TYPE_VIDEO ? ITrackInfo.MEDIA_TRACK_TYPE_VIDEO
                    : media3Type == C.TRACK_TYPE_TEXT ? ITrackInfo.MEDIA_TRACK_TYPE_SUBTITLE
                    : -1;
            if (ijkType < 0) continue;
            for (int i = 0; i < group.length; i++) {
                if (!group.isTrackSupported(i, false)) continue;
                out.add(new ExoTrackInfo(group.getMediaTrackGroup(), i, media3Type, ijkType,
                        group.getTrackFormat(i), group.isTrackSelected(i)));
            }
        }
        return out.toArray(new ITrackInfo[0]);
    }

    private static final class ExoTrackInfo implements ITrackInfo {
        final TrackGroup group;
        final int groupIndex;
        final int media3Type;
        final int ijkType;
        final Format format;
        final boolean selected;

        ExoTrackInfo(TrackGroup group, int groupIndex, int media3Type, int ijkType,
                Format format, boolean selected) {
            this.group = group;
            this.groupIndex = groupIndex;
            this.media3Type = media3Type;
            this.ijkType = ijkType;
            this.format = format;
            this.selected = selected;
        }

        @Override public int getTrackType() { return ijkType; }

        @Override public String getLanguage() {
            return format.language == null ? "" : format.language;
        }

        @Override public IMediaFormat getFormat() {
            return new IMediaFormat() {
                @Override public String getString(String key) {
                    if (IMediaFormat.KEY_MIME.equals(key)) return format.sampleMimeType;
                    return null;
                }
                @Override public int getInteger(String key) {
                    if (IMediaFormat.KEY_WIDTH.equals(key)) return format.width;
                    if (IMediaFormat.KEY_HEIGHT.equals(key)) return format.height;
                    return 0;
                }
            };
        }

        @Override public String getInfoInline() {
            StringBuilder b = new StringBuilder();
            if (format.label != null && !format.label.isEmpty()) b.append(format.label);
            if (ijkType == ITrackInfo.MEDIA_TRACK_TYPE_VIDEO) {
                if (format.width > 0 && format.height > 0) {
                    if (b.length() > 0) b.append(' ');
                    b.append(format.width).append('x').append(format.height);
                }
                if (format.frameRate > 0f) {
                    b.append(' ').append(Math.round(format.frameRate * 10f) / 10f).append("fps");
                }
                if (format.codecs != null && !format.codecs.isEmpty()) {
                    b.append(' ').append(format.codecs);
                }
            } else if (ijkType == ITrackInfo.MEDIA_TRACK_TYPE_AUDIO) {
                if (format.channelCount > 0) {
                    if (b.length() > 0) b.append(' ');
                    b.append(format.channelCount).append("ch");
                }
                if (format.sampleRate > 0) {
                    b.append(' ').append(format.sampleRate).append("Hz");
                }
                if (format.codecs != null && !format.codecs.isEmpty()) {
                    b.append(' ').append(format.codecs);
                }
            }
            return b.toString().trim();
        }
    }
}
