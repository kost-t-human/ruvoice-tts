package ru.kost.ruvoice.library;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

/** Рука теста в процессе [TestDocs]: файлы, "вынуть карту", выдать и отозвать право на папку, как это делает системное окно. */
public class TestDocsControl extends ContentProvider {
    private static final String APP = "ru.kost.ruvoice";

    @Override public Bundle call(String method, String arg, Bundle x) {
        File f = arg == null ? null : new File(TestDocs.base(getContext()), arg); Bundle out = new Bundle();
        try {
            switch (method) {
                case "clear": delete(TestDocs.base(getContext())); TestDocs.down = false; TestDocs.shut = null; TestDocs.loading = false; TestDocs.plain = false; TestDocs.stuck = false; TestDocs.slow = 0; TestDocs.lag = 0; TestDocs.base(getContext()).mkdirs(); break;
                case "write": write(f, x.getByteArray("bytes")); break;
                // много одинаковых книг: папки по сотне. NN в тексте - номер книги, PP - номер семерки, к которой она относится
                case "many": for (int i = 0; i < x.getInt("n"); i++) write(new File(f, "Полка " + i / 100 + "/Книга " + i + ".fb2"), x.getString("text").replace("NN", "" + i).replace("PP", "" + i / 7).getBytes("UTF-8")); break;
                case "delete": delete(f); break;
                case "tts": out.putInt("asked", ru.kost.ruvoice.MuteTts.asked); out.putBoolean("playing", ru.kost.ruvoice.MuteTts.playing); ru.kost.ruvoice.MuteTts.fails = "fails".equals(arg); ru.kost.ruvoice.MuteTts.speaks = "speaks".equals(arg); ru.kost.ruvoice.MuteTts.gives = "gives".equals(arg); out.putStringArray("said", ru.kost.ruvoice.MuteTts.said.toArray(new String[0])); break;
                case "age": f.setLastModified(x.getLong("at")); break;
                case "shut": TestDocs.shut = arg; break;
                case "down": TestDocs.down = x.getBoolean("on"); break;
                case "loading": TestDocs.loading = x.getBoolean("on"); break;
                case "grant": getContext().grantUriPermission(APP, tree(arg), Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION); break;
                // как окно выбора папки или нового файла: и на запись
                case "grantWrite": getContext().grantUriPermission(APP, x.<Uri>getParcelable("uri"), (x.getBoolean("read") ? Intent.FLAG_GRANT_READ_URI_PERMISSION : 0) | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | (x.getBoolean("tree") ? Intent.FLAG_GRANT_PREFIX_URI_PERMISSION : 0)); break;
                case "revoke": getContext().revokeUriPermission(tree(arg), Intent.FLAG_GRANT_READ_URI_PERMISSION); break;
                case "plain": TestDocs.plain = x.getBoolean("on"); break;
                case "stuck": TestDocs.stuck = x.getBoolean("on"); break;
                case "slow": TestDocs.slow = x.getLong("ms"); break;
                case "lag": TestDocs.lag = x.getLong("ms"); break;
                case "files": out.putStringArray("names", f.list()); break;
                case "read": { byte[] b = new byte[(int) f.length()]; try (java.io.DataInputStream i = new java.io.DataInputStream(new java.io.FileInputStream(f))) { i.readFully(b); } out.putByteArray("bytes", b); break; }
                case "queries":out.putInt("n", TestDocs.queries); TestDocs.queries = 0; break;
                default: throw new IllegalArgumentException(method);
            }
        } catch (IOException e) { throw new IllegalStateException(e); }
        return out;
    }

    private static Uri tree(String id) { return DocumentsContract.buildTreeDocumentUri(TestDocs.AUTHORITY, id); }
    private static void write(File f, byte[] b) throws IOException { f.getParentFile().mkdirs(); try (FileOutputStream o = new FileOutputStream(f)) { o.write(b); } }
    static void delete(File f) { File[] all = f.listFiles(); if (all != null) for (File c : all) delete(c); f.delete(); }

    @Override public boolean onCreate() { return true; }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
