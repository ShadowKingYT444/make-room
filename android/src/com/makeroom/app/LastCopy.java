package com.makeroom.app;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.Image;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.provider.MediaStore;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntConsumer;

/** A read-only review of a selected batch. Nothing here modifies a MediaStore entry. */
public final class LastCopy {
    private static final int HZ = 4, SLOT_US = 1000000 / HZ, LIMIT = HZ * 60;
    private static final int RATE = 4000, BLOCK = RATE / HZ;
    private static final int W = 20, H = 12, COLOR = W * H * 3, FW = 48, FH = 48;
    // Offsets between two clips are tried every 1/48 s. Pictures are kept at up to 33 per second.
    private static final long STEP_US = SLOT_US / 12, DENSE_US = 30000, SLACK_US = 25000;
    private static final short UNKNOWN = Short.MIN_VALUE;

    private LastCopy() {}

    private static void check(AtomicBoolean cancel) {
        if (cancel.get() || Thread.currentThread().isInterrupted()) throw new CancellationException();
    }

    // Retain just the last batch's small fingerprints for toggling a removal.
    // A different version of the same URI must go back through the decoder.
    private static final Map<String, Print> cache = new LinkedHashMap<>(8, .75f, true);
    private static String version(Context ctx, Uri uri, long size) {
        if (size <= 0) return null;
        if ("file".equals(uri.getScheme())) {
            File file = new File(uri.getPath());
            return uri + ":" + size + ":" + file.lastModified();
        }
        if (!"media".equals(uri.getAuthority())) return null;
        try (Cursor cursor = ctx.getContentResolver().query(uri,
                new String[]{MediaStore.MediaColumns.GENERATION_MODIFIED}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0) && cursor.getLong(0) > 0)
                return uri + ":" + size + ":" + cursor.getLong(0);
        } catch (RuntimeException ignored) {
            // Some providers do not expose a change counter. Don't cache those entries.
        }
        return null;
    }

    private static final class Print {
        boolean hasSound;
        long durationUs, pixels;
        byte[][] frames;   // one picture per quarter-second slot
        long[] when;       // the exact time of each of those pictures
        // Every picture, so a trim that starts between two slots still lines up.
        final List<byte[]> dense = new ArrayList<>();
        long[] denseTimes = new long[0];
        short[][] audio;
    }

    private static final class Clip {
        final String id;
        final Uri uri;
        final long size;
        Print data;
        byte[] hash;
        long[] boundaries;
        Match[] kept, shared;
        String[] owns;

        Clip(Context ctx, String id, Uri uri) throws IOException {
            this.id = id;
            this.uri = uri;
            try (AssetFileDescriptor fd = ctx.getContentResolver().openAssetFileDescriptor(uri, "r")) {
                if (fd == null) throw new IOException("Cannot open a selected video.");
                size = Math.max(0, fd.getLength());
            }
        }

        byte[] digest(Context ctx, AtomicBoolean cancel) throws Exception {
            if (hash != null) return hash;
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            long total = 0;
            try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
                if (in == null) throw new IOException("Cannot open a selected video.");
                byte[] buf = new byte[131072];
                int n;
                while ((n = in.read(buf)) != -1) {
                    check(cancel);
                    md.update(buf, 0, n);
                    total += n;
                }
            }
            if (total != size) throw new IOException("A selected file changed. Refresh and retry.");
            return hash = md.digest();
        }

        void initIntervals() {
            int n = data.frames.length;
            // Any portion beyond the sample budget is a single unmatched interval.
            if (data.durationUs > (long)n * SLOT_US) n++;
            boundaries = new long[n + 1];
            for (int i = 0; i < n; ++i) boundaries[i] = (long)i * SLOT_US;
            boundaries[n] = data.durationUs;
            kept = new Match[n];
            shared = new Match[n];
            owns = new String[n];
        }
    }

    public static JSONObject review(Context ctx, Map<String, Uri> sources, Set<String> remove,
                                    AtomicBoolean cancel, IntConsumer progress) throws Exception {
        if (!sources.keySet().containsAll(remove)) throw new IOException("Refresh the selected videos.");
        if (sources.size() > 8) throw new IOException("Choose up to eight videos for Last Copy.");
        JSONObject files = new JSONObject();
        JSONArray risk = new JSONArray();
        JSONObject report = new JSONObject().put("files", files).put("risk", risk)
                .put("duration", 0).put("removedBytes", 0);
        if (remove.isEmpty()) {
            progress.accept(100);
            return report;
        }
        List<Clip> all = new ArrayList<>(), selected = new ArrayList<>();
        long removedBytes = 0;
        int index = 0;
        for (Map.Entry<String, Uri> e : sources.entrySet()) {
            check(cancel);
            Clip c = new Clip(ctx, e.getKey(), e.getValue());
            final int i = index++;
            c.data = fingerprint(ctx, c, cancel, pct -> progress.accept(
                    (int)(90 * (i + pct / 100.0) / sources.size())));
            c.initIntervals();
            all.add(c);
            if (remove.contains(c.id)) {
                selected.add(c);
                removedBytes += c.size;
            }
        }

        // Prefer the most detailed version as the owner of a shared loss.
        selected.sort((a, b) -> {
            int cmp = Long.compare(b.data.pixels, a.data.pixels);
            if (cmp == 0) cmp = Double.compare((double)b.size / b.data.durationUs,
                                               (double)a.size / a.data.durationUs);
            if (cmp == 0) cmp = Long.compare(b.data.durationUs, a.data.durationUs);
            return cmp != 0 ? cmp : a.id.compareTo(b.id);
        });
        long atRiskUs = 0;
        for (int i = 0; i < selected.size(); ++i) {
            Clip a = selected.get(i);
            for (Clip b : all) {
                check(cancel);
                boolean excluded = remove.contains(b.id);
                // Only an earlier directly matched loss may own a shared interval.
                if (excluded && !files.has(b.id)) continue;
                if (a.size != 0 && a.size == b.size && a.data.durationUs == b.data.durationUs
                        && Arrays.equals(a.digest(ctx, cancel), b.digest(ctx, cancel))) {
                    for (int j = 0; j < a.kept.length; j++)
                        note(a, b, j, 0, excluded, true, Integer.MAX_VALUE);
                } else {
                    align(a, b, excluded, cancel);
                }
            }
            JSONArray parts = new JSONArray();
            files.put(a.id, parts);
            for (int start = 0, end; start < a.kept.length; start = end) {
                Match match = best(a, start);
                end = start + 1;
                while (end < a.kept.length && contiguous(match, best(a, end))) end++;
                String kind = match == null ? "unique" : match.via != null ? "shared"
                        : match.audio ? "covered" : "audio";
                long lo = a.boundaries[start], hi = a.boundaries[end];
                JSONObject p = new JSONObject().put("start", lo / 1e6).put("end", hi / 1e6)
                        .put("kind", kind)
                        .put("source", match == null ? JSONObject.NULL : match.other.id)
                        .put("other_start", match == null ? JSONObject.NULL
                                : Math.max(0, lo + match.delta) / 1e6);
                if (match != null && match.via != null) p.put("via", match.via);
                if (match == null || !match.audio) {
                    String key = a.id + "-" + lo + "-" + hi;
                    p.put("id", a.id).put("key", key);
                    risk.put(p);
                    Arrays.fill(a.owns, start, end, key);
                    atRiskUs += hi - lo;
                }
                parts.put(p);
            }
            progress.accept(90 + (i + 1) * 10 / selected.size());
        }
        return report.put("duration", atRiskUs / 1e6).put("removedBytes", removedBytes);
    }

    private static Print fingerprint(Context ctx, Clip clip, AtomicBoolean cancel, IntConsumer progress)
            throws Exception {
        String version = version(ctx, clip.uri, clip.size);
        if (version != null) synchronized (cache) {
            Print existing = cache.get(version);
            if (existing != null) {
                progress.accept(100);
                return existing;
            }
        }
        Print out = new Print();
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(ctx, clip.uri);
            out.durationUs = Long.parseLong(retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DURATION)) * 1000L;
            if (out.durationUs <= 0) throw new IOException("Missing duration. Keep this video.");
            out.pixels = Long.parseLong(retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)) * Long.parseLong(
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            out.hasSound = "yes".equalsIgnoreCase(retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO));
            int n = (int)Math.min(LIMIT, (out.durationUs + SLOT_US - 1) / SLOT_US);
            out.frames = new byte[n][];
            out.when = new long[n];
            // Random access costs a fresh decoder and a keyframe seek for every
            // sample. Decode the stream once and only seek for missing frames.
            for (int attempt = 0; attempt < 2; ++attempt) {
                try {
                    readPictures(ctx, clip.uri, out, cancel, progress, attempt == 1);
                    break;
                } catch (CancellationException e) {
                    throw e;
                } catch (Exception e) {
                    check(cancel);
                    // A vendor decoder can advertise flexible output but return
                    // no accessible images. Retry software if nothing was read.
                    if (out.frames[0] != null) break;
                }
            }
            for (int i = 0; i < n; ++i) {
                if (out.frames[i] != null) continue;
                check(cancel);
                long t = target(out, i);
                Bitmap frame = retriever.getScaledFrameAtTime(t,
                        MediaMetadataRetriever.OPTION_CLOSEST, 128, 128);
                if (frame != null) {
                    try {
                        out.frames[i] = picture(frame);
                        out.when[i] = t;
                    } finally {
                        frame.recycle();
                    }
                }
                progress.accept((i + 1) * 85 / n);
            }
        } finally {
            retriever.release();
        }
        if (out.dense.size() < out.frames.length) {
            // The decoder gave too few pictures. Fall back to one per slot.
            out.dense.clear();
            List<Long> times = new ArrayList<>();
            for (int i = 0; i < out.frames.length; i++) if (out.frames[i] != null) {
                out.dense.add(out.frames[i]);
                times.add(out.when[i]);
            }
            out.denseTimes = new long[times.size()];
            for (int i = 0; i < times.size(); i++) out.denseTimes[i] = times.get(i);
        }
        try {
            readAudio(ctx, clip.uri, out, cancel, false);
        } catch (CancellationException e) {
            throw e;
        } catch (Exception e) {
            // An unreadable stream must never be classified as silent.
            out.hasSound = true;
            out.audio = null;
        }
        check(cancel);
        if (version != null) synchronized (cache) {
            cache.put(version, out);
            while (cache.size() > 8) cache.remove(cache.keySet().iterator().next());
        }
        progress.accept(100);
        return out;
    }

    /**
     * Compare a smaller copy with its original in short windows spread over the whole video, so a long
     * video takes no longer to check than a short one. Both keep the same clock and encoded orientation.
     */
    static JSONObject compareEncoding(Context ctx, Uri original, Uri copy, double seconds, AtomicBoolean cancel)
            throws Exception {
        final int windows = 5, each = 3;
        long[] times = new long[windows * each];
        for (int i = 0; i < times.length; i++)
            times[i] = Math.round(seconds * 1e6 * (i / each + .4) / windows) + i % each * Math.min(250000, Math.round(seconds * 40000));
        // Seeking is mostly waiting, so read both files at once.
        java.util.concurrent.FutureTask<byte[][]> other =
                new java.util.concurrent.FutureTask<>(() -> detail(ctx, copy, times, each, cancel));
        Thread reader = new Thread(other, "check copy");
        reader.start();
        byte[][] a, b;
        try {
            a = detail(ctx, original, times, each, cancel);
            b = other.get();
        } finally {
            reader.join();
        }
        return match(a, b, times, 128);
    }

    /** The copy is wrong, as opposed to a phone that could not read it. No second opinion is allowed. */
    static final class Mismatch extends IOException {
        Mismatch(String message) { super(message); }
    }

    /**
     * How well gray pictures of a copy follow those of its original. The average difference alone hides
     * a black copy of a dark video and a small subject that froze, so "close" also limits the worst
     * 8 x 8 block and how far the light and dark areas may drift, measured on block averages.
     * The limits come from good and deliberately broken copies, bright, dark and grainy.
     */
    static JSONObject match(byte[][] a, byte[][] b, long[] times, int width) throws Exception {
        double worst = -1, block = 0, follow = 1, drift = 0;
        long when = 0;
        int compared = 0;
        for (int i = 0; i < a.length; i++) {
            if (a[i] == null) continue;
            if (b[i] == null || a[i].length != b[i].length) throw new Mismatch("The smaller copy is incomplete. Keeping original.");
            int n = a[i].length, across = (width + 7) / 8, down = (n / width + 7) / 8;
            double[] apart = new double[across * down], first = new double[apart.length], second = new double[apart.length];
            int[] sizes = new int[apart.length];
            double sum = 0, x = 0, y = 0, xx = 0, yy = 0, xy = 0;
            for (int p = 0; p < n; p++) {
                int u = a[i][p] & 255, v = b[i][p] & 255, tile = p / width / 8 * across + p % width / 8;
                apart[tile] += Math.abs(u - v);
                first[tile] += u;
                second[tile] += v;
                sizes[tile]++;
                sum += Math.abs(u - v);
            }
            // Compare block averages, so grain that the encoder smooths away does not count against a copy.
            int m = apart.length;
            for (int t = 0; t < m; t++) {
                block = Math.max(block, apart[t] / sizes[t]);
                double u = first[t] / sizes[t], v = second[t] / sizes[t];
                x += u; y += v; xx += u * u; yy += v * v; xy += u * v;
            }
            double spread = xx / m - x / m * (x / m), other = yy / m - y / m * (y / m), shared = xy / m - x / m * (y / m);
            drift = Math.max(drift, (spread + other - 2 * shared) / (8 + .01 * spread));
            // Under one gray level of contrast there is nothing to follow.
            if (spread > 1) follow = Math.min(follow, other <= 1e-9 ? 0 : shared / Math.sqrt(spread * other));
            if (sum / n > worst) { worst = sum / n; when = times[i]; }
            compared++;
        }
        if (compared * 3 < a.length * 2) throw new IOException("Too few aligned samples.");
        double quality = Math.min(.999999, 1 - worst / 255);
        return new JSONObject().put("quality", quality).put("worst", when / 1000000.)
                .put("block", block / 255).put("follow", follow).put("drift", drift)
                .put("close", quality >= .9 && block / 255 <= .15 && follow >= .8 && drift <= 1);
    }

    /** The first picture at or after each time. Seeks once per window and decodes only up to its end. */
    private static byte[][] detail(Context ctx, Uri uri, long[] times, int each, AtomicBoolean cancel) throws Exception {
        byte[][] out = new byte[times.length][];
        MediaExtractor input = new MediaExtractor();
        MediaCodec decoder = null;
        try {
            input.setDataSource(ctx, uri, null);
            int track = 0;
            while (track < input.getTrackCount()
                    && !input.getTrackFormat(track).getString(MediaFormat.KEY_MIME).startsWith("video/")) track++;
            if (track == input.getTrackCount()) throw new IOException("Missing video track.");
            input.selectTrack(track);
            MediaFormat format = input.getTrackFormat(track);
            format.setInteger(MediaFormat.KEY_ROTATION, 0);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            decoder = videoDecoder(format.getString(MediaFormat.KEY_MIME), false);
            decoder.configure(format, null, null, 0);
            decoder.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            for (int first = 0; first < times.length; first += each) {
                if (first > 0) decoder.flush();
                input.seekTo(times[first], MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                int next = first;
                boolean eos = false;
                long deadline = SystemClock.elapsedRealtime() + 5000;
                while (next < first + each) {
                    check(cancel);
                    if (SystemClock.elapsedRealtime() > deadline) throw new IOException("Video timeout");
                    int in = eos ? -1 : decoder.dequeueInputBuffer(0);
                    if (in >= 0) {
                        long pts = input.getSampleTime();
                        int size = input.readSampleData(decoder.getInputBuffer(in), 0);
                        eos = size < 0;
                        decoder.queueInputBuffer(in, 0, Math.max(0, size), eos ? 0 : pts,
                                eos ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                        if (!eos) input.advance();
                    }
                    int index = decoder.dequeueOutputBuffer(info, in >= 0 ? 0 : 3000);
                    if (index < 0) continue;
                    try {
                        if (info.size > 0 && info.presentationTimeUs + 1000 >= times[next]) {
                            byte[] grid;
                            try (Image image = decoder.getOutputImage(index)) {
                                if (image == null || image.getFormat() != ImageFormat.YUV_420_888)
                                    throw new IOException("No accessible YUV output.");
                                grid = detailSample(image);
                            }
                            while (next < first + each && info.presentationTimeUs + 1000 >= times[next]) out[next++] = grid;
                        }
                    } finally {
                        decoder.releaseOutputBuffer(index, false);
                    }
                    deadline = SystemClock.elapsedRealtime() + 5000;
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
            }
            return out;
        } finally {
            if (decoder != null) decoder.release();
            input.release();
        }
    }
    static byte[] detailSample(Image image){
        byte[] grid=new byte[128*72];
        Rect r=image.getCropRect();
        Plane luma=new Plane(image.getPlanes()[0]);
        for(int y=0;y<72;y++)for(int x=0;x<128;x++)
            grid[y*128+x]=(byte)luma.get(r.left+(2*x+1)*r.width()/256,r.top+(2*y+1)*r.height()/144);
        return grid;
    }
    private static long target(Print data, int index) {
        long start = (long)index * SLOT_US;
        return start + Math.min(SLOT_US, data.durationUs - start) / 2;
    }

    private static MediaCodec videoDecoder(String mime, boolean software) throws IOException {
        if (!software) return MediaCodec.createDecoderByType(mime);
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!info.isEncoder() && info.isSoftwareOnly() && !info.isAlias()) {
                for (String type : info.getSupportedTypes()) {
                    if (mime.equalsIgnoreCase(type)) return MediaCodec.createByCodecName(info.getName());
                }
            }
        }
        throw new IOException("No software decoder.");
    }

    private static void readPictures(Context ctx, Uri uri, Print data, AtomicBoolean cancel,
                                     IntConsumer progress, boolean software) throws Exception {
        MediaExtractor input = new MediaExtractor();
        MediaCodec decoder = null;
        try {
            input.setDataSource(ctx, uri, null);
            int track = 0;
            while (track < input.getTrackCount() &&
                    !input.getTrackFormat(track).getString(MediaFormat.KEY_MIME).startsWith("video/"))
                ++track;
            if (track == input.getTrackCount()) throw new IOException("Missing video track.");
            input.selectTrack(track);
            MediaFormat format = input.getTrackFormat(track);
            int rotation = Math.floorMod(format.getInteger(MediaFormat.KEY_ROTATION, 0), 360);
            if (rotation % 90 != 0) throw new IOException("Nonstandard rotation");
            // Byte-buffer mode does not apply display rotation. Map coordinates in YUV instead.
            format.setInteger(MediaFormat.KEY_ROTATION, 0);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            decoder = videoDecoder(format.getString(MediaFormat.KEY_MIME), software);
            decoder.configure(format, null, null, 0);
            decoder.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long deadline = SystemClock.elapsedRealtime() + 5000;
            int next = 0, previous = -1;
            int total = data.frames.length;
            boolean eos = false;
            data.dense.clear();
            long[] times = new long[LIMIT * 9];
            long latest = -DENSE_US;
            while (true) {
                check(cancel);
                if (SystemClock.elapsedRealtime() > deadline) throw new IOException("Video timeout");
                int in = eos ? -1 : decoder.dequeueInputBuffer(0);
                if (in >= 0) {
                    long pts = input.getSampleTime();
                    int size = input.readSampleData(decoder.getInputBuffer(in), 0);
                    if (size < 0 || pts > (long)LIMIT * SLOT_US + 500000) {
                        decoder.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        eos = true;
                    } else {
                        decoder.queueInputBuffer(in, 0, size, pts, 0);
                        input.advance();
                    }
                }
                int index = decoder.dequeueOutputBuffer(info, in >= 0 ? 0 : 3000);
                if (index < 0) continue;
                try {
                    long t = info.presentationTimeUs;
                    if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        // Drop missing slots on discontinuities. The retriever fills them later.
                        while (next < total && t > target(data, next) + 100000) ++next;
                        boolean slot = next < total && t + 1000 >= target(data, next);
                        byte[] picture = null;
                        if (t >= 0 && (slot || t - latest >= DENSE_US)
                                && data.dense.size() < times.length) {
                            try (Image image = decoder.getOutputImage(index)) {
                                if (image == null || image.getFormat() != ImageFormat.YUV_420_888)
                                    throw new IOException("No accessible YUV output.");
                                picture = yuvPicture(image, rotation, decoder.getOutputFormat(index));
                            }
                            times[data.dense.size()] = t;
                            data.dense.add(picture);
                            latest = t;
                        }
                        if (slot && picture != null) {
                            data.frames[next] = picture;
                            data.when[next] = t;
                            int pct = (++next * 85) / total;
                            if (pct != previous) progress.accept(pct);
                            previous = pct;
                        }
                    }
                } finally {
                    decoder.releaseOutputBuffer(index, false);
                }
                deadline = SystemClock.elapsedRealtime() + 5000;
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
            data.denseTimes = Arrays.copyOf(times, data.dense.size());
            if (data.frames[0] == null) throw new IOException("Video decoder did not return pictures.");
        } finally {
            if (decoder != null) decoder.release();
            input.release();
        }
    }

    private static final class Plane {
        final ByteBuffer bytes;
        final int start, row, pixel;
        Plane(Image.Plane plane) {
            bytes = plane.getBuffer();
            start = bytes.position();
            row = plane.getRowStride();
            pixel = plane.getPixelStride();
        }
        int get(int x, int y) {
            return bytes.get(start + y * row + x * pixel) & 255;
        }
    }

    private static byte component(int scaled) {
        return (byte)Math.max(0, Math.min(255, (scaled + 128) >> 8));
    }

    /** Average an 8 × 8 grid per cell directly from the cropped image. No full
     * resolution RGB allocation or GPU readback. Strides may be interleaved. */
    private static byte[] yuvPicture(Image image, int rotation, MediaFormat fmt) {
        Rect crop = image.getCropRect();
        int width = crop.width(), height = crop.height();
        Image.Plane[] planes = image.getPlanes();
        Plane py = new Plane(planes[0]), pu = new Plane(planes[1]), pv = new Plane(planes[2]);
        boolean full = fmt.getInteger(MediaFormat.KEY_COLOR_RANGE, 0) == MediaFormat.COLOR_RANGE_FULL;
        boolean hd = fmt.getInteger(MediaFormat.KEY_COLOR_STANDARD, 0) == MediaFormat.COLOR_STANDARD_BT709;
        byte[] result = new byte[COLOR + FW * FH];
        fine(result, image, rotation);
        int k = 0;
        boolean swap = rotation == 90 || rotation == 270;
        for (int y = 0; y < H; ++y) for (int x = 0; x < W; ++x) {
            int ys = 0, us = 0, vs = 0;
            for (int j = 0; j < 8; ++j) {
                int v = ((y*8 + j)*2 + 1) * (swap ? width : height) / (H*16);
                for (int i = 0; i < 8; ++i) {
                    int u = ((x*8 + i)*2 + 1) * (swap ? height : width) / (W*16);
                    int sx = swap ? v : u;
                    int sy = swap ? u : v;
                    if (rotation == 180 || rotation == 270) sx = width - 1 - sx;
                    if (rotation == 90 || rotation == 180) sy = height - 1 - sy;
                    sx += crop.left;
                    sy += crop.top;
                    ys += py.get(sx, sy);
                    us += pu.get(sx / 2, sy / 2);
                    vs += pv.get(sx / 2, sy / 2);
                }
            }
            int luma = full ? (ys * 4) : (ys - 16*64) * 298 / 64;
            int u = us - 128*64, v = vs - 128*64;
            if (full) {
                u = u * 224 / 255;
                v = v * 224 / 255;
            }
            result[k++] = component(luma + (hd ? 459 : 409) * v / 64);
            result[k++] = component(luma - ((hd ? 55 : 100) * u + (hd ? 136 : 208) * v) / 64);
            result[k++] = component(luma + (hd ? 541 : 516) * u / 64);
        }
        return result;
    }

    private static byte[] picture(Bitmap frame) {
        int w = frame.getWidth(), h = frame.getHeight();
        if (w < W || h < H) return null;
        int[] pixels = new int[w * h];
        frame.getPixels(pixels, 0, w, 0, 0, w, h);
        byte[] result = new byte[COLOR + FW * FH];
        for (int y = 0; y < FH; y++) for (int x = 0; x < FW; x++) {
            int sum = 0, count = 0;
            for (int v = y * h / FH; v < Math.max(y * h / FH + 1, (y + 1) * h / FH); ++v)
                for (int u = x * w / FW; u < Math.max(x * w / FW + 1, (x + 1) * w / FW); ++u) {
                    int p = pixels[v * w + u];
                    sum += (((p >> 16) & 255) * 66 + ((p >> 8) & 255) * 129 + (p & 255) * 25) / 256 + 16;
                    count++;
                }
            result[COLOR + y*FW + x] = (byte)(sum / count);
        }
        int k = 0;
        for (int y = 0; y < H; y++) for (int x = 0; x < W; x++) {
            int r = 0, g = 0, b = 0, count = 0;
            for (int v = y * h / H; v < (y + 1) * h / H; ++v) {
                for (int u = x * w / W; u < (x + 1) * w / W; ++u) {
                    int pixel = pixels[v * w + u];
                    r += (pixel >> 16) & 255;
                    g += (pixel >> 8) & 255;
                    b += pixel & 255;
                    count++;
                }
            }
            result[k++] = (byte)(r / count);
            result[k++] = (byte)(g / count);
            result[k++] = (byte)(b / count);
        }
        return result;
    }

    /** The first minute of sound at 4 kHz, or null when the video has none. */
    static short[][] sound(Context ctx, Uri uri, double seconds, AtomicBoolean cancel) throws Exception {
        Print print = new Print();
        print.frames = new byte[(int)Math.min(LIMIT, Math.ceil(seconds * HZ))][];
        readAudio(ctx, uri, print, cancel, true);
        return print.audio;
    }

    private static void readAudio(Context ctx, Uri uri, Print print, AtomicBoolean cancel, boolean fast)
            throws Exception {
        MediaExtractor input = new MediaExtractor();
        MediaCodec decoder = null;
        try {
            input.setDataSource(ctx, uri, null);
            int track = -1;
            for (int i = 0; i < input.getTrackCount(); i++) {
                MediaFormat f = input.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime == null || !mime.startsWith("audio/")) continue;
                print.hasSound = true;
                if (track >= 0) return; // More than one track needs manual review.
                track = i;
            }
            if (track == -1) return;
            input.selectTrack(track);
            MediaFormat source = input.getTrackFormat(track);
            decoder = MediaCodec.createDecoderByType(source.getString(MediaFormat.KEY_MIME));
            // Android 15 and later can take many packets per call, which is several times faster.
            // Its first second can sit a frame early, so the exact comparison goes packet by packet.
            boolean batch = false;
            if (fast && android.os.Build.VERSION.SDK_INT >= 35) try {
                batch = decoder.getCodecInfo().getCapabilitiesForType(source.getString(MediaFormat.KEY_MIME))
                        .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_MultipleFrames);
            } catch (RuntimeException e) { /* One packet at a time still works. */ }
            if (batch) {
                source.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65536);
                source.setInteger(MediaFormat.KEY_BUFFER_BATCH_MAX_OUTPUT_SIZE, 262144);
                source.setInteger(MediaFormat.KEY_BUFFER_BATCH_THRESHOLD_OUTPUT_SIZE, 196608);
            }
            if (batch) {
                print.audio = batches(input, decoder, source, print.frames.length * BLOCK, cancel);
                return;
            }
            decoder.configure(source, null, null, 0);
            decoder.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            Pcm pcm = new Pcm(print.frames.length * BLOCK);
            MediaFormat shape = null; // Asking the codec for this on every packet is slow.
            long deadline = SystemClock.elapsedRealtime() + 5000;
            boolean eos = false;
            while (true) {
                check(cancel);
                if (SystemClock.elapsedRealtime() > deadline) throw new IOException("Audio timeout");
                // Keep every input buffer full. One packet at a time spends most of the time waiting.
                for (int in; !eos && (in = decoder.dequeueInputBuffer(0)) >= 0; ) {
                    long pts = input.getSampleTime();
                    ByteBuffer buffer = decoder.getInputBuffer(in);
                    int count = input.readSampleData(buffer, 0);
                    if (count < 0 || pts > (long)LIMIT * SLOT_US + 100000) {
                        decoder.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        eos = true;
                    } else {
                        decoder.queueInputBuffer(in, 0, count, pts, 0);
                        input.advance();
                    }
                }
                int output = decoder.dequeueOutputBuffer(info, 2000);
                if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) shape = null;
                if (output >= 0) {
                    try {
                        if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            ByteBuffer buffer = decoder.getOutputBuffer(output);
                            buffer.order(ByteOrder.LITTLE_ENDIAN);
                            buffer.position(info.offset).limit(info.offset + info.size);
                            if (shape == null) shape = decoder.getOutputFormat(output);
                            pcm.append(buffer, info.presentationTimeUs, shape);
                        }
                    } finally {
                        decoder.releaseOutputBuffer(output, false);
                    }
                    deadline = SystemClock.elapsedRealtime() + 5000;
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
            }
            print.audio = pcm.samples;
        } finally {
            if (decoder != null) decoder.release();
            input.release();
        }
    }

    /** The same decode with about 40 packets per call. Android offers this only through callbacks. */
    private static short[][] batches(MediaExtractor input, MediaCodec decoder, MediaFormat source, int size,
                                     AtomicBoolean cancel) throws Exception {
        final long stop = (long)LIMIT * SLOT_US + 100000;
        final Pcm pcm = new Pcm(size);
        final Exception[] failed = new Exception[1];
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicInteger steps = new java.util.concurrent.atomic.AtomicInteger();
        android.os.HandlerThread thread = new android.os.HandlerThread("sound");
        thread.start();
        try {
            decoder.setCallback(new MediaCodec.Callback() {
                boolean ended;
                MediaFormat shape;
                @Override public void onInputBufferAvailable(MediaCodec codec, int index) {
                    if (ended || done.getCount() == 0) return;
                    try {
                        ByteBuffer buffer = codec.getInputBuffer(index);
                        java.util.ArrayDeque<MediaCodec.BufferInfo> packets = new java.util.ArrayDeque<>();
                        int used = 0;
                        for (long pts; packets.size() < 40 && input.getSampleTrackIndex() >= 0 && (pts = input.getSampleTime()) <= stop; ) { // The first packet can be before zero.
                            long next = input.getSampleSize();
                            if (next <= 0 || used + next > buffer.capacity()) break;
                            int got = input.readSampleData(buffer, used);
                            if (got <= 0) break;
                            MediaCodec.BufferInfo packet = new MediaCodec.BufferInfo();
                            packet.set(used, got, pts, 0);
                            packets.add(packet);
                            used += got;
                            input.advance();
                        }
                        if (packets.isEmpty()) {
                            ended = true;
                            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        } else codec.queueInputBuffers(index, packets);
                        steps.incrementAndGet();
                    } catch (Exception e) { fail(e); }
                }
                @Override public void onOutputBufferAvailable(MediaCodec codec, int index, MediaCodec.BufferInfo info) {
                    java.util.ArrayDeque<MediaCodec.BufferInfo> one = new java.util.ArrayDeque<>();
                    one.add(info);
                    onOutputBuffersAvailable(codec, index, one);
                }
                @Override public void onOutputBuffersAvailable(MediaCodec codec, int index,
                        java.util.ArrayDeque<MediaCodec.BufferInfo> infos) {
                    if (done.getCount() == 0) return;
                    try {
                        ByteBuffer all = codec.getOutputBuffer(index);
                        if (shape == null) shape = codec.getOutputFormat(index);
                        boolean last = false;
                        for (MediaCodec.BufferInfo info : infos) {
                            if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                ByteBuffer part = all.duplicate().order(ByteOrder.LITTLE_ENDIAN);
                                part.limit(info.offset + info.size).position(info.offset);
                                pcm.append(part, info.presentationTimeUs, shape);
                            }
                            last |= (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        }
                        codec.releaseOutputBuffer(index, false);
                        steps.incrementAndGet();
                        if (last) done.countDown();
                    } catch (Exception e) { fail(e); }
                }
                @Override public void onOutputFormatChanged(MediaCodec codec, MediaFormat format) { shape = null; }
                @Override public void onError(MediaCodec codec, MediaCodec.CodecException e) { fail(e); }
                void fail(Exception e) { failed[0] = e; done.countDown(); }
            }, new android.os.Handler(thread.getLooper()));
            decoder.configure(source, null, null, 0);
            decoder.start();
            for (int before = -1; !done.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS); ) {
                check(cancel);
                if (steps.get() == before) throw new IOException("Audio timeout");
                before = steps.get();
            }
            check(cancel);
            if (failed[0] != null) {
                android.util.Log.w("MakeRoom", "Batched sound failed", failed[0]);
                throw failed[0];
            }
            return pcm.samples;
        } finally {
            done.countDown();
            try { decoder.stop(); } catch (RuntimeException e) { /* Already stopped by an error. */ }
            thread.quitSafely();
            thread.join(2000);
        }
    }

    /** Average complete PCM frames into 4 kHz bins, preserving channel separation. */
    private static final class Pcm {
        final int size;
        short[][] samples;
        int rate, channels, encoding;
        long frame;
        int bin = -1, count;
        final int[] sum = new int[2];

        Pcm(int size) { this.size = size; }

        void append(ByteBuffer buf, long ptsUs, MediaFormat fmt) throws IOException {
            int hz = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            int ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            int enc = fmt.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
            if (samples == null) {
                if (ch < 1 || ch > 2 || hz < RATE ||
                        (enc != AudioFormat.ENCODING_PCM_16BIT && enc != AudioFormat.ENCODING_PCM_FLOAT))
                    throw new IOException("Unsupported PCM");
                rate = hz;
                channels = ch;
                encoding = enc;
                samples = new short[ch][size];
                for (short[] row : samples) Arrays.fill(row, UNKNOWN);
            } else if (rate != hz || ch != channels || enc != encoding) {
                throw new IOException("Discontinuous PCM");
            }
            long first = Math.round(ptsUs * rate / 1e6);
            if (Math.abs(first - frame) > rate / 500) frame = first;
            int bytes = (encoding == AudioFormat.ENCODING_PCM_16BIT ? 2 : 4) * channels;
            ByteBuffer copy = ByteBuffer.wrap(new byte[buf.remaining()]).order(ByteOrder.LITTLE_ENDIAN);
            copy.put(buf).flip();
            buf = copy;
            if (encoding == AudioFormat.ENCODING_PCM_16BIT) {
                short[] pcm = new short[buf.remaining() / 2];
                buf.asShortBuffer().get(pcm);
                int index = (int)(frame * RATE / rate), part = (int)(frame * RATE % rate);
                for (int i = 0; i + channels <= pcm.length && index < size; i += channels) {
                    if (index != bin) {
                        save();
                        bin = index;
                        count = sum[0] = sum[1] = 0;
                    }
                    sum[0] += pcm[i];
                    if (channels == 2) sum[1] += pcm[i+1];
                    count++;
                    frame++;
                    if ((part += RATE) >= rate) { part -= rate; index++; }
                }
                save();
                return;
            }
            while (buf.remaining() >= bytes) {
                int index = (int)((frame++ * RATE) / rate);
                if (index >= size) break;
                if (index != bin) {
                    save();
                    bin = index;
                    count = sum[0] = sum[1] = 0;
                }
                for (int c = 0; c < channels; c++)
                    sum[c] += bytes / channels == 2 ? buf.getShort() : Math.round(buf.getFloat() * 32767);
                count++;
            }
            save();
        }

        void save() {
            if (count == 0 || bin < 0 || bin >= size) return;
            for (int c = 0; c < channels; c++)
                samples[c][bin] = (short)Math.max(-32767, Math.min(32767, sum[c] / count));
        }
    }

    private static final class Run {
        final int from, count, error;
        final long delta; // other clip's time minus this clip's time
        Run(int from, long delta, int count, int error) {
            this.from = from;
            this.delta = delta;
            this.count = count;
            this.error = error / count;
        }
    }

    private static int error(byte[] x, byte[] y, int allowed) {
        if (x == null || y == null) return -1;
        int s = 0;
        for (int i = 0; i < COLOR; ++i) {
            int d = (x[i] & 255) - (y[i] & 255);
            s += d * d;
            if (Math.abs(d) > 32 || s > COLOR * 21) return -1;
        }
        // Two chats or documents share a layout. The finer grey grid tells their text apart.
        return changed(x, y, allowed) > allowed ? -1 : s;
    }

    /** Fine cells that clearly differ, counting no further than one past the limit. */
    private static int changed(byte[] x, byte[] y, int limit) {
        int count = 0;
        if (limit < FW * FH) for (int i = COLOR; i < x.length && count <= limit; ++i)
            if (Math.abs((x[i] & 255) - (y[i] & 255)) > 18) count++;
        return count;
    }

    /** How different a frame may be: almost nothing on a still screen, more while the picture moves. */
    private static int[] tolerance(List<byte[]> frames) {
        int[] moving = new int[frames.size()];
        for (int i = 1; i < moving.length; ++i) {
            int n = changed(frames.get(i-1), frames.get(i), FW * FH - 1);
            moving[i-1] = Math.max(moving[i-1], n);
            moving[i] = n;
        }
        for (int i = 0; i < moving.length; ++i) moving[i] += 4;
        return moving;
    }

    /** Mean brightness on a finer grid, in display orientation, appended after the colour cells. */
    private static void fine(byte[] out, Image image, int rotation) {
        Rect crop = image.getCropRect();
        int width = crop.width(), height = crop.height();
        boolean swap = rotation == 90 || rotation == 270;
        Plane luma = new Plane(image.getPlanes()[0]);
        for (int y = 0; y < FH; ++y) for (int x = 0; x < FW; ++x) {
            int sum = 0;
            for (int j = 0; j < 4; ++j) for (int i = 0; i < 4; ++i) {
                int u = ((x*4 + i)*2 + 1) * (swap ? height : width) / (FW*8);
                int v = ((y*4 + j)*2 + 1) * (swap ? width : height) / (FH*8);
                int sx = swap ? v : u, sy = swap ? u : v;
                if (rotation == 180 || rotation == 270) sx = width - 1 - sx;
                if (rotation == 90 || rotation == 180) sy = height - 1 - sy;
                sum += luma.get(crop.left + sx, crop.top + sy);
            }
            out[COLOR + y*FW + x] = (byte)(sum / 16);
        }
    }

    /** The picture of p nearest to time t. The cursor only moves forward within one pass. */
    private static int nearest(long[] times, long t, int cursor) {
        while (cursor + 1 < times.length && Math.abs(times[cursor+1] - t) <= Math.abs(times[cursor] - t)) cursor++;
        return cursor;
    }

    /** Try every offset between the two clips, not just whole slots, so ordinary trims line up. */
    private static void align(Clip a, Clip b, boolean excluded, AtomicBoolean cancel) {
        byte[][] x = a.data.frames;
        List<byte[]> y = b.data.dense;
        long[] times = b.data.denseTimes;
        if (times.length == 0 || x.length < HZ) return;
        int[] allowed = tolerance(y);
        long seen = Math.min(b.data.durationUs, (long)LIMIT * SLOT_US);
        List<Run> runs = new ArrayList<>();
        long first = -((long)(x.length - HZ) * SLOT_US) / STEP_US, last = (seen - 1000000L) / STEP_US;
        for (long d = first; d <= last; ++d) {
            check(cancel);
            long delta = d * STEP_US;
            int len = 0, loss = 0, cursor = 0;
            for (int i = 0; i <= x.length; ++i) {
                int diff = -1;
                if (i < x.length && x[i] != null && a.boundaries[i] + delta >= -SLACK_US
                        && a.boundaries[i+1] + delta <= seen + SLACK_US) {
                    long t = a.data.when[i] + delta;
                    cursor = nearest(times, t, cursor);
                    if (Math.abs(times[cursor] - t) <= 60000) diff = error(x[i], y.get(cursor), allowed[cursor]);
                }
                if (diff >= 0) {
                    len++;
                    loss += diff;
                    continue;
                }
                if (len >= HZ) runs.add(new Run(i-len, delta, len, loss));
                len = loss = 0;
            }
        }
        runs.sort((l,r) -> l.count == r.count ? Integer.compare(l.error, r.error)
                                               : Integer.compare(r.count, l.count));
        // A short excerpt cannot preserve every repetition in a longer movie.
        boolean[] usedX = new boolean[x.length], usedY = new boolean[b.data.frames.length + 2];
        for (Run run : runs) {
            check(cancel);
            int len = 0;
            for (int k = 0; k <= run.count; ++k) {
                int i = run.from + k;
                if (k < run.count && !usedX[i] && !usedY[slot(a, i, run.delta)]) {
                    len++;
                    continue;
                }
                int start = i - len;
                if (len >= HZ && a.boundaries[start+len] - a.boundaries[start] >= 1000000L) {
                    int base = (int)Math.floorDiv(run.delta * RATE, 1000000L);
                    int lag = lag(a.data, b.data, start, base, len);
                    boolean[] audio = new boolean[len];
                    int anchors = 0;
                    boolean motion = false;
                    for (int p = 0; p < len; ++p) {
                        int sound = soundMatch(a.data, b.data, start+p, lag);
                        // The last sliver is too short to correlate. Follow the slot before it.
                        audio[p] = sound >= 0 || p > 0 && audio[p-1] && start+p == x.length-1
                                && a.data.durationUs - a.boundaries[start+p] < SLOT_US / 2;
                        if (sound > 0) anchors++;
                        if (p > 0 && error(x[start], x[start+p], FW * FH) != -1) continue;
                        if (p > 0) motion = true;
                    }
                    if (motion || anchors >= 2) {
                        for (int p = 0; p < len; ++p) {
                            note(a, b, start+p, run.delta, excluded, audio[p], len);
                            usedX[start+p] = usedY[slot(a, start+p, run.delta)] = true;
                        }
                    }
                }
                len = 0;
            }
        }
    }

    /** The slot of the other clip that holds the middle of slot i. */
    private static int slot(Clip a, int i, long delta) {
        return (int)Math.max(0, (a.boundaries[i] + delta + SLOT_US / 2) / SLOT_US);
    }

    private static double power(short[] signal, int start, int n) {
        if (start < 0 || start+n > signal.length) return -1;
        double energy = 0;
        for (int k = start; k < start+n; ++k) {
            int sample = signal[k];
            if (sample == UNKNOWN) return -1;
            energy += sample * sample;
        }
        return energy;
    }

    /** Correlate x with y, where y starts at j + quarter/4 samples. */
    private static double similarity(short[] x, short[] y, int i, int j, int quarter, int n, double energy) {
        if (i < 0 || j < 0 || j+n+1 > y.length || i+n > x.length || energy <= 0) return -1;
        double cross = 0, other = 0, part = quarter / 4.;
        for (int k = 0; k < n; ++k) {
            int a = x[i+k], b = y[j+k], c = quarter == 0 ? b : y[j+k+1];
            if (a == UNKNOWN || b == UNKNOWN || c == UNKNOWN) return -1;
            double value = b + (c - b) * part;
            cross += a * value;
            other += value * value;
        }
        if (other < energy * .08 || other > energy * 12) return -1;
        return cross / Math.sqrt(energy * other);
    }

    // Estimate one audio delay for an entire visual run using its strongest
    // mutual signal. Independent lag per slot could hide edits. The result is
    // the full offset from a to b in quarter samples.
    private static int lag(Print a, Print b, int i, int base, int n) {
        if (a.audio == null || b.audio == null || a.audio.length != b.audio.length) return base * 4;
        int anchor = -1, channel = 0;
        double bestPower = 0;
        int edge = RATE / 16, window = BLOCK - 2 * edge;
        for (int c = 0; c < a.audio.length; ++c) {
            for (int k = 0; k < n; ++k) {
                int at = (i+k) * BLOCK + edge;
                double strength = Math.min(power(a.audio[c], at, window), power(b.audio[c], at + base, window));
                if (strength > bestPower) {
                    anchor = k;
                    channel = c;
                    bestPower = strength;
                }
            }
        }
        if (anchor < 0) return base * 4;
        short[] x = a.audio[channel], y = b.audio[channel];
        int offset = (i+anchor) * BLOCK + edge;
        double energy = power(x, offset, window);
        int found = 0;
        double best = similarity(x, y, offset, offset + base, 0, window, energy);
        for (int lag = -edge; lag <= edge; lag++) {
            double score = similarity(x, y, offset, offset + base + lag, 0, window, energy);
            if (score > best) {
                best = score;
                found = lag * 4;
            }
        }
        int whole = found;
        for (int fine = whole - 4; fine <= whole + 4; fine++) {
            double score = similarity(x, y, offset, offset + base + Math.floorDiv(fine, 4),
                    Math.floorMod(fine, 4), window, energy);
            if (score > best) {
                best = score;
                found = fine;
            }
        }
        return base * 4 + found;
    }

    // Positive means a correlated audible signal, zero a silent source,
    // negative missing or inconclusive sound. Ignore AAC priming at slot edges.
    private static int soundMatch(Print a, Print b, int i, int lag) {
        if (!a.hasSound) return 0;
        if (a.audio == null) return -1;
        int result = 0;
        int edge = RATE / 40;
        int samples = (int)Math.min(BLOCK, (a.durationUs - (long)i * SLOT_US) * RATE / 1000000);
        int length = samples - 2*edge;
        if (length <= 0) return -1;
        for (int c = 0; c < a.audio.length; ++c) {
            int start = i*BLOCK + edge;
            double energy = power(a.audio[c], start, length);
            if (energy < 0) return -1;
            if (energy <= 9*length) continue;
            if (b.audio == null || b.audio.length != a.audio.length) return -1;
            if (similarity(a.audio[c], b.audio[c], start, start + Math.floorDiv(lag, 4),
                    Math.floorMod(lag, 4), length, energy) < .86) return -1;
            result = 1;
        }
        return result;
    }

    private static final class Match {
        final Clip other;
        final long delta;
        final int score;
        final boolean audio;
        final String via;

        Match(Clip other, long delta, boolean audio, String via, int score) {
            this.other = other;
            this.delta = delta;
            this.audio = audio;
            this.via = via;
            this.score = score;
        }
    }

    /** One owner for the whole stretch of b that slot i of a relies on, or null. */
    private static String owner(Clip a, Clip b, int i, long delta) {
        long lo = Math.max(0, a.boundaries[i] + delta + SLACK_US);
        long hi = Math.max(lo, a.boundaries[i+1] + delta - SLACK_US);
        String key = null;
        for (long j = lo / SLOT_US; j <= hi / SLOT_US; ++j) {
            if (j >= b.owns.length) break;
            String next = b.owns[(int)j];
            if (next == null || key != null && !key.equals(next)) return null;
            key = next;
        }
        return key;
    }

    private static void note(Clip a, Clip b, int i, long delta, boolean excluded, boolean sound, int score) {
        if (excluded) {
            String key = sound ? owner(a, b, i, delta) : null;
            if (key != null && (a.shared[i] == null || a.shared[i].score < score))
                a.shared[i] = new Match(b, delta, true, key, score);
        } else {
            Match prior = a.kept[i];
            if (prior == null || (sound && !prior.audio) || (sound == prior.audio && score > prior.score))
                a.kept[i] = new Match(b, delta, sound, null, score);
        }
    }

    private static Match best(Clip c, int i) {
        return c.kept[i] != null && c.kept[i].audio ? c.kept[i]
                : c.shared[i] != null ? c.shared[i] : c.kept[i];
    }

    private static boolean contiguous(Match a, Match b) {
        if (a == null || b == null) return a == b;
        return a.other == b.other && a.delta == b.delta
                && a.audio == b.audio && java.util.Objects.equals(a.via, b.via);
    }
}
