package fr.regie.patch;

import android.content.ContentResolver;

/** Pas d'agenda système sur la version Windows. */
public class Agenda {
    public static String agendas(ContentResolver cr) { return "[]"; }
    public static String lire(ContentResolver cr, String ids, long d, long f) { return "[]"; }
    public static String ecrire(ContentResolver cr, long cal, long ev, String t, String l, String n,
                                long d, long f, boolean j) { return "{\"erreur\":\"pas d'agenda sur Windows\"}"; }
    public static boolean retirer(ContentResolver cr, long ev) { return false; }
}
