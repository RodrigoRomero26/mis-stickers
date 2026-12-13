package com.rodri.stickermaker;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Revisa los archivos de un pack con las mismas reglas que publica WhatsApp en su app de ejemplo
 * (StickerPackValidator): tamaños, 512x512, cuadros y duración de los animados, ícono y sonidos.
 * Java puro: se puede probar fuera del teléfono.
 */
final class PackChecker {
    private PackChecker() {}

    static final class Item {
        final String file;
        final boolean ok;
        final String detail;

        Item(String file, boolean ok, String detail) {
            this.file = file;
            this.ok = ok;
            this.detail = detail;
        }
    }

    static List<Item> check(File dir, List<String[]> stickers, boolean animated, String trayName) {
        List<Item> out = new ArrayList<>();
        out.add(checkTray(new File(dir, trayName)));
        int n = 0;
        for (String[] s : stickers) {
            n++;
            out.add(checkWebp(new File(dir, s[0]), animated, "Sticker " + n));
            if (s[1] != null && !s[1].isEmpty()) out.add(checkSound(new File(dir, s[1]), "Sonido del sticker " + n));
        }
        return out;
    }

    // ---------- ícono ----------

    static Item checkTray(File f) {
        try {
            byte[] b = Files.readAllBytes(f.toPath());
            if (b.length > 50 * 1024) return new Item("Ícono", false, "pesa " + b.length / 1024 + " KB (máx. 50 KB)");
            if (b.length < 24 || b[1] != 'P' || b[2] != 'N' || b[3] != 'G') return new Item("Ícono", false, "no es PNG");
            int w = ByteBuffer.wrap(b, 16, 4).getInt(), h = ByteBuffer.wrap(b, 20, 4).getInt();
            if (w < 24 || w > 512 || h < 24 || h > 512) return new Item("Ícono", false, w + "x" + h + " (debe estar entre 24 y 512 px)");
            return new Item("Ícono", true, w + "x" + h + ", " + kb(b.length));
        } catch (IOException e) {
            return new Item("Ícono", false, "no se pudo leer (" + e.getMessage() + ")");
        }
    }

    // ---------- WebP ----------

    static Item checkWebp(File f, boolean animated, String label) {
        byte[] b;
        try {
            b = Files.readAllBytes(f.toPath());
        } catch (IOException e) {
            return new Item(label, false, "no se pudo leer");
        }
        long limit = animated ? 500 * 1024 : 100 * 1024;
        if (b.length > limit) return new Item(label, false, "pesa " + kb(b.length) + " (máx. " + limit / 1024 + " KB)");
        if (b.length < 20 || !tag(b, 0).equals("RIFF") || !tag(b, 8).equals("WEBP")) return new Item(label, false, "no es WebP");
        ByteBuffer le = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
        long riffSize = le.getInt(4) & 0xffffffffL;
        if (riffSize + 8 != b.length) return new Item(label, false, "tamaño RIFF incorrecto (" + (riffSize + 8) + " vs " + b.length + ")");
        int w = -1, h = -1, frames = 0, totalMs = 0, minFrame = Integer.MAX_VALUE;
        boolean animFlag = false, sawAnim = false;
        int p = 12;
        while (p + 8 <= b.length) {
            String t = tag(b, p);
            int size = le.getInt(p + 4);
            if (size < 0 || p + 8 + size > b.length) return new Item(label, false, "bloque " + t.trim() + " cortado");
            int d = p + 8;
            switch (t) {
                case "VP8X":
                    animFlag = (b[d] & 0x02) != 0;
                    w = u24(b, d + 4) + 1;
                    h = u24(b, d + 7) + 1;
                    break;
                case "ANIM":
                    sawAnim = true;
                    break;
                case "ANMF": {
                    frames++;
                    int fx = u24(b, d) * 2, fy = u24(b, d + 3) * 2;
                    int fw = u24(b, d + 6) + 1, fh = u24(b, d + 9) + 1, dur = u24(b, d + 12);
                    totalMs += dur;
                    minFrame = Math.min(minFrame, dur);
                    if (fx + fw > w || fy + fh > h) return new Item(label, false, "cuadro " + frames + " más grande que el lienzo");
                    break;
                }
                case "VP8 ":
                    if (w < 0 && size >= 10) {
                        w = (le.getShort(d + 6) & 0x3fff);
                        h = (le.getShort(d + 8) & 0x3fff);
                    }
                    frames = Math.max(frames, 1);
                    break;
                case "VP8L":
                    if (w < 0 && size >= 5) {
                        int bits = le.getInt(d + 1);
                        w = (bits & 0x3fff) + 1;
                        h = ((bits >> 14) & 0x3fff) + 1;
                    }
                    frames = Math.max(frames, 1);
                    break;
                default:
                    break;
            }
            p = d + size + (size & 1);
        }
        if (w != 512 || h != 512) return new Item(label, false, "mide " + w + "x" + h + " (debe ser 512x512)");
        if (animated) {
            if (!animFlag || !sawAnim || frames <= 1) return new Item(label, false, "el pack es animado pero este sticker no se mueve");
            if (minFrame < 8) return new Item(label, false, "tiene un cuadro de " + minFrame + " ms (mín. 8 ms)");
            if (totalMs > 10_000) return new Item(label, false, "dura " + totalMs + " ms (máx. 10 s)");
            return new Item(label, true, frames + " cuadros, " + (totalMs / 100) / 10.0 + " s, " + kb(b.length));
        }
        if (frames > 1 || animFlag) return new Item(label, false, "el pack es estático pero este sticker es animado");
        return new Item(label, true, "512x512, " + kb(b.length));
    }

    // ---------- sonido ----------

    static Item checkSound(File f, String label) {
        String name = f.getName();
        byte[] b;
        try {
            b = Files.readAllBytes(f.toPath());
        } catch (IOException e) {
            return new Item(label, false, "no se pudo leer");
        }
        if (b.length == 0) return new Item(label, false, "está vacío");
        if (b.length > 1_000_000) return new Item(label, false, "pesa " + kb(b.length) + " (máx. 1 MB)");
        if (name.endsWith(".opus")) {
            if (!(b.length >= 47 && tag(b, 0).equals("OggS") && new String(b, 28, 8, StandardCharsets.ISO_8859_1).equals("OpusHead"))) {
                return new Item(label, false, "no es Opus en Ogg");
            }
            if (!OggOpusWriter.isStrictValid(b)) {
                return new Item(label, false, "archivo Opus mal armado (tiempos de la primera página o falta la marca de fin)");
            }
            long ms = oggOpusDurationMs(b);
            if (ms <= 0) return new Item(label, false, "no se puede medir la duración (granule " + lastGranule(b) + ")");
            if (ms > 10_000) return new Item(label, false, "dura " + ms + " ms (máx. 10 s)");
            return new Item(label, true, "Opus, " + (ms / 100) / 10.0 + " s, " + kb(b.length));
        } else if (name.endsWith(".m4a")) {
            if (b.length < 12 || !tag(b, 4).equals("ftyp")) return new Item(label, false, "no es M4A");
            if (M4aFix.hasEditList(b)) return new Item(label, false, "tiene lista de edición (WhatsApp la rechaza)");
            return new Item(label, true, "AAC, " + kb(b.length));
        }
        return new Item(label, false, "extensión no soportada");
    }

    /** Igual que WhatsApp: granule del último bloque Ogg menos el pre-skip de OpusHead, a 48 kHz. */
    static long oggOpusDurationMs(byte[] b) {
        int preSkip = (b[38] & 0xff) | ((b[39] & 0xff) << 8);
        long g = lastGranule(b);
        if (g <= preSkip) return -1;
        return (g - preSkip) * 1000 / 48000;
    }

    private static long lastGranule(byte[] b) {
        for (int i = b.length - 27; i >= 0; i--) {
            if (b[i] == 'O' && b[i + 1] == 'g' && b[i + 2] == 'g' && b[i + 3] == 'S') {
                long g = 0;
                for (int k = 7; k >= 0; k--) g = (g << 8) | (b[i + 6 + k] & 0xff);
                return g;
            }
        }
        return -1;
    }

    private static String tag(byte[] b, int off) {
        return new String(b, off, 4, StandardCharsets.ISO_8859_1);
    }

    private static int u24(byte[] b, int off) {
        return (b[off] & 0xff) | (b[off + 1] & 0xff) << 8 | (b[off + 2] & 0xff) << 16;
    }

    private static String kb(int bytes) {
        return (bytes / 1024) + " KB";
    }
}
