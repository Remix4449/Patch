package fr.regie.patch;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.zip.Inflater;

/**
 * Les noms de la bibliothèque d'appareils de l'Eos, lus chez ETC.
 *
 * La bibliothèque est un zip de 220 Mo en téléchargement libre. Un seul de ses
 * fichiers porte les noms et le nombre de canaux (release_fix.idx, 6 Mo) : on
 * lit le sommaire du zip, puis ce fichier-là seulement. C'est du JSON
 * compressé en LZ4 après un petit en-tête.
 *
 * Rien n'est gardé ni redistribué : la page y prend les noms des appareils du
 * parc et du patch, et c'est tout.
 */
class Biblio {
    static final String VERSION = "3.3.11.8";
    static final String ADRESSE = "https://profiles.etcconnect.com/EOS_Fixture_Libraries/EOS_FixtureLib_"
            + VERSION + ".zip";
    private static final String FICHIER = "FixtureData/release_fix.idx";
    private static final int MAX = 128 << 20;

    private final Maj maj;
    private volatile String etat = "repos", message = "", noms = "";
    private volatile long recus = 0, taille = 0;

    Biblio(Maj m) { maj = m; }

    synchronized void lire() {
        if ("lecture".equals(etat)) return;
        etat = "lecture"; message = ""; noms = ""; recus = 0; taille = 0;
        Thread t = new Thread(() -> {
            try {
                noms = extraire(json(telecharger()));
                if (noms.isEmpty()) throw new IOException("bibliothèque illisible");
                etat = "fini";
            } catch (OutOfMemoryError e) {
                message = "mémoire insuffisante"; etat = "erreur";
            } catch (java.net.UnknownHostException e) {
                message = "pas d'accès à internet"; etat = "erreur";
            } catch (Exception e) {
                message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                etat = "erreur";
            }
        }, "eos-biblio");
        t.setDaemon(true);
        t.start();
    }

    String etat() {
        try {
            return new JSONObject().put("etat", etat).put("message", message).put("version", VERSION)
                .put("recus", recus).put("taille", taille).toString();
        } catch (Exception e) { return "{}"; }
    }

    /** Une ligne par modèle : constructeur, modèle, puis « nom:canaux » par mode. Rendu une fois. */
    synchronized String noms() { String s = noms; noms = ""; return s; }

    /* ----------------------------- téléchargement ------------------------ */

    private HttpURLConnection ouvrir(String plage) throws Exception {
        HttpURLConnection c = maj.internet(ADRESSE, plage);
        int code = c.getResponseCode();
        if (code == 206) return c;
        c.disconnect();
        throw new IOException(code == 200 ? "le site d'ETC n'envoie que la bibliothèque entière"
            : "le site d'ETC répond " + code);
    }

    private static int u16(byte[] b, int i) { return (b[i] & 255) | (b[i + 1] & 255) << 8; }
    private static long u32(byte[] b, int i) { return u16(b, i) | (long) u16(b, i + 2) << 16; }

    private byte[] telecharger() throws Exception {
        byte[] fin;
        long debut;
        HttpURLConnection c = ouvrir("bytes=-65536");
        try (InputStream in = c.getInputStream()) {
            String r = c.getHeaderField("Content-Range");
            debut = Long.parseLong(r.substring(r.indexOf(' ') + 1, r.indexOf('-')).trim());
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] t = new byte[16384];
            for (int n; (n = in.read(t)) > 0; ) o.write(t, 0, n);
            fin = o.toByteArray();
        } finally { c.disconnect(); }
        int e = fin.length - 22;
        while (e >= 0 && u32(fin, e) != 0x06054b50L) e--;
        if (e < 0) throw new IOException("bibliothèque illisible");
        long s = u32(fin, e + 16) - debut;
        if (s < 0 || s > e) throw new IOException("bibliothèque illisible");
        for (int i = (int) s; i + 46 <= e && u32(fin, i) == 0x02014b50L; ) {
            int nom = u16(fin, i + 28);
            if (FICHIER.equals(new String(fin, i + 46, nom, StandardCharsets.UTF_8)))
                return fichier(u32(fin, i + 42), u16(fin, i + 10), u32(fin, i + 20), u32(fin, i + 24));
            i += 46 + nom + u16(fin, i + 30) + u16(fin, i + 32);
        }
        throw new IOException("noms absents de la bibliothèque");
    }

    private byte[] fichier(long ou, int methode, long serre, long clair) throws Exception {
        if (methode != 8 || clair > MAX || serre > MAX) throw new IOException("format de bibliothèque inconnu");
        taille = serre;
        HttpURLConnection c = ouvrir("bytes=" + ou + "-" + (ou + 30 + 4096 + serre));
        Inflater z = new Inflater(true);
        try (InputStream in = c.getInputStream()) {
            byte[] tete = new byte[30], t = new byte[32768], out = new byte[(int) clair];
            plein(in, tete, 30);
            int saut = u16(tete, 26) + u16(tete, 28);
            plein(in, new byte[saut], saut);
            int fait = 0;
            while (fait < out.length && !z.finished()) {
                if (z.needsInput()) {
                    int n = in.read(t);
                    if (n <= 0) throw new IOException("téléchargement coupé");
                    recus = Math.min(serre, recus + n);
                    z.setInput(t, 0, n);
                }
                fait += z.inflate(out, fait, out.length - fait);
            }
            if (fait < out.length) throw new IOException("téléchargement coupé");
            return out;
        } finally { z.end(); c.disconnect(); }
    }

    private static void plein(InputStream in, byte[] b, int n) throws IOException {
        for (int i = 0, k; i < n; i += k)
            if ((k = in.read(b, i, n - i)) <= 0) throw new IOException("téléchargement coupé");
    }

    /* ------------------------------- lecture ----------------------------- */

    /** En-tête : deux chaînes terminées par un zéro, puis la taille en clair
     *  sur 4 octets (poids fort d'abord), juste avant le bloc LZ4. */
    static byte[] json(byte[] b) throws IOException {
        byte[] cle = "{\"date\"".getBytes(StandardCharsets.US_ASCII);
        for (int i = 5; i < 200; i++) {
            int k = 0;
            while (k < cle.length && b[i + k] == cle[k]) k++;
            if (k < cle.length) continue;
            int d = i - 1;                             // l'octet de commande LZ4
            while (d > 4 && (b[d] & 0xf0) != 0xf0) d--;   // sa longueur peut suivre
            long n = (b[d - 4] & 255L) << 24 | (b[d - 3] & 255) << 16 | (b[d - 2] & 255) << 8 | (b[d - 1] & 255);
            if (n <= 0 || n > MAX) break;
            return lz4(b, d, (int) n);
        }
        throw new IOException("format de bibliothèque inconnu");
    }

    private static byte[] lz4(byte[] b, int i, int taille) throws IOException {
        byte[] o = new byte[taille];
        int p = 0;
        try {
            while (i < b.length && p < taille) {
                int t = b[i++] & 255, l = t >> 4, c;
                if (l == 15) do { c = b[i++] & 255; l += c; } while (c == 255);
                System.arraycopy(b, i, o, p, l);
                i += l; p += l;
                if (p >= taille || i >= b.length) break;
                int d = u16(b, i), m = t & 15;
                i += 2;
                if (m == 15) do { c = b[i++] & 255; m += c; } while (c == 255);
                m += 4;
                if (d == 0) throw new IOException("bibliothèque illisible");
                for (int q = p - d; m > 0; m--) o[p++] = o[q++];
            }
        } catch (IndexOutOfBoundsException e) { throw new IOException("bibliothèque illisible"); }
        if (p != taille) throw new IOException("bibliothèque illisible");
        return o;
    }

    /**
     * Relève les noms sans construire les 30 Mo de JSON en objets. Les clés
     * sont triées dans le fichier : constructeur, puis modèle, puis dans
     * chaque mode « name » avant « total_footprint ». Les modes portent aussi
     * « manufacturer » et « model », mais en nombres.
     */
    static String extraire(byte[] j) {
        StringBuilder s = new StringBuilder(4 << 20);
        String marque = "", nom = null;
        int n = j.length;
        for (int i = 0; i < n; i++) {
            if (j[i] == '\\') { i++; continue; }
            if (j[i] != '"') continue;
            int f = fin(j, i + 1);
            if (f + 2 >= n) break;
            if (j[f + 1] == ':') {
                int v = f + 2;
                if (j[v] == '"') {
                    int g = fin(j, v + 1);
                    if (est(j, i, f, "manufacturer")) marque = mot(j, v + 1, g);
                    else if ("Fixture_Internal_Parts".equals(marque)) nom = null;   // morceaux, pas des appareils
                    else if (est(j, i, f, "model")) s.append(s.length() > 0 ? "\n" : "").append(marque).append('\t').append(mot(j, v + 1, g));
                    else if (est(j, i, f, "name")) nom = mot(j, v + 1, g);
                    f = g;
                } else if (nom != null && est(j, i, f, "total_footprint")) {
                    int k = 0;
                    while (v < n && j[v] >= '0' && j[v] <= '9') k = k * 10 + j[v++] - '0';
                    s.append('\t').append(nom).append(':').append(k);
                    nom = null;
                }
            }
            i = f;
        }
        return s.toString();
    }

    private static int fin(byte[] j, int i) {
        while (i < j.length && j[i] != '"') i += j[i] == '\\' ? 2 : 1;
        return i;
    }

    private static boolean est(byte[] j, int i, int f, String cle) {
        if (f - i - 1 != cle.length()) return false;
        for (int k = 0; k < cle.length(); k++) if (j[i + 1 + k] != cle.charAt(k)) return false;
        return true;
    }

    private static String mot(byte[] j, int a, int b) {
        return new String(j, a, b - a, StandardCharsets.UTF_8).replace("\\", "").replace('\t', ' ');
    }
}
