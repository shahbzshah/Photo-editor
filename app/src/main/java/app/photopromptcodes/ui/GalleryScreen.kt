package app.photopromptcodes.ui

import android.app.Application
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import app.photopromptcodes.brain.BrainCodeRecord
import app.photopromptcodes.brain.BrainMemory
import app.photopromptcodes.brain.BrainClient
import app.photopromptcodes.brain.BrainSamples
import app.photopromptcodes.brain.BrainScheduler
import app.photopromptcodes.data.CodeRepository
import app.photopromptcodes.data.PromptCode
import coil.compose.AsyncImage
import app.photopromptcodes.ui.theme.Amber
import app.photopromptcodes.ui.theme.Mono
import app.photopromptcodes.ui.theme.NearBlack
import app.photopromptcodes.ui.theme.Paper
import app.photopromptcodes.ui.theme.PaperDim
import app.photopromptcodes.ui.theme.SurfaceDark
import app.photopromptcodes.ui.theme.SurfaceRaised
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** What the brain is doing right now, for the Brain card. */
sealed interface BrainState {
    data object Idle : BrainState
    data object Thinking : BrainState
    data class Done(val added: Int) : BrainState
    data class Failed(val reason: String) : BrainState
}

class GalleryViewModel(app: Application) : AndroidViewModel(app) {
    var codes by mutableStateOf<List<PromptCode>>(emptyList())
        private set
    var query by mutableStateOf("")
        private set
    var category by mutableStateOf<String?>(null)
        private set
    var recentCodes by mutableStateOf<List<PromptCode>>(emptyList())
        private set
    var promptOfTheDay by mutableStateOf<PromptCode?>(null)
        private set

    val categories: List<String> get() = CodeRepository.categories(codes)

    /** Release of the newest batch, e.g. "2.4.0". */
    val latestAddedVersion: String? get() = CodeRepository.latestAddedVersion(codes)

    /** The newest batch — shown in a "NEW IN …" section at the top. */
    val newCodes: List<PromptCode>
        get() = latestAddedVersion?.let { v -> codes.filter { it.addedIn == v } } ?: emptyList()

    val filtered: List<PromptCode>
        get() {
            val q = query.trim().lowercase()
            return codes.filter { c ->
                (category == null || c.category == category) &&
                    (q.isEmpty() ||
                        c.code.lowercase().contains(q) ||
                        c.description.lowercase().contains(q) ||
                        c.category.lowercase().contains(q))
            }
        }

    // The first load. The brain waits for it — running on an empty list
    // once let duplicates through and labelled everything Viral.
    private val loadJob: Job

    init {
        loadJob = viewModelScope.launch {
            codes = CodeRepository.load(getApplication())
            refreshRecent()
            // Deterministic daily pick: day-of-year rotates through all codes
            if (codes.isNotEmpty()) {
                val dayOfYear = java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_YEAR)
                promptOfTheDay = codes[dayOfYear % codes.size]
            }
            fetchMissingSamples()
        }
    }

    fun refreshRecent() {
        val recent = app.photopromptcodes.data.RecentCodes.get(getApplication())
        val byCode = codes.associateBy { it.code }
        recentCodes = recent.mapNotNull { byCode[it] }
    }

    var viewMode by mutableStateOf(
        getApplication<Application>().getSharedPreferences("ppc_prefs", android.content.Context.MODE_PRIVATE)
            .getString("gallery_view_mode", "list") ?: "list"
    )
        private set

    fun toggleViewMode() {
        viewMode = if (viewMode == "list") "grid" else "list"
        getApplication<Application>().getSharedPreferences("ppc_prefs", android.content.Context.MODE_PRIVATE)
            .edit().putString("gallery_view_mode", viewMode).apply()
    }

    fun updateQuery(q: String) { query = q }
    fun updateCategory(c: String?) { category = c }

    // --- The brain ---

    var brainState by mutableStateOf<BrainState>(BrainState.Idle)
        private set

    /** Codes the brain created, newest first. */
    val brainCodes: List<PromptCode> get() = codes.filter { it.source == "brain" }

    /**
     * The weekly self-update: if the brain hasn't gone looking for fresh
     * prompts in 7 days, it goes now — by itself, no tap needed. A failed
     * attempt waits a day before the next automatic try.
     */
    fun maybeAutoResearch() {
        if (brainState is BrainState.Thinking) return
        val app = getApplication<Application>()
        val memory = BrainMemory.load(app)
        val now = System.currentTimeMillis()
        val weekMs = 7L * 24 * 60 * 60 * 1000
        val dayMs = 24L * 60 * 60 * 1000
        if (now - memory.lastResearchAt > weekMs && now - memory.lastAttemptAt > dayMs) {
            research()
        }
    }

    fun researchNow() {
        if (brainState is BrainState.Thinking) return
        research()
    }

    private fun research() {
        val app = getApplication<Application>()
        brainState = BrainState.Thinking
        viewModelScope.launch {
            loadJob.join()
            if (codes.isEmpty()) {
                brainState = BrainState.Failed("Still loading — try again in a moment")
                return@launch
            }
            val memory = BrainMemory.load(app)
            val now = System.currentTimeMillis()
            when (val result = BrainClient.researchNewCodes(
                existing = codes,
                categories = categories,
                alreadyTried = memory.triedIdeas
            )) {
                is BrainClient.Result.Ok -> {
                    val fresh = result.value.filter { rec ->
                        memory.codes.none { it.code == rec.code }
                    }
                    BrainMemory.save(
                        app, memory.copy(
                            lastResearchAt = now,
                            lastAttemptAt = now,
                            codes = memory.codes + fresh,
                            triedIdeas = (memory.triedIdeas + fresh.map { it.code })
                                .takeLast(200)
                        )
                    )
                    codes = CodeRepository.load(app)
                    refreshRecent()
                    brainState = BrainState.Done(fresh.size)
                    fetchMissingSamples()
                }
                is BrainClient.Result.Failed -> {
                    BrainMemory.save(app, memory.copy(lastAttemptAt = now))
                    brainState = BrainState.Failed(result.reason)
                }
            }
        }
    }

    /** Turns the user's idea into a finished code via the brain. */
    suspend fun writePrompt(idea: String): BrainClient.Result<BrainCodeRecord> {
        loadJob.join()
        return BrainClient.writePrompt(idea, codes, categories)
    }

    private var fetchingSamples = false

    /**
     * Fills in sample pictures for brain codes that don't have one yet,
     * one at a time while the app is open — and hands the same work to
     * the background job, so closing the app doesn't stop it. Nobody
     * sits waiting for tiles to fill; the pictures arrive by
     * themselves and are simply there next time. A failure stops this
     * round — the picture providers may be cooling down — and the
     * background job retries later with backoff.
     */
    private fun fetchMissingSamples() {
        if (fetchingSamples) return
        val missing = brainCodes.filter { it.sampleFile == null }
        if (missing.isEmpty()) return
        BrainScheduler.kickIfNeeded(getApplication())
        fetchingSamples = true
        viewModelScope.launch {
            try {
                val app = getApplication<Application>()
                for (code in missing) {
                    when (val result = BrainClient.fetchSample(code.prompt)) {
                        is BrainClient.Result.Ok -> {
                            if (BrainSamples.save(app, code.code, result.value)) {
                                codes = CodeRepository.load(app)
                            }
                        }
                        is BrainClient.Result.Failed -> break
                    }
                }
            } finally {
                fetchingSamples = false
            }
        }
    }

    /** Keeps a brain-written code in memory so it joins the gallery. */
    fun saveBrainCode(record: BrainCodeRecord) {
        val app = getApplication<Application>()
        viewModelScope.launch {
            val memory = BrainMemory.load(app)
            if (memory.codes.none { it.code == record.code }) {
                BrainMemory.save(app, memory.copy(codes = memory.codes + record))
                codes = CodeRepository.load(app)
                fetchMissingSamples()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GalleryScreen(
    onOpenCode: (String) -> Unit,
    onCustomPrompt: (String, Uri) -> Unit,
    vm: GalleryViewModel = viewModel()
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    // Refresh recent codes whenever the screen resumes (e.g. after a run)
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                vm.refreshRecent()
                vm.maybeAutoResearch()
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    var showCustomDialog by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    var customText by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf("") }
    var showBrainDialog by remember { mutableStateOf(false) }
    var pendingCustomText by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<String?>(null) }

    val pickVisual = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        val text = pendingCustomText
        if (uri != null && text != null) onCustomPrompt(text, uri)
        pendingCustomText = null
    }
    val takePictureUri = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<Uri?>(null) }
    val takePicture = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.TakePicture()
    ) { success ->
        val text = pendingCustomText
        val uri = takePictureUri.value
        if (success && uri != null && text != null) onCustomPrompt(text, uri)
        pendingCustomText = null
    }

    fun launchCustomPhoto(text: String, useCamera: Boolean) {
        pendingCustomText = text
        showCustomDialog = false
        if (useCamera) {
            // Same guard as CodeDetailScreen: some tablets have no
            // camera app, and an unguarded launch crashes.
            if (!hasCameraApp(context)) {
                android.widget.Toast.makeText(
                    context,
                    "No camera app on this device — choose from your gallery instead.",
                    android.widget.Toast.LENGTH_LONG
                ).show()
                pickVisual.launch(
                    androidx.activity.result.PickVisualMediaRequest(
                        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly
                    )
                )
                return
            }
            val file = java.io.File(context.cacheDir, "shared/camera_${System.currentTimeMillis()}.jpg")
            file.parentFile?.mkdirs()
            val uri = androidx.core.content.FileProvider.getUriForFile(
                context, "app.photopromptcodes.fileprovider", file
            )
            takePictureUri.value = uri
            try {
                takePicture.launch(uri)
            } catch (_: android.content.ActivityNotFoundException) {
                android.widget.Toast.makeText(
                    context,
                    "No camera app on this device — choose from your gallery instead.",
                    android.widget.Toast.LENGTH_LONG
                ).show()
                pickVisual.launch(
                    androidx.activity.result.PickVisualMediaRequest(
                        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly
                    )
                )
            }
        } else {
            pickVisual.launch(
                androidx.activity.result.PickVisualMediaRequest(
                    androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly
                )
            )
        }
    }

    if (showCustomDialog) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showCustomDialog = false },
            title = { Text("Custom edit") },
            text = {
                Column {
                    androidx.compose.material3.OutlinedTextField(
                        value = customText,
                        onValueChange = { customText = it },
                        placeholder = { Text("Describe the edit — e.g. make the sky dramatic and add film grain", color = PaperDim) },
                        minLines = 3,
                        modifier = Modifier.fillMaxWidth(),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Paper,
                            unfocusedTextColor = Paper,
                            focusedBorderColor = Amber
                        )
                    )
                    if (customText.isBlank()) {
                        Text(
                            "Type your edit first — then pick Gallery or Camera.",
                            color = PaperDim,
                            style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                }
            },
            confirmButton = {
                val hasText = customText.isNotBlank()
                Row {
                    androidx.compose.material3.TextButton(
                        onClick = { launchCustomPhoto(customText, useCamera = false) },
                        enabled = hasText
                    ) { Text("Gallery", color = if (hasText) Amber else PaperDim) }
                    androidx.compose.material3.TextButton(
                        onClick = { launchCustomPhoto(customText, useCamera = true) },
                        enabled = hasText
                    ) { Text("Camera", color = if (hasText) Amber else PaperDim) }
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { showCustomDialog = false }) {
                    Text("Cancel", color = PaperDim)
                }
            },
            containerColor = SurfaceDark
        )
    }

    if (showBrainDialog) {
        BrainWriteDialog(
            onDismiss = { showBrainDialog = false },
            onWrite = { idea -> vm.writePrompt(idea) },
            onSave = { record ->
                vm.saveBrainCode(record)
                showBrainDialog = false
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        "Photo Prompt Codes",
                        fontFamily = Mono,
                        fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.titleMedium
                    )
                },
                actions = {
                    TextButton(onClick = { vm.toggleViewMode() }) {
                        Text(
                            if (vm.viewMode == "list") "Grid" else "List",
                            color = Amber,
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = NearBlack)
            )
        },
        containerColor = NearBlack
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            OutlinedTextField(
                value = vm.query,
                onValueChange = vm::updateQuery,
                placeholder = { Text("Search effects, moods, lenses...", color = PaperDim) },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null, tint = PaperDim) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = Paper,
                    unfocusedTextColor = Paper,
                    focusedBorderColor = Amber,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outline
                )
            )
            LazyRow(
                contentPadding = PaddingValues(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(bottom = 6.dp)
            ) {
                item {
                    FilterChip(
                        selected = vm.category == null,
                        onClick = { vm.updateCategory(null) },
                        label = { Text("All", style = MaterialTheme.typography.labelMedium) },
                        colors = chipColors(vm.category == null)
                    )
                }
                items(vm.categories) { cat ->
                    FilterChip(
                        selected = vm.category == cat,
                        onClick = { vm.updateCategory(if (vm.category == cat) null else cat) },
                        label = { Text(cat, style = MaterialTheme.typography.labelMedium) },
                        colors = chipColors(vm.category == cat)
                    )
                }
            }
            if (vm.recentCodes.isNotEmpty() && vm.query.isBlank() && vm.category == null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "RECENT",
                        style = MaterialTheme.typography.labelSmall,
                        color = PaperDim,
                        modifier = Modifier.padding(end = 8.dp)
                    )
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        items(vm.recentCodes.take(5), key = { it.code }) { code ->
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(SurfaceRaised)
                                    .clickable { onOpenCode(code.code) }
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(Amber)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = code.code,
                                    fontFamily = Mono,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Amber,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }
            if (vm.viewMode == "grid") {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    if (vm.query.isBlank() && vm.category == null) {
                        item(span = { GridItemSpan(2) }, key = "brain-card") {
                            BrainCard(
                                state = vm.brainState,
                                brainCount = vm.brainCodes.size,
                                onFindNew = { vm.researchNow() },
                                onWriteMine = { showBrainDialog = true }
                            )
                        }
                    }
                    if (vm.brainCodes.isNotEmpty() && vm.query.isBlank() && vm.category == null) {
                        item(span = { GridItemSpan(2) }, key = "brain-header") {
                            Text(
                                "FROM THE BRAIN",
                                style = MaterialTheme.typography.labelSmall,
                                color = Amber,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        items(vm.brainCodes.take(12), key = { "brain:" + it.code }) { code ->
                            GridCodeCard(code = code, onClick = { onOpenCode(code.code) })
                        }
                    }
                    if (vm.newCodes.isNotEmpty() && vm.query.isBlank() && vm.category == null) {
                        item(span = { GridItemSpan(2) }) {
                            Text(
                                "NEW IN ${vm.latestAddedVersion}",
                                style = MaterialTheme.typography.labelSmall,
                                color = Amber,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        items(vm.newCodes, key = { "new:" + it.code }) { code ->
                            GridCodeCard(code = code, isNew = true, onClick = { onOpenCode(code.code) })
                        }
                        item(span = { GridItemSpan(2) }) {
                            Text(
                                "ALL CODES",
                                style = MaterialTheme.typography.labelSmall,
                                color = PaperDim,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(top = 8.dp)
                            )
                        }
                    }
                    items(vm.filtered, key = { it.code }) { code ->
                        GridCodeCard(
                            code = code,
                            isNew = CodeRepository.isNew(code, vm.latestAddedVersion),
                            onClick = { onOpenCode(code.code) }
                        )
                    }
                    item { Spacer(Modifier.height(16.dp)) }
                }
            } else {
            LazyColumn(
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                // Brain-made codes first: the app's own creations, labelled BRAIN.
                if (vm.brainCodes.isNotEmpty() && vm.query.isBlank() && vm.category == null) {
                    item(key = "brain-header") {
                        Text(
                            "FROM THE BRAIN",
                            style = MaterialTheme.typography.labelSmall,
                            color = Amber,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    items(vm.brainCodes.take(12), key = { "brain:" + it.code }) { code ->
                        CodeCard(code = code, onClick = { onOpenCode(code.code) })
                    }
                }
                // Newest batch first: its own section at the top, each card labelled NEW.
                if (vm.newCodes.isNotEmpty() && vm.query.isBlank() && vm.category == null) {
                    item {
                        Text(
                            "NEW IN ${vm.latestAddedVersion}",
                            style = MaterialTheme.typography.labelSmall,
                            color = Amber,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    items(vm.newCodes, key = { "new:" + it.code }) { code ->
                        CodeCard(code = code, isNew = true, onClick = { onOpenCode(code.code) })
                    }
                }
                vm.promptOfTheDay?.let { potd ->
                    if (vm.query.isBlank() && vm.category == null) {
                        item {
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onOpenCode(potd.code) },
                                shape = RoundedCornerShape(12.dp),
                                colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                                border = BorderStroke(1.dp, Amber)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    AsyncImage(
                                        model = potd.sampleModel,
                                        contentDescription = "Prompt of the day",
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .size(44.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                    )
                                    Spacer(Modifier.width(12.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            "PROMPT OF THE DAY",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Amber
                                        )
                                        Spacer(Modifier.height(2.dp))
                                        Text(
                                            text = potd.code,
                                            fontFamily = Mono,
                                            fontWeight = FontWeight.Bold,
                                            color = Paper,
                                            style = MaterialTheme.typography.titleMedium
                                        )
                                        Text(
                                            text = potd.description,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = PaperDim,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (vm.query.isBlank() && vm.category == null) {
                    item(key = "brain-card") {
                        BrainCard(
                            state = vm.brainState,
                            brainCount = vm.brainCodes.size,
                            onFindNew = { vm.researchNow() },
                            onWriteMine = { showBrainDialog = true }
                        )
                    }
                }
                item {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showCustomDialog = true },
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Filled.Edit,
                                contentDescription = null,
                                tint = Amber,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Custom edit",
                                    fontWeight = FontWeight.SemiBold,
                                    color = Amber,
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = "Describe any edit in your own words",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = PaperDim
                                )
                            }
                        }
                    }
                }
                items(vm.filtered, key = { it.code }) { code ->
                    CodeCard(
                        code = code,
                        isNew = CodeRepository.isNew(code, vm.latestAddedVersion),
                        onClick = { onOpenCode(code.code) }
                    )
                }
                item { Spacer(Modifier.height(16.dp)) }
            }
            } // end list mode
        }
    }
}

@Composable
fun BrainBadge() {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(SurfaceRaised)
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        Text(
            "BRAIN",
            color = Amber,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold
        )
    }
}

/**
 * Stand-in artwork for brain-made codes: they have no sample photo yet,
 * so the tile says so plainly instead of showing a blank or a fake photo.
 */
@Composable
fun BrainTile(code: PromptCode, compact: Boolean, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.background(SurfaceRaised),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = if (compact) code.code.removePrefix("/").take(2).uppercase() else code.code,
                fontFamily = Mono,
                fontWeight = FontWeight.Bold,
                color = Amber,
                style = if (compact) MaterialTheme.typography.titleMedium
                else MaterialTheme.typography.titleLarge,
                maxLines = 1
            )
            if (!compact) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "MADE BY THE BRAIN",
                    style = MaterialTheme.typography.labelSmall,
                    color = PaperDim
                )
            }
        }
    }
}

@Composable
private fun BrainCard(
    state: BrainState,
    brainCount: Int,
    onFindNew: () -> Unit,
    onWriteMine: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
        border = BorderStroke(1.dp, Amber)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "The Brain",
                    fontWeight = FontWeight.SemiBold,
                    color = Amber,
                    style = MaterialTheme.typography.titleMedium
                )
                if (brainCount > 0) {
                    Spacer(Modifier.width(8.dp))
                    BrainBadge()
                }
            }
            Spacer(Modifier.height(2.dp))
            when {
                state is BrainState.Thinking -> Row(
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CircularProgressIndicator(
                        color = Amber,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "Waking the brain… this can take a minute",
                        style = MaterialTheme.typography.bodySmall,
                        color = PaperDim
                    )
                }
                state is BrainState.Done -> Text(
                    if (state.added == 1) "Added 1 new prompt — it's at the top."
                    else "Added ${state.added} new prompts — they're at the top.",
                    style = MaterialTheme.typography.bodySmall,
                    color = PaperDim
                )
                state is BrainState.Failed -> Text(
                    state.reason,
                    style = MaterialTheme.typography.bodySmall,
                    color = PaperDim
                )
                else -> Text(
                    if (brainCount > 0)
                        "It has made $brainCount " +
                            (if (brainCount == 1) "prompt" else "prompts") +
                            " so far, and looks for fresh ones every week by itself."
                    else
                        "It looks for fresh prompts every week by itself — or ask it now.",
                    style = MaterialTheme.typography.bodySmall,
                    color = PaperDim
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = onFindNew,
                    enabled = state !is BrainState.Thinking,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Amber,
                        contentColor = NearBlack,
                        disabledContainerColor = SurfaceRaised,
                        disabledContentColor = PaperDim
                    ),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Find new prompts", fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(
                    onClick = onWriteMine,
                    enabled = state !is BrainState.Thinking,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Write my prompt", color = Amber)
                }
            }
        }
    }
}

@Composable
private fun BrainWriteDialog(
    onDismiss: () -> Unit,
    onWrite: suspend (String) -> BrainClient.Result<BrainCodeRecord>,
    onSave: (BrainCodeRecord) -> Unit
) {
    var idea by remember { mutableStateOf("") }
    var thinking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<BrainCodeRecord?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Write my prompt") },
        text = {
            Column {
                val record = result
                if (record == null) {
                    OutlinedTextField(
                        value = idea,
                        onValueChange = { idea = it },
                        placeholder = {
                            Text(
                                "Your idea — e.g. turn my photo into a vintage train poster",
                                color = PaperDim
                            )
                        },
                        minLines = 3,
                        enabled = !thinking,
                        modifier = Modifier.fillMaxWidth(),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Paper,
                            unfocusedTextColor = Paper,
                            focusedBorderColor = Amber
                        )
                    )
                    if (thinking) {
                        Spacer(Modifier.height(10.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(
                                color = Amber,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "The brain is writing…",
                                style = MaterialTheme.typography.bodySmall,
                                color = PaperDim
                            )
                        }
                    }
                    error?.let {
                        Spacer(Modifier.height(8.dp))
                        Text(it, style = MaterialTheme.typography.bodySmall, color = PaperDim)
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            record.code,
                            fontFamily = Mono,
                            fontWeight = FontWeight.Bold,
                            color = Amber,
                            style = MaterialTheme.typography.titleMedium
                        )
                        Spacer(Modifier.width(8.dp))
                        BrainBadge()
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        record.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = PaperDim
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(record.prompt, style = MaterialTheme.typography.bodySmall, color = Paper)
                }
            }
        },
        confirmButton = {
            val record = result
            if (record == null) {
                TextButton(
                    onClick = {
                        thinking = true
                        error = null
                        scope.launch {
                            when (val r = onWrite(idea.trim())) {
                                is BrainClient.Result.Ok -> result = r.value
                                is BrainClient.Result.Failed -> error = r.reason
                            }
                            thinking = false
                        }
                    },
                    enabled = idea.isNotBlank() && !thinking
                ) {
                    Text(
                        "Write it",
                        color = if (idea.isNotBlank() && !thinking) Amber else PaperDim
                    )
                }
            } else {
                Row {
                    TextButton(onClick = {
                        clipboard.setText(AnnotatedString(record.prompt))
                    }) { Text("Copy prompt", color = Amber) }
                    TextButton(onClick = { onSave(record) }) {
                        Text("Save to my codes", color = Amber)
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Close", color = PaperDim) }
        },
        containerColor = SurfaceDark
    )
}

@Composable
private fun NewBadge() {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(Amber)
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        Text(
            "NEW",
            color = NearBlack,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun GridCodeCard(code: PromptCode, isNew: Boolean = false, onClick: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        // Uniform 4:5 thumb with the code overlaid on a bottom fade: no
        // text block below, so every row is exactly even — no dead space.
        Box {
            if (code.source == "brain" && code.sampleFile == null) {
                BrainTile(
                    code = code,
                    compact = false,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(4f / 5f)
                )
            } else {
                AsyncImage(
                    model = code.sampleModel,
                    contentDescription = "Sample: ${code.code}",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(4f / 5f)
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Transparent,
                                Color.Black.copy(alpha = 0.78f)
                            )
                        )
                    )
            )
            if (isNew || code.source == "brain") {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                ) {
                    if (code.source == "brain") BrainBadge() else NewBadge()
                }
            }
            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(8.dp)
            ) {
                Text(
                    text = code.category.uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    color = Paper,
                    maxLines = 1
                )
                Text(
                    text = code.code,
                    fontFamily = Mono,
                    fontWeight = FontWeight.SemiBold,
                    color = Amber,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun chipColors(selected: Boolean) = FilterChipDefaults.filterChipColors(
    selectedContainerColor = Amber,
    selectedLabelColor = NearBlack,
    containerColor = SurfaceDark,
    labelColor = PaperDim
)

@Composable
private fun CodeCard(code: PromptCode, isNew: Boolean = false, onClick: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Sample thumbnail — brain codes have no photo yet, so a tile.
            if (code.source == "brain" && code.sampleFile == null) {
                BrainTile(
                    code = code,
                    compact = true,
                    modifier = Modifier
                        .size(52.dp)
                        .clip(RoundedCornerShape(8.dp))
                )
            } else {
                AsyncImage(
                    model = code.sampleModel,
                    contentDescription = "Sample: ${code.code}",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(52.dp)
                        .clip(RoundedCornerShape(8.dp))
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = code.code,
                        fontFamily = Mono,
                        fontWeight = FontWeight.SemiBold,
                        color = Amber,
                        style = MaterialTheme.typography.bodyMedium
                    )
                    if (isNew) {
                        Spacer(Modifier.width(6.dp))
                        NewBadge()
                    }
                    if (code.source == "brain") {
                        Spacer(Modifier.width(6.dp))
                        BrainBadge()
                    }
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    text = code.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = PaperDim,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = code.category.uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    color = PaperDim
                )
            }
            Icon(
                Icons.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = PaperDim,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}
