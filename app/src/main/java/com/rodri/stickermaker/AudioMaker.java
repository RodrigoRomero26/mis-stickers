package com.rodri.stickermaker;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.nio.file.Files;

/**
 * Arma el sonido de un sticker con el formato que pide WhatsApp: mono, volumen nivelado,
 * hasta 10 s y menos de 1 MB, en Opus/Ogg (.opus). Si el celular no puede codificar Opus,
 * usa AAC (.m4a) sin lista de edición.
 */
final class AudioMaker {
    static final int RATE = 48000;
    static final int MAX_MS = 9800;          // margen bajo el límite de 10 s de WhatsApp
    static final int MAX_BYTES = 1_000_000;
    private static final long TIMEOUT_US = 10_000;

    private AudioMaker() {}

    static final class Result {
        final byte[] data;
        final String ext;

        Result(byte[] data, String ext) {
            this.data = data;
            this.ext = ext;
        }
    }

    // ---------- consultas ----------

    static boolean hasAudio(Context c, Uri uri) {
        MediaExtractor ex = new MediaExtractor();
        try (ParcelFileDescriptor pfd = CodecFrameReader.openFd(c, uri)) {
            ex.setDataSource(pfd.getFileDescriptor());
            if (audioTrack(ex) >= 0) return true;
        } catch (IOException | RuntimeException ignored) {
        } finally {
            ex.release();
        }
        try (ParcelFileDescriptor.AutoCloseInputStream in =
                     new ParcelFileDescriptor.AutoCloseInputStream(CodecFrameReader.openFd(c, uri))) {
            Mp4Demuxer.parseAudio(in.getChannel());
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    static int durationMs(Context c, Uri uri) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try (ParcelFileDescriptor pfd = CodecFrameReader.openFd(c, uri)) {
            r.setDataSource(pfd.getFileDescriptor());
            String d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return d == null ? 0 : (int) Long.parseLong(d);
        } catch (IOException | RuntimeException e) {
            return 0;
        } finally {
            try {
                r.release();
            } catch (Exception ignored) {
            }
        }
    }

    // ---------- armado ----------

    static Result make(Context c, Uri uri, int startMs, int lenMs, File work) throws IOException {
        lenMs = Math.max(300, Math.min(MAX_MS, lenMs));
        short[] pcm = decodeMono48k(c, uri, startMs, lenMs);
        if (pcm.length < RATE / 10) throw new IOException("El audio quedó vacío (¿el tramo elegido no tiene sonido?)");
        normalize(pcm);
        fade(pcm);
        try {
            byte[] opus = encode(pcm, true, new File(work, "snd.opus"));
            if (opus.length > 47 && startsWith(opus, 0, "OggS") && startsWith(opus, 28, "OpusHead")
                    && OggOpusWriter.isStrictValid(opus) && opus.length <= MAX_BYTES) {
                return new Result(opus, ".opus");
            }
        } catch (IOException | RuntimeException ignored) {
            // algunos celulares no traen codificador Opus: plan B en AAC
        }
        byte[] m4a = M4aFix.stripEditLists(encode(pcm, false, new File(work, "snd.m4a")));
        if (m4a.length > MAX_BYTES) throw new IOException("El sonido quedó demasiado pesado");
        return new Result(m4a, ".m4a");
    }

    /** Sonido para la vista previa en vivo: mismo tramo y nivelado, pero sin comprimir (rápido). */
    static short[] previewPcm(Context c, Uri uri, int startMs, int lenMs) throws IOException {
        lenMs = Math.max(300, Math.min(MAX_MS, lenMs));
        short[] pcm = decodeMono48k(c, uri, startMs, lenMs);
        if (pcm.length == 0) return null;
        normalize(pcm);
        fade(pcm);
        return pcm;
    }

    // ---------- decodificación a PCM mono 48 kHz ----------

    private interface Feeder {
        int read(ByteBuffer buf) throws IOException;
        long time();
        void advance();
    }

    private static short[] decodeMono48k(Context c, Uri uri, int startMs, int lenMs) throws IOException {
        long startUs = startMs * 1000L, endUs = (startMs + (long) lenMs) * 1000L;
        // 1) lector de Android
        final MediaExtractor ex = new MediaExtractor();
        try {
            try (ParcelFileDescriptor pfd = CodecFrameReader.openFd(c, uri)) {
                ex.setDataSource(pfd.getFileDescriptor());
            }
            int t = audioTrack(ex);
            if (t >= 0) {
                ex.selectTrack(t);
                MediaFormat f = ex.getTrackFormat(t);
                ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
                return decode(f, new Feeder() {
                    public int read(ByteBuffer buf) { return ex.readSampleData(buf, 0); }
                    public long time() { return ex.getSampleTime(); }
                    public void advance() { ex.advance(); }
                }, startUs, endUs);
            }
        } catch (IOException | RuntimeException ignored) {
        } finally {
            ex.release();
        }
        // 2) lector propio (MP4 con AAC que el de Android no reconoce, como algunos de X)
        try (ParcelFileDescriptor.AutoCloseInputStream in =
                     new ParcelFileDescriptor.AutoCloseInputStream(CodecFrameReader.openFd(c, uri))) {
            final Mp4Demuxer d = Mp4Demuxer.parseAudio(in.getChannel());
            MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, d.sampleRate, Math.max(1, d.channels));
            f.setByteBuffer("csd-0", ByteBuffer.wrap(d.audioConfig));
            int first = 0;
            while (first < d.sampleCount() - 1 && d.ptsUs[first] < startUs - 100_000) first++;
            final int from = first;
            return decode(f, new Feeder() {
                int i = from;
                public int read(ByteBuffer buf) throws IOException {
                    if (i >= d.sampleCount()) return -1;
                    byte[] s = d.sampleRaw(i);
                    buf.clear();
                    buf.put(s);
                    return s.length;
                }
                public long time() { return i < d.sampleCount() ? d.ptsUs[i] : -1; }
                public void advance() { i++; }
            }, startUs, endUs);
        } catch (IOException e) {
            throw new IOException("No encontré sonido en ese archivo");
        }
    }

    private static int audioTrack(MediaExtractor ex) {
        for (int i = 0; i < ex.getTrackCount(); i++) {
            String mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) return i;
        }
        return -1;
    }

    private static short[] decode(MediaFormat f, Feeder feeder, long startUs, long endUs) throws IOException {
        MediaCodec codec = MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME));
        int rate = f.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? f.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
        int chans = f.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 1;
        ShortGrow mono = new ShortGrow();
        try {
            codec.configure(f, null, null, 0);
            codec.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inDone = false;
            for (int guard = 0; guard < 200_000; guard++) {
                if (!inDone) {
                    int in = codec.dequeueInputBuffer(TIMEOUT_US);
                    if (in >= 0) {
                        ByteBuffer buf = codec.getInputBuffer(in);
                        int size = buf == null ? -1 : feeder.read(buf);
                        long t = feeder.time();
                        if (size < 0 || t > endUs + 200_000) {
                            codec.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inDone = true;
                        } else {
                            codec.queueInputBuffer(in, 0, size, Math.max(0, t), 0);
                            feeder.advance();
                        }
                    }
                }
                int out = codec.dequeueOutputBuffer(info, TIMEOUT_US);
                if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = codec.getOutputFormat();
                    rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    chans = Math.max(1, of.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
                } else if (out >= 0) {
                    ByteBuffer ob = codec.getOutputBuffer(out);
                    if (ob != null && info.size > 0) {
                        ob.position(info.offset);
                        ob.limit(info.offset + info.size);
                        ShortBuffer sb = ob.order(ByteOrder.nativeOrder()).asShortBuffer();
                        int frames = sb.remaining() / chans;
                        for (int i = 0; i < frames; i++) {
                            long ts = info.presentationTimeUs + i * 1_000_000L / rate;
                            int sum = 0;
                            for (int ch = 0; ch < chans; ch++) sum += sb.get(i * chans + ch);
                            if (ts >= startUs && ts < endUs) mono.add((short) (sum / chans));
                        }
                    }
                    codec.releaseOutputBuffer(out, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                    if (info.presentationTimeUs > endUs + 200_000) break;
                }
            }
        } finally {
            try {
                codec.stop();
            } catch (RuntimeException ignored) {
            }
            codec.release();
        }
        return resample(mono.toArray(), rate, RATE);
    }

    private static short[] resample(short[] in, int from, int to) {
        if (from == to || in.length == 0) return in;
        int n = (int) ((long) in.length * to / from);
        short[] out = new short[n];
        for (int i = 0; i < n; i++) {
            double pos = (double) i * from / to;
            int a = (int) pos;
            int b = Math.min(a + 1, in.length - 1);
            double f = pos - a;
            out[i] = (short) Math.round(in[a] * (1 - f) + in[b] * f);
        }
        return out;
    }

    // ---------- nivelado ----------

    /** Lleva el volumen a un nivel parejo (≈ -16 dBFS RMS) sin pasar el pico de -1 dBFS. */
    private static void normalize(short[] pcm) {
        long sumSq = 0;
        int peak = 1;
        for (short s : pcm) {
            sumSq += (long) s * s;
            peak = Math.max(peak, Math.abs((int) s));
        }
        double rms = Math.sqrt((double) sumSq / pcm.length);
        if (rms < 1) return;
        double gain = Math.min(5200.0 / rms, 29200.0 / peak);
        gain = Math.min(gain, 8.0); // no inflar ruido de fondo
        for (int i = 0; i < pcm.length; i++) {
            int v = (int) Math.round(pcm[i] * gain);
            pcm[i] = (short) Math.max(-32768, Math.min(32767, v));
        }
    }

    private static void fade(short[] pcm) {
        int n = Math.min(RATE / 100, pcm.length / 4); // 10 ms
        for (int i = 0; i < n; i++) {
            double g = (double) i / n;
            pcm[i] = (short) (pcm[i] * g);
            pcm[pcm.length - 1 - i] = (short) (pcm[pcm.length - 1 - i] * g);
        }
    }

    // ---------- codificación ----------

    private static byte[] encode(short[] pcm, boolean opus, File out) throws IOException {
        //noinspection ResultOfMethodCallIgnored
        out.delete();
        String mime = opus ? MediaFormat.MIMETYPE_AUDIO_OPUS : MediaFormat.MIMETYPE_AUDIO_AAC;
        MediaFormat f = MediaFormat.createAudioFormat(mime, RATE, 1);
        f.setInteger(MediaFormat.KEY_BIT_RATE, opus ? 32000 : 64000);
        if (!opus) f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024);
        MediaCodec enc = MediaCodec.createEncoderByType(mime);
        // Opus: los paquetes se empaquetan con OggOpusWriter (el muxer OGG de Android arma archivos
        // que WhatsApp rechaza). AAC: MediaMuxer MP4 y después se quitan las listas de edición.
        MediaMuxer mux = opus ? null : new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        java.util.List<byte[]> packets = new java.util.ArrayList<>();
        int preSkip = 312;
        boolean muxStarted = false;
        try {
            enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            enc.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int pos = 0, track = -1;
            boolean inDone = false, gotFormat = false;
            for (int guard = 0; guard < 200_000; guard++) {
                if (!inDone) {
                    int in = enc.dequeueInputBuffer(TIMEOUT_US);
                    if (in >= 0) {
                        ByteBuffer buf = enc.getInputBuffer(in);
                        buf.clear();
                        int count = Math.min(pcm.length - pos, Math.min(buf.remaining() / 2, 960 * 2));
                        long pts = pos * 1_000_000L / RATE;
                        if (count <= 0) {
                            enc.queueInputBuffer(in, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inDone = true;
                        } else {
                            ByteBuffer bb = buf.order(ByteOrder.nativeOrder());
                            for (int i = 0; i < count; i++) bb.putShort(pcm[pos + i]);
                            enc.queueInputBuffer(in, 0, count * 2, pts, 0);
                            pos += count;
                        }
                    }
                }
                int out2 = enc.dequeueOutputBuffer(info, TIMEOUT_US);
                if (out2 == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = enc.getOutputFormat();
                    gotFormat = true;
                    if (opus) {
                        // csd-1 = retardo del codificador en nanosegundos → pre-skip en muestras a 48 kHz
                        ByteBuffer d = of.getByteBuffer("csd-1");
                        if (d != null && d.remaining() >= 8) {
                            long ns = d.order(ByteOrder.LITTLE_ENDIAN).getLong(d.position());
                            if (ns > 0 && ns < 100_000_000L) preSkip = (int) (ns * RATE / 1_000_000_000L);
                        }
                    } else {
                        track = mux.addTrack(of);
                        mux.start();
                        muxStarted = true;
                    }
                } else if (out2 >= 0) {
                    ByteBuffer ob = enc.getOutputBuffer(out2);
                    boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    if (!config && info.size > 0 && ob != null) {
                        ob.position(info.offset);
                        ob.limit(info.offset + info.size);
                        if (opus) {
                            byte[] p = new byte[info.size];
                            ob.get(p);
                            packets.add(p);
                        } else if (muxStarted) {
                            mux.writeSampleData(track, ob, info);
                        }
                    }
                    enc.releaseOutputBuffer(out2, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
            }
            if (opus) {
                if (packets.isEmpty()) throw new IOException("El codificador no produjo audio");
                return OggOpusWriter.write(packets, preSkip, pcm.length, "Mis Stickers");
            }
            if (!muxStarted) throw new IOException("El codificador no produjo audio");
        } finally {
            try {
                enc.stop();
            } catch (RuntimeException ignored) {
            }
            enc.release();
            if (mux != null) {
                try {
                    if (muxStarted) mux.stop();
                } catch (RuntimeException ignored) {
                }
                mux.release();
            }
        }
        return Files.readAllBytes(out.toPath());
    }

    private static boolean startsWith(byte[] b, int off, String s) {
        if (b.length < off + s.length()) return false;
        for (int i = 0; i < s.length(); i++) if (b[off + i] != s.charAt(i)) return false;
        return true;
    }

    /** Lista creciente de shorts (evita boxing). */
    private static final class ShortGrow {
        short[] a = new short[RATE * 4];
        int n;

        void add(short v) {
            if (n == a.length) a = java.util.Arrays.copyOf(a, a.length * 2);
            a[n++] = v;
        }

        short[] toArray() {
            return java.util.Arrays.copyOf(a, n);
        }
    }
}
