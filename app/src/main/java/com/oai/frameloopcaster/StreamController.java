package com.oai.frameloopcaster;

import android.content.Context;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.PowerManager;
import android.util.Log;

import com.arthenica.ffmpegkit.FFmpegKit;
import com.arthenica.ffmpegkit.FFmpegKitConfig;
import com.arthenica.ffmpegkit.FFmpegSession;
import com.arthenica.ffmpegkit.ReturnCode;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class StreamController implements AutoCloseable {
    private static final String TAG = "FrameLoopAudio";

    enum Mode { LOOP, PING_PONG }

    interface Listener {
        void onStatus(String status);
        void onError(String message, Throwable error);
        void onCacheUsage(long bytes, int preparedFiles);
    }

    static final class Framing {
        final float zoom;
        final float centerX;
        final float centerY;
        final boolean dualView;

        Framing(float zoom, float centerX, float centerY, boolean dualView) {
            this.zoom = zoom;
            this.centerX = centerX;
            this.centerY = centerY;
            this.dualView = dualView;
        }
    }

    private static final int FPS = 30;
    private static final double REVERSE_CHUNK_SECONDS = 1.0;
    private static final long MAX_PING_PONG_MS = 60_000L;
    private static final long MAX_PREPARED_CACHE_BYTES = 512L * 1024L * 1024L;
    private static final long WAKE_LOCK_TIMEOUT_MS = 12L * 60L * 60L * 1000L;

    private final Context context;
    private volatile Listener listener;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final PowerManager.WakeLock wakeLock;

    private volatile UpnpRenderer activeRenderer;
    private volatile String activeUrl;
    private volatile LiveHttpServer httpServer;
    private volatile String pipePath;
    private volatile long streamSessionId = -1L;
    private volatile boolean stopping = false;
    private volatile boolean foregroundActive = false;
    private volatile String lastStatus = "Ready.";

    StreamController(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        PowerManager powerManager = (PowerManager) this.context.getSystemService(Context.POWER_SERVICE);
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                "FrameLoopCaster:Streaming");
        wakeLock.setReferenceCounted(false);
    }

    void setListener(Listener listener) {
        this.listener = listener;
        if (listener != null) listener.onStatus(lastStatus);
    }

    void clearListener(Listener expectedListener) {
        // Activity recreation can create the replacement before destroying the old instance.
        // Only the Activity that is still registered may detach itself.
        if (listener == expectedListener) listener = null;
    }

    void start(MediaItem item, UpnpRenderer renderer, Mode mode, Framing framing) {
        worker.submit(() -> {
            boolean hadActivePipeline = hasActivePipeline();
            UpnpRenderer oldRenderer = activeRenderer;
            String oldUrl = activeUrl;
            LiveHttpServer oldServer = httpServer;
            String oldPipe = pipePath;
            long oldSessionId = streamSessionId;

            foregroundActive = true;
            CastingKeepAliveService.startOrUpdate(context, hadActivePipeline
                    ? "Preparing the next cast; current cast continues"
                    : "Preparing media for TV");
            if (!wakeLock.isHeld()) wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS);

            File prepared;
            try {
                if (mode == Mode.PING_PONG && item.isVideo() && item.durationMs > MAX_PING_PONG_MS) {
                    throw new IllegalArgumentException(
                            "Ping-pong is limited to clips <= 60 s in v0.1. " +
                            "Longer clips would create too many temporary reverse segments.");
                }

                status(hadActivePipeline
                        ? "Preparing next media... Current cast continues."
                        : "Preparing media...");
                prepared = prepare(item, mode, framing, renderer.outputSpec);
            } catch (Throwable preparationError) {
                if (!hadActivePipeline) releaseForegroundAndWakeLock();
                error((hadActivePipeline
                        ? "Unable to prepare next cast; current cast is still running: "
                        : "Unable to start cast: ") + preparationError.getMessage(), preparationError);
                return;
            }

            String nextPipe = null;
            LiveHttpServer nextServer = null;
            long nextSessionId = -1L;
            boolean tvSwitchAttempted = false;
            try {
                status(hadActivePipeline
                        ? "Starting next stream while current cast continues..."
                        : "Starting continuous MPEG-TS stream...");
                nextPipe = FFmpegKitConfig.registerNewFFmpegPipe(context);
                nextServer = new LiveHttpServer(nextPipe);
                nextServer.start();

                // registerNewFFmpegPipe deliberately creates the FIFO before FFmpeg opens it.
                // -y confirms that this existing output path is the intended named pipe.
                String command = "-y -hide_banner -loglevel warning -re -stream_loop -1 -i " +
                        prepared.getAbsolutePath() +
                        " -map 0:v:0 -map 0:a:0 -c:v copy -bsf:v h264_mp4toannexb" +
                        " -c:a copy" +
                        " -mpegts_flags +resend_headers -muxdelay 0 -muxpreload 0" +
                        " -f mpegts " + nextPipe;

                FFmpegSession session = FFmpegKit.executeAsync(command, completed -> {
                    if (!stopping && !ReturnCode.isCancel(completed.getReturnCode()) &&
                            completed.getSessionId() == streamSessionId) {
                        status("Stream process stopped: " + completed.getReturnCode());
                    }
                });
                nextSessionId = session.getSessionId();

                String host = findLanIpv4();
                if (host == null) throw new IllegalStateException("No LAN IPv4 address found");
                String nextUrl = "http://" + host + ":" + nextServer.getPort() + "/live.ts";

                status(hadActivePipeline
                        ? "Switching TV to prepared media..."
                        : "Sending stream URL to " + renderer.friendlyName + "...");
                tvSwitchAttempted = true;
                renderer.setUri(nextUrl);
                renderer.playAndWaitUntilPlaying();

                // Publish the new pipeline before retiring the old one. No AVTransport Stop is
                // sent when both casts use the same TV, so the renderer sees one direct URI switch.
                activeRenderer = renderer;
                activeUrl = nextUrl;
                pipePath = nextPipe;
                httpServer = nextServer;
                streamSessionId = nextSessionId;
                stopping = false;

                if (oldRenderer != null && oldRenderer != renderer) {
                    try { oldRenderer.stop(); } catch (Exception ignored) {}
                }
                closePipeline(oldSessionId, oldServer, oldPipe);
                status("Casting. The TV sees one continuous live stream.");
            } catch (Throwable t) {
                closePipeline(nextSessionId, nextServer, nextPipe);
                boolean previousCastRestored = hadActivePipeline && !tvSwitchAttempted;
                if (hadActivePipeline && tvSwitchAttempted && oldRenderer != null && oldUrl != null) {
                    status("New cast failed; restoring previous cast...");
                    try {
                        oldRenderer.setUri(oldUrl);
                        oldRenderer.playAndWaitUntilPlaying();
                        previousCastRestored = true;
                    } catch (Exception restoreError) {
                        t.addSuppressed(restoreError);
                    }
                }
                if (!hadActivePipeline) {
                    releaseForegroundAndWakeLock();
                } else if (!previousCastRestored) {
                    // Do not claim that the old cast survived when the TV rejected its rollback.
                    // Its local pipeline is still the published one at this point, so stopInternal
                    // retires it and clears the foreground service consistently.
                    stopInternal();
                }
                String prefix;
                if (!hadActivePipeline) {
                    prefix = "Unable to start cast: ";
                } else if (previousCastRestored) {
                    prefix = "Unable to switch cast; previous cast continues: ";
                } else {
                    prefix = "Unable to switch cast and previous cast could not be restored: ";
                }
                error(prefix + t.getMessage(), t);
            }
        });
    }

    void stop() {
        worker.submit(() -> {
            try {
                stopInternal();
                status("Stopped.");
            } catch (Exception e) {
                error("Stop failed: " + e.getMessage(), e);
            }
        });
    }

    void clearCache() {
        worker.submit(() -> {
            File dir = new File(context.getCacheDir(), "prepared");
            deleteRecursively(dir);
            status("Prepared-media cache cleared.");
            notifyCacheUsage();
        });
    }

    void refreshCacheUsage() {
        worker.submit(() -> {
            File dir = new File(context.getCacheDir(), "prepared");
            cleanTemporaryFiles(dir);
            prunePreparedCache(dir, null);
            notifyCacheUsage();
        });
    }

    private File prepare(MediaItem item, Mode mode, Framing framing, OutputSpec outputSpec) throws Exception {
        File dir = new File(context.getCacheDir(), "prepared");
        if (!dir.exists() && !dir.mkdirs()) throw new IllegalStateException("Cannot create cache directory");

        // The schema, output canvas and layout are part of the key so incompatible old files are
        // never reused after an app update or a TV-format change.
        String keyText = "layout-v3|" + item.uri + "|" + item.modifiedMs + "|" + mode + "|" +
                outputSpec.width + "x" + outputSpec.height + "|dual=" + framing.dualView + "|" +
                String.format(Locale.US, "%.4f|%.4f|%.4f", framing.zoom, framing.centerX, framing.centerY);
        String key = Integer.toHexString(keyText.hashCode());
        File output = new File(dir, "prepared_" + key + ".mp4");
        if (output.isFile() && output.length() > 16 * 1024) {
            // lastModified acts as LRU recency for the bounded prepared-media cache.
            //noinspection ResultOfMethodCallIgnored
            output.setLastModified(System.currentTimeMillis());
            status("Using cached prepared media.");
            notifyCacheUsage();
            return output;
        }

        Uri uri = item.uri;
        String input = FFmpegKitConfig.getSafParameterForRead(context, uri);
        String filter = buildFramingFilter(item, framing, outputSpec);
        String videoFilter = filterComplexArgs(filter);

        if (item.isImage()) {
            String command = "-y -hide_banner -loglevel warning -loop 1 -framerate " + FPS +
                    " -i " + input +
                    " -f lavfi -i anullsrc=channel_layout=stereo:sample_rate=48000" +
                    " -t 1" + videoFilter + " -map 1:a:0" +
                    encodeArgs() + audioEncodeArgs() + " -shortest " + output.getAbsolutePath();
            executeOrThrow(command, output, "image prepare");
            return finishPrepared(output, dir);
        }

        boolean hasAudio = hasAudioTrack(uri);
        Log.i(TAG, item.name + ": source audio=" + hasAudio);
        status(hasAudio
                ? "Preparing media with source audio..."
                : "Preparing silent media with compatibility audio...");
        if (mode == Mode.LOOP) {
            String command;
            if (hasAudio) {
                command = "-y -hide_banner -loglevel warning -i " + input +
                        videoFilter + " -map 0:a:0 -af apad" +
                        encodeArgs() + audioEncodeArgs() + " -shortest " +
                        output.getAbsolutePath();
            } else {
                command = "-y -hide_banner -loglevel warning -i " + input +
                        " -f lavfi -i anullsrc=channel_layout=stereo:sample_rate=48000" +
                        videoFilter + " -map 1:a:0" +
                        encodeArgs() + audioEncodeArgs() + " -shortest " +
                        output.getAbsolutePath();
            }
            executeOrThrow(command, output, "video prepare");
            return finishPrepared(output, dir);
        }

        File prepared = preparePingPong(item, input, filter, dir, output, key, hasAudio);
        return finishPrepared(prepared, dir);
    }

    private File preparePingPong(MediaItem item, String input, String filter,
                                 File dir, File output, String key, boolean hasAudio) throws Exception {
        File forward = new File(dir, "tmp_forward_" + key + ".mp4");
        File pingPongVideo = new File(dir, "tmp_pingpong_video_" + key + ".mp4");
        File audioOnce = new File(dir, "tmp_audio_once_" + key + ".m4a");
        File audioConcatList = new File(dir, "tmp_audio_concat_" + key + ".txt");
        List<File> reverseSegments = new ArrayList<>();
        File concatList = new File(dir, "tmp_concat_" + key + ".txt");

        try {
            status("Preparing ping-pong: forward pass...");
            String forwardCommand = "-y -hide_banner -loglevel warning -i " + input +
                    filterComplexArgs(filter) + " -an" + encodeArgs() + " " + forward.getAbsolutePath();
            executeOrThrow(forwardCommand, forward, "ping-pong forward prepare");

            double totalSec = Math.max(1.0 / FPS, item.durationMs / 1000.0);
            int count = Math.max(1, (int) Math.ceil(totalSec / REVERSE_CHUNK_SECONDS));

            int outputIndex = 0;
            for (int temporalIndex = count - 1; temporalIndex >= 0; temporalIndex--) {
                double start = temporalIndex * REVERSE_CHUNK_SECONDS;
                double duration = Math.min(REVERSE_CHUNK_SECONDS, totalSec - start);
                if (duration <= 0.0001) continue;

                int frameCount = Math.max(1, (int) Math.round(duration * FPS));
                int startFrame = temporalIndex == 0 ? 1 : 0;
                int endFrame = frameCount - (temporalIndex == count - 1 ? 1 : 0);
                if (endFrame <= startFrame) continue;

                File segment = new File(dir, String.format(Locale.US,
                        "tmp_rev_%s_%03d.mp4", key, outputIndex++));
                reverseSegments.add(segment);

                status(String.format(Locale.US,
                        "Preparing ping-pong: reverse chunk %d/%d...", outputIndex, count));

                String reverseFilter = "trim=start_frame=" + startFrame +
                        ":end_frame=" + endFrame +
                        ",reverse,setpts=N/(" + FPS + "*TB),format=yuv420p";
                String segmentCommand = String.format(Locale.US,
                        "-y -hide_banner -loglevel warning -ss %.6f -i %s -t %.6f -an -vf %s%s %s",
                        start, forward.getAbsolutePath(), duration, reverseFilter,
                        encodeArgs(), segment.getAbsolutePath());
                executeOrThrow(segmentCommand, segment, "reverse chunk");
            }

            if (reverseSegments.isEmpty()) {
                // Extremely short clip: a distinct reverse interior does not exist.
                copyFile(forward, pingPongVideo);
            } else {
                try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(
                        new FileOutputStream(concatList), StandardCharsets.UTF_8))) {
                    writer.write("file '" + escapeConcatPath(forward.getAbsolutePath()) + "'\n");
                    for (File segment : reverseSegments) {
                        writer.write("file '" + escapeConcatPath(segment.getAbsolutePath()) + "'\n");
                    }
                }

                status("Preparing ping-pong: joining forward + reverse...");
                String concatCopy = "-y -hide_banner -loglevel warning -f concat -safe 0 -i " +
                        concatList.getAbsolutePath() + " -an -c copy -movflags +faststart " +
                        pingPongVideo.getAbsolutePath();
                FFmpegSession concatSession = FFmpegKit.execute(concatCopy);
                if (!ReturnCode.isSuccess(concatSession.getReturnCode()) ||
                        !pingPongVideo.isFile() || pingPongVideo.length() == 0) {
                    if (pingPongVideo.exists()) pingPongVideo.delete();
                    String concatReencode = "-y -hide_banner -loglevel warning -f concat -safe 0 -i " +
                            concatList.getAbsolutePath() + " -an" + encodeArgs() + " " +
                            pingPongVideo.getAbsolutePath();
                    executeOrThrow(concatReencode, pingPongVideo, "ping-pong concat");
                }
            }

            status(hasAudio
                    ? "Preparing ping-pong: adding forward audio twice..."
                    : "Preparing ping-pong: adding silent compatibility audio...");
            String muxCommand;
            if (hasAudio) {
                // SAF handles are single-use in FFmpegKit. Register a fresh handle here instead of
                // reusing the one consumed by the forward-video pass above.
                String audioInput = FFmpegKitConfig.getSafParameterForRead(context, item.uri);
                String extractAudio = "-y -hide_banner -loglevel warning -i " + audioInput +
                        " -map 0:a:0 -vn" + audioEncodeArgs() +
                        " -movflags +faststart " + audioOnce.getAbsolutePath();
                executeOrThrow(extractAudio, audioOnce, "ping-pong audio extract");

                // Concatenating a local AAC file twice is deterministic and keeps both passes in
                // the normal direction. Directly looping the SAF source is not seekable reliably.
                try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(
                        new FileOutputStream(audioConcatList), StandardCharsets.UTF_8))) {
                    String audioPath = escapeConcatPath(audioOnce.getAbsolutePath());
                    writer.write("file '" + audioPath + "'\n");
                    writer.write("file '" + audioPath + "'\n");
                }
                muxCommand = "-y -hide_banner -loglevel warning -i " +
                        pingPongVideo.getAbsolutePath() +
                        " -f concat -safe 0 -i " + audioConcatList.getAbsolutePath() +
                        " -map 0:v:0 -map 1:a:0 -c:v copy -c:a copy" +
                        " -shortest -movflags +faststart " + output.getAbsolutePath();
            } else {
                muxCommand = "-y -hide_banner -loglevel warning -i " +
                        pingPongVideo.getAbsolutePath() +
                        " -f lavfi -i anullsrc=channel_layout=stereo:sample_rate=48000" +
                        " -map 0:v:0 -map 1:a:0 -c:v copy" + audioEncodeArgs() +
                        " -shortest -movflags +faststart " + output.getAbsolutePath();
            }
            executeOrThrow(muxCommand, output, "ping-pong audio mux");
            return output;
        } finally {
            // Only the final cached ping-pong MP4 is retained.
            if (forward.exists()) forward.delete();
            for (File f : reverseSegments) if (f.exists()) f.delete();
            if (concatList.exists()) concatList.delete();
            if (pingPongVideo.exists()) pingPongVideo.delete();
            if (audioOnce.exists()) audioOnce.delete();
            if (audioConcatList.exists()) audioConcatList.delete();
        }
    }

    private void executeOrThrow(String command, File expectedOutput, String stage) throws Exception {
        FFmpegSession session = FFmpegKit.execute(command);
        if (!ReturnCode.isSuccess(session.getReturnCode()) ||
                !expectedOutput.isFile() || expectedOutput.length() == 0) {
            String details = session.getOutput();
            if (details != null && details.length() > 1800) {
                details = details.substring(details.length() - 1800);
            }
            throw new IllegalStateException(stage + " failed (" + session.getReturnCode() + "): " + details);
        }
    }

    private File finishPrepared(File output, File directory) {
        //noinspection ResultOfMethodCallIgnored
        output.setLastModified(System.currentTimeMillis());
        cleanTemporaryFiles(directory);
        prunePreparedCache(directory, output);
        notifyCacheUsage();
        return output;
    }

    private void cleanTemporaryFiles(File directory) {
        File[] files = directory == null ? null : directory.listFiles();
        if (files == null) return;
        for (File file : files) {
            if (file.isFile() && file.getName().startsWith("tmp_")) {
                // Temporary reverse chunks are only valid inside one preparation session.
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
        }
    }

    private void prunePreparedCache(File directory, File keep) {
        File[] listed = directory == null ? null : directory.listFiles(file ->
                file.isFile() && file.getName().startsWith("prepared_") &&
                        file.getName().endsWith(".mp4"));
        if (listed == null || listed.length == 0) return;
        List<File> files = new ArrayList<>();
        Collections.addAll(files, listed);
        files.sort(Comparator.comparingLong(File::lastModified));
        long total = 0L;
        for (File file : files) total += Math.max(0L, file.length());
        for (File file : files) {
            if (total <= MAX_PREPARED_CACHE_BYTES) break;
            if (keep != null && keep.equals(file)) continue;
            long length = Math.max(0L, file.length());
            if (file.delete()) total -= length;
        }
    }

    private void notifyCacheUsage() {
        File directory = new File(context.getCacheDir(), "prepared");
        File[] files = directory.listFiles(file ->
                file.isFile() && file.getName().startsWith("prepared_") &&
                        file.getName().endsWith(".mp4"));
        long bytes = 0L;
        int count = 0;
        if (files != null) {
            count = files.length;
            for (File file : files) bytes += Math.max(0L, file.length());
        }
        if (listener != null) listener.onCacheUsage(bytes, count);
    }

    private String buildFramingFilter(MediaItem item, Framing framing, OutputSpec outputSpec) {
        int srcW = Math.max(1, item.width);
        int srcH = Math.max(1, item.height);

        if (framing.dualView && isDualEligible(item, outputSpec)) {
            return buildDualFilter(srcW, srcH, framing, outputSpec);
        }

        int outW = outputSpec.width;
        int outH = outputSpec.height;
        double coverScale = Math.max((double) outW / srcW, (double) outH / srcH);
        double fitScale = Math.min((double) outW / srcW, (double) outH / srcH);
        double minZoom = fitScale / coverScale;
        double scale = coverScale * Math.max(minZoom, framing.zoom);
        int scaledW = even((int) Math.ceil(srcW * scale));
        int scaledH = even((int) Math.ceil(srcH * scale));

        int cropW = Math.min(outW, scaledW);
        int cropH = Math.min(outH, scaledH);
        int maxX = Math.max(0, scaledW - cropW);
        int maxY = Math.max(0, scaledH - cropH);
        int cropX = clamp((int) Math.round((framing.centerX + 1.0) * 0.5 * maxX), 0, maxX);
        int cropY = clamp((int) Math.round((framing.centerY + 1.0) * 0.5 * maxY), 0, maxY);
        int padX = Math.max(0, (outW - cropW) / 2);
        int padY = Math.max(0, (outH - cropH) / 2);

        return "[0:v]fps=" + FPS +
                ",scale=" + scaledW + ":" + scaledH + ":flags=lanczos" +
                ",crop=" + cropW + ":" + cropH + ":" + cropX + ":" + cropY +
                ",pad=" + outW + ":" + outH + ":" + padX + ":" + padY + ":black" +
                ",setsar=1,format=yuv420p[v]";
    }

    static boolean isDualEligible(MediaItem item, OutputSpec outputSpec) {
        if (item == null || item.width <= 0 || item.height <= 0) return false;
        double fittedWidth = (double) item.width * outputSpec.height / item.height;
        return fittedWidth <= outputSpec.width * (2.0 / 3.0);
    }

    private String buildDualFilter(int srcW, int srcH, Framing framing, OutputSpec outputSpec) {
        int outW = outputSpec.width;
        int outH = outputSpec.height;
        int leftW = even((int) Math.round((double) srcW * outH / srcH));
        leftW = clamp(leftW, 2, outW - 2);
        int rightW = outW - leftW;

        double coverScale = Math.max((double) rightW / srcW, (double) outH / srcH);
        double scale = coverScale * Math.max(1.0, framing.zoom);
        int scaledW = Math.max(rightW, even((int) Math.ceil(srcW * scale)));
        int scaledH = Math.max(outH, even((int) Math.ceil(srcH * scale)));
        int maxX = scaledW - rightW;
        int maxY = scaledH - outH;
        int cropX = clamp((int) Math.round((framing.centerX + 1.0) * 0.5 * maxX), 0, maxX);
        int cropY = clamp((int) Math.round((framing.centerY + 1.0) * 0.5 * maxY), 0, maxY);

        return "[0:v]fps=" + FPS + ",split=2[leftSource][rightSource];" +
                "[leftSource]scale=" + leftW + ":" + outH + ":flags=lanczos,setsar=1[left];" +
                "[rightSource]scale=" + scaledW + ":" + scaledH + ":flags=lanczos" +
                ",crop=" + rightW + ":" + outH + ":" + cropX + ":" + cropY +
                ",setsar=1[right];[left][right]hstack=inputs=2,format=yuv420p[v]";
    }

    private String filterComplexArgs(String filter) {
        return " -filter_complex \"" + filter + "\" -map \"[v]\"";
    }

    private String encodeArgs() {
        // One-second GOP makes a live MPEG-TS join/rejoin much friendlier to old DLNA renderers.
        return " -c:v libx264 -preset superfast -crf 22 -profile:v main -level 4.0" +
                " -pix_fmt yuv420p -g " + FPS + " -keyint_min " + FPS +
                " -sc_threshold 0 -movflags +faststart";
    }

    private String audioEncodeArgs() {
        return " -c:a aac -b:a 160k -ar 48000 -ac 2";
    }

    private boolean hasAudioTrack(Uri uri) {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(context, uri, null);
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) return true;
            }
        } catch (Exception ignored) {
            // Treat unreadable or unusual audio tracks as absent; video can still be cast silently.
        } finally {
            try { extractor.release(); } catch (Exception ignored) {}
        }
        return false;
    }

    private boolean hasActivePipeline() {
        return activeRenderer != null && httpServer != null && streamSessionId >= 0;
    }

    private void stopInternal() {
        stopping = true;
        UpnpRenderer renderer = activeRenderer;
        activeRenderer = null;
        activeUrl = null;
        if (renderer != null) {
            try { renderer.stop(); } catch (Exception ignored) {}
        }
        LiveHttpServer server = httpServer;
        httpServer = null;
        String pipe = pipePath;
        pipePath = null;
        long sessionId = streamSessionId;
        streamSessionId = -1L;
        closePipeline(sessionId, server, pipe);
        releaseForegroundAndWakeLock();
    }

    private void closePipeline(long sessionId, LiveHttpServer server, String pipe) {
        if (sessionId >= 0) {
            try { FFmpegKit.cancel(sessionId); } catch (Exception ignored) {}
        }
        if (server != null) {
            try { server.close(); } catch (Exception ignored) {}
        }
        if (pipe != null) {
            try { FFmpegKitConfig.closeFFmpegPipe(pipe); } catch (Exception ignored) {}
        }
    }

    private void releaseForegroundAndWakeLock() {
        foregroundActive = false;
        CastingKeepAliveService.stopService(context);
        if (wakeLock.isHeld()) {
            try { wakeLock.release(); } catch (Exception ignored) {}
        }
    }

    private static String findLanIpv4() throws Exception {
        List<NetworkInterface> interfaces = Collections.list(NetworkInterface.getNetworkInterfaces());
        // Prefer the normal Android Wi-Fi interface over VPN/tether interfaces.
        for (NetworkInterface nif : interfaces) {
            String name = nif.getName() == null ? "" : nif.getName().toLowerCase(Locale.ROOT);
            if ((name.startsWith("wlan") || name.startsWith("wifi")) && nif.isUp() && !nif.isLoopback()) {
                String address = firstSiteLocalIpv4(nif);
                if (address != null) return address;
            }
        }
        for (NetworkInterface nif : interfaces) {
            if (!nif.isUp() || nif.isLoopback()) continue;
            String address = firstSiteLocalIpv4(nif);
            if (address != null) return address;
        }
        return null;
    }

    private static String firstSiteLocalIpv4(NetworkInterface nif) {
        for (java.net.InetAddress address : Collections.list(nif.getInetAddresses())) {
            if (address instanceof Inet4Address && address.isSiteLocalAddress()) {
                return address.getHostAddress();
            }
        }
        return null;
    }

    private static void copyFile(File source, File target) throws Exception {
        try (java.io.FileInputStream in = new java.io.FileInputStream(source);
             java.io.FileOutputStream out = new java.io.FileOutputStream(target)) {
            byte[] buffer = new byte[128 * 1024];
            int n;
            while ((n = in.read(buffer)) >= 0) out.write(buffer, 0, n);
        }
    }

    private static String escapeConcatPath(String path) {
        // App-private Android cache paths do not normally contain apostrophes, but keep concat syntax valid.
        return path.replace("'", "'\\''");
    }

    private void status(String text) {
        lastStatus = text;
        if (foregroundActive) CastingKeepAliveService.startOrUpdate(context, text);
        Listener current = listener;
        if (current != null) current.onStatus(text);
    }

    private void error(String text, Throwable t) {
        lastStatus = text;
        if (foregroundActive) CastingKeepAliveService.startOrUpdate(context, text);
        Listener current = listener;
        if (current != null) current.onError(text, t);
    }

    private static int even(int v) { return (v & 1) == 0 ? v : v + 1; }
    private static int clamp(int v, int min, int max) { return Math.max(min, Math.min(max, v)); }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) for (File c : children) deleteRecursively(c);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    @Override
    public void close() {
        try { stopInternal(); } catch (Exception ignored) {}
        worker.shutdownNow();
    }
}
