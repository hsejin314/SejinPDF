package com.sejin.pdfviewer.files

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import java.io.File

/** One row of the file browser. */
sealed class FileEntry {
    /** A storage volume such as internal storage or an SD card. */
    class Root(val directory: File, val label: String, val removable: Boolean) : FileEntry()

    /** Opens the system picker, where Google Drive and other cloud apps live. */
    object Drive : FileEntry()

    class Folder(val file: File, val childCount: Int, val modified: Long) : FileEntry()

    class Pdf(val file: File, val size: Long, val modified: Long) : FileEntry()
}

/** Lists storage volumes and the folders and PDFs inside them. Call off the main thread. */
object FileBrowser {
    enum class Sort { NAME, NAME_DESC, MODIFIED_DESC, MODIFIED, SIZE_DESC, SIZE }

    fun roots(context: Context, internalLabel: String): List<FileEntry> {
        val roots = ArrayList<FileEntry>()
        roots.add(FileEntry.Root(Environment.getExternalStorageDirectory(), internalLabel, removable = false))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val storage = context.getSystemService(StorageManager::class.java)
            for (volume in storage.storageVolumes) {
                if (!volume.isRemovable || volume.state != Environment.MEDIA_MOUNTED) continue
                val directory = volume.directory ?: continue
                roots.add(FileEntry.Root(directory, volume.getDescription(context), removable = true))
            }
        }
        roots.add(FileEntry.Drive)
        return roots
    }

    fun list(directory: File, sort: Sort): List<FileEntry> {
        val children = directory.listFiles() ?: return emptyList()
        val folders = ArrayList<FileEntry.Folder>()
        val pdfs = ArrayList<FileEntry.Pdf>()
        for (child in children) {
            if (child.name.startsWith(".")) continue
            if (child.isDirectory) {
                val count = child.listFiles()?.count { !it.name.startsWith(".") && (it.isDirectory || isPdf(it)) } ?: 0
                folders.add(FileEntry.Folder(child, count, child.lastModified()))
            } else if (isPdf(child)) {
                pdfs.add(FileEntry.Pdf(child, child.length(), child.lastModified()))
            }
        }
        val byName = compareBy<File, String>(String.CASE_INSENSITIVE_ORDER) { it.name }
        val sortedFolders = when (sort) {
            Sort.NAME_DESC -> folders.sortedWith(compareBy(byName.reversed()) { it.file })
            Sort.MODIFIED_DESC -> folders.sortedByDescending { it.modified }
            Sort.MODIFIED -> folders.sortedBy { it.modified }
            else -> folders.sortedWith(compareBy(byName) { it.file })
        }
        val sortedPdfs = when (sort) {
            Sort.NAME -> pdfs.sortedWith(compareBy(byName) { it.file })
            Sort.NAME_DESC -> pdfs.sortedWith(compareBy(byName.reversed()) { it.file })
            Sort.MODIFIED_DESC -> pdfs.sortedByDescending { it.modified }
            Sort.MODIFIED -> pdfs.sortedBy { it.modified }
            Sort.SIZE_DESC -> pdfs.sortedByDescending { it.size }
            Sort.SIZE -> pdfs.sortedBy { it.size }
        }
        return sortedFolders + sortedPdfs
    }

    fun isPdf(file: File): Boolean = file.isFile && file.name.endsWith(".pdf", ignoreCase = true)

    /**
     * Renames [file] to [newName], keeping a PDF's extension. Returns the renamed file, or
     * null if the name is taken or invalid.
     */
    fun rename(file: File, newName: String): File? {
        var name = newName.trim()
        if (name.isEmpty() || name.contains('/')) return null
        if (file.isFile && !name.endsWith(".pdf", ignoreCase = true)) name += ".pdf"
        val target = File(file.parentFile, name)
        if (target.exists() || !file.renameTo(target)) return null
        return target
    }
}
