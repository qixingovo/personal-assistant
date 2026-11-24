package ai.pa.android.local

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File

internal data class AttachmentPickerItem(
    val uri: Uri,
    val name: String,
    val mime: String,
    val size: Long,
    val modified: Long,
    val isImage: Boolean,
    val attachmentId: String? = null,
    val isDirectory: Boolean = false,
    val source: String = "",
    val documentId: String = "",
)

/** Custom picker data: MediaStore photos, private attachment history and user-granted document trees. */
internal class AttachmentPickerRepository(private val context: Context) {
    private val preferences = context.getSharedPreferences("attachment-picker", Context.MODE_PRIVATE)
    private val attachments = AttachmentStore(context)

    fun photoPermissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES)
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    fun hasPhotoPermission(): Boolean = photoPermissions().any { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    fun recent(): List<AttachmentPickerItem> {
        val imported = attachments.list().mapNotNull { asset ->
            runCatching {
                AttachmentPickerItem(
                    uri = Uri.fromFile(attachments.originalFile(asset)), name = asset.name, mime = asset.mime,
                    size = asset.size, modified = runCatching { java.time.Instant.parse(asset.importedAt).toEpochMilli() }.getOrDefault(0L),
                    isImage = asset.isImage, source = "应用内附件", attachmentId = asset.id,
                )
            }.getOrNull()
        }
        val photos = if(hasPhotoPermission()) photos(40) else emptyList()
        return (imported + photos).distinctBy { it.uri.toString() }.sortedByDescending { it.modified }.take(120)
    }

    fun photos(limit: Int = 300): List<AttachmentPickerItem> {
        if(!hasPhotoPermission()) return emptyList()
        val result = mutableListOf<AttachmentPickerItem>()
        val projection = arrayOf(
            MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.SIZE, MediaStore.Images.Media.DATE_MODIFIED,
        )
        runCatching {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, projection, null, null,
                "${MediaStore.Images.Media.DATE_MODIFIED} DESC",
            )?.use { cursor ->
                val id = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val name = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val mime = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)
                val size = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
                val modified = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_MODIFIED)
                while(cursor.moveToNext() && result.size < limit) {
                    val uri = Uri.withAppendedPath(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cursor.getLong(id).toString())
                    val type = cursor.getString(mime).orEmpty()
                    result += AttachmentPickerItem(
                        uri = uri, name = cursor.getString(name).orEmpty().ifBlank { "图片" }, mime = type,
                        size = cursor.getLong(size), modified = cursor.getLong(modified) * 1000,
                        isImage = true, source = "设备照片",
                    )
                }
            }
        }
        return result
    }

    fun trees(): List<Uri> = preferences.getStringSet("trees", emptySet()).orEmpty().mapNotNull { runCatching { Uri.parse(it) }.getOrNull() }
        .sortedBy { it.toString() }

    fun addTree(uri: Uri) {
        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        preferences.edit().putStringSet("trees", trees().map { it.toString() }.toSet() + uri.toString()).apply()
    }

    fun removeTree(uri: Uri) {
        preferences.edit().putStringSet("trees", trees().map { it.toString() }.toSet() - uri.toString()).apply()
        runCatching { context.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    fun treeLabel(uri: Uri): String = runCatching { DocumentsContract.getTreeDocumentId(uri).substringAfterLast(':').ifBlank { "已授权文件夹" } }
        .getOrDefault("已授权文件夹")

    fun children(tree: Uri, parentDocumentId: String = DocumentsContract.getTreeDocumentId(tree)): List<AttachmentPickerItem> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentDocumentId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        val result = mutableListOf<AttachmentPickerItem>()
        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val id = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val name = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mime = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val size = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE)
            val modified = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            while(cursor.moveToNext()) {
                val documentId = cursor.getString(id)
                val type = cursor.getString(mime).orEmpty()
                val documentUri = DocumentsContract.buildDocumentUriUsingTree(tree, documentId)
                result += AttachmentPickerItem(
                    uri = documentUri, name = cursor.getString(name).orEmpty().ifBlank { "未命名" }, mime = type,
                    size = if(cursor.isNull(size)) 0 else cursor.getLong(size),
                    modified = if(cursor.isNull(modified)) 0 else cursor.getLong(modified),
                    isImage = type.startsWith("image/"), isDirectory = type == DocumentsContract.Document.MIME_TYPE_DIR,
                    source = treeLabel(tree), documentId = documentId,
                )
            }
        }
        return result.sortedWith(compareByDescending<AttachmentPickerItem> { it.isDirectory }.thenByDescending { it.modified })
    }
}
