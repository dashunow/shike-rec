package com.shike.rec

import android.app.Activity
import android.view.View
import android.widget.LinearLayout

/**
 * 设置页六大极简折叠模块协调器：
 * 环境体检、存储目录、降噪与增益、采集标准、物理按键快捷、关于拾刻。
 */
internal class SettingsSectionsController(
    activity: Activity,
    onPickFolder: () -> Unit,
    onFolderChanged: () -> Unit
) {

    private lateinit var settingsContainer: LinearLayout
    private var isSyncingControls = false

    private val systemSections = SettingsSystemSections(activity, onPickFolder, onFolderChanged)
    private val audioSections = SettingsAudioSections(activity)

    fun bindViews(root: View) {
        settingsContainer = root.findViewById(R.id.settingsContainer)
        systemSections.bindViews(root)
        audioSections.bindViews(root)
    }

    fun setup(onTopEnvClick: () -> Unit) {
        systemSections.setup(
            settingsContainer = settingsContainer,
            isSyncing = { isSyncingControls },
            onTopEnvClick = onTopEnvClick
        )
        audioSections.setup(
            settingsContainer = settingsContainer,
            isSyncing = { isSyncingControls },
            withSyncGuard = ::withSyncGuard,
            onResyncAll = ::syncSelections
        )
    }

    fun refreshAll() {
        syncSelections()
        systemSections.refreshPermissions()
        systemSections.refreshStorage()
        audioSections.refreshSummaries()
        systemSections.refreshAbout()
    }

    fun refreshStorageSection() {
        systemSections.refreshStorage()
    }

    fun onRequestPermissionsResult(requestCode: Int) {
        systemSections.onRequestPermissionsResult(requestCode)
    }

    fun onDestroy() {
        systemSections.onDestroy()
    }

    private fun syncSelections() {
        withSyncGuard {
            systemSections.syncSelections()
            audioSections.syncSelections()
        }
    }

    private fun withSyncGuard(block: () -> Unit) {
        isSyncingControls = true
        try {
            block()
        } finally {
            isSyncingControls = false
        }
    }
}
