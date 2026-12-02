# Thumbnail helper

`ThumbHelper.java` builds JPEG thumbnails on the phone, so the file grid does not pull whole
files to draw a tile. The desktop app pushes it to `/data/local/tmp` and runs it with
`app_process` as the adb shell user (`data/remote/adb/PhoneThumbnails.kt`). It talks over the
stdin and stdout of `adb shell -T`, so it opens no socket. The protocol is described at the top
of the Java file.

Rebuild after changing the Java source:

```bash
tools/thumb-helper/build.sh
```

It needs `javac` and the Android SDK (platform `android-36`, build-tools with `d8`), and writes
`src/main/composeResources/files/android/thumb-helper.dex.b64`. The helper uses only Android
framework classes.
