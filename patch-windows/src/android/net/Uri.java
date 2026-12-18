package android.net;
import java.io.File;
public class Uri {
    public final File fichier;
    private Uri(File f) { fichier = f; }
    public static Uri fromFile(File f) { return new Uri(f); }
    public String getLastPathSegment() { return fichier.getName(); }
    @Override public String toString() { return fichier.toURI().toString(); }
}
