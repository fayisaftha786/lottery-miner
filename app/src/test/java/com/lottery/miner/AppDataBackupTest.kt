package com.lottery.miner

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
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

    @Test fun allowsV315QaBackupToBeImportedIntoV316QaPackage() {
        assertTrue(AppDataBackup.isCompatiblePackage(
            sourcePackage = "com.lottery.miner.v315test",
            targetPackage = "com.lottery.miner.v316test"
        ))
    }

    @Test fun activeCoolingPreferenceIsIncludedInPortableBackupSettings() {
        assertTrue(AppDataBackup.isSupportedConfigPreference("activeCoolingModeEnabled"))
        assertFalse(AppDataBackup.isSupportedConfigPreference("unexpectedPrivatePreference"))
    }

    @Test fun allowsProductionBackupToBeImportedIntoTheDedicatedQaPackage() {
        assertTrue(AppDataBackup.isCompatiblePackage(
            sourcePackage = "com.lottery.miner",
            targetPackage = "com.lottery.miner.v316test"
        ))
    }

    @Test fun allowsPreviousQaBackupToBeImportedIntoTheNewQaPackage() {
        assertTrue(AppDataBackup.isCompatiblePackage(
            sourcePackage = "com.lottery.miner.v306test",
            targetPackage = "com.lottery.miner.v316test"
        ))
    }

    @Test fun allowsV308QaBackupToBeImportedIntoV316QaPackage() {
        assertTrue(AppDataBackup.isCompatiblePackage(
            sourcePackage = "com.lottery.miner.v308test",
            targetPackage = "com.lottery.miner.v316test"
        ))
    }

    @Test fun allowsV310QaBackupToBeImportedIntoV316QaPackage() {
        assertTrue(AppDataBackup.isCompatiblePackage(
            sourcePackage = "com.lottery.miner.v310test",
            targetPackage = "com.lottery.miner.v316test"
        ))
    }

    @Test fun rejectsV310QaBackupImportIntoOlderQaOrProductionPackages() {
        assertFalse(AppDataBackup.isCompatiblePackage(
            sourcePackage = "com.lottery.miner.v310test",
            targetPackage = "com.lottery.miner.v308test"
        ))
        assertFalse(AppDataBackup.isCompatiblePackage(
            sourcePackage = "com.lottery.miner.v310test",
            targetPackage = "com.lottery.miner"
        ))
    }

    @Test fun allowsV311QaBackupToBeImportedIntoV316QaPackage() {
        assertTrue(AppDataBackup.isCompatiblePackage(
            sourcePackage = "com.lottery.miner.v311test",
            targetPackage = "com.lottery.miner.v316test"
        ))
    }

    @Test fun allowsV312QaBackupToBeImportedIntoV316QaPackage() {
        assertTrue(AppDataBackup.isCompatiblePackage(
            sourcePackage = "com.lottery.miner.v312test",
            targetPackage = "com.lottery.miner.v316test"
        ))
    }

    @Test fun allowsV313QaBackupToBeImportedIntoV316QaPackage() {
        assertTrue(AppDataBackup.isCompatiblePackage(
            sourcePackage = "com.lottery.miner.v313test",
            targetPackage = "com.lottery.miner.v316test"
        ))
    }

    @Test fun allowsV314QaBackupToBeImportedIntoV316QaPackage() {
        assertTrue(AppDataBackup.isCompatiblePackage(
            sourcePackage = "com.lottery.miner.v314test",
            targetPackage = "com.lottery.miner.v316test"
        ))
    }

    @Test fun rejectsV315QaBackupImportIntoPreviousQaOrProductionPackages() {
        assertFalse(AppDataBackup.isCompatiblePackage(
            sourcePackage = "com.lottery.miner.v316test",
            targetPackage = "com.lottery.miner.v314test"
        ))
        assertFalse(AppDataBackup.isCompatiblePackage(
            sourcePackage = "com.lottery.miner.v316test",
            targetPackage = "com.lottery.miner"
        ))
    }

    @Test fun rejectsV313QaBackupImportIntoPreviousQaOrProductionPackages() {
        assertFalse(AppDataBackup.isCompatiblePackage(
            sourcePackage = "com.lottery.miner.v313test",
            targetPackage = "com.lottery.miner.v312test"
        ))
        assertFalse(AppDataBackup.isCompatiblePackage(
            sourcePackage = "com.lottery.miner.v313test",
            targetPackage = "com.lottery.miner"
        ))
    }

    @Test fun rejectsV312QaBackupImportIntoPreviousQaOrProductionPackages() {
        assertFalse(AppDataBackup.isCompatiblePackage(
            sourcePackage = "com.lottery.miner.v312test",
            targetPackage = "com.lottery.miner.v311test"
        ))
        assertFalse(AppDataBackup.isCompatiblePackage(
            sourcePackage = "com.lottery.miner.v312test",
            targetPackage = "com.lottery.miner"
        ))
    }

    @Test fun allowsV307QaBackupToBeImportedIntoV316QaPackage() {
        assertTrue(AppDataBackup.isCompatiblePackage(
            sourcePackage = "com.lottery.miner.v307test",
            targetPackage = "com.lottery.miner.v316test"
        ))
    }

    @Test fun rejectsV308QaBackupFromBeingRestoredIntoOlderPackages() {
        assertFalse(AppDataBackup.isCompatiblePackage(
            sourcePackage = "com.lottery.miner.v308test",
            targetPackage = "com.lottery.miner.v307test"
        ))
        assertFalse(AppDataBackup.isCompatiblePackage(
            sourcePackage = "com.lottery.miner.v308test",
            targetPackage = "com.lottery.miner.v306test"
        ))
    }

    @Test fun permitsSamePackageBackupRestore() {
        assertTrue(AppDataBackup.isCompatiblePackage(
            sourcePackage = "com.lottery.miner",
            targetPackage = "com.lottery.miner"
        ))
        assertTrue(AppDataBackup.isCompatiblePackage(
            sourcePackage = "com.lottery.miner.v316test",
            targetPackage = "com.lottery.miner.v316test"
        ))
    }

    @Test fun rejectsUnrelatedAndEmptyPackageNames() {
        assertFalse(AppDataBackup.isCompatiblePackage("com.other.app", "com.lottery.miner.v311test"))
        assertFalse(AppDataBackup.isCompatiblePackage("", "com.lottery.miner.v311test"))
        assertFalse(AppDataBackup.isCompatiblePackage("com.lottery.miner", ""))
    }

    @Test fun rejectsArchivePathTraversalAndUnexpectedEntries() {
        assertFalse(AppDataBackup.isAllowedBackupEntry("../settings.json"))
        assertFalse(AppDataBackup.isAllowedBackupEntry("folder/header-journal.bin"))
        assertFalse(AppDataBackup.isAllowedBackupEntry("..\\settings.json"))
        assertFalse(AppDataBackup.isAllowedBackupEntry("unknown.bin"))
    }

    @Test fun importedConfirmationClaimsAlwaysRequireFreshLiveVerification() {
        val candidateHash = "a".repeat(64)
        val imported = JSONArray()
            .put(JSONObject()
                .put("blockHash", candidateHash)
                .put("status", MinedPayoutRecord.STATUS_MATURE)
                .put("confirmations", 101)
                .put("verifiedBlockHash", candidateHash)
                .put("verifiedBlockHeight", 900_001L)
                .put("lastCheckedAtMillis", 1234L))
            .put(JSONObject()
                .put("blockHash", "b".repeat(64))
                .put("status", MinedPayoutRecord.STATUS_IMMATURE)
                .put("confirmations", 40)
                .put("verifiedBlockHash", "b".repeat(64))
                .put("verifiedBlockHeight", 900_002L)
                .put("lastCheckedAtMillis", 2345L))
            .put(JSONObject()
                .put("blockHash", "c".repeat(64))
                .put("status", MinedPayoutRecord.STATUS_LOCAL_CANDIDATE))

        val restored = AppDataBackup.requireFreshVerificationForImportedPayouts(imported)

        assertEquals(MinedPayoutRecord.STATUS_RECHECK_REQUIRED,
            restored.getJSONObject(0).getString("status"))
        assertEquals(0, restored.getJSONObject(0).getInt("confirmations"))
        assertEquals("", restored.getJSONObject(0).getString("verifiedBlockHash"))
        assertEquals(0L, restored.getJSONObject(0).getLong("lastCheckedAtMillis"))
        assertEquals(MinedPayoutRecord.STATUS_RECHECK_REQUIRED,
            restored.getJSONObject(1).getString("status"))
        assertEquals(MinedPayoutRecord.STATUS_LOCAL_CANDIDATE,
            restored.getJSONObject(2).getString("status"))
    }

    @Test fun acceptsOnlyACompleteSha256HexHash() {
        assertTrue(AppDataBackup.isValidHash("a".repeat(64)))
        assertTrue(AppDataBackup.isValidHash("0123456789abcdef".repeat(4)))
        assertFalse(AppDataBackup.isValidHash("f".repeat(63)))
        assertFalse(AppDataBackup.isValidHash("g".repeat(64)))
    }
}
