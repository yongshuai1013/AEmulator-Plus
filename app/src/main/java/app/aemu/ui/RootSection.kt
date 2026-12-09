package app.aemu.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.aemu.R
import app.aemu.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun RootSection(
    img: GuestImage,
    savedMethod: RootMethod,
    busy: Boolean,
    setBusy: (Boolean) -> Unit,
    select: (RootMethod) -> Unit,
) {
    val ctx = LocalContext.current
    val paths = VmPaths(ctx, img.id)
    val root = paths.root
    val binder64 = remember(img.id) { BinderProtocol.wants8(paths) }
    val effectiveImg = img.effective(binder64)
    val method = img.settings.rootMethod
    val magiskOffered = remember(img.id, effectiveImg.engine) { MagiskSupport.offered(effectiveImg, root) }
    val legacy = LegacyRootPackage.forMethod(method)
    val methods = RootMethod.entries.filter {
        it == method || when (it) {
            RootMethod.NONE -> true
            RootMethod.MAGISK -> magiskOffered
            RootMethod.SUPERSU, RootMethod.CHAINSDD -> LegacyRootPackage.forMethod(it)?.offered(effectiveImg) == true
        }
    }
    val legacyOffered = legacy?.offered(effectiveImg) == true
    val description = stringResource(when (method) {
        RootMethod.NONE -> R.string.vm_root_none_sub
        RootMethod.MAGISK -> if (magiskOffered) R.string.vm_root_magisk_sub else R.string.vm_root_magisk_unavailable
        RootMethod.SUPERSU -> if (legacyOffered) R.string.vm_root_supersu_sub else R.string.vm_root_supersu_unavailable
        RootMethod.CHAINSDD -> if (legacyOffered) R.string.vm_root_chainsdd_sub else R.string.vm_root_chainsdd_unavailable
    })

    SettingsChoiceRow(
        title = stringResource(R.string.vm_root_method),
        description = if (method == savedMethod) description else "$description\n${stringResource(R.string.vm_root_restart)}",
        value = method,
        options = methods,
        label = { stringResource(it.title) },
        enabled = !busy && methods.size > 1,
        select = select,
    )
    if (method == RootMethod.MAGISK && magiskOffered) {
        RootPackageSection(img, method, busy, setBusy) { select(RootMethod.NONE) }
    }
    if (legacy != null && legacyOffered) {
        val runner = legacy.runner(paths, effectiveImg)
        val missingRunner = remember(runner, effectiveImg.engine) {
            runner.name.takeUnless { legacy.runnerSupported(runner, effectiveImg.engine) }
        }

        RootPackageSection(img, method, busy, setBusy, missingRunner) { select(RootMethod.NONE) }
    }
}

private val RootMethod.title: Int
    get() = when (this) {
        RootMethod.NONE -> R.string.vm_root_none
        RootMethod.MAGISK -> R.string.vm_root_magisk
        RootMethod.SUPERSU -> R.string.vm_root_supersu
        RootMethod.CHAINSDD -> R.string.vm_root_chainsdd
    }

@Composable
private fun RootPackageSection(
    img: GuestImage,
    method: RootMethod,
    busy: Boolean,
    setBusy: (Boolean) -> Unit,
    missingRunner: String? = null,
    onRemove: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val paths = VmPaths(ctx, img.id)
    val root = paths.root
    val magisk = method == RootMethod.MAGISK
    val legacy = LegacyRootPackage.forMethod(method)
    var magiskInfo by remember(img.id, method) { mutableStateOf(if (magisk) MagiskCore.info(root) else null) }
    var legacyInstalled by remember(img.id, method) { mutableStateOf(legacy?.installed(root) == true) }
    var message by remember(img.id, method) { mutableStateOf<String?>(null) }
    var picking by remember(img.id, method) { mutableStateOf(false) }
    val installed = magiskInfo != null || legacyInstalled
    val bootStatus = remember(img.id, method, busy, message) { legacy?.bootStatus(paths) }
    val legacyStatus = when {
        missingRunner != null -> stringResource(
            if (legacyInstalled) R.string.vm_root_legacy_imported_blocked else R.string.vm_root_legacy_runner,
            missingRunner,
        )
        !legacyInstalled -> null
        bootStatus == null -> stringResource(R.string.vm_root_legacy_pending)
        else -> when (bootStatus.stage) {
            LegacyRootPackage.BootStage.WAITING_FOR_ANDROID -> stringResource(R.string.vm_root_legacy_waiting)
            LegacyRootPackage.BootStage.MANAGER_INSTALLED -> stringResource(R.string.vm_root_legacy_manager_installed)
            LegacyRootPackage.BootStage.FAILED -> stringResource(R.string.vm_root_legacy_setup_failed, bootStatus.detail)
        }
    }
    val pick = rememberSingleFilePicker { uri ->
        picking = false
        if (uri != null) {
            setBusy(true)
            message = ctx.getString(R.string.vm_root_importing)
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        if (magisk) MagiskSupport.install(ctx, img.id, uri)
                        else checkNotNull(legacy).install(ctx, img.id, uri)
                    }
                }
                magiskInfo = if (magisk) MagiskCore.info(root) else null
                legacyInstalled = legacy?.installed(root) == true
                setBusy(false)
                message = result.fold(
                    { if (magisk) ctx.getString(R.string.vm_root_imported) else null },
                    { ctx.getString(R.string.vm_import_failed, it.userMessage(ctx)) },
                )
            }
        }
    }
    val importLabel = when {
        magisk && installed -> R.string.vm_root_replace_apk
        magisk -> R.string.vm_root_pick_apk
        installed -> R.string.vm_root_replace_zip
        else -> R.string.vm_root_pick_zip
    }

    magiskInfo?.let {
        Text(stringResource(R.string.vm_magisk_installed, it.version, it.code), style = MaterialTheme.typography.bodySmall)
    }
    legacyStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    TextButton(enabled = !busy && !picking, modifier = Modifier.fillMaxWidth(), onClick = {
        picking = true
        pick.launch(arrayOf("*/*"))
    }) { Text(stringResource(importLabel)) }
    if (installed) TextButton(enabled = !busy && !picking, modifier = Modifier.fillMaxWidth(), onClick = {
        setBusy(true)
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    if (magisk) MagiskSupport.remove(ctx, img.id)
                    else checkNotNull(legacy).remove(ctx, img.id)
                }
            }
            setBusy(false)
            result.onSuccess { onRemove() }
                .onFailure { message = ctx.getString(R.string.vm_import_failed, it.userMessage(ctx)) }
        }
    }) { Text(stringResource(R.string.vm_root_remove_package)) }
    message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}
