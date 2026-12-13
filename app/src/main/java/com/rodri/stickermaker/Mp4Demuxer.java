package com.rodri.stickermaker;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Lector propio de MP4 (no fragmentado): pista de video H.264 o de audio AAC. Se usa cuando el lector de Android
 * no reconoce la pista de video, como pasa en algunos celulares con los archivos que arma X.
 * Java puro: se puede probar fuera del teléfono.
 */
final class Mp4Demuxer {
    int width, height;
    int nalLengthSize = 4;
    final List<byte[]> sps = new ArrayList<>();
    final List<byte[]> pps = new ArrayList<>();
    // Audio (AAC)
    int sampleRate, channels;
    byte[] audioConfig; // AudioSpecificConfig (csd-0)
    boolean audio;

    long durationUs;
    long[] offsets;
    int[] sizes;
    long[] ptsUs;
    boolean[] sync;

    private final FileChannel ch;

    private Mp4Demuxer(FileChannel ch) {
        this.ch = ch;
    }

    int sampleCount() {
        return sizes.length;
    }

    static Mp4Demuxer parse(FileChannel ch) throws IOException {
        return parse(ch, false);
    }

    static Mp4Demuxer parseAudio(FileChannel ch) throws IOException {
        return parse(ch, true);
    }

    private static Mp4Demuxer parse(FileChannel ch, boolean wantAudio) throws IOException {
        Mp4Demuxer d = new Mp4Demuxer(ch);
        d.audio = wantAudio;
        long len = ch.size();
        long pos = 0;
        byte[] moov = null;
        while (pos + 8 <= len) {
            ByteBuffer h = read(ch, pos, 16 <= len - pos ? 16 : 8);
            long size = h.getInt(0) & 0xffffffffL;
            String type = fourcc(h, 4);
            int hdr = 8;
            if (size == 1) {
                size = h.getLong(8);
                hdr = 16;
            } else if (size == 0) {
                size = len - pos;
            }
            if (size < hdr) throw new IOException("MP4 inválido");
            if (type.equals("moov")) {
                if (size > 32 * 1024 * 1024) throw new IOException("moov demasiado grande");
                moov = read(ch, pos + hdr, (int) (size - hdr)).array();
                break;
            }
            if (type.equals("moof")) throw new IOException("MP4 fragmentado no soportado por el lector propio");
            pos += size;
        }
        if (moov == null) throw new IOException("El MP4 no tiene índice (moov)");

        ByteBuffer m = ByteBuffer.wrap(moov);
        for (Box trak : children(m, 0, moov.length)) {
            if (!trak.type.equals("trak")) continue;
            if (d.tryTrack(m, trak)) return d;
        }
        throw new IOException(wantAudio ? "No hay pista de audio AAC" : "No hay pista de video H.264");
    }

    private boolean tryTrack(ByteBuffer m, Box trak) throws IOException {
        Box mdia = child(m, trak, "mdia");
        if (mdia == null) return false;
        Box hdlr = child(m, mdia, "hdlr");
        if (hdlr == null || !fourcc(m, hdlr.body + 8).equals(audio ? "soun" : "vide")) return false;
        Box mdhd = child(m, mdia, "mdhd");
        Box stbl = child(m, child(m, child(m, mdia, "minf"), "stbl"), null);
        if (mdhd == null || stbl == null) return false;

        int ver = m.get(mdhd.body) & 0xff;
        long timescale = ver == 1 ? u32(m, mdhd.body + 20) : u32(m, mdhd.body + 12);
        if (timescale <= 0) return false;

        Box stsd = child(m, stbl, "stsd");
        if (stsd == null) return false;
        int entry = stsd.body + 8;
        String fmt = fourcc(m, entry + 4);
        int entrySize = m.getInt(entry);
        if (audio) {
            if (!fmt.equals("mp4a")) return false;
            int sver = m.getShort(entry + 16) & 0xffff;
            channels = m.getShort(entry + 24) & 0xffff;
            sampleRate = (int) (u32(m, entry + 32) >>> 16);
            int kids = entry + 36 + (sver == 1 ? 16 : sver == 2 ? 36 : 0);
            Box esds = null;
            for (Box b : children(m, kids, entry + entrySize)) if (b.type.equals("esds")) esds = b;
            if (esds == null) return false;
            audioConfig = parseEsds(m, esds.body + 4, esds.end);
            if (audioConfig == null || audioConfig.length < 2) return false;
            if (sampleRate <= 0) sampleRate = (int) timescale;
        } else {
            if (!fmt.equals("avc1") && !fmt.equals("avc3")) return false;
            width = m.getShort(entry + 32) & 0xffff;
            height = m.getShort(entry + 34) & 0xffff;
            Box avcC = null;
            for (Box b : children(m, entry + 86, entry + entrySize)) if (b.type.equals("avcC")) avcC = b;
            if (avcC == null) return false;
            parseAvcC(m, avcC);
        }

        // Tablas de muestras
        Box stsz = child(m, stbl, "stsz"), stco = child(m, stbl, "stco"), co64 = child(m, stbl, "co64");
        Box stsc = child(m, stbl, "stsc"), stts = child(m, stbl, "stts");
        if (stsz == null || stsc == null || stts == null || (stco == null && co64 == null)) return false;

        int constSize = m.getInt(stsz.body + 4);
        int n = m.getInt(stsz.body + 8);
        if (n <= 0 || n > 200_000) return false;
        sizes = new int[n];
        for (int i = 0; i < n; i++) sizes[i] = constSize != 0 ? constSize : m.getInt(stsz.body + 12 + 4 * i);

        long[] chunks;
        if (stco != null) {
            int c = m.getInt(stco.body + 4);
            chunks = new long[c];
            for (int i = 0; i < c; i++) chunks[i] = u32(m, stco.body + 8 + 4 * i);
        } else {
            int c = m.getInt(co64.body + 4);
            chunks = new long[c];
            for (int i = 0; i < c; i++) chunks[i] = m.getLong(co64.body + 8 + 8 * i);
        }

        offsets = new long[n];
        int runs = m.getInt(stsc.body + 4);
        int sample = 0;
        for (int r = 0; r < runs && sample < n; r++) {
            int first = m.getInt(stsc.body + 8 + 12 * r);
            int per = m.getInt(stsc.body + 8 + 12 * r + 4);
            int next = r + 1 < runs ? m.getInt(stsc.body + 8 + 12 * (r + 1)) : chunks.length + 1;
            for (int c = first; c < next && sample < n; c++) {
                long off = chunks[c - 1];
                for (int k = 0; k < per && sample < n; k++) {
                    offsets[sample] = off;
                    off += sizes[sample];
                    sample++;
                }
            }
        }
        if (sample < n) return false;

        // Tiempos: decodificación (stts) + composición (ctts) - desplazamiento de la lista de edición
        long[] dts = new long[n];
        int ents = m.getInt(stts.body + 4);
        long t = 0;
        int s = 0;
        for (int e = 0; e < ents && s < n; e++) {
            int count = m.getInt(stts.body + 8 + 8 * e);
            long delta = u32(m, stts.body + 8 + 8 * e + 4);
            for (int k = 0; k < count && s < n; k++) {
                dts[s++] = t;
                t += delta;
            }
        }
        long total = t;
        long[] cts = new long[n];
        Box ctts = child(m, stbl, "ctts");
        if (ctts != null) {
            boolean signed = (m.get(ctts.body) & 0xff) == 1;
            int ce = m.getInt(ctts.body + 4);
            s = 0;
            for (int e = 0; e < ce && s < n; e++) {
                int count = m.getInt(ctts.body + 8 + 8 * e);
                long off = signed ? m.getInt(ctts.body + 12 + 8 * e) : u32(m, ctts.body + 12 + 8 * e);
                for (int k = 0; k < count && s < n; k++) cts[s++] = off;
            }
        }
        long mediaStart = 0;
        Box edts = child(m, trak, "edts");
        Box elst = edts == null ? null : child(m, edts, "elst");
        if (elst != null && m.getInt(elst.body + 4) > 0) {
            int ev = m.get(elst.body) & 0xff;
            long mt = ev == 1 ? m.getLong(elst.body + 16) : m.getInt(elst.body + 12);
            if (mt > 0) mediaStart = mt;
        }
        ptsUs = new long[n];
        for (int i = 0; i < n; i++) {
            long p = dts[i] + cts[i] - mediaStart;
            ptsUs[i] = Math.max(0, p) * 1_000_000L / timescale;
        }
        durationUs = Math.max(1, (total - (mediaStart > 0 ? 0 : 0)) * 1_000_000L / timescale);

        sync = new boolean[n];
        Box stss = child(m, stbl, "stss");
        if (stss == null) {
            for (int i = 0; i < n; i++) sync[i] = true;
        } else {
            int c = m.getInt(stss.body + 4);
            for (int i = 0; i < c; i++) {
                int idx = m.getInt(stss.body + 8 + 4 * i) - 1;
                if (idx >= 0 && idx < n) sync[idx] = true;
            }
            sync[0] = true;
        }
        return true;
    }

    private void parseAvcC(ByteBuffer m, Box avcC) {
        int p = avcC.body;
        nalLengthSize = (m.get(p + 4) & 0x03) + 1;
        int nSps = m.get(p + 5) & 0x1f;
        p += 6;
        for (int i = 0; i < nSps; i++) {
            int l = m.getShort(p) & 0xffff;
            sps.add(slice(m, p + 2, l));
            p += 2 + l;
        }
        int nPps = m.get(p) & 0xff;
        p += 1;
        for (int i = 0; i < nPps; i++) {
            int l = m.getShort(p) & 0xffff;
            pps.add(slice(m, p + 2, l));
            p += 2 + l;
        }
    }

    /** Busca el DecoderSpecificInfo (AudioSpecificConfig) dentro del descriptor esds. */
    private static byte[] parseEsds(ByteBuffer m, int p, int end) {
        while (p < end) {
            int tag = m.get(p++) & 0xff;
            int len = 0;
            for (int i = 0; i < 4 && p < end; i++) {
                int b = m.get(p++) & 0xff;
                len = (len << 7) | (b & 0x7f);
                if ((b & 0x80) == 0) break;
            }
            if (tag == 0x03) { // ES_Descriptor
                int flags = m.get(p + 2) & 0xff;
                p += 3;
                if ((flags & 0x80) != 0) p += 2;
                if ((flags & 0x40) != 0) p += 1 + (m.get(p) & 0xff);
                if ((flags & 0x20) != 0) p += 2;
            } else if (tag == 0x04) { // DecoderConfigDescriptor
                p += 13;
            } else if (tag == 0x05) { // DecoderSpecificInfo
                if (len <= 0 || p + len > end) return null;
                return slice(m, p, len);
            } else {
                p += len;
            }
        }
        return null;
    }

    /** Muestra i tal cual está en el archivo (para audio AAC). */
    byte[] sampleRaw(int i) throws IOException {
        return read(ch, offsets[i], sizes[i]).array();
    }

    /** Configuración del decodificador (csd-0 = SPS, csd-1 = PPS) con códigos de inicio. */
    byte[] csd(List<byte[]> nals) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] n : nals) {
            out.write(0);
            out.write(0);
            out.write(0);
            out.write(1);
            out.write(n, 0, n.length);
        }
        return out.toByteArray();
    }

    /** Lee la muestra i y la convierte de "largo + NAL" a formato con códigos de inicio (Annex B). */
    byte[] sampleAnnexB(int i) throws IOException {
        byte[] raw = read(ch, offsets[i], sizes[i]).array();
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length + 16);
        int p = 0;
        while (p + nalLengthSize <= raw.length) {
            int l = 0;
            for (int k = 0; k < nalLengthSize; k++) l = (l << 8) | (raw[p + k] & 0xff);
            p += nalLengthSize;
            if (l <= 0 || p + l > raw.length) break;
            out.write(0);
            out.write(0);
            out.write(0);
            out.write(1);
            out.write(raw, p, l);
            p += l;
        }
        return out.toByteArray();
    }

    /** Índice (en orden de decodificación) del cuadro clave desde el que hay que arrancar para llegar a targetUs. */
    int syncBefore(long targetUs) {
        int best = 0;
        for (int i = 0; i < ptsUs.length; i++) if (sync[i] && ptsUs[i] <= targetUs) best = i;
        return best;
    }

    // ---- utilidades de cajas ----

    private static final class Box {
        final String type;
        final int start, body, end;

        Box(String type, int start, int body, int end) {
            this.type = type;
            this.start = start;
            this.body = body;
            this.end = end;
        }
    }

    private static List<Box> children(ByteBuffer m, int from, int to) {
        List<Box> out = new ArrayList<>();
        int p = from;
        while (p + 8 <= to) {
            long size = m.getInt(p) & 0xffffffffL;
            String type = fourcc(m, p + 4);
            int hdr = 8;
            if (size == 1) {
                size = m.getLong(p + 8);
                hdr = 16;
            } else if (size == 0) {
                size = to - p;
            }
            if (size < hdr || p + size > to) break;
            out.add(new Box(type, p, p + hdr, (int) (p + size)));
            p += size;
        }
        return out;
    }

    /** Hijo con ese tipo; con type null devuelve el propio contenedor (para encadenar con null-safety). */
    private static Box child(ByteBuffer m, Box parent, String type) {
        if (parent == null) return null;
        if (type == null) return parent;
        for (Box b : children(m, parent.body, parent.end)) if (b.type.equals(type)) return b;
        return null;
    }

    private static ByteBuffer read(FileChannel ch, long pos, int len) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(len);
        while (b.hasRemaining()) {
            int r = ch.read(b, pos + b.position());
            if (r < 0) throw new IOException("Archivo cortado");
        }
        b.flip();
        return b;
    }

    private static String fourcc(ByteBuffer b, int off) {
        byte[] t = new byte[4];
        for (int i = 0; i < 4; i++) t[i] = b.get(off + i);
        return new String(t, StandardCharsets.ISO_8859_1);
    }

    private static long u32(ByteBuffer b, int off) {
        return b.getInt(off) & 0xffffffffL;
    }

    private static byte[] slice(ByteBuffer b, int off, int len) {
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) out[i] = b.get(off + i);
        return out;
    }
}
