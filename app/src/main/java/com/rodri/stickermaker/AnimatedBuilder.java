package com.rodri.stickermaker;

import android.graphics.Bitmap;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Genera el sticker animado priorizando la fluidez:
 * - muestrea a los fps del original (máx. 15),
 * - cada cuadro guarda solo la zona que cambió respecto del anterior,
 * - los cuadros repetidos se unen en uno más largo,
 * - para entrar en 500 KB baja primero la calidad y recién después los fps.
 */
public final class AnimatedBuilder {
    public static final int LIMIT = 495 * 1000;
    public static final int MAX_MS = 10_000;
    private static final int MAX_FPS = 15;
    private static final int MIN_FPS = 8;
    private static final int DIFF_THRESHOLD = 10;
    // {fracción de cuadros que se conservan, calidad}
    private static final double[][] ATTEMPTS = {
            {1, 82}, {1, 70}, {1, 58}, {1, 48}, {1, 40}, {1, 33},
            {0.75, 40}, {0.75, 32}, {0.5, 38}, {0.5, 30}, {0.5, 22}, {0.34, 24}, {0.25, 20}};

    public interface Progress {
        void onProgress(String msg);
    }

    private AnimatedBuilder() {}

    /**
     * @param workDir carpeta para los cuadros temporales. Conviene una que Android no limpie sola
     *                (getNoBackupFilesDir), porque la caché se puede borrar en medio del proceso.
     */
    public static byte[] build(FrameSource src, int startMs, int lenMs, StickerRenderer.Options o,
                               File workDir, Progress p) throws IOException {
        lenMs = Math.max(500, Math.min(MAX_MS, lenMs));
        float srcFps = src.frameRate();
        double fps = srcFps > 0 ? Math.max(MIN_FPS, Math.min(MAX_FPS, srcFps)) : MAX_FPS;
        int n = Math.max(2, (int) Math.floor(lenMs * fps / 1000.0));
        while (n * 1000.0 / fps > MAX_MS) n--;

        File dir = new File(workDir, "frames");
        clean(dir);
        if (!dir.mkdirs() && !dir.isDirectory()) throw new IOException("Sin espacio temporal");
        long need = (long) n * 600 * 1024 + 20L * 1024 * 1024; // cuadros comprimidos (estimado) + margen
        if (dir.getUsableSpace() < need) {
            throw new IOException("Falta espacio en el celular: se necesitan unos " + need / (1024 * 1024)
                    + " MB libres. Liberá espacio o hacé un clip más corto.");
        }

        final int size = StickerRenderer.SIZE;
        final int bytes = size * size * 4;
        ByteBuffer buf = ByteBuffer.allocate(bytes);
        try {
            for (int i = 0; i < n; i++) {
                p.onProgress("Sacando cuadros " + (i + 1) + "/" + n);
                Bitmap f = src.frameAt(startMs + (int) Math.round(i * 1000.0 / fps));
                Bitmap c = StickerRenderer.compose(f, o);
                f.recycle();
                buf.clear();
                c.copyPixelsToBuffer(buf);
                c.recycle();
                writeRaw(new File(dir, i + ".raw"), buf.array(), bytes);
            }

            Bitmap work = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            byte[] cur = new byte[bytes];
            byte[] ref = new byte[bytes];
            for (int a = 0; a < ATTEMPTS.length; a++) {
                double ratio = ATTEMPTS[a][0];
                int q = (int) ATTEMPTS[a][1];
                int[] kept = AnimPlan.select(n, ratio);
                int[] durs = AnimPlan.durations(kept, n, fps);
                List<byte[]> frames = new ArrayList<>();
                List<Integer> outDurs = new ArrayList<>();
                List<int[]> rects = new ArrayList<>();
                int total = 0;
                boolean tooBig = false;
                for (int k = 0; k < kept.length; k++) {
                    p.onProgress("Comprimiendo (intento " + (a + 1) + ") " + (k + 1) + "/" + kept.length
                            + " · " + Math.round(fps * kept.length / n) + " fps");
                    readRaw(new File(dir, kept[k] + ".raw"), cur);
                    int[] r = k == 0 ? new int[]{0, 0, size, size} : AnimPlan.changedRect(cur, ref, size, DIFF_THRESHOLD);
                    if (r == null) { // igual al anterior: alargarlo
                        int last = outDurs.size() - 1;
                        outDurs.set(last, outDurs.get(last) + durs[k]);
                        continue;
                    }
                    buf.clear();
                    buf.put(cur);
                    buf.rewind();
                    work.copyPixelsFromBuffer(buf);
                    Bitmap part = (r[2] == size && r[3] == size) ? work : Bitmap.createBitmap(work, r[0], r[1], r[2], r[3]);
                    byte[] w = StickerRenderer.webp(part, q);
                    if (part != work) part.recycle();
                    AnimPlan.copyRect(cur, ref, size, r);
                    total += w.length;
                    if (total > LIMIT) {
                        tooBig = true;
                        break;
                    }
                    frames.add(w);
                    outDurs.add(durs[k]);
                    rects.add(r);
                }
                if (tooBig) continue;
                if (frames.size() == 1) { // WhatsApp necesita al menos 2 cuadros
                    int d = outDurs.get(0);
                    frames.add(frames.get(0));
                    rects.add(rects.get(0));
                    outDurs.set(0, Math.max(8, d / 2));
                    outDurs.add(Math.max(8, d - d / 2));
                }
                byte[] result = WebpAnim.encode(frames, outDurs, rects, size, size);
                if (result.length <= LIMIT) return result;
            }
            throw new IOException("No entra en 500 KB. Probá con un clip más corto.");
        } finally {
            clean(dir);
        }
    }

    /** Guarda el cuadro comprimido rápido (deflate nivel 1): ocupa varias veces menos que crudo. */
    private static void writeRaw(File f, byte[] data, int len) throws IOException {
        java.util.zip.Deflater def = new java.util.zip.Deflater(java.util.zip.Deflater.BEST_SPEED);
        try (java.util.zip.DeflaterOutputStream out = new java.util.zip.DeflaterOutputStream(
                new java.io.BufferedOutputStream(new FileOutputStream(f), 64 * 1024), def, 64 * 1024)) {
            out.write(data, 0, len);
        } finally {
            def.end();
        }
    }

    private static void readRaw(File f, byte[] into) throws IOException {
        if (!f.isFile()) throw new IOException("Se perdió un cuadro temporal (" + f.getName() + "). Probá de nuevo.");
        try (java.util.zip.InflaterInputStream in = new java.util.zip.InflaterInputStream(
                new java.io.BufferedInputStream(new FileInputStream(f), 64 * 1024))) {
            int off = 0, r;
            while (off < into.length && (r = in.read(into, off, into.length - off)) > 0) off += r;
            if (off < into.length) throw new IOException("Cuadro temporal incompleto. Probá de nuevo.");
        }
    }

    private static void clean(File dir) {
        File[] files = dir.listFiles();
        if (files != null) for (File f : files) //noinspection ResultOfMethodCallIgnored
            f.delete();
        //noinspection ResultOfMethodCallIgnored
        dir.delete();
    }
}
