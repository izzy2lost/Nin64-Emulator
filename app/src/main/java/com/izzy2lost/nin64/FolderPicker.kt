package com.izzy2lost.nin64

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.documentfile.provider.DocumentFile
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File

/**
 * Package that stock Android TV and Google TV use to answer system intents they don't
 * support. Its pickers show a toast and return nothing.
 */
private const val TV_FRAMEWORK_STUBS = "com.android.tv.frameworkpackagestubs"

/**
 * Whether the system folder picker is real. Many Android TV devices have none: either nothing
 * answers the intent, or only the stub does. There the library is filled with "Add games".
 */
fun Context.hasFolderPicker(): Boolean =
    packageManager.queryIntentActivities(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), PackageManager.MATCH_DEFAULT_ONLY)
        .any { it.activityInfo?.packageName != TV_FRAMEWORK_STUBS }

/**
 * Opens the system folder picker, or explains that the device has none and games are added
 * from the library screen instead.
 */
fun Activity.launchFolderPicker(picker: ActivityResultLauncher<Uri?>, initial: Uri?) {
    if (!hasFolderPicker()) {
        showNoFolderPicker()
        return
    }
    try {
        picker.launch(initial)
    } catch (_: ActivityNotFoundException) {
        showNoFolderPicker()
    }
}

private fun Activity.showNoFolderPicker() {
    MaterialAlertDialogBuilder(this)
        .setTitle(R.string.folder_picker_missing_title)
        .setMessage(R.string.folder_picker_missing_message)
        .setPositiveButton(android.R.string.ok, null)
        .show()
}

/**
 * Nin64's own Games folder, for devices without a folder picker. "Add games" copies games in
 * here; the library then scans it like a picked folder, through a file:// URI.
 */
internal object LocalGames {
    fun dir(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "Games").apply { mkdirs() }

    fun folderUri(context: Context): Uri = Uri.fromFile(dir(context))

    fun isLocal(uri: Uri?): Boolean = uri?.scheme == ContentResolver.SCHEME_FILE
}

/** The name to show for the games folder: the picked folder's, or Nin64's own. */
internal fun Context.romFolderName(uri: Uri): String =
    if (LocalGames.isLocal(uri)) {
        getString(R.string.local_games_folder)
    } else {
        runCatching { DocumentFile.fromTreeUri(this, uri)?.name }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment
            ?: uri.toString()
    }

/**
 * GET_CONTENT for several files, with Android TV's stub picker left out of the chooser (it
 * would only close again). GET_CONTENT rather than OPEN_DOCUMENT: TV file managers such as
 * CX File Explorer and MT Manager answer it, and the grant need not outlive the copy.
 * Launching throws [ActivityNotFoundException] when only the stub is installed.
 */
internal class PickGames : ActivityResultContract<Unit, List<Uri>>() {
    override fun createIntent(context: Context, input: Unit): Intent {
        val get = Intent(Intent.ACTION_GET_CONTENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        val handlers = context.packageManager.queryIntentActivities(get, PackageManager.MATCH_DEFAULT_ONLY)
        val (stubs, real) = handlers.partition { it.activityInfo.packageName == TV_FRAMEWORK_STUBS }
        if (real.isEmpty()) throw ActivityNotFoundException("no file picker")
        if (real.size == 1) {
            return get.setClassName(real[0].activityInfo.packageName, real[0].activityInfo.name)
        }
        val excluded = stubs.map { ComponentName(it.activityInfo.packageName, it.activityInfo.name) }
        return Intent.createChooser(get, context.getString(R.string.add_games))
            .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, excluded.toTypedArray())
    }

    override fun parseResult(resultCode: Int, intent: Intent?): List<Uri> {
        if (resultCode != Activity.RESULT_OK || intent == null) return emptyList()
        val clip = intent.clipData
        if (clip != null && clip.itemCount > 0) {
            return (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
        }
        return listOfNotNull(intent.data)
    }
}
