package com.rodri.stickermaker;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Movie;
import android.media.MediaMetadataRetriever;
import android.net.Uri;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;

/** Entrega cuadros de un video o un GIF en un momento dado. No es thread-safe. */
public abstract class FrameSource implements Closeable {
    public abstract int durationMs();

    public abstract Bitmap frameAt(int ms) throws IOException;

    /** Cuadros por segundo del original, o 0 si no se sabe. */
    public float frameRate() {
        return 0;
    }

    public static FrameSource open(Context c, Uri uri, String mime) throws IOException {
        if (mime != null && mime.startsWith("video/")) return new VideoSource(c, uri);
        byte[] data = readAll(c, uri, 60 * 1024 * 1024);
        boolean isGif = data.length > 6 && data[0] == 'G' && data[1] == 'I' && data[2] == 'F';
        if (isGif) return new GifSource(data);
        return new VideoSource(c, uri);
    }

    static byte[] readAll(Context c, Uri uri, int max) throws IOException {
        try (InputStream in = c.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("No se pudo abrir el archivo");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > max) throw new IOException("Archivo demasiado grande");
            }
            return out.toByteArray();
        }
    }

    static final class VideoSource extends FrameSource {
        private final MediaMetadataRetriever r = new MediaMetadataRetriever();
        private final Context context;
        private final Uri uri;
        private final int duration;
        private final int rotation;
        private boolean retrieverOk = true;
        private CodecFrameReader codec; // decodificación propia cuando el lector de Android no puede
        private Mp4Demuxer demux;       // lector propio de MP4/H.264
        private java.io.Closeable demuxFile;

        VideoSource(Context c, Uri uri) throws IOException {
            this.context = c.getApplicationContext();
            this.uri = uri;
            int d = 0, rot = 0;
            StringBuilder errors = new StringBuilder();
            try (android.os.ParcelFileDescriptor pfd = CodecFrameReader.openFd(c, uri)) {
                r.setDataSource(pfd.getFileDescriptor());
                d = parse(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
                rot = parse(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION));
            } catch (IOException | RuntimeException e) {
                retrieverOk = false;
                errors.append(" retriever: ").append(e).append(';');
            }
            // Algunos MP4 no declaran la duración: se calcula recorriendo las muestras
            if (d <= 0) d = CodecFrameReader.scanDurationMs(c, uri, errors);
            if (d <= 0) {
                // El lector de Android no reconoce el archivo (pasa con algunos de X): usar el propio
                android.os.ParcelFileDescriptor.AutoCloseInputStream in = null;
                try {
                    in = new android.os.ParcelFileDescriptor.AutoCloseInputStream(CodecFrameReader.openFd(c, uri));
                    demux = Mp4Demuxer.parse(in.getChannel());
                    demuxFile = in;
                    d = (int) Math.max(1, demux.durationUs / 1000);
                    retrieverOk = false;
                } catch (IOException | RuntimeException e) {
                    errors.append(" lector propio: ").append(e.getMessage()).append(';');
                    demux = null;
                    if (in != null) try {
                        in.close();
                    } catch (IOException ignored) {
                    }
                }
            }
            if (d <= 0) throw new IOException("No pude leer el video" + describe(c, uri) + errors);
            duration = d;
            rotation = rot;
        }

        private static int parse(String s) {
            try {
                return s == null ? 0 : (int) Long.parseLong(s.trim());
            } catch (NumberFormatException e) {
                return 0;
            }
        }

        /** Datos para diagnosticar: tamaño y tipo real del archivo. */
        private static String describe(Context c, Uri uri) {
            if ("file".equals(uri.getScheme()) && uri.getPath() != null) {
                return " (MP4 " + Mp4Info.describe(new java.io.File(uri.getPath())) + ")";
            }
            try (java.io.InputStream in = c.getContentResolver().openInputStream(uri)) {
                if (in == null) return "";
                byte[] head = new byte[12];
                int n = in.read(head);
                long size = n < 0 ? 0 : n;
                byte[] buf = new byte[64 * 1024];
                int k;
                while ((k = in.read(buf)) > 0) size += k;
                String kind = n >= 8 && head[4] == 'f' && head[5] == 't' && head[6] == 'y' && head[7] == 'p' ? "MP4"
                        : (n > 0 && head[0] == '<' ? "HTML/texto" : (n > 0 && head[0] == '{' ? "JSON" : "desconocido"));
                return " (archivo " + kind + " de " + (size / 1024) + " KB)";
            } catch (IOException | RuntimeException e) {
                return "";
            }
        }

        @Override
        public int durationMs() {
            return duration;
        }

        @Override
        public float frameRate() {
            if (demux != null && demux.durationUs > 0) {
                return (float) (demux.sampleCount() * 1_000_000.0 / demux.durationUs);
            }
            if (retrieverOk) {
                try {
                    String c = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT);
                    if (c != null && duration > 0) return Long.parseLong(c.trim()) * 1000f / duration;
                } catch (RuntimeException ignored) {
                }
            }
            return 0;
        }

        @Override
        public Bitmap frameAt(int ms) throws IOException {
            int t = Math.max(0, Math.min(ms, duration - 1));
            if (retrieverOk && codec == null) {
                Bitmap b = null;
                try {
                    b = r.getScaledFrameAtTime(t * 1000L, MediaMetadataRetriever.OPTION_CLOSEST, 1024, 1024);
                } catch (RuntimeException ignored) {
                }
                if (b != null) return b;
                retrieverOk = false; // a partir de acá, decodificar con MediaCodec
            }
            if (codec == null) {
                codec = demux != null ? new CodecFrameReader(demux, demuxFile, rotation)
                        : new CodecFrameReader(context, uri, rotation);
            }
            return codec.frameAt(t);
        }

        @Override
        public void close() {
            if (codec != null) codec.close();
            else if (demuxFile != null) try {
                demuxFile.close();
            } catch (IOException ignored) {
            }
            try {
                r.release();
            } catch (Exception ignored) {
            }
        }
    }

    @SuppressWarnings("deprecation")
    static final class GifSource extends FrameSource {
        private final Movie movie;
        private final int duration;
        private final float scale;

        GifSource(byte[] data) throws IOException {
            movie = Movie.decodeByteArray(data, 0, data.length);
            if (movie == null || movie.width() <= 0) throw new IOException("GIF inválido");
            duration = movie.duration() > 0 ? movie.duration() : 1000;
            int max = Math.max(movie.width(), movie.height());
            scale = max > 1024 ? 1024f / max : 1f;
        }

        @Override
        public int durationMs() {
            return duration;
        }

        @Override
        public Bitmap frameAt(int ms) {
            int w = Math.max(1, Math.round(movie.width() * scale));
            int h = Math.max(1, Math.round(movie.height() * scale));
            Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(b);
            c.scale(scale, scale);
            movie.setTime(movie.duration() > 0 ? ms % movie.duration() : 0);
            movie.draw(c, 0, 0);
            return b;
        }

        @Override
        public void close() {
        }
    }
}
