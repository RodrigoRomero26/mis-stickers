package com.rodri.stickermaker;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Arma un archivo Ogg Opus siguiendo RFC 7845 al pie de la letra, a partir de paquetes Opus crudos.
 * El muxer OGG de Android pone en cada página la posición del INICIO del paquete (no del final)
 * y no marca la última página como fin de stream; los lectores estrictos (como el de WhatsApp)
 * rechazan esos archivos. Java puro: se puede probar fuera del teléfono.
 */
final class OggOpusWriter {
    private static final int SERIAL = 0x4d53544b; // "MSTK"
    private static final int MAX_PACKETS_PER_PAGE = 50; // ~1 s con paquetes de 20 ms

    private OggOpusWriter() {}

    /**
     * @param packets     paquetes Opus en orden
     * @param preSkip     muestras (a 48 kHz) a descartar al inicio (retardo del codificador)
     * @param realSamples muestras de audio real (sin el pre-skip); recorta el relleno del final
     */
    static byte[] write(List<byte[]> packets, int preSkip, long realSamples, String vendor) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int seq = 0;

        // Página 0: OpusHead (comienzo de stream)
        byte[] head = new byte[19];
        System.arraycopy("OpusHead".getBytes(StandardCharsets.US_ASCII), 0, head, 0, 8);
        head[8] = 1;                       // versión
        head[9] = 1;                       // canales (mono)
        head[10] = (byte) (preSkip & 0xff);
        head[11] = (byte) ((preSkip >> 8) & 0xff);
        int rate = 48000;                  // frecuencia original (informativa)
        head[12] = (byte) rate;
        head[13] = (byte) (rate >> 8);
        head[14] = (byte) (rate >> 16);
        head[15] = (byte) (rate >> 24);
        head[16] = 0;                      // ganancia
        head[17] = 0;
        head[18] = 0;                      // mapeo de canales 0
        page(out, new byte[][]{head}, 0, 0, 0x02, seq++);

        // Página 1: OpusTags
        byte[] v = vendor.getBytes(StandardCharsets.UTF_8);
        byte[] tags = new byte[8 + 4 + v.length + 4];
        System.arraycopy("OpusTags".getBytes(StandardCharsets.US_ASCII), 0, tags, 0, 8);
        le32(tags, 8, v.length);
        System.arraycopy(v, 0, tags, 12, v.length);
        le32(tags, 12 + v.length, 0);      // sin comentarios
        page(out, new byte[][]{tags}, 1, 0, 0, seq++);

        // Páginas de audio: la posición es la del FINAL del último paquete de la página
        long total = 0;
        long end = preSkip + realSamples;
        int i = 0;
        while (i < packets.size()) {
            int count = 0, segs = 0;
            long pageSamples = 0;
            while (i + count < packets.size() && count < MAX_PACKETS_PER_PAGE) {
                byte[] p = packets.get(i + count);
                int need = p.length / 255 + 1;
                if (segs + need > 255) break;
                segs += need;
                pageSamples += samples(p);
                count++;
            }
            if (count == 0) count = 1; // paquete gigante: no debería pasar con stickers
            byte[][] group = new byte[count][];
            for (int k = 0; k < count; k++) group[k] = packets.get(i + k);
            i += count;
            total += pageSamples;
            boolean last = i >= packets.size();
            long granule = last ? Math.min(total, Math.max(end, 1)) : total;
            page(out, group, -1, granule, last ? 0x04 : 0, seq++);
        }
        return out.toByteArray();
    }

    // ---------- revisar / reparar archivos existentes ----------

    private static final class Parsed {
        final java.util.List<Integer> flags = new java.util.ArrayList<>();
        final java.util.List<Long> granules = new java.util.ArrayList<>();
        final java.util.List<java.util.List<byte[]>> pagePackets = new java.util.ArrayList<>();
    }

    private static Parsed parse(byte[] d) {
        Parsed r = new Parsed();
        int i = 0;
        ByteArrayOutputStream cur = new ByteArrayOutputStream();
        while (i + 27 <= d.length) {
            if (d[i] != 'O' || d[i + 1] != 'g' || d[i + 2] != 'g' || d[i + 3] != 'S') return null;
            int flags = d[i + 5] & 0xff;
            long g = 0;
            for (int k = 7; k >= 0; k--) g = (g << 8) | (d[i + 6 + k] & 0xff);
            int ns = d[i + 26] & 0xff;
            int p = i + 27 + ns;
            if (p > d.length) return null;
            java.util.List<byte[]> pk = new java.util.ArrayList<>();
            for (int s = 0; s < ns; s++) {
                int len = d[i + 27 + s] & 0xff;
                if (p + len > d.length) return null;
                cur.write(d, p, len);
                p += len;
                if (len < 255) {
                    pk.add(cur.toByteArray());
                    cur.reset();
                }
            }
            r.flags.add(flags);
            r.granules.add(g);
            r.pagePackets.add(pk);
            i = p;
        }
        return r.flags.size() >= 3 ? r : null;
    }

    /**
     * ¿Cumple las reglas estrictas? La primera página de audio no puede tener una posición menor que
     * las muestras que contiene (opusfile lo rechaza) y la última debe marcar fin de stream.
     */
    static boolean isStrictValid(byte[] d) {
        Parsed r = parse(d);
        if (r == null) return false;
        long first = 0;
        for (byte[] p : r.pagePackets.get(2)) first += samples(p);
        boolean eos = (r.flags.get(r.flags.size() - 1) & 0x04) != 0;
        return r.granules.get(2) - first >= 0 && eos;
    }

    /** Reempaqueta un .opus mal armado (por ejemplo, por el muxer de Android). Devuelve null si no se puede. */
    static byte[] rewrap(byte[] d) {
        Parsed r = parse(d);
        if (r == null || r.pagePackets.get(0).isEmpty()) return null;
        byte[] head = r.pagePackets.get(0).get(0);
        if (head.length < 19) return null;
        int preSkip = (head[10] & 0xff) | ((head[11] & 0xff) << 8);
        java.util.List<byte[]> packets = new java.util.ArrayList<>();
        long total = 0;
        for (int i = 2; i < r.pagePackets.size(); i++) {
            for (byte[] p : r.pagePackets.get(i)) {
                packets.add(p);
                total += samples(p);
            }
        }
        if (packets.isEmpty()) return null;
        long lastG = r.granules.get(r.granules.size() - 1);
        long real = lastG > preSkip ? Math.min(lastG, total) - preSkip : total - preSkip;
        return write(packets, preSkip, Math.max(1, real), "Mis Stickers");
    }

    /** Muestras (a 48 kHz) que trae un paquete Opus, según su byte TOC (RFC 6716). */
    static int samples(byte[] p) {
        if (p.length == 0) return 0;
        int toc = p[0] & 0xff;
        int config = toc >> 3;
        int frame;
        if (config < 12) frame = new int[]{480, 960, 1920, 2880}[config & 3];      // SILK
        else if (config < 16) frame = (config & 1) == 0 ? 480 : 960;                // híbrido
        else frame = new int[]{120, 240, 480, 960}[config & 3];                     // CELT
        int code = toc & 3;
        int frames = code == 0 ? 1 : code == 3 ? (p.length > 1 ? p[1] & 0x3f : 1) : 2;
        return frame * frames;
    }

    private static void page(ByteArrayOutputStream out, byte[][] packets, int unused, long granule, int flags, int seq) {
        ByteArrayOutputStream lacing = new ByteArrayOutputStream();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (byte[] p : packets) {
            int n = p.length;
            while (n >= 255) {
                lacing.write(255);
                n -= 255;
            }
            lacing.write(n);
            body.write(p, 0, p.length);
        }
        byte[] lac = lacing.toByteArray();
        byte[] h = new byte[27 + lac.length];
        h[0] = 'O';
        h[1] = 'g';
        h[2] = 'g';
        h[3] = 'S';
        h[4] = 0;
        h[5] = (byte) flags;
        for (int k = 0; k < 8; k++) h[6 + k] = (byte) (granule >>> (8 * k));
        le32(h, 14, SERIAL);
        le32(h, 18, seq);
        // CRC (bytes 22..25) en cero para calcularlo
        h[26] = (byte) lac.length;
        System.arraycopy(lac, 0, h, 27, lac.length);
        byte[] b = body.toByteArray();
        int crc = crc(0, h);
        crc = crc(crc, b);
        le32(h, 22, crc);
        out.write(h, 0, h.length);
        out.write(b, 0, b.length);
    }

    private static final int[] TABLE = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            int r = i << 24;
            for (int k = 0; k < 8; k++) r = (r & 0x80000000) != 0 ? (r << 1) ^ 0x04c11db7 : r << 1;
            TABLE[i] = r;
        }
    }

    private static int crc(int crc, byte[] data) {
        for (byte d : data) crc = (crc << 8) ^ TABLE[((crc >>> 24) ^ (d & 0xff)) & 0xff];
        return crc;
    }

    private static void le32(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >> 8);
        b[off + 2] = (byte) (v >> 16);
        b[off + 3] = (byte) (v >> 24);
    }
}
