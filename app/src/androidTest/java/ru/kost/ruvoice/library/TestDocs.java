package ru.kost.ruvoice.library;

import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import java.io.File;
import java.io.FileNotFoundException;

/** Файлы из cache/docs тестового пакета. Номер документа, как у настоящей памяти телефона, - путь: "mem:Books/a.fb2". */
public class TestDocs extends DocumentsProvider {
    static final String AUTHORITY = "ru.kost.ruvoice.test.docs";
    /** Карта вынута. */
    static volatile boolean down;
    /** Список папки еще не пришел. */
    static volatile boolean loading;
    static volatile int queries;
    /** Папку с этим именем провайдер не отдает. */
    static volatile String shut;
    /** Провайдер не умеет переименовывать. */
    static volatile boolean plain;
    /** Временный файл записать дают, а заменить им прежний нет: тот обрезан. */
    static volatile boolean stuck;
    /** Сколько мс провайдер думает над новым файлом. */
    static volatile long slow;
    /** Сколько мс провайдер думает над списком папки. */
    static volatile long lag;

    static File base(Context c) { return new File(c.getCacheDir(), "docs"); }
    private File file(String id) throws FileNotFoundException {
        File f = new File(base(getContext()), id.substring(id.indexOf(':') + 1));
        if (down || !f.exists()) throw new FileNotFoundException(id);
        return f;
    }

    private static final String[] COLS = {Document.COLUMN_LAST_MODIFIED, Document.COLUMN_SIZE, Document.COLUMN_MIME_TYPE, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_DOCUMENT_ID, Document.COLUMN_FLAGS};
    private static void row(MatrixCursor c, String id, File f) {
        c.newRow().add(Document.COLUMN_DOCUMENT_ID, id).add(Document.COLUMN_DISPLAY_NAME, f.getName()).add(Document.COLUMN_FLAGS, plain ? 0 : Document.FLAG_SUPPORTS_RENAME)
            .add(Document.COLUMN_MIME_TYPE, f.isDirectory() ? Document.MIME_TYPE_DIR : "application/octet-stream")
            .add(Document.COLUMN_SIZE, f.length()).add(Document.COLUMN_LAST_MODIFIED, f.lastModified());
    }

    @Override public boolean onCreate() { return true; }
    @Override public Cursor queryRoots(String[] p) { return new MatrixCursor(new String[] {Root.COLUMN_ROOT_ID}); }
    @Override public Cursor queryDocument(String id, String[] p) throws FileNotFoundException { MatrixCursor c = new MatrixCursor(COLS); row(c, id, file(id)); return c; }
    @Override public Cursor queryChildDocuments(String id, String[] p, String sort) throws FileNotFoundException {
        queries++; android.os.SystemClock.sleep(lag);
        MatrixCursor c = new MatrixCursor(COLS); File[] all = file(id).listFiles();
        if (file(id).getName().equals(shut)) throw new IllegalStateException(id);
        if (loading) { android.os.Bundle x = new android.os.Bundle(); x.putBoolean(android.provider.DocumentsContract.EXTRA_LOADING, true); c.setExtras(x); return c; }
        if (all != null) for (File f : all) row(c, id.endsWith(":") ? id + f.getName() : id + "/" + f.getName(), f);
        return c;
    }
    /** Как у памяти телефона: файла нет - исключение, а не false. */
    @Override public boolean isChildDocument(String parent, String id) {
        try { file(id); } catch (FileNotFoundException e) { throw new IllegalArgumentException("Failed to determine if " + id + " is child of " + parent + ": " + e); }
        return id.startsWith(parent.endsWith(":") ? parent : parent + "/");
    }
    @Override public ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal s) throws FileNotFoundException {
        if (stuck && mode.contains("w") && !id.endsWith(".tmp")) { try { new java.io.FileOutputStream(file(id)).close(); } catch (java.io.IOException e) { } throw new FileNotFoundException(id); }
        return ParcelFileDescriptor.open(file(id), ParcelFileDescriptor.parseMode(mode));
    }
    /** Занятое имя получает " (1)", как в памяти телефона. */
    @Override public String createDocument(String parent, String mime, String name) throws FileNotFoundException {
        if (stuck && !name.endsWith(".tmp")) throw new FileNotFoundException(name);
        File dir = file(parent), f = new File(dir, name); int dot = Document.MIME_TYPE_DIR.equals(mime) ? -1 : name.lastIndexOf('.');
        for (int i = 1; f.exists(); i++) f = new File(dir, dot < 0 ? name + " (" + i + ")" : name.substring(0, dot) + " (" + i + ")" + name.substring(dot));
        try { if (!(Document.MIME_TYPE_DIR.equals(mime) ? f.mkdir() : f.createNewFile())) throw new FileNotFoundException(name); }
        catch (java.io.IOException e) { throw new FileNotFoundException(e.toString()); }
        android.os.SystemClock.sleep(slow);
        return parent.endsWith(":") ? parent + f.getName() : parent + "/" + f.getName();
    }
    @Override public String renameDocument(String id, String name) throws FileNotFoundException {
        if (stuck) throw new FileNotFoundException(name);
        if (plain) throw new UnsupportedOperationException();
        File f = file(id), to = new File(f.getParentFile(), name);
        if (to.exists() || !f.renameTo(to)) throw new FileNotFoundException(name);
        return id.substring(0, Math.max(id.lastIndexOf('/'), id.indexOf(':')) + 1) + name;
    }
    @Override public void deleteDocument(String id) throws FileNotFoundException { TestDocsControl.delete(file(id)); }
}
