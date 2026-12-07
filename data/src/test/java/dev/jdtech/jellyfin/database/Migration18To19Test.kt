package dev.jdtech.jellyfin.database

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class Migration18To19Test {

    @Test
    fun `MIGRATION_18_19 adds usb_volumes, nullable storageVolumeId columns, and indexes while preserving v18 rows`() {
        val context: Context = RuntimeEnvironment.getApplication()
        val dbName = "migration_18_19_test.db"
        context.deleteDatabase(dbName)

        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(
                    object : SupportSQLiteOpenHelper.Callback(18) {
                        override fun onCreate(db: SupportSQLiteDatabase) {
                            db.execSQL(
                                """
                                CREATE TABLE downloadtasks (
                                    id TEXT NOT NULL PRIMARY KEY,
                                    itemId TEXT NOT NULL,
                                    sourceId TEXT NOT NULL,
                                    kind TEXT NOT NULL DEFAULT 'PRIMARY',
                                    mediaStreamId TEXT,
                                    downloadId INTEGER,
                                    requestUrl TEXT NOT NULL DEFAULT '',
                                    accessToken TEXT,
                                    tempPath TEXT NOT NULL DEFAULT '',
                                    finalPath TEXT NOT NULL DEFAULT '',
                                    bytesDownloaded INTEGER NOT NULL DEFAULT 0,
                                    totalBytes INTEGER,
                                    eTag TEXT,
                                    lastModified TEXT,
                                    status INTEGER NOT NULL,
                                    progress INTEGER NOT NULL,
                                    errorMessage TEXT,
                                    updatedAt INTEGER NOT NULL,
                                    isEncrypted INTEGER NOT NULL DEFAULT 0,
                                    encryptionIv TEXT
                                )
                                """.trimIndent(),
                            )
                            db.execSQL(
                                """
                                CREATE TABLE sources (
                                    id TEXT NOT NULL PRIMARY KEY,
                                    itemId TEXT NOT NULL,
                                    name TEXT NOT NULL,
                                    type TEXT NOT NULL,
                                    path TEXT NOT NULL,
                                    downloadId INTEGER
                                )
                                """.trimIndent(),
                            )
                            db.execSQL(
                                "INSERT INTO downloadtasks (id, itemId, sourceId, status, progress, updatedAt, isEncrypted, encryptionIv, finalPath) " +
                                    "VALUES ('t1', '11111111-1111-1111-1111-111111111111', 's1', 8, 100, 1000, 1, 'iv123', '/storage/emulated/0/Download/SpatialFin/a.mkv')"
                            )
                            db.execSQL(
                                "INSERT INTO sources (id, itemId, name, type, path) " +
                                    "VALUES ('s1', '11111111-1111-1111-1111-111111111111', '1080p', 'LOCAL', '/storage/emulated/0/Download/SpatialFin/a.mkv')"
                            )
                        }

                        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                    },
                )
                .build(),
        )

        val db = helper.writableDatabase
        MIGRATION_18_19.migrate(db)

        // Existing v18 downloadtasks row intact with storageVolumeId = NULL
        db.query("SELECT id, isEncrypted, encryptionIv, storageVolumeId FROM downloadtasks WHERE id = 't1'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("t1", c.getString(0))
            assertEquals(1, c.getInt(1))
            assertEquals("iv123", c.getString(2))
            assertTrue(c.isNull(3))
        }

        // Existing v18 sources row intact with storageVolumeId = NULL
        db.query("SELECT id, type, storageVolumeId FROM sources WHERE id = 's1'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("s1", c.getString(0))
            assertEquals("LOCAL", c.getString(1))
            assertTrue(c.isNull(2))
        }

        // New usb_volumes table accepts and returns rows
        db.execSQL(
            """
            INSERT INTO usb_volumes (
                volumeId, serverId, userId, label, usbVendorId, usbProductId, usbSerialHash,
                capacityBytes, usableCapacityBytes, lastMetadataSeq, lastMountedAt, createdAt, isDefaultTarget
            ) VALUES (
                '22222222-2222-2222-2222-222222222222', 'srv1', 'usr1', 'Travel USB', 1234, 5678, NULL,
                128000000000, 127000000000, 4, 2000, 1000, 1
            )
            """.trimIndent(),
        )
        db.query("SELECT label, usbSerialHash, lastMetadataSeq, isDefaultTarget FROM usb_volumes").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("Travel USB", c.getString(0))
            assertNull(c.getString(1))
            assertEquals(4L, c.getLong(2))
            assertEquals(1, c.getInt(3))
        }

        // Verify both indexes were created
        val indexes = mutableSetOf<String>()
        db.query("SELECT name FROM sqlite_master WHERE type = 'index'").use { c ->
            while (c.moveToNext()) indexes.add(c.getString(0))
        }
        assertTrue("index_downloadtasks_storageVolumeId" in indexes)
        assertTrue("index_sources_storageVolumeId" in indexes)

        helper.close()
        context.deleteDatabase(dbName)
    }
}
