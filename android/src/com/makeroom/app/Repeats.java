package com.makeroom.app;

import android.net.Uri;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;
import com.makeroom.app.Catalog.Clip;

/**
 * Finds videos anywhere in the library that contain the same moment, without comparing every pair.
 * Each soundtrack becomes about 31 32-bit band-energy hashes a second (Haitsma and Kalker, 2002).
 * Equal hashes at one steady time offset propose a pair, the bit error rate along that offset
 * confirms the sound, and Last Copy then checks the picture before anything is shown.
 */
final class Repeats {
    private static final int N = 1024, HOP = 128, BANDS = 33, FORMAT = 4;
    private static final int[] EDGE = new int[BANDS + 1];
    private static final double[] WINDOW = new double[N];
    static {
        for (int i = 0; i <= BANDS; i++) EDGE[i] = (int)Math.round(60 * Math.pow(490 / 60., i / (double)BANDS));
        for (int i = 0; i < N; i++) WINDOW[i] = .5 - .5 * Math.cos(2 * Math.PI * i / N);
    }

    /** Reads a few new videos' sound while Home is open, so a later search has less left to do. */
    static void warm(MainActivity app, Collection<Clip> library, java.util.concurrent.atomic.AtomicBoolean stop) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
        List<Clip> clips = new ArrayList<>(library);
        clips.sort((x, y) -> Long.compare(y.size, x.size));
        File dir = new File(app.getFilesDir(), "prints");
        dir.mkdirs();
        for (Clip c : clips) {
            if (stop.get()) return;
            if (c.duration >= 2 && c.size > 0 && !new File(dir, name(c)).isFile()) load(app, dir, c, stop);
        }
    }

    static JSONArray find(MainActivity app, Collection<Clip> library) throws Exception {
        List<Clip> clips = new ArrayList<>();
        for (Clip c : library) if (c.duration >= 2 && c.size > 0) clips.add(c);
        app.enough.set(false);
        // Biggest first, so stopping early still covers the videos that matter most.
        clips.sort((x, y) -> Long.compare(y.size, x.size));
        int[][] prints = new int[clips.size()][];
        File dir = new File(app.getFilesDir(), "prints");
        dir.mkdirs();
        AtomicInteger done = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> jobs = new ArrayList<>();
            for (int i = 0; i < prints.length; i++) {
                final int k = i;
                jobs.add(pool.submit(() -> {
                    if (app.cancel.get()) return null;
                    if (k % 4 == 0) app.work(new JSONObject().put("id", clips.get(k).id).put("goal", 0));
                    prints[k] = load(app, dir, clips.get(k), app.cancel);
                    int n = done.incrementAndGet();
                    app.status("Looking for repeats · Video " + n + " of " + prints.length, n * 80 / prints.length);
                    return null;
                }));
            }
            for (Future<?> f : jobs) f.get();
        } finally {
            pool.shutdownNow();
        }
        // "Show what's found so far" ends the search early and uses the videos read by then.
        if (app.enough.get()) app.cancel.set(false);
        if (app.cancel.get()) throw new InterruptedException("Canceled");
        int[] parent = new int[prints.length];
        for (int i = 0; i < parent.length; i++) parent[i] = i;
        for (long pair : pairs(prints)) {
            int a = root(parent, (int)(pair >>> 32)), b = root(parent, (int)pair);
            if (a != b) parent[a] = b;
        }
        Map<Integer, List<Clip>> groups = new LinkedHashMap<>();
        for (int i = 0; i < parent.length; i++) groups.computeIfAbsent(root(parent, i), x -> new ArrayList<>()).add(clips.get(i));
        groups.values().removeIf(g -> g.size() < 2);
        JSONArray out = new JSONArray();
        int at = 0;
        for (List<Clip> group : groups.values()) {
            if (app.cancel.get()) throw new InterruptedException("Canceled");
            app.status("Checking the pictures · Match " + ++at + " of " + groups.size(), 80 + 20 * at / (groups.size() + 1));
            // Keep the sharpest version, then the longest.
            group.sort((x, y) -> {
                int c = Long.compare((long)y.width * y.height, (long)x.width * x.height);
                return c != 0 ? c : Double.compare(y.duration, x.duration);
            });
            // Videos that only share a song with the first one can still repeat each other.
            List<Clip> left = new ArrayList<>(group.subList(0, Math.min(8, group.size())));
            while (left.size() > 1) {
                List<Clip> apart = new ArrayList<>();
                JSONObject found = check(app, dir, left, apart);
                if (found != null) out.put(found);
                left = apart;
            }
        }
        return out;
    }

    /** The same song over different pictures is not a repeat. Drop clips whose picture never matches. */
    private static JSONObject check(MainActivity app, File dir, List<Clip> group, List<Clip> apart) throws Exception {
        Clip keep = group.get(0);
        JSONArray others = new JSONArray();
        double matched = 0, alone = 0;
        long bytes = 0;
        for (Clip c : group.subList(1, group.size())) {
            double[] found = compare(app, dir, keep, c);
            if (found == null || found[0] < 1.5) {
                apart.add(c);
                continue;
            }
            others.put(c.id);
            matched += found[0];
            alone += found[1];
            if (!c.locked) bytes += c.size;
        }
        return others.length() == 0 ? null : new JSONObject().put("keep", keep.id).put("others", others)
                .put("shared", matched).put("alone", alone).put("bytes", bytes);
    }

    /** Seconds of clip c that keep also has, and seconds it alone has. Remembered for the next scan. */
    private static double[] compare(MainActivity app, File dir, Clip keep, Clip c) throws Exception {
        File file = new File(dir, name(keep) + "_" + name(c));
        if (file.isFile()) try (DataInputStream in = new DataInputStream(new FileInputStream(file))) {
            return new double[]{in.readDouble(), in.readDouble()};
        } catch (IOException e) { /* Compare them again. */ }
        Map<String, Uri> pair = new LinkedHashMap<>();
        pair.put(keep.id, keep.uri);
        pair.put(c.id, c.uri);
        JSONObject r;
        long start = android.os.SystemClock.elapsedRealtime();
        try {
            r = LastCopy.review(app, pair, Collections.singleton(c.id), app.cancel, p -> {});
        } catch (CancellationException e) {
            throw e;
        } catch (Exception unreadable) {
            return null;
        }
        JSONArray parts = r.getJSONObject("files").getJSONArray(c.id);
        double[] out = {0, r.getDouble("duration")};
        for (int i = 0; i < parts.length(); i++) {
            JSONObject p = parts.getJSONObject(i);
            if (!p.getString("kind").equals("unique")) out[0] += p.getDouble("end") - p.getDouble("start");
        }
        if (app.dev) android.util.Log.w("MakeRoom", "Pair " + Math.round(keep.duration) + "s " + keep.width + "x" + keep.height + " and "
                + Math.round(c.duration) + "s " + c.width + "x" + c.height + ": shared " + out[0] + " in "
                + (android.os.SystemClock.elapsedRealtime() - start) + " ms");
        try (DataOutputStream to = new DataOutputStream(new FileOutputStream(file))) {
            for (double v : out) to.writeDouble(v);
        } catch (IOException e) { /* The next scan compares them again. */ }
        return out;
    }

    private static String name(Clip c) {
        return c.id + "-" + c.size + "-" + c.modified + "-" + FORMAT;
    }

    private static int root(int[] p, int i) {
        while (p[i] != i) i = p[i] = p[p[i]];
        return i;
    }

    static Set<Long> pairs(int[][] prints) {
        int total = 0;
        for (int[] p : prints) if (p != null) for (int h : p) if (h != 0) total++;
        long[] rows = new long[total];
        int n = 0;
        for (int c = 0; c < prints.length; c++) if (prints[c] != null)
            for (int f = 0; f < prints[c].length; f++)
                if (prints[c][f] != 0) rows[n++] = (long)prints[c][f] << 32 | (long)c << 11 | f;
        Arrays.sort(rows);
        long[] votes = new long[1024];
        int v = 0;
        for (int i = 0, j; i < n; i = j) {
            for (j = i + 1; j < n && rows[j] >>> 32 == rows[i] >>> 32; ) j++;
            if (j - i > 24) continue; // Hum and hiss repeat everywhere and identify nothing.
            for (int x = i; x < j; x++) for (int y = x + 1; y < j; y++) {
                int a = (int)rows[x] >>> 11, b = (int)rows[y] >>> 11;
                if (a == b) continue;
                if (v == votes.length) votes = Arrays.copyOf(votes, v * 2);
                votes[v++] = (long)a << 40 | (long)b << 16 | ((rows[y] & 2047) - (rows[x] & 2047) + 4096);
            }
        }
        votes = Arrays.copyOf(votes, v);
        Arrays.sort(votes);
        Set<Long> out = new LinkedHashSet<>();
        for (int i = 0, j; i < v; i = j) {
            for (j = i + 1; j < v && votes[j] - votes[i] <= 1; ) j++;
            if (j - i < 4) continue;
            int a = (int)(votes[i] >>> 40), b = (int)(votes[i] >>> 16) & 0xffffff, shift = (int)(votes[i] & 0xffff) - 4096;
            if (same(prints[a], prints[b], shift) || same(prints[a], prints[b], shift + 1)) out.add((long)a << 32 | b);
        }
        return out;
    }

    /** At least two seconds in a row where under 30% of the hash bits differ. */
    static boolean same(int[] a, int[] b, int shift) {
        final int span = 64;
        int errors = 0, count = 0;
        int[] recent = new int[span];
        for (int i = Math.max(0, -shift); i < a.length && i + shift < b.length; i++) {
            boolean quiet = a[i] == 0 || b[i + shift] == 0;
            int e = quiet ? 16 : Integer.bitCount(a[i] ^ b[i + shift]);
            errors += e - recent[count % span];
            recent[count++ % span] = e;
            if (count >= span && errors < span * 32 * .30) return true;
        }
        return false;
    }

    private static int[] load(MainActivity app, File dir, Clip c, java.util.concurrent.atomic.AtomicBoolean cancel) {
        File file = new File(dir, name(c));
        if (file.isFile()) try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(file)))) {
            int[] out = new int[in.readInt()];
            for (int i = 0; i < out.length; i++) out[i] = in.readInt();
            return out;
        } catch (IOException e) { /* Read the video again. */ }
        int[] out;
        try {
            long t0 = android.os.SystemClock.elapsedRealtime();
            short[][] pcm = LastCopy.sound(app, c.uri, c.duration, cancel);
            long t1 = android.os.SystemClock.elapsedRealtime();
            out = hashes(pcm);
            if (app.dev) android.util.Log.w("MakeRoom", "Print " + Math.round(c.duration) + "s " + c.size / 1000000 + "MB decode "
                    + (t1 - t0) + " hash " + (android.os.SystemClock.elapsedRealtime() - t1));
        } catch (Exception e) {
            if (cancel.get()) return null;
            out = new int[0]; // No readable soundtrack.
        }
        try (DataOutputStream to = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(file)))) {
            to.writeInt(out.length);
            for (int h : out) to.writeInt(h);
        } catch (IOException e) { /* The next scan reads this video again. */ }
        return out;
    }

    static int[] hashes(short[][] sound) {
        if (sound == null) return new int[0];
        int length = sound[0].length;
        int n = Math.min(2047, Math.max(0, (length - N) / HOP));
        int[] out = new int[n];
        double[] re = new double[N], im = new double[N], last = null;
        for (int f = 0; f < n; f++) {
            double power = 0;
            boolean gap = false;
            for (int i = 0; i < N; i++) {
                double v = 0;
                for (short[] channel : sound) {
                    if (channel[f * HOP + i] == Short.MIN_VALUE) gap = true;
                    v += channel[f * HOP + i];
                }
                v /= sound.length;
                power += v * v;
                re[i] = v * WINDOW[i];
                im[i] = 0;
            }
            if (gap || power < N * 60.) { last = null; continue; }
            fft(re, im);
            double[] band = new double[BANDS];
            for (int b = 0; b < BANDS; b++)
                for (int k = EDGE[b]; k < Math.max(EDGE[b] + 1, EDGE[b + 1]); k++) band[b] += re[k] * re[k] + im[k] * im[k];
            if (last != null) {
                int h = 0;
                for (int b = 0; b < BANDS - 1; b++)
                    if (band[b] - band[b + 1] - (last[b] - last[b + 1]) > 0) h |= 1 << b;
                out[f] = h == 0 ? 1 : h;
            }
            last = band;
        }
        return out;
    }

    private static void fft(double[] re, double[] im) {
        for (int i = 1, j = 0; i < N; i++) {
            int bit = N >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                double t = re[i]; re[i] = re[j]; re[j] = t;
                t = im[i]; im[i] = im[j]; im[j] = t;
            }
        }
        for (int len = 2; len <= N; len <<= 1) {
            double angle = -2 * Math.PI / len, wr = Math.cos(angle), wi = Math.sin(angle);
            for (int i = 0; i < N; i += len) {
                double cr = 1, ci = 0;
                for (int k = 0; k < len / 2; k++) {
                    int p = i + k, q = p + len / 2;
                    double x = re[q] * cr - im[q] * ci, y = re[q] * ci + im[q] * cr;
                    re[q] = re[p] - x; im[q] = im[p] - y;
                    re[p] += x; im[p] += y;
                    double next = cr * wr - ci * wi;
                    ci = cr * wi + ci * wr;
                    cr = next;
                }
            }
        }
    }
}
