package app.photopromptcodes.brain

import app.photopromptcodes.data.PromptCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL

/**
 * The app's brain connection. The app holds no AI key and names no AI:
 * it talks to a small backend that holds the connection server-side,
 * with the key in its environment. The backend does two jobs only —
 * find fresh prompt codes, and write a code from the user's idea.
 *
 * The backend sleeps when idle and the AI behind it can be slow, so
 * calls get long timeouts and one retry — the first call of the day
 * is the wake-up call.
 */
object BrainClient {
    private const val BASE = "https://promptbrain.onrender.com"

    /** Standing rule: every prompt protects the face and look. */
    const val FACE_CLAUSE =
        "Keep the face and look of any person in the photo exactly as in the original — " +
            "natural skin texture and natural features, no beautifying, no smoothing, no reshaping."

    sealed interface Result<out T> {
        data class Ok<T>(val value: T) : Result<T>
        data class Failed(val reason: String) : Result<Nothing>
    }

    /**
     * Goes looking for fresh prompt codes. Returns only codes that pass
     * the house checks locally — the brain's word is never trusted alone.
     */
    suspend fun researchNewCodes(
        existing: List<PromptCode>,
        categories: List<String>,
        alreadyTried: List<String>,
        count: Int = 8
    ): Result<List<BrainCodeRecord>> {
        val existingNames = existing.map { it.code }.toSet()
        val body = JSONObject().apply {
            put("existingCodes", JSONArray(existingNames.toList()))
            put("categories", JSONArray(categories))
            put("triedIdeas", JSONArray(alreadyTried))
        }
        return when (val reply = post("/research", body)) {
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
        idea: String,
        existing: List<PromptCode>,
        categories: List<String>
    ): Result<BrainCodeRecord> {
        val existingNames = existing.map { it.code }.toSet()
        val body = JSONObject().apply {
            put("idea", idea)
            put("existingCodes", JSONArray(existingNames.toList()))
            put("categories", JSONArray(categories))
        }
        return when (val reply = post("/write", body)) {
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

    /**
     * Asks the backend for a sample picture for a brain-made code. The
     * backend edits the base portrait with the code's own prompt, the
     * same way the bundled samples were made.
     */
    suspend fun fetchSample(prompt: String): Result<ByteArray> {
        val body = JSONObject().put("prompt", prompt)
        return when (val reply = postJson("/sample", body)) {
            is Result.Failed -> reply
            is Result.Ok -> {
                val b64 = reply.value.optString("image", "")
                if (b64.isBlank()) {
                    Result.Failed("The brain answered with no picture")
                } else {
                    try {
                        Result.Ok(android.util.Base64.decode(b64, android.util.Base64.DEFAULT))
                    } catch (e: Exception) {
                        Result.Failed("The brain's picture didn't arrive whole")
                    }
                }
            }
        }
    }

    // --- internals ---

    private suspend fun post(path: String, body: JSONObject): Result<String> =
        when (val reply = postJson(path, body)) {
            is Result.Failed -> reply
            is Result.Ok -> {
                val content = reply.value.optString("content", "")
                if (content.isNotBlank()) Result.Ok(content)
                else Result.Failed("The brain answered with nothing")
            }
        }

    private suspend fun postJson(path: String, body: JSONObject): Result<JSONObject> =
        withContext(Dispatchers.IO) {
            var lastReason = "The brain didn't answer"
            // One retry: the first attempt is often just waking things up.
            repeat(2) { attempt ->
                try {
                    val conn = (URL(BASE + path).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json")
                        setRequestProperty("User-Agent", "PhotoPromptCodes")
                        connectTimeout = 30_000
                        // Backend wake-up + a slow AI can take minutes.
                        readTimeout = 300_000
                    }
                    conn.outputStream.use {
                        it.write(body.toString().toByteArray(Charsets.UTF_8))
                    }
                    val code = conn.responseCode
                    val text = try {
                        (if (code in 200..299) conn.inputStream else conn.errorStream)
                            ?.bufferedReader()?.readText() ?: ""
                    } finally {
                        conn.disconnect()
                    }
                    if (code in 200..299) {
                        return@withContext Result.Ok(JSONObject(text))
                    } else {
                        val message = try {
                            JSONObject(text).optString("error", "")
                        } catch (e: Exception) {
                            ""
                        }
                        lastReason = message.takeIf { it.isNotBlank() }
                            ?: "The brain answered HTTP $code"
                        // These won't fix themselves on retry.
                        if (code == 429 || code == 503) {
                            return@withContext Result.Failed(lastReason)
                        }
                    }
                } catch (e: SocketTimeoutException) {
                    lastReason = "The brain took too long to wake up — try again"
                } catch (e: IOException) {
                    lastReason = "Could not reach the brain — check your connection"
                } catch (e: Exception) {
                    lastReason = "Brain error: ${(e.message ?: "unknown").take(60)}"
                }
                if (attempt == 0) kotlinx.coroutines.delay(3_000)
            }
            Result.Failed(lastReason)
        }

    /**
     * Extracts code records from a brain reply (JSON array or single object,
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
