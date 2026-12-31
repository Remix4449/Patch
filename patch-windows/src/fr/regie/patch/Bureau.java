package fr.regie.patch;

import android.net.Uri;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.awt.Desktop;
import java.io.*;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.Executors;

/**
 * Patch pour Windows : la couche réseau de l'app Android (Regie et ses
 * protocoles) tourne sur le PC, et l'interface est servie en page web sur le
 * réseau local. Le navigateur du PC ou Safari sur l'iPad la pilotent.
 *
 *   GET  /api            liste des méthodes du pont
 *   POST /api/nom        appelle Regie.nom(args JSON) et renvoie {"r": …}
 *   POST /televerser?t=  fichier GDTF ou MVR choisi dans le navigateur
 *   GET/POST /stockage   le localStorage partagé entre le PC et l'iPad
 */
public class Bureau {

    static Regie regie;
    static MainActivity act;
    static final Map<String, Method> METHODES = new TreeMap<String, Method>();
    static File www, donnees;
    static final JSONObject STOCK = new JSONObject();
    /** Heure de la dernière modification de chaque clé, pour la synchro du téléphone. */
    static final JSONObject TEMPS = new JSONObject();
    static volatile boolean aEcrire;

    public static void main(String[] args) throws Exception {
        int port = 8080;
        boolean navigateur = true;
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("--ip") && i + 1 < args.length) Reseau.imposee = args[++i];
            else if (args[i].equals("--sans-navigateur")) navigateur = false;   // relancé après une mise à jour
            else if (args[i].equals("--port") && i + 1 < args.length) port = Integer.parseInt(args[++i]);
        }
        www = new File(System.getProperty("patch.www", "www"));
        String base = System.getenv("APPDATA");
        donnees = new File(base != null ? base : System.getProperty("user.home"), base != null ? "Patch" : ".patch");
        donnees.mkdirs();
        chargerStock();

        act = new MainActivity();
        regie = new Regie(act);
        for (Method m : Regie.class.getMethods())
            if (m.isAnnotationPresent(android.webkit.JavascriptInterface.class)) METHODES.put(m.getName(), m);

        HttpServer srv = null;
        IOException cause = null;
        for (int p = port; p < port + 10 && srv == null; p++) {
            try { srv = HttpServer.create(new InetSocketAddress(p), 64); port = p; }
            catch (IOException e) { cause = e; }
        }
        if (srv == null) throw new IOException("serveur impossible à ouvrir à partir du port " + port, cause);
        srv.setExecutor(Executors.newFixedThreadPool(8));
        srv.createContext("/api", Bureau::api);
        srv.createContext("/televerser", Bureau::televerser);
        srv.createContext("/stockage", Bureau::stockage);
        srv.createContext("/synchro", Bureau::synchro);
        srv.createContext("/arret", Bureau::arret);
        srv.createContext("/", Bureau::fichier);
        srv.start();

        Thread ecrivain = new Thread(() -> {
            while (true) {
                try { Thread.sleep(1500); } catch (InterruptedException e) { return; }
                if (aEcrire) ecrireStock();
            }
        }, "stockage");
        ecrivain.setDaemon(true);
        ecrivain.start();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (aEcrire) ecrireStock();
            try { regie.stopAll(); } catch (Exception ignore) { }
        }));

        System.out.println("Patch pour Windows est lancé.");
        System.out.println("Sur ce PC :   http://localhost:" + port);
        for (InterfaceAddress ia : Reseau.cartes())
            System.out.println("Sur l'iPad :  http://" + ia.getAddress().getHostAddress() + ":" + port);
        System.out.println("Fermez cette fenêtre pour arrêter Patch.");
        try {
            if (navigateur && Desktop.isDesktopSupported()) Desktop.getDesktop().browse(new URI("http://localhost:" + port));
        } catch (Exception ignore) { }
    }

    /* ------------------------------- pont ------------------------------- */

    static void api(HttpExchange x) throws IOException {
        try {
            String chemin = x.getRequestURI().getPath();
            if (chemin.equals("/api") || chemin.equals("/api/")) {
                JSONArray l = new JSONArray();
                for (Method m : METHODES.values()) l.put(m.getName());
                repondre(x, 200, "application/json", l.toString().getBytes(StandardCharsets.UTF_8));
                return;
            }
            Method m = METHODES.get(chemin.substring(5));
            if (m == null) { repondre(x, 404, "text/plain", "inconnue".getBytes()); return; }
            String corps = new String(lireTout(x.getRequestBody()), StandardCharsets.UTF_8);
            JSONArray a = corps.isEmpty() ? new JSONArray() : new JSONArray(corps);
            Class<?>[] t = m.getParameterTypes();
            Object[] v = new Object[t.length];
            for (int i = 0; i < t.length; i++) {
                Object o = a.opt(i);
                if (t[i] == int.class) v[i] = o instanceof Number ? ((Number) o).intValue() : 0;
                else if (t[i] == long.class) v[i] = o instanceof Number ? ((Number) o).longValue() : 0L;
                else if (t[i] == double.class) v[i] = o instanceof Number ? ((Number) o).doubleValue() : 0.0;
                else if (t[i] == boolean.class) v[i] = Boolean.TRUE.equals(o);
                else v[i] = (o == null || o == JSONObject.NULL) ? null : String.valueOf(o);
            }
            Object r = m.invoke(regie, v);
            JSONObject rep = new JSONObject();
            rep.put("r", r == null ? JSONObject.NULL : r);
            repondre(x, 200, "application/json", rep.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            repondre(x, 500, "text/plain", String.valueOf(e).getBytes(StandardCharsets.UTF_8));
        }
    }

    /** Le navigateur a choisi un .gdtf ou un .mvr : on le lit comme sur Android. */
    static void televerser(HttpExchange x) throws IOException {
        if (String.valueOf(x.getRequestURI().getQuery()).contains("t=annule")) {
            act.gdtfJson = "{\"erreur\":\"import annulé\"}";
            repondre(x, 200, "application/json", "{}".getBytes());
            return;
        }
        final boolean mvr = String.valueOf(x.getRequestURI().getQuery()).contains("t=mvr");
        final File f = File.createTempFile("patch-", mvr ? ".mvr" : ".gdtf");
        Files.write(f.toPath(), lireTout(x.getRequestBody()));
        repondre(x, 200, "application/json", "{}".getBytes());
        new Thread(() -> {
            Uri u = Uri.fromFile(f);
            act.gdtfJson = mvr ? Mvr.lire(act.getContentResolver(), u) : Gdtf.lire(act.getContentResolver(), u);
            f.delete();
        }, "televerser").start();
    }

    /* ----------------------------- stockage ----------------------------- */

    static void stockage(HttpExchange x) throws IOException {
        try {
            if ("POST".equals(x.getRequestMethod())) {
                JSONObject o = new JSONObject(new String(lireTout(x.getRequestBody()), StandardCharsets.UTF_8));
                synchronized (STOCK) {
                    if (o.optBoolean("tout")) {
                        for (String k : new ArrayList<String>(STOCK.keySet())) STOCK.remove(k);
                    } else if (o.has("v") && !o.isNull("v")) {
                        STOCK.put(o.getString("k"), o.getString("v"));
                        TEMPS.put(o.getString("k"), System.currentTimeMillis());
                    } else STOCK.remove(o.getString("k"));
                    aEcrire = true;
                }
                repondre(x, 200, "application/json", "{}".getBytes());
            } else {
                String s;
                synchronized (STOCK) { s = STOCK.toString(); }
                repondre(x, 200, "application/json", s.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            repondre(x, 400, "text/plain", String.valueOf(e).getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * Synchro avec l'app Android : GET rend {clé: {v, t}}, POST {entrees: [{k, v, t}]}
     * garde chaque entrée plus récente que la nôtre. Ouvert à toute origine :
     * la page du téléphone est un fichier local.
     */
    static void synchro(HttpExchange x) throws IOException {
        // HttpServer compare des débuts de chemin : /synchro.js arrive ici aussi, et c'est un fichier.
        if (!x.getRequestURI().getPath().equals("/synchro")) { fichier(x); return; }
        x.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        x.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
        try {
            if ("OPTIONS".equals(x.getRequestMethod())) { repondre(x, 204, "text/plain", new byte[0]); return; }
            if (String.valueOf(x.getRequestURI().getQuery()).contains("qui")) {
                repondre(x, 200, "application/json", "{\"patch\":\"pc\"}".getBytes());
                return;
            }
            if ("POST".equals(x.getRequestMethod())) {
                JSONObject o = new JSONObject(new String(lireTout(x.getRequestBody()), StandardCharsets.UTF_8));
                JSONArray l = o.optJSONArray("entrees");
                synchronized (STOCK) {
                    for (int i = 0; l != null && i < l.length(); i++) {
                        JSONObject e = l.getJSONObject(i);
                        String k = e.getString("k");
                        long t = e.optLong("t", System.currentTimeMillis());
                        if (t >= TEMPS.optLong(k, 0)) { STOCK.put(k, e.getString("v")); TEMPS.put(k, t); }
                    }
                    aEcrire = true;
                }
                repondre(x, 200, "application/json", "{}".getBytes());
            } else {
                JSONObject r = new JSONObject();
                synchronized (STOCK) {
                    for (String k : STOCK.keySet())
                        r.put(k, new JSONObject().put("v", STOCK.get(k)).put("t", TEMPS.optLong(k, 0)));
                }
                repondre(x, 200, "application/json", r.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            repondre(x, 400, "text/plain", String.valueOf(e).getBytes(StandardCharsets.UTF_8));
        }
    }

    static void chargerStock() {
        File f = new File(donnees, "stockage.json");
        if (!f.exists()) return;
        try {
            JSONObject o = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            for (String k : o.keySet()) STOCK.put(k, o.get(k));
            File ft = new File(donnees, "temps.json");
            if (ft.exists()) {
                JSONObject t = new JSONObject(new String(Files.readAllBytes(ft.toPath()), StandardCharsets.UTF_8));
                for (String k : t.keySet()) TEMPS.put(k, t.get(k));
            }
        } catch (Exception e) { System.out.println("stockage.json illisible : " + e); }
    }

    /** Écrit dans un fichier à côté puis remplace : une coupure ne perd pas le parc. */
    static void ecrireStock() {
        try {
            String s, t;
            synchronized (STOCK) { s = STOCK.toString(); t = TEMPS.toString(); aEcrire = false; }
            Files.write(new File(donnees, "temps.json").toPath(), t.getBytes(StandardCharsets.UTF_8));
            File tmp = new File(donnees, "stockage.json.tmp");
            Files.write(tmp.toPath(), s.getBytes(StandardCharsets.UTF_8));
            Files.move(tmp.toPath(), new File(donnees, "stockage.json").toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) { System.out.println("écriture du stockage impossible : " + e); }
    }

    /**
     * Arrêt propre demandé par Q visualiser avant une mise à jour : le stockage est écrit en sortant.
     * Seulement depuis ce PC, et avec un en-tête qu'une page web d'une autre origine ne peut pas envoyer.
     */
    static void arret(HttpExchange x) throws IOException {
        if (!"POST".equals(x.getRequestMethod()) || !x.getRemoteAddress().getAddress().isLoopbackAddress()
                || !"arret".equals(x.getRequestHeaders().getFirst("X-Patch"))) {
            repondre(x, 403, "text/plain", "refusé".getBytes(StandardCharsets.UTF_8));
            return;
        }
        repondre(x, 200, "application/json", "{}".getBytes());
        new Thread(() -> System.exit(0), "arret").start();
    }

    /* ------------------------------ fichiers ---------------------------- */

    static void fichier(HttpExchange x) throws IOException {
        String chemin = x.getRequestURI().getPath();
        if (chemin.equals("/")) chemin = "/index.html";
        File f = new File(www, chemin).getCanonicalFile();
        if (!f.getPath().startsWith(www.getCanonicalPath()) || !f.isFile()) {
            repondre(x, 404, "text/plain", "introuvable".getBytes());
            return;
        }
        byte[] b = Files.readAllBytes(f.toPath());
        if (f.getName().equals("index.html")) {
            String h = new String(b, StandardCharsets.UTF_8);
            h = h.replaceFirst("<script src=\"gels.js\"></script>",
                    "<script src=\"pont-pc.js\"></script>\n<script src=\"gels.js\"></script>");
            h = h.replaceFirst("</head>", "<meta name=\"apple-mobile-web-app-capable\" content=\"yes\">\n"
                    + "<meta name=\"apple-mobile-web-app-title\" content=\"Patch\">\n</head>");
            b = h.getBytes(StandardCharsets.UTF_8);
        }
        repondre(x, 200, type(f.getName()), b);
    }

    static String type(String n) {
        n = n.toLowerCase(Locale.ROOT);
        if (n.endsWith(".html")) return "text/html; charset=utf-8";
        if (n.endsWith(".js")) return "text/javascript; charset=utf-8";
        if (n.endsWith(".css")) return "text/css; charset=utf-8";
        if (n.endsWith(".json")) return "application/json";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".svg")) return "image/svg+xml";
        if (n.endsWith(".woff2")) return "font/woff2";
        if (n.endsWith(".woff")) return "font/woff";
        if (n.endsWith(".ttf")) return "font/ttf";
        if (n.endsWith(".pdf")) return "application/pdf";
        return "application/octet-stream";
    }

    static void repondre(HttpExchange x, int code, String type, byte[] b) throws IOException {
        x.getResponseHeaders().set("Content-Type", type);
        x.getResponseHeaders().set("Cache-Control", "no-store");
        x.sendResponseHeaders(code, b.length == 0 ? -1 : b.length);
        try (OutputStream o = x.getResponseBody()) { o.write(b); }
    }

    static byte[] lireTout(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }
}
