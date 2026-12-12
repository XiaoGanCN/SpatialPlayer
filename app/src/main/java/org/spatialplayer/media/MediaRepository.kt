package org.spatialplayer.media

import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Finds playable files.
 *
 * Deliberately not a media library: there is no database, no scanning of the whole device and no
 * indexing. It reads what the platform already indexed (MediaStore), what the user explicitly
 * granted (a picked folder), and what another app already organised (Poweramp).
 */
class MediaRepository(private val context: Context) {

    /** Video and audio containers the bundled decoders plus the platform can plausibly open. */
    private val videoExtensions = setOf(
        "mkv", "mp4", "m4v", "webm", "avi", "mov", "ts", "m2ts", "mts", "mpg", "mpeg",
        "flv", "wmv", "ogv", "3gp", "divx", "vob", "rmvb", "asf", "m2v", "mp2v", "mxf",
    )

    private val audioExtensions = setOf(
        "mka", "m4a", "flac", "opus", "ogg", "mp3", "aac", "ac3", "eac3", "dts", "thd",
        "wav", "alac", "ape", "wv", "mlp", "truehd",
    )

    private val subtitleExtensions = setOf("srt", "ass", "ssa", "vtt", "sub", "ttml", "dfxp", "smi")

    fun isSubtitle(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in subtitleExtensions

    fun isPlayable(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in videoExtensions || ext in audioExtensions
    }

    /** Items the platform has already indexed. */
    suspend fun fromMediaStore(): List<FileEntry> = withContext(Dispatchers.IO) {
        val out = ArrayList<FileEntry>()
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.MIME_TYPE,
        )
        runCatching {
            context.contentResolver.query(
                collection,
                projection,
                null,
                null,
                "${MediaStore.Video.Media.DATE_ADDED} DESC",
            )?.use { cursor ->
                collect(cursor, out, FileEntry.Source.MEDIA_STORE)
            }
        }
        out
    }

    private fun collect(cursor: Cursor, out: MutableList<FileEntry>, source: FileEntry.Source) {
        val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
        val nameColumn = cursor.getColumnIndex(MediaStore.Video.Media.DISPLAY_NAME)
        val sizeColumn = cursor.getColumnIndex(MediaStore.Video.Media.SIZE)
        val durationColumn = cursor.getColumnIndex(MediaStore.Video.Media.DURATION)
        val mimeColumn = cursor.getColumnIndex(MediaStore.Video.Media.MIME_TYPE)

        while (cursor.moveToNext()) {
            val id = cursor.getLong(idColumn)
            val name = if (nameColumn >= 0) cursor.getString(nameColumn) else null
            if (name.isNullOrBlank()) continue
            val uri = ContentUris.withAppendedId(
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL),
                id,
            )
            out += FileEntry(
                uri = uri,
                displayName = name,
                sizeBytes = if (sizeColumn >= 0) cursor.getLong(sizeColumn) else 0L,
                durationMs = if (durationColumn >= 0) cursor.getLong(durationColumn) else 0L,
                mimeType = if (mimeColumn >= 0) cursor.getString(mimeColumn) else null,
                source = source,
            )
        }
    }

    /**
     * Walks a tree the user granted. Only the top level plus one nested level is scanned, so a
     * mistakenly-granted root folder cannot turn into a multi-minute crawl.
     */
    suspend fun fromTree(treeUri: Uri, maxDepth: Int = 2): List<FileEntry> = withContext(Dispatchers.IO) {
        val out = ArrayList<FileEntry>()
        val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: return@withContext out
        walkTree(treeUri, rootDocId, out, 0, maxDepth)
        out.sortedBy { it.displayName.lowercase() }
    }

    private fun walkTree(
        treeUri: Uri,
        parentDocId: String,
        out: MutableList<FileEntry>,
        depth: Int,
        maxDepth: Int,
    ) {
        if (depth > maxDepth) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        runCatching {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                if (idCol < 0 || nameCol < 0) return@use
                while (cursor.moveToNext()) {
                    val docId = cursor.getString(idCol) ?: continue
                    val name = cursor.getString(nameCol) ?: continue
                    val rawMime = if (mimeCol >= 0) cursor.getString(mimeCol) else null
                    if (rawMime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        walkTree(treeUri, docId, out, depth + 1, maxDepth)
                        continue
                    }
                    if (!isPlayable(name)) continue
                    val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
                    out += FileEntry(
                        uri = childUri,
                        displayName = name,
                        sizeBytes = size,
                        durationMs = 0L,
                        mimeType = rawMime?.takeIf { it.isNotBlank() } ?: mimeForName(name),
                        source = FileEntry.Source.FOLDER,
                    )
                }
            }
        }
    }

    /** Subtitle sidecars that sit next to [video], matched on the base filename. */
    suspend fun findSidecarSubtitles(video: FileEntry): List<Uri> = withContext(Dispatchers.IO) {
        val base = video.displayName.substringBeforeLast('.', video.displayName).lowercase()
        val out = ArrayList<Uri>()
        if (!DocumentsContract.isTreeUri(video.uri)) return@withContext out
        val docId = runCatching { DocumentsContract.getDocumentId(video.uri) }.getOrNull()
            ?: return@withContext out
        val treeRootId = runCatching { DocumentsContract.getTreeDocumentId(video.uri) }.getOrNull()
            ?: return@withContext out
        val parentDocId = docId.substringBeforeLast('/', "").ifEmpty { treeRootId }
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(video.uri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        runCatching {
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                if (idCol < 0 || nameCol < 0) return@use
                while (cursor.moveToNext()) {
                    val mime = if (mimeCol >= 0) cursor.getString(mimeCol) else null
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                    val name = cursor.getString(nameCol) ?: continue
                    if (!isSubtitle(name)) continue
                    val siblingBase = name.substringBeforeLast('.', name).lowercase()
                    if (siblingBase == base || siblingBase.startsWith("$base.") || base.startsWith("$siblingBase.")) {
                        val siblingId = cursor.getString(idCol) ?: continue
                        out += DocumentsContract.buildDocumentUriUsingTree(video.uri, siblingId)
                    }
                }
            }
        }
        out
    }

    /** Reads a display name and size for an arbitrary picked URI. */
    suspend fun describe(uri: Uri): FileEntry? = withContext(Dispatchers.IO) {
        var name: String? = null
        var size = 0L
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIndex >= 0) name = cursor.getString(nameIndex)
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
                }
            }
        }
        val resolvedName = name
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: "Unknown"
        FileEntry(
            uri = uri,
            displayName = resolvedName,
            sizeBytes = size,
            durationMs = 0L,
            mimeType = context.contentResolver.getType(uri) ?: mimeForName(resolvedName),
            source = FileEntry.Source.EXTERNAL,
        )
    }

    private fun mimeForName(name: String): String? =
        PlayerEngine.mimeForExtension(name.substringAfterLast('.', ""))

    companion object {
        /** Audio extensions worth offering to the file picker alongside video. */
        val PICKER_MIME_TYPES = arrayOf(
            "video/*",
            "audio/*",
            "application/octet-stream",
        )
    }
}
