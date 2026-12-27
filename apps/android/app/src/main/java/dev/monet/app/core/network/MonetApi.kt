package dev.monet.app.core.network

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json

/** Shared JSON config: tolerant of additive contract changes, omits null fields on the wire. */
val MonetJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
    coerceInputValues = true
}

/** An API failure: either a decoded problem+json or a transport error. */
class ApiException(val problem: Problem?, cause: Throwable? = null) :
    Exception(problem?.let { "${it.status} ${it.title}" } ?: cause?.message ?: "Network error", cause) {
    val status: Int? get() = problem?.status
    val isOffline: Boolean get() = problem == null
}

/** What the streamed answer is made of. */
sealed interface LineEvent {
    data class Line(val line: LineAnnotation) : LineEvent

    /** Comes after the [Line] of the same [id], and may never come. */
    data class Glosses(val id: String, val glosses: List<String?>, val expressions: List<String?> = emptyList()) : LineEvent
}

/** The app talks only to this interface; [RemoteMonetApi] is real, [FakeMonetApi] is for UI work and tests. */
interface MonetApi {
    suspend fun health(): Health
    suspend fun me(): Me
    suspend fun annotate(request: AnnotateRequest): Annotation
    suspend fun annotateLines(request: AnnotateLinesRequest): AnnotateLinesResponse

    /**
     * [annotateLines] answered line by line, in any order, as each translation is ready. The flow ends
     * normally only when the server said it was done; a stream that stops early fails with an
     * [ApiException]. Cancelling the collector stops the HTTP call.
     */
    fun annotateLinesStream(request: AnnotateLinesRequest): Flow<LineEvent>
    suspend fun sendFeedback(request: FeedbackRequest)
    suspend fun listDocuments(): DocumentList
    suspend fun getDocument(id: String): Document
    suspend fun deleteDocument(id: String)
    suspend fun getDocumentPage(id: String, index: Int): DocumentPage
    suspend fun uploadDocument(
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
        targetLang: Lang,
        sourceLang: SourceLang = SourceLang.AUTO,
        title: String? = null,
    ): Document

    /** The original uploaded file (a PDF is rendered on the device). */
    suspend fun downloadDocument(id: String): ByteArray
}
