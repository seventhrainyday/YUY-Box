package com.yuybox.app.data

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

// Connection snapshots and the diagnostics UI must feed the generators in identical order.
private const val PROFILE_LIST_QUERY = "SELECT * FROM profiles ORDER BY sortOrder ASC, name COLLATE NOCASE ASC, id ASC"
private const val GROUP_LIST_QUERY = "SELECT * FROM groups ORDER BY sortOrder ASC, name COLLATE NOCASE ASC, id ASC"
private const val RULE_LIST_QUERY = "SELECT * FROM rules ORDER BY sortOrder ASC, id ASC"

@Dao
interface ProfileDao {
    @Query(PROFILE_LIST_QUERY)
    fun observeAll(): Flow<List<ProfileEntity>>

    @Query(PROFILE_LIST_QUERY)
    suspend fun getAll(): List<ProfileEntity>

    @Query("SELECT * FROM profiles WHERE id = :id")
    suspend fun get(id: String): ProfileEntity?

    @Upsert
    suspend fun upsert(entity: ProfileEntity)

    @Upsert
    suspend fun upsertAll(entities: List<ProfileEntity>)

    @Query("DELETE FROM profiles WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    @Query("DELETE FROM profiles WHERE subscriptionId = :subscriptionId")
    suspend fun deleteBySubscription(subscriptionId: String)

    @Query("SELECT MIN(sortOrder) FROM profiles")
    suspend fun minSortOrder(): Int?

    @Query("SELECT MAX(updatedAt) FROM profiles")
    suspend fun latestTargetStamp(): Long?

    @Query("UPDATE profiles SET updatedAt = :stamp WHERE id IN (:ids)")
    suspend fun updateTargetStamp(ids: List<String>, stamp: Long)

    @Query("SELECT MAX(sortOrder) FROM profiles")
    suspend fun maxSortOrder(): Int?

    @Query("UPDATE profiles SET sortOrder = :sortOrder WHERE id = :id")
    suspend fun updateSortOrder(id: String, sortOrder: Int)

    @Query("DELETE FROM profiles")
    suspend fun clearAll()
}

@Dao
interface GroupDao {
    @Query(GROUP_LIST_QUERY)
    fun observeAll(): Flow<List<GroupEntity>>

    @Query(GROUP_LIST_QUERY)
    suspend fun getAll(): List<GroupEntity>

    @Upsert
    suspend fun upsert(entity: GroupEntity)

    @Upsert
    suspend fun upsertAll(entities: List<GroupEntity>)

    @Query("DELETE FROM groups WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    @Query("SELECT MAX(sortOrder) FROM groups")
    suspend fun maxSortOrder(): Int?

    @Query("DELETE FROM groups")
    suspend fun clearAll()
}

@Dao
interface RuleDao {
    @Query("SELECT EXISTS(SELECT 1 FROM rule_undo)")
    fun observeUndoAvailable(): Flow<Boolean>

    @Query("SELECT * FROM rule_undo ORDER BY position")
    suspend fun undoChunks(): List<RuleUndoChunk>

    @Upsert
    suspend fun saveUndo(chunks: List<RuleUndoChunk>)

    @Query("DELETE FROM rule_undo")
    suspend fun clearUndo()

    @Query(RULE_LIST_QUERY)
    fun observeAll(): Flow<List<RuleEntity>>

    @Query(RULE_LIST_QUERY)
    suspend fun getAll(): List<RuleEntity>

    @Upsert
    suspend fun upsert(entity: RuleEntity)

    @Upsert
    suspend fun upsertAll(entities: List<RuleEntity>)

    @Query("DELETE FROM rules WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    @Query("UPDATE rules SET sortOrder = :sortOrder WHERE id = :id")
    suspend fun updateSortOrder(id: String, sortOrder: Int)

    @Query("DELETE FROM rules")
    suspend fun clearAll()
}

@Dao
interface SubscriptionDao {
    @Query("SELECT * FROM subscriptions ORDER BY lastUpdatedAt DESC, name COLLATE NOCASE ASC")
    fun observeAll(): Flow<List<SubscriptionEntity>>

    @Query("SELECT * FROM subscriptions")
    suspend fun getAll(): List<SubscriptionEntity>

    @Query("SELECT * FROM subscriptions WHERE id = :id")
    suspend fun get(id: String): SubscriptionEntity?

    @Upsert
    suspend fun upsert(entity: SubscriptionEntity)

    @Upsert
    suspend fun upsertAll(entities: List<SubscriptionEntity>)

    @Query("DELETE FROM subscriptions WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM subscriptions")
    suspend fun clearAll()
}

@Dao
interface LatencyDao {
    @Query("SELECT * FROM latency")
    fun observeAll(): Flow<List<LatencyEntity>>

    @Query("SELECT * FROM latency WHERE profileId = :profileId")
    suspend fun get(profileId: String): LatencyEntity?

    /** 一次性读取全部延迟记录（健康检查故障转移候选排序用，避免调用方为每个节点单独查询）。 */
    @Query("SELECT * FROM latency")
    suspend fun getAll(): List<LatencyEntity>

    @Upsert
    suspend fun upsert(entity: LatencyEntity)

    @Upsert
    suspend fun upsertAll(entities: List<LatencyEntity>)

    @Query("DELETE FROM latency WHERE profileId IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    @Query("DELETE FROM latency WHERE profileId NOT IN (SELECT id FROM profiles)")
    suspend fun deleteOrphans()

    @Query("DELETE FROM latency")
    suspend fun clearAll()
}
