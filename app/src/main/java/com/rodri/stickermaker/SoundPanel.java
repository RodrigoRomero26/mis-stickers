package com.rodri.stickermaker;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.SeekBar;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * Sección "Sonido" del editor: sin sonido, audio del video, un archivo de audio o tu voz.
 * WhatsApp reproduce el sonido cuando alguien toca el sticker (WhatsApp 2.26.48.10 o superior).
 */
final class SoundPanel {
    static final int REQ_AUDIO = 41;
    static final int REQ_MIC = 42;

    /** Tramo del video que usa el sticker (para "audio del video"). */
    interface VideoRange {
        int startMs();
        int lenMs();
    }

    /** Lo que hay que armar, tomado de la pantalla en el hilo principal. */
    static final class Spec {
        Uri uri;
        int startMs, lenMs;
    }

    private static final int NONE = 1, VIDEO = 2, FILE = 3, MIC = 4;

    private final Activity a;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LinearLayout root;
    private final RadioGroup modes;
    private final RadioButton videoRb;
    private final LinearLayout fileBox, micBox;
    private final TextView fileTv, fileStartTv, fileLenTv, micTv, info;
    private final SeekBar fileStartSb, fileLenSb;
    private final Button micBtn, testBtn;

    private Uri videoUri;
    private VideoRange range;
    private Uri audioUri;
    private int audioDurMs;
    private File recFile;
    private int recMs;
    private MediaRecorder recorder;
    private long recStart;
    private MediaPlayer player;
    private boolean testing;
    private boolean userChose;   // el usuario tocó una opción de sonido a mano
    private boolean autoChecking;

    SoundPanel(Activity activity) {
        a = activity;
        root = new LinearLayout(a);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(a, 12);
        root.setPadding(pad, pad / 2, pad, pad);
        root.setBackground(Ui.rounded(a, 0xFFEFF3F1));

        root.addView(Ui.text(a, "🔊 Sonido (opcional)", 16, true));
        info = Ui.text(a, "Suena cuando tocan el sticker. Necesita WhatsApp 2.26.48.10 o superior.", 12, false);
        info.setAlpha(0.7f);
        root.addView(info);

        modes = new RadioGroup(a);
        modes.addView(radio("Sin sonido", NONE));
        videoRb = radio("Audio del video", VIDEO);
        videoRb.setVisibility(View.GONE);
        modes.addView(videoRb);
        modes.addView(radio("Un archivo de audio", FILE));
        modes.addView(radio("Grabar mi voz", MIC));
        modes.check(NONE);
        modes.setOnCheckedChangeListener((g, id) -> {
            if (!autoChecking) userChose = true;
            refresh();
        });
        root.addView(modes);

        fileBox = new LinearLayout(a);
        fileBox.setOrientation(LinearLayout.VERTICAL);
        fileBox.addView(Ui.button(a, "🎵  Elegir audio", v -> pickAudio()));
        fileTv = Ui.text(a, "Ningún audio elegido", 13, false);
        fileStartTv = Ui.text(a, "", 13, false);
        fileStartSb = new SeekBar(a);
        fileLenTv = Ui.text(a, "", 13, false);
        fileLenSb = new SeekBar(a);
        fileLenSb.setMax(95); // 0,3 s .. 9,8 s en décimas
        fileLenSb.setProgress(47);
        fileBox.addView(fileTv);
        fileBox.addView(fileStartTv);
        fileBox.addView(fileStartSb);
        fileBox.addView(fileLenTv);
        fileBox.addView(fileLenSb);
        fileLenSb.setOnSeekBarChangeListener(Ui.onSeek(this::updateFileLabels, null));
        fileStartSb.setOnSeekBarChangeListener(Ui.onSeek(this::updateFileLabels, null));
        root.addView(fileBox);

        micBox = new LinearLayout(a);
        micBox.setOrientation(LinearLayout.VERTICAL);
        micBtn = Ui.button(a, "⏺  Grabar (máx. 10 s)", v -> toggleRecording());
        micTv = Ui.text(a, "", 13, false);
        micBox.addView(micBtn);
        micBox.addView(micTv);
        root.addView(micBox);

        testBtn = Ui.button(a, "▶  Probar sonido", v -> test());
        root.addView(testBtn);
        refresh();
    }

    View view() {
        return root;
    }

    private RadioButton radio(String text, int id) {
        RadioButton rb = new RadioButton(a);
        rb.setText(text);
        rb.setId(id);
        return rb;
    }

    /** Llamar desde un hilo de fondo cuando se sabe qué video es; muestra "Audio del video" si tiene sonido. */
    void setVideo(Uri uri, VideoRange r) {
        boolean has = AudioMaker.hasAudio(a, uri);
        main.post(() -> {
            videoUri = uri;
            range = r;
            videoRb.setVisibility(has ? View.VISIBLE : View.GONE);
            autoChecking = true;
            if (has && !userChose) modes.check(VIDEO); // video con sonido: usar su audio por defecto
            if (!has && modes.getCheckedRadioButtonId() == VIDEO) modes.check(NONE);
            autoChecking = false;
        });
    }

    private int mode() {
        return modes.getCheckedRadioButtonId();
    }

    private void refresh() {
        fileBox.setVisibility(mode() == FILE ? View.VISIBLE : View.GONE);
        micBox.setVisibility(mode() == MIC ? View.VISIBLE : View.GONE);
        testBtn.setVisibility(mode() == NONE ? View.GONE : View.VISIBLE);
        updateFileLabels();
        if (mode() == MIC && recFile == null) micTv.setText("Tocá Grabar y hablá cerca del micrófono.");
    }

    // ---------- archivo ----------

    private void pickAudio() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("audio/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"audio/*", "video/*"});
        a.startActivityForResult(i, REQ_AUDIO);
    }

    /** Devuelve true si el resultado era para este panel. */
    boolean onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQ_AUDIO) return false;
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) return true;
        Uri u = data.getData();
        fileTv.setText("Leyendo el audio…");
        new Thread(() -> {
            int d = AudioMaker.durationMs(a, u);
            main.post(() -> {
                if (d <= 0) {
                    fileTv.setText("No pude leer ese audio. Probá con otro archivo.");
                    return;
                }
                audioUri = u;
                audioDurMs = d;
                fileTv.setText("Audio de " + Ui.secs(d));
                fileStartSb.setProgress(0);
                updateFileLabels();
            });
        }).start();
        return true;
    }

    private int fileLenMs() {
        int len = (fileLenSb.getProgress() + 3) * 100;
        return audioDurMs > 0 ? Math.min(len, audioDurMs) : len;
    }

    private void updateFileLabels() {
        if (audioDurMs > 0) {
            fileStartSb.setMax(Math.max(0, (audioDurMs - fileLenMs()) / 100));
        }
        fileStartTv.setText("Empieza en: " + Ui.secs(fileStartSb.getProgress() * 100));
        fileLenTv.setText("Duración: " + Ui.secs(fileLenMs()) + " (máx. 9,8 s)");
    }

    // ---------- micrófono ----------

    private void toggleRecording() {
        if (recorder != null) {
            stopRecording();
            return;
        }
        if (a.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            a.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            return;
        }
        startRecording();
    }

    boolean onPermissionResult(int requestCode, int[] results) {
        if (requestCode != REQ_MIC) return false;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) startRecording();
        else micTv.setText("Sin permiso de micrófono no se puede grabar.");
        return true;
    }

    private void startRecording() {
        try {
            File f = new File(a.getCacheDir(), "voz.m4a");
            //noinspection ResultOfMethodCallIgnored
            f.delete();
            MediaRecorder r = new MediaRecorder();
            r.setAudioSource(MediaRecorder.AudioSource.MIC);
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            r.setAudioChannels(1);
            r.setAudioSamplingRate(48000);
            r.setAudioEncodingBitRate(96000);
            r.setMaxDuration(AudioMaker.MAX_MS);
            r.setOutputFile(f.getAbsolutePath());
            r.setOnInfoListener((mr, what, extra) -> {
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) stopRecording();
            });
            r.prepare();
            r.start();
            recorder = r;
            recFile = f;
            recStart = System.currentTimeMillis();
            micBtn.setText("⏹  Detener");
            micTv.setText("Grabando…");
            tick();
        } catch (IOException | RuntimeException e) {
            recorder = null;
            micTv.setText("No se pudo grabar: " + e.getMessage());
        }
    }

    private void tick() {
        if (recorder == null) return;
        micTv.setText("Grabando… " + Ui.secs((int) (System.currentTimeMillis() - recStart)));
        main.postDelayed(this::tick, 200);
    }

    private void stopRecording() {
        if (recorder == null) return;
        try {
            recorder.stop();
            recMs = (int) Math.min(AudioMaker.MAX_MS, System.currentTimeMillis() - recStart);
            micTv.setText("Grabación de " + Ui.secs(recMs) + ". Tocá Grabar para repetirla.");
        } catch (RuntimeException e) {
            recFile = null;
            micTv.setText("La grabación fue muy corta. Probá de nuevo.");
        }
        recorder.release();
        recorder = null;
        micBtn.setText("⏺  Grabar (máx. 10 s)");
    }

    // ---------- armado ----------

    /** Lee la pantalla (hilo principal). Devuelve null si no hay sonido; lanza si falta algo. */
    Spec spec() throws IOException {
        Spec s = new Spec();
        switch (mode()) {
            case VIDEO:
                if (videoUri == null || range == null) throw new IOException("El video todavía se está cargando");
                s.uri = videoUri;
                s.startMs = range.startMs();
                s.lenMs = Math.min(AudioMaker.MAX_MS, range.lenMs());
                return s;
            case FILE:
                if (audioUri == null) throw new IOException("Elegí un archivo de audio o desactivá el sonido");
                s.uri = audioUri;
                s.startMs = fileStartSb.getProgress() * 100;
                s.lenMs = fileLenMs();
                return s;
            case MIC:
                if (recorder != null) stopRecording();
                if (recFile == null || !recFile.isFile()) throw new IOException("Grabá tu voz o desactivá el sonido");
                s.uri = Uri.fromFile(recFile);
                s.startMs = 0;
                s.lenMs = Math.max(300, recMs);
                return s;
            default:
                return null;
        }
    }

    private void test() {
        if (testing) return;
        final Spec s;
        try {
            s = spec();
        } catch (IOException e) {
            Ui.toast(a, e.getMessage());
            return;
        }
        if (s == null) return;
        testing = true;
        testBtn.setText("Preparando…");
        new Thread(() -> {
            try {
                AudioMaker.Result r = AudioMaker.make(a, s.uri, s.startMs, s.lenMs, a.getCacheDir());
                File f = new File(a.getCacheDir(), "prueba" + r.ext);
                try (FileOutputStream out = new FileOutputStream(f)) {
                    out.write(r.data);
                }
                main.post(() -> play(f, r));
            } catch (Exception e) {
                main.post(() -> {
                    testing = false;
                    testBtn.setText("▶  Probar sonido");
                    Ui.toast(a, "No se pudo preparar el sonido: " + e.getMessage());
                });
            }
        }).start();
    }

    private void play(File f, AudioMaker.Result r) {
        stopPlayer();
        try {
            player = new MediaPlayer();
            player.setDataSource(f.getAbsolutePath());
            player.setOnCompletionListener(mp -> stopPlayer());
            player.prepare();
            player.start();
            info.setText("Sonido listo: " + (r.data.length / 1000) + " KB en formato " + r.ext.substring(1).toUpperCase(java.util.Locale.ROOT)
                    + ". Necesita WhatsApp 2.26.48.10 o superior.");
        } catch (IOException | RuntimeException e) {
            Ui.toast(a, "No se pudo reproducir: " + e.getMessage());
            stopPlayer();
        }
        testing = false;
        testBtn.setText("▶  Probar sonido");
    }

    private void stopPlayer() {
        if (player != null) {
            try {
                player.release();
            } catch (RuntimeException ignored) {
            }
            player = null;
        }
    }

    void release() {
        if (recorder != null) {
            try {
                recorder.stop();
            } catch (RuntimeException ignored) {
            }
            recorder.release();
            recorder = null;
        }
        stopPlayer();
        main.removeCallbacksAndMessages(null);
    }
}
