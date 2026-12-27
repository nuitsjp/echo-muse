package jp.nuits.echomuse.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackgroundPicturesTest {
    @get:Rule val temp = TemporaryFolder()

    private fun files(vararg names: String) = names.map { File(it) }
    private fun next(pictures: List<File>, current: String) =
        BackgroundPictures.candidates(pictures, File(current)).map { it.name }

    @Test fun listsFoldersAndPicturesByNameAndSkipsOtherFiles() {
        listOf("b.JPG", "A.png", "notes.txt", ".hidden.jpg").forEach { temp.newFile(it) }
        listOf("Trip", "family", ".thumbnails").forEach { temp.newFolder(it) }
        val folder = BackgroundPictures.list(temp.root)
        assertEquals(listOf("family", "Trip"), folder.folders.map { it.name })
        assertEquals(listOf("A.png", "b.JPG"), folder.pictures.map { it.name })
    }

    @Test fun missingFolderIsEmpty() {
        val folder = BackgroundPictures.list(File(temp.root, "gone"))
        assertTrue(folder.folders.isEmpty() && folder.pictures.isEmpty())
    }

    @Test fun rotatesFromTheCurrentPictureAndWrapsAround() {
        val pictures = files("a.jpg", "b.jpg", "c.jpg")
        assertEquals(pictures, BackgroundPictures.candidates(pictures, null))
        assertEquals(listOf("b.jpg", "c.jpg", "a.jpg"), next(pictures, "a.jpg"))
        assertEquals(listOf("a.jpg", "b.jpg", "c.jpg"), next(pictures, "c.jpg"))
    }

    @Test fun rotationContinuesWhenTheCurrentPictureWasRemoved() {
        assertEquals(listOf("c.jpg", "a.jpg"), next(files("a.jpg", "c.jpg"), "b.jpg"))
    }
}
