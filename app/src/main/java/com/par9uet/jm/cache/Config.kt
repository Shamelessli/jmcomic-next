package com.par9uet.jm.cache

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import com.par9uet.jm.utils.logError
import com.par9uet.jm.utils.tryCreateDir
import java.io.File

private const val DOWNLOAD_TREE_PREFERENCES = "download_storage"
private const val DOWNLOAD_TREE_URI_KEY = "tree_uri"
private const val CACHE_MIGRATION_RUNNING_KEY = "migration_running"

/** 缓存目录授权失效时的统一恢复指引文案。 */
const val CACHE_ACCESS_DENIED_MESSAGE =
    "缓存目录访问授权已失效（系统可能回收了目录权限），请在 设置 → 阅读与缓存 → 缓存路径 中重新选择一次该文件夹。本地文件未丢失。"

fun getCommonCacheDir(context: Context) = tryCreateDir(File(context.cacheDir, "common"))
/** Coil's disposable cover/image cache. It lives under cacheDir and may be evicted by Android. */
fun getComicCoverCacheDir(context: Context) = tryCreateDir(File(context.cacheDir, "comic_covers"))
fun getPicDecodeRootDir(context: Context) = tryCreateDir(File(context.cacheDir, "pic_decode"))
fun getCommonPicDecodeCacheDir(context: Context, comicId: Int) = tryCreateDir(File(getPicDecodeRootDir(context), "$comicId"))

/**
 * Manga downloads are user data, not disposable process cache. Android may
 * delete cacheDir at any time, which used to remove config.json/cover.webp
 * while the database still pointed at those paths. Keep only transient image
 * and decode data in cacheDir; store manga files under filesDir instead.
 */
fun getDownloadDir(context: Context) = tryCreateDir(File(context.filesDir, "download"))

/** The pre-1.2.5 location, retained for one-time lazy migration. */
fun getLegacyDownloadDir(context: Context): File = File(context.cacheDir, "download")

/**
 * Move legacy manga roots out of cacheDir as early as possible. This runs in a
 * background application coroutine; per-comic access still has a lazy rename
 * fallback for the short window before this sweep finishes.
 */
fun migrateLegacyDownloadCache(context: Context): Map<String, String> {
    val legacyRoot = getLegacyDownloadDir(context)
    if (!legacyRoot.isDirectory) return emptyMap()
    val persistentRoot = getDownloadDir(context)
    val movedRoots = linkedMapOf<String, String>()
    legacyRoot.listFiles().orEmpty().forEach { source ->
        val target = File(persistentRoot, source.name)
        if (target.exists()) return@forEach
        if (!source.renameTo(target)) {
            // Keep the source intact when a provider/filesystem refuses the
            // rename; getComicDownloadRootDir will continue to read it.
            return@forEach
        }
        movedRoots[source.absolutePath] = target.absolutePath
    }
    if (legacyRoot.listFiles().isNullOrEmpty()) legacyRoot.delete()
    return movedRoots
}

/** pic_decode 阅读解码缓存总大小上限：超出后按章节目录最旧优先清理。 */
private const val PIC_DECODE_CACHE_MAX_BYTES = 200L * 1024 * 1024

/**
 * 限制阅读解码缓存（pic_decode）总量。每读一页都会写入一个解码后的 webp，
 * 此前无上限、随阅读量无界增长直至吃满磁盘（还会连累同在 cacheDir 的默认下载目录
 * 被系统整体回收）。超过 [maxBytes] 时按目录最旧优先删除，
 * 跳过 [keepComicId]（当前正在阅读的章节）。
 */
fun enforcePicDecodeCacheCap(
    context: Context,
    keepComicId: Int? = null,
    maxBytes: Long = PIC_DECODE_CACHE_MAX_BYTES,
) {
    val root = getPicDecodeRootDir(context)
    val dirs = root.listFiles()?.filter(File::isDirectory) ?: return
    if (dirs.isEmpty()) return
    fun sizeOf(dir: File): Long = dir.walkBottomUp().filter(File::isFile).sumOf(File::length)
    var total = dirs.sumOf { sizeOf(it) }
    if (total <= maxBytes) return
    val deletable = dirs
        .filter { it.name != keepComicId?.toString() }
        .sortedBy(File::lastModified)
    for (dir in deletable) {
        if (total <= maxBytes) break
        val size = sizeOf(dir)
        if (dir.deleteRecursively()) total -= size
    }
}

/** 本进程已尝试过重申持久化授权的树 URI，避免每次读取都重复 take。 */
private val persistedTreeUris = HashSet<String>()

fun getDownloadTreeUri(context: Context): Uri? =
    context.getSharedPreferences(DOWNLOAD_TREE_PREFERENCES, Context.MODE_PRIVATE)
        .getString(DOWNLOAD_TREE_URI_KEY, null)
        ?.takeIf { it.isNotBlank() }
        ?.let { uriString ->
            val uri = Uri.parse(uriString)
            // 每个进程重申一次持久化授权：授权仍在时是无害刷新（防止达到系统
            // 持久化授权上限后被 LRU 驱逐）；已被系统回收时 take 会失败，
            // 后续访问由 isSafPathAccessible 探测并给出恢复指引。
            synchronized(persistedTreeUris) {
                if (persistedTreeUris.add(uriString)) {
                    runCatching {
                        context.contentResolver.takePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                                Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                        )
                    }.onFailure {
                        logError("CacheConfig", "SAF 目录持久化授权不可用：${it.message}")
                    }
                }
            }
            uri
        }

fun setDownloadTreeUri(context: Context, uri: String) {
    context.getSharedPreferences(DOWNLOAD_TREE_PREFERENCES, Context.MODE_PRIVATE)
        .edit()
        .putString(DOWNLOAD_TREE_URI_KEY, uri)
        .apply()
    // 任何写入树 URI 的路径都顺手重申持久化授权，保证"换了目录也能在重启后访问"
    if (uri.isNotBlank()) {
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                Uri.parse(uri),
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
    }
}

/**
 * SAF 路径当前是否可访问。仅在抛 SecurityException（目录授权已被系统回收）时
 * 返回 false；目录不存在等其它情况返回 true，交由上层按真实缺失处理，
 * 避免把"无权访问"误报成"内容损坏/未找到"。
 */
fun isSafPathAccessible(context: Context, path: String): Boolean {
    if (!isDocumentCachePath(path)) return true
    return try {
        val uri = Uri.parse(path)
        val documentUri = runCatching {
            DocumentsContract.buildDocumentUriUsingTree(
                uri,
                DocumentsContract.getTreeDocumentId(uri),
            )
        }.getOrNull() ?: uri
        context.contentResolver.query(
            documentUri,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
            null, null, null,
        )?.close()
        true
    } catch (e: SecurityException) {
        false
    } catch (e: Exception) {
        // 非授权类异常（如提供方瞬时异常）不误判为授权失效
        true
    }
}

fun isCacheMigrationRunning(context: Context): Boolean =
    context.getSharedPreferences(DOWNLOAD_TREE_PREFERENCES, Context.MODE_PRIVATE)
        .getBoolean(CACHE_MIGRATION_RUNNING_KEY, false)

fun setCacheMigrationRunning(context: Context, running: Boolean) {
    context.getSharedPreferences(DOWNLOAD_TREE_PREFERENCES, Context.MODE_PRIVATE)
        .edit()
        .putBoolean(CACHE_MIGRATION_RUNNING_KEY, running)
        .apply()
}
