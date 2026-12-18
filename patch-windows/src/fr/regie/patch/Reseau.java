package fr.regie.patch;

import android.content.Context;
import java.net.*;
import java.util.*;

/**
 * Version bureau : choisit la carte réseau qui parle aux nodes.
 * Ordre : l'adresse donnée par --ip, sinon une carte en 2.x ou 10.x (réseaux
 * lumière habituels), sinon la première carte active. Revérifie toutes les 5 s
 * pour suivre un câble branché après coup.
 */
public class Reseau {
    public interface Ecoute { void adresse(String ip, String diffusion); }

    public static volatile String imposee = "";

    public volatile String ip = "", masque = "", diffusion = "255.255.255.255", base = "";
    public volatile int prefixe = 24;
    private volatile Ecoute ecoute;
    private volatile boolean fini;

    public Reseau(Context c) {
        lire();
        Thread t = new Thread(new Runnable() {
            public void run() {
                while (!fini) {
                    try { Thread.sleep(5000); } catch (InterruptedException e) { return; }
                    lire();
                }
            }
        }, "reseau-pc");
        t.setDaemon(true);
        t.start();
    }

    public void surAdresse(Ecoute e) {
        ecoute = e;
        if (e != null && pret()) e.adresse(ip, diffusion);
    }

    public boolean pret() { return !ip.isEmpty(); }
    public void liberer() { fini = true; }

    /** Toutes les cartes IPv4 actives, la préférée en tête. */
    public static List<InterfaceAddress> cartes() {
        List<InterfaceAddress> l = new ArrayList<InterfaceAddress>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                String n = (ni.getDisplayName() + " " + ni.getName()).toLowerCase(Locale.ROOT);
                boolean virtuelle = n.contains("virtual") || n.contains("vmware") || n.contains("vethernet")
                        || n.contains("hyper-v") || n.contains("wsl") || n.contains("tailscale");
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (!(ia.getAddress() instanceof Inet4Address)) continue;
                    if (ia.getAddress().isLinkLocalAddress()) continue;
                    if (virtuelle) l.add(ia); else l.add(0, ia);
                }
            }
        } catch (Exception ignore) { }
        final String imp = imposee;
        Collections.sort(l, new Comparator<InterfaceAddress>() {
            public int compare(InterfaceAddress a, InterfaceAddress b) { return rang(a) - rang(b); }
            int rang(InterfaceAddress x) {
                String s = x.getAddress().getHostAddress();
                if (!imp.isEmpty() && s.equals(imp)) return 0;
                if (s.startsWith("2.") || s.startsWith("10.")) return 1;
                return 2;
            }
        });
        return l;
    }

    private void lire() {
        List<InterfaceAddress> l = cartes();
        if (l.isEmpty()) return;
        InterfaceAddress ia = l.get(0);
        String nouv = ia.getAddress().getHostAddress();
        prefixe = ia.getNetworkPrefixLength();
        int m = prefixe >= 32 ? -1 : prefixe <= 0 ? 0 : ~((1 << (32 - prefixe)) - 1);
        masque = ((m >> 24) & 255) + "." + ((m >> 16) & 255) + "." + ((m >> 8) & 255) + "." + (m & 255);
        diffusion = ia.getBroadcast() != null ? ia.getBroadcast().getHostAddress() : "255.255.255.255";
        base = nouv.substring(0, nouv.lastIndexOf('.'));
        String avant = ip;
        ip = nouv;
        if (!nouv.equals(avant)) {
            Ecoute e = ecoute;
            if (e != null) try { e.adresse(ip, diffusion); } catch (Exception ignore) { }
        }
    }
}
