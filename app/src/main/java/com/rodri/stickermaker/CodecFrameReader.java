package com.rodri.stickermaker;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Decodifica cuadros con MediaCodec. Se usa cuando MediaMetadataRetriever no puede con el archivo
 * (por ejemplo, archivos de X que el lector de Android de algunos celulares no reconoce).
 */
final class CodecFrameReader implements Closeable {
    private static final long TIMEOUT_US = 10_000;
    private static final int MAX_SIDE = 720;

    /** De dónde salen las muestras comprimidas: el lector de Android o el propio (Mp4Demuxer). */
    private interface Source {
        void seekSync(long us);
        int read(ByteBuffer buf) throws IOException; // tamaño, o -1 al final
        long time();
        void advance();
        void close();
    }

    private final Source src;
    private final MediaCodec codec;
    private final int rotation;
    private long lastPtsUs = Long.MIN_VALUE;
    private boolean inputDone;

    /** Usa el lector de Android (MediaExtractor). */
    CodecFrameReader(Context c, Uri uri, int rotation) throws IOException {
        this.rotation = rotation;
        final MediaExtractor ex = new MediaExtractor();
        try (android.os.ParcelFileDescriptor pfd = openFd(c, uri)) {
            ex.setDataSource(pfd.getFileDescriptor());
        }
        int track = -1;
        for (int i = 0; i < ex.getTrackCount(); i++) {
            String mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("video/")) {
                track = i;
                break;
            }
        }
        if (track < 0) {
            ex.release();
            throw new IOException("El archivo no tiene video");
        }
        ex.selectTrack(track);
        MediaFormat f = ex.getTrackFormat(track);
        src = new Source() {
            public void seekSync(long us) { ex.seekTo(us, MediaExtractor.SEEK_TO_PREVIOUS_SYNC); }
            public int read(ByteBuffer buf) { return ex.readSampleData(buf, 0); }
            public long time() { return ex.getSampleTime(); }
            public void advance() { ex.advance(); }
            public void close() { ex.release(); }
        };
        codec = start(f);
    }

    /** Usa el lector propio de MP4/H.264 (para archivos que el de Android no reconoce). */
    CodecFrameReader(final Mp4Demuxer d, final java.io.Closeable file, int rotation) throws IOException {
        this.rotation = rotation;
        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, d.width, d.height);
        f.setByteBuffer("csd-0", ByteBuffer.wrap(d.csd(d.sps)));
        f.setByteBuffer("csd-1", ByteBuffer.wrap(d.csd(d.pps)));
        int maxSize = 0;
        for (int sz : d.sizes) maxSize = Math.max(maxSize, sz);
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxSize + 1024);
        src = new Source() {
            int i = 0;
            public void seekSync(long us) { i = d.syncBefore(us); }
            public int read(ByteBuffer buf) throws IOException {
                if (i >= d.sampleCount()) return -1;
                byte[] s = d.sampleAnnexB(i);
                buf.clear();
                buf.put(s);
                return s.length;
            }
            public long time() { return i < d.sampleCount() ? d.ptsUs[i] : -1; }
            public void advance() { i++; }
            public void close() {
                try {
                    file.close();
                } catch (IOException ignored) {
                }
            }
        };
        codec = start(f);
    }

    private static MediaCodec start(MediaFormat f) throws IOException {
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        MediaCodec c = MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME));
        c.configure(f, null, null, 0);
        c.start();
        return c;
    }

    /**
     * Abre el archivo desde la app y devuelve el descriptor. Pasarle a Android el descriptor
     * (en vez de la ruta) evita fallas de acceso en algunos celulares.
     */
    static android.os.ParcelFileDescriptor openFd(Context c, Uri uri) throws IOException {
        if ("file".equals(uri.getScheme()) && uri.getPath() != null) {
            return android.os.ParcelFileDescriptor.open(new java.io.File(uri.getPath()),
                    android.os.ParcelFileDescriptor.MODE_READ_ONLY);
        }
        android.os.ParcelFileDescriptor pfd = c.getContentResolver().openFileDescriptor(uri, "r");
        if (pfd == null) throw new IOException("No se pudo abrir el archivo");
        return pfd;
    }

    /** Duración recorriendo las muestras (sirve aunque el archivo no la declare). */
    static int scanDurationMs(Context c, Uri uri, StringBuilder errors) {
        MediaExtractor e = new MediaExtractor();
        try {
            try (android.os.ParcelFileDescriptor pfd = openFd(c, uri)) {
                e.setDataSource(pfd.getFileDescriptor());
            }
            long max = 0;
            for (int i = 0; i < e.getTrackCount(); i++) {
                MediaFormat f = e.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime == null || !mime.startsWith("video/")) continue;
                if (f.containsKey(MediaFormat.KEY_DURATION) && f.getLong(MediaFormat.KEY_DURATION) > 0) {
                    return (int) (f.getLong(MediaFormat.KEY_DURATION) / 1000);
                }
                e.selectTrack(i);
                long t;
                while ((t = e.getSampleTime()) >= 0) {
                    max = Math.max(max, t);
                    if (!e.advance()) break;
                }
                // sumar aprox. un cuadro para cubrir el último
                return (int) (max / 1000) + 40;
            }
            errors.append(" extractor: sin pista de video;");
            return 0;
        } catch (IOException | RuntimeException err) {
            errors.append(" extractor: ").append(err).append(';');
            return 0;
        } finally {
            e.release();
        }
    }

    Bitmap frameAt(int ms) throws IOException {
        long target = ms * 1000L;
        if (target < lastPtsUs || lastPtsUs == Long.MIN_VALUE || target - lastPtsUs > 3_000_000) {
            src.seekSync(target);
            codec.flush();
            inputDone = false;
            lastPtsUs = Long.MIN_VALUE;
        }
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        for (int guard = 0; guard < 5000; guard++) {
            if (!inputDone) {
                int in = codec.dequeueInputBuffer(TIMEOUT_US);
                if (in >= 0) {
                    ByteBuffer buf = codec.getInputBuffer(in);
                    int size = buf == null ? -1 : src.read(buf);
                    if (size < 0) {
                        codec.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inputDone = true;
                    } else {
                        codec.queueInputBuffer(in, 0, size, src.time(), 0);
                        src.advance();
                    }
                }
            }
            int out = codec.dequeueOutputBuffer(info, TIMEOUT_US);
            if (out >= 0) {
                boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                boolean reached = info.presentationTimeUs >= target - 20_000;
                if (info.size > 0 && (reached || eos)) {
                    Image img = codec.getOutputImage(out);
                    Bitmap b = img == null ? null : toBitmap(img);
                    if (img != null) img.close();
                    codec.releaseOutputBuffer(out, false);
                    lastPtsUs = info.presentationTimeUs;
                    if (b != null) return b;
                } else {
                    codec.releaseOutputBuffer(out, false);
                    if (info.size > 0) lastPtsUs = info.presentationTimeUs;
                }
                if (eos) {
                    // Pedido más allá del final: probar un poco antes
                    lastPtsUs = Long.MIN_VALUE;
                    if (ms > 0) return frameAt(Math.max(0, ms - 200));
                    break;
                }
            }
        }
        throw new IOException("No se pudo decodificar el cuadro");
    }

    /** YUV 4:2:0 → ARGB, achicando a lo sumo a 720 px de lado y aplicando la rotación. */
    private Bitmap toBitmap(Image img) {
        Rect crop = img.getCropRect();
        int w = crop.width(), h = crop.height();
        int step = 1;
        while (Math.max(w, h) / step > MAX_SIDE) step++;
        int ow = w / step, oh = h / step;
        Image.Plane[] p = img.getPlanes();
        ByteBuffer yb = p[0].getBuffer(), ub = p[1].getBuffer(), vb = p[2].getBuffer();
        int yRow = p[0].getRowStride(), yPix = p[0].getPixelStride();
        int uRow = p[1].getRowStride(), uPix = p[1].getPixelStride();
        int vRow = p[2].getRowStride(), vPix = p[2].getPixelStride();
        int[] px = new int[ow * oh];
        for (int oy = 0; oy < oh; oy++) {
            int y = crop.top + oy * step;
            int cy = y / 2;
            for (int ox = 0; ox < ow; ox++) {
                int x = crop.left + ox * step;
                int cx = x / 2;
                int Y = (yb.get(y * yRow + x * yPix) & 0xff) - 16;
                int U = (ub.get(cy * uRow + cx * uPix) & 0xff) - 128;
                int V = (vb.get(cy * vRow + cx * vPix) & 0xff) - 128;
                if (Y < 0) Y = 0;
                int r = (1192 * Y + 1634 * V) >> 10;
                int g = (1192 * Y - 833 * V - 400 * U) >> 10;
                int bl = (1192 * Y + 2066 * U) >> 10;
                r = r < 0 ? 0 : (r > 255 ? 255 : r);
                g = g < 0 ? 0 : (g > 255 ? 255 : g);
                bl = bl < 0 ? 0 : (bl > 255 ? 255 : bl);
                px[oy * ow + ox] = 0xff000000 | (r << 16) | (g << 8) | bl;
            }
        }
        Bitmap b = Bitmap.createBitmap(px, ow, oh, Bitmap.Config.ARGB_8888);
        if (rotation % 360 == 0) return b;
        Matrix m = new Matrix();
        m.postRotate(rotation);
        Bitmap r = Bitmap.createBitmap(b, 0, 0, ow, oh, m, true);
        if (r != b) b.recycle();
        return r;
    }

    @Override
    public void close() {
        try {
            codec.stop();
        } catch (RuntimeException ignored) {
        }
        codec.release();
        src.close();
    }
}
