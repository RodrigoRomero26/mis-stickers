package com.rodri.stickermaker;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Importa GIFs, videos y fotos de un post público de X/Twitter a partir del link.
 * Usa el servicio público de X que alimenta los posts incrustados en otras páginas
 * (cdn.syndication.twimg.com). No es una API oficial: si X lo cambia, puede dejar de andar.
 */
public final class XImporter {
    private static final Pattern STATUS = Pattern.compile(
            "(?:^|[/.])(?:twitter|x|fxtwitter|vxtwitter|fixupx|fixvx|nitter\\.net)\\.com/[^/\\s?#]+/status(?:es)?/(\\d{5,25})",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern STATUS_LOOSE = Pattern.compile(
            "(?:twitter|x)\\.com/(?:i/web/)?status(?:es)?/(\\d{5,25})", Pattern.CASE_INSENSITIVE);
    private static final Pattern TCO = Pattern.compile("https?://t\\.co/[A-Za-z0-9]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern ANY_URL = Pattern.compile("https?://\\S+", Pattern.CASE_INSENSITIVE);
    private static final String UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36";
    private static final int MAX_DOWNLOAD = 60 * 1024 * 1024;
    private static final long MAX_VIDEO_BITRATE = 2_500_000;

    private XImporter() {}

    public static final class Media {
        public final boolean video;   // video o GIF (X los entrega como MP4)
        public final boolean gif;
        public final String url;      // la mejor opción
        final List<String> urls;      // alternativas en orden de preferencia
        String tweetId;               // para pedir links alternativos si falla la descarga
        int index;                    // posición entre los medios del mismo tipo
        boolean fromFx;               // vino de FxTwitter (no hay otra alternativa)

        Media(boolean video, boolean gif, List<String> urls) {
            this.video = video;
            this.gif = gif;
            this.urls = urls;
            this.url = urls.get(0);
        }

        Media(boolean video, boolean gif, String url) {
            this(video, gif, java.util.Collections.singletonList(url));
        }

        public String mime() {
            return video ? "video/mp4" : "image/jpeg";
        }
    }

    /** ¿El texto parece un link de X/Twitter? */
    public static boolean looksLikeLink(CharSequence text) {
        if (text == null) return false;
        String s = text.toString();
        return STATUS.matcher(s).find() || STATUS_LOOSE.matcher(s).find() || TCO.matcher(s).find();
    }

    /** Devuelve el primer link del texto (por ejemplo, el que comparte la app de X). */
    public static String firstUrl(String text) {
        if (text == null) return null;
        Matcher m = ANY_URL.matcher(text);
        return m.find() ? m.group() : text.trim();
    }

    /** Busca los medios del post. Bloquea: llamar desde un hilo de fondo. */
    public static List<Media> resolve(String link) throws IOException {
        String id = tweetId(link);
        if (id == null) throw new IOException("Ese link no parece de un post de X/Twitter.");
        List<Media> out = new ArrayList<>();
        String xError = null;
        try {
            JSONObject tweet = fetchTweet(id);
            collect(tweet, out);
            JSONObject quoted = tweet.optJSONObject("quoted_tweet");
            if (out.isEmpty() && quoted != null) collect(quoted, out);
        } catch (IOException e) {
            xError = e.getMessage();
        }
        if (out.isEmpty()) {
            // Respaldo: FxTwitter (api.fxtwitter.com), servicio público que lee posts de X
            try {
                out.addAll(fetchFx(id));
            } catch (IOException e) {
                if (xError != null) throw new IOException("Leyendo el post: " + xError + " / FxTwitter: " + e.getMessage());
                throw new IOException("Leyendo el post: " + e.getMessage());
            }
        }
        if (out.isEmpty()) throw new IOException("Ese post no tiene GIFs, videos ni fotos.");
        int v = 0, ph = 0;
        for (Media m : out) {
            m.tweetId = id;
            m.index = m.video ? v++ : ph++;
        }
        return out;
    }

    /** Elige el medio que sirve para el tipo de pack (animado o estático), o null si no hay. */
    public static Media pick(List<Media> media, boolean wantVideo) {
        for (Media m : media) if (m.video == wantVideo) return m;
        return null;
    }

    /** Descarga el medio a la caché de la app. Bloquea: llamar desde un hilo de fondo. */
    public static File download(Context c, Media m) throws IOException {
        File dir = new File(c.getNoBackupFilesDir(), "x_import"); // la caché la puede borrar Android
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Sin espacio temporal");
        File[] old = dir.listFiles();
        if (old != null) for (File f : old) //noinspection ResultOfMethodCallIgnored
            f.delete();
        File out = new File(dir, "x_" + System.currentTimeMillis() + (m.video ? ".mp4" : ".jpg"));

        List<String> tries = new ArrayList<>(m.urls);
        String lastError = null;
        boolean askedFx = m.fromFx;
        for (int i = 0; i < tries.size() || !askedFx; i++) {
            if (i >= tries.size()) {
                // Se agotaron los links de X: pedir los de FxTwitter para el mismo medio
                askedFx = true;
                try {
                    Media alt = sameMedia(fetchFx(m.tweetId), m);
                    if (alt != null) for (String u : alt.urls) if (!tries.contains(u)) tries.add(u);
                } catch (IOException e) {
                    lastError = lastError == null ? e.getMessage() : lastError;
                }
                if (i >= tries.size()) break;
            }
            String u = tries.get(i);
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    fetchTo(u, out, attempt == 1);
                    return out;
                } catch (IOException e) {
                    lastError = e.getMessage();
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        out.delete();
        throw new IOException("Bajando el " + (m.video ? "video" : "archivo") + ": " + (lastError == null ? "falló" : lastError));
    }

    private static Media sameMedia(List<Media> list, Media m) {
        int k = 0;
        for (Media x : list) {
            if (x.video != m.video) continue;
            if (k++ == m.index) return x;
        }
        return null;
    }

    /** Descarga una URL al archivo. withReferer: manda los encabezados que manda x.com (algunos CDN lo piden). */
    private static void fetchTo(String url, File out, boolean withReferer) throws IOException {
        HttpURLConnection con = open(url);
        if (withReferer) {
            con.setRequestProperty("Referer", "https://x.com/");
            con.setRequestProperty("Origin", "https://x.com");
        }
        try {
            int code = con.getResponseCode();
            if (code != 200) throw new IOException("error " + code + " de " + new URL(url).getHost());
            long expected = con.getContentLengthLong();
            int total = 0;
            try (InputStream in = con.getInputStream(); FileOutputStream fo = new FileOutputStream(out)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > MAX_DOWNLOAD) throw new IOException("el archivo es demasiado grande");
                    fo.write(buf, 0, n);
                }
            }
            if (expected > 0 && total != expected) {
                throw new IOException("descarga incompleta (" + total / 1024 + " de " + expected / 1024 + " KB)");
            }
            if (out.length() < 1024) throw new IOException("archivo vacío");
        } finally {
            con.disconnect();
        }
    }

    /** Lee el post desde FxTwitter: {code, tweet: {media: {videos: [...], photos: [...]}}}. */
    private static List<Media> fetchFx(String id) throws IOException {
        HttpURLConnection con = open("https://api.fxtwitter.com/status/" + id);
        try {
            int code = con.getResponseCode();
            if (code == 404) throw new IOException("no encontré el post (¿es público?)");
            if (code != 200) throw new IOException("error " + code);
            JSONObject o = new JSONObject(readText(con.getInputStream()));
            JSONObject tweet = o.optJSONObject("tweet");
            if (tweet == null) throw new IOException("respuesta sin datos del post");
            List<Media> out = new ArrayList<>();
            collectFx(tweet, out);
            JSONObject quote = tweet.optJSONObject("quote");
            if (out.isEmpty() && quote != null) collectFx(quote, out);
            for (Media m : out) m.fromFx = true;
            return out;
        } catch (JSONException e) {
            throw new IOException("respuesta inesperada");
        } finally {
            con.disconnect();
        }
    }

    private static void collectFx(JSONObject tweet, List<Media> out) {
        JSONObject media = tweet.optJSONObject("media");
        if (media == null) return;
        JSONArray videos = media.optJSONArray("videos");
        if (videos != null) for (int i = 0; i < videos.length(); i++) {
            JSONObject v = videos.optJSONObject(i);
            if (v == null) continue;
            List<String> urls = new ArrayList<>();
            JSONArray formats = v.optJSONArray("formats");
            if (formats != null) urls.addAll(rankMp4(formats, "container", "mp4", "bitrate", true));
            String main = v.optString("url", null);
            if (main != null && !urls.contains(main) && main.contains(".mp4")) urls.add(main);
            if (!urls.isEmpty()) out.add(new Media(true, "gif".equals(v.optString("type")), urls));
        }
        JSONArray photos = media.optJSONArray("photos");
        if (photos != null) for (int i = 0; i < photos.length(); i++) {
            JSONObject ph = photos.optJSONObject(i);
            String u = ph == null ? null : ph.optString("url", null);
            if (u != null && "photo".equals(ph.optString("type", "photo"))) out.add(new Media(false, false, u));
        }
    }

    // ---- interno ----

    static String tweetId(String link) throws IOException {
        if (link == null) return null;
        String s = link.trim();
        Matcher m = STATUS.matcher(s);
        if (m.find()) return m.group(1);
        m = STATUS_LOOSE.matcher(s);
        if (m.find()) return m.group(1);
        m = TCO.matcher(s);
        if (m.find()) { // links cortos t.co: seguir la redirección
            String target = redirectTarget(m.group());
            return target == null ? null : tweetId(target.equals(s) ? null : target);
        }
        return null;
    }

    private static String redirectTarget(String url) throws IOException {
        HttpURLConnection con = open(url);
        con.setInstanceFollowRedirects(false);
        try {
            int code = con.getResponseCode();
            if (code >= 300 && code < 400) return con.getHeaderField("Location");
            return null;
        } finally {
            con.disconnect();
        }
    }

    private static JSONObject fetchTweet(String id) throws IOException {
        IOException last = null;
        for (String token : new String[]{token(id), "a"}) {
            String url = "https://cdn.syndication.twimg.com/tweet-result?id=" + id + "&lang=es&token=" + token;
            HttpURLConnection con = open(url);
            try {
                int code = con.getResponseCode();
                if (code == 404) throw new IOException("No encontré el post. ¿Es público y sigue existiendo?");
                if (code != 200) {
                    last = new IOException("X respondió con error " + code + ". Probá de nuevo en un rato.");
                    continue;
                }
                String body = readText(con.getInputStream());
                if (body.trim().isEmpty() || body.trim().equals("{}")) {
                    last = new IOException("No pude leer el post (puede ser privado o con restricción de edad).");
                    continue;
                }
                JSONObject o = new JSONObject(body);
                if ("TweetTombstone".equals(o.optString("__typename"))) {
                    throw new IOException("Ese post no está disponible (borrado, privado o restringido).");
                }
                return o;
            } catch (JSONException e) {
                last = new IOException("X devolvió una respuesta inesperada. Puede que hayan cambiado el servicio.");
            } finally {
                con.disconnect();
            }
        }
        throw last != null ? last : new IOException("No se pudo leer el post");
    }

    private static void collect(JSONObject tweet, List<Media> out) {
        JSONArray details = tweet.optJSONArray("mediaDetails");
        if (details == null) return;
        for (int i = 0; i < details.length(); i++) {
            JSONObject d = details.optJSONObject(i);
            if (d == null) continue;
            String type = d.optString("type");
            if ("photo".equals(type)) {
                String u = d.optString("media_url_https", null);
                if (u != null) out.add(new Media(false, false, u + (u.contains("?") ? "&" : "?") + "name=large"));
            } else if ("video".equals(type) || "animated_gif".equals(type)) {
                JSONObject info = d.optJSONObject("video_info");
                JSONArray vars = info == null ? null : info.optJSONArray("variants");
                List<String> urls = vars == null ? new ArrayList<String>() : rankMp4(vars, "content_type", "mp4", "bitrate", false);
                if (!urls.isEmpty()) out.add(new Media(true, "animated_gif".equals(type), urls));
            }
        }
    }

    /**
     * Ordena las variantes MP4: primero la de mayor calidad sin pasar ~2,5 Mbps (sobra para 512 px),
     * después las demás de menor a mayor como alternativas. Evita HEVC/AV1 si hay H.264.
     */
    private static List<String> rankMp4(JSONArray vars, String typeKey, String mustContain, String rateKey, boolean fx) {
        List<long[]> ok = new ArrayList<>();
        List<String> urls = new ArrayList<>();
        for (int i = 0; i < vars.length(); i++) {
            JSONObject v = vars.optJSONObject(i);
            if (v == null) continue;
            String type = v.optString(typeKey, v.optString("type", ""));
            String url = v.optString("url", v.optString("src", null));
            if (url == null || !type.contains(mustContain)) continue;
            if (fx) {
                String codec = v.optString("codec", "h264");
                if (!codec.isEmpty() && !codec.equals("h264")) continue;
            }
            urls.add(url);
            ok.add(new long[]{v.optLong(rateKey, 0), urls.size() - 1});
        }
        java.util.Collections.sort(ok, (a, b) -> {
            boolean ia = a[0] <= MAX_VIDEO_BITRATE, ib = b[0] <= MAX_VIDEO_BITRATE;
            if (ia != ib) return ia ? -1 : 1;
            return ia ? Long.compare(b[0], a[0]) : Long.compare(a[0], b[0]);
        });
        List<String> out = new ArrayList<>();
        for (long[] o : ok) out.add(urls.get((int) o[1]));
        return out;
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
        con.setConnectTimeout(15000);
        con.setReadTimeout(30000);
        con.setRequestProperty("User-Agent", UA);
        return con;
    }

    private static void check(HttpURLConnection con) throws IOException {
        int code = con.getResponseCode();
        if (code != 200) throw new IOException("No se pudo descargar (error " + code + ")");
    }

    private static String readText(InputStream in) throws IOException {
        try (InputStream is = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = is.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > 4 * 1024 * 1024) throw new IOException("Respuesta demasiado grande");
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    /**
     * Token que pide el servicio de posts incrustados: ((id / 1e15) * π) en base 36,
     * sin ceros ni punto. Replica Number.prototype.toString(36) de JavaScript (V8).
     */
    static String token(String id) {
        double v = (Double.parseDouble(id) / 1e15) * Math.PI;
        return toRadix36(v).replaceAll("(0+|\\.)", "");
    }

    static String toRadix36(double value) {
        final String chars = "0123456789abcdefghijklmnopqrstuvwxyz";
        final int radix = 36;
        double integer = Math.floor(value);
        double fraction = value - integer;
        double delta = 0.5 * (Math.nextUp(value) - value);
        delta = Math.max(Double.MIN_VALUE, delta);
        StringBuilder frac = new StringBuilder();
        if (fraction >= delta) {
            do {
                fraction *= radix;
                delta *= radix;
                int digit = (int) fraction;
                frac.append(chars.charAt(digit));
                fraction -= digit;
                if (fraction > 0.5 || (fraction == 0.5 && (digit & 1) == 1)) {
                    if (fraction + delta > 1) {
                        // redondear hacia arriba propagando el acarreo
                        while (true) {
                            if (frac.length() == 0) {
                                integer += 1;
                                break;
                            }
                            char ch = frac.charAt(frac.length() - 1);
                            frac.setLength(frac.length() - 1);
                            int d = ch > '9' ? ch - 'a' + 10 : ch - '0';
                            if (d + 1 < radix) {
                                frac.append(chars.charAt(d + 1));
                                break;
                            }
                        }
                        break;
                    }
                }
            } while (fraction >= delta);
        }
        String intPart = Long.toString((long) integer, radix);
        return frac.length() == 0 ? intPart : intPart + "." + frac;
    }
}
