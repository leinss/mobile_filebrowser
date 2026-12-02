package xyz.leinss.mobilefilebrowser.thumbs;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.pdf.PdfRenderer;
import android.media.ExifInterface;
import android.media.MediaDataSource;
import android.media.MediaMetadataRetriever;
import android.os.ParcelFileDescriptor;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;

/**
 * Builds JPEG thumbnails of files on the phone. Run with app_process as the adb shell user,
 * so it reads the same files `adb pull` can.
 *
 * Talks over stdin and stdout, so it opens no socket another app on the phone could reach.
 * Prints "READY\t1" once. Each request is one line: id, kind (IMAGE, VIDEO, PDF, AUDIO),
 * longest edge in pixels and the absolute path, separated by tabs. Each reply is a header line
 * "id\tOK\tlength" or "id\tERR\tlength" followed by that many bytes: the JPEG, or a UTF-8 error.
 * Exits on end of input, or after IDLE_EXIT_MS without a request.
 *
 * File paths are opened as streams: Android 12+ routes path-based ExifInterface and
 * MediaMetadataRetriever calls through FileUtils.convertToModernFd, which needs an app
 * Context that an app_process program does not have.
 */
public final class ThumbHelper {
    private static final long IDLE_EXIT_MS = 10 * 60 * 1000L;
    private static final int JPEG_QUALITY = 80;
    private static volatile long lastRequestAt = System.currentTimeMillis();

    public static void main(String[] args) throws Exception {
        startIdleWatchdog();
        OutputStream out = new BufferedOutputStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), 64 * 1024);
        // Anything the framework prints must not land in the reply stream.
        System.setOut(System.err);
        out.write("READY\t1\n".getBytes(StandardCharsets.US_ASCII));
        out.flush();

        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = in.readLine()) != null) {
            lastRequestAt = System.currentTimeMillis();
            String[] parts = line.split("\t", 4);
            if (parts.length != 4) {
                reply(out, parts.length > 0 ? parts[0] : "?", false, "bad request".getBytes(StandardCharsets.UTF_8));
                continue;
            }
            String id = parts[0];
            try {
                int px = Integer.parseInt(parts[2]);
                if (px < 16 || px > 2048) throw new IllegalArgumentException("size out of range: " + px);
                Bitmap bmp = render(parts[1], parts[3], px);
                if (bmp == null) throw new IOException("no image");
                reply(out, id, true, toJpeg(fit(bmp, px)));
            } catch (Throwable e) {
                String msg = e.getClass().getSimpleName() + ": " + e.getMessage();
                reply(out, id, false, msg.getBytes(StandardCharsets.UTF_8));
            }
        }
        out.flush();
        System.exit(0);
    }

    private static void reply(OutputStream out, String id, boolean ok, byte[] body) throws IOException {
        out.write((id + "\t" + (ok ? "OK" : "ERR") + "\t" + body.length + "\n").getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    private static void startIdleWatchdog() {
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(30_000L);
                } catch (InterruptedException ignored) {
                    return;
                }
                if (System.currentTimeMillis() - lastRequestAt > IDLE_EXIT_MS) System.exit(0);
            }
        }, "idle-exit");
        t.setDaemon(true);
        t.start();
    }

    static Bitmap render(String kind, String path, int px) throws Exception {
        switch (kind) {
            case "IMAGE": return image(path, px);
            case "VIDEO": return video(path, px);
            case "PDF": return pdf(path, px);
            case "AUDIO": return audio(path, px);
            default: throw new IllegalArgumentException("unknown kind: " + kind);
        }
    }

    private static Bitmap image(String path, int px) throws Exception {
        int rotation = 0;
        Bitmap bmp = null;
        try (BufferedInputStream in = new BufferedInputStream(new FileInputStream(path))) {
            ExifInterface exif = new ExifInterface(in);
            int o = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            rotation = o == ExifInterface.ORIENTATION_ROTATE_90 ? 90
                : o == ExifInterface.ORIENTATION_ROTATE_180 ? 180
                : o == ExifInterface.ORIENTATION_ROTATE_270 ? 270 : 0;
            // The camera's embedded preview is usually 512 px: use it when it is big enough.
            if (exif.hasThumbnail()) {
                Bitmap embedded = exif.getThumbnailBitmap();
                if (embedded != null && Math.max(embedded.getWidth(), embedded.getHeight()) >= px * 3 / 4) bmp = embedded;
            }
        } catch (IOException | RuntimeException ignored) {
            // Formats ExifInterface cannot parse (GIF, BMP) still decode below.
        }
        if (bmp == null) bmp = decodeSampled(path, px);
        if (bmp == null || rotation == 0) return bmp;
        Matrix m = new Matrix();
        m.postRotate(rotation);
        return Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
    }

    private static Bitmap decodeSampled(String path, int px) throws IOException {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (FileInputStream in = new FileInputStream(path)) {
            BitmapFactory.decodeStream(in, null, bounds);
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        int sample = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= px) sample *= 2;
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        try (FileInputStream in = new FileInputStream(path)) {
            return BitmapFactory.decodeStream(in, null, opts);
        }
    }

    private static Bitmap video(String path, int px) throws Exception {
        FileSource source = new FileSource(path);
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(source);
            Bitmap frame = r.getScaledFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, px, px);
            return frame != null ? frame : r.getFrameAtTime();
        } finally {
            r.release();
            source.close();
        }
    }

    private static Bitmap audio(String path, int px) throws Exception {
        FileSource source = new FileSource(path);
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(source);
            byte[] art = r.getEmbeddedPicture();
            if (art == null) throw new IOException("no embedded cover");
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(art, 0, art.length, bounds);
            int sample = 1;
            while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= px) sample *= 2;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            return BitmapFactory.decodeByteArray(art, 0, art.length, opts);
        } finally {
            r.release();
            source.close();
        }
    }

    private static Bitmap pdf(String path, int px) throws Exception {
        try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(new File(path), ParcelFileDescriptor.MODE_READ_ONLY);
             PdfRenderer renderer = new PdfRenderer(fd)) {
            if (renderer.getPageCount() == 0) throw new IOException("no pages");
            try (PdfRenderer.Page page = renderer.openPage(0)) {
                float scale = (float) px / Math.max(page.getWidth(), page.getHeight());
                int w = Math.max(1, Math.round(page.getWidth() * scale));
                int h = Math.max(1, Math.round(page.getHeight() * scale));
                Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                bmp.eraseColor(Color.WHITE);
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                return bmp;
            }
        }
    }

    private static Bitmap fit(Bitmap bmp, int px) {
        int longest = Math.max(bmp.getWidth(), bmp.getHeight());
        if (longest <= px) return bmp;
        float scale = (float) px / longest;
        return Bitmap.createScaledBitmap(bmp,
            Math.max(1, Math.round(bmp.getWidth() * scale)),
            Math.max(1, Math.round(bmp.getHeight() * scale)), true);
    }

    private static byte[] toJpeg(Bitmap bmp) {
        if (bmp.hasAlpha()) {
            // JPEG has no alpha: put transparent PNGs on white instead of black.
            Bitmap opaque = Bitmap.createBitmap(bmp.getWidth(), bmp.getHeight(), Bitmap.Config.ARGB_8888);
            opaque.eraseColor(Color.WHITE);
            new android.graphics.Canvas(opaque).drawBitmap(bmp, 0f, 0f, null);
            bmp = opaque;
        }
        ByteArrayOutputStream buf = new ByteArrayOutputStream(32 * 1024);
        bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, buf);
        return buf.toByteArray();
    }

    /** Feeds MediaMetadataRetriever from a plain file read, avoiding its path-based setDataSource. */
    private static final class FileSource extends MediaDataSource {
        private final RandomAccessFile file;

        FileSource(String path) throws IOException {
            file = new RandomAccessFile(path, "r");
        }

        @Override
        public synchronized int readAt(long position, byte[] buffer, int offset, int size) throws IOException {
            if (position >= file.length()) return -1;
            file.seek(position);
            return file.read(buffer, offset, size);
        }

        @Override
        public synchronized long getSize() throws IOException {
            return file.length();
        }

        @Override
        public synchronized void close() throws IOException {
            file.close();
        }
    }
}
