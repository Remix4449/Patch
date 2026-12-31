package fr.regie.patch;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Dialogue avec une console ETC Eos : lecture du patch, envoi de lignes de
 * commande dans l'écran Patch, réveil par le réseau.
 *
 * OSC sur TCP, port 3032, paquets précédés de leur longueur (OSC 1.0) : le
 * réglage d'origine de l'Eos. Tout passe par un utilisateur OSC à part
 * (UTILISATEUR), qui a sa propre ligne de commande et son propre affichage :
 * l'écran de la console ne bouge pas.
 *
 * Le danger est qu'une ligne de patch arrive dans l'écran Live, où « Chan 5 At
 * 50 » allume un projecteur. On ouvre donc Patch, on vérifie sur l'écho de la
 * ligne de commande que l'affichage a changé, et on revérifie à chaque ligne ;
 * au moindre doute on s'arrête.
 */
class Eos {
    static final int PORT = 3032, UTILISATEUR = 9;
    private static final String LIGNE = "/eos/out/user/" + UTILISATEUR + "/cmd";

    private volatile String etat = "repos", message = "", version = "", reveil = "";
    private volatile int fait = 0, total = 0;
    private volatile boolean stop = false;
    private volatile JSONArray patch = new JSONArray(), erreurs = new JSONArray();
    private volatile Socket prise;
    private final Reseau reseau;

    Eos(Reseau r) { reseau = r; }

    /* ------------------------------ commandes --------------------------- */

    /** Lit le patch de la console, sans rien y changer. */
    void lire(String adresse) { lancer(adresse, null); }

    /** Tape les lignes (tableau JSON de { cmd } ou { osc, texte }), puis relit le patch. */
    void envoyer(String adresse, String lignes) {
        try { lancer(adresse, new JSONArray(lignes)); }
        catch (Exception e) { if (!occupe()) { etat = "erreur"; message = "liste illisible"; } }
    }

    void annuler() { stop = true; }

    private boolean occupe() { return "lecture".equals(etat) || "envoi".equals(etat); }

    private synchronized void lancer(final String adresse, final JSONArray lignes) {
        if (occupe()) return;
        etat = lignes == null ? "lecture" : "envoi";
        message = ""; fait = 0; total = 0; stop = false;
        patch = new JSONArray(); erreurs = new JSONArray();
        Thread t = new Thread(() -> {
            try (Socket s = new Socket()) {
                prise = s;
                String h = adresse.trim();
                int port = PORT, i = h.lastIndexOf(':');
                if (i > 0) { port = Integer.parseInt(h.substring(i + 1).trim()); h = h.substring(0, i).trim(); }
                s.setTcpNoDelay(true);
                try { s.connect(new InetSocketAddress(h, port), 4000); }
                catch (IOException e) { throw new Joindre(pourquoi(e, h, port)); }
                Lien l = new Lien(s);
                if (lignes != null) ecrire(l, lignes);
                patch = lirePatch(l);
                etat = lignes == null ? "lu" : "fini";
            } catch (NumberFormatException e) {
                echec("adresse mal écrite");
            } catch (Joindre e) {
                echec(e.getMessage());
            } catch (Exception e) {
                echec(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            } finally { prise = null; }
        }, "eos");
        t.setDaemon(true);
        t.start();
    }

    private static class Joindre extends IOException { Joindre(String m) { super(m); } }

    /**
     * Dit laquelle des trois choses manque : le réseau, la console, ou l'OSC.
     * Un refus de connexion ou un ping qui revient prouve que la console est là.
     */
    private String pourquoi(IOException e, String h, int port) {
        String m = String.valueOf(e.getMessage()).toUpperCase(Locale.ROOT);
        String osc = "l'OSC y est fermé. Le logiciel Eos doit être lancé ; dans ses réglages réseau, activer « UDP Strings & OSC » sur la bonne carte, "
            + "puis OSC RX et OSC TX dans Show Control";
        if (m.contains("REFUSED")) return "l'adresse " + h + " répond, mais refuse le port " + port + " : " + osc;
        if (m.contains("EPERM") || m.contains("EACCES") || m.contains("NOT PERMITTED")) return "le téléphone bloque l'accès au réseau, VPN actif ?";
        String ici = reseau == null || !reseau.pret() ? "pas de Wi-Fi sur le téléphone"
            : "Patch est en " + reseau.ip + "/" + reseau.prefixe;
        boolean la = false, dehors = false;
        try {
            InetAddress a = InetAddress.getByName(h);
            if (reseau != null && reseau.pret())
                dehors = !Rdmnet.memeReseau(a.getHostAddress(), reseau.ip, reseau.prefixe);
            la = a.isReachable(2000);
        } catch (Exception ignore) { }
        if (la) return "l'adresse " + h + " répond, mais pas sur le port " + port + " : " + osc;
        return "rien ne répond en " + h + " (" + ici + (dehors
            ? "). Ce n'est pas le même réseau que la console : vérifier le Wi-Fi ou le masque"
            : "). Vérifier que la console est allumée et son adresse dans Shell > Settings > Network. Eos Nomad sur PC : autoriser Eos dans le pare-feu Windows");
    }

    private void echec(String m) { message = m; etat = "erreur"; }

    String etat() {
        try {
            return new JSONObject().put("etat", etat).put("message", message).put("version", version)
                .put("fait", fait).put("total", total).put("patch", patch).put("erreurs", erreurs)
                .put("reveil", reveil).toString();
        } catch (Exception e) { return "{}"; }
    }

    void fermer() {
        stop = true;
        Socket s = prise;
        if (s != null) try { s.close(); } catch (IOException ignore) { }
    }

    /* ------------------------------- lecture ---------------------------- */

    private JSONArray lirePatch(Lien l) throws Exception {
        l.envoyer("/eos/get/version");
        l.envoyer("/eos/get/patch/count");
        int n = -1;
        long fin = System.currentTimeMillis() + 4000;
        while (n < 0 && System.currentTimeMillis() < fin) {
            Msg m = l.recevoir(300);
            if (m == null) continue;
            if (m.adr.equals("/eos/out/get/version")) version = m.texte(0);
            if (m.adr.equals("/eos/out/get/patch/count")) n = m.entier(0);
        }
        if (n < 0) throw new IOException("la console accepte la connexion mais ne répond pas : "
            + "activer OSC RX et OSC TX (Setup > System > Show Control > OSC)");
        if ("lecture".equals(etat)) { total = n; fait = 0; }
        JSONArray r = new JSONArray();
        List<String> parts = new ArrayList<>();     // parties à demander en plus
        java.util.Set<String> vus = new java.util.HashSet<>();
        for (int i = 0; i < n; i += 40) {
            List<String> dem = new ArrayList<>();
            for (int k = i; k < Math.min(n, i + 40); k++) dem.add("index/" + k);
            lot(l, dem, r, vus, parts);
        }
        parts.removeAll(vus);
        for (int i = 0; i < parts.size(); i += 40)
            lot(l, parts.subList(i, Math.min(parts.size(), i + 40)), r, vus, null);
        return r;
    }

    private void lot(Lien l, List<String> dem, JSONArray r, java.util.Set<String> vus, List<String> parts)
            throws Exception {
        for (String d : dem) {
            if (d.startsWith("index/")) l.envoyer("/eos/get/patch/index", Integer.parseInt(d.substring(6)));
            else l.envoyer("/eos/get/patch/" + d);
        }
        int recus = 0;
        long dernier = System.currentTimeMillis();
        while (recus < dem.size() && System.currentTimeMillis() - dernier < 2500) {
            if (stop) throw new IOException("arrêté");
            Msg m = l.recevoir(300);
            if (m == null || !m.adr.startsWith("/eos/out/get/patch/")) continue;
            String[] c = m.adr.split("/");          // "", eos, out, get, patch, circuit, partie, list, i, n
            /* « /eos/out/get/patch/12/1 » sans liste : la place existe, vide. */
            if (c.length <= 7 && !"count".equals(c[c.length - 1])) { recus++; continue; }
            if (c.length < 10 || !"list".equals(c[7]) || !"0".equals(c[8]) || m.args.size() < 6) continue;
            dernier = System.currentTimeMillis();
            recus++;
            String cle = c[5] + "/" + c[6];
            if (!vus.add(cle)) continue;
            int adr = m.entier(5), nb = m.args.size() > 20 ? m.entier(19) : 1, fin = m.args.size() > 20 ? m.entier(20) : adr;
            r.put(new JSONObject().put("c", Integer.parseInt(c[5])).put("p", Integer.parseInt(c[6]))
                .put("nom", m.texte(2)).put("marque", m.texte(3)).put("type", m.texte(4))
                .put("adr", adr).put("fin", Math.max(adr, fin)));
            if ("lecture".equals(etat)) fait = r.length();
            if (parts != null) for (int p = 2; p <= nb; p++) parts.add(c[5] + "/" + p);
        }
        /* Une lecture partielle ferait passer un circuit pour libre. */
        if (recus < dem.size()) throw new IOException("lecture incomplète du patch de la console, réessayer");
    }

    /* ------------------------------- écriture --------------------------- */

    private void ecrire(Lien l, JSONArray lignes) throws Exception {
        total = lignes.length();
        forme = -1; formeType = -1;
        touche(l, "live");
        String live = prefixe(taper(l, "Chan 1", false));
        touche(l, "patch");
        touche(l, "patch");
        String pat = prefixe(taper(l, "Chan 2", false));
        String bas = pat.toLowerCase(Locale.ROOT);
        if (live.isEmpty() || pat.isEmpty() || pat.equals(live) || bas.startsWith("live") || bas.startsWith("blind")) {
            nettoyer(l);
            throw new IOException(live.isEmpty() && pat.isEmpty()
                ? "la console ne renvoie pas sa ligne de commande : activer OSC TX. Rien n'a été écrit."
                : "l'écran Patch de la console ne s'est pas ouvert (« " + pat + " »). Rien n'a été écrit.");
        }
        try {
            for (int i = 0; i < lignes.length(); i++) {
                if (stop) throw new IOException("arrêté après " + i + " lignes sur " + total);
                JSONObject o = lignes.getJSONObject(i);
                if (o.has("osc")) {
                    l.envoyer(o.getString("osc"), o.optString("texte"));
                    pause(l, 40);
                } else {
                    boolean adr = o.has("adr");
                    String cmd = o.getString("cmd");
                    Msg m = adr ? adresser(l, cmd, o.getInt("c"), o.getInt("p"), o.getInt("adr"), pat)
                                : o.has("type") ? typer(l, cmd, o.getInt("c"), o.getInt("p"), o.getString("type"), pat)
                                : taper(l, cmd + " #", true);
                    if (m == null) throw new IOException("la console ne répond plus, arrêt après " + i + " lignes sur " + total);
                    if (!prefixe(m).equals(pat))
                        throw new IOException("la console a quitté l'écran Patch, arrêt après " + i + " lignes sur " + total);
                    String t = m.texte(0);
                    if (question(m)) {
                        /* On ne répond oui que si l'application l'a demandé pour
                           cette ligne, et pour le circuit que la console nomme. */
                        if (!accord(t, o.optInt("adr"), o.optJSONArray("ecrase"))) {
                            erreurs.put(new JSONObject().put("cmd", cmd).put("reponse", t).put("question", true)
                                .put("c", o.optInt("c")).put("p", o.optInt("p")).put("adr", o.optInt("adr")));
                            fait = i + 1;
                            continue;
                        }
                        appui(l, "enter");
                        Msg r = echo(l, true);
                        if (r != null && !prefixe(r).equals(pat))
                            throw new IOException("la console a quitté l'écran Patch, arrêt après " + i + " lignes sur " + total);
                        if (r != null && (refusee(r) || question(r)))
                            erreurs.put(new JSONObject().put("cmd", cmd).put("reponse", r.texte(0)));
                    } else if (refusee(m))
                        erreurs.put(new JSONObject().put("cmd", cmd).put("reponse", t));
                }
                fait = i + 1;
            }
        } finally { nettoyer(l); }
    }

    /* Selon la langue et la version, l'Eos ne lit pas « At 164 » de la même
       façon : la console de Rémi, en français, répond « erreur de syntaxe ». On
       essaie donc plusieurs écritures sur la première adresse, dont l'appui sur
       les touches, qui ne dépend pas de la langue. Une écriture n'est retenue
       que si la console, relue, porte bien l'adresse ; elle sert pour la suite. */
    private static final String[] FORMES = { "At %d", "touches", "@ %d", "Address %d", "At %d/%d" };
    private int forme = -1;

    private Msg adresser(Lien l, String qui, int c, int p, int adr, String pat) throws Exception {
        if (forme >= 0) return essayer(l, qui, adr, forme);
        StringBuilder vu = new StringBuilder();
        for (int f = 0; f < FORMES.length; f++) {
            if (stop) throw new IOException("arrêté");
            Msg m = essayer(l, qui, adr, f);
            if (m != null && !prefixe(m).equals(pat)) return m;      // l'appelant arrête tout
            /* Une question de la console prouve que la ligne a été comprise. */
            if (m != null && (question(m) || !refusee(m) && adresseLue(l, c, p) == adr)) { forme = f; return m; }
            vu.append(vu.length() == 0 ? "" : " | ").append(m == null ? "pas de réponse" : m.texte(0));
        }
        throw new IOException("la console refuse toutes les écritures d'adresse, essayées sur « " + qui + " » : " + vu + ".");
    }

    private Msg essayer(Lien l, String qui, int adr, int f) throws IOException {
        if (f != 1) return taper(l, qui + " " + (f == 4
            ? String.format(Locale.ROOT, FORMES[f], (adr - 1) / 512 + 1, (adr - 1) % 512 + 1)
            : String.format(Locale.ROOT, FORMES[f], adr)) + " #", true);
        taper(l, qui, false);
        appui(l, "at");
        for (char k : String.valueOf(adr).toCharArray()) appui(l, String.valueOf(k));
        appui(l, "enter");
        return echo(l, true);
    }

    private int formeType = -1;

    /**
     * Donne son type à un circuit : en toutes lettres, sinon par la touche Type.
     * Un nom absent de la bibliothèque est ignoré sans un mot par la console :
     * seule la relecture dit si le type est pris.
     */
    private Msg typer(Lien l, String qui, int c, int p, String type, String pat) throws Exception {
        Msg der = null;
        for (int f = 0; f < 2; f++) {
            if (formeType >= 0 && f != formeType) continue;
            if (stop) throw new IOException("arrêté");
            Msg m;
            if (f == 0) m = taper(l, qui + " Type " + type + " #", true);
            else {
                taper(l, qui, false);
                appui(l, "type");
                l.envoyer("/eos/user/" + UTILISATEUR + "/cmd", type + " #");
                m = echo(l, true);
            }
            if (m != null && !prefixe(m).equals(pat)) return m;      // l'appelant arrête tout
            if (m != null) der = m;
            if (formeType >= 0) return der;
            Msg x = lire(l, c, p);
            if (x != null && norme(x.texte(3) + x.texte(4)).equals(norme(type))) { formeType = f; return m; }
        }
        return der;
    }

    private static String norme(String s) { return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", ""); }

    /** L'adresse que la console donne à cette partie de circuit, -1 sans réponse. */
    private int adresseLue(Lien l, int c, int p) throws IOException {
        Msg m = lire(l, c, p);
        return m == null ? -1 : m.entier(5);
    }

    private Msg lire(Lien l, int c, int p) throws IOException {
        pause(l, 100);
        String la = "/eos/out/get/patch/" + c + "/" + p;
        l.envoyer("/eos/get/patch/" + c + "/" + p);
        long fin = System.currentTimeMillis() + 1500;
        while (System.currentTimeMillis() < fin) {
            Msg m = l.recevoir(300);
            if (m == null) continue;
            if (m.adr.equals(la) || m.adr.startsWith(la + "/list/0/")) return m;
        }
        return null;
    }

    private static boolean refusee(Msg m) {
        String t = m.texte(0).toLowerCase(Locale.ROOT);
        return m.entier(1) == 1 || t.contains("error") || t.contains("erreur");
    }

    /** « Adresse déjà utilisée par le circuit 32, écraser ? » : la console attend un Enter. */
    private static boolean question(Msg m) {
        String t = m.texte(0).toLowerCase(Locale.ROOT).trim();
        return t.endsWith("?") || t.contains("confirm") || t.contains("overwrite");
    }

    /** Le circuit nommé après l'adresse est-il de ceux qu'on a accepté de dépatcher ? */
    static boolean accord(String t, int adr, JSONArray ecrase) {
        if (ecrase == null) return false;
        int i = t.lastIndexOf(String.valueOf(adr));
        java.util.regex.Matcher k = java.util.regex.Pattern.compile("\\d+").matcher(i < 0 ? t : t.substring(i + String.valueOf(adr).length()));
        if (!k.find()) return false;
        for (int j = 0; j < ecrase.length(); j++) if (k.group().equals(ecrase.optString(j))) return true;
        return false;
    }

    private void nettoyer(Lien l) {
        try {
            l.envoyer("/eos/user/" + UTILISATEUR + "/newcmd", "");
            touche(l, "live");
        } catch (Exception ignore) { }
    }

    private void touche(Lien l, String nom) throws IOException {
        appui(l, nom);
        pause(l, 250);
    }

    private void appui(Lien l, String nom) throws IOException {
        l.envoyer("/eos/user/" + UTILISATEUR + "/key/" + nom, 1f);
        l.envoyer("/eos/user/" + UTILISATEUR + "/key/" + nom, 0f);
    }

    /** Jette ce qui arrive pendant ms. */
    private void pause(Lien l, long ms) throws IOException {
        long fin = System.currentTimeMillis() + ms, r;
        while ((r = fin - System.currentTimeMillis()) > 0) l.recevoir((int) r);
    }

    /**
     * Tape une ligne et rend son dernier écho : la console en envoie plusieurs
     * (ligne vidée, puis tapée, puis validée), on attend donc 120 ms de calme.
     */
    private Msg taper(Lien l, String cmd, boolean valide) throws IOException {
        l.envoyer("/eos/user/" + UTILISATEUR + "/newcmd", cmd);
        return echo(l, valide);
    }

    private Msg echo(Lien l, boolean valide) throws IOException {
        Msg der = null;
        boolean ko = false;
        long fin = System.currentTimeMillis() + 2000;
        while (System.currentTimeMillis() < fin) {
            Msg m = l.recevoir(der == null ? 300 : 120);
            if (m == null) { if (der != null) break; continue; }
            if (!m.adr.equals(LIGNE)) continue;
            /* Une erreur passagère compte même si un écho propre la suit. */
            if (valide && refusee(m)) { der = m; ko = true; }
            else if (!ko) der = m;
        }
        return der;
    }

    /** « Patch Channel: Chan 5 » → « Patch Channel ». */
    private static String prefixe(Msg m) {
        if (m == null) return "";
        String t = m.texte(0);
        int i = t.indexOf(':');
        return i < 0 ? "" : t.substring(0, i).trim();
    }

    /* ------------------------------- réveil ----------------------------- */

    /** Wake-on-LAN : six FF puis seize fois l'adresse MAC, en diffusion sur le port 9. */
    void reveiller(final String mac, final String ip, final String diffusion) {
        reveil = "envoi";
        final byte[] m = mac(mac);
        if (m == null) { reveil = "adresse MAC mal écrite"; return; }
        Thread t = new Thread(() -> {
            byte[] p = new byte[102];
            for (int i = 0; i < 6; i++) p[i] = (byte) 0xFF;
            for (int i = 6; i < 102; i++) p[i] = m[i % 6];
            int partis = 0;
            String err = "";
            /* Lié à la carte du réseau lumière : sur un PC à deux cartes, la
               diffusion partirait sinon par la mauvaise. */
            try (DatagramSocket s = ip == null || ip.isEmpty() ? new DatagramSocket()
                    : new DatagramSocket(new InetSocketAddress(ip, 0))) {
                s.setBroadcast(true);
                for (int k = 0; k < 3; k++) {
                    for (String d : new String[]{ "255.255.255.255", diffusion }) {
                        if (d == null || d.isEmpty()) continue;
                        try { s.send(new DatagramPacket(p, p.length, InetAddress.getByName(d), 9)); partis++; }
                        catch (Exception e) { err = String.valueOf(e.getMessage()); }
                    }
                    Thread.sleep(150);
                }
            } catch (Exception e) { err = String.valueOf(e.getMessage()); }
            reveil = partis > 0 ? "ok" : "rien n'est parti : " + err;
        }, "eos-reveil");
        t.setDaemon(true);
        t.start();
    }

    static byte[] mac(String s) {
        String h = s == null ? "" : s.replaceAll("[\\s:.\\-]", "");
        if (!h.matches("[0-9a-fA-F]{12}")) return null;
        byte[] r = new byte[6];
        for (int i = 0; i < 6; i++) r[i] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
        return r;
    }

    /* -------------------------------- OSC ------------------------------- */

    static class Msg {
        String adr = "";
        final List<Object> args = new ArrayList<>();
        String texte(int i) { return i < args.size() ? String.valueOf(args.get(i)) : ""; }
        int entier(int i) {
            Object o = i < args.size() ? args.get(i) : null;
            return o instanceof Number ? ((Number) o).intValue() : Boolean.TRUE.equals(o) ? 1 : 0;
        }
    }

    private static class Lien {
        final Socket s;
        final DataInputStream in;
        final OutputStream out;
        /* Ce qui est lu d'un paquet encore incomplet : un délai dépassé au
           milieu ne doit pas décaler la suite du flux. */
        private final byte[] tete = new byte[4];
        private int nTete = 0, nCorps = 0;
        private byte[] corps;

        Lien(Socket s) throws IOException {
            this.s = s;
            in = new DataInputStream(new java.io.BufferedInputStream(s.getInputStream()));
            out = s.getOutputStream();
        }

        void envoyer(String adr, Object... args) throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            chaine(b, adr);
            StringBuilder t = new StringBuilder(",");
            for (Object a : args) t.append(a instanceof Integer ? 'i' : a instanceof Float ? 'f' : 's');
            chaine(b, t.toString());
            for (Object a : args) {
                if (a instanceof Integer) b.write(ByteBuffer.allocate(4).putInt((Integer) a).array());
                else if (a instanceof Float) b.write(ByteBuffer.allocate(4).putFloat((Float) a).array());
                else chaine(b, String.valueOf(a));
            }
            byte[] p = ByteBuffer.allocate(4 + b.size()).putInt(b.size()).put(b.toByteArray()).array();
            out.write(p);
            out.flush();
        }

        private static void chaine(ByteArrayOutputStream b, String s) throws IOException {
            byte[] o = s.getBytes(StandardCharsets.UTF_8);
            b.write(o);
            for (int i = 4 - o.length % 4; i > 0; i--) b.write(0);
        }

        /** Le message suivant, ou null si rien de complet n'arrive en ms. */
        Msg recevoir(int ms) throws IOException {
            s.setSoTimeout(Math.max(1, ms));
            try {
                while (nTete < 4) {
                    int n = in.read(tete, nTete, 4 - nTete);
                    if (n < 0) throw new IOException("la console a fermé la connexion");
                    nTete += n;
                }
                if (corps == null) {
                    int n = ByteBuffer.wrap(tete).getInt();
                    if (n < 0 || n > 1 << 20) throw new IOException("format OSC inattendu : régler l'OSC TCP de la console sur 1.0");
                    corps = new byte[n];
                    nCorps = 0;
                }
                while (nCorps < corps.length) {
                    int n = in.read(corps, nCorps, corps.length - nCorps);
                    if (n < 0) throw new IOException("la console a fermé la connexion");
                    nCorps += n;
                }
            } catch (SocketTimeoutException e) { return null; }
            byte[] c = corps;
            corps = null; nTete = 0;
            try { return decoder(c); } catch (RuntimeException e) { return new Msg(); }
        }

        private static Msg decoder(byte[] c) {
            Msg m = new Msg();
            ByteBuffer b = ByteBuffer.wrap(c);
            m.adr = lireChaine(b);
            if (!b.hasRemaining()) return m;
            String t = lireChaine(b);
            for (int i = 1; i < t.length(); i++) {
                char k = t.charAt(i);
                if (k == 'i') m.args.add(b.getInt());
                else if (k == 'f') m.args.add(b.getFloat());
                else if (k == 's' || k == 'S') m.args.add(lireChaine(b));
                else if (k == 'T') m.args.add(Boolean.TRUE);
                else if (k == 'F') m.args.add(Boolean.FALSE);
                else if (k == 'h') m.args.add(b.getLong());
                else if (k == 'd') m.args.add(b.getDouble());
                else if (k == 'N' || k == 'I') m.args.add("");
                else break;
            }
            return m;
        }

        private static String lireChaine(ByteBuffer b) {
            int d = b.position(), f = d;
            while (b.get(f) != 0) f++;
            String s = new String(b.array(), d, f - d, StandardCharsets.UTF_8);
            b.position(Math.min(b.limit(), d + ((f - d) / 4 + 1) * 4));
            return s;
        }
    }
}
