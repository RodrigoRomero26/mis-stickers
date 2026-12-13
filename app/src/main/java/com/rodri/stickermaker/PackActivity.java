package com.rodri.stickermaker;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.ImageDecoder;
import android.graphics.drawable.AnimatedImageDrawable;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;

public class PackActivity extends Activity {
    public static final String EXTRA_ID = "pack_id";
    private static final int REQ_PICK = 1;
    private static final int REQ_WHATSAPP = 2;

    private String packId;
    private StickerStore.Pack pack;
    private TextView info;
    private LinearLayout grid;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        packId = getIntent().getStringExtra(EXTRA_ID);
        LinearLayout col = Ui.column(this);
        info = Ui.text(this, "", 15, false);
        col.addView(info);
        col.addView(Ui.button(this, "➕  Agregar sticker", v -> pick()));
        col.addView(Ui.button(this, "🔗  Desde un link de X/Twitter", v -> askXLink()));
        col.addView(Ui.button(this, "📲  Agregar a WhatsApp", v -> addToWhatsApp()));
        LinearLayout tools = new LinearLayout(this);
        android.widget.Button checkBtn = Ui.button(this, "🔎 Revisar pack", v -> checkPack());
        android.widget.Button exportBtn = Ui.button(this, "📦 Exportar", v -> exportPack());
        tools.addView(checkBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        tools.addView(exportBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(tools, Ui.wide(this, 0));
        grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        col.addView(grid, Ui.wide(this, 12));
        TextView hint = Ui.text(this, "Tocá un sticker con 🔊 para escucharlo. Mantené apretado un sticker para borrarlo. "
                + "Si agregás o borrás stickers, volvé a tocar \"Agregar a WhatsApp\" para actualizarlo.", 13, false);
        hint.setAlpha(0.7f);
        col.addView(hint);
        setContentView(Ui.scroll(this, col));
    }

    @Override
    protected void onResume() {
        super.onResume();
        pack = StickerStore.load(this, packId);
        if (pack == null) {
            finish();
            return;
        }
        setTitle(pack.name);
        render();
    }

    private void render() {
        info.setText((pack.animated ? "Pack animado" : "Pack estático") + " · "
                + pack.stickers.size() + "/" + StickerStore.MAX_STICKERS + " stickers");
        grid.removeAllViews();
        LinearLayout row = null;
        int size = Ui.dp(this, 104);
        for (int i = 0; i < pack.stickers.size(); i++) {
            if (i % 3 == 0) {
                row = new LinearLayout(this);
                grid.addView(row, Ui.wide(this, 6));
            }
            StickerStore.Sticker s = pack.stickers.get(i);
            ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            iv.setBackground(Ui.rounded(this, 0xFFEFF3F1));
            int pad = Ui.dp(this, 6);
            iv.setPadding(pad, pad, pad, pad);
            try {
                Drawable d = ImageDecoder.decodeDrawable(
                        ImageDecoder.createSource(new File(StickerStore.dir(this, packId), s.file)));
                iv.setImageDrawable(d);
                if (d instanceof AnimatedImageDrawable) ((AnimatedImageDrawable) d).start();
            } catch (IOException ignored) {
            }
            iv.setOnLongClickListener(v -> {
                new AlertDialog.Builder(this)
                        .setTitle("¿Borrar este sticker?")
                        .setPositiveButton("Borrar", (dlg, w) -> {
                            try {
                                StickerStore.removeSticker(this, packId, s.file);
                            } catch (IOException e) {
                                Ui.toast(this, "Error: " + e.getMessage());
                            }
                            onResume();
                        })
                        .setNegativeButton("Cancelar", null)
                        .show();
                return true;
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, size, 1f);
            lp.setMargins(pad / 2, 0, pad / 2, 0);
            if (s.hasSound()) {
                // Sticker con sonido: marca 🔊 y se escucha al tocarlo
                android.widget.FrameLayout cell = new android.widget.FrameLayout(this);
                cell.addView(iv, new android.widget.FrameLayout.LayoutParams(
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
                TextView badge = new TextView(this);
                badge.setText("🔊");
                badge.setTextSize(14);
                android.widget.FrameLayout.LayoutParams blp = new android.widget.FrameLayout.LayoutParams(
                        android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                        android.view.Gravity.BOTTOM | android.view.Gravity.END);
                blp.setMargins(0, 0, pad, pad / 2);
                cell.addView(badge, blp);
                iv.setOnClickListener(v -> playSound(new File(StickerStore.dir(this, packId), s.sound)));
                row.addView(cell, lp);
            } else {
                row.addView(iv, lp);
            }
        }
        if (row != null) {
            for (int k = pack.stickers.size() % 3; k != 0 && k < 3; k++) {
                row.addView(new android.view.View(this), new LinearLayout.LayoutParams(0, size, 1f));
            }
        }
    }

    private void askXLink() {
        if (pack.stickers.size() >= StickerStore.MAX_STICKERS) {
            Ui.toast(this, "El pack ya tiene 30 stickers. Creá otro pack.");
            return;
        }
        android.widget.EditText et = new android.widget.EditText(this);
        et.setHint("https://x.com/usuario/status/…");
        et.setSingleLine(true);
        android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip().getItemCount() > 0) {
            CharSequence clip = cm.getPrimaryClip().getItemAt(0).getText();
            if (XImporter.looksLikeLink(clip)) et.setText(XImporter.firstUrl(clip.toString()));
        }
        LinearLayout box = new LinearLayout(this);
        int pad = Ui.dp(this, 20);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(et, Ui.wide(this, 0));
        new AlertDialog.Builder(this)
                .setTitle("Pegá el link del post")
                .setMessage(pack.animated ? "Sirve con GIFs y videos de posts públicos." : "Sirve con fotos (o un cuadro de un GIF/video) de posts públicos.")
                .setView(box)
                .setPositiveButton("Importar", (d, w) -> importFromX(et.getText().toString()))
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void importFromX(String text) {
        final String link = XImporter.firstUrl(text);
        final AlertDialog wait = new AlertDialog.Builder(this)
                .setMessage("Buscando el post…").setCancelable(false).show();
        final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
        final boolean animated = pack.animated;
        new Thread(() -> {
            try {
                java.util.List<XImporter.Media> media = XImporter.resolve(link);
                XImporter.Media m = XImporter.pick(media, animated);
                if (m == null && !animated) m = XImporter.pick(media, true); // pack estático: un cuadro del video
                if (m == null) throw new IOException("Ese post no tiene GIFs ni videos. Para fotos usá un pack estático.");
                final XImporter.Media chosen = m;
                main.post(() -> wait.setMessage("Descargando…"));
                File f = XImporter.download(this, chosen);
                main.post(() -> {
                    wait.dismiss();
                    if (!isFinishing()) startActivity(EditorActivity.forFile(this, packId, f, chosen.mime()));
                });
            } catch (IOException e) {
                main.post(() -> {
                    wait.dismiss();
                    if (!isFinishing()) new AlertDialog.Builder(this).setTitle("No se pudo importar")
                            .setMessage(e.getMessage()).setPositiveButton("OK", null).show();
                });
            }
        }).start();
    }

    private android.media.MediaPlayer player;

    private void playSound(File f) {
        stopSound();
        try {
            player = new android.media.MediaPlayer();
            player.setDataSource(f.getAbsolutePath());
            player.setOnCompletionListener(mp -> stopSound());
            player.prepare();
            player.start();
        } catch (IOException | RuntimeException e) {
            stopSound();
            Ui.toast(this, "No se pudo reproducir el sonido");
        }
    }

    private void stopSound() {
        if (player != null) {
            try {
                player.release();
            } catch (RuntimeException ignored) {
            }
            player = null;
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopSound();
    }

    /** Revisa el pack con las reglas de WhatsApp y muestra qué falla. */
    private void checkPack() {
        int repaired = 0;
        try {
            repaired = StickerStore.repairSounds(this, packId);
            if (repaired > 0) pack = StickerStore.load(this, packId);
        } catch (IOException ignored) {
        }
        java.util.List<String[]> list = new java.util.ArrayList<>();
        for (StickerStore.Sticker s : pack.stickers) list.add(new String[]{s.file, s.hasSound() ? s.sound : null});
        java.util.List<PackChecker.Item> items = PackChecker.check(StickerStore.dir(this, packId), list, pack.animated, StickerStore.TRAY_FILE);
        StringBuilder sb = new StringBuilder();
        if (repaired > 0) sb.append("🔧 Reparé ").append(repaired).append(repaired == 1 ? " sonido" : " sonidos").append(" armados por la versión anterior.\n\n");
        int bad = 0;
        for (PackChecker.Item i : items) {
            if (!i.ok) bad++;
            sb.append(i.ok ? "✅ " : "❌ ").append(i.file).append(": ").append(i.detail).append("\n");
        }
        int wa = 0;
        try {
            String v = getPackageManager().getPackageInfo("com.whatsapp", 0).versionName;
            sb.append("\nWhatsApp ").append(v);
            wa = 1;
        } catch (PackageManager.NameNotFoundException ignored) {
        }
        if (wa == 0) sb.append("\nWhatsApp no está instalado");
        new AlertDialog.Builder(this)
                .setTitle(bad == 0 ? "Todo en regla" : bad + (bad == 1 ? " problema" : " problemas"))
                .setMessage(sb.toString().trim())
                .setPositiveButton("OK", null)
                .show();
    }

    /** Guarda todos los archivos del pack en un .zip en Descargas (para revisarlo afuera). */
    private void exportPack() {
        new Thread(() -> {
            try {
                File dir = StickerStore.dir(this, packId);
                android.content.ContentValues cv = new android.content.ContentValues();
                String name = "pack_" + packId + "_" + System.currentTimeMillis() + ".zip";
                cv.put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name);
                cv.put(android.provider.MediaStore.Downloads.MIME_TYPE, "application/zip");
                Uri dst = getContentResolver().insert(
                        android.provider.MediaStore.Downloads.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY), cv);
                if (dst == null) throw new IOException("No se pudo crear el archivo");
                try (java.io.OutputStream os = getContentResolver().openOutputStream(dst);
                     java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(os)) {
                    File[] files = dir.listFiles();
                    if (files != null) for (File f : files) {
                        if (f.getName().endsWith(".tmp")) continue;
                        zip.putNextEntry(new java.util.zip.ZipEntry(f.getName()));
                        zip.write(java.nio.file.Files.readAllBytes(f.toPath()));
                        zip.closeEntry();
                    }
                }
                runOnUiThread(() -> Ui.toast(this, "Guardado en Descargas como " + name));
            } catch (IOException | RuntimeException e) {
                runOnUiThread(() -> Ui.toast(this, "No se pudo exportar: " + e.getMessage()));
            }
        }).start();
    }

    private void pick() {
        if (pack.stickers.size() >= StickerStore.MAX_STICKERS) {
            Ui.toast(this, "El pack ya tiene 30 stickers. Creá otro pack.");
            return;
        }
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        if (pack.animated) {
            i.setType("*/*");
            i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"video/*", "image/gif"});
        } else {
            i.setType("image/*");
        }
        startActivityForResult(i, REQ_PICK);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK && resultCode == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            Intent e = new Intent(this, EditorActivity.class)
                    .setData(uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    .putExtra(EditorActivity.EXTRA_PACK, packId)
                    .putExtra(EditorActivity.EXTRA_MIME, getContentResolver().getType(uri));
            startActivity(e);
        } else if (requestCode == REQ_WHATSAPP && resultCode == RESULT_CANCELED && data != null) {
            String err = data.getStringExtra("validation_error");
            if (err != null) {
                new AlertDialog.Builder(this).setTitle("WhatsApp rechazó el pack")
                        .setMessage(err).setPositiveButton("OK", null).show();
            }
        }
    }

    private void addToWhatsApp() {
        try {
            if (StickerStore.repairSounds(this, packId) > 0) pack = StickerStore.load(this, packId);
        } catch (IOException ignored) {
        }
        if (pack.stickers.isEmpty()) {
            Ui.toast(this, "Agregá al menos un sticker al pack.");
            return;
        }
        String target = null;
        for (String pkg : new String[]{"com.whatsapp", "com.whatsapp.w4b"}) {
            if (installed(pkg)) {
                target = pkg;
                break;
            }
        }
        if (target == null) {
            Ui.toast(this, "No encontré WhatsApp instalado.");
            return;
        }
        Intent i = new Intent("com.whatsapp.intent.action.ENABLE_STICKER_PACK");
        i.putExtra("sticker_pack_id", pack.id);
        i.putExtra("sticker_pack_authority", StickerContentProvider.authority(this));
        i.putExtra("sticker_pack_name", pack.name);
        i.setPackage(target);
        try {
            startActivityForResult(i, REQ_WHATSAPP);
        } catch (ActivityNotFoundException e) {
            Ui.toast(this, "Tu versión de WhatsApp no aceptó el pack. Actualizá WhatsApp.");
        }
    }

    private boolean installed(String pkg) {
        try {
            getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }
}
