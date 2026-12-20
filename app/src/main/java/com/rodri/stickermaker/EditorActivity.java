package com.rodri.stickermaker;

import android.app.Activity;
import android.graphics.Bitmap;
import android.icu.text.BreakIterator;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Edita un sticker: encuadre, texto, emoji y (si es animado) tramo del video/GIF. */
public class EditorActivity extends Activity {
    public static final String EXTRA_PACK = "pack";
    public static final String EXTRA_MIME = "mime";
    public static final String EXTRA_FILE = "file";

    /** Abre el editor con un archivo descargado (por ejemplo, desde X) que está en la caché de la app. */
    public static android.content.Intent forFile(android.content.Context c, String packId, java.io.File f, String mime) {
        return new android.content.Intent(c, EditorActivity.class)
                .putExtra(EXTRA_PACK, packId)
                .putExtra(EXTRA_FILE, f.getAbsolutePath())
                .putExtra(EXTRA_MIME, mime);
    }

    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable previewRunnable = this::requestPreview;

    private StickerStore.Pack pack;
    private Uri uri;
    private String mime;
    private boolean animated;

    // Solo se usan desde el hilo de fondo
    private FrameSource source;
    private Bitmap staticSource;

    private int durationMs;
    private volatile int previewToken;
    private boolean busy;

    private ImageView preview;
    private RadioButton fillRb;
    private EditText textEt, emojiEt;
    private CheckBox topCb;
    private TrimBar trim;
    // Reproducción en vivo del tramo (sin comprimir)
    private android.view.TextureView live;
    private ImageView overlay;
    private LivePreview player;
    private Button playBtn;
    private int liveW, liveH;
    private Runnable pendingLive; // reproducción esperando a que la superficie esté lista
    private TextView trimTv, status;
    private Button resultBtn;
    // Resultado ya generado (lo que se ve con "Ver resultado"); Guardar lo reutiliza si no cambió nada
    private byte[] resultData;
    private AudioMaker.Result resultAudio;
    private String resultKey;
    private android.media.MediaPlayer resultPlayer;
    private android.graphics.drawable.AnimatedImageDrawable resultAnim;
    // Vista del cuadro donde corta mientras se arrastra (se procesa solo el último pedido)
    private volatile int scrubMs = -1;
    private final java.util.concurrent.atomic.AtomicBoolean scrubRunning = new java.util.concurrent.atomic.AtomicBoolean();
    private LinearLayout timeBox;
    private Button saveBtn;
    private SoundPanel sound;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        pack = StickerStore.load(this, getIntent().getStringExtra(EXTRA_PACK));
        uri = getIntent().getData();
        String path = getIntent().getStringExtra(EXTRA_FILE);
        if (path != null) {
            java.io.File f = new java.io.File(path);
            // Solo se aceptan archivos propios de la caché de la app
            String p = f.getAbsolutePath();
            boolean own = p.startsWith(getCacheDir().getAbsolutePath() + "/")
                    || p.startsWith(getNoBackupFilesDir().getAbsolutePath() + "/");
            if (own && f.isFile()) {
                uri = Uri.fromFile(f);
            }
        }
        mime = getIntent().getStringExtra(EXTRA_MIME);
        if (pack == null || uri == null) {
            finish();
            return;
        }
        animated = pack.animated;
        setTitle(animated ? "Sticker animado" : "Sticker");
        buildUi();
        status.setText("Cargando…");
        saveBtn.setEnabled(false);
        exec.submit(this::load);
    }

    private void buildUi() {
        LinearLayout col = Ui.column(this);

        android.widget.FrameLayout box = new android.widget.FrameLayout(this);
        box.setBackground(Ui.rounded(this, 0xFFE3E9E6));
        box.setClipToOutline(true);
        preview = new ImageView(this);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        live = new android.view.TextureView(this);
        live.setAlpha(0f); // siempre presente para que su superficie esté lista; se muestra con alpha
        live.setSurfaceTextureListener(new android.view.TextureView.SurfaceTextureListener() {
            public void onSurfaceTextureAvailable(android.graphics.SurfaceTexture st, int w, int h) {
                if (pendingLive != null) {
                    Runnable r = pendingLive;
                    pendingLive = null;
                    r.run();
                }
            }
            public void onSurfaceTextureSizeChanged(android.graphics.SurfaceTexture st, int w, int h) {
                LivePreview.applyTransform(live, liveW, liveH, fillRb.isChecked());
            }
            public boolean onSurfaceTextureDestroyed(android.graphics.SurfaceTexture st) {
                player.stop();
                return true;
            }
            public void onSurfaceTextureUpdated(android.graphics.SurfaceTexture st) {}
        });
        overlay = new ImageView(this);
        overlay.setScaleType(ImageView.ScaleType.FIT_CENTER);
        overlay.setVisibility(android.view.View.GONE);
        android.widget.FrameLayout.LayoutParams fill = new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.MATCH_PARENT);
        box.addView(preview, fill);
        box.addView(live, new android.widget.FrameLayout.LayoutParams(fill));
        box.addView(overlay, new android.widget.FrameLayout.LayoutParams(fill));
        player = new LivePreview(this, live);
        int side = Math.min(getResources().getDisplayMetrics().widthPixels - Ui.dp(this, 32), Ui.dp(this, 320));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(side, side);
        plp.gravity = android.view.Gravity.CENTER_HORIZONTAL;
        col.addView(box, plp);

        status = Ui.text(this, "", 13, false);
        status.setTextColor(Ui.MUTED);
        status.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
        col.addView(status);

        // Tramo (solo animados)
        timeBox = Ui.card(this);
        timeBox.addView(Ui.section(this, "Tramo"));
        trimTv = Ui.text(this, "", 14, false);
        timeBox.addView(trimTv);
        trim = new TrimBar(this);
        timeBox.addView(trim, Ui.wide(this, 8));
        playBtn = Ui.button(this, "▶  Reproducir", v -> {
            if (player.isPlaying()) stopLive();
            else startLive();
        });
        timeBox.addView(playBtn);
        timeBox.setVisibility(animated ? android.view.View.VISIBLE : android.view.View.GONE);
        col.addView(timeBox);

        // Encuadre y texto
        LinearLayout look = Ui.card(this);
        look.addView(Ui.section(this, "Encuadre y texto"));
        RadioGroup rg = new RadioGroup(this);
        rg.setOrientation(RadioGroup.HORIZONTAL);
        RadioButton fitRb = new RadioButton(this);
        fitRb.setText("Entero");
        fitRb.setId(1);
        fillRb = new RadioButton(this);
        fillRb.setText("Recortado");
        fillRb.setId(2);
        rg.addView(fitRb, new RadioGroup.LayoutParams(0, RadioGroup.LayoutParams.WRAP_CONTENT, 1f));
        rg.addView(fillRb, new RadioGroup.LayoutParams(0, RadioGroup.LayoutParams.WRAP_CONTENT, 1f));
        rg.check(1);
        rg.setOnCheckedChangeListener((g, id) -> schedulePreview());
        look.addView(rg, Ui.wide(this, 6));

        textEt = new EditText(this);
        textEt.setHint("Texto (opcional)");
        textEt.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(Editable s) {
                schedulePreview();
            }
        });
        look.addView(textEt, Ui.wide(this, 4));

        topCb = new CheckBox(this);
        topCb.setText("Texto arriba");
        topCb.setOnCheckedChangeListener((b, c) -> schedulePreview());
        look.addView(topCb);

        emojiEt = new EditText(this);
        emojiEt.setHint("Emoji");
        emojiEt.setText("😀");
        look.addView(emojiEt, Ui.wide(this, 4));
        col.addView(look);

        sound = new SoundPanel(this);
        col.addView(sound.view());

        // Acciones fijas abajo
        resultBtn = Ui.button(this, "Ver resultado", v -> showOrReplayResult());
        resultBtn.setEnabled(false);
        saveBtn = Ui.primary(this, "Guardar", v -> save());
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(this, 16);
        bottom.setPadding(pad, 0, pad, Ui.dp(this, 12));
        bottom.addView(Ui.row(this, resultBtn, saveBtn));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.addView(Ui.scroll(this, col), new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(bottom);
        setContentView(root);
    }

    private void load() {
        try {
            if (animated) {
                source = FrameSource.open(this, uri, mime);
                durationMs = source.durationMs();
                main.post(this::setupTime);
                sound.setVideo(uri, new SoundPanel.VideoRange() {
                    public int startMs() { return EditorActivity.this.startMs(); }
                    public int lenMs() { return EditorActivity.this.lenMs(); }
                });
            } else {
                if (mime != null && mime.startsWith("video/")) {
                    // Pack estático con un video/GIF: se usa un cuadro del medio
                    final int dur;
                    try (FrameSource fs = FrameSource.open(this, uri, mime)) {
                        staticSource = fs.frameAt(Math.min(500, fs.durationMs() / 2));
                        dur = fs.durationMs();
                    }
                    sound.setVideo(uri, new SoundPanel.VideoRange() {
                        public int startMs() { return 0; }
                        public int lenMs() { return Math.min(AudioMaker.MAX_MS, dur); }
                    });
                } else {
                    staticSource = StickerRenderer.decode(this, uri, 1024);
                }
                main.post(() -> {
                    status.setText("");
                    saveBtn.setEnabled(true);
                    resultBtn.setEnabled(true);
                    requestPreview();
                });
            }
        } catch (Exception e) {
            main.post(() -> {
                status.setText("No se pudo abrir el archivo: " + e.getMessage());
                offerSaveForDiagnosis();
            });
        }
    }

    /** Si falla un archivo bajado de X, permite guardarlo en Descargas para revisarlo. */
    private void offerSaveForDiagnosis() {
        if (!"file".equals(uri.getScheme())) return;
        saveBtn.setText("📥  Guardar el archivo en Descargas (para revisarlo)");
        saveBtn.setEnabled(true);
        saveBtn.setOnClickListener(v -> {
            saveBtn.setEnabled(false);
            exec.submit(() -> {
                try {
                    android.content.ContentValues cv = new android.content.ContentValues();
                    String name = "x_debug_" + System.currentTimeMillis() + ".mp4";
                    cv.put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name);
                    cv.put(android.provider.MediaStore.Downloads.MIME_TYPE, "application/octet-stream");
                    Uri dst = getContentResolver().insert(
                            android.provider.MediaStore.Downloads.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY), cv);
                    if (dst == null) throw new java.io.IOException("No se pudo crear el archivo");
                    try (java.io.InputStream in = new java.io.FileInputStream(uri.getPath());
                         java.io.OutputStream out = getContentResolver().openOutputStream(dst)) {
                        if (out == null) throw new java.io.IOException("No se pudo escribir");
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    }
                    main.post(() -> Ui.toast(this, "Guardado en Descargas como " + name));
                } catch (Exception err) {
                    main.post(() -> {
                        saveBtn.setEnabled(true);
                        Ui.toast(this, "No se pudo guardar: " + err.getMessage());
                    });
                }
            });
        });
    }

    private void setupTime() {
        int end = Math.min(durationMs, 4000); // 4 s por defecto
        trim.setup(durationMs, AnimatedBuilder.MAX_MS, 0, end);
        trim.setListener((st, en, which, dragging) -> {
            updateLabels();
            invalidateResult();
            if (dragging) {
                // Mientras se arrastra: frenar y mostrar el cuadro exacto del borde que se mueve
                if (player.isPlaying()) stopLive();
                requestFrame(which == TrimBar.END ? Math.max(st, en - 40) : st);
            } else {
                startLive(); // al soltar: reproducir el tramo al instante
            }
        });
        updateLabels();
        status.setText("");
        saveBtn.setEnabled(true);
        resultBtn.setEnabled(true);
        requestPreview();
        loadThumbs();
        // Arrancar la reproducción en vivo apenas carga (después de que el panel detecte el sonido del video)
        main.postDelayed(() -> {
            if (!busy && !player.isPlaying() && resultData == null) startLive();
        }, 700);
    }

    /** Miniaturas para la línea de tiempo (en el hilo de fondo, después del primer cuadro). */
    private void loadThumbs() {
        final int n = 10;
        exec.submit(() -> {
            Bitmap[] t = new Bitmap[n];
            for (int i = 0; i < n; i++) {
                if (isFinishing()) return;
                try {
                    Bitmap f = source.frameAt((int) ((i + 0.5) * durationMs / n));
                    int h = Ui.dp(this, 56);
                    int w = Math.max(1, Math.round((float) f.getWidth() * h / f.getHeight()));
                    t[i] = Bitmap.createScaledBitmap(f, w, h, true);
                    if (t[i] != f) f.recycle();
                } catch (Exception ignored) {
                }
                final Bitmap[] partial = t.clone();
                main.post(() -> trim.setThumbs(partial));
            }
        });
    }

    private int lenMs() {
        return trim.endMs() - trim.startMs();
    }

    private int startMs() {
        return trim.startMs();
    }

    private void updateLabels() {
        trimTv.setText(Ui.secs(trim.startMs()) + " – " + Ui.secs(trim.endMs()) + "  ·  " + Ui.secs(lenMs()));
    }

    private StickerRenderer.Options options() {
        StickerRenderer.Options o = new StickerRenderer.Options();
        o.fill = fillRb.isChecked();
        o.text = textEt.getText().toString();
        o.textTop = topCb.isChecked();
        optionsSnapshot = o;
        return o;
    }

    private void schedulePreview() {
        invalidateResult();
        if (player != null && player.isPlaying()) updateOverlay();
        main.removeCallbacks(previewRunnable);
        main.postDelayed(previewRunnable, 350);
    }

    private void requestPreview() {
        options(); // actualiza las opciones que usa el hilo de fondo
        requestFrame(animated ? startMs() : 0);
    }

    /** Dibuja el cuadro en ms (con texto y encuadre). Si llegan muchos pedidos seguidos, solo procesa el último. */
    private void requestFrame(int ms) {
        if (busy || (animated && durationMs == 0)) return;
        scrubMs = ms;
        if (!scrubRunning.compareAndSet(false, true)) return;
        exec.submit(() -> {
            try {
                while (true) {
                    int m = scrubMs;
                    final StickerRenderer.Options o = optionsSnapshot;
                    Bitmap base = animated ? source.frameAt(m) : staticSource;
                    if (base != null && o != null) {
                        Bitmap c = StickerRenderer.compose(base, o);
                        if (animated) base.recycle();
                        main.post(() -> {
                            if (resultData == null) preview.setImageBitmap(c);
                        });
                    }
                    if (scrubMs == m) break;
                }
            } catch (Exception e) {
                main.post(() -> status.setText("Error en la vista previa: " + e.getMessage()));
            } finally {
                scrubRunning.set(false);
            }
        });
    }

    // Opciones de texto/encuadre leídas en el hilo principal para usarlas en el de fondo
    private volatile StickerRenderer.Options optionsSnapshot;

    // ---------- reproducción en vivo ----------

    private void startLive() {
        if (!animated || busy || source == null || durationMs == 0) return;
        stopResult();
        final int st = trim.startMs(), en = trim.endMs();
        SoundPanel.Spec spec;
        try {
            spec = sound.spec();
        } catch (java.io.IOException e) {
            spec = null; // sonido incompleto (por ejemplo, sin archivo elegido): mudo
        }
        final SoundPanel.Spec snd = spec;
        playBtn.setText("■  Detener");
        new Thread(() -> {
            short[] pcm = null;
            if (snd != null) {
                try {
                    pcm = AudioMaker.previewPcm(this, snd.uri, snd.startMs, snd.lenMs);
                } catch (Exception ignored) {
                }
            }
            final short[] audio = pcm;
            main.post(() -> {
                if (isFinishing() || busy) return;
                Runnable go = () -> {
                showLive(true);
                updateOverlay();
                player.play(uri, st, en, audio, new LivePreview.Callback() {
                    public void onVideoSize(int w, int h) {
                        liveW = w;
                        liveH = h;
                        updateOverlay();
                    }

                    public void onError(String msg) {
                        stopLive();
                        status.setText("No se pudo reproducir: " + msg);
                    }
                });
                };
                if (live.isAvailable()) go.run();
                else pendingLive = go;
            });
        }).start();
    }

    private void stopLive() {
        player.stop();
        playBtn.setText("▶  Reproducir");
        showLive(false);
    }

    private void showLive(boolean on) {
        live.setAlpha(on ? 1f : 0f);
        overlay.setVisibility(on ? android.view.View.VISIBLE : android.view.View.GONE);
        preview.setVisibility(on ? android.view.View.INVISIBLE : android.view.View.VISIBLE);
    }

    /** Texto y encuadre sobre el video en vivo (se actualiza al instante al cambiarlos). */
    private void updateOverlay() {
        StickerRenderer.Options o = options();
        overlay.setImageBitmap(StickerRenderer.captionOverlay(o));
        LivePreview.applyTransform(live, liveW, liveH, o.fill);
    }

    // ---------- resultado ----------

    /** Clave de todo lo que cambia el resultado; si cambia, hay que generarlo de nuevo. */
    private String currentKey(StickerRenderer.Options o, SoundPanel.Spec snd) {
        return (animated ? startMs() + "-" + lenMs() : "") + "|" + o.fill + "|" + o.text + "|" + o.textTop + "|"
                + (snd == null ? "sin sonido" : snd.uri + "@" + snd.startMs + "+" + snd.lenMs);
    }

    private void invalidateResult() {
        if (resultData == null) return;
        resultData = null;
        resultAudio = null;
        resultKey = null;
        stopResult();
        resultBtn.setText("Ver resultado");
        requestPreview();
    }

    private void stopResult() {
        if (resultAnim != null) {
            resultAnim.stop();
            resultAnim = null;
        }
        if (resultPlayer != null) {
            try {
                resultPlayer.release();
            } catch (RuntimeException ignored) {
            }
            resultPlayer = null;
        }
    }

    private void showOrReplayResult() {
        if (busy) return;
        final StickerRenderer.Options o = options();
        final SoundPanel.Spec snd;
        try {
            snd = sound.spec();
        } catch (java.io.IOException e) {
            status.setText(e.getMessage());
            return;
        }
        String key = currentKey(o, snd);
        if (resultData != null && key.equals(resultKey)) {
            playResult();
            return;
        }
        generate(o, snd, key, false);
    }

    /** Genera el sticker (y el sonido). Con thenSave lo guarda; si no, lo muestra para revisarlo. */
    private void generate(StickerRenderer.Options o, SoundPanel.Spec snd, String key, boolean thenSave) {
        if (player.isPlaying()) stopLive();
        busy = true;
        saveBtn.setEnabled(false);
        resultBtn.setEnabled(false);
        stopResult();
        final List<String> emojis = parseEmojis(emojiEt.getText().toString());
        final int start = animated ? startMs() : 0;
        final int len = animated ? lenMs() : 0;
        status.setText("Generando…");
        exec.submit(() -> {
            try {
                byte[] data;
                if (animated) {
                    data = AnimatedBuilder.build(source, start, len, o, getNoBackupFilesDir(),
                            msg -> main.post(() -> status.setText(msg)));
                } else {
                    data = StickerRenderer.encodeStatic(StickerRenderer.compose(staticSource, o));
                }
                AudioMaker.Result audio = null;
                if (snd != null) {
                    main.post(() -> status.setText("Preparando el sonido…"));
                    audio = AudioMaker.make(this, snd.uri, snd.startMs, snd.lenMs, getCacheDir());
                }
                if (thenSave) {
                    StickerStore.addSticker(this, pack.id, data, emojis, o.text.trim(),
                            audio == null ? null : audio.data, audio == null ? null : audio.ext);
                    main.post(() -> {
                        Ui.toast(this, "Sticker guardado (" + (data.length / 1000) + " KB)");
                        finish();
                    });
                } else {
                    final AudioMaker.Result a = audio;
                    main.post(() -> {
                        busy = false;
                        saveBtn.setEnabled(true);
                        resultBtn.setEnabled(true);
                        resultData = data;
                        resultAudio = a;
                        resultKey = key;
                        resultBtn.setText("Ver de nuevo");
                        playResult();
                    });
                }
            } catch (Exception e) {
                main.post(() -> {
                    busy = false;
                    saveBtn.setEnabled(true);
                    resultBtn.setEnabled(true);
                    status.setText((thenSave ? "No se pudo guardar: " : "No se pudo generar: ") + e.getMessage());
                });
            }
        });
    }

    /** Muestra el sticker final animado en el recuadro y reproduce su sonido desde el principio. */
    private void playResult() {
        if (player.isPlaying()) stopLive();
        stopResult();
        try {
            java.io.File f = new java.io.File(getCacheDir(), "resultado.webp");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
                out.write(resultData);
            }
            android.graphics.drawable.Drawable d = android.graphics.ImageDecoder.decodeDrawable(
                    android.graphics.ImageDecoder.createSource(f));
            preview.setImageDrawable(d);
            if (d instanceof android.graphics.drawable.AnimatedImageDrawable) {
                resultAnim = (android.graphics.drawable.AnimatedImageDrawable) d;
                resultAnim.start();
            }
            String info = PackChecker.checkWebp(f, animated, "Resultado").detail;
            if (resultAudio != null) {
                java.io.File sf = new java.io.File(getCacheDir(), "resultado" + resultAudio.ext);
                try (java.io.FileOutputStream out = new java.io.FileOutputStream(sf)) {
                    out.write(resultAudio.data);
                }
                resultPlayer = new android.media.MediaPlayer();
                resultPlayer.setDataSource(sf.getAbsolutePath());
                resultPlayer.prepare();
                resultPlayer.start();
                info += " · con sonido";
            }
            status.setText(info);
        } catch (Exception e) {
            status.setText("No se pudo mostrar el resultado: " + e.getMessage());
        }
    }

    private void save() {
        if (busy) return;
        final StickerRenderer.Options o = options();
        final SoundPanel.Spec snd;
        try {
            snd = sound.spec();
        } catch (java.io.IOException e) {
            status.setText(e.getMessage());
            return;
        }
        String key = currentKey(o, snd);
        if (resultData != null && key.equals(resultKey)) {
            // Ya está generado y es lo que el usuario vio: guardarlo tal cual
            busy = true;
            saveBtn.setEnabled(false);
            resultBtn.setEnabled(false);
            final byte[] data = resultData;
            final AudioMaker.Result a = resultAudio;
            final List<String> emojis = parseEmojis(emojiEt.getText().toString());
            exec.submit(() -> {
                try {
                    StickerStore.addSticker(this, pack.id, data, emojis, o.text.trim(),
                            a == null ? null : a.data, a == null ? null : a.ext);
                    main.post(() -> {
                        Ui.toast(this, "Sticker guardado (" + (data.length / 1000) + " KB)");
                        finish();
                    });
                } catch (Exception e) {
                    main.post(() -> {
                        busy = false;
                        saveBtn.setEnabled(true);
                        resultBtn.setEnabled(true);
                        status.setText("No se pudo guardar: " + e.getMessage());
                    });
                }
            });
            return;
        }
        generate(o, snd, key, true);
    }

    static List<String> parseEmojis(String s) {
        List<String> out = new ArrayList<>();
        BreakIterator it = BreakIterator.getCharacterInstance();
        it.setText(s);
        int start = it.first();
        for (int end = it.next(); end != BreakIterator.DONE; start = end, end = it.next()) {
            String g = s.substring(start, end).trim();
            if (g.isEmpty() || g.equals(",")) continue;
            out.add(g);
            if (out.size() == 3) break;
        }
        if (out.isEmpty()) out.add("😀");
        return out;
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (player != null && player.isPlaying()) stopLive();
        stopResult();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, android.content.Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        sound.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        sound.onPermissionResult(requestCode, grantResults);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (sound != null) sound.release();
        stopResult();
        if (player != null) player.stop();
        main.removeCallbacksAndMessages(null);
        exec.submit(() -> {
            if (source != null) {
                try {
                    source.close();
                } catch (Exception ignored) {
                }
            }
        });
        exec.shutdown();
    }
}
