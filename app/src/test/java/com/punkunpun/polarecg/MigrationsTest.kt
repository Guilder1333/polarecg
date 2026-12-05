package com.punkunpun.polarecg

import com.punkunpun.polarecg.storage.MIGRATION_1_2_SQL
import com.punkunpun.polarecg.storage.MIGRATION_2_3_SQL
import com.punkunpun.polarecg.storage.MIGRATION_3_4_SQL
import com.punkunpun.polarecg.storage.MIGRATION_4_5_SQL
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class MigrationsTest {
    /** The `CREATE TABLE` Room itself wrote for [table] in the exported schema of [version]. */
    private fun roomSql(version: Int, table: String): String {
        val file = File("schemas/com.punkunpun.polarecg.storage.PolarDatabase/$version.json")
        val entities = JSONObject(file.readText()).getJSONObject("database").getJSONArray("entities")
        for (i in 0 until entities.length()) {
            val e = entities.getJSONObject(i)
            if (e.getString("tableName") == table) return e.getString("createSql").replace("\${TABLE_NAME}", table)
        }
        error("no table $table in $file")
    }

    /** The `CREATE INDEX` statements Room wrote for [table] in the exported schema of [version]. */
    private fun roomIndexSql(version: Int, table: String): List<String> {
        val file = File("schemas/com.punkunpun.polarecg.storage.PolarDatabase/$version.json")
        val entities = JSONObject(file.readText()).getJSONObject("database").getJSONArray("entities")
        for (i in 0 until entities.length()) {
            val e = entities.getJSONObject(i)
            if (e.getString("tableName") != table) continue
            val indices = e.optJSONArray("indices") ?: return emptyList()
            return List(indices.length()) { indices.getJSONObject(it).getString("createSql").replace("\${TABLE_NAME}", table) }
        }
        error("no table $table in $file")
    }

    @Test
    fun theVersion5ColumnsAreTheOnesRoomExpects() {
        val create = roomSql(5, "label")
        for (statement in MIGRATION_4_5_SQL) {
            val column = statement.substringAfter("ADD COLUMN ")
            assert(column in create) { "$column not in $create" }
        }
    }

    @Test
    fun theVersion4MigrationCreatesExactlyWhatRoomExpects() {
        // 4.json is written by Room when the app is built (exportSchema); commit it with the change.
        assertEquals(listOf(roomSql(4, "label")) + roomIndexSql(4, "label"), MIGRATION_3_4_SQL)
    }

    @Test
    fun theVersion3MigrationCreatesExactlyWhatRoomExpects() {
        // 3.json is written by Room when the app is built (exportSchema); commit it with the change.
        assertEquals(listOf(roomSql(3, "event")) + roomIndexSql(3, "event"), MIGRATION_2_3_SQL)
    }

    @Test
    fun theVersion2MigrationCreatesExactlyWhatRoomExpects() {
        assertEquals(listOf(roomSql(2, "minute_summary"), roomSql(2, "hrv_window")), MIGRATION_1_2_SQL)
    }
}
