package dev.monet.app.core.network

import com.jakewharton.retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.Multipart
import retrofit2.http.POST
import retrofit2.http.Part
import retrofit2.http.Streaming
import retrofit2.http.Path

internal interface MonetService {
    @GET("v1/health") suspend fun health(): Health
    @GET("v1/me") suspend fun me(): Me
    @POST("v1/annotate") suspend fun annotate(@Body request: AnnotateRequest): Annotation
    @POST("v1/annotate/lines") suspend fun annotateLines(@Body request: AnnotateLinesRequest): AnnotateLinesResponse
    @POST("v1/feedback") suspend fun sendFeedback(@Body request: FeedbackRequest)
    @GET("v1/documents") suspend fun listDocuments(): DocumentList
    @GET("v1/documents/{id}") suspend fun getDocument(@Path("id") id: String): Document
    @DELETE("v1/documents/{id}") suspend fun deleteDocument(@Path("id") id: String)
    @Multipart
    @POST("v1/documents")
    suspend fun uploadDocument(
        @Part file: MultipartBody.Part,
        @Part("target_lang") targetLang: RequestBody,
        @Part("source_lang") sourceLang: RequestBody,
        @Part("title") title: RequestBody?,
    ): Document

    @Streaming
    @GET("v1/documents/{id}/file")
    suspend fun getDocumentFile(@Path("id") id: String): ResponseBody

    @GET("v1/documents/{id}/pages/{index}")
    suspend fun getDocumentPage(@Path("id") id: String, @Path("index") index: Int): DocumentPage
}

class RemoteMonetApi(
    baseUrl: String,
    private val token: () -> String,
    /**
     * Called once when the server answers 401: returns a freshly renewed token to retry with, or null
     * to give up. Runs on an OkHttp thread, so blocking there is fine.
     */
    private val renewToken: (() -> String?)? = null,
    client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build(),
) : MonetApi {

    private val root = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"

    /** Carries the auth behaviour for both the Retrofit calls and the streamed one. */
    private val http: OkHttpClient = client.newBuilder()
        .authenticator(Authenticator { _, response ->
            // priorResponse != null means this request was already retried: do not loop.
            if (renewToken == null || response.priorResponse != null) {
                null
            } else {
                asIo {
                    renewToken.invoke()?.let { fresh ->
                        response.request.newBuilder().header("Authorization", "Bearer $fresh").build()
                    }
                }
            }
        })
        .addInterceptor(Interceptor { chain ->
            val request = chain.request()
            val builder = asIo { request.newBuilder().header("Authorization", "Bearer ${token()}") }
            if (request.header("Accept") == null) builder.header("Accept", "application/json, application/problem+json")
            chain.proceed(builder.build())
        })
        .build()

    /**
     * Inside OkHttp only an [IOException] fails the call. Anything else is rethrown on OkHttp's own
     * thread and ends the process, so a token that cannot be had is reported like a network failure.
     */
    private fun <T> asIo(block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        throw e
    } catch (e: Exception) {
        throw IOException(e.message, e)
    }

    private val service: MonetService = Retrofit.Builder()
        .baseUrl(root)
        .client(http)
        .addConverterFactory(MonetJson.asConverterFactory("application/json".toMediaType()))
        .build()
        .create(MonetService::class.java)

    private suspend fun <T> call(block: suspend () -> T): T = try {
        block()
    } catch (e: HttpException) {
        throw ApiException(problemOf(e.response()?.errorBody()?.string(), e.code(), e.message()), e)
    } catch (e: IOException) {
        throw ApiException(null, e)
    }

    private fun problemOf(body: String?, code: Int, message: String): Problem =
        body?.let { runCatching { MonetJson.decodeFromString(Problem.serializer(), it) }.getOrNull() }
            ?: Problem(title = message, status = code)

    override fun annotateLinesStream(request: AnnotateLinesRequest): Flow<LineEvent> = callbackFlow {
        val body = MonetJson.encodeToString(AnnotateLinesRequest.serializer(), request)
        val call = http.newCall(
            Request.Builder()
                .url("${root}v1/annotate/lines/stream")
                .header("Accept", "application/x-ndjson, application/problem+json")
                // Compression would hold lines back until a block is full.
                .header("Accept-Encoding", "identity")
                .post(body.toRequestBody("application/json".toMediaType()))
                .build(),
        )
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                close(ApiException(null, e))
            }

            /** Reads on OkHttp's thread; [Call.cancel] makes a blocked read throw. */
            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use {
                        val answer = it.body!!
                        if (!it.isSuccessful) throw ApiException(problemOf(answer.string(), it.code, it.message))
                        val source = answer.source()
                        while (true) {
                            val row = source.readUtf8Line() ?: throw IOException("The stream ended early")
                            if (row.isBlank()) continue
                            val event = MonetJson.parseToJsonElement(row).jsonObject
                            // Types this version does not know are skipped.
                            val next: LineEvent? = when (event["type"]?.jsonPrimitive?.content) {
                                "done" -> break
                                "line" -> MonetJson.decodeFromJsonElement(LineStreamEvent.serializer(), event)
                                    .line?.let { line -> LineEvent.Line(line) }
                                "glosses" -> MonetJson.decodeFromJsonElement(LineStreamEvent.serializer(), event)
                                    .glosses?.let { g -> LineEvent.Glosses(g.id, g.glosses, g.expressions) }
                                else -> null
                            }
                            if (next != null && trySendBlocking(next).isFailure) return
                        }
                    }
                    close()
                } catch (e: IOException) {
                    close(ApiException(null, e))
                } catch (e: IllegalArgumentException) {
                    // A row that cannot be parsed. The parser quotes it in its message, and a row
                    // holds what was on the screen: only the type goes on.
                    close(IllegalStateException("Unreadable stream row (${e.javaClass.name})"))
                } catch (e: Exception) {
                    close(e)
                }
            }
        })
        awaitClose { call.cancel() }
    }

    override suspend fun health() = call { service.health() }
    override suspend fun me() = call { service.me() }
    override suspend fun annotate(request: AnnotateRequest) = call { service.annotate(request) }
    override suspend fun annotateLines(request: AnnotateLinesRequest) = call { service.annotateLines(request) }
    override suspend fun sendFeedback(request: FeedbackRequest) = call { service.sendFeedback(request) }
    override suspend fun listDocuments() = call { service.listDocuments() }
    override suspend fun getDocument(id: String) = call { service.getDocument(id) }
    override suspend fun deleteDocument(id: String) = call { service.deleteDocument(id) }
    override suspend fun getDocumentPage(id: String, index: Int) = call { service.getDocumentPage(id, index) }

    override suspend fun uploadDocument(
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
        targetLang: Lang,
        sourceLang: SourceLang,
        title: String?,
    ) = call {
        val text = "text/plain".toMediaType()
        val file = MultipartBody.Part.createFormData("file", fileName, bytes.toRequestBody(mimeType.toMediaType()))
        service.uploadDocument(
            file = file,
            targetLang = targetLang.wire().toRequestBody(text),
            sourceLang = sourceLang.wire().toRequestBody(text),
            title = title?.toRequestBody(text),
        )
    }

    override suspend fun downloadDocument(id: String): ByteArray = call { service.getDocumentFile(id).use { it.bytes() } }
}

/** Wire value of an enum as declared by its @SerialName. */
private fun Lang.wire() = name.lowercase()

private fun SourceLang.wire() = name.lowercase()
