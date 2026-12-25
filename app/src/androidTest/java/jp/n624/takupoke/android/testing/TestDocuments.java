package jp.n624.takupoke.android.testing;

import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * Files of the test APK for the app under test. The document ID is the file name.
 * Java, because this process does not have the Kotlin library of the app.
 */
public final class TestDocuments extends DocumentsProvider {
    private static final String APP = "jp.n624.takupoke.android";
    private static final String[] ROOT = {Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_FLAGS};
    private static final String[] DOCUMENT = {
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS,
    };

    @Override public boolean onCreate() {
        return true;
    }

    private File directory() {
        File result = new File(getContext().getCacheDir(), "test-documents");
        result.mkdirs();
        return result;
    }

    private File file(String id) throws FileNotFoundException {
        if (!id.matches("[A-Za-z0-9._-]{1,80}")) throw new FileNotFoundException();
        return new File(directory(), id);
    }

    @Override public Cursor queryRoots(String[] projection) {
        MatrixCursor cursor = new MatrixCursor(ROOT);
        cursor.addRow(new Object[] {"test", "root", "Test files", 0});
        return cursor;
    }

    private void add(MatrixCursor cursor, String[] columns, String id) throws FileNotFoundException {
        boolean root = id.equals("root");
        File file = root ? directory() : file(id);
        if (!file.exists()) throw new FileNotFoundException();
        Object[] row = new Object[columns.length];
        for (int i = 0; i < columns.length; i++) {
            switch (columns[i]) {
                case Document.COLUMN_DOCUMENT_ID: row[i] = id; break;
                case Document.COLUMN_DISPLAY_NAME: row[i] = id; break;
                case Document.COLUMN_MIME_TYPE: row[i] = root ? Document.MIME_TYPE_DIR : type(id); break;
                case Document.COLUMN_SIZE: row[i] = file.length(); break;
                case Document.COLUMN_LAST_MODIFIED: row[i] = file.lastModified(); break;
                case Document.COLUMN_FLAGS: row[i] = 0; break;
                default: row[i] = null;
            }
        }
        cursor.addRow(row);
    }

    private static String type(String id) {
        return id.endsWith(".xlsx") ? "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" : "application/pdf";
    }

    @Override public Cursor queryDocument(String id, String[] projection) throws FileNotFoundException {
        String[] columns = projection == null ? DOCUMENT : projection;
        MatrixCursor cursor = new MatrixCursor(columns);
        add(cursor, columns, id);
        cursor.setNotificationUri(getContext().getContentResolver(), uri(id));
        return cursor;
    }

    @Override public Cursor queryChildDocuments(String parent, String[] projection, String order) throws FileNotFoundException {
        String[] columns = projection == null ? DOCUMENT : projection;
        MatrixCursor cursor = new MatrixCursor(columns);
        for (String name : directory().list()) add(cursor, columns, name);
        return cursor;
    }

    @Override public ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal signal) throws FileNotFoundException {
        if (!mode.equals("r")) throw new FileNotFoundException();
        return ParcelFileDescriptor.open(file(id), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    static Uri uri(String id) {
        return DocumentsContract.buildDocumentUri("jp.n624.takupoke.android.test.files", id);
    }

    /** `Control` below changes the files; this provider itself is read-only like a real one. */
    static final class Files {
        private Files() {}

        static Bundle change(TestDocumentsControl control, String method, String id, Bundle extras) {
            if (!id.matches("[A-Za-z0-9._-]{1,80}")) throw new IllegalArgumentException();
            long token = Binder.clearCallingIdentity();
            try {
                File directory = new File(control.getContext().getCacheDir(), "test-documents");
                directory.mkdirs();
                File file = new File(directory, id);
                if (method.equals("remove")) {
                    file.delete();
                } else if (method.equals("write")) {
                    try (FileOutputStream output = new FileOutputStream(file)) {
                        output.write(extras.getByteArray("bytes"));
                    }
                    if (extras.containsKey("modified")) file.setLastModified(extras.getLong("modified"));
                } else if (method.equals("revoke")) {
                    control.getContext().revokeUriPermission(uri(id), Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    return Bundle.EMPTY;
                } else {
                    throw new IllegalArgumentException();
                }
                control.getContext().grantUriPermission(APP, uri(id),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                control.getContext().getContentResolver().notifyChange(uri(id), null);
                return Bundle.EMPTY;
            } catch (IOException error) {
                throw new IllegalStateException(error);
            } finally {
                Binder.restoreCallingIdentity(token);
            }
        }
    }
}
