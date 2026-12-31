package fr.regie.patch;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Mises à jour du Panda (Patch et Q visualiser), demandées à Q visualiser sur
 * son port 8484. Le téléphone n'envoie que l'ordre et le code : c'est le Panda
 * qui télécharge et vérifie la version publiée. Fait en Java parce que Q
 * visualiser refuse les ordres venus d'une page qui n'est pas la sienne.
 */
class Panda {
    private static final String PRIVEE =
            "(10\\.\\d{1,3}|192\\.168|172\\.(1[6-9]|2\\d|3[01]))\\.\\d{1,3}\\.\\d{1,3}";

    private volatile boolean encours = false;
    private volatile String erreur = "", adresse = "", corps = "";
    private volatile int tour = 0;

    /** Sans ordre, lit seulement l'état. */
    synchronized void demander(final String ip, final String ordre, final String code) {
        if (encours) return;
        encours = true;
        new Thread(() -> {
            HttpURLConnection c = null;
            String err = "", rep = "";
            try {
                if (!ip.matches(PRIVEE)) throw new Exception("adresse hors du réseau local");
                c = (HttpURLConnection) new URL("http://" + ip + ":8484/api/patch").openConnection(Proxy.NO_PROXY);
                c.setInstanceFollowRedirects(false);
                c.setUseCaches(false);
                c.setConnectTimeout(3000);
                c.setReadTimeout(15000);
                if (!ordre.isEmpty()) {
                    byte[] b = new JSONObject().put("action", ordre).put("code", code)
                            .toString().getBytes(StandardCharsets.UTF_8);
                    c.setRequestMethod("POST");
                    c.setDoOutput(true);
                    c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    c.setFixedLengthStreamingMode(b.length);
                    try (OutputStream o = c.getOutputStream()) { o.write(b); }
                }
                int r = c.getResponseCode();
                if (r != 200 && r != 403) throw new Exception("réponse " + r);   // 403 : refus expliqué dans le corps
                try (InputStream in = r == 200 ? c.getInputStream() : c.getErrorStream()) {
                    ByteArrayOutputStream tout = new ByteArrayOutputStream();
                    byte[] t = new byte[8192]; int n;
                    while ((n = in.read(t)) > 0 && tout.size() < 100000) tout.write(t, 0, n);
                    rep = tout.toString("UTF-8");
                }
                new JSONObject(rep);   // un autre programme sur ce port ne répond pas en JSON
            } catch (Exception e) {
                rep = "";
                err = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            } finally {
                if (c != null) c.disconnect();
            }
            adresse = ip; erreur = err; corps = rep;
            tour++;
            encours = false;
        }, "panda").start();
    }

    String etat() {
        try {
            JSONObject o = new JSONObject().put("encours", encours).put("tour", tour)
                    .put("adresse", adresse).put("erreur", erreur);
            String c = corps;
            if (!c.isEmpty()) o.put("rep", new JSONObject(c));
            return o.toString();
        } catch (Exception e) { return "{}"; }
    }
}
