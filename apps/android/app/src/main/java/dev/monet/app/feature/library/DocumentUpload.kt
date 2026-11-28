package dev.monet.app.feature.library

import android.content.ContentResolver
import android.net.Uri
import dev.monet.app.core.network.ApiException
import dev.monet.app.core.network.Document
import dev.monet.app.core.network.DocumentKind
import dev.monet.app.core.network.DocumentStatus
import dev.monet.app.core.network.MonetApi
import dev.monet.app.core.settings.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import dev.monet.app.R
import dev.monet.app.core.ui.UiText
import dev.monet.app.core.ui.uiText
import dev.monet.app.core.ui.userText

fun extensionFor(kind: DocumentKind): String = when (kind) {
    DocumentKind.PDF -> "pdf"
    DocumentKind.DOCX -> "docx"
    DocumentKind.TXT -> "txt"
}

/** File name to re-upload a document under: the title, with the kind's extension if it lacks one. */
fun retryFileName(doc: Document): String {
    val ext = extensionFor(doc.kind)
    return if (doc.title.endsWith(".$ext", ignoreCase = true)) doc.title else "${doc.title}.$ext"
}

/** Only failed documents can be retried. */
fun canRetry(doc: Document): Boolean = doc.status == DocumentStatus.FAILED

private fun apiMessage(e: ApiException, fallback: Int) = e.userText(uiText(fallback))

/** Uploads a file the user picked or shared. Returns null on success, otherwise a short message. */
suspend fun uploadFromUri(api: MonetApi, settings: SettingsRepository, resolver: ContentResolver, uri: Uri): UiText? =
    try {
        val picked = withContext(Dispatchers.IO) { readPickedFile(resolver, uri) }
        val kind = picked?.let { kindFromFile(it.name, it.mime) }
        when {
            picked == null -> uiText(R.string.upload_open_failed)
            kind == null -> uiText(R.string.upload_unsupported)
            else -> {
                val prefs = settings.settings.first()
                api.uploadDocument(
                    fileName = picked.name,
                    mimeType = mimeFor(kind),
                    bytes = picked.bytes,
                    targetLang = prefs.targetLang,
                    sourceLang = prefs.sourceLang,
                )
                null
            }
        }
    } catch (e: FileTooLargeException) {
        uiText(R.string.upload_too_large)
    } catch (e: ApiException) {
        apiMessage(e, R.string.upload_failed)
    } catch (e: SecurityException) {
        uiText(R.string.upload_open_failed)
    }

/**
 * The contract has no reprocess endpoint, so a retry downloads the original, uploads it again with
 * the same title and languages, then removes the failed one.
 */
suspend fun retryDocument(api: MonetApi, doc: Document): UiText? =
    try {
        val bytes = api.downloadDocument(doc.id)
        api.uploadDocument(
            fileName = retryFileName(doc),
            mimeType = mimeFor(doc.kind),
            bytes = bytes,
            targetLang = doc.targetLang,
            sourceLang = doc.sourceLang,
            title = doc.title,
        )
        runCatching { api.deleteDocument(doc.id) }
        null
    } catch (e: ApiException) {
        apiMessage(e, R.string.upload_retry_failed)
    }
