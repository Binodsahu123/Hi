package com.swift.browser.vpnengine.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface VpnDao {

    @Query("SELECT * FROM vpn_gate_servers")
    fun observeCachedServers(): Flow<List<CachedVpnServerEntity>>

    @Query("SELECT * FROM vpn_gate_servers")
    suspend fun getCachedServers(): List<CachedVpnServerEntity>

    @Query("DELETE FROM vpn_gate_servers")
    suspend fun clearCachedServers()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertServers(servers: List<CachedVpnServerEntity>)

    @Transaction
    suspend fun replaceCachedServers(servers: List<CachedVpnServerEntity>) {
        clearCachedServers()
        insertServers(servers)
    }

    @Query("SELECT * FROM vpn_server_health")
    fun observeAllHealth(): Flow<List<ServerHealthEntity>>

    @Query("SELECT * FROM vpn_server_health")
    suspend fun getAllHealth(): List<ServerHealthEntity>

    @Query("SELECT * FROM vpn_server_health WHERE serverId = :serverId")
    suspend fun getHealth(serverId: String): ServerHealthEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertHealth(health: ServerHealthEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertHealthBatch(items: List<ServerHealthEntity>)

    @Query("DELETE FROM vpn_server_health WHERE lastAttemptAtMs < :olderThanMs AND consecutiveFailures = 0")
    suspend fun pruneStaleHealth(olderThanMs: Long)

    @Query("SELECT * FROM vpn_profiles ORDER BY createdAtMs DESC")
    fun observeProfiles(): Flow<List<VpnProfileEntity>>

    @Query("SELECT * FROM vpn_profiles ORDER BY createdAtMs DESC")
    suspend fun getProfiles(): List<VpnProfileEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertProfile(profile: VpnProfileEntity)

    @Query("DELETE FROM vpn_profiles WHERE id = :profileId")
    suspend fun deleteProfile(profileId: String)
}
