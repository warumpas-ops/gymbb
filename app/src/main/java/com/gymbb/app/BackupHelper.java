package com.gymbb.app;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Environment;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public class BackupHelper {

    private static final String BACKUP_DIR_NAME = "GymBB";
    private static final String BACKUP_FILE_NAME = "gymbb_backup.db";
    private static final String DB_NAME = "gymbb.db";

    public static File getBackupFile() {
        File dir = new File(Environment.getExternalStorageDirectory(), BACKUP_DIR_NAME);
        if (!dir.exists()) {
            dir.mkdirs();
        }
        return new File(dir, BACKUP_FILE_NAME);
    }

    public static boolean exportDatabase(Context context) {
        try {
            File dbFile = context.getDatabasePath(DB_NAME);
            if (!dbFile.exists()) {
                return false;
            }

            File backupFile = getBackupFile();
            copyFile(dbFile, backupFile);
            return true;
        } catch (Exception e) {
            e.printStackTrace();
            return false;
        }
    }

    public static boolean importDatabase(Context context) {
        SQLiteDatabase currentDb = null;
        SQLiteDatabase backupDb = null;
        try {
            File backupFile = getBackupFile();
            if (!backupFile.exists() || backupFile.length() == 0) {
                return false;
            }

            File dbFile = context.getDatabasePath(DB_NAME);
            if (dbFile.getParentFile() != null && !dbFile.getParentFile().exists()) {
                dbFile.getParentFile().mkdirs();
            }

            // If no local DB exists yet, copy directly
            if (!dbFile.exists() || dbFile.length() == 0) {
                new File(dbFile.getPath() + "-journal").delete();
                new File(dbFile.getPath() + "-wal").delete();
                new File(dbFile.getPath() + "-shm").delete();
                copyFile(backupFile, dbFile);
                return true;
            }

            // Merge backup into existing database without deleting new local data
            currentDb = SQLiteDatabase.openDatabase(dbFile.getPath(), null, SQLiteDatabase.OPEN_READWRITE);
            backupDb = SQLiteDatabase.openDatabase(backupFile.getPath(), null, SQLiteDatabase.OPEN_READONLY);

            currentDb.beginTransaction();
            try {
                // 1. Merge exercises by lowercase name
                Map<Long, Long> exIdMap = new HashMap<Long, Long>();
                Map<String, Long> existingExByName = new HashMap<String, Long>();
                Cursor ce = currentDb.rawQuery("SELECT id, name FROM exercises", null);
                while (ce.moveToNext()) {
                    String n = ce.getString(1);
                    if (n != null) {
                        existingExByName.put(n.trim().toLowerCase(Locale.US), ce.getLong(0));
                    }
                }
                ce.close();

                boolean backupHasStretch = hasColumn(backupDb, "exercises", "is_stretch");
                Cursor be = backupDb.rawQuery(
                        "SELECT id, name, muscle_group, notes" + (backupHasStretch ? ", is_stretch" : "") + " FROM exercises",
                        null);
                while (be.moveToNext()) {
                    long oldId = be.getLong(0);
                    String name = be.getString(1);
                    if (name == null) continue;
                    String key = name.trim().toLowerCase(Locale.US);
                    if (existingExByName.containsKey(key)) {
                        exIdMap.put(oldId, existingExByName.get(key));
                    } else {
                        ContentValues cv = new ContentValues();
                        cv.put("name", name.trim());
                        cv.put("muscle_group", be.getString(2));
                        cv.put("notes", be.getString(3));
                        cv.put("is_stretch", backupHasStretch ? be.getInt(4) : 0);
                        long newId = currentDb.insert("exercises", null, cv);
                        if (newId >= 0) {
                            existingExByName.put(key, newId);
                            exIdMap.put(oldId, newId);
                        }
                    }
                }
                be.close();

                // 2. Merge plans & groups by (lowercase name + is_group)
                Map<Long, Long> planIdMap = new HashMap<Long, Long>();
                Map<String, Long> existingPlanByKey = new HashMap<String, Long>();
                Cursor cp = currentDb.rawQuery("SELECT id, name, COALESCE(is_group, 0) FROM plans", null);
                while (cp.moveToNext()) {
                    String n = cp.getString(1);
                    int isGrp = cp.getInt(2);
                    if (n != null) {
                        existingPlanByKey.put(n.trim().toLowerCase(Locale.US) + "|" + isGrp, cp.getLong(0));
                    }
                }
                cp.close();

                boolean backupHasGroup = hasColumn(backupDb, "plans", "is_group");
                Cursor bp = backupDb.rawQuery(
                        "SELECT id, name, days" + (backupHasGroup ? ", COALESCE(is_group, 0)" : "") + " FROM plans",
                        null);
                while (bp.moveToNext()) {
                    long oldPlanId = bp.getLong(0);
                    String name = bp.getString(1);
                    String days = bp.getString(2);
                    int isGrp = backupHasGroup ? bp.getInt(3) : 0;
                    if (name == null) continue;
                    String key = name.trim().toLowerCase(Locale.US) + "|" + isGrp;
                    if (existingPlanByKey.containsKey(key)) {
                        planIdMap.put(oldPlanId, existingPlanByKey.get(key));
                    } else {
                        ContentValues cv = new ContentValues();
                        cv.put("name", name.trim());
                        cv.put("days", days != null ? days : "");
                        cv.put("is_group", isGrp);
                        long newPlanId = currentDb.insert("plans", null, cv);
                        if (newPlanId >= 0) {
                            existingPlanByKey.put(key, newPlanId);
                            planIdMap.put(oldPlanId, newPlanId);
                        }
                    }
                }
                bp.close();

                // Merge plan_exercises without duplicating exercises already in a plan/group
                Map<Long, Set<Long>> planExExists = new HashMap<Long, Set<Long>>();
                Cursor cpe = currentDb.rawQuery("SELECT plan_id, exercise_id FROM plan_exercises", null);
                while (cpe.moveToNext()) {
                    long pid = cpe.getLong(0);
                    long eid = cpe.getLong(1);
                    Set<Long> set = planExExists.get(pid);
                    if (set == null) {
                        set = new HashSet<Long>();
                        planExExists.put(pid, set);
                    }
                    set.add(eid);
                }
                cpe.close();

                boolean backupPeHasStretch = hasColumn(backupDb, "plan_exercises", "is_stretch");
                Cursor bpe = backupDb.rawQuery(
                        "SELECT plan_id, exercise_id, sets, reps, weight, rest_seconds, sort_order" +
                                (backupPeHasStretch ? ", is_stretch" : "") + " FROM plan_exercises",
                        null);
                while (bpe.moveToNext()) {
                    Long targetPlanId = planIdMap.get(bpe.getLong(0));
                    Long targetExId = exIdMap.get(bpe.getLong(1));
                    if (targetPlanId == null || targetExId == null) continue;
                    Set<Long> existingSet = planExExists.get(targetPlanId);
                    if (existingSet != null && existingSet.contains(targetExId)) continue;

                    ContentValues cv = new ContentValues();
                    cv.put("plan_id", targetPlanId);
                    cv.put("exercise_id", targetExId);
                    cv.put("sets", bpe.getInt(2));
                    cv.put("reps", bpe.getInt(3));
                    cv.put("weight", bpe.getDouble(4));
                    cv.put("rest_seconds", bpe.getInt(5));
                    cv.put("sort_order", bpe.getInt(6));
                    cv.put("is_stretch", backupPeHasStretch ? bpe.getInt(7) : 0);
                    currentDb.insert("plan_exercises", null, cv);

                    if (existingSet == null) {
                        existingSet = new HashSet<Long>();
                        planExExists.put(targetPlanId, existingSet);
                    }
                    existingSet.add(targetExId);
                }
                bpe.close();

                // 3. Merge sessions & session_sets (dedup by date_ms + plan_name)
                Set<String> existingSessions = new HashSet<String>();
                Cursor cs = currentDb.rawQuery("SELECT date_ms, plan_name FROM sessions", null);
                while (cs.moveToNext()) {
                    long dms = cs.getLong(0);
                    String pn = cs.getString(1);
                    existingSessions.add(dms + "|" + (pn != null ? pn.trim().toLowerCase(Locale.US) : ""));
                }
                cs.close();

                Map<Long, Long> sessionIdMap = new HashMap<Long, Long>();
                Cursor bs = backupDb.rawQuery(
                        "SELECT id, plan_id, plan_name, date_ms, duration_seconds, completed FROM sessions",
                        null);
                while (bs.moveToNext()) {
                    long oldSid = bs.getLong(0);
                    long oldPid = bs.getLong(1);
                    String pn = bs.getString(2);
                    long dms = bs.getLong(3);
                    int dur = bs.getInt(4);
                    int comp = bs.getInt(5);
                    String skey = dms + "|" + (pn != null ? pn.trim().toLowerCase(Locale.US) : "");
                    if (existingSessions.contains(skey)) continue;

                    Long mappedPid = planIdMap.get(oldPid);
                    ContentValues cv = new ContentValues();
                    cv.put("plan_id", mappedPid != null ? mappedPid : oldPid);
                    cv.put("plan_name", pn);
                    cv.put("date_ms", dms);
                    cv.put("duration_seconds", dur);
                    cv.put("completed", comp);
                    long newSid = currentDb.insert("sessions", null, cv);
                    if (newSid >= 0) {
                        existingSessions.add(skey);
                        sessionIdMap.put(oldSid, newSid);
                    }
                }
                bs.close();

                boolean backupSetHasStretch = hasColumn(backupDb, "session_sets", "is_stretch");
                Cursor bss = backupDb.rawQuery(
                        "SELECT session_id, exercise_id, exercise_name, set_number, reps, weight, completed" +
                                (backupSetHasStretch ? ", is_stretch" : "") + " FROM session_sets",
                        null);
                while (bss.moveToNext()) {
                    Long newSid = sessionIdMap.get(bss.getLong(0));
                    if (newSid == null) continue;
                    long oldExId = bss.getLong(1);
                    Long mappedExId = exIdMap.get(oldExId);

                    ContentValues cv = new ContentValues();
                    cv.put("session_id", newSid);
                    cv.put("exercise_id", mappedExId != null ? mappedExId : oldExId);
                    cv.put("exercise_name", bss.getString(2));
                    cv.put("set_number", bss.getInt(3));
                    cv.put("reps", bss.getInt(4));
                    cv.put("weight", bss.getDouble(5));
                    cv.put("completed", bss.getInt(6));
                    cv.put("is_stretch", backupSetHasStretch ? bss.getInt(7) : 0);
                    currentDb.insert("session_sets", null, cv);
                }
                bss.close();

                currentDb.setTransactionSuccessful();
            } finally {
                currentDb.endTransaction();
            }
            return true;
        } catch (Exception e) {
            e.printStackTrace();
            return false;
        } finally {
            if (backupDb != null) try { backupDb.close(); } catch (Exception ignored) {}
            if (currentDb != null) try { currentDb.close(); } catch (Exception ignored) {}
        }
    }

    private static boolean hasColumn(SQLiteDatabase db, String table, String column) {
        Cursor c = null;
        try {
            c = db.rawQuery("PRAGMA table_info(" + table + ")", null);
            while (c.moveToNext()) {
                if (column.equalsIgnoreCase(c.getString(1))) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return false;
    }

    public static String getBackupInfo() {
        try {
            File backupFile = getBackupFile();
            if (!backupFile.exists() || backupFile.length() == 0) {
                return "no backup found";
            }

            SimpleDateFormat sdf = new SimpleDateFormat("dd MMM, HH:mm", Locale.US);
            String dateStr = sdf.format(new Date(backupFile.lastModified()));
            long kb = Math.max(1, backupFile.length() / 1024);
            return dateStr + " (" + kb + " KB)";
        } catch (Exception e) {
            return "unknown";
        }
    }

    private static void copyFile(File src, File dst) throws Exception {
        InputStream in = null;
        OutputStream out = null;
        try {
            in = new FileInputStream(src);
            out = new FileOutputStream(dst);
            byte[] buf = new byte[8192];
            int len;
            while ((len = in.read(buf)) > 0) {
                out.write(buf, 0, len);
            }
            out.flush();
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
            if (out != null) try { out.close(); } catch (Exception ignored) {}
        }
    }
}
