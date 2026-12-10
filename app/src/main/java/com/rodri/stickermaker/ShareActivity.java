package com.rodri.stickermaker;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Se abre al tocar "Compartir → Mis Stickers" desde la app de X (o cualquier app que comparta un link).
 * Busca el GIF/video/foto del post, te deja elegir el pack y abre el editor.
 */
public class ShareActivity extends Activity {
    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private TextView status;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle("Importar desde X");
        LinearLayout col = Ui.column(this);
        status = Ui.text(this, "Buscando el post…", 16, false);
        col.addView(status);
        setContentView(col);

        String text = getIntent().getStringExtra(Intent.EXTRA_TEXT);
        if (text == null && getIntent().getData() != null) text = getIntent().getData().toString();
        if (!XImporter.looksLikeLink(text)) {
            Ui.toast(this, "Eso no parece un link de un post de X/Twitter.");
            finish();
            return;
        }
        final String link = XImporter.firstUrl(text);
        exec.submit(() -> {
            try {
                List<XImporter.Media> media = XImporter.resolve(link);
                main.post(() -> choosePack(media));
            } catch (IOException e) {
                main.post(() -> fail(e.getMessage()));
            }
        });
    }

    private void choosePack(List<XImporter.Media> media) {
        if (isFinishing()) return;
        final XImporter.Media video = XImporter.pick(media, true);
        final XImporter.Media photo = XImporter.pick(media, false);
        status.setText(video != null ? (video.gif ? "Encontré un GIF." : "Encontré un video.") : "Encontré una foto.");

        final List<StickerStore.Pack> packs = new ArrayList<>();
        for (StickerStore.Pack p : StickerStore.list(this)) {
            if (p.stickers.size() >= StickerStore.MAX_STICKERS) continue;
            if ((p.animated && video != null) || (!p.animated && (photo != null || video != null))) packs.add(p);
        }
        List<String> names = new ArrayList<>();
        for (StickerStore.Pack p : packs) names.add((p.animated ? "🎞️ " : "🖼️ ") + p.name);
        names.add("➕ Nuevo pack " + (video != null ? "animado" : "estático"));

        new AlertDialog.Builder(this)
                .setTitle("¿A qué pack lo agrego?")
                .setItems(names.toArray(new String[0]), (d, which) -> {
                    if (which < packs.size()) {
                        StickerStore.Pack p = packs.get(which);
                        start(p.id, p.animated ? video : (photo != null ? photo : video));
                    } else {
                        newPack(video != null, video != null ? video : photo);
                    }
                })
                .setOnCancelListener(d -> finish())
                .show();
    }

    private void newPack(boolean animated, XImporter.Media m) {
        EditText name = new EditText(this);
        name.setHint("Nombre del pack");
        name.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        LinearLayout box = new LinearLayout(this);
        int pad = Ui.dp(this, 20);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(name, Ui.wide(this, 0));
        new AlertDialog.Builder(this)
                .setTitle(animated ? "Nuevo pack animado" : "Nuevo pack estático")
                .setView(box)
                .setPositiveButton("Crear", (d, w) -> {
                    String n = name.getText().toString().trim();
                    if (n.isEmpty()) n = animated ? "Mis animados" : "Mis stickers";
                    try {
                        start(StickerStore.create(this, n, animated).id, m);
                    } catch (IOException e) {
                        fail(e.getMessage());
                    }
                })
                .setNegativeButton("Cancelar", (d, w) -> finish())
                .setOnCancelListener(d -> finish())
                .show();
    }

    private void start(String packId, XImporter.Media m) {
        status.setText("Descargando…");
        exec.submit(() -> {
            try {
                File f = XImporter.download(this, m);
                main.post(() -> {
                    startActivity(EditorActivity.forFile(this, packId, f, m.mime()));
                    finish();
                });
            } catch (IOException e) {
                main.post(() -> fail(e.getMessage()));
            }
        });
    }

    private void fail(String msg) {
        if (isFinishing()) return;
        new AlertDialog.Builder(this)
                .setTitle("No se pudo importar")
                .setMessage(msg)
                .setPositiveButton("OK", (d, w) -> finish())
                .setOnCancelListener(d -> finish())
                .show();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        exec.shutdownNow();
    }
}
