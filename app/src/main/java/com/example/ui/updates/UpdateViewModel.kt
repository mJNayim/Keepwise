package com.example.ui.updates

import android.app.Activity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.example.data.update.PlayUpdateCandidate
import com.example.data.update.UpdateRepository
import com.example.data.update.UpdateScreenState
import com.example.data.update.VerifiedReleaseCandidate
import kotlinx.coroutines.flow.StateFlow

class UpdateViewModel(
    private val repository: UpdateRepository
) : ViewModel() {

    val uiState: StateFlow<UpdateScreenState> = repository.state

    fun checkForUpdates() {
        repository.checkForUpdates()
    }

    fun downloadUpdate(candidate: VerifiedReleaseCandidate) {
        repository.startGitHubDownload(candidate)
    }

    fun cancelDownload() {
        repository.cancelDownload()
    }

    fun installVerifiedUpdate(activity: Activity?) {
        repository.onInstallClicked(activity)
    }

    fun refreshInstallPermissionState() {
        repository.refreshInstallPermissionState()
    }

    fun openInstallPermissionSettings(activity: Activity?) {
        repository.openInstallPermissionSettings(activity)
    }

    fun startPlayUpdate(activity: Activity?, candidate: PlayUpdateCandidate) {
        repository.startPlayUpdate(activity, candidate)
    }

    fun completePlayFlexibleUpdate() {
        repository.completePlayFlexibleUpdate()
    }

    fun openGooglePlayListing(activity: Activity?) {
        repository.openGooglePlayListing(activity)
    }

    fun openReleasesPage(activity: Activity?, url: String? = null) {
        repository.openReleasesPage(activity, url)
    }

    companion object {
        fun factory(repository: UpdateRepository): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    if (modelClass.isAssignableFrom(UpdateViewModel::class.java)) {
                        return UpdateViewModel(repository) as T
                    }
                    throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
                }
            }
    }
}
