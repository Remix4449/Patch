package fr.regie.patch;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Envoi du parc et des prêts vers la page web privée (Worker Cloudflare
 * derrière Cloudflare Access). Le jeton de service Access est saisi dans
 * l'application, sur le seul téléphone de son propriétaire : rien n'est dans
 * le code. Fait en Java parce qu'une page ouverte en file:// ne peut pas
 * franchir Access depuis fetch (pré-vol CORS refusé).
 */
class PageWeb {
    private volatile String etat = "repos", message = "", reponse = "";
    private volatile long quand = 0;

    void envoyer(String adresse, String id, String secret, String corps) {
        if ("envoi".equals(etat)) return;
        etat = "envoi"; message = ""; reponse = "";
        new Thread(() -> {
            HttpURLConnection c = null;
            try {
                String a = adresse.trim().replaceAll("/+$", "");
                if (!a.startsWith("http")) a = "https://" + a;
                c = (HttpURLConnection) new URL(a + "/api/envoi").openConnection();
                c.setInstanceFollowRedirects(false);   // Access renvoie vers sa page de connexion
                c.setConnectTimeout(10000);
                c.setReadTimeout(20000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                c.setRequestProperty("CF-Access-Client-Id", id.trim());
                c.setRequestProperty("CF-Access-Client-Secret", secret.trim());
                byte[] b = corps.getBytes(StandardCharsets.UTF_8);
                c.setFixedLengthStreamingMode(b.length);
                try (OutputStream o = c.getOutputStream()) { o.write(b); }
                int code = c.getResponseCode();
                if (code >= 200 && code < 300) {
                    // La réponse porte les prêts ajoutés ou rendus depuis la page web.
                    try (java.io.InputStream in = c.getInputStream()) {
                        java.io.ByteArrayOutputStream tout = new java.io.ByteArrayOutputStream();
                        byte[] t = new byte[8192]; int n;
                        while ((n = in.read(t)) > 0) tout.write(t, 0, n);
                        reponse = tout.toString("UTF-8");
                    }
                    etat = "ok"; quand = System.currentTimeMillis();
                }
                else {
                    etat = "erreur";
                    message = (code >= 300 && code < 400) || code == 401 || code == 403
                        ? "refusé par Cloudflare Access (jeton de service ?), code " + code
                        : "réponse " + code;
                }
            } catch (Exception e) {
                etat = "erreur";
                message = e.getClass().getSimpleName() + (e.getMessage() != null ? " : " + e.getMessage() : "");
            } finally {
                if (c != null) c.disconnect();
            }
        }, "page-web").start();
    }

    String etat() {
        try {
            return new JSONObject().put("etat", etat).put("message", message).put("quand", quand).put("reponse", reponse).toString();
        } catch (Exception e) { return "{}"; }
    }
}
