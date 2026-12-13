package com.rodri.stickermaker;

/**
 * Cálculos del sticker animado que no dependen de Android: qué cuadros conservar, cuánto dura
 * cada uno y qué zona cambió respecto del anterior. Java puro: se puede probar fuera del teléfono.
 */
final class AnimPlan {
    private AnimPlan() {}

    /** Índices a conservar de n cuadros para quedarse con una fracción ratio (repartidos parejo). */
    static int[] select(int n, double ratio) {
        if (ratio >= 0.999) {
            int[] all = new int[n];
            for (int i = 0; i < n; i++) all[i] = i;
            return all;
        }
        int keep = Math.max(2, (int) Math.round(n * ratio));
        int[] out = new int[keep];
        for (int k = 0; k < keep; k++) out[k] = (int) Math.floor((double) k * n / keep);
        return out;
    }

    /**
     * Duración (ms) de cada cuadro conservado: hasta el siguiente conservado. Redondea sobre el tiempo
     * acumulado para que la suma dé exacto y el sticker no se adelante ni se atrase.
     */
    static int[] durations(int[] kept, int n, double fps) {
        int[] d = new int[kept.length];
        for (int k = 0; k < kept.length; k++) {
            int next = k + 1 < kept.length ? kept[k + 1] : n;
            long a = Math.round(kept[k] * 1000.0 / fps);
            long b = Math.round(next * 1000.0 / fps);
            d[k] = (int) Math.max(8, b - a);
        }
        return d;
    }

    /**
     * Rectángulo que cambió entre cur y ref (píxeles RGBA en bytes, size x size). Una diferencia de
     * hasta threshold por canal cuenta como igual (ruido de compresión). Devuelve {x, y, w, h} con x e y
     * pares (lo exige WebP), o null si no cambió nada.
     */
    static int[] changedRect(byte[] cur, byte[] ref, int size, int threshold) {
        int minX = size, minY = size, maxX = -1, maxY = -1;
        int stride = size * 4;
        for (int y = 0; y < size; y++) {
            int row = y * stride;
            int first = -1, last = -1;
            for (int x = 0; x < size; x++) {
                int o = row + x * 4;
                if (Math.abs((cur[o] & 0xff) - (ref[o] & 0xff)) > threshold
                        || Math.abs((cur[o + 1] & 0xff) - (ref[o + 1] & 0xff)) > threshold
                        || Math.abs((cur[o + 2] & 0xff) - (ref[o + 2] & 0xff)) > threshold
                        || Math.abs((cur[o + 3] & 0xff) - (ref[o + 3] & 0xff)) > threshold) {
                    if (first < 0) first = x;
                    last = x;
                }
            }
            if (first >= 0) {
                if (first < minX) minX = first;
                if (last > maxX) maxX = last;
                if (y < minY) minY = y;
                maxY = y;
            }
        }
        if (maxX < 0) return null;
        minX &= ~1;
        minY &= ~1;
        return new int[]{minX, minY, maxX - minX + 1, maxY - minY + 1};
    }

    /** Copia el rectángulo r de src a dst (mismo tamaño de lienzo). */
    static void copyRect(byte[] src, byte[] dst, int size, int[] r) {
        int stride = size * 4;
        for (int y = r[1]; y < r[1] + r[3]; y++) {
            System.arraycopy(src, y * stride + r[0] * 4, dst, y * stride + r[0] * 4, r[2] * 4);
        }
    }
}
