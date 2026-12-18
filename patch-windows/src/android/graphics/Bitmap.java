package android.graphics;

import java.awt.image.BufferedImage;
import java.io.OutputStream;

/** Doublure de bureau pour l'aperçu NDI : une image ARGB enregistrée en JPEG. */
public class Bitmap {
    public enum Config { ARGB_8888 }
    public enum CompressFormat { JPEG }
    private final BufferedImage img;
    private Bitmap(BufferedImage i) { img = i; }
    public static Bitmap createBitmap(int[] px, int l, int h, Config c) {
        BufferedImage i = new BufferedImage(l, h, BufferedImage.TYPE_INT_RGB);
        i.setRGB(0, 0, l, h, px, 0, l);
        return new Bitmap(i);
    }
    public boolean compress(CompressFormat f, int qualite, OutputStream o) {
        try { return javax.imageio.ImageIO.write(img, "jpg", o); } catch (Exception e) { return false; }
    }
    public void recycle() { }
}
