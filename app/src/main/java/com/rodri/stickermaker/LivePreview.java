package com.rodri.stickermaker;

import android.content.Context;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.view.Surface;
import android.view.TextureView;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Reproduce en vivo y en loop un tramo del video, sin comprimir: el decodificador del celular dibuja
 * directo en un TextureView y el sonido sale por AudioTrack. Sirve para revisar el corte al instante.
 * Funciona con el lector de Android y, si no puede, con el lector propio (archivos de X).
 */
final class LivePreview {
    interface Callback {
        void onVideoSize(int width, int height);
        void onError(String msg);
    }

    private final Context ctx;
    private final TextureView view;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile Thread thread;
    private volatile boolean stopFlag;

    LivePreview(Context ctx, TextureView view) {
        this.ctx = ctx.getApplicationContext();
        this.view = view;
    }

    /** Ajusta cómo se ve el video en el cuadrado: entero (fit) o recortado (fill). */
    static void applyTransform(TextureView v, int vw, int vh, boolean fill) {
        if (vw <= 0 || vh <= 0 || v.getWidth() == 0) return;
        float a = (float) vw / vh;
        float sx, sy;
        if (fill) {
            sx = a > 1 ? a : 1;
            sy = a > 1 ? 1 : 1 / a;
        } else {
            sx = a > 1 ? 1 : a;
            sy = a > 1 ? 1 / a : 1;
        }
        Matrix m = new Matrix();
        m.setScale(sx, sy, v.getWidth() / 2f, v.getHeight() / 2f);
        v.setTransform(m);
    }

    boolean isPlaying() {
        return thread != null;
    }

    void stop() {
        stopFlag = true;
        Thread t = thread;
        thread = null;
        if (t != null) {
            t.interrupt();
            try {
                t.join(800);
            } catch (InterruptedException ignored) {
            }
        }
    }

    /** pcm: sonido mono 48 kHz del tramo (o null para mudo). */
    void play(Uri uri, int startMs, int endMs, short[] pcm, Callback cb) {
        stop();
        SurfaceTexture st = view.getSurfaceTexture();
        if (st == null) return;
        stopFlag = false;
        Thread t = new Thread(() -> run(uri, startMs * 1000L, endMs * 1000L, pcm, new Surface(st), cb), "preview");
        thread = t;
        t.start();
    }

    // ---------- reproducción ----------

    private interface Samples {
        void seek(long us);
        int read(ByteBuffer b) throws IOException;
        long time();
        void advance();
        void close();
    }

    private void run(Uri uri, long startUs, long endUs, short[] pcm, Surface surface, Callback cb) {
        MediaCodec codec = null;
        AudioTrack track = null;
        Samples src = null;
        try {
            final MediaFormat format;
            // 1) Lector de Android
            final MediaExtractor ex = new MediaExtractor();
            int vt = -1;
            try (ParcelFileDescriptor pfd = CodecFrameReader.openFd(ctx, uri)) {
                ex.setDataSource(pfd.getFileDescriptor());
                for (int i = 0; i < ex.getTrackCount(); i++) {
                    String mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                    if (mime != null && mime.startsWith("video/")) {
                        vt = i;
                        break;
                    }
                }
            } catch (IOException | RuntimeException ignored) {
            }
            if (vt >= 0) {
                ex.selectTrack(vt);
                format = ex.getTrackFormat(vt);
                src = new Samples() {
                    public void seek(long us) { ex.seekTo(us, MediaExtractor.SEEK_TO_PREVIOUS_SYNC); }
                    public int read(ByteBuffer b) { return ex.readSampleData(b, 0); }
                    public long time() { return ex.getSampleTime(); }
                    public void advance() { ex.advance(); }
                    public void close() { ex.release(); }
                };
            } else {
                ex.release();
                // 2) Lector propio (MP4/H.264 que Android no reconoce)
                final ParcelFileDescriptor.AutoCloseInputStream in =
                        new ParcelFileDescriptor.AutoCloseInputStream(CodecFrameReader.openFd(ctx, uri));
                final Mp4Demuxer d = Mp4Demuxer.parse(in.getChannel());
                format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, d.width, d.height);
                format.setByteBuffer("csd-0", ByteBuffer.wrap(d.csd(d.sps)));
                format.setByteBuffer("csd-1", ByteBuffer.wrap(d.csd(d.pps)));
                int max = 0;
                for (int sz : d.sizes) max = Math.max(max, sz);
                format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, max + 1024);
                src = new Samples() {
                    int i = 0;
                    public void seek(long us) { i = d.syncBefore(us); }
                    public int read(ByteBuffer b) throws IOException {
                        if (i >= d.sampleCount()) return -1;
                        byte[] s = d.sampleAnnexB(i);
                        b.clear();
                        b.put(s);
                        return s.length;
                    }
                    public long time() { return i < d.sampleCount() ? d.ptsUs[i] : -1; }
                    public void advance() { i++; }
                    public void close() {
                        try {
                            in.close();
                        } catch (IOException ignored) {
                        }
                    }
                };
            }

            int w = format.getInteger(MediaFormat.KEY_WIDTH), h = format.getInteger(MediaFormat.KEY_HEIGHT);
            int rot = format.containsKey(MediaFormat.KEY_ROTATION) ? format.getInteger(MediaFormat.KEY_ROTATION) : 0;
            final int vw = rot % 180 == 0 ? w : h, vh = rot % 180 == 0 ? h : w;
            main.post(() -> cb.onVideoSize(vw, vh));

            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
            codec.configure(format, surface, null, 0);
            codec.start();

            if (pcm != null && pcm.length > 0) {
                track = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(AudioMaker.RATE)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .setBufferSizeInBytes(pcm.length * 2)
                        .build();
                track.write(pcm, 0, pcm.length);
            }

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (!stopFlag) {
                // Una vuelta del loop: desde el cuadro clave anterior al inicio hasta el fin del tramo
                src.seek(startUs);
                codec.flush();
                boolean inputDone = false;
                long clockStart = -1;
                while (!stopFlag) {
                    if (!inputDone) {
                        int ib = codec.dequeueInputBuffer(5_000);
                        if (ib >= 0) {
                            ByteBuffer buf = codec.getInputBuffer(ib);
                            int size = buf == null ? -1 : src.read(buf);
                            long t = src.time();
                            if (size < 0 || t > endUs + 500_000) {
                                codec.queueInputBuffer(ib, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                codec.queueInputBuffer(ib, 0, size, Math.max(0, t), 0);
                                src.advance();
                            }
                        }
                    }
                    int ob = codec.dequeueOutputBuffer(info, 5_000);
                    if (ob < 0) continue;
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    long pts = info.presentationTimeUs;
                    if (pts < startUs || info.size == 0) {
                        codec.releaseOutputBuffer(ob, false);
                    } else if (pts >= endUs) {
                        codec.releaseOutputBuffer(ob, false);
                        break;
                    } else {
                        if (clockStart < 0) { // primer cuadro del tramo: arranca el reloj y el sonido
                            clockStart = System.nanoTime();
                            if (track != null) {
                                try {
                                    track.stop();
                                    track.reloadStaticData();
                                    track.play();
                                } catch (IllegalStateException ignored) {
                                }
                            }
                        }
                        long due = clockStart + (pts - startUs) * 1000;
                        long wait = due - System.nanoTime();
                        if (wait > 0) Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000));
                        codec.releaseOutputBuffer(ob, true);
                    }
                    if (eos) break;
                }
                // completar la duración del tramo antes de repetir (por si el video termina antes)
                if (clockStart > 0) {
                    long rest = clockStart + (endUs - startUs) * 1000 - System.nanoTime();
                    if (rest > 0) Thread.sleep(rest / 1_000_000);
                }
            }
        } catch (InterruptedException ignored) {
            // detenido
        } catch (Exception e) {
            if (!stopFlag) main.post(() -> cb.onError(e.getMessage() == null ? e.toString() : e.getMessage()));
        } finally {
            if (track != null) {
                try {
                    track.stop();
                } catch (IllegalStateException ignored) {
                }
                track.release();
            }
            if (codec != null) {
                try {
                    codec.stop();
                } catch (RuntimeException ignored) {
                }
                codec.release();
            }
            if (src != null) src.close();
            surface.release();
            if (thread == Thread.currentThread()) thread = null;
        }
    }
}
