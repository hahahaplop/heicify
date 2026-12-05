# Photo & Video space saver

Android app (Android 13+) that frees storage by re-encoding photos and videos and finding duplicates.
Package id: net.alexhome.heicify (kept so updates install over earlier builds).

- **Photos:** JPEG → HEIC with a direct HEVC encoder (software or hardware), date/GPS/camera EXIF kept,
  rotation kept, motion photos skipped or stripped, optional 12 MP downscale
- **Videos:** H.264 → HEVC with Media3 Transformer, optional 1080p/720p cap, audio copied
- **Duplicates:** perceptual-hash finder for resized/recompressed/renamed copies across folders
- **Storage access:** standard photo/video permissions (no all-files access). Deleting originals goes
  through Android's delete request – one confirmation per batch, or none if "media management" is
  allowed. Pending deletions are saved and the run pauses when storage runs low.
- **Overnight runs:** foreground service (mediaProcessing, then dataSync – ~12 h/day) + wake lock
- Logs: Documents/spacesaver_log.txt · crashes: Documents/spacesaver_crash.txt

## Build
Every push builds a debug APK in GitHub Actions (artifact `heicify-apk`).
