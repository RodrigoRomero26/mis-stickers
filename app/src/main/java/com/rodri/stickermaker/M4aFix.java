package com.rodri.stickermaker;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Quita las listas de edición (cajas edts) de un MP4/M4A. WhatsApp rechaza los sonidos .m4a que las tienen,
 * y el muxer de Android puede agregarlas. Ajusta tamaños y, si el moov va antes del audio, los offsets.
 * Java puro: se puede probar fuera del teléfono.
 */
final class M4aFix {
    private M4aFix() {}

    static byte[] stripEditLists(byte[] in) {
        ByteBuffer b = ByteBuffer.wrap(in);
        // Ubicar moov y saber si está antes del mdat
        int pos = 0, moovPos = -1, moovSize = 0;
        boolean moovBeforeMdat = false, seenMdat = false;
        while (pos + 8 <= in.length) {
            long size = b.getInt(pos) & 0xffffffffL;
            String type = fourcc(in, pos + 4);
            if (size == 1) size = b.getLong(pos + 8);
            else if (size == 0) size = in.length - pos;
            if (size < 8 || pos + size > in.length) break;
            if (type.equals("mdat")) seenMdat = true;
            if (type.equals("moov")) {
                moovPos = pos;
                moovSize = (int) size;
                moovBeforeMdat = !seenMdat;
            }
            pos += size;
        }
        if (moovPos < 0) return in;

        byte[] newMoov = rewrite(in, moovPos, moovSize, new int[]{0});
        int removed = moovSize - newMoov.length;
        if (removed == 0) return in;
        if (moovBeforeMdat) shiftChunkOffsets(newMoov, -removed);

        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length - removed);
        out.write(in, 0, moovPos);
        out.write(newMoov, 0, newMoov.length);
        out.write(in, moovPos + moovSize, in.length - moovPos - moovSize);
        return out.toByteArray();
    }

    private static final String[] CONTAINERS = {"moov", "trak", "mdia", "minf", "stbl"};

    /** Copia la caja quitando las edts que haya adentro (recursivo en contenedores). */
    private static byte[] rewrite(byte[] in, int start, int size, int[] unused) {
        String type = fourcc(in, start + 4);
        boolean container = false;
        for (String c : CONTAINERS) if (c.equals(type)) container = true;
        if (!container) {
            byte[] copy = new byte[size];
            System.arraycopy(in, start, copy, 0, size);
            return copy;
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream(size);
        int p = start + 8;
        int end = start + size;
        while (p + 8 <= end) {
            int s = ByteBuffer.wrap(in).getInt(p);
            if (s < 8 || p + s > end) { // algo raro: copiar el resto tal cual
                body.write(in, p, end - p);
                p = end;
                break;
            }
            String t = fourcc(in, p + 4);
            if (!t.equals("edts")) {
                byte[] child = rewrite(in, p, s, unused);
                body.write(child, 0, child.length);
            }
            p += s;
        }
        if (p < end) body.write(in, p, end - p);
        byte[] bodyBytes = body.toByteArray();
        ByteBuffer out = ByteBuffer.allocate(8 + bodyBytes.length);
        out.putInt(8 + bodyBytes.length);
        out.put(in, start + 4, 4);
        out.put(bodyBytes);
        return out.array();
    }

    private static void shiftChunkOffsets(byte[] moov, int delta) {
        ByteBuffer b = ByteBuffer.wrap(moov);
        for (int p = 8; p + 8 <= moov.length; p++) {
            String t = fourcc(moov, p + 4);
            if (t.equals("stco")) {
                int n = b.getInt(p + 12);
                for (int i = 0; i < n; i++) b.putInt(p + 16 + 4 * i, b.getInt(p + 16 + 4 * i) + delta);
            } else if (t.equals("co64")) {
                int n = b.getInt(p + 12);
                for (int i = 0; i < n; i++) b.putLong(p + 16 + 8 * i, b.getLong(p + 16 + 8 * i) + delta);
            }
        }
    }

    static boolean hasEditList(byte[] in) {
        for (int p = 0; p + 4 <= in.length; p++) {
            if (in[p] == 'e' && in[p + 1] == 'd' && in[p + 2] == 't' && in[p + 3] == 's' && p >= 4) {
                int size = ByteBuffer.wrap(in).getInt(p - 4);
                if (size >= 8 && size < 4096) return true;
            }
        }
        return false;
    }

    private static String fourcc(byte[] b, int off) {
        return new String(b, off, 4, StandardCharsets.ISO_8859_1);
    }
}
