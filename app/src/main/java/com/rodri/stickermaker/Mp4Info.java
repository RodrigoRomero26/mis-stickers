package com.rodri.stickermaker;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;

/** Describe la estructura de un MP4 (cajas de primer nivel) para diagnosticar archivos que Android no abre. */
final class Mp4Info {
    private Mp4Info() {}

    static String describe(File f) {
        StringBuilder sb = new StringBuilder();
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long len = raf.length();
            sb.append(len / 1024).append(" KB: ");
            long pos = 0;
            int count = 0;
            byte[] h = new byte[16];
            while (pos + 8 <= len && count < 12) {
                raf.seek(pos);
                raf.readFully(h, 0, 8);
                long size = ((h[0] & 0xffL) << 24) | ((h[1] & 0xffL) << 16) | ((h[2] & 0xffL) << 8) | (h[3] & 0xffL);
                String type = new String(h, 4, 4, StandardCharsets.ISO_8859_1);
                if (!type.matches("[A-Za-z0-9 ]{4}")) {
                    sb.append("[datos no reconocidos]");
                    break;
                }
                int header = 8;
                if (size == 1) {
                    raf.readFully(h, 8, 8);
                    size = 0;
                    for (int i = 8; i < 16; i++) size = (size << 8) | (h[i] & 0xff);
                    header = 16;
                } else if (size == 0) {
                    size = len - pos;
                }
                if (count > 0) sb.append(' ');
                sb.append(type.trim());
                if (type.equals("ftyp") && size >= 12) {
                    byte[] brand = new byte[4];
                    raf.seek(pos + header);
                    raf.readFully(brand);
                    sb.append('(').append(new String(brand, StandardCharsets.ISO_8859_1).trim()).append(')');
                }
                if (size < header) {
                    sb.append("[tamaño inválido]");
                    break;
                }
                if (pos + size > len) {
                    sb.append("[cortado: faltan ").append((pos + size - len) / 1024).append(" KB]");
                    break;
                }
                pos += size;
                count++;
            }
        } catch (IOException e) {
            sb.append("no se pudo leer");
        }
        return sb.toString();
    }
}
