package ru.duet.tasks;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.UUID;

final class HostDatabase extends SQLiteOpenHelper {
    private static final int LIMIT = 150;

    static final class Problem extends Exception {
        final int status;
        Problem(int status, String message) { super(message); this.status = status; }
    }

    HostDatabase(Context context) {
        super(context, "duet-host.sqlite", null, 1);
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE task (position INTEGER PRIMARY KEY, id TEXT UNIQUE NOT NULL, "
                + "title TEXT NOT NULL, note TEXT NOT NULL, done INTEGER NOT NULL DEFAULT 0)");
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        throw new IllegalStateException("Missing Duet host database migration");
    }

    synchronized JSONObject access(String route, boolean sender, JSONObject body) throws Exception {
        SQLiteDatabase db = getWritableDatabase();
        if (body != null) {
            if (sender != route.equals("/tasks")) throw new Problem(403, "Role cannot perform this action");
            db.beginTransaction();
            try {
                String id = validateId(body.opt("id"));
                if (sender) insert(db, id, body);
                else complete(db, id, body);
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        }
        JSONArray result = new JSONArray();
        try (Cursor rows = db.rawQuery("SELECT id,title,note,done FROM task ORDER BY position DESC", null)) {
            while (rows.moveToNext()) {
                result.put(new JSONObject().put("id", rows.getString(0)).put("title", rows.getString(1))
                        .put("note", rows.getString(2)).put("done", rows.getInt(3) != 0));
            }
        }
        return new JSONObject().put("tasks", result);
    }

    private void insert(SQLiteDatabase db, String id, JSONObject body) throws Problem {
        String title = validateText(body.opt("title"), 100);
        String note = validateText(body.opt("note"), 400);
        if (title.isEmpty()) throw new Problem(400, "Title required");
        try (Cursor existing = db.rawQuery("SELECT title,note FROM task WHERE id=?", new String[]{id})) {
            if (existing.moveToFirst()) {
                if (!title.equals(existing.getString(0)) || !note.equals(existing.getString(1))) {
                    throw new Problem(409, "Task id already used");
                }
                return;
            }
        }

        try (Cursor count = db.rawQuery("SELECT COUNT(*) FROM task", null)) {
            if (count.moveToFirst() && count.getInt(0) >= LIMIT) throw new Problem(422, "Task limit reached");
        }
        ContentValues values = new ContentValues();
        values.put("id", id);
        values.put("title", title);
        values.put("note", note);
        db.insertOrThrow("task", null, values);
    }

    private void complete(SQLiteDatabase db, String id, JSONObject body) throws Problem {
        if (!(body.opt("done") instanceof Boolean done)) throw new Problem(400, "Boolean status required");
        ContentValues values = new ContentValues();
        values.put("done", done ? 1 : 0);
        if (db.update("task", values, "id=?", new String[]{id}) != 1) throw new Problem(404, "Task not found");
    }

    private String validateId(Object value) throws Problem {
        if (value instanceof String id && id.length() == 36) {
            try {
                if (UUID.fromString(id).toString().equals(id)) return id;
            } catch (IllegalArgumentException ignored) {}
        }
        throw new Problem(400, "Invalid task id");
    }

    private String validateText(Object value, int limit) throws Problem {
        if (!(value instanceof String text) || text.length() > limit || text.contains("\0")) {
            throw new Problem(400, "Invalid text");
        }
        return text.trim();
    }
}
