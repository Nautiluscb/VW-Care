package pt.sharancare.clean

import org.junit.Assert.*
import org.junit.Test
import pt.sharancare.clean.data.DataHealth

class DataHealthTest {

    @Test fun checkRunsOnUpdateOrOldSchemaOnly() {
        assertTrue(DataHealth.needsCheck(7, 8, 1))   // atualização da app
        assertTrue(DataHealth.needsCheck(8, 8, 0))   // esquema antigo
        assertFalse(DataHealth.needsCheck(8, 8, 1))  // já verificado
    }

    @Test fun backupReminderWhenNeverExportedOrStale() {
        assertTrue(DataHealth.Status(latestRecordMs = 100, lastBackupExportMs = 0).backupReminder)
        assertTrue(DataHealth.Status(latestRecordMs = 200, lastBackupExportMs = 100).backupReminder)
        assertFalse(DataHealth.Status(latestRecordMs = 100, lastBackupExportMs = 100).backupReminder)
        assertFalse(DataHealth.Status(latestRecordMs = 0, lastBackupExportMs = 0).backupReminder)
    }

    @Test fun backupVersionValidation() {
        DataHealth.validateBackup(1, 0) // cópia antiga sem schemaVersion
        DataHealth.validateBackup(1, 1)
        assertThrows(IllegalArgumentException::class.java) { DataHealth.validateBackup(2, 1) }
        assertThrows(IllegalArgumentException::class.java) { DataHealth.validateBackup(1, 99) }
    }

    @Test fun startupChoosesNewestSource() {
        assertEquals(DataHealth.StartupSource.NUVEM, DataHealth.chooseStartupSource(100, 200))
        assertEquals(DataHealth.StartupSource.LOCAL, DataHealth.chooseStartupSource(200, 100))
        assertEquals(DataHealth.StartupSource.LOCAL, DataHealth.chooseStartupSource(100, 100))
        assertEquals(DataHealth.StartupSource.LOCAL, DataHealth.chooseStartupSource(100, 0))
    }

    @Test fun freshInstallMergesCloudLastSession() {
        // Instalação nova: local vazio (0), cópia antiga mas válida funde.
        assertTrue(DataHealth.shouldMergeCloud(true, 1_700_000_000_000))
        assertEquals(DataHealth.StartupSource.NUVEM,
            DataHealth.chooseStartupSource(0, 1_700_000_000_000))
    }

    @Test fun oldCopyStillMergesPerRecord() {
        // Cópia velha funde na mesma; proteção é por registo/timestamp.
        assertTrue(DataHealth.shouldMergeCloud(true, 100))
        assertFalse(DataHealth.incomingIsNewer(200, 100))
        assertFalse(DataHealth.shouldMergeCloud(false, 100))
        assertFalse(DataHealth.shouldMergeCloud(true, 0))
        assertTrue(DataHealth.NO_CLOUD_FILE_NOTE.contains("uma vez"))
    }

    @Test fun mergeChoosesNewestRecord() {
        assertTrue(DataHealth.incomingIsNewer(100, 200))
        assertFalse(DataHealth.incomingIsNewer(200, 100))
        assertFalse(DataHealth.incomingIsNewer(100, 100))
    }
}
