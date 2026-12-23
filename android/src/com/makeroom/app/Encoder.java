package com.makeroom.app;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.view.Surface;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayDeque;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntConsumer;

/** A single, blocking SDR transcode. Only writes to a newly created private file. */
public final class Encoder {
    private static final String AVC = MediaFormat.MIMETYPE_VIDEO_AVC;
    private static final String AAC = MediaFormat.MIMETYPE_AUDIO_AAC;
    private static final int EOS = MediaCodec.BUFFER_FLAG_END_OF_STREAM;
    private static final int CONFIG = MediaCodec.BUFFER_FLAG_CODEC_CONFIG;

    static int RATE = 240;

    private final AtomicBoolean cancel;
    private final IntConsumer progress;
    private final long startUs;
    private final boolean excerpt;
    private long endUs;
    private int width, height, rotation, fps;
    private int progressSent = -1;
    private float[] place;
    private MediaExtractor video, audio;
    private MediaFormat input, soundtrack;
    private MediaCodec decoder, encoder;
    private MediaMuxer muxer;
    private Surface encoderSurface;
    private FrameBridge bridge;
    private int videoTrack = -1, audioTrack = -1;
    private int framesIn, framesOut, audioPackets;
    private long lastSubmitted = -1, lastEncoded = Long.MIN_VALUE;
    private final ArrayDeque<Long> timeline = new ArrayDeque<>();
    private final MediaCodec.BufferInfo soundInfo = new MediaCodec.BufferInfo();
    private ByteBuffer soundBuffer;

    public static void encode(Context context, Uri source, File dest, int targetVideoBitrate,
                              AtomicBoolean cancel, IntConsumer progress) throws Exception {
        new Encoder(0, Long.MAX_VALUE, false, cancel, progress)
                .run(context, source, dest, targetVideoBitrate);
    }

    /** The rescue interval is [startUs,endUs). Audio cuts follow AAC packet boundaries. */
    public static void rescue(Context context, Uri source, File dest, int targetVideoBitrate,
                              long startUs, long endUs, AtomicBoolean cancel,
                              IntConsumer progress) throws Exception {
        new Encoder(startUs, endUs, true, cancel, progress)
                .run(context, source, dest, targetVideoBitrate);
    }

    private Encoder(long start, long end, boolean part, AtomicBoolean cancel, IntConsumer progress) {
        this.startUs = start;
        this.endUs = end;
        this.excerpt = part;
        this.cancel = cancel;
        this.progress = progress;
    }

    /** Where the original was filmed, when Android lets this app read it. */
    private static float[] place(Context context, Uri source) {
        if (!"media".equals(source.getAuthority()) || context.checkSelfPermission(
                "android.permission.ACCESS_MEDIA_LOCATION") != android.content.pm.PackageManager.PERMISSION_GRANTED)
            return null;
        try (android.media.MediaMetadataRetriever r = new android.media.MediaMetadataRetriever()) {
            r.setDataSource(context, android.provider.MediaStore.setRequireOriginal(source));
            String text = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_LOCATION);
            if (text == null) return null;
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("([+-][0-9.]+)([+-][0-9.]+)").matcher(text);
            if (!m.find()) return null;
            float lat = Float.parseFloat(m.group(1)), lon = Float.parseFloat(m.group(2));
            return Math.abs(lat) <= 90 && Math.abs(lon) <= 180 && (lat != 0 || lon != 0)
                    ? new float[] {lat, lon} : null;
        } catch (Exception e) {
            return null;
        }
    }

    private void check() {
        if ((cancel != null && cancel.get()) || Thread.currentThread().isInterrupted()) {
            throw new CancellationException("Encoding cancelled.");
        }
    }

    private void report(int percent) {
        if (percent > progressSent && progress != null) {
            progressSent = percent;
            progress.accept(percent);
        }
    }

    private void run(Context context, Uri source, File dest, int bitrate) throws Exception {
        check();
        require(bitrate > 0 && startUs >= 0 && endUs > startUs, "Invalid encoding settings.");
        long sourceBytes;
        try (AssetFileDescriptor asset = context.getContentResolver().openAssetFileDescriptor(source, "r")) {
            require(asset != null, "Unable to open the original.");
            sourceBytes = asset.getLength();
        }
        require(excerpt || sourceBytes > 0, "Cannot verify this video's size. Keep the original.");
        require(dest.createNewFile(), "Output path already exists.");
        boolean complete = false;
        try {
            report(0);
            try {
                place = place(context, source);
                open(context, source);
                setup(dest, bitrate);
                pump();
                check();
                muxer.stop();
            } finally {
                release();
            }
            check();
            require(dest.length() > 0 && (excerpt || dest.length() < sourceBytes),
                    "This version would not save space. Keep the original.");
            report(98);
            verify(dest);
            check();
            report(100);
            complete = true;
        } finally {
            if (!complete) dest.delete();
        }
    }

    private void open(Context context, Uri source) throws IOException {
        video = new MediaExtractor();
        video.setDataSource(context, source, null);
        for (int i = 0; i < video.getTrackCount(); i++) {
            MediaFormat f = video.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("video/") && input == null) {
                input = f;
                video.selectTrack(i);
            } else if (AAC.equals(mime) && audio == null) {
                soundtrack = f;
                audio = new MediaExtractor();
                audio.setDataSource(context, source, null);
                audio.selectTrack(i);
                soundBuffer = ByteBuffer.allocateDirect(64 * 1024);
            } else {
                throw new IOException("Extra tracks or unsupported audio. Keep the original.");
            }
        }
        require(input != null, "No video track.");
        String mime = input.getString(MediaFormat.KEY_MIME);
        int profile = input.getInteger(MediaFormat.KEY_PROFILE, 0);
        int transfer = input.getInteger(MediaFormat.KEY_COLOR_TRANSFER, 0);
        boolean highDepth = (MediaFormat.MIMETYPE_VIDEO_HEVC.equals(mime)
                && profile != 0 && profile != MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
                || (AVC.equals(mime) && (profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10
                || profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh422
                || profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh444))
                || (MediaFormat.MIMETYPE_VIDEO_VP9.equals(mime) && profile >= 4)
                || (MediaFormat.MIMETYPE_VIDEO_AV1.equals(mime) && profile >= 2);
        require(!highDepth && !MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION.equals(mime)
                        && transfer != MediaFormat.COLOR_TRANSFER_HLG
                        && transfer != MediaFormat.COLOR_TRANSFER_ST2084
                        && input.getInteger(MediaFormat.KEY_COLOR_STANDARD, 0) != MediaFormat.COLOR_STANDARD_BT2020
                        && !input.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)
                        && !input.containsKey(MediaFormat.KEY_HDR10_PLUS_INFO),
                "HDR or high color depth. Keep the original.");
        rotation = ((input.getInteger(MediaFormat.KEY_ROTATION, 0) % 360) + 360) % 360;
        width = input.getInteger(MediaFormat.KEY_WIDTH);
        height = input.getInteger(MediaFormat.KEY_HEIGHT);
        require(width > 0 && height > 0 && width % 2 == 0 && height % 2 == 0 && rotation % 90 == 0,
                "Unsupported dimensions or orientation. Keep the original.");
        require(input.getInteger(MediaFormat.KEY_PIXEL_ASPECT_RATIO_WIDTH, 1)
                        == input.getInteger(MediaFormat.KEY_PIXEL_ASPECT_RATIO_HEIGHT, 1),
                "Non-square pixels. Keep the original.");
        fps = input.containsKey(MediaFormat.KEY_FRAME_RATE)
                ? Math.round(input.getNumber(MediaFormat.KEY_FRAME_RATE).floatValue()) : 30;
        if (fps < 1) fps = 30;
        long duration = input.getLong(MediaFormat.KEY_DURATION, 0);
        require(duration > startUs, "Video duration unavailable or selection beyond the end.");
        endUs = Math.min(endUs, duration);
        if (startUs > 0) video.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        if (audio != null && startUs > 0) audio.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
    }

    private void setup(File dest, int bitrate) throws Exception {
        MediaFormat target = MediaFormat.createVideoFormat(AVC, width, height);
        target.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        target.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        target.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        target.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        target.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        for (String key : new String[] {MediaFormat.KEY_COLOR_STANDARD, MediaFormat.KEY_COLOR_TRANSFER,
                MediaFormat.KEY_COLOR_RANGE}) {
            int value = input.getInteger(key, 0);
            if (value > 0) target.setInteger(key, value);
        }
        // This is not live video. Ask the hardware for its full speed, and settle for less if it refuses.
        encoder = MediaCodec.createEncoderByType(AVC);
        if (RATE > 0) {
            target.setInteger(MediaFormat.KEY_PRIORITY, 1);
            target.setInteger(MediaFormat.KEY_OPERATING_RATE, RATE);
        }
        try {
            encoder.configure(target, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        } catch (IllegalArgumentException | IllegalStateException e) {
            encoder.release();
            target.removeKey(MediaFormat.KEY_PRIORITY);
            target.removeKey(MediaFormat.KEY_OPERATING_RATE);
            encoder = MediaCodec.createEncoderByType(AVC);
            encoder.configure(target, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        }
        encoderSurface = encoder.createInputSurface();
        bridge = new FrameBridge();
        bridge.open(encoderSurface, width, height);
        encoder.start();

        // Keep pixel orientation in the bitstream, write the display rotation once in MP4.
        input.setInteger(MediaFormat.KEY_ROTATION, 0);
        input.setInteger(MediaFormat.KEY_ALLOW_FRAME_DROP, 0);
        if (RATE > 0) {
            input.setInteger(MediaFormat.KEY_PRIORITY, 1);
            input.setInteger(MediaFormat.KEY_OPERATING_RATE, RATE);
        }
        decoder = MediaCodec.createDecoderByType(input.getString(MediaFormat.KEY_MIME));
        decoder.configure(input, bridge.surface, null, 0);
        decoder.start();
        muxer = new MediaMuxer(dest.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        muxer.setOrientationHint(rotation);
        if (place != null) muxer.setLocation(place[0], place[1]);
    }

    private void pump() throws Exception {
        MediaCodec.BufferInfo decoded = new MediaCodec.BufferInfo();
        MediaCodec.BufferInfo encoded = new MediaCodec.BufferInfo();
        boolean inputDone = false, decoderDone = false, encoderDone = false;
        long active = SystemClock.elapsedRealtime();
        while (!encoderDone) {
            check();
            require(SystemClock.elapsedRealtime() - active < 30000, "Video hardware timed out.");
            // Drain compressed data before queueing another surface frame to avoid backpressure.
            for (;;) {
                int out = encoder.dequeueOutputBuffer(encoded, decoderDone ? 10000 : 0);
                if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    require(videoTrack < 0, "Unexpected video format change.");
                    videoTrack = muxer.addTrack(encoder.getOutputFormat());
                    if (soundtrack != null) audioTrack = muxer.addTrack(soundtrack);
                    muxer.start();
                } else if (out >= 0) {
                    active = SystemClock.elapsedRealtime();
                    try {
                        if (encoded.size > 0 && (encoded.flags & CONFIG) == 0) {
                            writeVideo(encoder.getOutputBuffer(out), encoded);
                        }
                    } finally {
                        encoder.releaseOutputBuffer(out, false);
                    }
                    if ((encoded.flags & EOS) != 0) {
                        encoderDone = true;
                        break;
                    }
                } else {
                    break;
                }
            }
            if (encoderDone || decoderDone) continue;
            if (!inputDone) {
                int in = decoder.dequeueInputBuffer(1500);
                if (in >= 0) {
                    active = SystemClock.elapsedRealtime();
                    if (video.getSampleTrackIndex() < 0) {
                        decoder.queueInputBuffer(in, 0, 0, 0, EOS);
                        inputDone = true;
                    } else {
                        require((video.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) == 0,
                                "Protected videos cannot be compressed.");
                        long pts = video.getSampleTime();
                        ByteBuffer packet = decoder.getInputBuffer(in);
                        packet.clear();
                        int size = video.readSampleData(packet, 0);
                        require(size > 0, "Cannot read a video frame.");
                        decoder.queueInputBuffer(in, 0, size, pts, 0);
                        video.advance();
                        if (pts >= 0) framesIn++;
                    }
                }
            }
            int out = decoder.dequeueOutputBuffer(decoded, inputDone ? 10000 : 2500);
            if (out < 0) continue;
            active = SystemClock.elapsedRealtime();
            long pts = decoded.presentationTimeUs;
            boolean frame = decoded.size > 0 && (decoded.flags & CONFIG) == 0;
            boolean render = frame && pts >= startUs && (!excerpt || pts < endUs);
            decoder.releaseOutputBuffer(out, render);
            if (render) {
                check();
                long t = pts - startUs;
                require(t > lastSubmitted, "Repeated or out-of-order video timestamp.");
                bridge.draw(t, cancel);
                timeline.add(t);
                lastSubmitted = t;
                report((int) Math.min(96, 96.0 * t / (endUs - startUs)));
            }
            // A compressed packet might contain B-frames from before the cut. Stop only
            // once the *display-order* decoder has reached the end of the interval.
            if ((decoded.flags & EOS) != 0 || (excerpt && frame && pts >= endUs)) {
                require(lastSubmitted >= 0, "No frames in this selection.");
                decoderDone = true;
                encoder.signalEndOfInputStream();
            }
        }
        require(framesOut > 0 && timeline.isEmpty() && (excerpt || framesIn == framesOut),
                "Frame count changed. Keep the original.");
        copyAudioUntil(Long.MAX_VALUE);
        require(audio == null || audioPackets > 0, "Could not preserve the sound in this selection.");
        // MediaMuxer uses an empty final sample to represent the last frame duration.
        if (endUs - startUs > lastSubmitted) {
            MediaCodec.BufferInfo tail = new MediaCodec.BufferInfo();
            tail.set(0, 0, endUs - startUs, EOS);
            muxer.writeSampleData(videoTrack, ByteBuffer.allocateDirect(1), tail);
        }
    }

    private void writeVideo(ByteBuffer packet, MediaCodec.BufferInfo info) throws IOException {
        require(videoTrack >= 0 && packet != null && !timeline.isEmpty(), "Unexpected encoder output.");
        require(info.presentationTimeUs > lastEncoded, "Unexpected encoder frame reordering.");
        lastEncoded = info.presentationTimeUs;
        // B-frames are disabled. Preserve each source PTS even on encoders that shift
        // the entire presentation clock to start at zero.
        long t = timeline.remove();
        copyAudioUntil(t);
        MediaCodec.BufferInfo sample = new MediaCodec.BufferInfo();
        sample.set(info.offset, info.size, t, info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME);
        muxer.writeSampleData(videoTrack, packet, sample);
        framesOut++;
    }

    private void copyAudioUntil(long clockUs) throws IOException {
        if (audio == null) return;
        while (audio.getSampleTrackIndex() >= 0) {
            check();
            long pts = audio.getSampleTime();
            if ((excerpt && pts >= endUs) || pts - startUs > clockUs) return;
            if (pts >= startUs) {
                require((audio.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) == 0,
                        "Protected audio cannot be copied.");
                long n = audio.getSampleSize();
                require(n > 0 && n <= 1024 * 1024, "Invalid audio packet.");
                if (soundBuffer.capacity() < n) soundBuffer = ByteBuffer.allocateDirect((int) n);
                soundBuffer.clear();
                int size = audio.readSampleData(soundBuffer, 0);
                require(size == n, "Failed to copy an audio packet.");
                soundInfo.set(0, size, pts - startUs, MediaCodec.BUFFER_FLAG_KEY_FRAME);
                muxer.writeSampleData(audioTrack, soundBuffer, soundInfo);
                audioPackets++;
            }
            audio.advance();
        }
    }

    private void verify(File dest) throws IOException {
        MediaExtractor checkFile = new MediaExtractor();
        try {
            checkFile.setDataSource(dest.getAbsolutePath());
            int vc = 0, ac = 0;
            require(checkFile.getTrackCount() == (soundtrack == null ? 1 : 2), "Export track mismatch.");
            for (int i = 0; i < checkFile.getTrackCount(); i++) {
                MediaFormat fmt = checkFile.getTrackFormat(i);
                if (AVC.equals(fmt.getString(MediaFormat.KEY_MIME))) {
                    require(fmt.getInteger(MediaFormat.KEY_WIDTH) == width
                                    && fmt.getInteger(MediaFormat.KEY_HEIGHT) == height
                                    && ((fmt.getInteger(MediaFormat.KEY_ROTATION, 0) % 360) + 360) % 360 == rotation,
                            "Video dimensions or orientation changed.");
                    long duration = fmt.getLong(MediaFormat.KEY_DURATION, -1);
                    require(Math.abs(duration - (endUs - startUs)) <= Math.max(150000L, 2000000L / fps),
                            "Video duration mismatch. Keep the original.");
                } else {
                    require(AAC.equals(fmt.getString(MediaFormat.KEY_MIME)) && soundtrack != null,
                            "Audio track mismatch.");
                }
                checkFile.selectTrack(i);
            }
            while (checkFile.getSampleTrackIndex() >= 0) {
                check();
                if (checkFile.getSampleTrackIndex() == videoTrack) vc++;
                else ac++;
                checkFile.advance();
            }
            require(vc == framesOut && ac == audioPackets, "Exported sample count mismatch.");
        } finally {
            checkFile.release();
        }
        try (MediaMetadataRetriever reader = new MediaMetadataRetriever()) {
            reader.setDataSource(dest.getAbsolutePath());
            Bitmap frame = reader.getScaledFrameAtTime((endUs - startUs) / 2,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 128, 128);
            require(frame != null, "Cannot play the exported video.");
            frame.recycle();
        }
    }

    private void release() {
        // Release each native resource even if an earlier driver reports an error.
        if (decoder != null) quiet(decoder::release);
        if (bridge != null) quiet(bridge::close);
        if (encoderSurface != null) quiet(encoderSurface::release);
        if (encoder != null) quiet(encoder::release);
        if (muxer != null) quiet(muxer::release);
        if (audio != null) quiet(audio::release);
        if (video != null) quiet(video::release);
    }

    private static void quiet(Runnable task) {
        try { task.run(); } catch (RuntimeException ignored) { }
    }

    private static void require(boolean ok, String reason) throws IOException {
        if (!ok) throw new IOException(reason);
    }

    /** One queued decoded frame per GL draw. A separate looper signals texture readiness. */
    private static final class FrameBridge {
        private static final int EXTERNAL = GLES11Ext.GL_TEXTURE_EXTERNAL_OES;
        private static final int EGL_RECORDABLE_ANDROID = 0x3142;
        private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
        private EGLContext context = EGL14.EGL_NO_CONTEXT;
        private EGLSurface window = EGL14.EGL_NO_SURFACE;
        private HandlerThread callbacks;
        private SurfaceTexture texture;
        private Surface surface;
        private int transform;
        private final float[] matrix = new float[16];
        private final Semaphore ready = new Semaphore(0);
        // GLES keeps a pointer into this buffer for the lifetime of the context.
        private final FloatBuffer vertices = ByteBuffer.allocateDirect(8 * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();

        void open(Surface target, int width, int height) throws IOException {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] versions = new int[2];
            require(display != EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(display, versions, 0, versions, 1),
                    "Cannot initialize graphics hardware.");
            int[] attributes = {
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE
            };
            EGLConfig[] config = new EGLConfig[1];
            int[] count = new int[1];
            require(EGL14.eglChooseConfig(display, attributes, 0, config, 0, 1, count, 0)
                    && count[0] > 0, "Hardware does not support an encoder surface.");
            context = EGL14.eglCreateContext(display, config[0], EGL14.EGL_NO_CONTEXT,
                    new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
            require(context != EGL14.EGL_NO_CONTEXT, "Cannot create graphics context.");
            window = EGL14.eglCreateWindowSurface(display, config[0], target, new int[]{EGL14.EGL_NONE}, 0);
            require(window != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display, window, window, context),
                    "Cannot attach the encoder surface.");
            GLES20.glViewport(0, 0, width, height);

            int vertex = shader(GLES20.GL_VERTEX_SHADER,
                    "attribute vec2 pos; uniform mat4 matrix; varying vec2 coord;\n" +
                    "void main(){gl_Position=vec4(pos,0.,1.);" +
                    "coord=(matrix*vec4(pos*.5+.5,0.,1.)).xy;}");
            int fragment = shader(GLES20.GL_FRAGMENT_SHADER,
                    "#extension GL_OES_EGL_image_external : require\n" +
                    "precision mediump float; varying vec2 coord; uniform samplerExternalOES movie;\n" +
                    "void main(){gl_FragColor=texture2D(movie,coord);}");
            int program = GLES20.glCreateProgram();
            GLES20.glAttachShader(program, vertex);
            GLES20.glAttachShader(program, fragment);
            GLES20.glLinkProgram(program);
            GLES20.glDeleteShader(vertex);
            GLES20.glDeleteShader(fragment);
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, count, 0);
            require(count[0] == GLES20.GL_TRUE, "Cannot link the texture renderer.");
            GLES20.glUseProgram(program);
            transform = GLES20.glGetUniformLocation(program, "matrix");
            int position = GLES20.glGetAttribLocation(program, "pos");
            vertices.put(new float[]{-1,-1, 1,-1, -1,1, 1,1}).position(0);
            GLES20.glEnableVertexAttribArray(position);
            GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, vertices);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "movie"), 0);

            int[] name = new int[1];
            GLES20.glGenTextures(1, name, 0);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(EXTERNAL, name[0]);
            GLES20.glTexParameteri(EXTERNAL, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(EXTERNAL, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(EXTERNAL, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(EXTERNAL, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            require(GLES20.glGetError() == GLES20.GL_NO_ERROR, "Cannot set up the video texture.");
            texture = new SurfaceTexture(name[0]);
            texture.setDefaultBufferSize(width, height);
            callbacks = new HandlerThread("MakeRoom-FrameReady");
            callbacks.start();
            texture.setOnFrameAvailableListener(t -> ready.release(), new Handler(callbacks.getLooper()));
            surface = new Surface(texture);
        }

        private static int shader(int kind, String source) throws IOException {
            int shader = GLES20.glCreateShader(kind);
            GLES20.glShaderSource(shader, source);
            GLES20.glCompileShader(shader);
            int[] ok = new int[1];
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0);
            require(ok[0] == GLES20.GL_TRUE, "Cannot compile the video renderer.");
            return shader;
        }

        void draw(long t, AtomicBoolean cancel) throws Exception {
            long start = SystemClock.elapsedRealtime();
            while (!ready.tryAcquire(100, TimeUnit.MILLISECONDS)) {
                if (cancel != null && cancel.get()) throw new CancellationException("Encoding cancelled.");
                require(SystemClock.elapsedRealtime() - start < 10000, "Video frame timed out.");
            }
            texture.updateTexImage();
            texture.getTransformMatrix(matrix);
            GLES20.glUniformMatrix4fv(transform, 1, false, matrix, 0);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            require(GLES20.glGetError() == GLES20.GL_NO_ERROR
                            && EGLExt.eglPresentationTimeANDROID(display, window, t * 1000L)
                            && EGL14.eglSwapBuffers(display, window),
                    "Failed to render a video frame.");
        }

        void close() {
            if (surface != null) quiet(surface::release);
            if (texture != null) quiet(texture::release);
            if (callbacks != null) callbacks.quitSafely();
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window);
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
                EGL14.eglReleaseThread();
                EGL14.eglTerminate(display);
            }
        }
    }
}
