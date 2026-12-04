// Copyright 2026 Hycnyl. SPDX-License-Identifier: GPL-3.0-or-later
package com.hippo.ehviewer.spider;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Objects;

/** A test-only SAF provider. Its separate APK process has only the Android SDK on its classpath. */
public final class SpiderInfoTestProvider extends ContentProvider {
    public static final String AUTHORITY = "com.hippo.ehviewer.test.spiderinfo";
    private static final String ROOT_ID = "root";
    private static final String URI_EXTRA = "uri";
    private static final String BINARY_TYPE = "application/octet-stream";

    private volatile boolean interrupted;

    @Override
    public boolean onCreate() {
        return true;
    }

    private File root() {
        return new File(Objects.requireNonNull(getContext()).getCacheDir(), "spider-info-saf");
    }

    private File resolve(Uri uri) {
        String id = DocumentsContract.getDocumentId(uri);
        if (ROOT_ID.equals(id)) {
            return root();
        }
        if (!id.startsWith(ROOT_ID + "/")) {
            throw new IllegalArgumentException("Unknown fixture document");
        }
        return child(id.substring(ROOT_ID.length() + 1));
    }

    private File child(String name) {
        if (name.isEmpty() || name.equals(".") || name.equals("..") || name.indexOf('/') >= 0) {
            throw new IllegalArgumentException("Invalid fixture name");
        }
        return new File(root(), name);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        String[] columns = projection != null ? projection : new String[]{Document.COLUMN_MIME_TYPE, Document.COLUMN_LAST_MODIFIED};
        MatrixCursor cursor = new MatrixCursor(columns);
        File file = resolve(uri);
        if (file.exists()) {
            MatrixCursor.RowBuilder row = cursor.newRow();
            for (String column : columns) {
                row.add(switch (column) {
                    case Document.COLUMN_MIME_TYPE -> file.isDirectory() ? Document.MIME_TYPE_DIR : BINARY_TYPE;
                    case Document.COLUMN_DISPLAY_NAME -> file.getName();
                    case Document.COLUMN_LAST_MODIFIED -> file.lastModified();
                    default -> null;
                });
            }
        }
        return cursor;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File file = resolve(uri);
        if (interrupted && file.getName().equals(".ehviewer") && mode.indexOf('w') >= 0) {
            try (FileOutputStream output = new FileOutputStream(file)) {
                output.write(new byte[]{0, 1});
            } catch (IOException error) {
                throw new IllegalStateException("Could not truncate the fixture", error);
            }
            throw new FileNotFoundException("Test storage interrupted after truncation");
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode));
    }

    @Override
    @SuppressWarnings("deprecation")
    public Bundle call(String method, String arg, Bundle extras) {
        Bundle response = new Bundle();
        switch (method) {
            case "reset" -> reset();
            case "interrupt" -> interrupted = true;
            case "resume" -> interrupted = false;
            case "android:createDocument" -> {
                Bundle request = Objects.requireNonNull(extras);
                Uri parent = Objects.requireNonNull(request.getParcelable(URI_EXTRA));
                if (!ROOT_ID.equals(DocumentsContract.getDocumentId(parent))) {
                    throw new IllegalArgumentException("Expected the fixture root");
                }
                String name = Objects.requireNonNull(request.getString(Document.COLUMN_DISPLAY_NAME));
                File file = child(name);
                try {
                    if (!file.createNewFile()) {
                        throw new IllegalStateException("Fixture already exists");
                    }
                } catch (IOException error) {
                    throw new IllegalStateException("Could not create the fixture", error);
                }
                response.putParcelable(URI_EXTRA, DocumentsContract.buildDocumentUriUsingTree(parent, ROOT_ID + "/" + name));
            }
            case "android:deleteDocument" -> {
                Bundle request = Objects.requireNonNull(extras);
                File file = resolve(Objects.requireNonNull(request.getParcelable(URI_EXTRA)));
                if (!file.isFile() || !file.delete()) {
                    throw new IllegalStateException("Could not delete the fixture");
                }
            }
            default -> throw new UnsupportedOperationException(method);
        }
        return response;
    }

    private void reset() {
        interrupted = false;
        File directory = root();
        if (!directory.isDirectory() && !directory.mkdirs()) {
            throw new IllegalStateException("Could not prepare the fixture directory");
        }
        for (File file : Objects.requireNonNull(directory.listFiles())) {
            if (!file.delete()) {
                throw new IllegalStateException("Could not reset the fixture directory");
            }
        }
    }

    @Override
    public String getType(Uri uri) {
        return BINARY_TYPE;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException();
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException();
    }
}
