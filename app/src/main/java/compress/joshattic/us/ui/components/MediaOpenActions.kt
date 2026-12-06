package compress.joshattic.us.ui.components

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File

/**
 * 「播放成品」/「打开所在目录」的集中入口（A5）。
 *
 * 结果页、批量汇总和成品记录页都要做同一件事，而不同落点需要完全不同的
 * Intent：相册是 MediaStore 行，自定义目录是 SAF tree/document，旧版保存是
 * `file://`。这些 URI 还可能已经失效，或者设备上根本没有能处理的应用 ——
 * 所以每个动作都返回 `false` 而不是抛异常，由调用方 Toast 提示，避免点击后
 * 看起来毫无反应。
 */
object MediaOpenActions {

    /** 用系统播放器打开成品；返回是否成功派发。 */
    fun playVideo(context: Context, uriString: String?): Boolean {
        val uri = parse(uriString) ?: return false
        val viewUri = viewableUri(context, uri) ?: return false
        return launch(
            context,
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(viewUri, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        )
    }

    /**
     * 打开成品所在目录。
     *
     * 相册成品没有可打开的 folder document（MediaStore 只暴露集合），退回到
     * 「用相册/文件管理器打开视频集合」；SAF 目录用 DocumentsContract 的目录
     * document；旧版 file:// 目录只能尝试交给文件管理器，失败就如实 Toast。
     */
    fun openLocation(context: Context, uriString: String?): Boolean {
        val uri = parse(uriString) ?: return false
        val attempts = buildList {
            if (uri.scheme.equals("content", ignoreCase = true) &&
                uri.authority?.contains("media", ignoreCase = true) == true
            ) {
                add(
                    Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(
                            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                            "vnd.android.cursor.dir/video"
                        )
                    }
                )
            }
            val treeDocument = treeDocumentUri(uri)
            if (treeDocument != null) {
                add(
                    Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(treeDocument, DocumentsContract.Document.MIME_TYPE_DIR)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                )
            }
            add(Intent(Intent.ACTION_VIEW, uri))
        }
        attempts.forEach { intent ->
            if (launch(context, intent)) return true
        }
        return false
    }

    private fun parse(uriString: String?): Uri? {
        val value = uriString?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { Uri.parse(value) }.getOrNull()
    }

    /**
     * 其它应用读不到 `file://`（Android 7+ 直接抛 FileUriExposedException），
     * 成品在 cache/`unsaved_batch` 时改用本应用的 FileProvider。
     */
    private fun viewableUri(context: Context, uri: Uri): Uri? {
        if (!uri.scheme.equals("file", ignoreCase = true)) return uri
        val path = uri.path ?: return null
        return runCatching {
            FileProvider.getUriForFile(context, context.packageName + ".provider", File(path))
        }.getOrDefault(uri)
    }

    /** SAF tree URI → 可交给 ACTION_VIEW 的目录 document URI。 */
    private fun treeDocumentUri(uri: Uri): Uri? = runCatching {
        if (!DocumentsContract.isTreeUri(uri)) return@runCatching null
        val documentId = DocumentsContract.getTreeDocumentId(uri)
        DocumentsContract.buildDocumentUriUsingTree(uri, documentId)
    }.getOrNull()

    private fun launch(context: Context, intent: Intent): Boolean = try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    } catch (_: Exception) {
        false
    }
}
