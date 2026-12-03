package com.example.planner.core.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Schema history (each step is a real migration, so old installs upgrade in place):
 *  v1 — tasks(id, title, notes, priority, due_day, done, completed_day, created_at)
 *  v2 — projects table, tasks.project_id
 *  v3 — tasks.recurrence, tasks.tags (stored as ",a,b," so a tag matches with LIKE '%,a,%')
 */
class PlannerDatabase(context: Context, name: String? = DEFAULT_NAME) :
    SQLiteOpenHelper(context, name, null, VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        createV1(db)
        migrateTo2(db)
        migrateTo3(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) migrateTo2(db)
        if (oldVersion < 3) migrateTo3(db)
    }

    private fun createV1(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE tasks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                notes TEXT NOT NULL DEFAULT '',
                priority INTEGER NOT NULL DEFAULT 1,
                due_day INTEGER,
                done INTEGER NOT NULL DEFAULT 0,
                completed_day INTEGER,
                created_at INTEGER NOT NULL)"""
        )
        db.execSQL("CREATE INDEX tasks_open_due ON tasks(done, due_day)")
    }

    private fun migrateTo2(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE projects (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL UNIQUE COLLATE NOCASE,
                color INTEGER NOT NULL,
                archived INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL)"""
        )
        db.execSQL("ALTER TABLE tasks ADD COLUMN project_id INTEGER REFERENCES projects(id) ON DELETE SET NULL")
        db.execSQL("CREATE INDEX tasks_project ON tasks(project_id)")
    }

    private fun migrateTo3(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE tasks ADD COLUMN recurrence INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE tasks ADD COLUMN tags TEXT NOT NULL DEFAULT ''")
    }

    companion object {
        const val VERSION = 3
        const val DEFAULT_NAME = "planner.db"
    }
}
