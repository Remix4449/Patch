package fr.regie.patch;

import java.io.ByteArrayOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * RDM des passerelles ETC Net3 par ACN (E1.17), le chemin du logiciel Concert.
 *
 * Ces nodes ne passent pas leur RDM en Art-Net. On les trouve dans l'annuaire
 * SLP, on ouvre une session SDT avec chacun, puis on lit et on écrit ses
 * propriétés en DMP. Les adresses viennent de l'écoute de Concert
 * (31 décembre 2026) : ce n'est pas une documentation d'ETC.
 *
 * Chaque appareil RDM occupe un bloc de 0x20 adresses. Le bloc sert aussi de
 * boîte aux lettres : on y pose une question ou un réglage RDM, le node
 * l'envoie sur la ligne et range la réponse à côté.
 *
 * Tout tourne tant que l'écran RDM interroge json() ; 15 s après, l'identification
 * restée en marche est arrêtée et les sessions sont rendues.
 */
public class EtcAcn implements Rdm.Transport {

    static final int NOM = 0x10000005, VALIDER = 0x1000000D, UNIVERS = 0x40000005,
            RDM = 0x40000003, NOMBRE = 0x4000000E, PAS = 0x20;
    static final int BLOCS = 0x20000000, NB_BLOCS = 256;
    /* Décalages dans le bloc d'un appareil. */
    static final int MARQUE = 0x00, SERIE = 0x01, MODELE = 0x04, CANAUX = 0x07, MODE = 0x08,
            ADRESSE = 0x09, SOUS = 0x0C, PID = 0x0D, TAILLE = 0x0E, DONNEE = 0x0F, ORDRE = 0x10,
            R_PID = 0x16, R_DONNEE = 0x18, R_CLASSE = 0x19, PORT = 0x1B;
    static final int[] LUS = { MARQUE, SERIE, MODELE, CANAUX, MODE, ADRESSE, PORT };

    private static final int OISIF_MS = 15000, CONFIRMER_MS = 4000, LIRE_MS = 2500;
    private static final byte[] PREAMBULE = { 0, 0x10, 0, 0, 'A', 'S', 'C', '-', 'E', '1', '.', '1', '7', 0, 0, 0 };
    private static final byte[] CID = octets(UUID.randomUUID().toString().replace("-", ""));

    public static class Sortie {
        public int n;
        public volatile int univers = -1, rdm = -1, nombre;      // -1 : pas encore lu
    }

    static class Bloc {
        long vu;
        final Map<Integer, byte[]> v = new HashMap<Integer, byte[]>();
    }

    public static class Node {
        public String cid = "", ip = "", local = "", modele = "";
        public int port;
        public volatile String nom = "", etat = "découvert", message = "";
        public volatile boolean travail;                         // un réglage de sortie est en cours
        public Sortie[] sorties = new Sortie[0];
        volatile long reessai;
        volatile Session session;
        final Map<Integer, Bloc> blocs = new HashMap<Integer, Bloc>();   // sous le verrou de la session
        public boolean pret() { Session s = session; return s != null && s.pret && !s.fermee; }
    }

    public final Map<String, Node> nodes = new ConcurrentHashMap<String, Node>();
    public volatile String info = "";

    private final Rdm rdm;
    private volatile long demande;
    private Thread fil;
    private int canalSuivant = 1000 + new Random().nextInt(50000);
    private int xid = new Random().nextInt(60000);

    public EtcAcn(Rdm r) { rdm = r; r.etc = this; }

    /* ------------------------------ marche ------------------------------- */

    /** L'écran est ouvert : lance la lecture, ou la prolonge. */
    public synchronized void suivre() {
        demande = System.currentTimeMillis();
        if (fil != null) return;
        fil = new Thread(new Runnable() { public void run() { tourner(); } }, "etc-acn");
        fil.setDaemon(true);
        fil.start();
    }

    private boolean oisif() { return System.currentTimeMillis() - demande > OISIF_MS; }

    private void tourner() {
        long chercher = 0;
        boolean arretDemande = false;
        while (true) {
            long t = System.currentTimeMillis();
            if (oisif()) {
                if (!arretDemande) {
                    arretDemande = true;
                    for (Rdm.Appareil a : rdm.appareils.values())
                        if ("ETC".equals(a.via) && a.identifie) rdm.regler(a.cle, "identifier", "0");
                }
                // La fermeture attend que l'arrêt de l'identification soit parti.
                if (!rdm.encours || t - demande > 4 * OISIF_MS) {
                    synchronized (this) {
                        if (oisif()) { fermerTout(); fil = null; return; }
                    }
                }
            } else {
                arretDemande = false;
                if (t >= chercher) {
                    if (nodes.isEmpty()) info = "Recherche des nodes ETC…";
                    try { chercher(); } catch (Exception e) { info = "Recherche impossible : " + e.getMessage(); }
                    if (nodes.isEmpty()) info = "Aucun node ETC Net3 trouvé"; else info = "";
                    chercher = System.currentTimeMillis() + (nodes.isEmpty() ? 5000 : 60000);
                }
                for (Node n : nodes.values()) {
                    Session s = n.session;
                    if (s != null && s.fermee) { n.session = null; s = null; }
                    if (s == null && System.currentTimeMillis() >= n.reessai) ouvrir(n);
                }
            }
            try { Thread.sleep(300); } catch (InterruptedException e) { return; }
        }
    }

    private void ouvrir(Node n) {
        try {
            Session s = new Session(n);
            n.session = s;
            s.start();
        } catch (Exception e) {
            n.etat = "connexion impossible : " + e.getMessage();
            n.reessai = System.currentTimeMillis() + 10000;
        }
    }

    private void fermerTout() {
        for (Node n : nodes.values()) {
            Session s = n.session;
            if (s != null) s.fermer("lecture arrêtée");
            n.session = null; n.reessai = 0;
        }
    }

    /** Fermeture de l'application. */
    public void arreter() { demande = 0; fermerTout(); }

    /* ------------------------ réglage d'une sortie ------------------------ */

    /**
     * Active ou coupe le RDM d'une sortie. Le node reçoit toujours toutes ses
     * sorties d'un coup : on les relit juste avant pour rendre les autres
     * telles quelles. Rien n'est renvoyé tout seul en cas de doute.
     */
    public void reglerRdm(final String cid, final int sortie, final boolean on) {
        final Node n = nodes.get(cid);
        if (n == null || sortie < 1 || sortie > n.sorties.length || n.travail) return;
        n.travail = true; n.message = "";
        rdm.planifier(new Runnable() {
            public void run() {
                try { n.message = changerRdm(n, sortie, on); }
                finally { n.travail = false; }
            }
        });
    }

    private String changerRdm(Node n, int sortie, boolean on) {
        Session s = n.session;
        if (s == null || !s.pret) return "Node non connecté : rien n'a été changé.";
        if (!on)                                       // RDM coupé, l'arrêt ne passerait plus
            for (Rdm.Appareil a : rdm.appareils.values())
                if ("ETC".equals(a.via) && a.identifie && a.cle.startsWith(cle(n)) && (a.endpoint == sortie || a.endpoint == 0)) {
                    if (rdm.demander(a, Rdm.SET, Rdm.IDENTIFY_DEVICE, new byte[] { 0 }) == null)
                        return "Un appareil clignote et ne s'arrête pas : RDM laissé en marche.";
                    a.identifie = false;
                }
        int nb = n.sorties.length;
        int[] adr = new int[nb];
        for (int i = 0; i < nb; i++) adr[i] = RDM + i * PAS;
        Map<Integer, byte[]> lu = s.demander(adr, LIRE_MS);
        if (lu == null) return "Le node ne répond pas assez vite : rien n'a été changé.";
        byte[] voulu = new byte[nb];
        for (int i = 0; i < nb; i++) {
            byte[] v = lu.get(adr[i]);
            if (v.length != 1) return "Réponse inattendue du node : rien n'a été changé.";
            voulu[i] = i == sortie - 1 ? (byte) (on ? 1 : 0) : v[0];
        }
        if (voulu[sortie - 1] != lu.get(adr[sortie - 1])[0]) {
            s.dmp(pdu(new byte[] { 2, 0x22 }, u32(RDM), u32(PAS), u32(nb), voulu));
            s.dmp(poser(VALIDER, new byte[] { 1 }));
        }
        long fin = System.currentTimeMillis() + CONFIRMER_MS;
        while (System.currentTimeMillis() < fin && !s.fermee) {
            Map<Integer, byte[]> v = s.demander(adr, 1500);
            boolean ok = v != null;
            for (int i = 0; ok && i < nb; i++) ok = Arrays.equals(v.get(adr[i]), new byte[] { voulu[i] });
            if (ok) return "";
            dormir(300);
        }
        return "Changement envoyé, mais pas confirmé par le node. Vérifiez avant de recommencer.";
    }

    /* ----------------------- échange avec un appareil --------------------- */

    static String cle(Node n) { return "etc:" + n.cid + "/"; }

    private Node nodeDe(Rdm.Appareil a) {
        int i = a.cle.indexOf('/');
        return i < 4 ? null : nodes.get(a.cle.substring(4, i));
    }

    /**
     * Le bloc de l'appareil, relu juste avant d'agir : son numéro peut changer.
     * Rend la base du bloc, ou -1 si l'appareil n'y est plus.
     */
    private int base(Session s, Rdm.Appareil a) {
        int k = -1;
        synchronized (s) {
            for (Map.Entry<Integer, Bloc> e : s.n.blocs.entrySet())
                if (Arrays.equals(uid(e.getValue().v), a.uidOctets)) { if (k >= 0) return -1; k = e.getKey(); }
        }
        if (k < 0) return -1;
        int b = BLOCS + k * PAS;
        int[] adr = new int[LUS.length];
        for (int i = 0; i < LUS.length; i++) adr[i] = b + LUS[i];
        Map<Integer, byte[]> v = s.demander(adr, LIRE_MS);
        if (v == null || !Arrays.equals(coller(v.get(b), v.get(b + SERIE)), a.uidOctets)) return -1;
        int p = sortieDe(s.n, nombre(v.get(b + PORT)));
        if (p != a.endpoint || (p > 0 && s.n.sorties[p - 1].rdm != 1)) return -1;
        return b;
    }

    /** Relit des cases du bloc, toujours avec l'identifiant ; null si le bloc a changé d'appareil. */
    private Map<Integer, byte[]> relire(Session s, int b, byte[] uid, int... cases) {
        int[] adr = new int[cases.length + 2];
        adr[0] = b + MARQUE; adr[1] = b + SERIE;
        for (int i = 0; i < cases.length; i++) adr[i + 2] = b + cases[i];
        Map<Integer, byte[]> v = s.demander(adr, 1500);
        if (v == null || !Arrays.equals(coller(v.get(adr[0]), v.get(adr[1])), uid)) return null;
        Map<Integer, byte[]> r = new HashMap<Integer, byte[]>();
        for (int c : cases) r.put(c, v.get(b + c));
        return r;
    }

    /**
     * Pose la demande dans le bloc et ne donne l'ordre que si le node la redonne
     * telle quelle deux fois : Concert, ouvert en même temps, écrit aux mêmes cases.
     */
    private boolean envoyer(Session s, int b, byte[] uid, int ordre, int pid, byte[] pd) {
        int[] cases = { SOUS, PID, TAILLE, DONNEE };
        byte[][] v = { u16(0), u16(pid), { (byte) pd.length }, coller(u16(2 + pd.length), pd) };
        for (int i = 0; i < 4; i++) s.dmp(poser(b + cases[i], v[i]));
        int bons = 0;
        long fin = System.currentTimeMillis() + CONFIRMER_MS;
        while (System.currentTimeMillis() < fin && !s.fermee) {
            Map<Integer, byte[]> r = relire(s, b, uid, cases);
            boolean ok = r != null;
            for (int i = 0; ok && i < 4; i++) ok = Arrays.equals(r.get(cases[i]), v[i]);
            bons = ok ? bons + 1 : 0;
            if (bons == 2) { s.dmp(poser(b + ORDRE, new byte[] { (byte) ordre })); return true; }
            dormir(ok ? 30 : 150);
        }
        return false;
    }

    /** Attend la réponse rangée par le node ; null si elle ne vient pas. */
    private byte[] reponse(Session s, int b, byte[] uid, int classe, int pid, byte[] pd, byte[] ancienne) {
        long debut = System.currentTimeMillis();
        while (System.currentTimeMillis() - debut < LIRE_MS && !s.fermee) {
            Map<Integer, byte[]> r = relire(s, b, uid, R_PID, R_DONNEE, R_CLASSE);
            if (r != null && nombre(r.get(R_PID)) == pid && nombre(r.get(R_CLASSE)) == classe) {
                byte[] d = r.get(R_DONNEE);
                d = d.length > 2 ? Arrays.copyOfRange(d, 2, d.length) : new byte[0];
                // Une description de mode commence par son numéro. Une réponse
                // identique à la précédente peut être l'ancienne : on lui laisse le temps.
                boolean bonne = pid != Rdm.DMX_PERSONALITY_DESCRIPTION || (d.length > 0 && d[0] == pd[0]);
                if (bonne && (ancienne == null || !Arrays.equals(d, ancienne)
                        || System.currentTimeMillis() - debut > 1000)) return d;
            }
            dormir(80);
        }
        return null;
    }

    public Rdm.Reponse echanger(Rdm.Appareil a, int tn, int cc, int pid, byte[] pd) {
        Node n = nodeDe(a);
        Session s = n == null ? null : n.session;
        if (s == null || !s.pret) return Rdm.Reponse.echec("node ETC non connecté");
        int b = base(s, a);
        if (b < 0) return Rdm.Reponse.echec("appareil plus annoncé par le node");
        byte[] uid = a.uidOctets;
        byte[] ancienne = null;
        Map<Integer, byte[]> av = relire(s, b, uid, R_PID, R_DONNEE, R_CLASSE);
        if (av != null && nombre(av.get(R_PID)) == pid && nombre(av.get(R_CLASSE)) == cc + 1) {
            byte[] d = av.get(R_DONNEE);
            ancienne = d.length > 2 ? Arrays.copyOfRange(d, 2, d.length) : new byte[0];
        }
        if (!envoyer(s, b, uid, cc, pid, pd)) return Rdm.Reponse.echec("demande non prise par le node, rien n'a été changé");
        Rdm.Reponse r = new Rdm.Reponse();
        r.src = uid; r.cc = cc + 1; r.pid = pid;
        if (cc == Rdm.GET) {
            byte[] d = reponse(s, b, uid, 0x21, pid, pd, ancienne);
            if (d == null) return Rdm.Reponse.echec("pas de réponse");
            r.donnees = d;
            return r;
        }
        boolean ok = false;
        if (pid == Rdm.IDENTIFY_DEVICE) {
            // Notée avant la confirmation : dans le doute, l'arrêt partira quand même.
            if (pd[0] != 0) a.identifie = true;
            reponse(s, b, uid, 0x31, pid, pd, ancienne);
            // Comme Concert : une lecture de contrôle, qui fait foi.
            if (envoyer(s, b, uid, Rdm.GET, pid, new byte[0])) {
                byte[] d = reponse(s, b, uid, 0x21, pid, pd, null);
                ok = d != null && d.length == 1 && d[0] == pd[0];
            }
        } else if (pid == Rdm.DMX_START_ADDRESS || pid == Rdm.DMX_PERSONALITY) {
            // Ce que le node annonce de l'appareil fait foi.
            long fin = System.currentTimeMillis() + CONFIRMER_MS;
            while (!ok && System.currentTimeMillis() < fin && !s.fermee) {
                Map<Integer, byte[]> v = relire(s, b, uid, ADRESSE, MODE);
                ok = v != null && (pid == Rdm.DMX_START_ADDRESS
                        ? Arrays.equals(v.get(ADRESSE), pd) : nombre(v.get(MODE)) >> 8 == (pd[0] & 255));
                if (!ok) dormir(150);
            }
        } else ok = reponse(s, b, uid, 0x31, pid, pd, ancienne) != null;
        return ok ? r : Rdm.Reponse.echec("envoyé, mais pas confirmé par l'appareil");
    }

    /** Relit la fiche tenue par le node ; faux si l'appareil n'y est plus. */
    boolean rafraichir(Rdm.Appareil a) {
        Node n = nodeDe(a);
        Session s = n == null ? null : n.session;
        if (s == null || !s.pret) { a.erreur = "node ETC non connecté"; return false; }
        if (base(s, a) < 0) { a.erreur = "appareil plus annoncé par le node"; return false; }
        return true;                                   // la réponse a déjà mis la fiche à jour
    }

    /* ------------------------- appareils de l'écran ----------------------- */

    /** La case « port » n'est pas certaine : si elle ne désigne pas une sortie en RDM, la seule active fait foi. */
    static int sortieDe(Node n, int p) {
        if (p >= 1 && p <= n.sorties.length && n.sorties[p - 1].rdm == 1) return p;
        int seule = 0;
        for (Sortie o : n.sorties) if (o.rdm == 1) { if (seule > 0) return 0; seule = o.n; }
        return seule;
    }

    static byte[] uid(Map<Integer, byte[]> v) {
        byte[] m = v.get(MARQUE), s = v.get(SERIE);
        return m == null || s == null || m.length != 2 || s.length != 4 ? null : coller(m, s);
    }

    /** Reporte les blocs lus dans la liste de l'écran RDM. */
    private void publier(Node n) {
        Set<String> vus = new HashSet<String>();
        for (Bloc b : n.blocs.values()) {
            boolean complet = true;
            for (int c : LUS) { byte[] v = b.v.get(c); if (v == null || v.length == 0) complet = false; }
            byte[] u = uid(b.v);
            if (!complet || u == null) continue;
            int p = sortieDe(n, nombre(b.v.get(PORT)));
            String cle = cle(n) + p + "/" + Rdm.uidTexte(u);
            vus.add(cle);
            Rdm.Appareil a = rdm.appareils.get(cle);
            boolean neuf = a == null;
            if (neuf) {
                a = new Rdm.Appareil();
                a.cle = cle; a.uid = Rdm.uidTexte(u); a.uidOctets = u;
                a.via = "ETC"; a.endpoint = p;
                a.fabricant = marque(u);
                a.modeleId = nombre(b.v.get(MODELE));
                a.modele = String.format("Modèle %04X", a.modeleId);
                a.lu = true;
            }
            int mode = nombre(b.v.get(MODE));
            a.ip = n.ip;
            a.noeud = (n.nom.isEmpty() ? n.ip : n.nom) + (p > 0 ? " · port " + p : "");
            a.univers = p > 0 ? n.sorties[p - 1].univers - 1 : -1;
            a.canaux = nombre(b.v.get(CANAUX));
            a.adresse = nombre(b.v.get(ADRESSE));
            a.mode = mode >> 8; a.modes = mode & 255;
            a.vu = System.currentTimeMillis();
            if (neuf) rdm.appareils.put(cle, a);
        }
        retirer(n, vus);
    }

    /** Un appareil laissé en identification reste affiché : il faut pouvoir l'arrêter. */
    private void retirer(Node n, Set<String> gardes) {
        for (Rdm.Appareil a : rdm.appareils.values())
            if (a.cle.startsWith(cle(n)) && !gardes.contains(a.cle) && !a.identifie) rdm.appareils.remove(a.cle);
    }

    private static String marque(byte[] u) {
        int m = Rdm.u16(u, 0);
        return m == 0x6574 ? "ETC" : m == 0x5253 ? "Robe" : m == 0x5058 ? "PXM" : String.format("Fabricant %04X", m);
    }

    /* ------------------------------ session SDT --------------------------- */

    class Session extends Thread {
        final Node n;
        private final byte[] pair;
        private final DatagramSocket prise;
        private final InetAddress vers;
        private final int canal;
        private int total, fiable;
        private final LinkedHashMap<Integer, byte[]> nonLus = new LinkedHashMap<Integer, byte[]>();
        private int canalPair = -1, membre, fiablePair, manqueJusque, essais, tours;
        private boolean accepte, connexion, accuser, reclamer;
        volatile boolean pret, fermee;
        private long entendu = System.currentTimeMillis(), dernierJoin, dernierSigne, derniereLecture, dernierNak;
        private final List<Attente> attentes = new ArrayList<Attente>();
        private int balayage;
        private long balayer;

        Session(Node n) throws Exception {
            super("etc-" + n.ip);
            setDaemon(true);
            this.n = n;
            pair = octets(n.cid);
            vers = InetAddress.getByName(n.ip);
            prise = new DatagramSocket(new InetSocketAddress(InetAddress.getByName(n.local), 0));
            prise.setSoTimeout(50);
            canalSuivant = canalSuivant >= 65000 ? 1000 : canalSuivant + 1;
            canal = total = fiable = canalSuivant;
            n.blocs.clear();
            n.etat = "connexion…";
        }

        public void run() {
            byte[] t = new byte[2048];
            try {
                while (!fermee) {
                    try {
                        DatagramPacket p = new DatagramPacket(t, t.length);
                        prise.receive(p);
                        synchronized (this) { recevoir(t, p.getLength()); notifyAll(); }
                    } catch (SocketTimeoutException e) { /* rien de neuf */
                    } catch (IndexOutOfBoundsException e) { /* message illisible */ }
                    synchronized (this) { if (!fermee) battre(System.currentTimeMillis()); }
                }
            } catch (Exception e) {
                if (!fermee) fermer("connexion perdue");
            }
        }

        private void tx(byte[] m) {
            byte[] p = coller(PREAMBULE, pdu(u32(1), CID, m));
            try { prise.send(new DatagramPacket(p, p.length, vers, n.port)); }
            catch (Exception e) { /* perdu : les reprises de la session s'en chargent */ }
        }

        private void envelopper(boolean f, boolean accuse, byte[] corps) {
            total++; if (f) fiable++;
            int plusVieux = nonLus.isEmpty() ? fiable : nonLus.keySet().iterator().next();
            byte[] qui = u16(accuse ? 1 : 0xFFFF);
            byte[] m = pdu(new byte[] { (byte) (f ? 1 : 2) }, u16(canal), u32(total), u32(fiable), u32(plusVieux),
                    qui, qui, u16(0), corps);
            if (f) nonLus.put(fiable, m);
            tx(m);
        }

        private byte[] ordreSdt(int assoc, int vecteur, int v) {
            return pdu(u16(1), u32(1), u16(assoc), pdu(new byte[] { (byte) vecteur }, u32(v)));
        }

        synchronized void dmp(byte[] m) {
            if (!fermee) envelopper(true, false, pdu(u16(1), u32(2), u16(0), m));
        }

        private void lire(int adresse) { dmp(pdu(new byte[] { 1, 2 }, u32(adresse))); }

        private void battre(long t) {
            if (!accepte || canalPair < 0) {
                if (t - dernierJoin < 2000) return;
                if (essais++ >= 3) { fermer("sans réponse"); return; }
                dernierJoin = t;
                tx(pdu(new byte[] { 4 }, pair, u16(1), u16(canal), u16(0), u32(total), u32(fiable),
                        new byte[] { 0, 30, 0 }, u16(2), u16(50), u16(20), new byte[] { (byte) 255 }));
                return;
            }
            if (t - entendu > 12000) { fermer("connexion perdue"); return; }
            if (reclamer && t - dernierNak > 200) {
                dernierNak = t;
                tx(pdu(new byte[] { 15 }, pair, u16(canalPair), u16(membre), u32(fiablePair), u32(fiablePair + 1), u32(manqueJusque)));
            }
            if (accuser) { accuser = false; envelopper(false, false, ordreSdt(canalPair, 14, fiablePair)); }
            if (!connexion) { connexion = true; envelopper(true, true, ordreSdt(0, 9, 2)); }
            if (t - dernierSigne >= 3000) { dernierSigne = t; envelopper(false, true, new byte[0]); }
            if (pret && t - derniereLecture >= 2000 && nonLus.size() < 40) { derniereLecture = t; releve(t); }
        }

        /** Le tour de lecture : sorties, blocs connus, puis une tranche des autres blocs. */
        private void releve(long t) {
            if (tours++ % 10 == 0) lire(NOM);
            int attendus = 0;
            for (int i = 0; i < n.sorties.length; i++) {
                lire(UNIVERS + i * PAS); lire(RDM + i * PAS);
                if (n.sorties[i].rdm == 1) { lire(NOMBRE + i * PAS); attendus += n.sorties[i].nombre; }
            }
            if (attendus == 0) { n.blocs.clear(); balayage = 0; balayer = 0; publier(n); return; }
            for (Integer k : new ArrayList<Integer>(n.blocs.keySet())) {
                if (t - n.blocs.get(k).vu > 10000) { n.blocs.remove(k); balayer = 0; }
                else for (int c : LUS) lire(BLOCS + k * PAS + c);
            }
            if (t >= balayer) {
                for (int i = 0; i < 32; i++, balayage++)
                    if (!n.blocs.containsKey(balayage)) lire(BLOCS + balayage * PAS + SERIE);
                if (balayage >= NB_BLOCS || n.blocs.size() >= attendus) { balayage = 0; balayer = t + 30000; }
            }
            publier(n);
        }

        /** Relit des adresses et rend leurs valeurs ; null si le node n'a pas tout redonné à temps. */
        synchronized Map<Integer, byte[]> demander(int[] adresses, long ms) {
            Attente w = new Attente();
            for (int a : adresses) w.reste.add(a);
            attentes.add(w);
            long fin = System.currentTimeMillis() + ms;
            for (int a : adresses) lire(a);
            try {
                long r;
                while (!w.reste.isEmpty() && !fermee && (r = fin - System.currentTimeMillis()) > 0) wait(r);
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            attentes.remove(w);
            return w.reste.isEmpty() ? w.lu : null;
        }

        synchronized void fermer(String pourquoi) {
            if (fermee) return;
            if (accepte) envelopper(true, false, pdu(u16(1), u32(1), u16(0), pdu(new byte[] { 7 })));   // LEAVE
            fermee = true; pret = false;
            n.etat = pourquoi;
            n.reessai = System.currentTimeMillis() + 10000;
            n.blocs.clear();
            retirer(n, Collections.<String>emptySet());
            prise.close();
            notifyAll();
        }

        private void recevoir(byte[] d, int len) {
            if (len < 38 || !Arrays.equals(Arrays.copyOf(d, 16), PREAMBULE)) return;
            for (int[] r : lireBlocs(d, 16, len, 4, 16)) {
                if (r[0] != 1 || r[1] < 0 || !Arrays.equals(Arrays.copyOfRange(d, r[1], r[1] + 16), pair)) continue;
                for (int[] m : lireBlocs(d, r[2], r[3], 1, 0)) if (!fermee) message(d, m);
            }
        }

        private void message(byte[] d, int[] m) {
            int v = m[0], o = m[2], l = m[3] - m[2];
            if (v == 6 && l >= 26) {                                              // JOIN ACCEPT
                if (Rdm.u16(d, o + 16) == canal) { accepte = true; entendu = System.currentTimeMillis(); }
            } else if (v == 5 && l >= 20) {                                       // JOIN REFUSE
                if (Rdm.u16(d, o + 16) == canal) fermer("connexion refusée");
            } else if (v == 4 && l >= 30) {                                       // le node ouvre son canal de retour
                if (!Arrays.equals(Arrays.copyOfRange(d, o, o + 16), CID)) return;
                int mid = Rdm.u16(d, o + 16), ch = Rdm.u16(d, o + 18), f = lire32(d, o + 26);
                if (Rdm.u16(d, o + 20) != canal) { tx(pdu(new byte[] { 5 }, pair, u16(ch), u16(mid), u32(f), new byte[] { 1 })); return; }
                if (canalPair < 0) { canalPair = ch; membre = mid; fiablePair = f; }
                entendu = System.currentTimeMillis(); accuser = true;
                tx(pdu(new byte[] { 6 }, pair, u16(ch), u16(mid), u32(fiablePair), u16(canal)));
            } else if (v == 15 && l >= 32) {                                      // NAK : on renvoie
                if (Rdm.u16(d, o + 16) != canal) return;
                int de = lire32(d, o + 24), a = lire32(d, o + 28);
                for (Map.Entry<Integer, byte[]> e : nonLus.entrySet())
                    if (e.getKey() - de >= 0 && e.getKey() - a <= 0) tx(e.getValue());
            } else if (v == 8 && l >= 18) {                                       // LEAVING
                if (Rdm.u16(d, o + 16) == canal) { accepte = false; fermer("déconnecté par le node"); }
            } else if ((v == 1 || v == 2) && l >= 20) enveloppe(d, m);
        }

        private void enveloppe(byte[] d, int[] w) {
            int o = w[2];
            if (canalPair < 0 || Rdm.u16(d, o) != canalPair) return;
            entendu = System.currentTimeMillis();
            int f = lire32(d, o + 6);
            if (w[0] == 1) {
                if (f - fiablePair <= 0) { accuser = true; return; }                          // déjà reçu
                if (f - fiablePair > 1) { reclamer = true; manqueJusque = f - 1; return; }    // il en manque
                fiablePair = f; reclamer = false; accuser = true;
            } else if (f - fiablePair > 0) { reclamer = true; manqueJusque = f; }
            if (Rdm.u16(d, o + 14) <= membre && membre <= Rdm.u16(d, o + 16)) accuser = true;
            for (int[] c : lireBlocs(d, o + 20, w[3], 2, 6)) {
                if (c[1] < 0 || (c[0] != membre && c[0] != 0xFFFF)) continue;
                int proto = lire32(d, c[1]);
                if (proto == 1) {
                    for (int[] m : lireBlocs(d, c[2], c[3], 1, 0)) {
                        int l = m[3] - m[2];
                        if (m[0] == 14 && l >= 4) {
                            int a = lire32(d, m[2]);
                            for (java.util.Iterator<Integer> i = nonLus.keySet().iterator(); i.hasNext(); )
                                if (i.next() - a <= 0) i.remove();
                        } else if (m[0] == 10) { pret = true; n.etat = "connecté"; }
                        else if (m[0] == 11) { fermer("connexion refusée"); return; }
                        else if (m[0] == 9 && l >= 4 && lire32(d, m[2]) == 2) envelopper(true, false, ordreSdt(canalPair, 10, 2));
                        else if (m[0] == 7 || m[0] == 12) { fermer("déconnecté par le node"); return; }
                    }
                } else if (proto == 2) {
                    for (int[] m : lireBlocs(d, c[2], c[3], 1, 1)) {
                        int l = m[3] - m[2];
                        if ((m[0] != 3 && m[0] != 4) || l < 5 || m[1] < 0) continue;          // réponse ou événement
                        int adr = lire32(d, m[2]);
                        if (d[m[1]] == 0x02) ranger(adr, Arrays.copyOfRange(d, m[2] + 4, m[3]));
                        else if (d[m[1]] == 0x22 && l > 12) {
                            int pas = lire32(d, m[2] + 4), nb = lire32(d, m[2] + 8);
                            if (nb < 1 || nb > 64) continue;
                            int t = (l - 12) / nb;
                            for (int i = 0; i < nb && t > 0; i++)
                                ranger(adr + i * pas, Arrays.copyOfRange(d, m[2] + 12 + i * t, m[2] + 12 + (i + 1) * t));
                        }
                    }
                }
            }
        }

        private void ranger(int adr, byte[] v) {
            for (Attente w : attentes) if (w.reste.remove(adr)) w.lu.put(adr, v);
            if (adr >= BLOCS && adr < BLOCS + NB_BLOCS * PAS) { rangerBloc((adr - BLOCS) >> 5, adr & 0x1F, v); return; }
            if (adr == NOM) {
                if (v.length > 2) n.nom = new String(v, 2, v.length - 2, StandardCharsets.UTF_8).replace("\0", "").trim();
                return;
            }
            for (int i = 0; i < n.sorties.length; i++) {
                Sortie s = n.sorties[i];
                if (adr == UNIVERS + i * PAS && v.length == 4) s.univers = lire32(v, 0);
                if (adr == RDM + i * PAS && v.length == 1) { s.rdm = v[0] != 0 ? 1 : 0; if (s.rdm == 0) s.nombre = 0; }
                if (adr == NOMBRE + i * PAS && s.nombre != nombre(v)) { s.nombre = nombre(v); balayage = 0; balayer = 0; }
            }
        }

        private void rangerBloc(int k, int c, byte[] v) {
            Bloc b = n.blocs.get(k);
            if (c == SERIE) {
                if (v.length != 4 || nombre(v) == 0) { n.blocs.remove(k); return; }          // bloc vide
                if (b != null && Arrays.equals(b.v.get(SERIE), v)) { b.vu = System.currentTimeMillis(); return; }
                b = new Bloc(); b.vu = System.currentTimeMillis(); b.v.put(SERIE, v);
                n.blocs.put(k, b);
                for (int x : LUS) if (x != SERIE) lire(BLOCS + k * PAS + x);
                return;
            }
            if (b == null) return;
            for (int x : LUS) if (x == c) {
                b.v.put(c, v);
                if (b.v.size() == LUS.length) publier(n);
            }
        }
    }

    private static class Attente {
        final Set<Integer> reste = new HashSet<Integer>();
        final Map<Integer, byte[]> lu = new HashMap<Integer, byte[]>();
    }

    /* ------------------------------ annuaire SLP -------------------------- */

    /** L'annuaire de ce PC d'abord (service ETC sous Windows), puis la question au réseau, carte par carte. */
    private void chercher() throws Exception {
        if (!annuaire("127.0.0.1", "127.0.0.1", 500))
            for (InterfaceAddress i : cartes()) annuaire(i.getAddress().getHostAddress(), "239.255.255.253", 2000);
    }

    static List<InterfaceAddress> cartes() throws Exception {
        List<InterfaceAddress> r = new ArrayList<InterfaceAddress>();
        for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            try {
                if (!ni.isUp() || ni.isLoopback() || ni.isPointToPoint()
                        || ni.getName().matches("(rmnet|ccmni|tun|ppp).*")) continue;
                for (InterfaceAddress a : ni.getInterfaceAddresses())
                    if (a.getAddress() instanceof Inet4Address) r.add(a);
            } catch (Exception ignore) { }
        }
        return r;
    }

    private static String carteDe(String ip, String defaut) throws Exception {
        if (ip.startsWith("127.")) return "127.0.0.1";
        int cible = lire32(InetAddress.getByName(ip).getAddress(), 0);
        for (InterfaceAddress a : cartes()) {
            int p = a.getNetworkPrefixLength();
            int m = p <= 0 ? 0 : p >= 32 ? -1 : -1 << (32 - p);
            if ((lire32(a.getAddress().getAddress(), 0) & m) == (cible & m)) return a.getAddress().getHostAddress();
        }
        return defaut;
    }

    private boolean annuaire(String local, String vers, int ms) throws Exception {
        Set<String> urls = new LinkedHashSet<String>();
        for (byte[] d : slp(local, vers, 1, ms, "", "service:acn.esta", "ACN-DEFAULT", "", "")) {
            try {
                int o = 14 + Rdm.u16(d, 12);
                if (Rdm.u16(d, o) != 0) continue;
                int nb = Rdm.u16(d, o + 2); o += 4;
                for (int i = 0; i < nb; i++) {
                    int l = Rdm.u16(d, o + 3);
                    urls.add(new String(d, o + 5, l, StandardCharsets.UTF_8));
                    if (d[o + 5 + l] != 0) break;
                    o += 6 + l;
                }
            } catch (IndexOutOfBoundsException e) { /* réponse tronquée */ }
        }
        boolean trouve = false;
        for (String url : urls) {
            for (byte[] d : slp(local, vers, 6, 700, "", url, "ACN-DEFAULT", "", "")) {
                try {
                    int o = 14 + Rdm.u16(d, 12);
                    if (Rdm.u16(d, o) == 0 && fiche(new String(d, o + 4, Rdm.u16(d, o + 2), StandardCharsets.UTF_8), local)) {
                        trouve = true; break;
                    }
                } catch (IndexOutOfBoundsException e) { /* réponse tronquée */ }
            }
            if (oisif()) break;
        }
        return trouve;
    }

    private static final Pattern MODELES = Pattern.compile("^Net3 (\\d+)-Port Gateway.*");
    private static final Pattern PRISE = Pattern.compile("esta\\.sdt/(\\d+\\.\\d+\\.\\d+\\.\\d+):(\\d+)");

    /** Seules les passerelles « Net3 N-Port Gateway » : on ne contacte ni console ni modèle inconnu. */
    private boolean fiche(String texte, String local) throws Exception {
        String cid = attribut(texte, "cid").replace("-", "").toLowerCase(java.util.Locale.ROOT);
        String modele = attribut(texte, "acn-fctn");
        Matcher g = MODELES.matcher(modele), p = PRISE.matcher(attribut(texte, "csl-esta.dmp"));
        if (!g.matches() || !p.find() || !cid.matches("[0-9a-f]{32}")) return false;
        int port = Integer.parseInt(p.group(2)), nb = Math.min(8, Integer.parseInt(g.group(1)));
        if (port < 1 || port > 65535 || nb < 1) return false;
        Node n = nodes.get(cid);
        if (n != null && n.ip.equals(p.group(1)) && n.port == port) return true;
        if (n != null && n.session != null) n.session.fermer("adresse changée");
        n = new Node();
        n.cid = cid; n.ip = p.group(1); n.port = port; n.modele = modele;
        n.nom = attribut(texte, "acn-uacn");
        n.local = carteDe(n.ip, local);
        n.sorties = new Sortie[nb];
        for (int i = 0; i < nb; i++) { n.sorties[i] = new Sortie(); n.sorties[i].n = i + 1; }
        nodes.put(cid, n);
        return true;
    }

    static String attribut(String t, String k) {
        int i = t.indexOf("(" + k + "=");
        if (i < 0) return "";
        i += k.length() + 2;
        int j = t.indexOf(')', i);
        Matcher m = Pattern.compile("\\\\([0-9a-fA-F]{2})").matcher(j < 0 ? t.substring(i) : t.substring(i, j));
        StringBuffer s = new StringBuffer();
        while (m.find()) m.appendReplacement(s, Matcher.quoteReplacement("" + (char) Integer.parseInt(m.group(1), 16)));
        return m.appendTail(s).toString();
    }

    /** Une question SLP v2 et toutes les réponses reçues dans le délai. */
    private List<byte[]> slp(String local, String vers, int fonction, int ms, String... champs) {
        List<byte[]> r = new ArrayList<byte[]>();
        boolean multi = !vers.startsWith("127.");
        int id = xid = (xid + 1) & 0xFFFF;
        byte[] corps = new byte[0];
        for (String c : champs) corps = coller(corps, chaine(c));
        byte[] q = coller(new byte[] { 2, (byte) fonction, 0 }, u16(16 + corps.length), u16(multi ? 0x2000 : 0),
                new byte[3], u16(id), chaine("en"), corps);
        MulticastSocket s = null;
        try {
            InetAddress l = InetAddress.getByName(local);
            s = new MulticastSocket(new InetSocketAddress(l, 0));
            if (multi) s.setInterface(l);
            s.send(new DatagramPacket(q, q.length, InetAddress.getByName(vers), 427));
            long fin = System.currentTimeMillis() + ms, reste;
            byte[] t = new byte[4096];
            while ((reste = fin - System.currentTimeMillis()) > 0) {
                s.setSoTimeout((int) reste);
                DatagramPacket p = new DatagramPacket(t, t.length);
                s.receive(p);
                if (p.getLength() <= 18 || t[0] != 2 || t[1] != fonction + 1 || Rdm.u16(t, 10) != id) continue;
                r.add(Arrays.copyOf(t, p.getLength()));
                // Une fiche n'a qu'un auteur, mais un autre appareil peut répondre une erreur.
                if (!multi || (fonction == 6 && Rdm.u16(t, 14 + Rdm.u16(t, 12)) == 0)) break;
            }
        } catch (Exception e) { /* pas de réponse, ou carte indisponible */
        } finally { if (s != null) s.close(); }
        return r;
    }

    /* ------------------------------- octets ------------------------------- */

    static byte[] u16(int v) { return new byte[] { (byte) (v >> 8), (byte) v }; }
    static byte[] u32(int v) { return new byte[] { (byte) (v >> 24), (byte) (v >> 16), (byte) (v >> 8), (byte) v }; }
    static int lire32(byte[] b, int i) { return Rdm.u16(b, i) << 16 | Rdm.u16(b, i + 2); }
    static byte[] chaine(String s) { byte[] b = s.getBytes(StandardCharsets.UTF_8); return coller(u16(b.length), b); }

    static int nombre(byte[] v) {
        if (v == null || v.length > 4) return 0;
        int r = 0;
        for (byte x : v) r = r << 8 | (x & 255);
        return r;
    }

    static byte[] coller(byte[]... l) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] b : l) o.write(b, 0, b.length);
        return o.toByteArray();
    }

    /** Un bloc ACN : longueur sur 12 bits, vecteur, en-tête et données présents. */
    static byte[] pdu(byte[]... l) {
        byte[] b = coller(l);
        return coller(u16(0x7000 | (b.length + 2)), b);
    }

    static byte[] poser(int adresse, byte[] v) { return pdu(new byte[] { 2, 2 }, u32(adresse), v); }

    static byte[] octets(String hex) {
        byte[] b = new byte[hex.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        return b;
    }

    /**
     * Les blocs ACN entre o et fin : { vecteur, en-tête, début, fin des données }.
     * Un champ absent reprend celui du bloc précédent.
     */
    static List<int[]> lireBlocs(byte[] d, int o, int fin, int tv, int te) {
        List<int[]> r = new ArrayList<int[]>();
        int v = 0, h = -1, s = 0, e = 0;
        while (o + 2 <= fin) {
            int f = d[o], len = Rdm.u16(d, o) & 0xFFF, q = o + 2;
            if ((f & 0x80) != 0) { if (o + 3 > fin) break; len = len << 8 | (d[q++] & 255); }
            if (len < 2 || o + len > fin) break;
            if (q + ((f & 0x40) != 0 ? tv : 0) + ((f & 0x20) != 0 ? te : 0) > o + len) break;
            if ((f & 0x40) != 0) { v = nombre(Arrays.copyOfRange(d, q, q + tv)); q += tv; }
            if ((f & 0x20) != 0) { h = q; q += te; }
            if ((f & 0x10) != 0) { s = q; e = o + len; }
            r.add(new int[] { v, h, s, e });
            o += len;
        }
        return r;
    }

    private static void dormir(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
