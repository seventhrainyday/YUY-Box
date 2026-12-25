package com.yuybox.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        ProfileEntity::class,
        GroupEntity::class,
        RuleEntity::class,
        SubscriptionEntity::class,
        LatencyEntity::class,
    ],
    version = 1,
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
                .fallbackToDestructiveMigration(dropAllTables = false)
                .build()
    }
}
