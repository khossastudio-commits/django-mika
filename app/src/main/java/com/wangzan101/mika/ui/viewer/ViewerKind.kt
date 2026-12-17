package com.wangzan101.mika.ui.viewer

/** 内置查看器能显示的几类文件;不在这里的交给别的 App。 */
enum class ViewerKind { Html, Markdown, Pdf, Image, Text }

/**
 * 按扩展名认 MIME 类型和大类(image / video / audio / file):分享、存到手机、外部入口(MCP)共用同一份,
 * 不靠内容提供方给的类型(对话里留着的文件经 FileProvider 给出的常常是泛泛的 application/octet-stream)。
 * 纯逻辑,不碰安卓 API,单元测试直接能测。认不出的扩展名 [of] 为 null,由调用方再问系统或退回通配。
 */
object FileMimes {
    private val byExt = mapOf(
        "pdf" to "application/pdf",
        "doc" to "application/msword",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xls" to "application/vnd.ms-excel",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "ppt" to "application/vnd.ms-powerpoint",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "odt" to "application/vnd.oasis.opendocument.text",
        "ods" to "application/vnd.oasis.opendocument.spreadsheet",
        "odp" to "application/vnd.oasis.opendocument.presentation",
        "rtf" to "application/rtf",
        "txt" to "text/plain", "text" to "text/plain", "log" to "text/plain",
        "md" to "text/markdown", "markdown" to "text/markdown",
        "csv" to "text/csv", "tsv" to "text/tab-separated-values",
        "html" to "text/html", "htm" to "text/html", "xhtml" to "application/xhtml+xml",
        "json" to "application/json", "xml" to "application/xml",
        "zip" to "application/zip", "rar" to "application/vnd.rar", "7z" to "application/x-7z-compressed",
        "tar" to "application/x-tar", "gz" to "application/gzip", "tgz" to "application/gzip",
        "apk" to "application/vnd.android.package-archive",
        "epub" to "application/epub+zip",
        "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "gif" to "image/gif",
        "webp" to "image/webp", "bmp" to "image/bmp", "svg" to "image/svg+xml",
        "heic" to "image/heic", "heif" to "image/heif", "avif" to "image/avif",
        "mp4" to "video/mp4", "m4v" to "video/x-m4v", "mov" to "video/quicktime",
        "mkv" to "video/x-matroska", "webm" to "video/webm", "avi" to "video/x-msvideo",
        "3gp" to "video/3gpp", "3gpp" to "video/3gpp", "mpg" to "video/mpeg", "mpeg" to "video/mpeg",
        "mp3" to "audio/mpeg", "wav" to "audio/wav", "m4a" to "audio/mp4", "aac" to "audio/aac",
        "ogg" to "audio/ogg", "opus" to "audio/opus", "flac" to "audio/flac", "amr" to "audio/amr",
    )

    /** 文件名扩展名(小写,没有扩展名为空)。 */
    fun ext(name: String): String = name.substringAfterLast('.', "").lowercase().takeIf { '.' in name }.orEmpty()

    /** 按扩展名的 MIME 类型;认不出为 null。 */
    fun of(name: String): String? = byExt[ext(name)]

    /** 大类:image / video / audio,其余 file。外部入口和附件卡片据此分开画。 */
    fun kind(name: String): String = when {
        of(name)?.startsWith("image/") == true -> "image"
        of(name)?.startsWith("video/") == true -> "video"
        of(name)?.startsWith("audio/") == true -> "audio"
        else -> "file"
    }

    fun isVideo(name: String): Boolean = kind(name) == "video"

    fun isAudio(name: String): Boolean = kind(name) == "audio"
}

object ViewerKinds {
    private val images = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "heic", "heif")
    private val texts = setOf(
        "txt", "text", "log", "csv", "tsv", "json", "jsonl", "ndjson", "xml", "yaml", "yml", "toml", "ini", "conf", "cfg",
        "properties", "env", "kt", "kts", "java", "py", "js", "mjs", "ts", "tsx", "jsx", "sh", "bash", "zsh", "c", "h", "cpp",
        "hpp", "cc", "go", "rs", "rb", "php", "swift", "sql", "css", "scss", "gradle", "diff", "patch", "srt", "vtt",
    )
    private val imageMimes = images.map { if (it == "jpg") "image/jpeg" else "image/$it" }.toSet() + "image/x-ms-bmp"
    private val textMimes = setOf(
        "application/json", "application/xml", "application/javascript", "application/x-javascript", "application/x-yaml",
        "application/yaml", "application/x-sh", "application/toml", "application/sql",
    )

    /**
     * 按内容提供方给的 MIME 类型认,认不出(空、`application/octet-stream`、泛泛的 `text/plain`)时看扩展名。
     * 明确的 HTML / Markdown / PDF / 图片类型直接定;`text/plain` 的 .md 仍按 Markdown 显示。都不是返回 null。
     */
    fun of(mime: String?, name: String): ViewerKind? {
        val m = mime?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        when {
            m == "text/html" || m == "application/xhtml+xml" -> return ViewerKind.Html
            m == "text/markdown" || m == "text/x-markdown" -> return ViewerKind.Markdown
            m == "application/pdf" -> return ViewerKind.Pdf
            m in imageMimes -> return ViewerKind.Image
        }
        val ext = name.substringAfterLast('.', "").lowercase()
        return when {
            ext == "html" || ext == "htm" || ext == "xhtml" -> ViewerKind.Html
            ext == "md" || ext == "markdown" -> ViewerKind.Markdown
            ext == "pdf" -> ViewerKind.Pdf
            ext in images -> ViewerKind.Image
            ext in texts -> ViewerKind.Text
            m.startsWith("image/") -> null
            m.startsWith("text/") || m in textMimes || m.endsWith("+json") || m.endsWith("+xml") -> ViewerKind.Text
            else -> null
        }
    }
}
