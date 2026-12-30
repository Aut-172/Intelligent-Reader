package reader.androidapp;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

public final class ExportTestProvider extends ContentProvider {
    private static final Pattern TARGET_NAME = Pattern.compile("[a-f0-9-]{36}");

    @Override public boolean onCreate() { return true; }

    private File targetFile(Uri uri) throws FileNotFoundException {
        List<String> segments = uri.getPathSegments();
        if (segments.size() != 1 || !TARGET_NAME.matcher(segments.get(0)).matches()) {
            throw new FileNotFoundException(uri.toString());
        }
        return new File(Objects.requireNonNull(getContext()).getFilesDir(), "export-test-" + segments.get(0) + ".md");
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File target = targetFile(uri);
        if ("wt".equals(mode)) {
            return ParcelFileDescriptor.open(target, ParcelFileDescriptor.MODE_CREATE
                | ParcelFileDescriptor.MODE_WRITE_ONLY | ParcelFileDescriptor.MODE_TRUNCATE);
        }
        if ("r".equals(mode)) return ParcelFileDescriptor.open(target, ParcelFileDescriptor.MODE_READ_ONLY);
        throw new FileNotFoundException(mode);
    }

    @Override public int delete(Uri uri, String selection, String[] selectionArgs) {
        try {
            return targetFile(uri).delete() ? 1 : 0;
        } catch (FileNotFoundException ignored) {
            return 0;
        }
    }

    @Override public String getType(Uri uri) { return "text/markdown"; }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }
}
