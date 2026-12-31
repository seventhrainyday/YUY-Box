package com.yuybox.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LatencyMigrationTest {
    @Test fun existingReadingsAndFailureBarriersSurviveBothUpgradePaths() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (version in listOf(1, 2)) {
            val name = "latency-${UUID.randomUUID()}.db"
            try {
                createLegacyDatabase(context, name, version)
                val db = Room.databaseBuilder(context, AppDatabase::class.java, name).build()
                try {
                    val rows = db.latencyDao().getAll().associateBy { it.profileId }
                    assertEquals(5, rows.size)
                    assertEquals(LatencyEntity("ok", 21, 43, 50_100, "21,43", 0), rows["ok"])
                    assertEquals(LatencyEntity("tcp", 22, null, 50_200, "22", 0), rows["tcp"])
                    assertEquals(LatencyEntity("failed", null, null, 50_300, "25", 50_300), rows["failed"])
                    assertEquals(LatencyEntity("url", null, 23, 50_400, "23", 0), rows["url"])
                    assertEquals(LatencyEntity("reset", null, null, 50_500, null, 50_500), rows["reset"])
                    db.openHelper.writableDatabase.execSQL(
                        "INSERT INTO latency(profileId, tcpMs, testedAt) VALUES ('new', 17, 51000)",
                    )
                    assertEquals(0L, checkNotNull(db.latencyDao().get("new")).failedAt)
                } finally {
                    db.close()
                }
            } finally {
                context.deleteDatabase(name)
            }
        }
    }

    private fun createLegacyDatabase(context: Context, name: String, version: Int) {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val schema = assets.open("com.yuybox.app.data.AppDatabase/$version.json").bufferedReader().use {
            JSONObject(it.readText()).getJSONObject("database")
        }
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            val entities = schema.getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                fun create(item: JSONObject) {
                    db.execSQL(item.getString("createSql").replace("\${TABLE_NAME}", entity.getString("tableName")))
                }
                create(entity)
                val indices = entity.optJSONArray("indices") ?: continue
                for (j in 0 until indices.length()) create(indices.getJSONObject(j))
            }
            val setup = schema.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
            db.execSQL("INSERT INTO latency VALUES ('ok', 21, 43, 50100, '21,43')")
            db.execSQL("INSERT INTO latency VALUES ('tcp', 22, NULL, 50200, '22')")
            db.execSQL("INSERT INTO latency VALUES ('failed', NULL, NULL, 50300, '25')")
            db.execSQL("INSERT INTO latency VALUES ('url', NULL, 23, 50400, '23')")
            db.execSQL("INSERT INTO latency VALUES ('reset', NULL, NULL, 50500, NULL)")
            db.version = version
        }
    }
}
