package com.yuybox.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject

/** Build exactly the historical schema. Changing only user_version leaves newer columns in place. */
internal fun createLegacyDatabase(
    context: Context,
    name: String,
    version: Int,
    seed: (SQLiteDatabase) -> Unit,
) {
    check(!context.getDatabasePath(name).exists())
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
        seed(db)
        db.version = version
    }
}
