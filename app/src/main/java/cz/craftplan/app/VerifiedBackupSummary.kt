package cz.craftplan.app

import java.io.File

internal data class PreparedSettingsBackup(val file: File, val photos: Int, val includesTrash: Boolean)

internal data class VerifiedBackupSummary(
    val verifiedAtMillis: Long,
    val bytes: Long,
    val photos: Int,
    val includesTrash: Boolean,
) {
    fun encode(): String = "1:$verifiedAtMillis:$bytes:$photos:${if (includesTrash) 1 else 0}"

    companion object {
        fun decode(encoded: String?): VerifiedBackupSummary? {
            if (encoded == null || encoded.length > 64) return null
            val parts = encoded.split(':')
            if (parts.size != 5 || parts[0] != "1") return null
            val at = parts[1].toLongOrNull()?.takeIf { it > 0 } ?: return null
            val bytes = parts[2].toLongOrNull()?.takeIf { it >= 22 } ?: return null
            val photos = parts[3].toIntOrNull()?.takeIf { it >= 0 } ?: return null
            val trash = when (parts[4]) {
                "0" -> false
                "1" -> true
                else -> return null
            }
            return VerifiedBackupSummary(at, bytes, photos, trash)
        }
    }
}
