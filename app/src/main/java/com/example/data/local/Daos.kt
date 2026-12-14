package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface ConnectionProfileDao {
    @Query("SELECT * FROM connection_profiles ORDER BY isActive DESC, id ASC")
    fun observeAll(): Flow<List<ConnectionProfile>>

    @Query("SELECT * FROM connection_profiles WHERE isActive = 1 LIMIT 1")
    fun observeActive(): Flow<ConnectionProfile?>

    @Query("SELECT COUNT(*) FROM connection_profiles")
    suspend fun count(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(profile: ConnectionProfile): Long

    @Update
    suspend fun update(profile: ConnectionProfile)

    @Query("UPDATE connection_profiles SET isActive = 0")
    suspend fun clearActive()

    @Query("UPDATE connection_profiles SET isActive = 1 WHERE id = :id")
    suspend fun markActive(id: Long)

    @Query("UPDATE connection_profiles SET lastConnectedAt = :timestamp WHERE id = :id")
    suspend fun updateLastConnected(id: Long, timestamp: Long)

    @Query("DELETE FROM connection_profiles WHERE id = :id")
    suspend fun deleteById(id: Long)
}

@Dao
interface AgentMessageDao {
    @Query("SELECT * FROM agent_messages WHERE profileId = :profileId ORDER BY timestamp ASC, id ASC")
    fun observeForProfile(profileId: Long): Flow<List<AgentMessageEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(message: AgentMessageEntity): Long

    @Query("UPDATE agent_messages SET content = :content, stderr = :stderr, exitCode = :exitCode, durationMs = :durationMs, commandExecuted = :commandExecuted WHERE id = :id")
    suspend fun updateOutput(
        id: Long,
        content: String,
        stderr: String,
        exitCode: Int?,
        durationMs: Long,
        commandExecuted: String
    )

    @Query("DELETE FROM agent_messages WHERE profileId = :profileId")
    suspend fun clearForProfile(profileId: Long)
}

@Dao
interface TerminalLogDao {
    @Query("SELECT * FROM terminal_logs WHERE profileId = :profileId ORDER BY timestamp ASC, id ASC")
    fun observeForProfile(profileId: Long): Flow<List<TerminalLogEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(log: TerminalLogEntity): Long

    @Query("UPDATE terminal_logs SET stdout = :stdout, stderr = :stderr, exitCode = :exitCode, workingDir = :workingDir, durationMs = :durationMs WHERE id = :id")
    suspend fun updateOutput(
        id: Long,
        stdout: String,
        stderr: String,
        exitCode: Int,
        workingDir: String,
        durationMs: Long
    )

    @Query("DELETE FROM terminal_logs WHERE profileId = :profileId")
    suspend fun clearForProfile(profileId: Long)
}

@Dao
interface CommandSnippetDao {
    @Query("SELECT * FROM command_snippets ORDER BY category ASC, id ASC")
    fun observeAll(): Flow<List<CommandSnippetEntity>>

    @Query("SELECT COUNT(*) FROM command_snippets")
    suspend fun count(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(snippet: CommandSnippetEntity): Long

    @Query("DELETE FROM command_snippets WHERE id = :id")
    suspend fun deleteById(id: Long)
}
