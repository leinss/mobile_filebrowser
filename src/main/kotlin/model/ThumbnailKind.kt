package model

/** File types the phone-side thumbnail helper can draw. The name is sent to the helper as is. */
enum class ThumbnailKind { IMAGE, VIDEO, PDF, AUDIO }

private val imageExtensions = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif", "dng")
private val videoExtensions = setOf("mp4", "m4v", "mov", "3gp", "mkv", "webm")
private val audioExtensions = setOf("mp3", "m4a", "flac", "ogg", "opus", "aac")

fun thumbnailKindFor(fileName: String): ThumbnailKind? =
    when (fileName.substringAfterLast('.', "").lowercase()) {
        in imageExtensions -> ThumbnailKind.IMAGE
        in videoExtensions -> ThumbnailKind.VIDEO
        "pdf" -> ThumbnailKind.PDF
        in audioExtensions -> ThumbnailKind.AUDIO
        else -> null
    }
