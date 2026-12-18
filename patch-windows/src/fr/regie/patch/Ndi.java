package fr.regie.patch;

import android.content.Context;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** La découverte NDI passe par NsdManager sur Android ; pas encore portée sur Windows. */
public class Ndi {
    public static class Source {
        public String nom = "", machine = "", ip = "";
        public int port;
    }
    public final List<Source> sources = new CopyOnWriteArrayList<Source>();
    public volatile boolean encours;
    public Ndi(Context c) { }
    public void lancer() { }
    public void arreter() { }
}
