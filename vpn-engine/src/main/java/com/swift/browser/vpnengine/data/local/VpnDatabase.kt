package com.swift.browser.vpnengine.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        CachedVpnServerEntity::class,
        ServerHealthEntity::class,
        VpnProfileEntity::class
    ],
    version = 3,
    exportSchema = false
)
abstract class VpnDatabase : RoomDatabase() {
    abstract fun vpnDao(): VpnDao

    companion object {
        @Volatile
        private var instance: VpnDatabase? = null

        /**
         * Non-destructive migration from schema v1 to v2 ensuring all tables and columns exist.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `vpn_profiles` (
                        `id` TEXT NOT NULL,
                        `name` TEXT NOT NULL,
                        `providerId` TEXT NOT NULL,
                        `serverId` TEXT NOT NULL,
                        `country` TEXT NOT NULL,
                        `city` TEXT NOT NULL,
                        `protocolName` TEXT NOT NULL,
                        `configData` TEXT NOT NULL,
                        `configPath` TEXT,
                        `isFavorite` INTEGER NOT NULL,
                        `createdAtMs` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * Non-destructive migration from schema v2 to v3 adding layered health state,
         * error category, probe timestamp, and tunnel verification timestamp to vpn_server_health.
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `vpn_server_health` ADD COLUMN `lastHealthState` TEXT NOT NULL DEFAULT 'NOT_CHECKED'"
                )
                db.execSQL(
                    "ALTER TABLE `vpn_server_health` ADD COLUMN `lastErrorCategory` TEXT NOT NULL DEFAULT 'NONE'"
                )
                db.execSQL(
                    "ALTER TABLE `vpn_server_health` ADD COLUMN `lastProbeAtMs` INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE `vpn_server_health` ADD COLUMN `lastTunnelVerifiedAtMs` INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        fun getInstance(context: Context): VpnDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    VpnDatabase::class.java,
                    "swift_vpn_engine.db"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
