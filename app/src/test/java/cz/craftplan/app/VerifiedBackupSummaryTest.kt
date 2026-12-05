package cz.craftplan.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VerifiedBackupSummaryTest {
    @Test
    fun largeAndEmptyArchivesRoundTripWithoutTruncation() {
        for (summary in listOf(
            VerifiedBackupSummary(1796500000000L, 90_010_946_881, 7849, true),
            VerifiedBackupSummary(1796500000001L, 123, 0, false),
        )) {
            assertEquals(summary, VerifiedBackupSummary.decode(summary.encode()))
        }
    }

    @Test
    fun invalidUnknownAndIncompleteRecordsAreNotShownAsVerified() {
        for (record in listOf(null, "2:4:22:0:1", "1:4:21:0:1", "1:0:22:0:1", "1:4:22:-1:1",
            "1:4:22:0:2", "1:4:22:0", "1:4:22:0:1:0", "1:4:9223372036854775808:0:1", "1".repeat(65))) {
            assertNull(record, VerifiedBackupSummary.decode(record))
        }
    }
}
