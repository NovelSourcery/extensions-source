package keiyoushi.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class ChapterNameTest {

    @Test
    fun `prefix with a title keeps the title and returns the number`() {
        assertEquals(12f to "The Return", splitChapterNumber("Chapter 12 - The Return"))
    }

    @Test
    fun `name that is only the prefix becomes empty`() {
        assertEquals(9f to "", splitChapterNumber("Chapter 9"))
        assertEquals(9f to "", splitChapterNumber("Ch. 9"))
    }

    @Test
    fun `repeated number is dropped`() {
        assertEquals(1f to "Prologue", splitChapterNumber("Chapter 1: 1. Prologue"))
        assertEquals(12f to "", splitChapterNumber("Chapter 12 - Chapter 12"))
    }

    @Test
    fun `different leading number is kept`() {
        assertEquals(3f to "2. Sister", splitChapterNumber("Chapter 3: 2. Sister"))
    }

    @Test
    fun `volume prefix is kept`() {
        assertEquals(null to "Volume 2 Chapter 3: Rain", splitChapterNumber("Volume 2 Chapter 3: Rain"))
    }

    @Test
    fun `words starting like the prefix are untouched`() {
        assertEquals(null to "Chapterhouse", splitChapterNumber("Chapterhouse"))
        assertEquals(null to "Epilogue", splitChapterNumber("Epilogue"))
        assertEquals(null to "Change 5", splitChapterNumber("Change 5"))
    }

    @Test
    fun `decimal and unicode colon`() {
        assertEquals(10.5f to "Interlude", splitChapterNumber("Chapter 10.5：Interlude"))
    }
}
