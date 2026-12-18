package android.content;
/** Doublure de bureau : juste assez pour compiler les sources Android partagées. */
public class Context {
    public Context getApplicationContext() { return this; }
    public ContentResolver getContentResolver() { return new ContentResolver(); }
}
