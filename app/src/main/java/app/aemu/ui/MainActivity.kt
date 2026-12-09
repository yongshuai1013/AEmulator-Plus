/* Modified for AEmulator Sunset through 2026-10-02: catalog, experimental
 * unlock, active-guest Open and temporary long-press LPM boot.
 * Modified for AEmulator Plus, 2026-11-01: press-and-hold reordering and folders in the library. GPL-3.0; see NOTICE.md. */
package app.aemu.ui

import app.aemu.core.userMessageOrNull
import app.aemu.core.ImportWarnings
import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ListItem
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.ui.semantics.Role
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import app.aemu.importer.PartitionChooser
import app.aemu.importer.PartitionPrompt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import app.aemu.BuildConfig
import app.aemu.update.AppUpdateManager
import app.aemu.update.ReleaseInfo
import app.aemu.update.UpdateState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.aemu.core.GuestImage
import app.aemu.AppPrefs
import app.aemu.R
import androidx.compose.ui.res.stringResource
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.List
import android.content.Context
import androidx.compose.foundation.border
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback

const val ACTION_BOOT = "app.aemu.BOOT"

/** Intent extras: path of a file to import right away (the catalog download), and whether to delete it afterwards. */
const val EXTRA_IMPORT = "import"
const val EXTRA_IMPORT_DELETE = "import_delete"

class MainActivity : ComponentActivity() {
    private val model: LibraryModel by viewModels()

    /** Language this activity was created with: a change means its string resources are stale and need context recreation. */
    private var style = ""
    private fun styleOf(c: Context) = app.aemu.AppPrefs.language(c)

    override fun attachBaseContext(base: Context) {
        style = styleOf(base)
        super.attachBaseContext(app.aemu.AppPrefs.wrap(base))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        askPermissions()
        handleView(intent)
        // Back in the library with machines running sends the app to the background instead of closing the window
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (app.aemu.core.TabRegistry.live(applicationContext).isNotEmpty()) moveTaskToBack(true)
                else { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
            }
        })
        setContent { AemuTheme { HomeWithTabs(model) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleView(intent)
        if (styleOf(applicationContext) != style) recreate()
    }

    override fun onResume() {
        super.onResume()
        if (styleOf(applicationContext) != style) { recreate(); return }
        model.refresh()
    }

    private fun handleView(i: Intent?) {
        if (i?.action == Intent.ACTION_VIEW) {
            val u = i.data
            if (u != null) {
                model.import(u)
            } else {
                val p = i.getStringExtra("path") ?: i.getStringExtra("file")
                if (p != null) model.import(android.net.Uri.fromFile(java.io.File(p)))
            }
        }
        val importPath = i?.getStringExtra(EXTRA_IMPORT)
        if (importPath != null) {
            val delete = i.getBooleanExtra(EXTRA_IMPORT_DELETE, false)
            // consumed: a recreated activity (rotation, language change) must not start the same import again
            i.removeExtra(EXTRA_IMPORT)
            i.removeExtra(EXTRA_IMPORT_DELETE)
            model.import(android.net.Uri.fromFile(java.io.File(importPath)), delete)
        }
        // ярлыки и автоматизация: am start -a app.aemu.BOOT --es id <образ>
        if (i?.action == ACTION_BOOT) i.getStringExtra("id")?.let { VmActivity.start(this, it, i.getBooleanExtra("recovery", false)) }
    }

    private fun askPermissions() {
        val want = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33) want += Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT <= 32) want += Manifest.permission.WRITE_EXTERNAL_STORAGE
        val need = want.filter { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1)
    }
}

/** The library with the tab bar above it (the bar is only there while a machine is open). */
@Composable
private fun HomeWithTabs(model: LibraryModel) {
    val tabs by rememberVmTabs()
    val bar = tabs.isNotEmpty()
    Column(Modifier.fillMaxSize()) {
        if (bar) VmTabStrip(tabs = tabs, current = null, topInset = true)
        Box(Modifier.weight(1f).fillMaxWidth()
            .then(if (bar) Modifier.consumeWindowInsets(WindowInsets.statusBars) else Modifier)) { Library(model) }
    }
}

@Composable
fun Library(model: LibraryModel) {
    val images by model.images.collectAsState()
    val imp by model.import.collectAsState()
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var activeVmIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                activeVmIds = withContext(Dispatchers.IO) { app.aemu.core.VmSlots.snapshot(ctx).ids }
                delay(1000)
            }
        }
    }
    // built-in browser by default: sorting by date / size, and several files (system + boot, ...) become one machine
    val pick = rememberFilePicker(multiple = true) { uris -> if (uris.isNotEmpty()) model.import(uris) }
    var settingsFor by remember { mutableStateOf<GuestImage?>(null) }
    var deleteFor by remember { mutableStateOf<GuestImage?>(null) }
    var resetFor by remember { mutableStateOf<GuestImage?>(null) }
    var renameFor by remember { mutableStateOf<GuestImage?>(null) }
    var help by remember { mutableStateOf(false) }
    var addMenu by remember { mutableStateOf(false) }
    var library by remember { mutableStateOf(false) }
    var containerFrom by remember { mutableStateOf<GuestImage?>(null) }
    // 3D library is an opt-in app setting; re-read it when returning from Settings
    var view3d by remember { mutableStateOf(AppPrefs.library3d(ctx)) }
    // new grid home (default) or the classic list; also re-read on return from Settings
    var newHome by remember { mutableStateOf(AppPrefs.newHome(ctx)) }
    DisposableEffect(lifecycleOwner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) { view3d = AppPrefs.library3d(ctx); newHome = AppPrefs.newHome(ctx) }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    // the user's arrangement of the library (order + folders), used by the classic list and the grid; 3D ignores it
    val arranger = remember { LibraryArranger(ctx) }
    arranger.images = images
    arranger.systemsFirst = !newHome
    val drag = remember { LibraryDragState() }
    val dragKey = drag.key
    val rows = arranger.rows(collapse = if (dragKey != null && arranger.layout().isFolder(dragKey)) dragKey else null)
    val haptic = LocalHapticFeedback.current
    val folderEdge = MaterialTheme.colorScheme.secondary.copy(alpha = 0.55f)
    var moveFor by remember { mutableStateOf<GuestImage?>(null) }
    var newFolderOpen by remember { mutableStateOf(false) }
    var newFolderRom by remember { mutableStateOf<String?>(null) }
    var renameFolderId by remember { mutableStateOf<String?>(null) }
    fun openNewFolder(rom: String? = null) { newFolderRom = rom; newFolderOpen = true }
    fun toggleFolder(id: String) {
        val l = arranger.layout()
        val f = l.folders[id] ?: return
        arranger.update(l.setOpen(id, !f.open)); arranger.commit()
    }
    fun deleteFolder(id: String) { arranger.update(arranger.layout().deleteFolder(id)); arranger.commit() }

    val scope = rememberCoroutineScope()
    var updateState by remember { mutableStateOf<UpdateState>(UpdateState.Idle) }
    var downloadJob by remember { mutableStateOf<Job?>(null) }

    LaunchedEffect(Unit) {
        if (app.aemu.AppPrefs.autoCheckUpdates(ctx)) {
            val now = System.currentTimeMillis()
            if (now - app.aemu.AppPrefs.lastUpdateCheck(ctx) > 3600_000L) {
                app.aemu.AppPrefs.setLastUpdateCheck(ctx, now)
                val res = AppUpdateManager.checkLatestRelease()
                res.getOrNull()?.let { rel ->
                    if (AppUpdateManager.isNewerVersion(rel.versionName, BuildConfig.VERSION_NAME)) {
                        updateState = UpdateState.Available(rel)
                    }
                }
            }
        }
    }

    fun startDownload(rel: ReleaseInfo) {
        updateState = UpdateState.Downloading(rel, 0f, 0L, rel.sizeBytes)
        downloadJob = scope.launch {
            try {
                val file = AppUpdateManager.downloadApk(ctx, rel) { progress, downloaded, total ->
                    updateState = UpdateState.Downloading(rel, progress, downloaded, total)
                }
                updateState = UpdateState.ReadyToInstall(rel, file)
                AppUpdateManager.installApk(ctx, file)
            } catch (e: Exception) {
                if (e !is kotlinx.coroutines.CancellationException) {
                    updateState = UpdateState.Error(e.userMessageOrNull(ctx) ?: ctx.getString(R.string.update_download_failed_generic))
                }
            }
        }
    }

    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            LargeFlexibleTopAppBar(
                title = { SunsetTitle() },
                actions = {
                    IconButton(onClick = { ctx.startActivity(Intent(ctx, RomCatalogActivity::class.java)) }) {
                        Icon(Icons.Rounded.List, stringResource(R.string.catalog_title))
                    }
                    IconButton(onClick = { help = true }) { Icon(Icons.Rounded.Info, stringResource(R.string.help)) }
                    IconButton(onClick = { ctx.startActivity(Intent(ctx, AppSettingsActivity::class.java)) }) { Icon(Icons.Rounded.Settings, stringResource(R.string.settings)) } },
                scrollBehavior = scroll,
            )
        },
        floatingActionButton = {
            if (newHome) HomeFab(expanded = addMenu, onToggle = { addMenu = it },
                onImport = { pick.launch(arrayOf("*/*")) },
                onCatalog = { ctx.startActivity(Intent(ctx, RomCatalogActivity::class.java)) },
                onLibrary = { library = true }, onNewFolder = { openNewFolder() })
            else ExtendedFloatingActionButton(
                onClick = { if (images.isEmpty()) pick.launch(arrayOf("*/*")) else addMenu = true },
                icon = { Icon(Icons.Rounded.Add, null) },
                text = { Text(stringResource(R.string.add_firmware)) },
                expanded = images.isEmpty() || !scroll.state.collapsedFraction.let { it > 0.5f },
            )
        },
    ) { pad ->
        if (newHome) {
            val full: androidx.compose.foundation.lazy.grid.LazyGridItemSpanScope.() -> androidx.compose.foundation.lazy.grid.GridItemSpan =
                { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }
            val gridState = rememberLazyGridState()
            val controller = remember(gridState, arranger, drag) { LibraryDragController(drag, gridState.dragHost(), arranger) }
            LibraryDragAutoScroll(controller)
            androidx.compose.foundation.lazy.grid.LazyVerticalGrid(
                state = gridState,
                columns = androidx.compose.foundation.lazy.grid.GridCells.Adaptive(148.dp),
                modifier = Modifier.fillMaxSize().padding(pad)
                    .libraryDragGesture(controller) { haptic.performHapticFeedback(HapticFeedbackType.LongPress) },
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 120.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(span = full) { StorageAccessCard() }
                item(span = full) {
                    AnimatedVisibility(imp.active || imp.error != null || imp.done != null) {
                        ImportCard(imp, onCancel = model::cancelImport, onDismiss = model::dismissImport)
                    }
                }
                if (images.isEmpty() && !imp.active) item(span = full) { EmptyState(onHelp = { help = true }) }
                items(rows.size, key = { rows[it].key },
                    span = { i -> if (rows[i] is FolderRow) GridItemSpan(maxLineSpan) else GridItemSpan(1) }) { i ->
                    when (val row = rows[i]) {
                        is FolderRow -> FolderHeader(
                            row.folder,
                            hovered = drag.hoverFolder == row.id,
                            modifier = (if (drag.key == row.id) Modifier else Modifier.animateItem())
                                .libraryDragVisual(controller, row.id, lockX = false),
                            onToggle = { toggleFolder(row.id) },
                            onRename = { renameFolderId = row.id },
                            onDelete = { deleteFolder(row.id) },
                        )
                        is RomRow -> {
                            val img = row.img
                            MachineCard(
                                img,
                                baseName = images.firstOrNull { it.id == img.baseId }?.name,
                                modifier = (if (drag.key == img.id) Modifier else Modifier.animateItem())
                                    .libraryDragVisual(controller, img.id, lockX = false)
                                    .then(if (row.folderId != null) Modifier.border(2.dp, folderEdge, MaterialTheme.shapes.extraLarge) else Modifier),
                                active = img.id in activeVmIds,
                                onStart = { VmActivity.start(ctx, img.id) },
                                onSettings = { settingsFor = img },
                                onRename = { renameFor = img },
                                onNewMachine = { containerFrom = img },
                                onReset = { resetFor = img },
                                onDelete = { deleteFor = img },
                                onMoveToFolder = { moveFor = img },
                            )
                        }
                    }
                }
            }
        } else {
            Box(Modifier.fillMaxSize().padding(pad)) {
                if (images.isEmpty() && !imp.active) EmptyState(onHelp = { help = true })
                if (view3d && images.isNotEmpty()) Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, bottom = 120.dp)) {
                    StorageAccessCard()
                    if (!imp.active) FirmwareFolderCard(onImport = { f -> model.import(android.net.Uri.fromFile(f)) })
                    AnimatedVisibility(imp.active || imp.error != null || imp.done != null) {
                        Box(Modifier.padding(bottom = 12.dp)) {
                            ImportCard(imp, onCancel = model::cancelImport, onDismiss = model::dismissImport)
                        }
                    }
                    // imported firmwares first, then the containers made from them; remembered so the carousel is not
                    // handed a new list on every progress tick of a running import
                    val ordered = remember(images) { images.filter { it.baseId.isEmpty() } + images.filter { it.baseId.isNotEmpty() } }
                    Library3D(
                        ordered,
                        activeVmIds,
                        baseNameOf = { img -> images.firstOrNull { it.id == img.baseId }?.name },
                        onStart = { img, lowPower -> VmActivity.start(ctx, img.id, lowPower = lowPower) },
                        onSettings = { settingsFor = it },
                        onRename = { renameFor = it },
                        onDelete = { deleteFor = it },
                        onMoveToFolder = { moveFor = it },
                    )
                } else {
                    val listState = rememberLazyListState()
                    // a press-and-hold on a card's bottom row (Start, settings…) stays the card's own: low-power start
                    val keepForCard = with(LocalDensity.current) { 88.dp.toPx() }
                    val controller = remember(listState, arranger, drag, keepForCard) {
                        LibraryDragController(drag, listState.dragHost(), arranger, keepForCard)
                    }
                    LibraryDragAutoScroll(controller)
                    // Modified for AEmulator Plus (2026-11-04): the list could be pulled down past its first row, away from
                    // the top bar, and the stretch of the platform overscroll left a black screen behind it. No overscroll
                    // effect here, and the list is clipped to its own area; the top bar still collapses and expands with it.
                    // A hard throw used to carry the list far further than the finger meant: the fling is bounded in speed and distance.
                    val density = LocalDensity.current
                    val platformFling = androidx.compose.foundation.gestures.ScrollableDefaults.flingBehavior()
                    val fling = remember(platformFling, listState, density) {
                        BoundedFling(platformFling, maxVelocity = with(density) { 5000.dp.toPx() },
                            maxDistance = { listState.layoutInfo.viewportSize.height * 3f })
                    }
                    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.foundation.LocalOverscrollFactory provides null) {
                    LazyColumn(
                        state = listState,
                        flingBehavior = fling,
                        modifier = Modifier.fillMaxSize().clipToBounds()
                            .libraryDragGesture(controller) { haptic.performHapticFeedback(HapticFeedbackType.LongPress) },
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 120.dp),
                    ) {
                        item { StorageAccessCard() }
                        item { if (!imp.active) FirmwareFolderCard(onImport = { f -> model.import(android.net.Uri.fromFile(f)) }) }
                        item {
                            AnimatedVisibility(imp.active || imp.error != null || imp.done != null) {
                                Box(Modifier.padding(bottom = 12.dp)) {
                                    ImportCard(imp, onCancel = model::cancelImport, onDismiss = model::dismissImport)
                                }
                            }
                        }
                        // one list in the user's order; folders are headers with their ROMs right below them
                        items(rows, key = { it.key }) { row ->
                            when (row) {
                                is FolderRow -> Box(
                                    (if (drag.key == row.id) Modifier else Modifier.animateItem())
                                        .libraryDragVisual(controller, row.id, lockX = true)
                                        .padding(bottom = 12.dp),
                                ) {
                                    FolderHeader(
                                        row.folder,
                                        hovered = drag.hoverFolder == row.id,
                                        onToggle = { toggleFolder(row.id) },
                                        onRename = { renameFolderId = row.id },
                                        onDelete = { deleteFolder(row.id) },
                                    )
                                }
                                is RomRow -> {
                                    val img = row.img
                                    Box(
                                        (if (drag.key == img.id) Modifier else Modifier.animateItem())
                                            .libraryDragVisual(controller, img.id, lockX = true)
                                            .padding(start = if (row.folderId != null) 20.dp else 0.dp, bottom = 12.dp),
                                    ) {
                                        ImageCard(
                                            img,
                                            onStart = { VmActivity.start(ctx, img.id) },
                                            onSettings = { settingsFor = img },
                                            onRename = { renameFor = img },
                                            onDelete = { deleteFor = img },
                                            onMoveToFolder = { moveFor = img },
                                            baseName = images.firstOrNull { it.id == img.baseId }?.name,
                                            active = img.id in activeVmIds,
                                            modifier = if (row.folderId != null) Modifier.border(2.dp, folderEdge, MaterialTheme.shapes.large) else Modifier,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    }
                }
            }
        }
    }

    settingsFor?.let { img ->
        SettingsSheet(img, onDismiss = { settingsFor = null }, onSave = { s, name -> model.updateSettings(img, s, name); settingsFor = null })
    }
    // an archive with several images of one partition: the import waits here for the pick
    imp.choice?.let { c ->
        PartitionChoiceDialog(c, onPick = model::answerChoice, onCancel = { model.answerChoice(PartitionChooser.CANCEL) })
    }
    resetFor?.let { img ->
        AlertDialog(
            onDismissRequest = { resetFor = null },
            icon = { Icon(Icons.Rounded.Delete, null) },
            title = { Text(stringResource(R.string.reset_title, img.name)) },
            text = { Text(stringResource(R.string.reset_text)) },
            confirmButton = { Button(onClick = {
                resetFor = null
                if (model.vmRunning()) android.widget.Toast.makeText(ctx, R.string.reset_running, android.widget.Toast.LENGTH_LONG).show()
                else model.resetData(img)
            }, colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) { Text(stringResource(R.string.reset_data)) } },
            dismissButton = { TextButton(onClick = { resetFor = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    deleteFor?.let { img ->
        AlertDialog(
            onDismissRequest = { deleteFor = null },
            icon = { Icon(Icons.Rounded.Delete, null) },
            title = { Text(stringResource(R.string.delete_title, img.name)) },
            text = { Text(stringResource(R.string.delete_text, Formatter.formatShortFileSize(ctx, img.sizeBytes))) },
            confirmButton = { Button(onClick = { model.delete(img); deleteFor = null },
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) { Text(stringResource(R.string.delete)) } },
            dismissButton = { TextButton(onClick = { deleteFor = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    renameFor?.let { img ->
        var name by remember { mutableStateOf(img.name) }
        AlertDialog(
            onDismissRequest = { renameFor = null },
            title = { Text(stringResource(R.string.name)) },
            text = { OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true) },
            confirmButton = { Button(onClick = { model.rename(img, name.trim().ifEmpty { img.name }); renameFor = null }) { Text(stringResource(R.string.save)) } },
            dismissButton = { TextButton(onClick = { renameFor = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    if (newFolderOpen) FolderNameDialog(R.string.folder_new, "", onDismiss = { newFolderOpen = false; newFolderRom = null },
        onConfirm = { name ->
            arranger.update(arranger.layout().createFolder(LibLayout.newFolderId(), name, newFolderRom)); arranger.commit()
            newFolderOpen = false; newFolderRom = null
        })
    renameFolderId?.let { id ->
        arranger.layout().folders[id]?.let { f ->
            FolderNameDialog(R.string.folder_rename, f.name, onDismiss = { renameFolderId = null },
                onConfirm = { name -> arranger.update(arranger.layout().renameFolder(id, name)); arranger.commit(); renameFolderId = null })
        }
    }
    moveFor?.let { img ->
        MoveToFolderDialog(img, arranger.layout(), onDismiss = { moveFor = null },
            onPick = { folder ->
                val l = arranger.layout()
                // a folder you move something into opens, so the ROM does not seem to vanish
                arranger.update(if (folder == null) l.takeOut(img.id) else l.setOpen(folder, true).moveRomToFolder(img.id, folder))
                arranger.commit(); moveFor = null
            },
            onNew = { openNewFolder(img.id); moveFor = null })
    }
    if (help) HelpDialog(onDismiss = { help = false })
    if (!newHome && addMenu) AddSheet(images, onDismiss = { addMenu = false },
        onImport = { addMenu = false; pick.launch(arrayOf("*/*")) },
        onCatalog = { addMenu = false; ctx.startActivity(Intent(ctx, RomCatalogActivity::class.java)) },
        onContainer = { addMenu = false; containerFrom = it },
        onNewFolder = { addMenu = false; openNewFolder() })
    if (newHome && library) LibrarySheet(images.filter { it.baseId.isEmpty() }, onDismiss = { library = false },
        onImportFile = { library = false; pick.launch(arrayOf("*/*")) },
        onImportFolder = { f -> library = false; model.import(android.net.Uri.fromFile(f)) },
        onNewMachine = { library = false; containerFrom = it })
    containerFrom?.let { src -> ContainerDialog(src, images, onDismiss = { containerFrom = null },
        onCreate = { from, name, copy, settings -> containerFrom = null; model.clone(from, name, copy, settings) }) }

    PhantomProcessWarning()

    UpdateDialog(
        state = updateState,
        onDismiss = { updateState = UpdateState.Idle },
        onStartDownload = ::startDownload,
        onCancelDownload = {
            downloadJob?.cancel()
            updateState = UpdateState.Idle
        },
        onInstall = { file -> AppUpdateManager.installApk(ctx, file) },
        onOpenUrl = { url -> runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) } }
    )
}

/** The classic "+" menu: a firmware file, or a new container of a firmware already here. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddSheet(images: List<GuestImage>, onDismiss: () -> Unit, onImport: () -> Unit, onCatalog: () -> Unit, onContainer: (GuestImage) -> Unit, onNewFolder: (() -> Unit)? = null) {
    // Modified for AEmulator Plus (2026-11-04): "New container" always took images.first(), so a container of any
    // other VM could not be made from this menu. With more than one VM the menu now asks which one to copy.
    var choosing by remember { mutableStateOf(false) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        if (choosing) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.add_container), style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(start = 16.dp, bottom = 4.dp))
                // firmwares first, then the containers made from them
                for (img in images.filter { it.baseId.isEmpty() } + images.filter { it.baseId.isNotEmpty() }) {
                    ListItem(headlineContent = { Text(img.name) },
                        supportingContent = { Text("${img.displayVersion} · ${img.skin}") },
                        leadingContent = { Icon(Icons.Rounded.ContentCopy, null) },
                        modifier = Modifier.clip(MaterialTheme.shapes.large).clickable { onContainer(img) })
                }
            }
        } else Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ListItem(headlineContent = { Text(stringResource(R.string.add_import)) },
                supportingContent = { Text(stringResource(R.string.add_import_sub)) },
                leadingContent = { Icon(Icons.Rounded.FileOpen, null) },
                modifier = Modifier.clip(MaterialTheme.shapes.large).clickable(onClick = onImport))
            ListItem(headlineContent = { Text(stringResource(R.string.catalog_title)) },
                leadingContent = { Icon(Icons.Rounded.List, null) },
                modifier = Modifier.clip(MaterialTheme.shapes.large).clickable(onClick = onCatalog))
            ListItem(headlineContent = { Text(stringResource(R.string.add_container)) },
                supportingContent = { Text(stringResource(R.string.add_container_sub)) },
                leadingContent = { Icon(Icons.Rounded.ContentCopy, null) },
                modifier = Modifier.clip(MaterialTheme.shapes.large).clickable {
                    if (images.size <= 1) images.firstOrNull()?.let(onContainer) else choosing = true
                })
            if (onNewFolder != null) ListItem(headlineContent = { Text(stringResource(R.string.folder_new)) },
                leadingContent = { Icon(Icons.Rounded.FolderOpen, null) },
                modifier = Modifier.clip(MaterialTheme.shapes.large).clickable(onClick = onNewFolder))
        }
    }
}

@Composable
private fun ContainerDialog(
    src: GuestImage,
    images: List<GuestImage>,
    onDismiss: () -> Unit,
    onCreate: (GuestImage, String, Boolean, app.aemu.core.VmSettings) -> Unit
) {
    var from by remember(src.id) { mutableStateOf(src) }
    var name by remember(from) { mutableStateOf("${from.name} (${images.count { it.baseId == from.id || it.baseId == from.baseId.ifEmpty { "-" } } + 2})") }
    var copy by remember { mutableStateOf(false) }
    var preset by remember { mutableStateOf(1) } // 0: Perf, 1: Balanced, 2: Lite
    var settings by remember(from) { mutableStateOf(from.settings) }
    val has32 = app.aemu.core.CpuInfo.hasAArch32

    fun applyPreset(p: Int) {
        preset = p
        settings = when (p) {
            0 -> settings.copy(gpu = true, hwui = true, jit = true, lowRam = false, native32 = has32)
            1 -> settings.copy(gpu = true, hwui = true, jit = true, lowRam = false, native32 = false)
            else -> settings.copy(gpu = false, hwui = false, jit = true, lowRam = true, width = 480, height = 800, native32 = false)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.ContentCopy, null, tint = MaterialTheme.colorScheme.primary) },
        title = {
            Text(
                stringResource(R.string.vmos_add_title),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
            )
        },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Base ROM Card
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Text(
                            stringResource(R.string.section_systems),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            "${from.name} · ${from.displayVersion}",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold
                        )
                        Text(
                            from.skin,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // Name field
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                // Presets
                Text(
                    stringResource(R.string.vmos_preset_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FilterChip(
                        selected = preset == 0,
                        onClick = { applyPreset(0) },
                        label = { Text(stringResource(R.string.vmos_preset_perf)) },
                        leadingIcon = { Icon(Icons.Rounded.PlayArrow, null, Modifier.size(16.dp)) },
                        modifier = Modifier.weight(1f)
                    )
                    FilterChip(
                        selected = preset == 1,
                        onClick = { applyPreset(1) },
                        label = { Text(stringResource(R.string.vmos_preset_balanced)) },
                        modifier = Modifier.weight(1f)
                    )
                    FilterChip(
                        selected = preset == 2,
                        onClick = { applyPreset(2) },
                        label = { Text(stringResource(R.string.vmos_preset_lite)) },
                        modifier = Modifier.weight(1f)
                    )
                }

                // Toggles
                Row(
                    Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).clickable { copy = !copy },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(copy, { copy = it })
                    Text(stringResource(R.string.container_copy_data), style = MaterialTheme.typography.bodyMedium)
                }

                if (has32) {
                    Row(
                        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).clickable {
                            settings = settings.copy(native32 = !settings.native32)
                        },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(settings.native32, { settings = settings.copy(native32 = it) })
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.vs_native32), style = MaterialTheme.typography.bodyMedium)
                            Text(stringResource(R.string.vs_native32_sub), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }

                Text(
                    stringResource(R.string.container_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Button(onClick = { onCreate(from, name.trim().ifEmpty { from.name }, copy, settings) }) {
                Text(stringResource(R.string.container_create))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/** Доступ ко всем файлам: общая папка гостя в «Внутренний накопитель/AEmulator». */
@Composable
private fun StorageAccessCard() {
    if (Build.VERSION.SDK_INT < 30) return
    val ctx = LocalContext.current
    var granted by remember { mutableStateOf(android.os.Environment.isExternalStorageManager()) }
    val life = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(life) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) granted = android.os.Environment.isExternalStorageManager()
        }
        life.lifecycle.addObserver(obs)
        onDispose { life.lifecycle.removeObserver(obs) }
    }
    if (granted) return
    Card(modifier = Modifier.padding(bottom = 12.dp), shape = MaterialTheme.shapes.large, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
        Column(Modifier.padding(20.dp)) {
            Text(stringResource(R.string.storage_title), style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(stringResource(R.string.storage_text), style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(12.dp))
            Button(onClick = {
                runCatching {
                    ctx.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        android.net.Uri.parse("package:${ctx.packageName}")))
                }.onFailure { ctx.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
            }) { Text(stringResource(R.string.allow)) }
        }
    }
}

@Composable
private fun EmptyState(onHelp: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.size(112.dp)) {
            Box(contentAlignment = Alignment.Center) { Icon(Icons.Rounded.Android, null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer) }
        }
        Spacer(Modifier.height(24.dp))
        Text(stringResource(R.string.empty_title), style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.empty_text),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        Spacer(Modifier.height(16.dp))
        TextButton(onClick = onHelp) { Text(stringResource(R.string.empty_help)) }
    }
}

/** Which of several images of one partition to import; the first option (slot "a", or no slot) is preselected. */
@Composable
private fun PartitionChoiceDialog(prompt: PartitionPrompt, onPick: (Int) -> Unit, onCancel: () -> Unit) {
    var selected by remember(prompt) { mutableStateOf(0) }
    AlertDialog(
        // no dismissing by a tap outside or Back: the import is waiting, "Cancel import" is the way out
        onDismissRequest = {},
        title = { Text(stringResource(R.string.imp_choice_title, prompt.partition)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.imp_choice_text, prompt.partition, prompt.index, prompt.total),
                    style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
                prompt.options.forEachIndexed { i, option ->
                    Row(Modifier.fillMaxWidth().clickable(role = Role.RadioButton) { selected = i }.padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = selected == i, onClick = { selected = i })
                        Spacer(Modifier.width(8.dp))
                        Text(option, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
        confirmButton = { Button(onClick = { onPick(selected) }) { Text(stringResource(R.string.imp_choice_ok)) } },
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.imp_choice_cancel)) } },
    )
}

@Composable
private fun ImportCard(s: ImportState, onCancel: () -> Unit, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    Card(
        colors = CardDefaults.cardColors(containerColor = if (s.error != null) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer),
        shape = MaterialTheme.shapes.large,
    ) {
        Column(Modifier.padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (s.active) LoadingIndicator(Modifier.size(40.dp)) else Icon(if (s.error != null) Icons.Rounded.Warning else Icons.Rounded.Android, null)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(when { s.error != null -> stringResource(R.string.import_failed); s.active -> stringResource(R.string.import_running); else -> stringResource(R.string.import_done) },
                        style = MaterialTheme.typography.titleMedium)
                    Text(s.file, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Spacer(Modifier.height(12.dp))
            when {
                s.error != null -> Text(s.error, style = MaterialTheme.typography.bodyMedium)
                s.active -> {
                    if (s.progress in 0f..1f) LinearWavyProgressIndicator(progress = { s.progress }, modifier = Modifier.fillMaxWidth())
                    else LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    Text(s.step, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                s.done != null -> {
                    Text("${s.done.name} · ${s.done.displayVersion} · ${s.done.skin}", style = MaterialTheme.typography.bodyMedium)
                    ImportWarnings.visible(s.done.warnings).forEach { Text("• " + ImportWarnings.text(ctx, it), style = MaterialTheme.typography.bodySmall) }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (s.active) TextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) } else TextButton(onClick = onDismiss) { Text(stringResource(R.string.ok)) }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun ImageCard(img: GuestImage, onStart: () -> Unit, onSettings: () -> Unit, onRename: () -> Unit, onDelete: () -> Unit, onMoveToFolder: () -> Unit, baseName: String? = null, active: Boolean = false, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val lowPowerLabel = stringResource(R.string.lpm_start)
    Card(modifier = modifier, shape = MaterialTheme.shapes.large, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.size(52.dp)) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(img.release.take(3), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
                    }
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(img.name, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(img.displayVersion, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(10.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AssistChip(onClick = {}, label = { Text(LibraryLabels.compactSkin(img.skin), maxLines = 1, overflow = TextOverflow.Ellipsis) })

                AssistChip(onClick = {}, label = { Text("${img.settings.width}×${img.settings.height}", maxLines = 1, overflow = TextOverflow.Ellipsis) })
                AssistChip(onClick = {}, label = { Text(Formatter.formatShortFileSize(ctx, img.sizeBytes), maxLines = 1, overflow = TextOverflow.Ellipsis) })
            }
            if (baseName != null) Text(stringResource(R.string.container_of, baseName), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (img.lastBootMs > 0) Text(stringResource(R.string.last_boot, (img.lastBootMs / 1000).toInt()), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            ImportWarnings.visible(img.warnings).firstOrNull()?.let { Text("⚠ " + ImportWarnings.text(ctx, it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary) }
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = ButtonDefaults.shape, color = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.height(48.dp).combinedClickable(role = Role.Button,
                        onClick = onStart, onLongClickLabel = if (!active) lowPowerLabel else null,
                        onLongClick = if (!active) ({
                            VmActivity.start(ctx, img.id, lowPower = true)
                        }) else null)) {
                    Row(Modifier.padding(ButtonDefaults.ButtonWithIconContentPadding), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.PlayArrow, null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(if (active) R.string.open_vm else R.string.start))
                    }
                }
                Spacer(Modifier.weight(1f))
                FilledTonalIconButton(onClick = onSettings) { Icon(Icons.Rounded.Tune, stringResource(R.string.settings)) }
                FilledTonalIconButton(onClick = onRename) { Icon(Icons.Rounded.Edit, stringResource(R.string.rename)) }
                FilledTonalIconButton(onClick = onMoveToFolder) { Icon(Icons.Rounded.FolderOpen, stringResource(R.string.folder_move)) }
                FilledTonalIconButton(onClick = onDelete) { Icon(Icons.Rounded.Delete, stringResource(R.string.delete)) }
            }
        }
    }
}

/** Firmware found in Internal storage/aemulator/firmware, rescanned whenever the screen comes back. */
@Composable
private fun FirmwareFolderCard(onImport: (java.io.File) -> Unit) {
    val ctx = LocalContext.current
    var files by remember { mutableStateOf(emptyList<java.io.File>()) }
    val life = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(life) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) Thread { files = app.aemu.core.FirmwareFolder.list() }.start()
        }
        life.lifecycle.addObserver(obs)
        onDispose { life.lifecycle.removeObserver(obs) }
    }
    if (files.isEmpty()) return
    Card(modifier = Modifier.padding(bottom = 12.dp), shape = MaterialTheme.shapes.large, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(20.dp)) {
            Text(stringResource(R.string.fw_folder_title), style = MaterialTheme.typography.titleMedium)
            Text("aemulator/firmware", style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(8.dp))
            for (f in files.take(8)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(f.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        Text(android.text.format.Formatter.formatShortFileSize(ctx, f.length()), style = MaterialTheme.typography.bodySmall)
                    }
                    androidx.compose.material3.FilledTonalButton(onClick = { onImport(f) }) { Text(stringResource(R.string.fw_folder_import)) }
                }
            }
        }
    }
}

@Composable
private fun HelpDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.help_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.help_text))
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ok)) } },
    )
}
