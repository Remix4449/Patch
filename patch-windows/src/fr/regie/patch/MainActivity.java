package fr.regie.patch;

import android.content.Context;

/**
 * Version bureau de l'activité : sur Windows, le choix des fichiers, l'impression
 * et l'enregistrement se font dans le navigateur (PC ou iPad, voir pont-pc.js).
 * Le serveur ne garde que l'état que Regie lit.
 */
public class MainActivity extends Context {
    public final Maj maj = new Maj();
    public volatile String gdtfJson = "{}";
    public volatile String fichierJson = "{}";
    public volatile String agendaPerm = "non";

    public void choisirGdtf() { gdtfJson = "{}"; }
    public void choisirMvr() { gdtfJson = "{}"; }
    public void ouvrirFichier() { fichierJson = "{}"; }
    public void enregistrerFichier(String nom, String mime, String contenu) { fichierJson = "{\"pret\":true}"; }
    public void imprimerHtml(String html, String nom) { }
    public boolean agendaAutorise() { return false; }
    public boolean agendaEcritAutorise() { return false; }
    public void demanderAgenda() { agendaPerm = "non"; }
    public boolean ajouterAgenda(String t, String l, String n, long d, long f, boolean j) { return false; }
}
