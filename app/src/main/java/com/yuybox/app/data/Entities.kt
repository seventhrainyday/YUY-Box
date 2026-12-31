package com.yuybox.app.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "profiles",
    indices = [Index("groupId"), Index("subscriptionId"), Index("sortOrder")],
)
data class ProfileEntity(
    @PrimaryKey val id: String,
    val payload: String,
    val name: String,
    val type: String,
    val sortOrder: Int,
    val groupId: String?,
    val subscriptionId: String?,
    /** Local target change stamp. The encrypted payload carries the user-visible edit time. */
    val updatedAt: Long,
)

@Entity(tableName = "groups")
data class GroupEntity(
    @PrimaryKey val id: String,
    val payload: String,
    val name: String,
    val sortOrder: Int,
)

@Entity(tableName = "rules")
data class RuleEntity(
    @PrimaryKey val id: String,
    val payload: String,
    val sortOrder: Int,
)

/** One authenticated, encrypted snapshot split to keep each SQLite row below CursorWindow limits. */
@Entity(tableName = "rule_undo")
data class RuleUndoChunk(
    @PrimaryKey val position: Int,
    val ciphertext: String,
)

@Entity(tableName = "subscriptions")
data class SubscriptionEntity(
    @PrimaryKey val id: String,
    val payload: String,
    val name: String,
    val lastUpdatedAt: Long,
)

@Entity(tableName = "latency")
data class LatencyEntity(
    @PrimaryKey val profileId: String,
    val tcpMs: Int?,
    val urlMs: Int?,
    val testedAt: Long,
    val historyCsv: String?,
    @ColumnInfo(defaultValue = "0") val failedAt: Long,
)
