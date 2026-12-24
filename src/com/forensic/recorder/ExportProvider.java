package com.forensic.recorder;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;

/**
 * Zero-dependency ContentProvider to share exported session ZIP files via Android Share Sheet.
 */
public class ExportProvider extends ContentProvider {
    @Override
    public boolean onCreate() { return true; }

    private File resolveFile(Uri uri) throws FileNotFoundException {
        String name = uri.getLastPathSegment();
        if (name == null || name.contains("..") || name.contains("/")) {
            throw new FileNotFoundException("Invalid path");
        }
        File dir = new File(getContext().getCacheDir(), "exports");
        File f = new File(dir, name);
        if (!f.exists()) throw new FileNotFoundException(f.getAbsolutePath());
        return f;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        return ParcelFileDescriptor.open(resolveFile(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String sel, String[] selArgs, String sort) {
        try {
            File f = resolveFile(uri);
            String[] cols = { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE };
            MatrixCursor mc = new MatrixCursor(cols, 1);
            mc.addRow(new Object[] { f.getName(), f.length() });
            return mc;
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public String getType(Uri uri) { return "application/zip"; }
    @Override
    public Uri insert(Uri uri, ContentValues v) { return null; }
    @Override
    public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override
    public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
}
