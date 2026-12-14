package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        ConnectionProfile::class,
        AgentMessageEntity::class,
        TerminalLogEntity::class,
        CommandSnippetEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class GravityDatabase : RoomDatabase() {
    abstract fun profileDao(): ConnectionProfileDao
    abstract fun agentMessageDao(): AgentMessageDao
    abstract fun terminalLogDao(): TerminalLogDao
    abstract fun snippetDao(): CommandSnippetDao

    companion object {
        @Volatile
        private var INSTANCE: GravityDatabase? = null

        fun getInstance(context: Context): GravityDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    GravityDatabase::class.java,
                    "gravitylink.db"
                ).build().also { INSTANCE = it }
            }
        }
    }
}
