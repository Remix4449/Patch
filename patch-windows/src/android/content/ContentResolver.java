package android.content;
import android.net.Uri;
import java.io.*;
/** Doublure de bureau : une Uri n'est ici qu'un fichier local. */
public class ContentResolver {
    public InputStream openInputStream(Uri u) throws IOException { return new FileInputStream(u.fichier); }
}
