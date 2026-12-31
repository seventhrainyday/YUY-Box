package com.yuybox.app.data

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.AutoMigrationSpec
import androidx.sqlite.db.SupportSQLiteDatabase

/** Existing empty rows include failed probes and target resets. Keep their replay protection. */
class BackfillLatencyFailures : AutoMigrationSpec {
    override fun onPostMigrate(db: SupportSQLiteDatabase) {
        db.execSQL("UPDATE latency SET failedAt = testedAt WHERE tcpMs IS NULL AND urlMs IS NULL")
    }
}

@Database(
    entities = [
        ProfileEntity::class,
        GroupEntity::class,
        RuleEntity::class,
        RuleUndoChunk::class,
        SubscriptionEntity::class,
        LatencyEntity::class,
    ],
    version = 3,
    autoMigrations = [
        AutoMigration(from = 1, to = 2),
        AutoMigration(from = 2, to = 3, spec = BackfillLatencyFailures::class),
    ],
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun profileDao(): ProfileDao
    abstract fun groupDao(): GroupDao
    abstract fun ruleDao(): RuleDao
    abstract fun subscriptionDao(): SubscriptionDao
    abstract fun latencyDao(): LatencyDao

    companion object {
        fun build(context: Context): AppDatabase =
            Room.databaseBuilder(context.applicationContext, AppDatabase::class.java, "yuybox.db")
                .build()
    }
}
