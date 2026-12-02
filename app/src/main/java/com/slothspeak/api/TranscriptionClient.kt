package com.slothspeak.api

import com.slothspeak.api.models.ErrorResponse
import com.slothspeak.api.models.TranscriptionResponse
import com.slothspeak.data.ApiKeyManager
import com.squareup.moshi.Moshi
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Speech-to-text over the OpenAI-compatible `audio/transcriptions` endpoint of
 * the provider selected in [ApiKeyManager.getEffectiveSttConfig].
 *
 * One OkHttp client + Retrofit service is cached per distinct
 * `(base URL, API key)` pair. The caches are concurrent and use
 * `computeIfAbsent` (like [OpenAiCompatibleClient]) so each pair is built
 * exactly once even when a pipeline transcription races a follow-up turn.
 */
class TranscriptionClient(private val apiKeyManager: ApiKeyManager) {

    private val moshi = Moshi.Builder()
        .build()

    private val errorAdapter = moshi.adapter(ErrorResponse::class.java)

    private val sttHttpClientCache = ConcurrentHashMap<String, OkHttpClient>()
    private val sttServiceCache = ConcurrentHashMap<String, TranscriptionService>()

    private fun cacheKey(config: ApiKeyManager.SttConfig): String =
        "${config.baseUrl}_${config.apiKey ?: ""}"

    private fun getOrCreateSttClient(config: ApiKeyManager.SttConfig): OkHttpClient {
        return sttHttpClientCache.computeIfAbsent(cacheKey(config)) {
            val interceptor = Interceptor { chain ->
                val requestBuilder = chain.request().newBuilder()
                if (!config.apiKey.isNullOrBlank()) {
                    requestBuilder.addHeader("Authorization", "Bearer ${config.apiKey}")
                }
                chain.proceed(requestBuilder.build())
            }

            OkHttpClient.Builder()
                .addInterceptor(interceptor)
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(120, TimeUnit.SECONDS)
                .writeTimeout(120, TimeUnit.SECONDS)
                .build()
        }
    }

    private fun getOrCreateSttService(config: ApiKeyManager.SttConfig): TranscriptionService {
        return sttServiceCache.computeIfAbsent(cacheKey(config)) {
            val client = getOrCreateSttClient(config)
            Retrofit.Builder()
                .baseUrl(config.baseUrl)
                .client(client)
                .addConverterFactory(MoshiConverterFactory.create(moshi))
                .build()
                .create(TranscriptionService::class.java)
        }
    }

    suspend fun transcribeAudio(audioFile: File): String {
        val sttConfig = apiKeyManager.getEffectiveSttConfig()

        val contentType = when {
            audioFile.name.endsWith(".wav", ignoreCase = true) -> "audio/wav"
            audioFile.name.endsWith(".m4a", ignoreCase = true) -> "audio/mp4"
            else -> "audio/mp4"
        }
        val requestFile = audioFile.asRequestBody(contentType.toMediaType())
        val filePart = MultipartBody.Part.createFormData("file", audioFile.name, requestFile)
        val modelBody = sttConfig.model.toRequestBody("text/plain".toMediaType())
        val formatBody = "json".toRequestBody("text/plain".toMediaType())

        val service = getOrCreateSttService(sttConfig)
        val response = service.transcribeAudio(filePart, modelBody, formatBody)
        if (response.isSuccessful) {
            val body = response.body() ?: throw ApiException("Empty transcription response")
            if (body.text.isBlank()) {
                throw ApiException("Could not understand the recording. Please try again.")
            }
            return body.text
        } else {
            val label = sttConfig.providerLabel
            throw parseSttApiError(response.code(), response.errorBody()?.string(), label)
        }
    }

    private fun parseSttApiError(code: Int, errorBody: String?, providerLabel: String): ApiException {
        val detail = try {
            errorBody?.let { errorAdapter.fromJson(it)?.error?.message }
        } catch (_: Exception) {
            null
        }

        return when (code) {
            401 -> ApiException(
                "Invalid $providerLabel API key. Please check your key in Settings.",
                code,
                true
            )
            429 -> ApiException(
                detail ?: "Rate limited by $providerLabel. Please wait and try again.",
                code,
                true
            )
            in 500..599 -> ApiException(
                detail ?: "$providerLabel server error. Please try again later.",
                code,
                true
            )
            else -> ApiException(
                detail ?: "$providerLabel API request failed (HTTP $code)",
                code,
                true
            )
        }
    }
}

class ApiException(
    message: String,
    val httpCode: Int = 0,
    val isRetryable: Boolean = false
) : IOException(message)
