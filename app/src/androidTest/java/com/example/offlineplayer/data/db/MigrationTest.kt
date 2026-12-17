package com.example.offlineplayer.data.db

import androidx.room.testing.MigrationTestHelper
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class MigrationTest {
    @get:Rule val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(), MediaDatabase::class.java
    )

    @Test fun populatedV1KeepsVideoAndAudio() {
        val name = "migration-test"
        helper.createDatabase(name, 1).apply {
            for (i in 0..1) {
                execSQL("""INSERT INTO media VALUES (
                    '00000000-0000-0000-0000-00000000000$i','https://example.org/$i',
                    'Video','Record',$i,13,45,1001,2002,'Completed','$i.mp4',NULL,0,1,-1,NULL)""")
            }
            close()
        }
        helper.runMigrationsAndValidate(name, 2, true, MediaDatabase.MIGRATION_1_2).apply {
            query("SELECT uid,isOnlyAudio,progressSeconds,localFileName,localVersion,generation,changedAtMillis FROM media ORDER BY uid").use {
                assertEquals(2, it.count)
                for (i in 0..1) {
                    assertTrue(it.moveToNext())
                    assertEquals("00000000-0000-0000-0000-00000000000$i", it.getString(0))
                    assertEquals(i, it.getInt(1))
                    assertEquals(13, it.getInt(2))
                    assertEquals("$i.mp4", it.getString(3))
                    assertEquals(i + 1, it.getInt(4))
                    assertEquals(1, it.getInt(5))
                    assertEquals(2002, it.getInt(6))
                }
            }
            close()
        }
    }
}
