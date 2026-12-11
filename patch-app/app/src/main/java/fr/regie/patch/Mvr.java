package fr.regie.patch;

import android.content.ContentResolver;
import android.net.Uri;
import android.util.Xml;

import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Lecture d'un fichier MVR (My Virtual Rig, DIN SPEC 15800) : une archive zip
 * qui porte GeneralSceneDescription.xml et les GDTF des appareils. On accepte
 * aussi ce XML seul (export « patch » de certains logiciels).
 *
 * Chaque &lt;Fixture&gt; donne son nom, son numéro (FixtureID), son fichier GDTF,
 * son mode et son adresse. L'adresse MVR est absolue (513 = U2·1) ou écrite
 * « univers.adresse ». Seule la première liaison DMX (break 0) compte.
 * Les GDTF embarquées sont lues comme un import GDTF : leurs modes donnent
 * l'empreinte et la mise en évidence.
 */
public class Mvr {

    private static final class Fx {
        String nom = "", id = "", spec = "", mode = "", adresse = null;
        int unit = 0;
    }

    public static String lire(ContentResolver cr, Uri uri) {
        InputStream in = null;
        try {
            in = cr.openInputStream(uri);
            if (in == null) return erreur("fichier illisible");
            byte[] tout = lireTout(in);
            if (tout.length > 1 && tout[0] == 'P' && tout[1] == 'K') return archive(tout);
            return analyser(new ByteArrayInputStream(tout), new HashMap<String, JSONObject>());
        } catch (OutOfMemoryError e) {
            return erreur("fichier trop lourd pour le téléphone");
        } catch (Exception ex) {
            return erreur("lecture impossible — est-ce bien un fichier MVR ?");
        } finally {
            try { if (in != null) in.close(); } catch (Exception ignore) { }
        }
    }

    private static String archive(byte[] tout) throws Exception {
        byte[] scene = null;
        Map<String, JSONObject> gdtf = new HashMap<String, JSONObject>();
        ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(tout));
        ZipEntry e;
        while ((e = z.getNextEntry()) != null) {
            String nom = e.getName();
            if (nom == null || e.isDirectory()) continue;
            String bas = nom.toLowerCase(java.util.Locale.ROOT);
            if (bas.endsWith("generalscenedescription.xml")) scene = lireTout(z);
            else if (bas.endsWith(".gdtf")) {
                try {
                    JSONObject g = new JSONObject(gdtfDe(lireTout(z)));
                    if (g.optBoolean("pret")) gdtf.put(base(nom), g);
                } catch (Exception ignore) { }      // une GDTF abîmée n'empêche pas le reste
            }
        }
        if (scene == null) return erreur("GeneralSceneDescription.xml introuvable — est-ce bien un fichier MVR ?");
        return analyser(new ByteArrayInputStream(scene), gdtf);
    }

    private static String gdtfDe(byte[] b) throws Exception {
        ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(b));
        ZipEntry e;
        while ((e = z.getNextEntry()) != null)
            if ("description.xml".equalsIgnoreCase(e.getName())) return Gdtf.analyser(z);
        return "{}";
    }

    private static String analyser(InputStream in, Map<String, JSONObject> gdtf) throws Exception {
        XmlPullParser p = Xml.newPullParser();
        p.setInput(in, null);
        List<Fx> pile = new ArrayList<Fx>();
        JSONArray apps = new JSONArray();
        boolean dansAdresses = false;
        int ev = p.getEventType();
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                String t = p.getName();
                Fx f = pile.isEmpty() ? null : pile.get(pile.size() - 1);
                if ("Fixture".equals(t)) {
                    Fx n = new Fx();
                    n.nom = val(p.getAttributeValue(null, "name"));
                    pile.add(n);
                } else if (f != null && "Addresses".equals(t)) {
                    dansAdresses = true;
                } else if (f != null && dansAdresses && "Address".equals(t)) {
                    String brk = p.getAttributeValue(null, "break");
                    String v = val(p.nextText());
                    if (f.adresse == null && (brk == null || brk.trim().equals("0") || brk.trim().isEmpty()))
                        f.adresse = v;
                } else if (f != null && "GDTFSpec".equals(t)) {
                    if (f.spec.isEmpty()) f.spec = val(p.nextText());
                } else if (f != null && "GDTFMode".equals(t)) {
                    if (f.mode.isEmpty()) f.mode = val(p.nextText());
                } else if (f != null && "FixtureID".equals(t)) {
                    if (f.id.isEmpty()) f.id = val(p.nextText());
                } else if (f != null && "FixtureIDNumeric".equals(t)) {
                    String v = val(p.nextText());
                    if (f.id.isEmpty() && !v.equals("0")) f.id = v;
                } else if (f != null && "UnitNumber".equals(t)) {
                    f.unit = entier(p.nextText(), 0);
                }
            } else if (ev == XmlPullParser.END_TAG) {
                String t = p.getName();
                if ("Addresses".equals(t)) dansAdresses = false;
                else if ("Fixture".equals(t) && !pile.isEmpty()) {
                    Fx f = pile.remove(pile.size() - 1);
                    int[] ua = adresse(f.adresse);
                    JSONObject j = new JSONObject();
                    j.put("nom", f.nom);
                    j.put("id", f.id);
                    j.put("unit", f.unit);
                    j.put("spec", base(f.spec));
                    j.put("mode", f.mode);
                    if (ua != null) { j.put("u", ua[0]); j.put("adr", ua[1]); }
                    apps.put(j);
                }
            }
            ev = p.next();
        }
        if (apps.length() == 0) return erreur("aucun appareil dans ce fichier");
        JSONObject types = new JSONObject();
        for (Map.Entry<String, JSONObject> x : gdtf.entrySet()) types.put(x.getKey(), x.getValue());
        JSONObject o = new JSONObject();
        o.put("pret", true);
        o.put("mvr", true);
        o.put("appareils", apps);
        o.put("gdtf", types);
        return o.toString();
    }

    /** « 513 » → U2·1 ; « 2.1 » → U2·1. null si absente ou hors bornes. */
    static int[] adresse(String s) {
        if (s == null || s.trim().isEmpty()) return null;
        s = s.trim();
        try {
            int u, a;
            int pt = s.indexOf('.');
            if (pt > 0) {
                u = Integer.parseInt(s.substring(0, pt).trim());
                a = Integer.parseInt(s.substring(pt + 1).trim());
            } else {
                int v = Integer.parseInt(s);
                if (v < 1) return null;
                u = (v - 1) / 512 + 1;
                a = (v - 1) % 512 + 1;
            }
            if (u < 1 || a < 1 || a > 512) return null;
            return new int[] { u, a };
        } catch (NumberFormatException e) { return null; }
    }

    /** Nom de fichier sans dossier, tel que GDTFSpec le cite. */
    private static String base(String chemin) {
        if (chemin == null) return "";
        String s = chemin.replace('\\', '/');
        int i = s.lastIndexOf('/');
        return (i >= 0 ? s.substring(i + 1) : s).trim();
    }

    private static byte[] lireTout(InputStream in) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] t = new byte[16384];
        int n;
        while ((n = in.read(t)) > 0) b.write(t, 0, n);
        return b.toByteArray();
    }

    private static int entier(String s, int defaut) {
        try { return s == null ? defaut : Integer.parseInt(s.trim()); }
        catch (NumberFormatException e) { return defaut; }
    }

    private static String val(String s) { return s == null ? "" : s.trim(); }

    private static String erreur(String message) {
        try {
            JSONObject o = new JSONObject();
            o.put("erreur", message);
            return o.toString();
        } catch (Exception e) { return "{\"erreur\":\"inconnue\"}"; }
    }
}
