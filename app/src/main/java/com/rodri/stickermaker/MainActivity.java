package com.rodri.stickermaker;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.util.List;

public class MainActivity extends Activity {
    private LinearLayout listBox;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout col = Ui.column(this);
        col.addView(Ui.row(this,
                Ui.primary(this, "＋  Estático", v -> newPack(false)),
                Ui.primary(this, "＋  Animado", v -> newPack(true))));
        TextView title = Ui.section(this, "Tus packs");
        ((LinearLayout.LayoutParams) title.getLayoutParams()).topMargin = Ui.dp(this, 24);
        col.addView(title);
        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        col.addView(listBox, Ui.wide(this, 0));
        setContentView(Ui.scroll(this, col));
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        listBox.removeAllViews();
        List<StickerStore.Pack> packs = StickerStore.list(this);
        if (packs.isEmpty()) {
            TextView empty = Ui.text(this, "Creá tu primer pack con los botones de arriba.", 15, false);
            empty.setTextColor(Ui.MUTED);
            ((LinearLayout.LayoutParams) empty.getLayoutParams()).topMargin = Ui.dp(this, 12);
            listBox.addView(empty);
            return;
        }
        for (StickerStore.Pack p : packs) {
            LinearLayout card = Ui.card(this);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(android.view.Gravity.CENTER_VERTICAL);
            int pad = Ui.dp(this, 12);
            card.setPadding(pad, pad, Ui.dp(this, 16), pad);

            android.widget.ImageView icon = new android.widget.ImageView(this);
            icon.setBackground(Ui.rounded(this, 0xFFEFF3F1));
            int ip = Ui.dp(this, 4);
            icon.setPadding(ip, ip, ip, ip);
            java.io.File tray = new java.io.File(StickerStore.dir(this, p.id), StickerStore.TRAY_FILE);
            if (tray.isFile()) icon.setImageBitmap(android.graphics.BitmapFactory.decodeFile(tray.getAbsolutePath()));
            int is = Ui.dp(this, 52);
            card.addView(icon, new LinearLayout.LayoutParams(is, is));

            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            TextView name = new TextView(this);
            name.setText(p.name);
            name.setTextSize(16);
            name.setTextColor(Ui.TEXT);
            name.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
            TextView sub = new TextView(this);
            int n = p.stickers.size();
            sub.setText((p.animated ? "Animado" : "Estático") + " · " + n + (n == 1 ? " sticker" : " stickers"));
            sub.setTextSize(13);
            sub.setTextColor(Ui.MUTED);
            texts.addView(name);
            texts.addView(sub);
            LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            tl.leftMargin = Ui.dp(this, 14);
            card.addView(texts, tl);

            TextView chevron = new TextView(this);
            chevron.setText("›");
            chevron.setTextSize(24);
            chevron.setTextColor(Ui.MUTED);
            card.addView(chevron);

            card.setForeground(getDrawable(android.R.drawable.list_selector_background));
            card.setOnClickListener(v -> openPack(p.id));
            card.setOnLongClickListener(v -> {
                new AlertDialog.Builder(this)
                        .setTitle("¿Borrar \"" + p.name + "\"?")
                        .setPositiveButton("Borrar", (d, w) -> {
                            StickerStore.delete(this, p.id);
                            refresh();
                        })
                        .setNegativeButton("Cancelar", null)
                        .show();
                return true;
            });
            listBox.addView(card);
        }
    }

    private void newPack(boolean animated) {
        EditText name = new EditText(this);
        name.setHint("Nombre del pack");
        name.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        int pad = Ui.dp(this, 20);
        LinearLayout box = new LinearLayout(this);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(name, Ui.wide(this, 0));
        new AlertDialog.Builder(this)
                .setTitle(animated ? "Pack animado" : "Pack estático")
                .setView(box)
                .setPositiveButton("Crear", (d, w) -> {
                    String n = name.getText().toString().trim();
                    if (n.isEmpty()) n = animated ? "Mis animados" : "Mis stickers";
                    if (n.length() > 128) n = n.substring(0, 128);
                    try {
                        openPack(StickerStore.create(this, n, animated).id);
                    } catch (IOException e) {
                        Ui.toast(this, "Error: " + e.getMessage());
                    }
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    private void openPack(String id) {
        startActivity(new Intent(this, PackActivity.class).putExtra(PackActivity.EXTRA_ID, id));
    }
}
