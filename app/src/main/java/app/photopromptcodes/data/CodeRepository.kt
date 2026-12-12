package app.photopromptcodes.data

import android.content.Context
import app.photopromptcodes.brain.BrainMemory
import app.photopromptcodes.brain.BrainSamples
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/**
 * Loads the bundled prompt codes from app/src/main/assets/codes.json,
 * merged with the codes the in-app brain has created and kept in its
 * memory — so the gallery, detail, batch and share screens all see
 * brain codes exactly like bundled ones.
 */
object CodeRepository {
    private val json = Json { ignoreUnknownKeys = true }
    @Volatile private var cache: List<PromptCode>? = null

    suspend fun load(context: Context): List<PromptCode> = withContext(Dispatchers.IO) {
        val bundled = cache ?: run {
            val text = context.assets.open("codes.json").bufferedReader().use { it.readText() }
            json.decodeFromString<List<PromptCode>>(text).also { cache = it }
        }
        // A brain code that duplicates a bundled one never shows twice,
        // and a brain code with a saved sample picture carries it along.
        val bundledNames = bundled.map { it.code.lowercase() }.toSet()
        val brain = BrainMemory.codes(context)
            .filter { it.code.lowercase() !in bundledNames }
            .map { code ->
                if (BrainSamples.has(context, code.code)) {
                    code.copy(sampleFile = BrainSamples.file(context, code.code).absolutePath)
                } else {
                    code
                }
            }
        bundled + brain
    }

    /** Categories in first-appearance order. */
    fun categories(codes: List<PromptCode>): List<String> = codes.map { it.category }.distinct()

    /** Newest stamped release in the data, e.g. "2.4.0" — null when nothing is stamped. */
    fun latestAddedVersion(codes: List<PromptCode>): String? =
        codes.mapNotNull { it.addedIn }.maxWithOrNull(
            compareBy(
                { it.split('.').getOrNull(0)?.toIntOrNull() ?: 0 },
                { it.split('.').getOrNull(1)?.toIntOrNull() ?: 0 },
                { it.split('.').getOrNull(2)?.toIntOrNull() ?: 0 }
            )
        )

    /** True when the code is from the newest stamped batch — the "new" ones. */
    fun isNew(code: PromptCode, latest: String?): Boolean =
        latest != null && code.addedIn == latest
}
