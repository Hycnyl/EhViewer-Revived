// Copyright 2026 Hycnyl. SPDX-License-Identifier: GPL-3.0-or-later
package com.ehviewer.upgradefixture;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.UriPermission;
import android.content.res.AssetManager;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/** Runs within the actual signed APK's process, on both sides of the package upgrade. */
public final class UpgradeProbe extends Instrumentation {
    private static final String TARGET = "moe.hycnyl.ehviewer";
    private static final String AUTHORITY = "com.ehviewer.upgradefixture.documents";
    private static final Uri TREE = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "root");
    private static final int ACCESS = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private static final String PREFS = "datastore/" + TARGET + "_preferences.preferences_pb";
    private Bundle arguments;
    private Exception setupError;

    @Override
    public void onCreate(Bundle args) {
        super.onCreate(args);
        arguments = args;
        if ("seed".equals(args.getString("phase"))) {
            try {
                // App code sees these preferences on its first initialization.
                copyAsset(getContext().getAssets(), "settings.pb", new File(getTargetContext().getFilesDir(), PREFS));
            } catch (Exception error) {
                setupError = error;
            }
        }
        start();
    }

    @Override
    public void onStart() {
        Bundle result = new Bundle();
        try {
            if (setupError != null) throw setupError;
            Context app = getTargetContext();
            AssetManager assets = getContext().getAssets();
            String expectedVersion = arguments.getString("version");
            require(expectedVersion.equals(app.getPackageManager().getPackageInfo(TARGET, 0).versionName), "Installed release version");
            boolean seed = "seed".equals(arguments.getString("phase"));
            if (seed) {
                app.getContentResolver().call(Uri.parse("content://" + AUTHORITY), "seed-and-grant", null, null);
                app.getContentResolver().takePersistableUriPermission(TREE, ACCESS);
            }
            Intent launcher = app.getPackageManager().getLaunchIntentForPackage(TARGET);
            require(launcher != null, "Launch intent");
            Activity activity = startActivitySync(launcher);
            require(activity != null, "Signed APK activity startup");
            File database = app.getDatabasePath("eh.db");
            JSONObject manifest = new JSONObject(new String(asset(assets, "fixture.json"), StandardCharsets.UTF_8));
            try (SQLiteDatabase db = awaitDatabase(database)) {
                if (seed) {
                    db.beginTransaction();
                    try {
                        JSONArray seedSql = manifest.getJSONArray("seed");
                        for (int i = 0; i < seedSql.length(); i++) db.execSQL(seedSql.getString(i));
                        db.setTransactionSuccessful();
                    } finally {
                        db.endTransaction();
                    }
                }
                JSONArray rows = manifest.getJSONArray("queries");
                for (int i = 0; i < rows.length(); i++) {
                    JSONArray query = rows.getJSONArray(i);
                    try (Cursor cursor = db.rawQuery(query.getString(0), null)) {
                        require(cursor.moveToFirst() && query.getString(1).equals(cursor.getString(0)) && !cursor.moveToNext(), query.getString(0));
                    }
                }
            }
            if (seed) {
                copyTree(assets, "disk-cache", new File(app.getCacheDir(), "spider_info_v2_1"));
                copyTree(assets, "external-temp", new File(Objects.requireNonNull(app.getExternalFilesDir(null)), "temp"));
            }
            boolean grant = false;
            for (UriPermission permission : app.getContentResolver().getPersistedUriPermissions()) {
                if (TREE.equals(permission.getUri()) && permission.isReadPermission() && permission.isWritePermission()) grant = true;
            }
            require(grant, "Persisted read and write SAF tree permission");
            JSONArray saf = manifest.getJSONArray("saf");
            for (int i = 0; i < saf.length(); i++) {
                String name = saf.getString(i);
                Uri file = DocumentsContract.buildDocumentUriUsingTree(TREE, "root/" + name);
                try (InputStream input = app.getContentResolver().openInputStream(file)) {
                    require(Arrays.equals(asset(assets, "tree/" + name), read(input)), "SAF file changed: " + name);
                }
            }
            Uri writeProbe = DocumentsContract.buildDocumentUriUsingTree(TREE, "root/probe.bin");
            try (OutputStream output = app.getContentResolver().openOutputStream(writeProbe, "wt")) {
                Objects.requireNonNull(output).write(new byte[]{42});
            }
            try (InputStream input = app.getContentResolver().openInputStream(writeProbe)) {
                require(read(input)[0] == 42, "SAF write still works");
            }
            byte[] actualPrefs = disk(new File(app.getFilesDir(), PREFS));
            for (String key : Objects.requireNonNull(assets.list("setting-entries"))) {
                require(contains(actualPrefs, asset(assets, "setting-entries/" + key)), "Preference lost: " + key);
            }
            JSONArray privateFiles = manifest.getJSONArray("private");
            for (int i = 0; i < privateFiles.length(); i++) {
                String name = privateFiles.getString(i);
                File location = name.startsWith("disk-cache/") ? app.getCacheDir() : app.getExternalFilesDir(null);
                String relative = name.replaceFirst("^disk-cache/", "spider_info_v2_1/").replaceFirst("^external-temp/", "temp/");
                require(Arrays.equals(asset(assets, name), disk(new File(Objects.requireNonNull(location), relative))), "Private fixture changed: " + name);
            }
            result.putString("fixture_pass", expectedVersion + " SQLite, preferences, SAF, download files and cache");
            finish(Activity.RESULT_OK, result);
        } catch (Exception error) {
            Log.e("UpgradeProbe", "Migration probe failed", error);
            result.putString("fixture_error", Log.getStackTraceString(error));
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private static SQLiteDatabase awaitDatabase(File file) throws IOException {
        for (int i = 0; i < 100; i++) {
            if (file.isFile()) {
                SQLiteDatabase db = SQLiteDatabase.openDatabase(file.getPath(), null, SQLiteDatabase.OPEN_READWRITE);
                try (Cursor cursor = db.rawQuery("SELECT name FROM sqlite_master WHERE name='DOWNLOADS'", null)) {
                    if (cursor.moveToFirst()) return db;
                }
                db.close();
            }
            SystemClock.sleep(200);
        }
        throw new IOException("The real app did not open its Room database");
    }

    private static void require(boolean test, String detail) throws IOException {
        if (!test) throw new IOException(detail);
    }

    private static byte[] read(InputStream input) throws IOException {
        require(input != null, "Input stream");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        pump(input, bytes);
        return bytes.toByteArray();
    }

    private static void pump(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[8192];
        for (int size; (size = input.read(buffer)) != -1; ) output.write(buffer, 0, size);
    }

    private static byte[] disk(File file) throws IOException {
        try (InputStream input = new java.io.FileInputStream(file)) { return read(input); }
    }

    private static byte[] asset(AssetManager assets, String name) throws IOException {
        try (InputStream input = assets.open(name)) { return read(input); }
    }

    private static void copyAsset(AssetManager assets, String name, File to) throws IOException {
        File parent = Objects.requireNonNull(to.getParentFile());
        require(parent.isDirectory() || parent.mkdirs(), "Cannot create " + parent);
        try (InputStream input = assets.open(name); OutputStream output = new FileOutputStream(to)) { pump(input, output); }
    }

    private static void copyTree(AssetManager assets, String path, File to) throws IOException {
        String[] children = Objects.requireNonNull(assets.list(path));
        if (children.length == 0) {
            copyAsset(assets, path, to);
        } else {
            for (String child : children) copyTree(assets, path + "/" + child, new File(to, child));
        }
    }

    private static boolean contains(byte[] bytes, byte[] entry) {
        for (int i = 0; i <= bytes.length - entry.length; i++) {
            int matched = 0;
            while (matched < entry.length && bytes[i + matched] == entry[matched]) matched++;
            if (matched == entry.length) return true;
        }
        return false;
    }

    /** Exposes an actual persisted, prefix-scoped SAF URI backed by isolated fixture files. */
    public static final class Tree extends ContentProvider {
        @Override public boolean onCreate() { return true; }

        private File root() { return new File(Objects.requireNonNull(getContext()).getFilesDir(), "tree"); }

        private File resolve(Uri uri) {
            String id = DocumentsContract.getDocumentId(uri);
            if (id.equals("root")) return root();
            if (!id.startsWith("root/")) throw new IllegalArgumentException(id);
            File file = root();
            for (String part : id.substring(5).split("/")) {
                if (part.isEmpty() || part.equals(".") || part.equals("..")) throw new IllegalArgumentException(id);
                file = new File(file, part);
            }
            return file;
        }

        private void enforce(Uri uri, int mode) {
            Context ctx = Objects.requireNonNull(getContext());
            if (!TARGET.equals(getCallingPackage()) || ctx.checkUriPermission(uri, Binder.getCallingPid(), Binder.getCallingUid(), mode) != 0) {
                throw new SecurityException("Fixture tree requires the Android URI grant");
            }
        }

        @Override public Bundle call(String method, String arg, Bundle extras) {
            if (!"seed-and-grant".equals(method) || !TARGET.equals(getCallingPackage())) throw new SecurityException(method);
            Context ctx = Objects.requireNonNull(getContext());
            try {
                copyTree(ctx.getAssets(), "tree", root());
                ctx.grantUriPermission(TARGET, TREE, ACCESS | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
                return new Bundle();
            } catch (IOException error) {
                throw new IllegalStateException(error);
            }
        }

        @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
            enforce(uri, mode.indexOf('w') >= 0 ? Intent.FLAG_GRANT_WRITE_URI_PERMISSION : Intent.FLAG_GRANT_READ_URI_PERMISSION);
            return ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.parseMode(mode));
        }

        @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
            enforce(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            MatrixCursor cursor = new MatrixCursor(projection == null ? new String[]{Document.COLUMN_DISPLAY_NAME} : projection);
            File file = resolve(uri);
            boolean children = "children".equals(uri.getLastPathSegment());
            File[] entries = children ? file.listFiles() : file.exists() ? new File[]{file} : null;
            if (entries != null) for (File item : entries) {
                MatrixCursor.RowBuilder row = cursor.newRow();
                for (String column : cursor.getColumnNames()) {
                    switch (column) {
                        case Document.COLUMN_DISPLAY_NAME: row.add(item.getName()); break;
                        case Document.COLUMN_MIME_TYPE: row.add(item.isDirectory() ? Document.MIME_TYPE_DIR : "application/octet-stream"); break;
                        case Document.COLUMN_LAST_MODIFIED: row.add(item.lastModified()); break;
                        case Document.COLUMN_SIZE: row.add(item.length()); break;
                        default: row.add(null); break;
                    }
                }
            }
            return cursor;
        }

        @Override public String getType(Uri uri) { return "application/octet-stream"; }
        @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
        @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
        @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
    }
}
