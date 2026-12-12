package app.photopromptcodes.brain

import android.content.Context
import app.photopromptcodes.data.PromptCode
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** One code the brain created, as kept in its memory. */
@Serializable
data class BrainCodeRecord(
    val code: String,
    val category: String,
    val description: String,
    val prompt: String,
    val createdAt: Long
) {
    fun toPromptCode() = PromptCode(
        code = code,
        category = category,
        description = description,
        prompt = prompt,
        addedIn = null,
        source = "brain"
    )
}

/**
 * The brain's memory, kept in the app's private files so it survives
 * restarts and updates: the codes it has created, when it last went
 * looking for new ones, and the ideas it already tried (so it never
 * repeats itself).
 */
@Serializable
data class BrainMemoryData(
    val lastResearchAt: Long = 0L,
    val lastAttemptAt: Long = 0L,
    val codes: List<BrainCodeRecord> = emptyList(),
    val triedIdeas: List<String> = emptyList()
)

object BrainMemory {
    private const val FILE = "brain_memory.json"
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    fun load(context: Context): BrainMemoryData {
        val f = File(context.filesDir, FILE)
        if (!f.exists()) return BrainMemoryData()
        return try {
            json.decodeFromString(BrainMemoryData.serializer(), f.readText())
        } catch (e: Exception) {
            BrainMemoryData()
        }
    }

    fun save(context: Context, data: BrainMemoryData) {
        File(context.filesDir, FILE)
            .writeText(json.encodeToString(BrainMemoryData.serializer(), data))
    }

    /** Brain codes as gallery codes, newest first. */
    fun codes(context: Context): List<PromptCode> =
        load(context).codes
            .sortedByDescending { it.createdAt }
            .map { it.toPromptCode() }
}
