package com.lottery.miner

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppDataBackupTest {
    @Test fun allowsOnlyKnownBackupEntryNames() {
        assertTrue(AppDataBackup.isAllowedBackupEntry("header-journal.bin"))
        assertTrue(AppDataBackup.isAllowedBackupEntry("settings.json"))
        assertTrue(AppDataBackup.isAllowedBackupEntry("payout-watch.json"))
        assertFalse(AppDataBackup.isAllowedBackupEntry("manifest.json"))
        assertFalse(AppDataBackup.isAllowedBackupEntry("dp.json"))
    }

    @Test fun rejectsArchivePathTraversalAndUnexpectedEntries() {
        assertFalse(AppDataBackup.isAllowedBackupEntry("../settings.json"))
        assertFalse(AppDataBackup.isAllowedBackupEntry("folder/header-journal.bin"))
        assertFalse(AppDataBackup.isAllowedBackupEntry("..\\settings.json"))
        assertFalse(AppDataBackup.isAllowedBackupEntry("unknown.bin"))
    }

    @Test fun acceptsOnlyACompleteSha256HexHash() {
        assertTrue(AppDataBackup.isValidHash("a".repeat(64)))
        assertTrue(AppDataBackup.isValidHash("0123456789abcdef".repeat(4)))
        assertFalse(AppDataBackup.isValidHash("f".repeat(63)))
        assertFalse(AppDataBackup.isValidHash("g".repeat(64)))
    }
}
