package app.photopromptcodes.brain

import android.content.Context
import app.photopromptcodes.data.PromptCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.Calendar

/** The MegahAI key lives in app settings — never inside the APK. */
object BrainSettings {
    private const val PREFS = "brain_prefs"
    private const val KEY = "megahai_api_key"

    fun apiKey(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, "") ?: ""

    fun setApiKey(context: Context, key: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, key.trim()).apply()
    }

    fun hasKey(context: Context): Boolean = apiKey(context).isNotBlank()
}

/**
 * The app's brain: MegahAI (https://megahai.onrender.com/v1), the owner's
 * own free-LLM router. OpenAI-compatible chat completions, model "auto".
 *
 * MegahAI sleeps on Render's free tier and its providers can be slow, so
 * calls get long timeouts and one retry — the first call of the day is
 * the wake-up call.
 */
object MegahAiClient {
    private const val BASE = "https://megahai.onrender.com/v1"
    private const val MODEL = "auto"

    /** Standing rule: every prompt protects the face and look. */
    const val FACE_CLAUSE =
        "Keep the face and look of any person in the photo exactly as in the original — " +
            "natural skin texture and natural features, no beautifying, no smoothing, no reshaping."

    sealed interface Result<out T> {
        data class Ok<T>(val value: T) : Result<T>
        data class Failed(val reason: String) : Result<Nothing>
    }

    /** Cheap key check against /v1/models — no model quota spent. */
    suspend fun testKey(apiKey: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val conn = open("$BASE/models", apiKey)
            conn.requestMethod = "GET"
            val code = conn.responseCode
            conn.disconnect()
            when (code) {
                200 -> Result.Ok(Unit)
                401, 403 -> Result.Failed("MegahAI rejected that key")
                else -> Result.Failed("MegahAI answered HTTP $code")
            }
        } catch (e: Exception) {
            Result.Failed("Could not reach MegahAI — check your connection")
        }
    }

    /**
     * Goes looking for fresh prompt codes. Returns only codes that pass
     * the house checks locally — the model's word is never trusted alone.
     */
    suspend fun researchNewCodes(
        apiKey: String,
        existing: List<PromptCode>,
        categories: List<String>,
        alreadyTried: List<String>,
        count: Int = 8
    ): Result<List<BrainCodeRecord>> {
        val month = arrayOf(
            "January", "February", "March", "April", "May", "June",
            "July", "August", "September", "October", "November", "December"
        )[Calendar.getInstance().get(Calendar.MONTH)]
        val existingNames = existing.map { it.code }.toSet()
        val system = """
            You are the brain inside a photo-prompt app. You invent NEW AI photo-editing
            prompt codes people would love to try on their own photos right now — fresh,
            fun, shareable ideas in the spirit of viral TikTok and Instagram photo trends.

            Reply with ONLY a JSON array. No markdown, no explanation. Each item:
            {"code": "/lowercaseoneword", "category": "<one of the given categories>",
             "description": "<one short line>", "prompt": "Edit this photo: <full instruction>"}

            Rules:
            - code: slash + lowercase letters only, no spaces, short and memorable.
            - prompt: starts exactly with "Edit this photo:" and describes the change clearly.
            - Every prompt ends with this exact sentence: $FACE_CLAUSE
            - Never reuse an existing code, and no near-duplicates of existing ideas.
            - Vary the categories. Seasonal ideas for $month are welcome.
        """.trimIndent()
        val user = """
            Categories: ${categories.joinToString(", ")}

            Existing codes (do not repeat or closely copy any of these):
            ${existingNames.joinToString(" ")}

            Already tried and rejected: ${alreadyTried.joinToString(" ").ifBlank { "none" }}

            Invent $count new codes now.
        """.trimIndent()

        return when (val reply = chat(apiKey, system, user, temperature = 0.9)) {
            is Result.Failed -> reply
            is Result.Ok -> {
                val records = parseAndValidate(reply.value, existingNames, categories)
                    .take(count)
                if (records.isEmpty()) {
                    Result.Failed("The brain's ideas didn't pass the checks — try again")
                } else {
                    Result.Ok(records)
                }
            }
        }
    }

    /** Turns the user's own idea into one finished, house-format code. */
    suspend fun writePrompt(
        apiKey: String,
        idea: String,
        existing: List<PromptCode>,
        categories: List<String>
    ): Result<BrainCodeRecord> {
        val existingNames = existing.map { it.code }.toSet()
        val system = """
            You are the brain inside a photo-prompt app. The user gives you a photo-edit
            idea in their own words. Turn it into ONE finished prompt code.

            Reply with ONLY a JSON object. No markdown, no explanation:
            {"code": "/lowercaseoneword", "category": "<one of the given categories>",
             "description": "<one short line>", "prompt": "Edit this photo: <full instruction>"}

            Rules:
            - code: slash + lowercase letters only, no spaces, short and memorable.
            - prompt: starts exactly with "Edit this photo:" and describes the change clearly.
            - The prompt ends with this exact sentence: $FACE_CLAUSE
        """.trimIndent()
        val user = """
            Categories: ${categories.joinToString(", ")}
            Existing codes (pick a name that is not one of these): ${existingNames.joinToString(" ")}

            My idea: $idea
        """.trimIndent()

        return when (val reply = chat(apiKey, system, user, temperature = 0.7)) {
            is Result.Failed -> reply
            is Result.Ok -> {
                val record = parseAndValidate(reply.value, existingNames, categories)
                    .firstOrNull()
                if (record == null) {
                    Result.Failed("The brain couldn't shape that idea — try describing it another way")
                } else {
                    Result.Ok(record)
                }
            }
        }
    }

    // --- internals ---

    private fun open(url: String, apiKey: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("User-Agent", "PhotoPromptCodes")
            connectTimeout = 30_000
            // Render wake-up + a slow free provider can take minutes.
            readTimeout = 240_000
        }

    private suspend fun chat(
        apiKey: String,
        system: String,
        user: String,
        temperature: Double
    ): Result<String> = withContext(Dispatchers.IO) {
        var lastReason = "The brain didn't answer"
        // One retry: the first attempt is often just waking MegahAI up.
        repeat(2) { attempt ->
            try {
                val body = JSONObject().apply {
                    put("model", MODEL)
                    put("temperature", temperature)
                    put("messages", JSONArray().apply {
                        put(JSONObject().put("role", "system").put("content", system))
                        put(JSONObject().put("role", "user").put("content", user))
                    })
                }
                val conn = open("$BASE/chat/completions", apiKey)
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val text = try {
                    (if (code in 200..299) conn.inputStream else conn.errorStream)
                        ?.bufferedReader()?.readText() ?: ""
                } finally {
                    conn.disconnect()
                }
                if (code in 200..299) {
                    val content = JSONObject(text)
                        .optJSONArray("choices")
                        ?.optJSONObject(0)
                        ?.optJSONObject("message")
                        ?.optString("content", "")
                        .orEmpty()
                    if (content.isNotBlank()) return@withContext Result.Ok(content)
                    lastReason = "The brain answered with nothing"
                } else {
                    val message = try {
                        JSONObject(text).optJSONObject("error")?.optString("message", "")
                    } catch (e: Exception) {
                        ""
                    }
                    lastReason = when (code) {
                        401, 403 -> "MegahAI rejected the key — check it in Settings"
                        429 -> "MegahAI is busy right now — try again in a bit"
                        else -> message?.takeIf { it.isNotBlank() }
                            ?: "MegahAI answered HTTP $code"
                    }
                    // Auth errors won't fix themselves on retry.
                    if (code == 401 || code == 403) return@withContext Result.Failed(lastReason)
                }
            } catch (e: SocketTimeoutException) {
                lastReason = "The brain took too long to wake up — try again"
            } catch (e: IOException) {
                lastReason = "Could not reach MegahAI — check your connection"
            } catch (e: Exception) {
                lastReason = "Brain error: ${(e.message ?: "unknown").take(60)}"
            }
            if (attempt == 0) kotlinx.coroutines.delay(3_000)
        }
        Result.Failed(lastReason)
    }

    /**
     * Extracts code records from a model reply (JSON array or single object,
     * possibly wrapped in markdown fences) and enforces the house rules:
     * name format, no duplicates, known category, "Edit this photo:" start,
     * face clause at the end.
     */
    private fun parseAndValidate(
        reply: String,
        existingNames: Set<String>,
        categories: List<String>
    ): List<BrainCodeRecord> {
        val cleaned = reply
            .replace(Regex("```(?:json)?"), "")
            .trim()
        val items: List<JSONObject> = try {
            when {
                cleaned.startsWith("[") -> {
                    val arr = JSONArray(cleaned.substring(cleaned.indexOf('['), cleaned.lastIndexOf(']') + 1))
                    (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                }
                cleaned.contains("{") -> {
                    val obj = JSONObject(cleaned.substring(cleaned.indexOf('{'), cleaned.lastIndexOf('}') + 1))
                    // A wrapper object like {"codes": [...]} also works.
                    val inner = obj.optJSONArray("codes")
                    if (inner != null) {
                        (0 until inner.length()).mapNotNull { inner.optJSONObject(it) }
                    } else {
                        listOf(obj)
                    }
                }
                else -> emptyList()
            }
        } catch (e: Exception) {
            emptyList()
        }

        val codePattern = Regex("^/[a-z][a-z0-9]{2,24}$")
        val seen = existingNames.map { it.lowercase() }.toMutableSet()
        val now = System.currentTimeMillis()
        val fallbackCategory = when {
            "Viral" in categories -> "Viral"
            categories.isNotEmpty() -> categories.first()
            else -> "Viral"
        }
        val out = mutableListOf<BrainCodeRecord>()
        for (item in items) {
            var code = item.optString("code", "").trim().lowercase()
            if (!code.startsWith("/")) code = "/$code"
            code = code.replace(Regex("[^a-z0-9/]"), "")
            if (!codePattern.matches(code)) continue
            if (!seen.add(code)) continue

            val description = item.optString("description", "").trim()
            if (description.isBlank() || description.length > 110) continue

            var prompt = item.optString("prompt", "").trim()
            if (!prompt.startsWith("Edit this photo:", ignoreCase = true)) {
                prompt = "Edit this photo: " + prompt.replaceFirstChar { it.lowercase() }
            }
            if (!prompt.contains("Keep the face and look")) {
                prompt = prompt.trimEnd('.', ' ') + ". " + FACE_CLAUSE
            }
            if (prompt.length < 60 || prompt.length > 1000) continue

            val category = item.optString("category", "").trim()
                .takeIf { it in categories } ?: fallbackCategory

            out += BrainCodeRecord(
                code = code,
                category = category,
                description = description,
                prompt = prompt,
                createdAt = now
            )
        }
        return out
    }
}
