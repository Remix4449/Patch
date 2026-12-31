package fr.regie.patch;

/** Sur Windows, pas de mise à jour automatique : on retélécharge le zip. */
public class Maj {
    public void demarrer() { }
    public void verifier() { }
    public void telecharger() { }
    public void installer() { }
    public String etat() {
        return "{\"phase\":\"demo\",\"installe\":0,\"nomInstalle\":\"Windows\",\"publie\":0,\"nomPublie\":\"\"}";
    }

    /** Le PC n'a qu'un chemin vers internet : celui de Windows. */
    java.net.HttpURLConnection internet(String adresse, String plage) throws Exception {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(adresse).openConnection();
        c.setConnectTimeout(20000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", "patch-regie");
        if (plage != null) c.setRequestProperty("Range", plage);
        return c;
    }
}
