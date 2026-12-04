package com.liftanalyzer.coaching

import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.liftanalyzer.BuildConfig
import com.liftanalyzer.models.AnalysisResult
import com.liftanalyzer.models.Severity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * ClaudeCoach — calls the Anthropic API after analysis completes to generate
 * a personalised coaching paragraph for the session.
 *
 * Requires ANTHROPIC_API_KEY in local.properties.
 */
class ClaudeCoach {

    companion object {
        private const val TAG = "ClaudeCoach"
        private const val API_URL = "https://api.anthropic.com/v1/messages"
        // Current Claude model. Use "claude-haiku-5-5" instead for faster, cheaper coaching tips.
        private const val MODEL   = "claude-sonnet-5-5"
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .build()

    private val gson   = Gson()
    private val apiKey = BuildConfig.ANTHROPIC_API_KEY

    /**
     * Returns a coaching paragraph (2-4 sentences) based on the full analysis result.
     * Returns null if no API key is configured or the request fails.
     */
    suspend fun getCoachingReport(result: AnalysisResult): String? {
        if (apiKey.isBlank() || apiKey == "YOUR_ANTHROPIC_API_KEY_HERE") {
            Log.w(TAG, "No API key configured — skipping coaching report")
            return null
        }

        val errors   = result.issues.filter { it.severity == Severity.ERROR }.map { it.title }
        val warnings = result.issues.filter { it.severity == Severity.WARNING }.map { it.title }
        val goods    = result.issues.filter { it.severity == Severity.GOOD }.map { it.title }

        val prompt = buildString {
            append("You are an expert strength and conditioning coach providing written feedback after reviewing a ${result.liftType.displayName} video.\n\n")
            append("Session data:\n")
            append("- Lift: ${result.liftType.displayName}\n")
            append("- Reps detected: ${result.repCount}\n")
            append("- Overall form score: ${result.overallScore}/100\n")
            if (errors.isNotEmpty())   append("- Critical issues: ${errors.joinToString(", ")}\n")
            if (warnings.isNotEmpty()) append("- Minor issues: ${warnings.joinToString(", ")}\n")
            if (goods.isNotEmpty())    append("- Good form points: ${goods.joinToString(", ")}\n")
            result.barPathStats?.let {
                append("- Bar path score: ${it.pathScore}/100\n")
                append("- Average bar drift: ${it.avgDeviationPx.toInt()}px\n")
                append("- Peak bar velocity: ${it.peakVelocityPxPerSec.toInt()} px/s\n")
            }
            if (result.liftType.name == "SQUAT")
                append("- Deepest knee angle: ${result.minKneeAngle.toInt()}°\n")
            if (result.liftType.name == "DEADLIFT")
                append("- Lowest hip angle: ${result.minHipAngle.toInt()}°\n")
            append("\nWrite 3-4 sentences of direct, motivating coaching feedback. ")
            append("Start with what they did well, then address the most important correction needed, ")
            append("and end with one specific drill or cue to focus on next session. ")
            append("Be concise and speak directly to the athlete — no preamble.")
        }

        return withContext(Dispatchers.IO) {
            try {
                val body = JsonObject().apply {
                    addProperty("model", MODEL)
                    addProperty("max_tokens", 200)
                    add("messages", gson.toJsonTree(listOf(
                        mapOf("role" to "user", "content" to prompt)
                    )))
                }

                val request = Request.Builder()
                    .url(API_URL)
                    .addHeader("x-api-key", apiKey)
                    .addHeader("anthropic-version", "2023-06-01")
                    .addHeader("Content-Type", "application/json")
                    .post(body.toString().toRequestBody("application/json".toMediaType()))
                    .build()

                val response = client.newCall(request).execute()
                val responseBody = response.body?.string() ?: return@withContext null

                if (!response.isSuccessful) {
                    Log.e(TAG, "API error ${response.code}: $responseBody")
                    return@withContext null
                }

                val json = gson.fromJson(responseBody, JsonObject::class.java)
                json.getAsJsonArray("content")
                    ?.firstOrNull()
                    ?.asJsonObject
                    ?.get("text")
                    ?.asString
                    ?.trim()

            } catch (e: IOException) {
                Log.e(TAG, "Network error", e); null
            } catch (e: Exception) {
                Log.e(TAG, "Unexpected error", e); null
            }
        }
    }
}
