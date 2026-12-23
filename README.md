# Make Room

**Delete the repeats without losing a second.**

Your phone holds the same moment several times: the long take, the trim, the copy a friend sent back. Make Room finds those groups, plays the seconds that exist in only one of them, and saves just those seconds before you delete the rest. It also shrinks videos on the phone's own video hardware. It has no internet permission, so your videos cannot leave the phone.

<img src="docs/last-copy.jpg" width="300" alt="Make Room showing that four seconds exist only in one video">

Orange marks footage that exists nowhere else, and yellow marks sound that does. Everything else in the app is black, white and gray.

## Android app

Download the APK from [Releases](https://github.com/ShadowKingYT444/make-room/releases/latest) for Android 11 or later. A desktop edition with the same Last Copy idea is [further down](#desktop-browser-edition).

### See it work first

Tap **See an example**. It opens three bundled clips, one long take and two shorter edits, and shows the four seconds that would be lost if the long take were deleted. It needs no permission and never touches the gallery.

### Find repeats

**Find repeats** searches the whole library for videos that contain the same moment: trims, edits and re-sent clips. No picking is needed.

1. Each soundtrack becomes a stream of 32-bit band-energy hashes, about 31 a second ([Repeats.java](android/src/com/makeroom/app/Repeats.java), after Haitsma and Kalker, 2002). The hashes are kept in the app's private storage, so later scans only read new videos.
2. Equal hashes at one steady time offset propose a pair. The bit error rate along that offset confirms the sound.
3. [Last Copy](android/src/com/makeroom/app/LastCopy.java) then compares the picture, so the same song over different footage is dropped.
4. Tapping a result plays the seconds that exist only in the videos you might delete. Make Room can keep just those seconds as short clips.

On a Galaxy A25 with 460 videos, the first scan took 4 minutes and the next one took 0.6 seconds (one run each, debuggable build). It grouped a re-encoded 360p copy and a quieter trim with their original, and left out a clip with the same sound over different pictures.

While Home is open, the app quietly reads new videos on one low-priority thread, so the search often has little left to do.

Silent videos are not part of this search, and only the first minute of each video is read. Use **Compare videos I choose** for silent clips.

### Start with a goal

Tap **500 MB**, **1 GB** or **2 GB**, tap **Other** to type a request, or use **Choose videos**. A few requests to try are “Free 250 MB from screen recordings older than 2 weeks”, “My phone is full” and “Find duplicates”. The [local parser](web/intent.ts) is a small rule-based grammar, not an AI model. It uses filename patterns for camera clips and screen recordings.

Make Room works through up to 20 eligible videos, prefers short footage, and stops once the measured savings meet the target. **Stop here and use what's ready** keeps the finished copies. Each copy keeps its capture date, and its location when Android allows it. Each copy is checked against its original at 15 moments spread over the whole video, and a copy that differs too much is rejected. This is a sample, so watch the copies before you remove originals.

You can switch apps while a job runs. Force-stopping the app or swiping it away discards copies that were not saved yet. Once copies are saved, Home offers **Finish freeing** until the originals are handled, even after a restart.

### Library safeguards and controls

- Grant video access for the whole visible library. Partial access cannot establish the newest recordings reliably, so storage management waits for full video access.
- The library locks the ten most recent videos under each of several orderings, including capture, added and modified timestamps, plus MediaStore row order. It also protects ties and favorites. The initial recent set persists through upgrades. Protection is checked again when preparing a plan and requesting Trash.
- **Duplicates** compares SHA-256 digests of same-size files as supplied by Android. A keeper always stays in each group. The app checks both copies again before preparing a Trash request.
- Choose up to 20 unprotected clips. **Shrink** creates one temporary hardware H.264 trial per eligible video and compares sampled pixels with the original. HDR, additional tracks or unsupported encodes may keep their original. The app measures file sizes, then evaluates every combination of eligible originals and trials against the target. Very large batches take time and need local working space.
- **Last Copy** compares up to eight videos. It checks four moments of picture per second against every frame of the other video at any time offset, so ordinary trims line up, and checks decoded sound separately. A finer brightness grid tells still screens with different text apart. The newest videos can be compared too, but not moved to Trash. Partial matching checks the first minute per clip. The unchecked tail is treated as at risk unless another file is byte-identical. Verify matches manually. The Android version requires all unmatched moments to be rescued before replacement.
- **Save smaller copies** writes verified copies to Movies/Make Room. **Review originals** opens a separate step for [Android’s Trash confirmation](https://developer.android.com/reference/android/provider/MediaStore#createTrashRequest(android.content.ContentResolver,%20java.util.Collection%3Candroid.net.Uri%3E,%20boolean)). Trash keeps using the space for up to 30 days. After the move, **Delete them forever now** asks Android to delete only the files that were just trashed, with its own confirmation. Back up irreplaceable files first. The app never silently deletes originals.
- The APK and the browser edition have different processing limits. The APK operates entirely on the phone and uses Android MediaStore, MediaCodec, OpenGL ES and MediaMuxer. The browser version uses FFmpeg on the laptop.

### Build and verify the APK

Run `./build-apk` on the development machine. The standalone build script bootstraps a JDK and Android SDK into `.tools` on Linux x64 and builds the web assets. It produces a non-debuggable APK signed with a local development key. Keep the private keystore in `.tools` out of version control. For a registered store release, use a dedicated release key. Use the same signing identity for in-place updates to preserve the phone's protected IDs.

To reproduce the private sample test on an authorized test phone with Android Platform-Tools on PATH, run the following from this folder. Allow video access in the app before running the check. The test uses the three bundled coast clips in the app cache and removes those fixtures afterward. Reinstall the regular build when done.

```sh
MAKEROOM_TEST_APK=1 ./build-apk
adb install -r MakeRoom.apk
adb shell am force-stop com.makeroom.app
adb shell am force-stop com.makeroom.app
adb shell am start -n com.makeroom.app/.MainActivity --ez test true
ADB=adb node tools/check-apk.mjs
./build-apk
adb install -r MakeRoom.apk
```

The physical Samsung test identified both expected two-second gaps and wrote two playable excerpts. Hardware testing also covered an older 1080p recording, byte-range playback, a verified unpublished MediaStore copy, duplicate review, rejection of protected IDs and construction of a Trash request. In the 1.1 phone test, a 12 MB request continued in the background and produced a 23.09 MB plan after a second clip. Last Copy opened a comparison with the first clip selected. Testing left the media library unchanged.

Protected videos can be compared but not removed. To remove one, tap **Unlock** in Last Copy and confirm. This unlocks that single video. Favorites stay locked.

The 1.2 phone test used three demo clips copied into the gallery. Find repeats grouped the long take with its first cut. Last Copy found the seven seconds that only the long take had, saved them as a clip with the right capture date, and still offered to finish the cleanup after the app was closed. Android then moved the long take to Trash and deleted it after a second confirmation. Stopping a 500 MB goal early kept the copy that was ready. The 1.3 phone test repeated the whole flow with a new video that had to be unlocked first, through to the permanent delete.

## Desktop browser edition

On the build laptop, run `./run` from this directory and open [Make Room](http://127.0.0.1:8765). The first run prepares the bundled samples. Later starts reuse the measured files. The server listens on the laptop’s loopback interface.

A fresh setup needs Bash, [uv](https://docs.astral.sh/uv/), Node.js with npm and [FFmpeg](https://ffmpeg.org/) with ffprobe, libx264, AAC and the SSIM filter. The launcher prepares Python 3.13, installs packages and builds the React app when needed. Tested on Linux with Node 24 and FFmpeg 8.0.1. Setup requires internet access to install packages. The running app uses local assets and processes files on the computer.

### Optional browser edition on Android over USB

1. Start the server. On a trusted laptop, use [Android SDK Platform-Tools](https://developer.android.com/tools/releases/platform-tools). The launch helper also checks `.tools/platform-tools/adb`.
2. Connect your unlocked Android with a data cable. Turn on USB debugging and approve the computer’s prompt on the phone as described in the [Android Debug Bridge guide](https://developer.android.com/tools/adb#Enabling).
3. Run `./phone`. It checks for an authorized device, sets up a reverse port and opens the browser on the phone. No APK is required.
4. Try the samples, then pick a small set of videos through **Import videos**. Only the files you select are transferred for processing. Keep the connection up during import and export.
5. Use **Close library & clear working files** when finished. Run `./phone disconnect` to remove the USB port mapping. Turn off USB debugging when done.

The browser reads selected files and shows the results. The computer handles processing. A verified backup covers the bytes the phone’s file picker supplied. Some pickers can supply a converted version of a recording.

## One-minute walkthrough

1. The sample opens with five videos totaling 30.01 MB. Type “Free 9 MB” and open **Review changes**, or use **View storage plan**. Drag the comparison divider, then choose **Review changes** to play the largest measured differences.
2. Protect **Aqua Coast** with the shield. It stays at full size and the plan shifts the work to other clips. Reset the plan to clear protection.
3. Open **Last Copy**. Aqua Coast is preselected in the sample only. The two shorter edits together have ten seconds of its picture. Press **Play loss reel** to see 5–7 seconds of unmatched footage and hear 9–11 seconds of unmatched sound. **Compare Coast - Ending** plays the muted version. Exclude **Coast - Opening** too to see the at-risk total jump to nine seconds.
4. Restore **Coast - Opening** and rescue both moments. The export contains four retained videos and two rescued excerpts. The tested output contains about 20.76 MB of video, saving about 9.25 MB. Codec builds may produce slightly different byte counts.
5. Under **Export videos**, save the plan to a new folder in Downloads on the computer, download the ZIP on the browsing device, or download one file. **Back up all originals** creates a separate folder on the computer and checks each file against its imported SHA-256 digest. The app never deletes or replaces the originals.

Reported savings compare video bytes only. The ZIP container, sample credits, filesystem overhead, and separate backups are outside this calculation. Freeing space requires verifying the result, keeping backups and then moving or replacing the originals yourself.

## How it works

- [Media](room/media.py) uses ffprobe to inspect streams and FFmpeg to measure H.264 alternatives at CRF 24, 29 and 34. Full encodes copy supported audio tracks. Frame counts, durations, dimensions and audio track layouts are checked. The [SSIM filter](https://ffmpeg.org/ffmpeg-filters.html#ssim) provides a score per frame and the timestamp for the comparison reel. SSIM approximates similarity and cannot predict what an individual will notice.
- [Allocation](room/optimizer.py) treats the original and each smaller verified encode as alternatives. With protected originals fixed, it first maximizes the worst fifth-percentile clip score that fits the exact byte budget. Then it maximizes total quality using a pruned dynamic program or SciPy’s integer optimizer for large searches. An impossible goal shows the best available saving.
- [Matching](room/matching.py) decodes low-resolution frame sequences, proposes alignments with a SciPy KD-tree, verifies runs in color and checks audio independently by correlation. Exact file duplicates also use hashes. [Last Copy](room/plans.py) combines coverage across the remaining files and avoids counting a shared gap twice. [Rescues](room/library.py) are re-encoded as H.264 with AAC where present, or kept unchanged if the whole source is needed. The planner measures the results before allocating space to other clips.
- [Local service](room/app.py) uses FastAPI and Uvicorn. [Interface](web/main.tsx) uses React, TypeScript, Vite, Lucide, Inter and Manrope. OpenAI Codex assisted with design, research, implementation and tests. The [sample credits](demo/credits.md) identify sources and changes. Keep them with the footage when sharing it. The sample coast sound is synthetic.
- Existing tools informed the design. [Emptie](https://emptie.app/) offers video compression and comparison, [Shrinkray](https://github.com/johnsmoses/shrinkray) explores quality-driven compression, and [Video Duplicate Finder](https://github.com/0x90d/videoduplicatefinder/wiki/Partial-Clip-Detection) detects partial clips. The project implements its own library-wide allocation, group exclusion review and rescue workflow.

## Limits and working files

Use a small batch of clips first. The app creates trial encodes on the computer and compares video pairs. Processing time, memory use and working disk space grow with the collection. Crops, speed changes, short inserts, repeated scenes and quiet or edited sound can give incorrect matches. Partial matching checks the first 20 minutes per file and requires roughly a second of aligned picture. Multi-audio and extra-track files use exact duplicate detection. Check matches by eye and ear before relying on them.

HDR, unsupported formats and unverified transcodes retain the original in the storage planner. Some browser previews use an H.264 playback copy. Partial rescues can change sound, color, timing and metadata. Keep a backup of the complete files.

Private sessions live in `.cache/session-*` on the computer. Closing a library, replacing it or stopping the server normally clears its working copies. Closing only the browser tab or abruptly terminating the process may leave temporary files. The sample cache and explicitly saved folders persist. Environment variables `MAKEROOM_CACHE`, `MAKEROOM_EXPORTS` and `PORT` override the working directory, destination parent and server port.

## Checks

Run from this directory after setup. The browser test needs the local server running and Google Chrome installed.

```sh
.venv/bin/python -m pytest -q
.venv/bin/ruff check room tests
npm run build
npm run test:intent
npm run test:browser
```

The intent tests cover requests, unsupported conditions, protected clips, backup candidates and working space. The browser test covers the request screen, playback sync, worst-frame review, targets, protected files, shared exclusions, rescue, ZIP download, touch controls, small screen sizes, real imports and cleanup. For a separate phone browser check with the server running, use `npm run test:android` on an authorized Android device with Chrome. This operates on a fresh test tab and imports sample video bytes from browser memory. The native APK uses the separate hardware test above.
