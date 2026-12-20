# Mis Stickers — creador de stickers para WhatsApp (uso personal)

## Qué hace
- **Packs estáticos**: desde cualquier foto o imagen. Ajustar o recortar al cuadrado, texto con borde y emoji.
- **Línea de tiempo y vista previa**: arrastrás dos manijas sobre una tira de miniaturas para elegir el tramo, y el recuadro muestra el cuadro exacto donde corta. "Ver resultado" genera el sticker real, con compresión y sonido, y lo reproduce; Guardar usa ese mismo resultado.
- **Packs animados**: desde un video o GIF. Elegís desde dónde empieza y cuánto dura (hasta 10 s). La app genera un WebP animado de 512×512 y baja fps y calidad sola hasta que entre en los 500 KB que pide WhatsApp.
- **Agregar a WhatsApp** con un toque (también funciona con WhatsApp Business). Si después agregás o borrás stickers, volvé a tocar el botón para actualizar el pack.
- **Stickers con sonido** (WhatsApp 2.26.48.10 o superior): cada sticker puede llevar un sonido que suena cuando lo tocan. Puede ser el audio del video, un archivo de audio (elegís desde dónde empieza y cuánto dura) o tu voz grabada. La app lo pasa a mono, nivela el volumen y lo convierte a Opus (.opus) de hasta 9,8 s, como recomienda WhatsApp. Si el celular no puede codificar Opus, lo guarda en AAC (.m4a) sin lista de edición. Un pack puede mezclar stickers con y sin sonido.
- **Desde un link de X/Twitter**: pegás el link de un post público (o tocás Compartir → "Hacer sticker" en la app de X) y la app baja el GIF, video o foto para editarlo. Usa el servicio público de los posts incrustados de X y, si ese falla, FxTwitter (api.fxtwitter.com). Ninguno es una API oficial: si cambian, puede dejar de andar.
- **Packs desde 1 sticker**: WhatsApp exige 3 como mínimo, así que si el pack tiene 1 o 2 la app los repite al mandarlo.

Reglas de WhatsApp que la app ya respeta: hasta 30 stickers por pack (los packs chicos se completan repitiendo), un pack es todo estático o todo animado, los estáticos pesan hasta 100 KB, los animados hasta 500 KB y 10 s, y el ícono del pack es un PNG de 96×96.

Requiere Android 10 o superior.

## Cómo sacar el APK

### Opción A: Android Studio
1. Abrí la carpeta `StickerMaker` con **File → Open**.
2. Esperá a que termine el *Gradle sync*.
3. Andá a **Build → Build App Bundle(s) / APK(s) → Build APK(s)**.
4. El APK queda en `app/build/outputs/apk/debug/app-debug.apk`. Pasalo al celular e instalalo (hay que permitir "instalar apps desconocidas").

### Opción B: GitHub, sin instalar nada
1. Creá un repo privado y subí esta carpeta completa, incluida `.github/`:
   ```
   git init && git add . && git commit -m "Mis Stickers"
   git branch -M main
   git remote add origin https://github.com/TU_USUARIO/mis-stickers.git
   git push -u origin main
   ```
2. En la pestaña **Actions** se ejecuta "Compilar APK" (tarda 3-5 minutos).
3. Cuando termina, entrá al run, bajá el artefacto **MisStickers-apk** (es un .zip) y adentro está el APK.

## Estructura
- `WebpAnim.java`: arma el WebP animado (Android no trae un codificador de WebP animado).
- `AnimatedBuilder.java`: saca los cuadros y ajusta el peso.
- `StickerContentProvider.java`: el contrato que usa WhatsApp para leer los packs.
