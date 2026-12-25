package jp.n624.takupoke.android.testing;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

/** Writes the files of {@link TestDocuments}. A documents provider itself accepts calls only from the system. */
public final class TestDocumentsControl extends ContentProvider {
    @Override public boolean onCreate() {
        return true;
    }

    @Override public Bundle call(String method, String id, Bundle extras) {
        return TestDocuments.Files.change(this, method, id, extras);
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] arguments, String order) {
        return null;
    }

    @Override public String getType(Uri uri) {
        return null;
    }

    @Override public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override public int delete(Uri uri, String selection, String[] arguments) {
        return 0;
    }

    @Override public int update(Uri uri, ContentValues values, String selection, String[] arguments) {
        return 0;
    }
}
