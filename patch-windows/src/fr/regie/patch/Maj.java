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
}
