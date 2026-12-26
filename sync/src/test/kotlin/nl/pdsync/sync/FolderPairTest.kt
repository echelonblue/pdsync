package nl.pdsync.sync

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FolderPairTest {
    private val photos = FolderPair("/storage/DCIM", "u1", "Mijn bestanden/Fotos")

    @Test fun separateFoldersAreFine() {
        assertFalse(photos.overlaps(FolderPair("/storage/DCIM2", "u2", "Mijn bestanden/Fotos2")))
    }

    @Test fun sharedOrNestedFoldersAreRefused() {
        assertTrue(photos.overlaps(FolderPair("/storage/DCIM", "u2", "Mijn bestanden/B")))
        assertTrue(photos.overlaps(FolderPair("/storage/DCIM/Camera", "u2", "Mijn bestanden/B")))
        assertTrue(photos.overlaps(FolderPair("/storage", "u2", "Mijn bestanden/B")))
        assertTrue(photos.overlaps(FolderPair("/storage/Music", "u1", "Mijn bestanden/B")))
        assertTrue(photos.overlaps(FolderPair("/storage/Music", "u2", "Mijn bestanden/fotos/2026")))
    }
}
