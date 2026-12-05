package cz.craftplan.app

import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OrganizationDisplayMediaTest {
    @get:Rule val folder = TemporaryFolder()

    private val source = byteArrayOf(11, 22, 33)
    private val photo = StoredPhoto.synthetic.copy(size = source.size, sha256 = sha256(source))

    @Test
    fun readsOnlyMatchingBytesAndDoesNotMutateWorkspace() {
        val directory = folder.newFolder()
        val media = File(directory, photo.mediaFileName()).apply { writeBytes(source) }
        val untouched = File(directory, "unrelated").apply { writeText("keep") }
        val modified = media.lastModified()
        assertArrayEquals(source, readOrganizationDisplayMedia(directory, photo))
        assertEquals(modified, media.lastModified())
        assertArrayEquals(source, media.readBytes())
        assertEquals("keep", untouched.readText())
        assertEquals(setOf(media.name, untouched.name), directory.list()!!.toSet())
    }

    @Test
    fun missingMediaDoesNotCreatePlaceholderAndCanBeReadAfterItReturns() {
        val directory = folder.newFolder()
        val media = File(directory, photo.mediaFileName())
        assertNull(readOrganizationDisplayMedia(directory, photo))
        assertFalse(media.exists())
        assertEquals(0, directory.list()!!.size)
        media.writeBytes(source)
        assertArrayEquals(source, readOrganizationDisplayMedia(directory, photo))
    }

    @Test
    fun badLengthAndBadDigestAreNotDisplayedOrRewritten() {
        val directory = folder.newFolder()
        val media = File(directory, photo.mediaFileName())
        for (invalid in listOf(byteArrayOf(11, 22), byteArrayOf(11, 22, 44), source + 44.toByte())) {
            media.writeBytes(invalid)
            assertNull(readOrganizationDisplayMedia(directory, photo))
            assertArrayEquals(invalid, media.readBytes())
        }
        assertEquals(setOf(media.name), directory.list()!!.toSet())
    }
}
