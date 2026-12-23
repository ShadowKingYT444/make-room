package com.makeroom.app;

import android.content.ContentUris;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.StatFs;
import android.provider.MediaStore;
import android.provider.MediaStore.Video.Media;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToLongFunction;

/** Read-only MediaStore index. Publish each snapshot only after its safeguards are in place. */
final class Catalog {
    private static final int KEEP = 10;
    private static final String INITIAL = "initial_recent_ids";
    private static final String[] COLUMNS = {
        Media._ID, Media.DISPLAY_NAME, Media.SIZE, Media.DURATION,
        Media.WIDTH, Media.HEIGHT, Media.DATE_TAKEN, Media.DATE_ADDED,
        Media.DATE_MODIFIED, Media.IS_FAVORITE, Media.MIME_TYPE, Media.VOLUME_NAME, Media.RELATIVE_PATH
    };
    private final MainActivity activity;
    public volatile Map<String, Clip> items = Collections.emptyMap();

    Catalog(MainActivity activity) { this.activity = activity; }

    static final class Clip {
        final String id, name, codec;
        final long row, size, modified, taken, added;
        final double duration;
        final int width, height;
        final Uri uri;
        boolean locked, made;

        Clip(Cursor c) {
            made = !c.isNull(12) && c.getString(12).startsWith("Movies/Make Room");
            row = c.getLong(0);
            id = "v" + row;
            name = c.isNull(1) ? "Video " + row : c.getString(1);
            size = Math.max(0L, c.getLong(2));
            duration = Math.max(0L, c.getLong(3)) / 1000.0;
            width = c.getInt(4);
            height = c.getInt(5);
            // DATE_TAKEN is in milliseconds. The other two clocks use seconds.
            taken = c.getLong(6);
            added = 1000L * c.getLong(7);
            modified = 1000L * c.getLong(8);
            locked = c.getInt(9) != 0 || size == 0;
            codec = c.isNull(10) ? "mp4" : c.getString(10).replace("video/", "");
            String volume = c.getString(11);
            Uri collection = volume == null ? Media.EXTERNAL_CONTENT_URI : Media.getContentUri(volume);
            uri = ContentUris.withAppendedId(collection, row);
        }

        /** A bundled sample clip in the app's own cache. It never enters MediaStore. */
        Clip(int number, String name, java.io.File file, double seconds, int width, int height) {
            row = -number;
            id = "s" + number;
            this.name = name;
            size = file.length();
            duration = seconds;
            this.width = width;
            this.height = height;
            taken = added = modified = 0;
            codec = "avc";
            uri = Uri.fromFile(file);
        }

        /** Android can hand an old row number to a different video, so an unlock names the exact file. */
        String identity() {
            return id + "|" + size + "|" + modified + "|" + taken;
        }

        long captureTime() {
            return taken > 0 ? taken : Math.max(added, modified);
        }

        JSONObject json() throws Exception {
            return new JSONObject().put("id", id).put("name", name).put("size", size)
                .put("duration", duration).put("width", width).put("height", height)
                .put("modified", modified).put("taken", taken).put("added", added)
                .put("made", made).put("locked", locked).put("thumb", id + "-thumb")
                .put("preview", id).put("codec", codec);
        }
    }

    // Rank clocks separately. A missing capture date must not displace an actual
    // top-ten camera recording, and all positive timestamps tied for tenth stay.
    static void protect(List<Clip> clips, ToLongFunction<Clip> key, Set<String> recent) {
        clips.sort(Comparator.comparingLong(key).reversed());
        long cutoff = clips.size() < KEEP ? 1 : Math.max(1, key.applyAsLong(clips.get(KEEP - 1)));
        for (Clip clip : clips) {
            if (key.applyAsLong(clip) < cutoff) break;
            recent.add(clip.id);
        }
    }

    private void check() throws Exception {
        if (activity.cancel.get() || Thread.currentThread().isInterrupted())
            throw new InterruptedException("Canceled");
        if (!activity.allowed())
            throw new SecurityException("Full video access is needed to protect recent recordings.");
    }

    /** The person chose this one recent video by hand. Favorites and every other recent video stay locked. */
    synchronized void unlock(String id) throws Exception {
        Clip chosen = items.get(id);
        if (chosen == null) throw new IOException("This video is no longer in the library.");
        SharedPreferences prefs = activity.getSharedPreferences("video_safety", Context.MODE_PRIVATE);
        Set<String> unlocked = new HashSet<>(prefs.getStringSet("unlocked", Collections.emptySet()));
        unlocked.add(chosen.identity());
        if (!prefs.edit().putStringSet("unlocked", unlocked).commit()) throw new IOException("Could not unlock this video.");
        scan();
        if (!items.containsKey(id)) throw new IOException("This video is no longer in the library.");
        if (items.get(id).locked) throw new IOException("This is a favorite. Remove the favorite in your gallery first.");
    }

    synchronized JSONObject scan() throws Exception {
        check();
        List<Clip> clips = new ArrayList<>();
        long total = 0;
        String visible = Media.IS_PENDING + "=0 AND " + Media.IS_TRASHED + "=0";
        try (Cursor cursor = activity.getContentResolver().query(
                Media.EXTERNAL_CONTENT_URI, COLUMNS, visible, null, null)) {
            if (cursor == null) throw new IOException("Android could not read the video library.");
            while (cursor.moveToNext()) {
                if ((clips.size() & 255) == 0) check();
                Clip clip = new Clip(cursor);
                clips.add(clip);
                total += clip.size;
            }
        }
        Set<String> recent = new HashSet<>();
        protect(clips, c -> c.taken, recent);
        protect(clips, c -> c.added, recent);
        protect(clips, c -> c.modified, recent);
        protect(clips, c -> c.row, recent);
        protect(clips, Clip::captureTime, recent);
        check();

        // Keep the initial set on disk, so new exports cannot push the user's
        // original newest ten out of protection. Do not persist any filenames.
        SharedPreferences prefs = activity.getSharedPreferences("video_safety", Context.MODE_PRIVATE);
        Set<String> initial = prefs.getStringSet(INITIAL, null);
        if (initial != null) {
            recent.addAll(initial);
        } else if (!recent.isEmpty() && !prefs.edit().putStringSet(INITIAL, recent).commit()) {
            throw new IOException("Could not save the protection list. Keep all originals.");
        }

        Set<String> unlocked = prefs.getStringSet("unlocked", Collections.emptySet());
        Map<String, Clip> snapshot = new LinkedHashMap<>();
        JSONArray rows = new JSONArray();
        int count = 0;
        for (Clip clip : clips) {
            clip.locked |= recent.contains(clip.id) && !unlocked.contains(clip.identity());
            if (clip.locked) count++;
            if (snapshot.put(clip.id, clip) != null)
                throw new IOException("Two video volumes reported the same ID. Refresh the library.");
            rows.put(clip.json());
        }
        StatFs disk = new StatFs(Environment.getDataDirectory().getAbsolutePath());
        JSONObject result = new JSONObject().put("items", rows).put("total", total)
            .put("free", disk.getAvailableBytes()).put("capacity", disk.getTotalBytes())
            .put("protectedCount", count);
        check();
        items = Collections.unmodifiableMap(snapshot);
        return result;
    }

    static String digest(Context context, Uri uri) throws Exception {
        return digest(context, uri, -1);
    }

    private static String digest(Context context, Uri uri, long expected) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[256 * 1024];
        long bytes = 0;
        Bundle opts = new Bundle();
        if (Build.VERSION.SDK_INT >= 31)
            opts.putBoolean(MediaStore.EXTRA_ACCEPT_ORIGINAL_MEDIA_FORMAT, true);
        try (AssetFileDescriptor file = MediaStore.AUTHORITY.equals(uri.getAuthority())
                ? context.getContentResolver().openTypedAssetFileDescriptor(uri, "*/*", opts)
                : context.getContentResolver().openAssetFileDescriptor(uri, "r")) {
            if (file == null) throw new IOException("Cannot open the video to verify it.");
            try (InputStream in = file.createInputStream()) {
                for (int n; (n = in.read(buffer)) != -1;) {
                    if (Thread.currentThread().isInterrupted()
                            || (context instanceof MainActivity && ((MainActivity) context).cancel.get()))
                        throw new InterruptedException("Canceled");
                    sha.update(buffer, 0, n);
                    bytes += n;
                }
            }
        }
        if (bytes == 0 || (expected >= 0 && bytes != expected))
            throw new IOException("Video size changed during verification. Refresh and try again.");
        String hex = "0123456789abcdef";
        StringBuilder out = new StringBuilder(64);
        for (byte b : sha.digest()) out.append(hex.charAt((b & 255) >>> 4)).append(hex.charAt(b & 15));
        return out.toString();
    }

    synchronized JSONArray duplicates() throws Exception {
        scan();
        Map<Long, List<Clip>> sizes = new LinkedHashMap<>();
        for (Clip clip : items.values()) {
            if (clip.size > 0)
                sizes.computeIfAbsent(clip.size, ignored -> new ArrayList<>()).add(clip);
        }
        long total = 0, done = 0;
        for (List<Clip> group : sizes.values())
            if (group.size() > 1) total += group.size() * group.get(0).size;
        JSONArray result = new JSONArray();
        int last = -1;
        for (List<Clip> group : sizes.values()) {
            if (group.size() < 2) continue;
            Map<String, List<Clip>> hashes = new LinkedHashMap<>();
            for (Clip clip : group) {
                check();
                int percent = (int) (100.0 * done / total);
                if (percent != last) {
                    activity.status("Comparing equal-size videos", percent);
                    last = percent;
                }
                String hash = digest(activity, clip.uri, clip.size);
                hashes.computeIfAbsent(hash, ignored -> new ArrayList<>()).add(clip);
                done += clip.size;
            }
            for (List<Clip> matches : hashes.values()) {
                if (matches.size() < 2) continue;
                // Stable sort preserves capture-time order among equally protected files.
                matches.sort(Comparator.comparing(c -> !c.locked));
                JSONArray ids = new JSONArray();
                for (Clip clip : matches) ids.put(clip.id);
                result.put(ids);
            }
        }
        check();
        activity.status("Compared videos", 100);
        return result;
    }
}
