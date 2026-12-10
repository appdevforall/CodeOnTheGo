package org.appdevforall.codeonthego.viewmodel

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import org.appdevforall.codeonthego.eventbus.events.file.FileRenameEvent
import org.appdevforall.codeonthego.git.core.GitRepositoryManager
import org.appdevforall.codeonthego.projects.FileManager
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.resources.R
import org.appdevforall.codeonthego.utils.FileUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.greenrobot.eventbus.EventBus
import java.io.File

sealed class FileOpResult {
	data class Success(
		val messageRes: Int,
	) : FileOpResult()

	data class Error(
		val messageRes: Int,
	) : FileOpResult()
}

class FileManagerViewModel : ViewModel() {
	// Use a SharedFlow for one-time events like showing a toast.
	private val _operationResult = MutableSharedFlow<FileOpResult>()
	val operationResult = _operationResult.asSharedFlow()

	fun renameFile(
		file: File,
		newName: String,
		context: Context? = null,
		onResult: ((Boolean) -> Unit)? = null,
	) {
		viewModelScope.launch {
			val destFile = File(file.parentFile, newName)
			val renamed =
				withContext(Dispatchers.IO) {
					val result =
						if (file.name.equals(newName, ignoreCase = true)) {
							val uniqueSuffix = System.currentTimeMillis()
							val tempFile = File(file.parentFile, "$newName-$uniqueSuffix.cotg")
							if (file.renameTo(tempFile)) {
								tempFile.renameTo(destFile).also { success ->
									if (!success) {
										tempFile.renameTo(file)
									}
								}
							} else {
								false
							}
						} else {
							FileUtils.rename(file, newName)
						}

					if (result) {
						try {
							val projectDirPath = IProjectManager.getInstance().projectDirPath
							if (projectDirPath.isNotBlank()) {
								val projectDir = File(projectDirPath)
								if (File(projectDir, ".git").exists()) {
									GitRepositoryManager.openRepository(projectDir)?.use { repo ->
										repo.renamePath(file, destFile)
									}
								}
							}
						} catch (e: Exception) {
							Log.w("FileManagerViewModel", "Failed to update git for rename", e)
						}
					}
					result
				}

			if (renamed) {
				// Notify system of the rename
				val renameEvent = FileRenameEvent(file, File(file.parent, newName))
				if (context != null) {
					renameEvent.put(Context::class.java, context)
				}
				FileManager.onFileRenamed(renameEvent)
				EventBus.getDefault().post(renameEvent)
				_operationResult.emit(FileOpResult.Success(R.string.renamed))
			} else {
				_operationResult.emit(FileOpResult.Error(R.string.rename_failed))
			}
			onResult?.invoke(renamed)
		}
	}
}
